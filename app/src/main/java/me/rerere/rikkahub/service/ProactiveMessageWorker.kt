package me.rerere.rikkahub.service

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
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
        // 按记忆库排任务：同库的助手共用一套开关和间隔，各排一份只会在同一段时间里响好几次。
        // 升级前留下的旧任务带的是助手 id，这里读不到就直接作废——新版本启动时会按库重排
        val memoryId = inputData.getString(KEY_MEMORY_ID) ?: return Result.success()
        get<ProactiveMessageScheduler>().onTriggered(memoryId)
        return Result.success()
    }

    companion object {
        const val KEY_MEMORY_ID = "memory_id"
    }
}
