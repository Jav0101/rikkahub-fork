package me.rerere.rikkahub.data.ai

import me.rerere.ai.core.MessageRole
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.repository.MemoryRepository
import java.time.LocalDate
import java.time.temporal.ChronoUnit

// /recall.md：做梦整理时追加、每轮对话前检索的短期召回库
const val RECALL_PATH = "/recall.md"

// 条目保留 8 天，超 200 条挤最旧；最近 2 天不召回——那几天的内容还在当前上下文和她的日记里
private const val RECALL_KEEP_DAYS = 8L
private const val RECALL_AFTER_DAYS = 2L
private const val RECALL_MAX_ENTRIES = 200

// 每轮最多注入 3 条；命中的实词钩子不足一个的不注入，宁缺毋滥
private const val RECALL_TOP_K = 3
private const val RECALL_MIN_HOOKS = 1.0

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
     * 滚动清理：丢掉 8 天前的条目，超过上限时挤掉最旧的。
     * frontmatter 和没解析出来的行原样保留。返回 null 表示无需改写。
     */
    fun trim(content: String, today: LocalDate): String? {
        val earliest = today.minusDays(RECALL_KEEP_DAYS)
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
     * 只召回 [RECALL_AFTER_DAYS] 天前到 [RECALL_KEEP_DAYS] 天前的条目：更近的还在上下文和日记里，
     * 召回会重复；更旧的已经滚出窗口。
     *
     * 门槛和排序分开：
     * - 门槛 = 命中的实词钩子权重和，至少 1.0（即命中一个实词）才注入。虚词命中不算相关性。
     * - 排序 = 命中权重和 × 新鲜度 × 重复度。
     *
     * 门槛不做 query 长度归一化：同一轮里比较的是不同条目，query 相同，归一化不影响排序；
     * 而一旦归一化，阈值就随 query 长短漂移，实测会把"杭州出差"这类明显相关的条目压到阈值以下。
     */
    fun search(entries: List<RecallEntry>, query: String, today: LocalDate): List<RecallEntry> {
        if (entries.isEmpty() || query.isBlank()) return emptyList()
        val newest = today.minusDays(RECALL_AFTER_DAYS)
        val oldest = today.minusDays(RECALL_KEEP_DAYS)
        // 只用实词钩子打分：单字和含停用字的 gram 不足以证明相关
        val queryHooks = tokenize(query).filterValues { it >= TOKEN_WEIGHT }
        if (queryHooks.isEmpty()) return emptyList()

        val windowed = entries.filter { !it.date.isBefore(oldest) && !it.date.isAfter(newest) }
        val counts = windowed.groupingBy { it.text }.eachCount()
        return windowed
            .groupBy { it.text }
            .values
            .mapNotNull { group -> group.maxByOrNull { it.date } }
            .map { entry ->
                val entryTerms = tokenize(entry.text)
                // 命中权重和：Map 不是 Iterable，直接 sumOf 编译不过
                val hit = queryHooks.keys.fold(0.0) { acc, term -> acc + if (term in entryTerms) TOKEN_WEIGHT else 0.0 }
                // 距召回期起点几天，0 是最近的可召回日
                val age = ChronoUnit.DAYS.between(entry.date, newest).coerceIn(0, RECALL_KEEP_DAYS - RECALL_AFTER_DAYS)
                val recency = 1.0 - 0.3 * age / (RECALL_KEEP_DAYS - RECALL_AFTER_DAYS)
                val repeat = 1.0 + 0.2 * minOf((counts[entry.text] ?: 1) - 1, 4)
                Scored(entry, hit, hit * recency * repeat)
            }
            .filter { it.hit >= RECALL_MIN_HOOKS }
            .sortedByDescending { it.score }
            .take(RECALL_TOP_K)
            .map { it.entry }
            .sortedByDescending { it.date }
    }

    /** 门槛看 [hit]（命中的实词钩子权重和），排序用 [score]（再乘新鲜度和重复度） */
    private data class Scored(val entry: RecallEntry, val hit: Double, val score: Double)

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
