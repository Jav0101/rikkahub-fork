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
import kotlin.math.ceil

private const val TAG = "MemoryBlock"

private val STATUS_LINE = Regex("(?m)^status:.*$")

/** 整理完成时刻那一行。老块没有，补盖一次之后就一直在 */
private val DIGESTED_AT_LINE = Regex("(?m)^digestedAt:.*$")

private const val MILLIS_PER_DAY = 24L * 60 * 60 * 1000

/**
 * 已整理的日记再留几天。
 *
 * 注入窗口约 2500 token，从新到旧填，大致就是最近一周；再往后它既进不了上下文，
 * 也没有别的地方会读它，留着只剩占地方。七天是「还能当历史锚点」和「已经开始白占」的分界。
 */
internal const val DIGESTED_KEEP_DAYS = 7L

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
    /** 整理完成的时刻（epoch millis）。过期清理从它起算；升级前整理好的老块没有 */
    val digestedAt: Long? = null,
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
                digestedAt = file.metaLong("digestedAt"),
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
 * 把块标成已整理，同时记下整理完成的时刻。
 *
 * 只改 frontmatter 那两行，正文一个字不动——正文是给人看的日记，
 * 改状态不该让它跟着变版本。失败只记日志：块留在待整理，下次会重做一遍，
 * 顶多多几条重复的 recall 条目，比把内容弄丢好。
 */
suspend fun markBlockDigested(repository: MemoryRepository, memoryId: String, block: MemoryBlock) {
    if (!block.isPending) return
    val file = repository.getFile(memoryId, block.path) ?: return
    val updated = digestStamp(file.content, System.currentTimeMillis())
    if (updated == file.content) return
    runCatching {
        // touch = false：翻状态不算内容更新，别把「更新于」刷成刚才，
        // 否则看起来像摘要被重写了。版本的乐观锁用的是内容哈希，不受影响
        repository.writeFile(memoryId, block.path, updated, file.version, touch = false)
    }.onFailure { Logging.log(TAG, "mark digested ${block.path}: $it") }
}

/**
 * 在 status 那行后面补一行整理完成时刻。
 *
 * 起算点用「整理完成的那一刻」，不是块的日期：积压三个月的日记一整理完就会被当成老古董，
 * 刚盖上章就删，看起来像整理把内容吃掉了。按完成时刻算，它还能老老实实再当七天历史锚点。
 *
 * 已经有这一行就原样返回，重复调用不会把时间戳刷新成现在——那会让它永远不到期。
 */
private fun digestStamp(content: String, now: Long): String {
    if (DIGESTED_AT_LINE.containsMatchIn(content)) return content
    return content.replaceFirst(STATUS_LINE, "status: digested\ndigestedAt: $now")
}

/**
 * 清掉过期的已整理日记，返回删掉几个。
 *
 * 返回值只给日志看，不写进整理结果——那不是用户需要看到的东西。
 *
 * 没有 [MemoryBlock.digestedAt] 的老块这一轮只补盖时间戳、不删。拿块的日期兜底的话，
 * 升级当天会把积攒的日记一次性清空——那不是清理，是失忆。
 */
suspend fun purgeDigestedBlocks(
    repository: MemoryRepository,
    memoryId: String,
    now: Long = System.currentTimeMillis(),
): Int {
    var deleted = 0
    for (block in repository.getFiles(memoryId).mapNotNull { MemoryBlock.parse(it) }) {
        if (block.isPending) continue
        val digestedAt = block.digestedAt
        if (digestedAt == null) {
            stampDigestedAt(repository, memoryId, block, now)
            continue
        }
        if (now - digestedAt < DIGESTED_KEEP_DAYS * MILLIS_PER_DAY) continue
        val result = runCatching { repository.deleteFile(memoryId, block.path) }
            .onFailure { Logging.log(TAG, "purge ${block.path}: $it") }
            .getOrNull()
        if (result is MemoryWriteResult.Success) deleted++
    }
    return deleted
}

/** 给升级前整理好的老块补一个起算点，让它从现在开始算七天 */
private suspend fun stampDigestedAt(
    repository: MemoryRepository,
    memoryId: String,
    block: MemoryBlock,
    now: Long,
) {
    val file = repository.getFile(memoryId, block.path) ?: return
    val updated = digestStamp(file.content, now)
    if (updated == file.content) return
    runCatching {
        repository.writeFile(memoryId, block.path, updated, file.version, touch = false)
    }.onFailure { Logging.log(TAG, "stamp digestedAt ${block.path}: $it") }
}

/** 待整理的块，按覆盖范围的时间正序 */
fun List<MemoryBlock>.pendingBlocks(): List<MemoryBlock> =
    filter { it.isPending }.sortedBy { it.fromMs ?: 0L }

/**
 * 一次注入的预算：约 2500 token。
 * 中文约 1.5 字/token，英文和符号约 4 字符/token。
 *
 * 这是**整个注入窗口**的上限，不是某个分类的。待整理的块先无条件占位，剩下的才给已整理
 * 的历史锚点；待整理自己就超过它时，这个上限自动失效（见 [blocksToInject]）。
 */
internal const val BLOCK_INJECT_BUDGET_TOKENS = 2500

/** 块被截断时插在中间的一句过渡；用摘要本身的语气，读起来像日记里的一段过渡而不是机器的省略号 */
internal const val BLOCK_OMITTED_NOTE = "后来还发生了一些事情，不过有些模糊了。"

/** 粗略估 token：本地没有分词器，按中英文各自的字符密度折算，误差 ±10% 够用 */
internal fun estimateTokens(text: String): Int {
    var cjk = 0
    for (ch in text) if (ch.code >= 0x2E80) cjk++
    return ceil(cjk / 1.5 + (text.length - cjk) / 4.0).toInt()
}

/** 截断后实际进上下文的一块 */
data class InjectedBlock(
    val block: MemoryBlock,
    val text: String,
    /** 被截断过：内容只有一部分在上下文里，这一天不能算「完整注入」 */
    val truncated: Boolean,
)

/**
 * 这次请求注入哪些块、各自的正文。
 *
 * **待整理的块不占预算，无条件全给。** 它们还没被提炼成 recall 条目，一旦被预算挤出就直接
 * 从视野里消失——既不在上下文，也检索不到。数量取决于用户按了几次压缩，天然有界。
 *
 * 但待整理优先占位：先从预算里扣掉它们的总量，剩下的才留给已整理的历史锚点。
 * 于是总注入 = `max(待整理总量, 预算)`——待整理自己就超过预算时，一块锚点都不进；
 * 不到预算时，锚点最多把差值填满。没有这一层，两块加起来能到两倍预算。
 *
 * 已整理的部分从新到旧往剩下的预算里填：最近的先保证，装不下就停（不回填更旧的，
 * 免得叙事中间缺一段还接着讲）。只有「一块历史锚点都没有、最新一块自己就超预算」时才裁它——
 * 头尾各留一段，中间用一句过渡接上：开头是时间锚点和起因，结尾是这次对话结束时各自的状态，
 * 都丢了接不上话；中段事件靠 recall 补。
 */
fun List<MemoryBlock>.blocksToInject(
    budgetTokens: Int = BLOCK_INJECT_BUDGET_TOKENS,
): List<InjectedBlock> {
    val usable = filter { it.summary.isNotBlank() }
    val pending = usable.filter { it.isPending }
        .map { InjectedBlock(it, it.summary, truncated = false) }
    val digested = usable.filterNot { it.isPending }.sortedByDescending { it.name }

    val picked = mutableListOf<InjectedBlock>()
    // 待整理先占位；它超过预算时这里被压到 0，下面第一块就装不下、直接 break
    var left = (budgetTokens - pending.sumOf { estimateTokens(it.text) }).coerceAtLeast(0)
    for (block in digested) {
        val cost = estimateTokens(block.summary)
        when {
            cost <= left -> {
                picked += InjectedBlock(block, block.summary, truncated = false)
                left -= cost
            }

            // 待整理的块已经把上下文撑起来了，历史锚点装不下就不进，不塞半截
            pending.isNotEmpty() -> break

            picked.isEmpty() -> {
                picked += InjectedBlock(block, truncateForBudget(block.summary, left), truncated = true)
                left = 0
            }

            else -> break
        }
    }
    return (pending + picked).sortedBy { it.block.name }
}

/**
 * 这次请求已经把哪些内容完整放进了上下文。
 *
 * 两级判断，因为 recall 条目的格式有两代：
 * - [blocks]：完整注入的块的**名字**。同一个块写下的条目尾部带着它的标记，一条都不用再召回。
 * - [days]：升级前的老条目没有块标记，只能按天判断——那天所有已整理块都完整进来了才算重复。
 *
 * 只进了一部分、或者有块被裁过，一律不算：宁可和上下文重复一点，也不能把没进去的内容漏掉。
 */
data class RecallExclusion(
    val blocks: Set<String> = emptySet(),
    val days: Set<LocalDate> = emptySet(),
    /** 已经跟着往轮回复留在历史里的条目（[RecallEntry.id]），再召回一遍就是把同一件事说两次 */
    val entries: Set<String> = emptySet(),
) {
    /** [entry] 是不是已经整段在上下文里了 */
    fun excludes(entry: RecallEntry): Boolean =
        entry.id in entries || (entry.block?.let { it in blocks } ?: (entry.date in days))
}

/** 见 [RecallExclusion] */
fun List<MemoryBlock>.recallExclusion(
    budgetTokens: Int = BLOCK_INJECT_BUDGET_TOKENS,
): RecallExclusion {
    val injected = blocksToInject(budgetTokens)
    val injectedPaths = injected.map { it.block.path }.toSet()
    val truncatedPaths = injected.filter { it.truncated }.map { it.block.path }.toSet()
    val digested = filter { it.status == MemoryBlock.Status.DIGESTED && it.summary.isNotBlank() }
    // 完整进上下文 = 在注入列表里且没被裁过
    val whole = digested.filter { it.path in injectedPaths && it.path !in truncatedPaths }
    val wholePaths = whole.map { it.path }.toSet()
    return RecallExclusion(
        blocks = whole.map { it.name }.toSet(),
        days = digested.groupBy { it.date }
            .filterValues { blocks -> blocks.all { it.path in wholePaths } }
            .keys,
    )
}

/** 截到 [budgetTokens] 左右：头 60% 保时间锚点和起因，尾 40% 保「结束时各自的状态」，中间接一句过渡 */
private fun truncateForBudget(text: String, budgetTokens: Int): String {
    if (budgetTokens <= 0) return text
    val cost = estimateTokens(text)
    if (cost <= budgetTokens) return text
    val allowed = (text.length.toDouble() * budgetTokens / cost).toInt().coerceIn(1, text.length)
    val headEnd = cutHead(text, (allowed * 0.6).toInt().coerceAtLeast(1))
    val tailStart = cutTail(text, text.length - (allowed - headEnd).coerceAtLeast(1))
    if (tailStart <= headEnd) return text.take(allowed).trimEnd()
    return buildString {
        append(text.substring(0, headEnd).trimEnd())
        appendLine()
        appendLine()
        appendLine(BLOCK_OMITTED_NOTE)
        appendLine()
        append(text.substring(tailStart).trimStart())
    }
}

// 切点按段落（空行）对齐，退而求其次按换行，实在没有才硬切
private fun cutHead(text: String, limit: Int): Int {
    if (limit >= text.length) return text.length
    val paragraph = text.lastIndexOf("\n\n", limit)
    if (paragraph >= limit / 2) return paragraph
    val line = text.lastIndexOf('\n', limit)
    return if (line >= limit / 2) line else limit
}

private fun cutTail(text: String, start: Int): Int {
    if (start <= 0) return 0
    val limit = start + (text.length - start) / 2
    val paragraph = text.indexOf("\n\n", start)
    if (paragraph in start..limit) return paragraph + 2
    val line = text.indexOf('\n', start)
    return if (line in start..limit) line + 1 else start
}
