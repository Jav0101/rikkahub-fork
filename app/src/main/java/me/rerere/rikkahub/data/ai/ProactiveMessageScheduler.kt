package me.rerere.rikkahub.data.ai

import android.content.Context
import android.util.Log
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import java.time.Duration
import java.time.LocalTime
import kotlin.random.Random
import kotlin.uuid.Uuid
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.event.AppEvent
import me.rerere.rikkahub.data.event.AppEventBus
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.repository.memoryId
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.service.ProactiveMessageWorker

private const val TAG = "ProactiveMessage"

/** 不做上下限校验，但算术上得有个天花板，免得 delay 溢出 */
private const val MAX_INTERVAL_MINUTES = 7 * 24 * 60

/** 用户最近发言不到这么多分钟就不打扰：硬闸门，不交给模型自己判断 */
internal const val PROACTIVE_USER_IDLE_MINUTES = 5L

/** 最近活跃的那个窗口超过这么久没碰过，整个库就不再开口：三天前的对话突然冒一句像闹鬼 */
internal const val PROACTIVE_TARGET_MAX_IDLE_MINUTES = 3L * 24 * 60

/** 一次触发的间隔配置。用户改了 N/M 就用它判断要不要重排 */
internal data class ProactiveSchedule(
    val minMinutes: Int,
    val maxMinutes: Int,
) {
    /** 每次触发后在区间里抽一个，均匀分布 */
    fun nextDelayMinutes(random: Random = Random.Default): Long {
        val low = minMinutes.coerceIn(1, MAX_INTERVAL_MINUTES)
        val high = maxMinutes.coerceIn(low, MAX_INTERVAL_MINUTES)
        return if (low == high) low.toLong() else random.nextLong(low.toLong(), high + 1L)
    }

    companion object {
        fun of(assistant: Assistant) = ProactiveSchedule(
            minMinutes = assistant.proactiveIntervalMinutes,
            maxMinutes = assistant.proactiveIntervalMaxMinutes,
        )
    }
}

/**
 * 安排主动消息的触发：每个记忆库一条倒计时，每隔 N~M 分钟（随机）叫一次模型，问它要不要开口。
 *
 * 排期交给 WorkManager 的一次性任务，跑完自己排下一次。这样进程被杀、手机重启之后
 * 都还能接上，也不需要一直挂着前台服务。
 *
 * 为什么是"每个库一条"而不是"每个助手一条"：同库的助手开关和间隔是同步的，
 * 各排一份只会在同一段时间里响好几次。而消息投给库里最近活跃的那个窗口，
 * 由那个窗口的助手开口——人在跟谁聊，就是谁可能插一句。
 *
 * 不看对话是否沉默——周期到了就问，说不说是模型的事。
 */
class ProactiveMessageScheduler(
    private val context: Context,
    private val scope: CoroutineScope,
    private val settingsStore: SettingsStore,
    private val chatService: ChatService,
    private val appEventBus: AppEventBus,
) {
    private val workManager get() = WorkManager.getInstance(context)

    // 上一次同步时的配置，用来分辨"进程刚起来"和"用户真的改了设置"。键是记忆库
    private var known: Map<String, ProactiveSchedule> = emptyMap()
    private var started = false

    /** 应用启动时叫一次：补上被强杀/重启后丢掉的任务，之后跟着设置变化走 */
    fun start() {
        if (started) return
        started = true
        scope.launch {
            settingsStore.settingsFlow
                .map { it.proactiveLibraries() }
                .distinctUntilChanged()
                .collect { sync(it) }
        }
        // 用户每说一句话，倒计时就重新起算：间隔是「安静多久之后才打扰」，
        // 不是「两次触发之间隔多久」，不然刚聊完十几分钟就被问一句
        scope.launch {
            appEventBus.events.collect { event ->
                if (event is AppEvent.UserMessageSent) restartCountdown(event.assistantId)
            }
        }
    }

    /** 用户刚开口：把待定的那次推到重新抽的间隔之后。只重排，不调模型，也不看免打扰 */
    private fun restartCountdown(assistantId: Uuid) {
        val assistant = settingsStore.settingsFlow.value.assistants
            .find { it.id == assistantId } ?: return
        if (!assistant.enableProactiveMessage) return
        // 排的是整个库的那条倒计时：跟谁说话都算"这个库刚被用过"
        enqueue(assistant.memoryId, ProactiveSchedule.of(assistant), ExistingWorkPolicy.REPLACE)
    }

    /** Worker 到点：判断免打扰、跑一次，然后排下一次 */
    suspend fun onTriggered(memoryId: String) {
        val settings = settingsStore.awaitLoaded()
        // 同库的开关是同步的；取开着的那一个，既能拿到参数，也兼容同步之前的旧数据
        val assistant = settings.assistants
            .filter { it.memoryId == memoryId }
            .firstOrNull { it.enableProactiveMessage }
        if (assistant == null) {
            cancel(memoryId)
            return
        }
        val schedule = ProactiveSchedule.of(assistant)
        val now = LocalTime.now()
        val window = assistant.dndWindow()
        if (window != null) {
            if (isInDnd(now, window.first, window.second)) {
                // 免打扰期间不打扰，但也不能让链条断掉：排到结束后再错开一个间隔
                val delay = minutesUntilDndEnd(now, window.first, window.second) + schedule.nextDelayMinutes()
                enqueue(memoryId, schedule, ExistingWorkPolicy.REPLACE, delay)
                return
            }
            // 免打扰刚结束：把这一轮重新锚到结束时刻上再等一个间隔。
            // 系统在深度休眠时会把定时任务压到设备醒来才执行，那时早就过了免打扰，
            // 只看「现在在不在免打扰里」会让它当场补发——用户设的间隔就白设了
            val cooldown = dndCooldownMinutes(now, window.first, window.second, schedule)
            if (cooldown != null) {
                enqueue(memoryId, schedule, ExistingWorkPolicy.REPLACE, cooldown)
                return
            }
        }
        try {
            chatService.proactiveTick(memoryId)
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Log.w(TAG, "Proactive tick failed for $memoryId", e)
        } finally {
            enqueue(memoryId, schedule, ExistingWorkPolicy.REPLACE, schedule.nextDelayMinutes())
        }
    }

    private fun sync(enabled: Map<String, ProactiveSchedule>) {
        // 关掉的取消任务
        (known.keys - enabled.keys).forEach(::cancel)
        enabled.forEach { (memoryId, schedule) ->
            val previous = known[memoryId]
            when {
                // 进程刚起来：已经排好的别重置，否则每次开应用都会把倒计时推后
                previous == null -> enqueue(memoryId, schedule, ExistingWorkPolicy.KEEP)
                previous != schedule -> enqueue(memoryId, schedule, ExistingWorkPolicy.REPLACE)
                else -> Unit
            }
        }
        known = enabled
    }

    private fun enqueue(
        memoryId: String,
        schedule: ProactiveSchedule,
        policy: ExistingWorkPolicy,
        delayMinutes: Long = schedule.nextDelayMinutes(),
    ) {
        val request = OneTimeWorkRequestBuilder<ProactiveMessageWorker>()
            .setInitialDelay(delayMinutes, java.util.concurrent.TimeUnit.MINUTES)
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()
            )
            .setInputData(workDataOf(ProactiveMessageWorker.KEY_MEMORY_ID to memoryId))
            .build()
        workManager.enqueueUniqueWork(workName(memoryId), policy, request)
    }

    private fun cancel(memoryId: String) {
        workManager.cancelUniqueWork(workName(memoryId))
    }

    private fun workName(memoryId: String) = "proactive-lib:$memoryId"
}

/** 免打扰：支持跨零点；起止相同视为没开 */
internal fun isInDnd(now: LocalTime, start: LocalTime, end: LocalTime): Boolean = when {
    start == end -> false
    start < end -> now >= start && now < end
    else -> now >= start || now < end
}

/** 离免打扰结束还有多少分钟，已经过了就按明天算 */
internal fun minutesUntilDndEnd(now: LocalTime, start: LocalTime, end: LocalTime): Long {
    if (!isInDnd(now, start, end)) return 0
    // 向上取整：只剩 30 秒也要算 1 分钟。截断成 0 会被当成「已经结束了」，
    // 于是排到明天同一时刻，当天那次就凭空少掉
    val seconds = Duration.between(now, end).toSeconds()
    val today = if (seconds > 0) (seconds + 59) / 60 else seconds / 60
    return if (today > 0) today else today + 24 * 60
}

/**
 * 距离上一次免打扰结束过了多少分钟；正在免打扰里、或者免打扰没开时返回 null。
 *
 * 只在「结束之后、下次开始之前」那一段有意义，跨零点的窗口也照样算得对。
 */
internal fun minutesSinceDndEnd(now: LocalTime, start: LocalTime, end: LocalTime): Long? {
    if (start == end || isInDnd(now, start, end)) return null
    val seconds = now.toSecondOfDay() - end.toSecondOfDay()
    val forward = ((seconds.toLong() % 86400) + 86400) % 86400
    return forward / 60
}

/**
 * 免打扰刚结束时这一轮要推迟多少分钟；不需要推迟时返回 null。
 *
 * 判据是「结束到现在还没满一个最短间隔」——那种情况下，这一轮应该被当成从结束时刻起算，
 * 而不是从被唤醒的那一刻起算。只在真有睡眠延迟时才会命中，正常准点触发的链条不会走到这里。
 */
internal fun dndCooldownMinutes(
    now: LocalTime,
    start: LocalTime,
    end: LocalTime,
    schedule: ProactiveSchedule,
): Long? {
    val sinceEnd = minutesSinceDndEnd(now, start, end) ?: return null
    if (sinceEnd >= schedule.minMinutes) return null
    return (schedule.nextDelayMinutes() - sinceEnd).takeIf { it > 0 }
}

/** 免打扰的两端；任一端解析不了或起止相同，就当没开 */
internal fun Assistant.dndWindow(): Pair<LocalTime, LocalTime>? {
    val start = runCatching { LocalTime.parse(proactiveDndStart) }.getOrNull() ?: return null
    val end = runCatching { LocalTime.parse(proactiveDndEnd) }.getOrNull() ?: return null
    return if (start == end) null else start to end
}

/**
 * 这个窗口现在能不能开口。
 *
 * 两个方向都得挡：刚说过话不打扰（人可能还在这个对话里），太久没动静也不打扰
 * （三天没碰过的对话，突然冒一句像闹鬼）。都不交给模型判断——它看不到"对方正在输入"。
 */
internal fun proactiveIdleAllows(idleMinutes: Long): Boolean =
    idleMinutes >= PROACTIVE_USER_IDLE_MINUTES && idleMinutes < PROACTIVE_TARGET_MAX_IDLE_MINUTES

/** 每个记忆库一条倒计时。键是记忆库，同库的助手共用一套开关和间隔 */
internal fun Settings.proactiveLibraries(): Map<String, ProactiveSchedule> =
    assistants.groupBy { it.memoryId }
        .mapNotNull { (memoryId, group) ->
            // 同步之后同库的开关是一致的，取谁问都一样；取开着的那一个是为了兼容同步之前的旧数据
            val source = group.firstOrNull { it.enableProactiveMessage } ?: return@mapNotNull null
            memoryId to ProactiveSchedule.of(source)
        }
        .toMap()
