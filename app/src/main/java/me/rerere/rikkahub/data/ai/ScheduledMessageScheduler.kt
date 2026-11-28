package me.rerere.rikkahub.data.ai

import android.content.Context
import android.util.Log
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import java.util.concurrent.TimeUnit
import me.rerere.rikkahub.service.ScheduledMessageWorker

private const val TAG = "ScheduledMessage"

/** 超过这么久还没送出去的纸条直接丢掉：隔了两天的「该起床啦」没有意义 */
private const val STALE_AFTER_MS = 12 * 60 * 60 * 1000L

/** 撞车推迟的步长与次数上限 */
internal const val SCHEDULE_RETRY_MINUTES = 5L
internal const val SCHEDULE_MAX_ATTEMPTS = 3

/** 到点时间相差不超过这么多分钟的纸条合成一次投递：分开发就是同一件事连着说两遍 */
internal const val SCHEDULE_MERGE_WINDOW_MINUTES = 5L

/**
 * 待发纸条的排期。
 *
 * 和随机主动消息用两套任务名，互不覆盖：随机那个每次触发会 REPLACE 自己的槽，
 * 纸条要是共用同一个槽，用户随便说句话就把约好的时间冲掉了。
 */
class ScheduledMessageScheduler(private val context: Context) {

    private val workManager get() = WorkManager.getInstance(context)

    /** 排一条。已经排过的同名任务按 [policy] 处理 */
    fun enqueue(message: ScheduledMessage, policy: ExistingWorkPolicy = ExistingWorkPolicy.REPLACE) {
        val delay = (message.dueAtMs - System.currentTimeMillis()).coerceAtLeast(0)
        val request = OneTimeWorkRequestBuilder<ScheduledMessageWorker>()
            .setInitialDelay(delay, TimeUnit.MILLISECONDS)
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()
            )
            .setInputData(workDataOf(ScheduledMessageWorker.KEY_ID to message.id))
            .build()
        workManager.enqueueUniqueWork(workName(message.id), policy, request)
    }

    /**
     * 撞车：往后挪一个步长再试。
     *
     * 次数用尽返回 null，由调用方把这条从清单里删掉——这里不 cancel 自己：
     * 该方法是在 worker 里被调用的，撤掉同名任务等于把正在跑的这一轮掐了。
     */
    fun postpone(message: ScheduledMessage, nowMs: Long = System.currentTimeMillis()): ScheduledMessage? {
        if (message.attempts >= SCHEDULE_MAX_ATTEMPTS) return null
        val next = message.copy(
            dueAtMs = nowMs + SCHEDULE_RETRY_MINUTES * 60 * 1000,
            attempts = message.attempts + 1,
        )
        enqueue(next)
        return next
    }

    fun cancel(id: String) {
        workManager.cancelUniqueWork(workName(id))
    }

    /**
     * 启动时对账：系统任务可能在强制停止后被清掉，而清单还在。
     *
     * 用 KEEP 而不是 REPLACE：还活着的那条不能被重置，否则每次开应用都往后推。
     */
    suspend fun reconcile(store: ScheduledMessageStore) {
        val now = System.currentTimeMillis()
        store.dropStale(now, STALE_AFTER_MS)
        store.all().forEach { message ->
            runCatching { enqueue(message, ExistingWorkPolicy.KEEP) }
                .onFailure { Log.w(TAG, "reconcile ${message.id} failed", it) }
        }
    }

    private fun workName(id: String) = "scheduled-message:$id"
}
