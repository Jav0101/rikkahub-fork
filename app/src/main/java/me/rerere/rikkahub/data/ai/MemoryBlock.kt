package me.rerere.rikkahub.data.ai

import me.rerere.common.android.Logging
import me.rerere.rikkahub.data.model.MemoryFile
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.MemoryWriteResult
import me.rerere.rikkahub.data.skills.SkillFrontmatterParser
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private const val TAG = "MemoryBlock"

private val STATUS_LINE = Regex("(?m)^status:.*$")

private val BLOCK_NAME_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd-HHmmss")

/**
 * 压缩块：一次压缩产出一个文件，里面是摘要正文 + 它覆盖了哪段对话。
 *
 * 生命周期的全部信息都在这个文件上：
 * - `pending`：还没被做梦提炼过，会注入系统提示词
 * - `digested`：已经提炼成 recall 条目，不再注入（文件留着当日记看）
 *
 * 升级前写下的按天日记（`/diary/2026-10-29.md`）没有 `status`，一律当成 `digested`：
 * 它们本来就已经被老逻辑整理过了，不能因为升级就把历史重新消化一遍。
 */
data class MemoryBlock(
    val path: String,
    val name: String,
    val status: Status,
    /** 产出这个块的对话；老的按天日记没有 */
    val conversationId: String?,
    /** 覆盖范围的起止（epoch millis），做梦靠它回原文里挑消息 */
    val fromMs: Long?,
    val toMs: Long?,
    val summary: String,
) {
    enum class Status { PENDING, DIGESTED }

    val isPending: Boolean get() = status == Status.PENDING

    /** 块归属的日期：有覆盖范围时用结束那天，老日记用文件名里的日期 */
    val date: LocalDate
        get() = toMs?.let { Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()).toLocalDate() }
            ?: runCatching { LocalDate.parse(name.take(10)) }.getOrDefault(LocalDate.MIN)

    companion object {
        /**
         * 从记忆文件解析出块。[file] 不是日记目录下的文件时返回 null。
         *
         * 没写 `status` 的老日记也返回一个块（已整理、无覆盖范围），
         * 这样它还能当锚点用，行为跟升级前一致。
         */
        fun parse(file: MemoryFile): MemoryBlock? {
            if (MemoryFile.diaryDateOf(file.path) == null) return null
            val name = file.path.substringAfterLast('/').removeSuffix(".md")
            val status = when (file.meta("status")?.lowercase()) {
                "pending" -> Status.PENDING
                "digested" -> Status.DIGESTED
                null -> Status.DIGESTED
                else -> Status.DIGESTED
            }
            return MemoryBlock(
                path = file.path,
                name = name,
                status = status,
                conversationId = file.meta("conversation"),
                fromMs = file.metaLong("fromMs"),
                toMs = file.metaLong("toMs"),
                summary = file.body.trim(),
            )
        }

        /**
         * 落一个待整理的新块，返回它。文件名是「日期-时分秒」，重名时往后加序号。
         *
         * 正文只放摘要，元信息全部在 frontmatter 里：日期用 epoch millis 存，
         * 避免 YAML 把 `2026-10-29T14:30:12` 解析成日期对象导致读回来是 null。
         */
        suspend fun create(
            repository: MemoryRepository,
            memoryId: String,
            conversationId: String,
            fromMs: Long,
            toMs: Long,
            summary: String,
            now: LocalDateTime = LocalDateTime.now(),
        ): MemoryBlock {
            val name = uniqueName(repository, memoryId, now)
            val path = MemoryFile.blockPathOf(name)
            val content = SkillFrontmatterParser.compose(
                linkedMapOf(
                    "name" to name,
                    "status" to Status.PENDING.name.lowercase(),
                    "conversation" to conversationId,
                    "fromMs" to fromMs,
                    "toMs" to toMs,
                ),
                summary.trim(),
            )
            val result = repository.writeFile(memoryId, path, content, MemoryRepository.NEW_FILE_VERSION)
            check(result is MemoryWriteResult.Success) { "failed to write $path: $result" }
            return MemoryBlock(
                path = path,
                name = name,
                status = Status.PENDING,
                conversationId = conversationId,
                fromMs = fromMs,
                toMs = toMs,
                summary = summary.trim(),
            )
        }

        private suspend fun uniqueName(
            repository: MemoryRepository,
            memoryId: String,
            now: LocalDateTime,
        ): String {
            val base = now.format(BLOCK_NAME_FORMAT)
            var candidate = base
            var suffix = 2
            while (repository.getFile(memoryId, MemoryFile.blockPathOf(candidate)) != null) {
                candidate = "$base-$suffix"
                suffix++
            }
            return candidate
        }
    }
}

/**
 * 把块标成已整理。
 *
 * 只改 frontmatter 那一行，正文一个字不动——正文是给人看的日记，
 * 改状态不该让它跟着变版本。失败只记日志：块留在待整理，下次会重做一遍，
 * 顶多多几条重复的 recall 条目，比把内容弄丢好。
 */
suspend fun markBlockDigested(repository: MemoryRepository, memoryId: String, block: MemoryBlock) {
    if (!block.isPending) return
    val file = repository.getFile(memoryId, block.path) ?: return
    val updated = file.content.replaceFirst(STATUS_LINE, "status: digested")
    if (updated == file.content) return
    runCatching {
        repository.writeFile(memoryId, block.path, updated, file.version)
    }.onFailure { Logging.log(TAG, "mark digested ${block.path}: $it") }
}

/** 待整理的块，按覆盖范围的时间正序 */
fun List<MemoryBlock>.pendingBlocks(): List<MemoryBlock> =
    filter { it.isPending }.sortedBy { it.fromMs ?: 0L }

/**
 * 锚点：给模型当「上次讲到哪」的参照，取「今天之前最近一天」和「今天」的已整理块。
 *
 * 跟升级前的规则一致（那时是 baseline + 今天的那篇），只是从「按天一篇」换成了「按块」：
 * - 锚到「今天之前最近一天」，而不是「最近一天」：今天如果整晚都在整理，按「最近一天」
 *   会把昨天挤掉，模型就只剩今天的事，接不上话。
 * - 某天如果还有待整理的块，那天已整理的部分就不注入——内容马上要再出现一遍。
 */
fun List<MemoryBlock>.anchorBlocks(today: LocalDate = LocalDate.now()): List<MemoryBlock> {
    val digested = filter { it.status == MemoryBlock.Status.DIGESTED && it.summary.isNotBlank() }
    val pendingDays = filter { it.isPending }.map { it.date }.toSet()
    val candidates = digested.filter { it.date !in pendingDays }
    val baselineDay = candidates.map { it.date }.filter { it < today }.maxOrNull()
    return candidates
        .filter { it.date == baselineDay || it.date == today }
        .sortedBy { it.fromMs ?: 0L }
}

/** 锚点覆盖的日期：这几天的 recall 条目不召回，避免和提示词里的锚点重复 */
fun List<MemoryBlock>.anchorDates(today: LocalDate = LocalDate.now()): Set<LocalDate> =
    anchorBlocks(today).map { it.date }.toSet()
