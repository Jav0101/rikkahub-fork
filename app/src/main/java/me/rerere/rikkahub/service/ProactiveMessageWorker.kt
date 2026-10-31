package me.rerere.rikkahub.service

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import kotlin.uuid.Uuid
import me.rerere.rikkahub.data.ai.ProactiveMessageScheduler
import org.koin.core.component.KoinComponent
import org.koin.core.component.get

/**
 * 主动消息的定时任务。WorkManager 到点后跑一次，做完由 [ProactiveMessageScheduler] 排下一次。
 *
 * 永远返回 success：失败也不重试。重试会在"生成中"这种本来就要跳过的情况下反复打请求，
 * 而正常的节奏是下一次按间隔再来。
 */
class ProactiveMessageWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params), KoinComponent {

    override suspend fun doWork(): Result {
        val raw = inputData.getString(KEY_ASSISTANT_ID) ?: return Result.success()
        val assistantId = runCatching { Uuid.parse(raw) }.getOrNull() ?: return Result.success()
        get<ProactiveMessageScheduler>().onTriggered(assistantId)
        return Result.success()
    }

    companion object {
        const val KEY_ASSISTANT_ID = "assistant_id"
    }
}
