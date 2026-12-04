package me.rerere.rikkahub.data.model

import me.rerere.rikkahub.data.skills.SkillFrontmatterParser
import java.security.MessageDigest
import java.time.LocalDate

/**
 * 记忆库里的一个 Markdown 文件。
 *
 * [version] 由内容算出，写操作用它做乐观锁：内容没变版本就不变。
 */
data class MemoryFile(
    val path: String,
    val content: String,
    val updatedAt: Long,
    /** 用户钉选：每次对话都整篇注入，不靠清单和检索 */
    val pinned: Boolean = false,
) {
    val version: String by lazy { memoryVersionOf(content) }

    private val frontmatter by lazy { SkillFrontmatterParser.parse(content) }

    /** frontmatter 里的一句话描述，用于清单 */
    val description: String get() = frontmatter["description"]?.trim().orEmpty()

    /** frontmatter 里的任意一个文本字段；没有或不是文本时返回 null */
    fun meta(key: String): String? = frontmatter[key]?.trim()?.ifEmpty { null }

    /** frontmatter 里的任意一个数字字段；YAML 会按大小解析成 Int/Long，统一转成 Long */
    fun metaLong(key: String): Long? = when (val value = frontmatter.toMap()[key]) {
        is Number -> value.toLong()
        is String -> value.trim().toLongOrNull()
        else -> null
    }

    val aliases: List<String> get() = frontmatter.getList("aliases")

    /** 去掉 frontmatter 后的正文 */
    val body: String get() = SkillFrontmatterParser.extractBody(content)

    /** 给用户看的正文：`[stated]` 是写给模型的标记，界面上不显示 */
    val displayBody: String get() = body.replace(statedMarkerRegex, "$1")

    /**
     * 编辑页里的正文。frontmatter 读不出来时（比如某个值里有没加引号的冒号）整段原文都算正文：
     * 那一段在各个输入框里都看不到，不留在正文里的话一保存就被悄悄换掉了。
     */
    val editableBody: String get() = if (frontmatter.toMap().isEmpty()) content else body

    /** 所在目录，根目录下的文件是 "/" */
    val directory: String get() = path.substringBeforeLast('/').ifEmpty { "/" }

    /**
     * 是不是一天的日记。日记不进清单、不直接给模型读写，只由压缩写入、由整理消费。
     *
     * 只认 /diary/YYYY-MM-DD.md：日记按日期排队，名字解析不出日期的那种留在库里当普通文件，
     * 否则它既被工具藏起来、又永远排不上消化，等于凭空消失。
     */
    val isDiary: Boolean get() = diaryDateOf(path) != null

    /**
     * 每次对话开头整篇交给模型的文件：profile、preferences 和钉选文件。
     *
     * 内容已经在系统提示词里，读工具再取一遍只会让模型以为自己没看过，
     * 于是反复读同一个文件。所以 [MemoryTools] 对这类路径只回版本、不回正文。
     */
    val isAlwaysInContext: Boolean
        get() = pinned || path == PROFILE_PATH || path == PREFERENCES_PATH

    /** 去掉目录和 .md 后缀的文件名 */
    val name: String get() = path.substringAfterLast('/').removeSuffix(".md")

    /** 界面上显示的标题：frontmatter 里的 title，没写时从文件名推出来（frontend-tooling 显示成 Frontend Tooling） */
    val title: String get() = frontmatter["title"]?.trim()?.ifEmpty { null } ?: memoryTitleOf(name)

    /**
     * 用编辑页分开填的各项拼出新的文件内容。
     *
     * name 跟着路径走，不由用户填；留空的项不写；frontmatter 里其他的键原样保留。
     */
    fun contentWith(title: String, description: String, aliases: List<String>, body: String): String {
        val values = linkedMapOf<String, Any?>("name" to name)
        title.toSingleLine().takeIf { it.isNotEmpty() }?.let { values["title"] = it }
        description.toSingleLine().takeIf { it.isNotEmpty() }?.let { values["description"] = it }
        aliases.takeIf { it.isNotEmpty() }?.let { values["aliases"] = it }
        frontmatter.toMap().forEach { (key, value) -> if (key !in editableKeys) values[key] = value }
        return SkillFrontmatterParser.compose(values, body)
    }

    companion object {
        const val PROFILE_PATH = "/profile.md"
        const val PREFERENCES_PATH = "/preferences.md"

        /** 日记所在目录；现在是压缩块，一天可以有多个文件 */
        const val DIARY_DIR = "/diary"

        /** 系统自己写的文件（日记块）用这个上限，不受模型的写作预算约束 */
        const val MAX_BYTES = 48 * 1024

        /**
         * /recall.md 单独一档。
         *
         * 它不进上下文（每轮只从里面检索 3 条），体积不影响 token；上限只防单行失控。
         * 560 条 × 平均 80 字节已经到了 44KB，和 [MAX_BYTES] 只差一点，
         * 用同一个上限的话条数还没到就先被字节卡住了。
         */
        const val RECALL_MAX_BYTES = 128 * 1024

        /**
         * 模型能写的记忆文件统一用这个上限。正文目标 600 字（约 1.8KB），这里留一倍余量：
         * 只拦单文件失控，不替代提示词里"超了就精简"的要求。
         */
        const val MAX_MEMORY_BYTES = 4 * 1024

        /** 最多钉选几个：再多清单就空了，模型反而不知道还有什么可读 */
        const val MAX_PINNED_FILES = 10

        // 与 data.ai.RECALL_PATH 相同的路径；data.model 不反向依赖 data.ai，这里留一份字面量
        private const val RECALL_FILE = "/recall.md"

        /**
         * 这个路径适用的字节上限。
         *
         * 模型能写的记忆文件（profile、preferences、主题文件）统一到 [MAX_MEMORY_BYTES]；
         * 日记块由系统自己写、每次整块注入，用 [MAX_BYTES]；recall 只被检索、不进上下文，
         * 单独放宽到 [RECALL_MAX_BYTES]，好让条数上限先起作用。
         */
        fun limitBytesOf(path: String): Int = when {
            path == RECALL_FILE -> RECALL_MAX_BYTES
            diaryDateOf(path) != null -> MAX_BYTES
            else -> MAX_MEMORY_BYTES
        }

        private const val MAX_PATH_LENGTH = 128
        private val blockSuffixRegex = Regex("""(-\d{1,6})+""")

        /** 某一天的日记路径；一天一个文件的老格式，只有升级前写下的日记还长这样 */
        fun diaryPathOf(date: LocalDate): String = "$DIARY_DIR/$date.md"

        /** 压缩块的路径：一天可以有多个块，名字是「日期-时分秒」 */
        fun blockPathOf(name: String): String = "$DIARY_DIR/$name.md"

        /**
         * 日记路径对应的日期，不是日记时返回 null。
         *
         * 认两种名字：`2026-10-29`（老的按天日记）和 `2026-10-29-143012`（压缩块）。
         * 只取前十个字符解析日期，剩下的部分不参与判断——但前缀必须是完整日期，
         * 否则像 `notes-2026-10-29.md` 这种普通文件会被误当日记藏起来。
         */
        fun diaryDateOf(path: String): LocalDate? {
            if (!path.startsWith("$DIARY_DIR/") || !path.endsWith(".md")) return null
            val name = path.removePrefix("$DIARY_DIR/").removeSuffix(".md")
            if (name.length < 10) return null
            val date = runCatching { LocalDate.parse(name.take(10)) }.getOrNull() ?: return null
            // 日期之后只能是空的（老的按天日记）或 -数字（块的时分秒、重名序号），
            // 别把 `/diary/2026-10-22-notes.md` 这种当日记藏起来
            val rest = name.substring(10)
            if (rest.isNotEmpty() && !rest.matches(blockSuffixRegex)) return null
            return date
        }

        /** 规范化模型或用户给出的路径，不合法时返回 null */
        fun normalizePath(raw: String): String? {
            val path = raw.trim().let { if (it.startsWith("/")) it else "/$it" }
            if (path.length > MAX_PATH_LENGTH || !path.endsWith(".md")) return null
            if (path.any { it.isISOControl() || it == '\\' }) return null
            val segments = path.removePrefix("/").split("/")
            if (segments.any { it.isBlank() || it != it.trim() || it.startsWith(".") }) return null
            return path
        }
    }
}

// 编辑页有对应输入框的键，加上跟着路径走的 name
private val editableKeys = setOf("name", "title", "description", "aliases")

// 清单里一个文件占一行，标题和描述里不能有换行
private fun String.toSingleLine(): String = replace(Regex("\\s+"), " ").trim()

// 列表项开头的 [stated] 标记，保留前面的列表符号
private val statedMarkerRegex = Regex("""(?m)^(\s*[-*+]\s+)\[stated\]\s*""", RegexOption.IGNORE_CASE)

// 每次都全文注入的两个文件排在最前，其余目录按记忆格式约定的顺序
private val pinnedPathOrder = listOf(MemoryFile.PROFILE_PATH, MemoryFile.PREFERENCES_PATH)
private val directoryOrder = listOf("/", MemoryFile.DIARY_DIR, "/topics", "/areas", "/people")

// 排在最后的文件：短期召回库是后台写的，界面上放它下面方便对照
private val trailingPaths = listOf("/recall.md")

private fun <T> List<T>.orderOf(item: T) = indexOf(item).let { if (it < 0) size else it }

/** 把路径里用连字符或下划线拼的名字转成界面上的标题 */
fun memoryTitleOf(name: String): String =
    name.split('-', '_', ' ')
        .filter { it.isNotEmpty() }
        .joinToString(" ") { word -> word.replaceFirstChar { it.titlecase() } }

/** 按目录分组，用于在界面上展示 */
fun List<MemoryFile>.groupByDirectory(): List<Pair<String, List<MemoryFile>>> =
    sortedWith(
        compareBy(
            { pinnedPathOrder.orderOf(it.path) },
            // 钉选的紧跟 profile、preferences；它们都是每次整篇给出的那一类
            { if (it.pinned) 0 else 1 },
            { if (it.path in trailingPaths) 1 else 0 },
            { it.path },
        )
    )
        // 钉选文件不管原来在哪个目录，都并到根目录那一组去：和 profile、preferences 摆在一起
        .groupBy { if (it.pinned) "/" else it.directory }
        .map { (directory, files) ->
            // 日记倒序：越新的越靠上。压缩块按「日期-时分秒」命名，名字倒排就是时间倒排；
            // 展开全部时，正在上下文里的那几块仍然留在顶部，不会一展开就被挤到列表末尾。
            // 比的是去掉 .md 的名字：带上后缀时「2026-11-03.md」会排在同一天的块前面
            directory to if (directory == MemoryFile.DIARY_DIR) {
                files.sortedByDescending { it.name }
            } else {
                files
            }
        }
        .sortedWith(compareBy({ directoryOrder.orderOf(it.first) }, { it.first }))

private fun memoryVersionOf(content: String): String =
    MessageDigest.getInstance("SHA-256")
        .digest(content.toByteArray())
        .joinToString("") { "%02x".format(it) }
        .take(12)
