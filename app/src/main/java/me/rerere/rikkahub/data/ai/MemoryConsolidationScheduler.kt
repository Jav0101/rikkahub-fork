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
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeSource
import kotlin.uuid.Uuid

private const val TAG = "MemoryConsolidationScheduler"

/** 一个对话里还没整理进记忆库 [memoryId] 的轮数 */
data class PendingMemoryConversation(
    val conversationId: Uuid,
    val memoryId: String,
    val turns: Int,
    /** 这个对话里待整理的压缩块数：攒够几块就不再等空闲，直接整理 */
    val blocks: Int = 1,
    /**
     * 助手是否开着自动整理；关着时只记下待整理的轮数，等用户手动整理。
     * 是记下时的设置，改了开关要等下次查到这个对话才更新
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
    /**
     * 因为读不到原对话被删掉的压缩块名。
     *
     * 这类块留着也没人能消化，注定一直占着注入窗口，所以照删；但删之前必须留下痕迹，
     * 否则「某天的块突然没了」只能靠猜——块名带进结果就是为了这个
     */
    val removedOrphanBlocks: List<String> = emptyList(),
    /** 整理进度推进了的对话；为空说明这次没有推进任何对话 */
    val advancedConversations: Set<Uuid> = emptySet(),
    /** 这一批带了多少轮对话 */
    val turns: Int = 0,
    /** 切成了几批：同一批里 70 轮会被均分成 35+35，界面上用来核对上限 */
    val batches: Int = 0,
    /** 这次整理花了多久，由调度器填 */
    val duration: Duration = Duration.ZERO,
    val error: String? = null,
) {
    val hasChanges: Boolean
        get() = changedPaths.isNotEmpty() || deletedPaths.isNotEmpty() || removedOrphanBlocks.isNotEmpty()
}

/** 手动整理分了几批时合成一次结果：后一批的改动覆盖前一批，失败时保留失败信息 */
internal operator fun MemoryConsolidationRun.plus(next: MemoryConsolidationRun): MemoryConsolidationRun {
    val deleted = (deletedPaths - next.changedPaths.toSet() + next.deletedPaths).distinct()
    return next.copy(
        fullReview = fullReview || next.fullReview,
        changedPaths = (changedPaths + next.changedPaths).distinct() - next.deletedPaths.toSet(),
        deletedPaths = deleted,
        titles = (titles + next.titles) - deleted.toSet(),
        removedOrphanBlocks = (removedOrphanBlocks + next.removedOrphanBlocks).distinct(),
        advancedConversations = advancedConversations + next.advancedConversations,
        turns = turns + next.turns,
        batches = batches + next.batches,
        duration = duration + next.duration,
    )
}

data class MemoryConsolidationStatus(
    val pendingBlocks: Int = 0,
    val pendingTurns: Int = 0,
    val running: Boolean = false,
    val lastRun: MemoryConsolidationRun? = null,
)

/** 调度器依赖的整理能力，由 [MemoryConsolidator] 实现 */
interface MemoryConsolidationWorker {
    /** [conversation] 里还没整理的块和轮数；助手没开记忆或没有待整理的块时返回 null，没开自动整理也照样返回 */
    suspend fun pendingOf(conversation: Conversation): PendingMemoryConversation?

    /** 可能有对话没整理完的记忆库。只按更新时间粗筛，不保证真有新的轮次 */
    suspend fun memoryIdsWithUpdates(): List<String>

    /**
     * 从数据库里找出记忆库 [memoryId] 下还有块没整理的对话。
     * 开着和关了自动整理的助手各自最多返回一次整理能处理的数量
     */
    suspend fun findPending(memoryId: String): List<PendingMemoryConversation>

    /** 把 [conversation] 现有的内容都算作整理过，只有之后新增的轮次才会被整理 */
    suspend fun markConsolidated(conversation: Conversation)

    /**
     * 整理 [conversationIds] 里新增的轮次，[fullReview] 时再把整个记忆库清理一遍。
     * 没有可做的事时返回 null，失败时抛出。
     */
    suspend fun consolidate(
        memoryId: String,
        conversationIds: Set<Uuid>,
        fullReview: Boolean,
    ): MemoryConsolidationRun?
}

/** 整理期间让进程不被系统冻结或回收；拿不到时返回的句柄什么都不做，整理照常进行 */
fun interface MemoryDreamKeepAlive {
    fun acquire(): AutoCloseable
}

/**
 * 决定什么时候整理记忆：攒够 [minPendingBlocks] 个待整理的块时自动整理，或者用户手动触发。
 * 助手关了自动整理时，它的对话只在用户手动触发时整理。
 *
 * 自动整理以「块」为单位起步：只有一个待整理的块时什么都不做，它照样全量注入主对话，
 * 只是暂时不提炼成文件；等下一个块落地，两个块一起整理，省一次重发整份记忆库。
 *
 * 整理以记忆库为单位，一次覆盖这个记忆库下所有有新内容的对话；同一个记忆库同一时间只跑一次。
 */
class MemoryConsolidationScheduler(
    private val scope: CoroutineScope,
    private val worker: MemoryConsolidationWorker,
    private val keepAlive: MemoryDreamKeepAlive = MemoryDreamKeepAlive { AutoCloseable {} },
    // 应用是否有界面在前台
    private val isAppVisible: () -> Boolean = { true },
    private val idleDelay: Duration = 2.minutes,
    // 自动整理的最低门槛：待整理的块少于这个数就整轮跳过，连模型都不问。
    // 块留着照样全量注入，只是暂时不提炼；等下一块来了一起整理，省一次重发整份记忆库
    private val minPendingBlocks: Int = 2,
    // 一次整理（自动或手动）的总时长上限：只防连接挂死这类故障，正常整理碰不到它。
    // 超时不是失败重试的开关：已推进的进度都在数据库里，没整理完的轮次保持待整理
    private val runTimeout: Duration = 20.minutes,
) {
    private val lock = Any()

    // memoryId -> (conversationId -> 待整理的对话)
    private val pending = mutableMapOf<String, Map<Uuid, PendingMemoryConversation>>()
    private val timers = mutableMapOf<String, Job>()
    private val runLocks = mutableMapOf<String, Mutex>()

    // 上次整理失败、之后还没有新轮次的记忆库
    private val failed = mutableSetOf<String>()

    private val status = MutableStateFlow<Map<String, MemoryConsolidationStatus>>(emptyMap())

    fun statusOf(memoryId: String): Flow<MemoryConsolidationStatus> =
        status.map { it[memoryId] ?: MemoryConsolidationStatus() }.distinctUntilChanged()

    /** 这个记忆库现在有没有在整理。主动消息要避开，免得两条请求同时打同一个记忆库 */
    fun isRunning(memoryId: String): Boolean = status.value[memoryId]?.running == true

    /** 一轮对话结束：空闲一段时间后整理（一轮对话本身不产生候选，只刷新待整理的块） */
    fun onTurnFinished(conversation: Conversation) = schedule(conversation, newBlock = false)

    /**
     * 压缩产出了一个待整理的块。
     *
     * 新块落地说明内容变了，之前那次失败不再代表现在：清掉失败标记重新排队。
     * 普通一轮对话结束不做这件事，否则整理失败后每聊一句都会再试一遍。
     */
    fun onBlockCreated(conversation: Conversation) = schedule(conversation, newBlock = true)

    private fun schedule(conversation: Conversation, newBlock: Boolean) {
        // 应用不在前台时，聊天生成的前台服务一释放进程就可能被冻结，空闲计时走不完。
        // 所以趁它还在先把保活占住，一直占到这次整理结束
        val hold = if (isAppVisible()) null else keepAlive.acquire()
        scope.launch {
            try {
                val item = worker.pendingOf(conversation)
                if (item == null) {
                    // 块被删掉了（或助手关了记忆）：把先前记下的清掉，
                    // 否则状态里一直挂着一个已经不存在的待整理块
                    forget(conversation.id)
                    return@launch
                }
                markPending(item, newBlock)
                if (!item.automatic) return@launch
                // 不足门槛就到此为止：块先挂着，等下一块来了一起整理。
                // 这里不排定时器——排了也是空转，未整理的块本来就全量注入
                if (readyToRun(item.memoryId)) runAutomatically(item.memoryId)
            } finally {
                hold?.close()
            }
        }
    }

    /** [fork] 是从另一个对话分叉出来的：复制过来的轮次由原对话负责整理，这里不再整理一遍 */
    suspend fun onConversationForked(fork: Conversation) {
        worker.markConsolidated(fork)
    }

    /** 应用被切到后台：之后空闲计时不一定还能走完，攒够块的就现在开始 */
    fun onAppHidden() {
        synchronized(lock) { pending.filterValues { it.hasAutomatic() }.keys.toList() }.forEach(::launchRun)
    }

    /** 用户离开了对话，不会马上再有新消息，攒够块的现在就开始 */
    fun onConversationLeft(conversationId: Uuid) {
        val memoryId = synchronized(lock) {
            pending.entries.firstOrNull { it.value[conversationId]?.automatic == true }?.key
        } ?: return
        launchRun(memoryId)
    }

    /** 应用启动时补上进程被杀前没来得及整理的对话 */
    suspend fun resumePending() {
        // 每个记忆库各查各的：一起查再截断的话，对话少的记忆库会被对话多的挤掉
        worker.memoryIdsWithUpdates().forEach { memoryId ->
            if (mergePending(memoryId, worker.findPending(memoryId)) && readyToRun(memoryId)) {
                restartTimer(memoryId)
            }
        }
    }

    /**
     * 用户刚打开「自动整理」时叫一次：立刻查有没有攒够的块，够就开始。
     *
     * 不然打开开关之后要等下一轮对话结束、或者切一次后台才动，看着像没生效。
     * 顺手清掉失败标记——拨开关是明确的「现在就做」，不该被上一次的失败挡住。
     */
    fun checkNow(memoryId: String) {
        if (status.value[memoryId]?.running == true) return
        synchronized(lock) { failed -= memoryId }
        scope.launch {
            mergePending(memoryId, worker.findPending(memoryId))
            if (readyToRun(memoryId)) runAutomatically(memoryId)
        }
    }

    /** 用户手动整理整个记忆库：先处理所有待整理的对话，再把记忆库清理一遍 */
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
     * 整理这个记忆库下所有待整理的对话。
     *
     * [manual] 时先顺带清理整个记忆库，关了自动整理的助手的对话也算上；一次处理不完就接着整理，直到处理完。
     * 自动整理一次只处理一批，剩下的交给定时器。
     */
    private suspend fun run(
        memoryId: String,
        manual: Boolean,
    ): MemoryConsolidationRun? = synchronized(lock) { runLocks.getOrPut(memoryId) { Mutex() } }.withLock {
        // 失败后不自动重试，免得模型一直出错时每次切走应用、离开对话都再调用一遍；
        // 待整理的内容留着，等下一轮对话结束或用户手动触发
        if (!manual && synchronized(lock) { memoryId in failed }) return null
        // 不足门槛就什么都不做：一块也整理的话，压完切个后台、离开对话都会单独跑一次，
        // 每次都得把整份记忆库重新发一遍。块留着照样全量注入，等下一块来了一起整理
        if (!manual && !readyToRun(memoryId)) return null

        updateStatus(memoryId) { it.copy(running = true) }
        var run: MemoryConsolidationRun? = null
        val hold = keepAlive.acquire()
        try {
            var fullReview = manual
            val finishedAll = withTimeoutOrNull(runTimeout) {
                while (true) {
                    val pass = runOnce(memoryId, pendingOf(memoryId, manual).keys, fullReview)
                    if (pass != null) run = run?.let { it + pass } ?: pass
                    if (pass?.error != null) break
                    // 有对话可能因为超出长度预算被留到下一次，从数据库里再找一遍
                    val automaticLeft = mergePending(memoryId, worker.findPending(memoryId))
                    // 一批没推进任何对话（进度写不进数据库）就停下，否则同一批会一直被交给模型
                    val advanced = pass?.advancedConversations.orEmpty().isNotEmpty()
                    if (!manual || !advanced || pendingOf(memoryId, manual).isEmpty()) {
                        // 剩下的够再跑一次才排定时器，否则排了也是空转
                        if (automaticLeft && readyToRun(memoryId)) restartTimer(memoryId)
                        break
                    }
                    fullReview = false
                }
            } != null
            if (!finishedAll) {
                // 超时也记成失败：不记的话，下次切后台、离开对话又自动跑一遍，
                // 同样的内容整批重发。已经跑完的块在整理器那边各自盖过章了，不会重做
                synchronized(lock) { failed += memoryId }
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

    // 整理一批，失败时记下来并返回带 error 的结果；整理完的对话从待整理列表里拿掉，有剩下的由调用方重新找
    private suspend fun runOnce(
        memoryId: String,
        ids: Set<Uuid>,
        fullReview: Boolean,
    ): MemoryConsolidationRun? {
        val started = TimeSource.Monotonic.markNow()
        val result = try {
            worker.consolidate(memoryId, ids, fullReview)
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
            } else {
                failed -= memoryId
                pending[memoryId] = pending[memoryId].orEmpty() - ids
            }
        }
        return result
    }

    private fun pendingOf(memoryId: String, manual: Boolean): Map<Uuid, PendingMemoryConversation> =
        synchronized(lock) { pending[memoryId].orEmpty().filterValues { manual || it.automatic } }

    /** 待整理的块够不够自动整理一次；不够就先挂着，等下一块来了一起整理 */
    private fun readyToRun(memoryId: String): Boolean =
        pendingOf(memoryId, manual = false).values.sumOf { it.blocks } >= minPendingBlocks

    // 一次整理只能处理一批，剩下的等 [idleDelay] 再跑，免得连着把服务商打满
    private fun restartTimer(memoryId: String) {
        val timer = scope.launch(start = CoroutineStart.LAZY) {
            delay(idleDelay)
            // 整理开始时会取消还在等的定时器，先把自己摘出来，免得被自己取消
            val self = currentCoroutineContext().job
            synchronized(lock) { if (timers[memoryId] === self) timers.remove(memoryId) }
            runAutomatically(memoryId)
        }
        synchronized(lock) { timers.put(memoryId, timer) }?.cancel()
        timer.start()
    }

    private fun cancelTimer(memoryId: String) {
        synchronized(lock) { timers.remove(memoryId) }?.cancel()
    }

    /** 这个对话已经没有待整理的块了：把它从记录里摘掉，并重算受影响记忆库的计数 */
    private fun forget(conversationId: Uuid) {
        val left = mutableMapOf<String, Map<Uuid, PendingMemoryConversation>>()
        synchronized(lock) {
            for ((memoryId, items) in pending) {
                if (conversationId !in items) continue
                val remaining = items - conversationId
                pending[memoryId] = remaining
                left[memoryId] = remaining
            }
        }
        for ((memoryId, items) in left) {
            updateStatus(memoryId) {
                it.copy(
                    pendingBlocks = items.values.sumOf { item -> item.blocks },
                    pendingTurns = items.values.sumOf { item -> item.turns },
                )
            }
        }
    }

    private fun markPending(item: PendingMemoryConversation, newBlock: Boolean) {
        if (newBlock) synchronized(lock) { failed -= item.memoryId }
        mergePending(item.memoryId, listOf(item))
    }

    /**
     * 把 [items] 并进待整理列表，返回这个记忆库现在是否有要自动整理的对话。
     *
     * 不能整个换掉：[items] 是从数据库查出来的，查询期间结束的轮次不在里面，换掉会把它们刚记下的待整理弄丢。
     */
    private fun mergePending(memoryId: String, items: List<PendingMemoryConversation>): Boolean {
        val conversations = synchronized(lock) {
            (pending[memoryId].orEmpty() + items.associateBy { it.conversationId })
                .also { pending[memoryId] = it }
        }
        updateStatus(memoryId) {
            it.copy(
                pendingBlocks = conversations.values.sumOf { item -> item.blocks },
                pendingTurns = conversations.values.sumOf { item -> item.turns },
            )
        }
        return conversations.hasAutomatic()
    }

    private fun Map<Uuid, PendingMemoryConversation>.hasAutomatic() = values.any { it.automatic }

    private fun updateStatus(memoryId: String, transform: (MemoryConsolidationStatus) -> MemoryConsolidationStatus) {
        status.update { it + (memoryId to transform(it[memoryId] ?: MemoryConsolidationStatus())) }
    }
}
