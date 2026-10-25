package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.common.android.Logging
import me.rerere.rikkahub.data.model.Conversation
import java.time.LocalDate
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeSource
import kotlin.uuid.Uuid

private const val TAG = "MemoryConsolidationScheduler"

/** 一份还没消化进记忆库 [memoryId] 的日记 */
data class PendingMemoryDiary(
    /** 日记路径，如 /diary/2026-10-22.md；同时充当待整理列表里的 key */
    val path: String,
    val memoryId: String,
    /** 这份日记记的是哪一天 */
    val date: LocalDate,
    /**
     * 助手是否开着自动整理；关着时只记下待整理的日记，等用户手动整理。
     * 是记下时的设置，改了开关要等下次查到时才更新
     */
    val automatic: Boolean = true,
)

/** 一次整理的结果 */
data class MemoryConsolidationRun(
    val memoryId: String,
    val finishedAt: Long,
    /** 是否顺带清理了整个记忆库 */
    val fullReview: Boolean,
    val changedPaths: List<String> = emptyList(),
    val deletedPaths: List<String> = emptyList(),
    /** [changedPaths] 里各个文件在界面上显示的标题 */
    val titles: Map<String, String> = emptyMap(),
    /** 这次消化掉（读过并删掉）的日记；为空说明这次什么都没消化 */
    val ingestedDiaries: Set<String> = emptySet(),
    /** 这次整理花了多久，由调度器填 */
    val duration: Duration = Duration.ZERO,
    val error: String? = null,
) {
    val hasChanges: Boolean get() = changedPaths.isNotEmpty() || deletedPaths.isNotEmpty()
}

/** 手动整理分了几批时合成一次结果：后一批的改动覆盖前一批，失败时保留失败信息 */
internal operator fun MemoryConsolidationRun.plus(next: MemoryConsolidationRun): MemoryConsolidationRun {
    val deleted = (deletedPaths - next.changedPaths.toSet() + next.deletedPaths).distinct()
    return next.copy(
        fullReview = fullReview || next.fullReview,
        changedPaths = (changedPaths + next.changedPaths).distinct() - next.deletedPaths.toSet(),
        deletedPaths = deleted,
        titles = (titles + next.titles) - deleted.toSet(),
        ingestedDiaries = ingestedDiaries + next.ingestedDiaries,
        duration = duration + next.duration,
    )
}

data class MemoryConsolidationStatus(
    val pendingDiaries: Int = 0,
    val running: Boolean = false,
    val lastRun: MemoryConsolidationRun? = null,
)

/** 调度器依赖的整理能力，由 [MemoryConsolidator] 实现 */
interface MemoryConsolidationWorker {
    /** [conversation] 对应的记忆库；助手没开记忆时返回 null */
    suspend fun memoryIdOf(conversation: Conversation): String?

    /** [conversation] 对应的记忆库里已经可以消化的日记；没开自动整理也照样返回 */
    suspend fun pendingOf(conversation: Conversation): List<PendingMemoryDiary>

    /** 可能还有日记没消化的记忆库 */
    suspend fun memoryIdsWithDiaries(): List<String>

    /**
     * 记忆库 [memoryId] 下可以消化的日记，按日期从旧到新。
     * 正在注入的那一份（最新的一份）永远不在这里面，自动和手动都一样。
     */
    suspend fun findPending(memoryId: String): List<PendingMemoryDiary>

    /**
     * 消化 [diaryPaths] 里的一份日记（调用方一次给一份），[fullReview] 时再把整个记忆库清理一遍。
     * 没有可做的事时返回 null，失败时抛出。
     */
    suspend fun consolidate(
        memoryId: String,
        diaryPaths: Set<String>,
        fullReview: Boolean,
    ): MemoryConsolidationRun?
}

/** 整理期间让进程不被系统冻结或回收；拿不到时返回的句柄什么都不做，整理照常进行 */
fun interface MemoryDreamKeepAlive {
    fun acquire(): AutoCloseable
}

/**
 * 决定什么时候整理记忆：对话空闲一段时间后、应用切到后台、用户离开对话时，或者用户手动触发。
 * 助手关了自动整理时，它的记忆库只在用户手动触发时整理。
 *
 * 整理以记忆库为单位，一次消化一份日记；同一个记忆库同一时间只跑一次。
 */
class MemoryConsolidationScheduler(
    private val scope: CoroutineScope,
    private val worker: MemoryConsolidationWorker,
    private val keepAlive: MemoryDreamKeepAlive = MemoryDreamKeepAlive { AutoCloseable {} },
    // 应用是否有界面在前台
    private val isAppVisible: () -> Boolean = { true },
    private val idleDelay: Duration = 2.minutes,
    private val maxPendingDiaries: Int = 6,
    // 一次整理（自动或手动）的总时长上限：只防连接挂死这类故障，正常整理碰不到它。
    // 超时不是失败重试的开关：已经消化的日记早就删了，没消化的留着下次
    private val runTimeout: Duration = 20.minutes,
) {
    private val lock = Any()

    // memoryId -> (日记路径 -> 待消化的日记)
    private val pending = mutableMapOf<String, Map<String, PendingMemoryDiary>>()
    // 对话属于哪个记忆库：离开对话时靠它找到要整理的记忆库
    private val conversationMemory = mutableMapOf<Uuid, String>()
    private val timers = mutableMapOf<String, Job>()
    private val runLocks = mutableMapOf<String, Mutex>()

    // 上次整理失败、之后还没有新日记的记忆库
    private val failed = mutableSetOf<String>()

    // 同一份日记的失败次数（按路径记）。连败两次后自动消化会跳过它：
    // 留在待整理里（界面能看到），等用户修好日记后手动点一次"做梦"再试；
    // 手动整理不看这个名单，消化成功即清零
    private val diaryFailures = mutableMapOf<String, Int>()

    private val status = MutableStateFlow<Map<String, MemoryConsolidationStatus>>(emptyMap())

    fun statusOf(memoryId: String): Flow<MemoryConsolidationStatus> =
        status.map { it[memoryId] ?: MemoryConsolidationStatus() }.distinctUntilChanged()

    /** 一轮对话结束：有空闲计时在跑，到点查一次有没有可以消化的日记 */
    fun onTurnFinished(conversation: Conversation) {
        // 应用不在前台时，聊天生成的前台服务一释放进程就可能被冻结，空闲计时走不完。
        // 所以趁它还在先把保活占住，一直占到这次整理结束
        val hold = if (isAppVisible()) null else keepAlive.acquire()
        scope.launch {
            var handedOver = false
            try {
                val memoryId = worker.memoryIdOf(conversation) ?: return@launch
                synchronized(lock) { conversationMemory[conversation.id] = memoryId }
                val items = worker.pendingOf(conversation)
                if (items.isEmpty()) return@launch
                items.forEach { markPending(it) }
                if (items.none { it.automatic }) return@launch
                if (items.size >= maxPendingDiaries) {
                    runAutomatically(memoryId)
                } else {
                    restartTimer(memoryId, hold)
                    handedOver = true
                }
            } finally {
                if (!handedOver) hold?.close()
            }
        }
    }

    /** 应用被切到后台：之后空闲计时不一定还能走完，有待整理的就现在开始 */
    fun onAppHidden() {
        synchronized(lock) { pending.filterValues { it.hasAutomatic() }.keys.toList() }.forEach(::launchRun)
    }

    /** 用户离开了对话，不会马上再有新消息，不用等到空闲 */
    fun onConversationLeft(conversationId: Uuid) {
        val memoryId = synchronized(lock) { conversationMemory.remove(conversationId) } ?: return
        launchRun(memoryId)
    }

    /** 应用启动时补上进程被杀前没来得及消化的日记 */
    suspend fun resumePending() {
        // 每个记忆库各查各的：一起查再截断的话，日记少的记忆库会被多的挤掉
        worker.memoryIdsWithDiaries().forEach { memoryId ->
            if (mergePending(memoryId, worker.findPending(memoryId))) restartTimer(memoryId)
        }
    }

    /** 用户手动整理：把还能消化的日记全部消化掉（正在注入的最新一份除外），并顺手清理整个记忆库 */
    fun organize(memoryId: String) {
        // 查数据库要一会儿，先标成进行中，免得这期间连点几下排上好几次整理
        if (status.value[memoryId]?.running == true) return
        updateStatus(memoryId) { it.copy(running = true) }
        cancelTimer(memoryId)
        scope.launch {
            var started = false
            try {
                // 进程重启后内存里的待整理列表可能是空的，把数据库里的也算上
                mergePending(memoryId, worker.findPending(memoryId))
                started = true
                run(memoryId, manual = true)
            } finally {
                // run 自己会收尾，这里只管没走到它的情况
                if (!started) updateStatus(memoryId) { it.copy(running = false) }
            }
        }
    }

    private fun launchRun(memoryId: String) {
        scope.launch { runAutomatically(memoryId) }
    }

    private suspend fun runAutomatically(memoryId: String) {
        cancelTimer(memoryId)
        run(memoryId, manual = false)
    }

    /**
     * 消化这个记忆库下所有待整理的日记。
     *
     * [manual] 时连最近几天的日记一起消化，并把整个记忆库清理一遍；一次处理不完就接着来，直到处理完。
     * 自动整理一次只消化一份，剩下的交给定时器。
     */
    private suspend fun run(
        memoryId: String,
        manual: Boolean,
    ): MemoryConsolidationRun? = synchronized(lock) { runLocks.getOrPut(memoryId) { Mutex() } }.withLock {
        // 失败后不自动重试，免得模型一直出错时每次切走应用、离开对话都再调用一遍；
        // 待整理的日记留着，等下一轮对话结束或用户手动触发
        if (!manual && synchronized(lock) { memoryId in failed }) return null
        if (!manual && pendingOf(memoryId, manual).isEmpty()) return null

        updateStatus(memoryId) { it.copy(running = true) }
        var run: MemoryConsolidationRun? = null
        val hold = keepAlive.acquire()
        try {
            var fullReview = manual
            val finishedAll = withTimeoutOrNull(runTimeout) {
                while (true) {
                    // 自动消化跳过连败两次的日记（防止必然失败的日记堵住队列）；
                    // 全都跳过时不用调模型，直接收尾
                    val candidatePaths = pendingOf(memoryId, manual).keys
                    val paths = if (manual) candidatePaths else candidatePaths - skippedInAuto(memoryId, candidatePaths)
                    if (paths.isEmpty()) break
                    val pass = runOnce(memoryId, paths, fullReview)
                    if (pass != null) run = run?.let { it + pass } ?: pass
                    if (pass?.error != null) break
                    // 有日记可能因为超出长度预算被留到下一次，从数据库里再找一遍
                    val automaticLeft = mergePending(memoryId, worker.findPending(memoryId))
                    // 一份都没消化（比如删不掉）就停下，否则同一份会被反复交给模型
                    val advanced = pass?.ingestedDiaries.orEmpty().isNotEmpty()
                    if (!manual || !advanced || pendingOf(memoryId, manual).isEmpty()) {
                        if (automaticLeft) restartTimer(memoryId)
                        break
                    }
                    fullReview = false
                }
            } != null
            if (!finishedAll) {
                Logging.log(TAG, "consolidate $memoryId: timed out after $runTimeout")
                run = run?.copy(error = "Organizing timed out after $runTimeout")
                    ?: MemoryConsolidationRun(
                        memoryId = memoryId,
                        finishedAt = System.currentTimeMillis(),
                        fullReview = manual,
                        error = "Organizing timed out after $runTimeout",
                    )
            }
        } finally {
            hold.close()
            updateStatus(memoryId) { it.copy(running = false, lastRun = run ?: it.lastRun) }
        }
        run
    }

    // 消化一份日记，失败时记下来并返回带 error 的结果；消化掉的从待整理列表里拿掉
    private suspend fun runOnce(
        memoryId: String,
        paths: Set<String>,
        fullReview: Boolean,
    ): MemoryConsolidationRun? {
        val started = TimeSource.Monotonic.markNow()
        val result = try {
            worker.consolidate(memoryId, paths, fullReview)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            MemoryConsolidationRun(
                memoryId = memoryId,
                finishedAt = System.currentTimeMillis(),
                fullReview = fullReview,
                error = e.message ?: e.toString(),
            )
        }?.copy(duration = started.elapsedNow())
        synchronized(lock) {
            if (result?.error != null) {
                failed += memoryId
                // 记到该次实际尝试的日记头上：跳过判断按日记记，不按记忆库记
                paths.forEach { path -> diaryFailures.merge("$memoryId$path", 1, Int::plus) }
            } else {
                failed -= memoryId
                // 只拿掉真正消化掉的那份：一次只消化一份日记，其余的留给下一轮
                pending[memoryId] = pending[memoryId].orEmpty() - result?.ingestedDiaries.orEmpty()
                paths.forEach { path -> diaryFailures.remove("$memoryId$path") }
            }
        }
        return result
    }

    // 连败两次的日记在自动消化里跳过；手动整理不看它
    private fun skippedInAuto(memoryId: String, paths: Set<String>): Set<String> =
        synchronized(lock) { paths.filter { (diaryFailures["$memoryId$it"] ?: 0) >= 2 }.toSet() }

    private fun pendingOf(memoryId: String, manual: Boolean): Map<String, PendingMemoryDiary> =
        synchronized(lock) { pending[memoryId].orEmpty().filterValues { manual || it.automatic } }

    // [hold] 交给定时器管：占到整理结束，定时器被取消或被新的顶掉时放开
    private fun restartTimer(memoryId: String, hold: AutoCloseable? = null) {
        val timer = scope.launch(start = CoroutineStart.LAZY) {
            delay(idleDelay)
            // 整理开始时会取消还在等的定时器，先把自己摘出来，免得被自己取消
            val self = currentCoroutineContext().job
            synchronized(lock) { if (timers[memoryId] === self) timers.remove(memoryId) }
            runAutomatically(memoryId)
        }
        if (hold != null) timer.invokeOnCompletion { hold.close() }
        synchronized(lock) { timers.put(memoryId, timer) }?.cancel()
        timer.start()
    }

    private fun cancelTimer(memoryId: String) {
        synchronized(lock) { timers.remove(memoryId) }?.cancel()
    }

    private fun markPending(item: PendingMemoryDiary) {
        // 只有新出现的日记才解除失败拉闸：失败后一直静默，直到下一份日记落盘。
        // 之前这里是无条件清掉，结果每轮对话结束都会把失败过的那份再试一遍。
        synchronized(lock) {
            if (!pending[item.memoryId].orEmpty().containsKey(item.path)) failed -= item.memoryId
        }
        mergePending(item.memoryId, listOf(item))
    }

    /**
     * 把 [items] 并进待整理列表，返回这个记忆库现在是否有要自动整理的日记。
     *
     * 不能整个换掉：[items] 是从数据库查出来的，查询期间新落盘的日记不在里面，换掉会把它们弄丢。
     */
    private fun mergePending(memoryId: String, items: List<PendingMemoryDiary>): Boolean {
        val diaries = synchronized(lock) {
            (pending[memoryId].orEmpty() + items.associateBy { it.path })
                .also { pending[memoryId] = it }
        }
        updateStatus(memoryId) { it.copy(pendingDiaries = diaries.size) }
        return diaries.hasAutomatic()
    }

    private fun Map<String, PendingMemoryDiary>.hasAutomatic() = values.any { it.automatic }

    private fun updateStatus(memoryId: String, transform: (MemoryConsolidationStatus) -> MemoryConsolidationStatus) {
        status.update { it + (memoryId to transform(it[memoryId] ?: MemoryConsolidationStatus())) }
    }
}
