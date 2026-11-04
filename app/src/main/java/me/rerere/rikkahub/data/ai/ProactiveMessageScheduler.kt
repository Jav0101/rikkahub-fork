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
import kotlin.time.Instant
import kotlin.uuid.Uuid
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import me.rerere.ai.core.MessageRole
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.event.AppEvent
import me.rerere.rikkahub.data.event.AppEventBus
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.service.ProactiveMessageWorker

private const val TAG = "ProactiveMessage"

/** 不做上下限校验，但算术上得有个天花板，免得 delay 溢出 */
private const val MAX_INTERVAL_MINUTES = 7 * 24 * 60

/** 用户最近发言不到这么多分钟就不打扰：硬闸门，不交给模型自己判断 */
internal const val PROACTIVE_USER_IDLE_MINUTES = 5L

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
 * 安排主动消息的触发：每隔 N~M 分钟（随机）叫一次模型，问它要不要开口。
 *
 * 排期交给 WorkManager 的一次性任务，跑完自己排下一次。这样进程被杀、手机重启之后
 * 都还能接上，也不需要一直挂着前台服务。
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

    // 上一次同步时的配置，用来分辨"进程刚起来"和"用户真的改了设置"
    private var known: Map<Uuid, ProactiveSchedule> = emptyMap()
    private var started = false

    /** 应用启动时叫一次：补上被强杀/重启后丢掉的任务，之后跟着设置变化走 */
    fun start() {
        if (started) return
        started = true
        scope.launch {
            settingsStore.settingsFlow
                .map { settings ->
                    settings.assistants
                        .filter { it.enableProactiveMessage }
                        .associate { it.id to ProactiveSchedule.of(it) }
                }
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
        enqueue(assistantId, ProactiveSchedule.of(assistant), ExistingWorkPolicy.REPLACE)
    }

    /** Worker 到点：判断免打扰、跑一次，然后排下一次 */
    suspend fun onTriggered(assistantId: Uuid) {
        val assistant = settingsStore.awaitLoaded().assistants.find { it.id == assistantId }
        if (assistant == null || !assistant.enableProactiveMessage) {
            cancel(assistantId)
            return
        }
        val schedule = ProactiveSchedule.of(assistant)
        val now = LocalTime.now()
        val window = assistant.dndWindow()
        if (window != null && isInDnd(now, window.first, window.second)) {
            // 免打扰期间不打扰，但也不能让链条断掉：排到结束后再错开一个间隔
            val delay = minutesUntilDndEnd(now, window.first, window.second) + schedule.nextDelayMinutes()
            enqueue(assistantId, schedule, ExistingWorkPolicy.REPLACE, delay)
            return
        }
        try {
            chatService.proactiveTick(assistantId)
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Log.w(TAG, "Proactive tick failed for $assistantId", e)
        } finally {
            enqueue(assistantId, schedule, ExistingWorkPolicy.REPLACE, schedule.nextDelayMinutes())
        }
    }

    private fun sync(enabled: Map<Uuid, ProactiveSchedule>) {
        // 关掉的取消任务
        (known.keys - enabled.keys).forEach(::cancel)
        enabled.forEach { (id, schedule) ->
            val previous = known[id]
            when {
                // 进程刚起来：已经排好的别重置，否则每次开应用都会把倒计时推后
                previous == null -> enqueue(id, schedule, ExistingWorkPolicy.KEEP)
                previous != schedule -> enqueue(id, schedule, ExistingWorkPolicy.REPLACE)
                else -> Unit
            }
        }
        known = enabled
    }

    private fun enqueue(
        assistantId: Uuid,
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
            .setInputData(workDataOf(ProactiveMessageWorker.KEY_ASSISTANT_ID to assistantId.toString()))
            .build()
        workManager.enqueueUniqueWork(workName(assistantId), policy, request)
    }

    private fun cancel(assistantId: Uuid) {
        workManager.cancelUniqueWork(workName(assistantId))
    }

    private fun workName(assistantId: Uuid) = "proactive:$assistantId"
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
    val today = Duration.between(now, end).toMinutes()
    return if (today > 0) today else today + 24 * 60
}

/** 免打扰的两端；任一端解析不了或起止相同，就当没开 */
internal fun Assistant.dndWindow(): Pair<LocalTime, LocalTime>? {
    val start = runCatching { LocalTime.parse(proactiveDndStart) }.getOrNull() ?: return null
    val end = runCatching { LocalTime.parse(proactiveDndEnd) }.getOrNull() ?: return null
    return if (start == end) null else start to end
}

/**
 * 用户最近一次发言距今多少分钟；没有任何用户消息时返回 null。
 *
 * 传进来的是候选对话列表而不是单个对话：人可能在另一个对话里正聊着，这边的定时器
 * 同样不该冒出来。每个对话只取最后一条用户消息，不用扫全部历史。
 */
internal fun List<Conversation>.minutesSinceLatestUserMessage(
    now: Instant,
    timeZone: TimeZone,
): Long? = mapNotNull { conversation ->
    conversation.messageNodes
        .lastOrNull { it.currentMessage.role == MessageRole.USER }
        ?.currentMessage
        ?.createdAt
}.maxOrNull()?.let { (now - it.toInstant(timeZone)).inWholeMinutes }
