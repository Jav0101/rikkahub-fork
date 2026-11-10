package me.rerere.rikkahub.data.ai

import android.content.Context
import android.util.Log
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

private const val TAG = "ScheduledMessage"

/** 待发清单最多留几条：给模型一个上限，不然它能把自己排成一个日程本 */
internal const val MAX_SCHEDULED_MESSAGES_PER_MEMORY = 5

/**
 * 待发纸条的落盘存储。
 *
 * 一个 JSON 文件装全部记忆库的纸条，读取时按 memoryId 过滤——按库分文件的话，
 * 投递时跨助手查找要多读好几次盘，而这张表本来就只有个位数行。
 */
class ScheduledMessageStore(private val context: Context) {

    private val mutex = Mutex()
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val file: File get() = File(context.filesDir, FILE_NAME)

    suspend fun all(): List<ScheduledMessage> = mutex.withLock { read() }

    suspend fun ofMemory(memoryId: String): List<ScheduledMessage> =
        all().filter { it.memoryId == memoryId }.sortedBy { it.dueAtMs }

    suspend fun find(id: String): ScheduledMessage? = all().firstOrNull { it.id == id }

    suspend fun upsert(message: ScheduledMessage) = mutex.withLock {
        val current = read().filterNot { it.id == message.id }
        write(current + message)
    }

    suspend fun remove(id: String) = mutex.withLock {
        val current = read()
        val remaining = current.filterNot { it.id == id }
        if (remaining.size != current.size) write(remaining)
    }

    /** 丢掉已经过期太久的：进程被停了好几天，再补发一条过期的早安没有意义 */
    suspend fun dropStale(nowMs: Long, maxAgeMs: Long) = mutex.withLock {
        val current = read()
        val remaining = current.filterNot { it.dueAtMs < nowMs - maxAgeMs }
        if (remaining.size != current.size) {
            Log.i(TAG, "drop ${current.size - remaining.size} stale scheduled messages")
            write(remaining)
        }
    }

    private suspend fun read(): List<ScheduledMessage> = withContext(Dispatchers.IO) {
        val f = file
        if (!f.exists()) return@withContext emptyList()
        runCatching { json.decodeFromString<List<ScheduledMessage>>(f.readText()) }
            .getOrElse {
                // 文件坏了就当没有：留着一个解不开的文件，之后每次读写都会炸
                Log.w(TAG, "scheduled messages unreadable, resetting", it)
                emptyList()
            }
    }

    private suspend fun write(messages: List<ScheduledMessage>) = withContext(Dispatchers.IO) {
        runCatching {
            file.parentFile?.mkdirs()
            // 先写临时文件再改名：写到一半被杀掉不会留下半截 JSON
            val temp = File(file.parentFile, "$FILE_NAME.tmp")
            temp.writeText(json.encodeToString(messages))
            if (!temp.renameTo(file)) {
                temp.copyTo(file, overwrite = true)
                temp.delete()
            }
        }.onFailure { Log.w(TAG, "write scheduled messages failed", it) }
        Unit
    }

    private companion object {
        const val FILE_NAME = "scheduled_messages.json"
    }
}
