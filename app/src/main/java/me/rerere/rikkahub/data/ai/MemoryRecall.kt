package me.rerere.rikkahub.data.ai

import me.rerere.ai.core.MessageRole
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.repository.MemoryRepository
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import kotlin.math.sqrt

// /recall.md：做梦整理时追加、每轮对话前检索的短期召回库
const val RECALL_PATH = "/recall.md"

// 只保留最近 7 天的条目；超过 200 条时挤掉最旧的
private const val RECALL_WINDOW_DAYS = 7L
private const val RECALL_MAX_ENTRIES = 200

// 每轮最多注入 3 条；得分低于阈值的不注入，宁缺毋滥
private const val RECALL_TOP_K = 3
private const val RECALL_MIN_SCORE = 0.8

/** recall 库里的一个条目 */
data class RecallEntry(
    val date: LocalDate,
    val text: String,
)

/**
 * 短期召回库的解析、检索和滚动清理。
 *
 * 条目由做梦整理追加（见 MEMORY_RECALL_PROMPT），格式 "- (YYYY-MM-DD) 文本"；
 * 这里负责每轮对话前按最新发言检索，以及整理结束后把窗口外的条目裁掉。
 * 去重靠"不去重"：窗口内反复提及的事按出现次数加权，清理交给 trim 的硬规则。
 */
object MemoryRecall {
    private val lineRegex = Regex("""^\s*[-*]?\s*\((\d{4}-\d{2}-\d{2})\)\s*(.+)$""")

    fun parse(content: String): List<RecallEntry> = content.lineSequence().mapNotNull { line ->
        parseLine(line)?.let { (date, text) -> RecallEntry(date, text) }
    }.toList()

    /**
     * 滚动清理：丢掉窗口外的条目，超过上限时挤掉最旧的。
     * frontmatter 和没解析出来的行原样保留。返回 null 表示无需改写。
     */
    fun trim(content: String, today: LocalDate): String? {
        val earliest = today.minusDays(RECALL_WINDOW_DAYS)
        val kept = content.lines().filter { line ->
            val parsed = parseLine(line)
            parsed == null || !parsed.first.isBefore(earliest)
        }
        val overflow = kept.count { parseLine(it) != null } - RECALL_MAX_ENTRIES
        val drop = if (overflow > 0) {
            kept.withIndex()
                .filter { parseLine(it.value) != null }
                .sortedBy { parseLine(it.value)!!.first }
                .take(overflow)
                .map { it.index }
                .toSet()
        } else {
            emptySet()
        }
        val result = kept.filterIndexed { index, _ -> index !in drop }.joinToString("\n")
        return result.takeIf { it.trimEnd() != content.trimEnd() }
    }

    /**
     * 用 [query]（她最新的发言）给条目打分。
     *
     * 得分 = 命中词权重和 × 新鲜度 × 重复度 ÷ √(query 总权重)。
     * 新鲜度：今天 1.0 线性衰减到窗口边缘 0.7。
     * 重复度：同文本出现 k 次乘 (1 + 0.2×(k−1))，封顶 2 倍——反复提及的事更重要。
     */
    fun search(entries: List<RecallEntry>, query: String, today: LocalDate): List<RecallEntry> {
        if (entries.isEmpty() || query.isBlank()) return emptyList()
        val earliest = today.minusDays(RECALL_WINDOW_DAYS)
        val queryTerms = tokenize(query)
        val queryNorm = sqrt(queryTerms.values.sum())
        if (queryTerms.isEmpty() || queryNorm <= 0.0) return emptyList()

        val windowed = entries.filter { !it.date.isBefore(earliest) }
        val counts = windowed.groupingBy { it.text }.eachCount()
        return windowed
            .groupBy { it.text }
            .map { (_, group) -> group.maxBy { it.date } }
            .map { entry ->
                val hit = tokenize(entry.text).keys.fold(0.0) { acc, term -> acc + (queryTerms[term] ?: 0.0) }
                val age = ChronoUnit.DAYS.between(entry.date, today).coerceIn(0, RECALL_WINDOW_DAYS)
                val recency = 1.0 - 0.3 * age / RECALL_WINDOW_DAYS
                val repeat = 1.0 + 0.2 * minOf((counts[entry.text] ?: 1) - 1, 4)
                entry to hit * recency * repeat / queryNorm
            }
            .filter { it.second >= RECALL_MIN_SCORE }
            .sortedByDescending { it.second }
            .take(RECALL_TOP_K)
            .map { it.first }
            .sortedByDescending { it.date }
    }

    /** 取她最新一条非合成的发言作为 query 检索 recall 库；时间提醒等合成消息不能当 query */
    suspend fun searchForConversation(
        repository: MemoryRepository,
        memoryId: String,
        conversation: Conversation,
    ): List<RecallEntry> {
        val file = repository.getFile(memoryId, RECALL_PATH) ?: return emptyList()
        val query = conversation.currentMessages
            .lastOrNull { it.role == MessageRole.USER && !it.isSynthetic }
            ?.toText()
            .orEmpty()
        if (query.isBlank()) return emptyList()
        return search(parse(file.content), query.take(2000), LocalDate.now())
    }

    /** 做梦整理结束后调用：把窗口外、超上限的条目裁掉 */
    suspend fun trimStore(repository: MemoryRepository, memoryId: String) {
        val file = repository.getFile(memoryId, RECALL_PATH) ?: return
        val trimmed = trim(file.content, LocalDate.now()) ?: return
        repository.writeFile(memoryId, RECALL_PATH, trimmed)
    }

    private fun parseLine(line: String): Pair<LocalDate, String>? {
        val match = lineRegex.find(line) ?: return null
        val date = runCatching { LocalDate.parse(match.groupValues[1]) }.getOrNull() ?: return null
        val text = match.groupValues[2].trim()
        if (text.isEmpty()) return null
        return date to text
    }

    // 实词钩子权重 1.0；单字和含停用字的 gram 噪声大，降到 0.25
    private const val TOKEN_WEIGHT = 1.0
    private const val WEAK_TOKEN_WEIGHT = 0.25

    private val stopwords = setOf(
        "的", "了", "是", "在", "我", "你", "他", "她", "它", "们", "和", "有", "不", "也", "都",
        "很", "就", "吧", "呢", "吗", "啊", "嗯", "哦", "呀", "哈", "把", "让", "被", "给", "对",
        "会", "能", "要", "这", "那", "还", "说", "想", "好",
        "a", "an", "the", "is", "are", "was", "were", "be", "to", "of", "in", "on", "at",
        "and", "or", "i", "you", "he", "she", "it", "we", "they", "my", "me", "do", "did",
    )

    /** 英文/数字按词，中文按 2-gram；query 和条目同一种切法才能对上 */
    private fun tokenize(text: String): Map<String, Double> {
        val terms = linkedMapOf<String, Double>()
        fun add(term: String, weight: Double) {
            val w = if (term in stopwords) WEAK_TOKEN_WEIGHT else weight
            terms[term] = maxOf(terms[term] ?: 0.0, w)
        }
        Regex("[a-z0-9]+").findAll(text.lowercase()).forEach { add(it.value, TOKEN_WEIGHT) }
        Regex("\\p{IsHan}+").findAll(text).forEach { match ->
            val segment = match.value
            if (segment.length == 1) {
                add(segment, WEAK_TOKEN_WEIGHT)
            } else {
                for (i in 0 until segment.length - 1) {
                    add(segment.substring(i, i + 2), TOKEN_WEIGHT)
                }
            }
        }
        return terms
    }
}
