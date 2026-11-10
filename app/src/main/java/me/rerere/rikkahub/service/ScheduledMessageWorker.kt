package me.rerere.rikkahub.service

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import me.rerere.rikkahub.data.ai.ScheduledMessageStore
import org.koin.core.component.KoinComponent
import org.koin.core.component.get

/**
 * 定时纸条到点。和主动消息的 worker 分开：那条链是"响完再排下一次"，这条是一次性的。
 *
 * 永远返回 success：失败重试由 [ChatService.deliverScheduledMessage] 自己安排，
 * 用 WorkManager 的退避重试会在"正在生成"这种本来就要跳过的情况下反复打请求。
 */
class ScheduledMessageWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params), KoinComponent {

    override suspend fun doWork(): Result {
        val id = inputData.getString(KEY_ID) ?: return Result.success()
        // 先确认这张纸条还在：用户可能已经取消了，任务还没来得及撤
        if (get<ScheduledMessageStore>().find(id) == null) return Result.success()
        get<ChatService>().deliverScheduledMessage(id)
        return Result.success()
    }

    companion object {
        const val KEY_ID = "scheduled_message_id"
    }
}
