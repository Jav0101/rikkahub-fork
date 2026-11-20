package me.rerere.rikkahub.data.ai

import me.rerere.ai.core.MessageRole
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.MemoryWriteResult
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.ln
import kotlin.math.pow

// /recall.md：做梦整理时追加、每轮对话前检索的短期召回库
const val RECALL_PATH = "/recall.md"

// 条目保留 21 天，超 280 条挤最旧。可召回的时间范围不再靠「最近几天先不召回」来让位：
// 而是从 21 天里去掉「已经完整进了系统提示词的那几天」，那几天再召回一遍是重复。
private const val RECALL_KEEP_DAYS = 21L
private const val RECALL_MAX_ENTRIES = 280

/** 写入时判重的相似度门槛，见 [MemoryRecall.similar] */
private const val DUPLICATE_SIMILARITY = 0.75

// 用户消息超过这个字数就整轮跳过召回：长消息多是转发文章或指令，召回帮不上忙，向量也发挥不好
private const val RECALL_MAX_QUERY_CHARS = 150

// 每轮最多注入 3 条
private const val RECALL_TOP_K = 3

// 打分明细里正文只留开头几个字：够认出是哪条，不把正文再抄一遍
private const val ENTRY_PREVIEW_CHARS = 16
// 命中的钩子最多列几个，前三个足够看出是哪类词把它拉进来的
private const val HOOK_PREVIEW = 3
// 落选最多列几条
private const val LOSER_PREVIEW = 5

// 只命中一个钩子时，这个钩子在候选集里最多出现在这么多条中才算证据。
// 「今天」「准备」这种通用词能出现在十几条里，靠它们匹配等于没匹配
private const val RARE_HOOK_MAX_DF = 6

// 时间衰减：半衰期 14 天（14 天折半、21 天剩三成半）。
//
// 这里踩过一次坑：先前按「越激进越好」调到 7 天，结果把强相关但两周前的记忆杀死了。
// 起因是两路融合只吃名次不吃分数——词法那路把它排第一也只剩 1/61 分，向量那路被
// 衰减压到 0.23 倍，合起来就输给两天前的弱相关条目。实测的例子：问「日记版什么时候上线」，
// 库里那条余弦 0.828 是全场最高、词法也排第一，却因为写在 13 天前掉出前三。
//
// 7 天和 14 天在 25 条日常发言上表现一模一样，差别只在「答案在十几天前」的提问上：
// 7 天漏 2 条，14 天漏 1 条。再往上（30 天、不衰减）不再有额外收益，所以取 14。
private const val RECENCY_HALF_LIFE_DAYS = 14.0

// 向量融合：词法名次与余弦名次的 RRF（k=60，只吃名次不吃分数）；余弦底闸 0.5（omemo 网关在同模型上实测校准）。
// 纯向量命中（词法零命中）时向量是唯一证据，小模型对中文口语的语义判断不稳，门槛抬高，
// 宁可少召回，不召回无关内容。
//
// 0.68 是拿真实语料回的：121 条真实 recall、25 条真实发言，配 0.62 时 4 条本该闭嘴的
// 发言全被硬塞三条（"小账本四象限"塞进来三条开发笔记），抬到 0.68 少一条噪音，
// 该招的一条没丢。再往上是零收益：相关条目本身就在 0.51~0.75，无关的也在 0.61~0.74，
// 两条分布重叠，门槛没法把两者切开。
private const val RRF_K = 60.0
private const val RECALL_MIN_COSINE = 0.5
private const val RECALL_MIN_COSINE_VECTOR_ONLY = 0.68

/** recall 库里的一个条目 */
data class RecallEntry(
    val date: LocalDate,
    val text: String,
    /**
     * 写这条的压缩块名，来自行尾的 `<!-- b:块名 -->`。
     *
     * 有它就能精确判断"这段内容是不是已经整段在系统提示词里"：同一个块写入时块名相同，
     * 注入时按块判断，不用再拿日期去猜。升级前的老条目没有标记，[block] 为 null，
     * 回退到按天判断。
     */
    val block: String? = null,
)

/**
 * 一次召回的完整结果：真正注入的条目，以及给界面看的打分明细。
 *
 * 明细是为了回答"为什么是这几条"——召回调参最难受的地方就是只有一个结果没有过程：
 * 明明更相关的条目没进来，或者一条明显无关的挤进了前三，都看不出是哪一环出的问题。
 * 明细把每一环都摊开：命中了哪些钩子、词法排第几、向量余弦多少、有没有被底闸拦下。
 *
 * 没有候选、或者查询本身不召回时 [diagnostics] 为 null。
 */
data class RecallResult(
    val entries: List<RecallEntry>,
    val diagnostics: String? = null,
)

/**
 * 消息里留档的召回结果：日期和正文用制表符分隔，一行一条。
 *
 * 不用 JSON 是因为这份数据只给界面看一眼，出问题时能直接读懂比结构完整更要紧；
 * 正文是单行的（[stamp] 逐行写），不会出现换行把一条拆成两条。
 */
private const val SNAPSHOT_SEPARATOR = "\t"

/**
 * 短期召回库的解析、检索和滚动清理。
 *
 * 条目由做梦整理追加（见 MEMORY_RECALL_PROMPT），格式 "- (YYYY-MM-DD) 文本"；
 * 这里负责每轮对话前按最新发言检索，以及整理结束后把窗口外的条目裁掉。
 * 去重靠"不去重"：窗口内反复提及的事按出现次数加权，清理交给 trim 的硬规则。
 */
object MemoryRecall {
    private val lineRegex = Regex("""^\s*[-*]?\s*\((\d{4}-\d{2}-\d{2})\)\s*(.+)$""")

    // 行尾的块标记：`<!-- b:2026-10-30-143012 -->`。用 HTML 注释是因为它天然表示内部元信息，
    // 万一哪天过 Markdown 渲染也不会显示出来
    private val blockTagRegex = Regex("""\s*<!--\s*b:(\S+)\s*-->\s*$""")

    /** 一行解析出来的东西：日期、正文（不含块标记）、写它的块名 */
    private data class ParsedEntry(val date: LocalDate, val text: String, val block: String?)

    fun parse(content: String): List<RecallEntry> = content.lineSequence().mapNotNull { line ->
        parseLine(line)?.let { RecallEntry(it.date, it.text, it.block) }
    }.toList()

    /**
     * 查看用的顺序：新的在上。
     *
     * 文件本身是追加写的，今天那几行永远在末尾；界面从上往下读，第一条看到的也该是今天，
     * 否则每回检查当天写了什么都要一路拉到底。只影响查看——编辑页拿的仍是原文，
     * 照原顺序写回去，不会把文件倒过来。
     *
     * 空行一并去掉：倒过来之后它们会散在条目之间，Markdown 会把一条清单切成好几段。
     */
    fun displayOrder(content: String): String =
        content.lineSequence().filter { it.isNotBlank() }.toList().asReversed().joinToString("\n")

    /**
     * 把本轮召回压成一行行文本，存进消息里给界面看。
     *
     * 只留日期和正文：块标记、分数这些界面用不上，存了反而让格式更脆。
     */
    fun encodeSnapshot(entries: List<RecallEntry>): String = entries.joinToString("\n") {
        "${it.date}$SNAPSHOT_SEPARATOR${it.text}"
    }

    /**
     * 读回消息里的召回留档。解析不出的行直接跳过——老版本的消息、或者被外部改坏的数据，
     * 都不该让界面崩掉或者显示半截。
     */
    fun decodeSnapshot(snapshot: String?): List<RecallEntry> = snapshot
        ?.lineSequence()
        ?.mapNotNull { line ->
            val index = line.indexOf(SNAPSHOT_SEPARATOR)
            if (index <= 0) return@mapNotNull null
            val date = runCatching { LocalDate.parse(line.substring(0, index)) }.getOrNull()
                ?: return@mapNotNull null
            val text = line.substring(index + SNAPSHOT_SEPARATOR.length).trim()
            text.takeIf { it.isNotEmpty() }?.let { RecallEntry(date, it) }
        }
        ?.toList()
        .orEmpty()

    /** 删掉条目之后的结果：新内容，以及被删掉的那些原始行（撤销时原样写回，块标记也跟着回来） */
    data class Removal(val content: String, val removedLines: List<String>)

    /**
     * 从库内容里删掉这些条目；一条都没删到时返回 null，调用方据此跳过写入。
     *
     * 按正文精确匹配、不按日期：同一件事隔几天说一遍会写成多行，用户点的是"这件事别再想起来"，
     * 只留其中一行等于没删。正文里没有换行，所以逐行比对就够。
     */
    fun removeEntries(content: String, texts: Set<String>): Removal? {
        if (texts.isEmpty()) return null
        val removed = mutableListOf<String>()
        val kept = content.lines().filter { line ->
            val parsed = parseLine(line) ?: return@filter true
            if (parsed.text !in texts) return@filter true
            removed += line
            false
        }
        if (removed.isEmpty()) return null
        return Removal(kept.joinToString("\n"), removed)
    }

    /**
     * 滚动清理：丢掉 [RECALL_KEEP_DAYS] 天前的条目，同一天讲同一件事的只留一条，
     * 超过上限时挤掉最旧的。解析不出日期的行直接丢掉——它们既不会被检索命中，
     * 也不受滚动约束，留着就是永久占位。返回 null 表示无需改写。
     *
     * 判重按 [similar]，不比逐字：同一天重复说一遍是噪音（整理失败重跑会写出整批一样的行，
     * 还常换个说法），而隔几天又说同样的话是真实的重复提及，检索时靠 repeat 加权，不能删。
     *
     * 写入时 [stamp] 已经挡过一轮，这里管的是历史数据，以及绕过工具直接改文件的情况。
     */
    fun trim(content: String, today: LocalDate): String? {
        val earliest = today.minusDays(RECALL_KEEP_DAYS)
        // 同一天里讲同一件事的只留第一条：整理失败重跑会把整批同样的行写好几遍，
        // 而且常常换个说法。跨天的相似不折叠——那是真实的重复提及，检索时靠 repeat 加权
        val byDay = HashMap<LocalDate, MutableList<String>>()
        val kept = content.lines().filter { line ->
            val parsed = parseLine(line) ?: return@filter false
            if (parsed.date.isBefore(earliest)) return@filter false
            val sameDay = byDay.getOrPut(parsed.date) { mutableListOf() }
            if (sameDay.any { similar(it, parsed.text) }) return@filter false
            sameDay += parsed.text
            true
        }
        val overflow = kept.count { parseLine(it) != null } - RECALL_MAX_ENTRIES
        val drop = if (overflow > 0) {
            kept.withIndex()
                .filter { parseLine(it.value) != null }
                .sortedBy { parseLine(it.value)!!.date }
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
     * 召回窗口的现状：窗口内还剩几条，以及窗口的两个边界。
     *
     * 界面上要能回答「现在一共有多少条能被检索到」，而不是「文件里有多少行」——
     * 两者在正常整理后是同一个数，但手动改过文件、或者裁剪还没跑时就会差开。
     */
    data class RecallWindow(
        val count: Int,
        val keepDays: Long,
        val maxEntries: Int,
    )

    /**
     * 当前窗口内还有几条。
     *
     * 和 [trim] 用同一套规则：先丢掉 [RECALL_KEEP_DAYS] 天前的，同一天相似的只留一条，
     * 超过 [RECALL_MAX_ENTRIES] 条再挤掉最旧的。文件每次整理后本来就会裁一遍，
     * 这里重算一次是为了让界面显示的数字和「真正能被检索到」的完全一致。
     */
    fun window(content: String, today: LocalDate = LocalDate.now()): RecallWindow {
        val trimmed = trim(content, today) ?: content
        return RecallWindow(
            count = trimmed.lineSequence().count { parseLine(it) != null },
            keepDays = RECALL_KEEP_DAYS,
            maxEntries = RECALL_MAX_ENTRIES,
        )
    }

    /**
     * 行首的列表符号，以及模型可能自己写上的日期。日期认这几种写法（带不带括号都行）：
     * `2026-10-22`、`2026/10/22`、`2026.10.22`、`2026年10月22日`，后面跟冒号也一起吃掉。
     *
     * 只剥一次不够：模型会写成 "- (2026-10-22) 2026年10月22日：正文"，
     * 所以交给 [stripStampPrefix] 反复剥到不再变化为止。
     */
    private val stampPrefixRegex =
        Regex("""^\s*[-*+]?\s*(\(?\d{4}[-/.年]\d{1,2}[-/.月]\d{1,2}日?\)?)?\s*[：:]?\s*""")

    // 做梦模型偶尔把长期文件的行格式带进 recall："- (日期) [stated] 正文"。标签对解析无害，
    // 但会原样留在正文里；在这里剥掉，落盘形状统一
    private val stampStatedRegex = Regex("""^\[stated]\s*""", RegexOption.IGNORE_CASE)

    // frontmatter 的键：模型偶尔把 /recall.md 当成普通记忆文件，带上 name/title/description/aliases。
    // 这些行解析不出条目，而 [trim] 对解析不出的行是原样保留的，留着就是永久垃圾
    private val stampHeaderRegex =
        Regex("""^(name|title|description|aliases)\s*:.*$""", RegexOption.IGNORE_CASE)

    /**
     * 给要写进 /recall.md 的文本盖章：逐行丢掉文件头和模型自己写的日期，
     * 统一改写成 "- (今天) 正文"。日期由此处决定，模型不再需要、也不应该自己推算时间。
     *
     * 清洗放在这里而不是靠提示词：换什么模型、模型写得多歪，落盘的都是同一个形状。
     *
     * [existing] 是文件现有内容，用来在写入口挡掉重复：模型抽风把同一件事写三遍时，
     * 与其等它占掉窗口配额、再把检索权重抬高，不如根本不写进去。
     *
     * 返回 null 表示「有正文，但全部和已有的重复」——调用方应当跳过这次写入，而不是报错。
     * 返回空串表示「本来就没有正文」（只写了文件头），调用方应当拒绝。
     *
     * [block] 是写这批条目的压缩块名，会以 `<!-- b:块名 -->` 挂在每行末尾。有它之后，
     * 「这段内容是不是已经整段在系统提示词里」就能精确到块，不用再拿日期去猜。
     */
    fun stamp(
        content: String,
        today: LocalDate = LocalDate.now(),
        existing: String = "",
        block: String? = null,
    ): String? {
        // 只有整段带着 frontmatter 定界符时才按文件头处理。否则一条以 "description: " 开头的
        // 正文会被误当成文件头丢掉——宁可留下垃圾行（还能手动删），也不能悄悄吃掉一条记忆
        val hasHeaderFence = content.lineSequence().any { line ->
            val trimmed = line.trim()
            trimmed.length >= 3 && trimmed.all { it == '-' }
        }
        val drafted = content.lineSequence()
            .map { stripStampPrefix(it) }
            .filter { it.isNotEmpty() && !(hasHeaderFence && stampHeaderRegex.matches(it)) }
            .toList()
        if (drafted.isEmpty()) return ""

        // 只跟同一天的比：隔几天又说同样的话是真实的重复提及，检索时靠 repeat 加权体现，不能删
        val already = existing.lineSequence()
            .mapNotNull { parseLine(it) }
            .filter { it.date == today }
            .map { it.text }
            .toList()
        val kept = mutableListOf<String>()
        for (line in drafted) {
            if (already.any { similar(it, line) }) continue
            // 同一批里自己重复的也挡掉：模型常把一条事实在相邻几行里换个说法再写一遍
            if (kept.any { similar(it, line) }) continue
            kept += line
        }
        if (kept.isEmpty()) return null
        val tag = block?.let { " <!-- b:$it -->" }.orEmpty()
        return kept.joinToString("\n") { "- ($today) $it$tag" }
    }

    // 剥到不再变化为止：纯 "---" 会一步步秃成空串，正好当分隔行丢掉
    private fun stripStampPrefix(line: String): String {
        var rest = line.trim()
        while (true) {
            var next = rest.replaceFirst(stampPrefixRegex, "").trim()
            next = next.replaceFirst(stampStatedRegex, "").trim()
            if (next == rest || next.isEmpty()) return next
            rest = next
        }
    }

    /**
     * 两条条目是不是在讲同一件事。
     *
     * 逐字比对不管用：模型重复写的时候会换几个字（"她今天不想说话" / "她今天不太想说话"），
     * 所以按字符 n-gram 的 Dice 系数算——去掉标点后取 1-gram 和 2-gram 的平均值。
     * 1-gram 抓换语序和加字，2-gram 抓真的换了说法，两者都高才算重复。
     *
     * 阈值偏严是有意的：漏判只是多一条重复（跨天加权还会用上它），误判是永久丢一条记忆。
     * 实测 "她今天不想说话" vs "她今天不太想说话" ≈ 0.85，
     * "她喜欢喝咖啡" vs "她喜欢拿铁" ≈ 0.50，"她今天去了医院" vs "去了公司" ≈ 0.69。
     */
    private fun similar(a: String, b: String): Boolean {
        val x = a.filter { it.isLetterOrDigit() }
        val y = b.filter { it.isLetterOrDigit() }
        if (x.isEmpty() || y.isEmpty()) return false
        if (x == y) return true
        return (dice(x, y, 1) + dice(x, y, 2)) / 2 >= DUPLICATE_SIMILARITY
    }

    /** 多重集上的 Dice 系数：2×交集 / 总和，重复用字也算数 */
    private fun dice(x: String, y: String, n: Int): Double {
        val p = grams(x, n)
        val q = grams(y, n)
        val counts = q.groupingBy { it }.eachCount().toMutableMap()
        var hit = 0
        for (gram in p) {
            val left = counts[gram] ?: continue
            if (left > 0) {
                hit++
                counts[gram] = left - 1
            }
        }
        return 2.0 * hit / (p.size + q.size)
    }

    private fun grams(s: String, n: Int): List<String> =
        if (s.length <= n) listOf(s) else List(s.length - n + 1) { s.substring(it, it + n) }

    /** 空消息和超过 [RECALL_MAX_QUERY_CHARS] 的长消息不召回 */
    fun shouldRecall(query: String): Boolean =
        query.isNotBlank() && query.length <= RECALL_MAX_QUERY_CHARS

    /** 只要条目，不要打分明细（测试和只关心结果的调用方用这个） */
    fun search(
        entries: List<RecallEntry>,
        query: String,
        today: LocalDate,
        cosines: DoubleArray? = null,
        exclusion: RecallExclusion = RecallExclusion(),
    ): List<RecallEntry> =
        searchWithDiagnostics(entries, query, today, cosines, exclusion).entries

    /**
     * 用 [query]（她最新的发言）给条目打分。
     *
     * 只召回 [RECALL_KEEP_DAYS] 天内的条目，并跳过 [exclusion] 判定已经整段在系统提示词里的那些：
     * 再召回一遍是重复。更旧的已经滚出窗口。
     *
     * 两路检索，RRF 融合（只吃名次不吃分数，单路挂掉自动退化为另一路；词法单路时与纯词法排序逐位一致）：
     * - 词法路：命中的实词钩子权重和 ≥ [RECALL_MIN_HOOKS] 才进排名，按命中权重和 × 新鲜度 × 重复度排序。
     *   门槛不做 query 长度归一化：同一轮里比较的是不同条目，query 相同，归一化不影响排序；
     *   而一旦归一化，阈值就随 query 长短漂移，实测会把"杭州出差"这类明显相关的条目压到阈值以下。
     * - 向量路：[cosines] 与 [entries] 对齐，候选按余弦降序排名；query 一个实词钩子都没有时也能命中语义相关的条目。
     * - 余弦底闸：有向量且低于 [RECALL_MIN_COSINE] 的整条踢掉；没有向量的条目放行（刚写入还没来得及嵌）。
     *
     * 返回值里带着每一环的明细，选中和落选的都在，出问题时不用再靠猜。
     */
    fun searchWithDiagnostics(
        entries: List<RecallEntry>,
        query: String,
        today: LocalDate,
        cosines: DoubleArray? = null,
        exclusion: RecallExclusion = RecallExclusion(),
    ): RecallResult {
        if (entries.isEmpty() || query.isBlank()) return RecallResult(emptyList())
        val oldest = today.minusDays(RECALL_KEEP_DAYS)
        // 已经在上下文里的整段内容不再召回：带了块名的按块判断，老条目按天判断
        val windowed = entries.filter { !it.date.isBefore(oldest) && !exclusion.excludes(it) }
        if (windowed.isEmpty()) return RecallResult(emptyList())

        val counts = windowed.groupingBy { it.text }.eachCount()
        val candidates = windowed
            .groupBy { it.text }
            .values
            .mapNotNull { group -> group.maxByOrNull { it.date } }
        val queryHooks = tokenize(query)

        // 文档频率只看候选集：一个 gram 在林子里越常见，越不能当作"相关"的证据。
        // 没有这一步，"今天""准备"这种词能把完全无关的条目顶到第一
        val documentFrequency = HashMap<String, Int>()
        for (candidate in candidates) {
            val terms = tokenize(candidate.text).toHashSet()
            for (hook in queryHooks) {
                if (hook in terms) documentFrequency[hook] = (documentFrequency[hook] ?: 0) + 1
            }
        }
        val total = candidates.size.toDouble()
        fun idf(hook: String): Double = ln(1.0 + total / (1.0 + (documentFrequency[hook] ?: 0)))

        // 越新越靠前：半衰期 7 天，21 天的条目只剩 1/8
        fun freshness(entry: RecallEntry): Double {
            val age = ChronoUnit.DAYS.between(entry.date, today).coerceIn(0, RECALL_KEEP_DAYS)
            return 0.5.pow(age / RECENCY_HALF_LIFE_DAYS)
        }

        // 余弦按文本对齐：同文本同向量，去重候选直接查表
        val cosByText = if (cosines != null && cosines.size == entries.size) {
            HashMap<String, Double>(entries.size * 2).apply {
                entries.forEachIndexed { i, entry -> if (!cosines[i].isNaN()) put(entry.text, cosines[i]) }
            }
        } else {
            null
        }

        val lexicalRanked = if (queryHooks.isEmpty()) {
            emptyList()
        } else {
            candidates
                .mapNotNull { entry ->
                    val terms = tokenize(entry.text).toHashSet()
                    val matched = queryHooks.filter { it in terms }
                    if (matched.isEmpty()) return@mapNotNull null
                    // 只命中一个钩子时它必须够少见，否则通用词也会把人拉进来
                    if (matched.size < 2 && matched.none { (documentFrequency[it] ?: 0) <= RARE_HOOK_MAX_DF }) {
                        return@mapNotNull null
                    }
                    val hit = matched.sumOf { idf(it) }
                    val repeat = 1.0 + 0.2 * minOf((counts[entry.text] ?: 1) - 1, 4)
                    val fresh = freshness(entry)
                    Scored(entry, hit, hit * fresh * repeat, matched, fresh, repeat)
                }
                .sortedByDescending { it.score }
        }

        // 向量那一路也乘新鲜度：语义再像，一个月前的琐事也不该排在昨天的前面
        val vectorRanked = cosByText
            ?.let { map ->
                candidates.mapNotNull { entry ->
                    map[entry.text]?.let { cos -> entry to cos * freshness(entry) }
                }
                    .sortedByDescending { it.second }
                    .map { it.first }
            }
            .orEmpty()

        val rrfScores = HashMap<RecallEntry, Double>()
        lexicalRanked.forEachIndexed { rank, scored ->
            rrfScores.merge(scored.entry, 1.0 / (RRF_K + rank + 1), Double::plus)
        }
        vectorRanked.forEachIndexed { rank, entry ->
            rrfScores.merge(entry, 1.0 / (RRF_K + rank + 1), Double::plus)
        }

        // 词法路的门槛集：两路都命中的条目维持宽松底闸；纯向量条目用收紧的底闸。
        // 底闸看的是原始余弦，不是乘过新鲜度的那个——相关性归相关性，时效归排序
        val lexicalEntries = lexicalRanked.map { it.entry }.toHashSet()
        fun gate(entry: RecallEntry): Double =
            if (entry in lexicalEntries) RECALL_MIN_COSINE else RECALL_MIN_COSINE_VECTOR_ONLY

        val ranked = rrfScores.entries.sortedByDescending { it.value }
        val passed = ranked.filter { (entry, _) ->
            cosByText?.get(entry.text)?.let { cos -> cos >= gate(entry) } ?: true
        }
        val selected = passed.take(RECALL_TOP_K).map { it.key }
        return RecallResult(
            entries = selected.sortedByDescending { it.date },
            diagnostics = diagnosticsOf(
                candidates = candidates.size,
                lexicalRanked = lexicalRanked,
                vectorRanked = vectorRanked,
                ranked = ranked,
                selected = selected,
                cosByText = cosByText,
                gate = { entry -> gate(entry) },
            ),
        )
    }

    /**
     * 把这一轮的打分写成人能读的几行：选中的逐条摊开词法/向量/融合三段，
     * 落选的按融合分取前几条，并标出是被底闸拦下的还是没挤进前三。
     *
     * 正文只留开头几个字用来认人，明细不是正文的副本。
     */
    private fun diagnosticsOf(
        candidates: Int,
        lexicalRanked: List<Scored>,
        vectorRanked: List<RecallEntry>,
        ranked: List<Map.Entry<RecallEntry, Double>>,
        selected: List<RecallEntry>,
        cosByText: Map<String, Double>?,
        gate: (RecallEntry) -> Double,
    ): String {
        val lexicalRank = HashMap<RecallEntry, Int>(lexicalRanked.size * 2)
        lexicalRanked.forEachIndexed { index, scored -> lexicalRank[scored.entry] = index }
        val vectorRank = HashMap<RecallEntry, Int>(vectorRanked.size * 2)
        vectorRanked.forEachIndexed { index, entry -> vectorRank[entry] = index }
        val rrfOf = HashMap<RecallEntry, Double>(ranked.size * 2)
        ranked.forEach { (entry, value) -> rrfOf[entry] = value }

        fun describe(entry: RecallEntry, rrf: Double): String = buildString {
            append(' ').append(entry.date.monthValue).append('-').append(entry.date.dayOfMonth)
            append(' ').append(entry.text.take(ENTRY_PREVIEW_CHARS))
            append(" ｜ ")
            val lex = lexicalRank[entry]
            if (lex == null) {
                append("词法 —")
            } else {
                val scored = lexicalRanked[lex]
                append("词法 ").append(lex + 1)
                append(" 命中「").append(scored.matched.take(HOOK_PREVIEW).joinToString(" ")).append("」 ")
                append(num(scored.hit))
                append('×').append(num(scored.freshness))
                append('×').append(num(scored.repeat))
            }
            append(" ｜ 向量 ")
            val cos = cosByText?.get(entry.text)
            val vr = vectorRank[entry]
            if (vr == null) {
                append('—')
            } else {
                append(vr + 1)
                if (cos != null) append(' ').append(num(cos))
            }
            append(" ｜ RRF ").append(num(rrf, 4))
        }

        return buildString {
            append("候选 ").append(candidates).append(" 条")
            append(" · 词法 ").append(lexicalRanked.size)
            append(" · 向量 ").append(vectorRanked.size)
            append(" · 未入榜 ").append(candidates - ranked.size)
            append(" · 选中 ").append(selected.size)

            if (selected.isNotEmpty()) {
                append("\n入选")
                for (entry in selected) {
                    append('\n').append('·').append(describe(entry, rrfOf[entry] ?: 0.0))
                }
            }

            val chosen = selected.toHashSet()
            val losers = ranked.asSequence()
                .filter { it.key !in chosen }
                .take(LOSER_PREVIEW)
                .toList()
            if (losers.isNotEmpty()) {
                append("\n落选")
                for ((entry, value) in losers) {
                    val cos = cosByText?.get(entry.text)
                    val why = if (cos != null && cos < gate(entry)) {
                        "底闸 " + num(cos) + " < " + num(gate(entry))
                    } else {
                        "没挤进前 " + RECALL_TOP_K
                    }
                    append('\n').append('·').append(describe(entry, value)).append(" ｜ ").append(why)
                }
            }
        }
    }

    private fun num(value: Double, digits: Int = 2): String =
        String.format(Locale.ROOT, "%.${digits}f", value)

    /**
     * 门槛看 [hit]（命中钩子的 IDF 和），排序用 [score]（再乘新鲜度和重复度）。
     * 后面几个字段只给打分明细用，不参与比较。
     */
    private data class Scored(
        val entry: RecallEntry,
        val hit: Double,
        val score: Double,
        val matched: List<String>,
        val freshness: Double,
        val repeat: Double,
    )

    /** 取她最新一条非合成的发言作为 query 检索 recall 库；时间提醒等合成消息不能当 query */
    suspend fun searchForConversation(
        repository: MemoryRepository,
        memoryId: String,
        conversation: Conversation,
        vector: RecallVector? = null,
    ): RecallResult {
        val file = repository.getFile(memoryId, RECALL_PATH) ?: return RecallResult(emptyList())
        val query = conversation.currentMessages
            .lastOrNull { it.role == MessageRole.USER && !it.isSynthetic }
            ?.toText()
            .orEmpty()
        // 空消息和长消息（多为转发文章或指令）整轮跳过召回；放在这里连向量推理都不做
        if (!shouldRecall(query)) return RecallResult(emptyList())
        val entries = parse(file.content)
        if (entries.isEmpty()) return RecallResult(emptyList())
        val truncated = query.take(2000)
        // 向量没就绪时返回 null，整轮退回词法检索——首开预嵌完成前不阻塞、不报错
        val cosines = vector?.cosines(memoryId, truncated, entries.map { it.text })
        val blocks = repository.getFiles(memoryId).mapNotNull { MemoryBlock.parse(it) }
        return searchWithDiagnostics(
            entries = entries,
            query = truncated,
            today = LocalDate.now(),
            cosines = cosines,
            exclusion = blocks.recallExclusion(),
        )
    }

    /** 做梦整理结束后调用：把窗口外、超上限的条目裁掉 */
    suspend fun trimStore(repository: MemoryRepository, memoryId: String) {
        val file = repository.getFile(memoryId, RECALL_PATH) ?: return
        val trimmed = trim(file.content, LocalDate.now()) ?: return
        repository.writeFile(memoryId, RECALL_PATH, trimmed)
    }

    /**
     * 界面上删掉这些条目，返回被删掉的原始行；返回空表示没删到或者没写成。
     *
     * 写完就完了：检索下一轮自然读不到它们，不需要另外记黑名单。
     */
    suspend fun removeEntries(
        repository: MemoryRepository,
        memoryId: String,
        texts: Set<String>,
    ): List<String> {
        val file = repository.getFile(memoryId, RECALL_PATH) ?: return emptyList()
        val removal = removeEntries(file.content, texts) ?: return emptyList()
        return when (repository.writeFile(memoryId, RECALL_PATH, removal.content, ifVersion = file.version)) {
            is MemoryWriteResult.Success -> removal.removedLines
            // 版本对不上：整理刚写过这个文件。让界面提示没删成，别假装成功
            else -> emptyList()
        }
    }

    /**
     * 撤销删除：把原始行追加回文件末尾。
     *
     * 不按原位置插回去——检索和清理都按日期走，位置无所谓；追加既不用处理"插在文件中间"
     * 的拼接，也不用担心原位置附近的行已经被别的写入改掉了。
     */
    suspend fun restoreEntries(repository: MemoryRepository, memoryId: String, lines: List<String>) {
        if (lines.isEmpty()) return
        val file = repository.getFile(memoryId, RECALL_PATH)
        if (file == null) {
            repository.writeFile(memoryId, RECALL_PATH, lines.joinToString("\n"))
            return
        }
        repository.appendToFile(memoryId, RECALL_PATH, lines.joinToString("\n"), ifVersion = file.version)
    }

    private fun parseLine(line: String): ParsedEntry? {
        val match = lineRegex.find(line) ?: return null
        val date = runCatching { LocalDate.parse(match.groupValues[1]) }.getOrNull() ?: return null
        var text = match.groupValues[2].trim()
        val tag = blockTagRegex.find(text)
        if (tag != null) text = text.removeRange(tag.range).trim()
        if (text.isEmpty()) return null
        return ParsedEntry(date, text, tag?.groupValues?.get(1))
    }

    /**
     * 检索用的钩子：英文按词，中文按 2-gram。
     *
     * 中文强行两字一切会切出跨词边界的垃圾 gram（"要去""是在""的问""说今"），
     * 它们恰好又很"少见"，按 IDF 会被当成强证据——所以只要 gram 里带一个功能字就整条丢掉。
     * 宁可少切，也不让垃圾 gram 参与打分。
     *
     * 纯数字也丢掉：条目里的"21:20"和 query 里的"20 分钟"不该算相关。
     */
    private val asciiRegex = Regex("[a-z0-9]+")
    private val hanRegex = Regex("\\p{IsHan}+")

    private fun tokenize(text: String): List<String> {
        val terms = LinkedHashSet<String>()
        asciiRegex.findAll(text.lowercase()).forEach { match ->
            val word = match.value
            if (word.length >= 2 && !word.all { it.isDigit() }) terms += word
        }
        hanRegex.findAll(text).forEach { match ->
            val segment = match.value
            if (segment.length == 1) return@forEach
            for (i in 0 until segment.length - 1) {
                val gram = segment.substring(i, i + 2)
                if (gram[0] in functionChars || gram[1] in functionChars) continue
                terms += gram
            }
        }
        return terms.toList()
    }

    /**
     * 功能字：出现在 gram 里就说明这个 gram 多半是跨词边界的碎片。
     *
     * 只按字判断，不做分词——没有词典也能挡住绝大多数垃圾，剩下的交给 IDF 和余弦底闸。
     */
    private val functionChars: Set<Char> = "的了是在我你他她它们和有不了也都就还很吧呢吗啊嗯哦呀哈把让被给对会能要这那还说想好么该又再去来并但却而或如因果所且个些种之其于与从向每各太挺更最才只".toSet()
}
