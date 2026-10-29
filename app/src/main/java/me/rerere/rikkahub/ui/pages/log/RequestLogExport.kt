package me.rerere.rikkahub.ui.pages.log

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.annotation.WorkerThread
import me.rerere.common.android.LogEntry
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 请求日志导出：把 RequestLog 的 requestBody 落盘，方便拷到电脑上做逐字节 diff。
 *
 * 日志本身只在内存里（见 Logging.kt），杀进程就没了，所以这里是唯一的持久化出口。
 */
private const val EXPORT_DIR_NAME = "RikkaHub-logs"

private val MODEL_REGEX = Regex("\"model\"\\s*:\\s*\"([^\"]{1,80})\"")
private val ROLE_REGEX = Regex("\"role\"\\s*:")

data class RequestLogExportResult(
    val pathHint: String,
    val fileCount: Int,
)

@WorkerThread
fun exportRequestLogs(context: Context, logs: List<LogEntry.RequestLog>): RequestLogExportResult {
    val items = logs.sortedBy { it.timestamp }.mapNotNull { log ->
        log.requestBody?.let { body -> log to body }
    }
    if (items.isEmpty()) throw IOException("没有可导出的请求体")

    val stamp = SimpleDateFormat("MMdd-HHmmss", Locale.US).format(Date())
    val manifest = StringBuilder()
    manifest.appendLine("# RikkaHub 请求日志导出 $stamp")
    manifest.appendLine("# 每份请求体单独一个 .json，编号即时间顺序")
    manifest.appendLine("# seq  time    status  chars   msgs  model  file")

    items.forEachIndexed { index, (log, body) ->
        val seq = (index + 1).toString().padStart(2, '0')
        val time = SimpleDateFormat("HHmmss", Locale.US).format(Date(log.timestamp))
        val status = log.responseCode?.toString() ?: "-"
        val model = MODEL_REGEX.find(body)?.groupValues?.get(1) ?: "-"
        val msgs = ROLE_REGEX.findAll(body).count()
        val fileName = "req-$seq-$time-$status.json"
        writeText(context, fileName, body)
        manifest.appendLine("$seq    $time   $status   ${body.length}  $msgs  $model  $fileName")
    }

    val manifestName = "manifest-$stamp.txt"
    writeText(context, manifestName, manifest.toString())
    return RequestLogExportResult(
        pathHint = exportPathHint(context),
        fileCount = items.size + 1,
    )
}

fun exportPathHint(context: Context): String = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
    "Download/$EXPORT_DIR_NAME"
} else {
    "Android/data/${context.packageName}/files/Download/$EXPORT_DIR_NAME"
}

private fun writeText(context: Context, fileName: String, content: String) {
    val bytes = content.toByteArray(Charsets.UTF_8)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeTypeOf(fileName))
            put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/$EXPORT_DIR_NAME")
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("无法创建文件：$fileName")
        resolver.openOutputStream(uri)?.use { it.write(bytes) }
            ?: throw IOException("无法写入文件：$fileName")
    } else {
        // Android 9 及以下不申请存储权限，写应用外部目录（adb pull 同样可读）
        val dir = File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), EXPORT_DIR_NAME)
        if (!dir.exists() && !dir.mkdirs()) throw IOException("无法创建目录：${dir.absolutePath}")
        File(dir, fileName).writeBytes(bytes)
    }
}

private fun mimeTypeOf(fileName: String): String =
    if (fileName.endsWith(".json")) "application/json" else "text/plain"
