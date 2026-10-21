package me.rerere.rikkahub.data.ai

import java.io.File
import java.text.Normalizer

/**
 * bge-small-zh-v1.5 的零依赖 WordPiece 分词。
 *
 * 语义对齐 HuggingFace tokenizers 的 BERT BasicTokenizer + WordPiece 兜底实现
 * （曾在同模型同语料上验证过）：小写 → NFD 规范化并去掉非间距音标（Mn）→
 * 空白/标点切开、CJK 逐字成词 → 贪婪最长匹配词表（子词带 ## 前缀）→ 失败输出 [UNK]。
 */
internal class WordPieceTokenizer private constructor(
    private val vocab: Map<String, Int>,
) {
    private val clsId: Int = vocab[CLS_TOKEN] ?: 101
    private val sepId: Int = vocab[SEP_TOKEN] ?: 102
    private val unkId: Int = vocab[UNK_TOKEN] ?: 100

    /**
     * 编码为 input_ids + attention_mask，自动加 [CLS]/[SEP] 并截断到 maxLen。
     */
    fun encode(text: String, maxLen: Int): Pair<IntArray, IntArray> {
        val limit = (maxLen - 2).coerceAtLeast(1)
        val body = ArrayList<Int>(limit)
        outer@ for (token in basicTokenize(text)) {
            if (body.size >= limit) break
            val pieces = wordPiece(token)
            if (pieces == null) {
                body.add(unkId)
            } else {
                for (p in pieces) {
                    if (body.size >= limit) break@outer
                    body.add(p)
                }
            }
        }
        val ids = IntArray(body.size + 2)
        ids[0] = clsId
        for (i in body.indices) ids[i + 1] = body[i]
        ids[ids.size - 1] = sepId
        val mask = IntArray(ids.size) { 1 }
        return ids to mask
    }

    /** 贪婪最长匹配；任一子词失败则整词视为 [UNK]（BERT 语义）。返回 null 表示整词 UNK。 */
    private fun wordPiece(token: String): List<Int>? {
        if (token.length > MAX_CHARS_PER_WORD) return null
        val ids = ArrayList<Int>(token.length)
        var start = 0
        while (start < token.length) {
            var end = token.length
            var found: Int? = null
            while (start < end) {
                val sub = (if (start > 0) "##" else "") + token.substring(start, end)
                val id = vocab[sub]
                if (id != null) {
                    found = id
                    break
                }
                end--
            }
            if (found == null) return null
            ids.add(found)
            start = end
        }
        return ids
    }

    private fun basicTokenize(text: String): List<String> {
        val lowered = Normalizer
            .normalize(text.lowercase(), Normalizer.Form.NFD)
            .filter { Character.getType(it) != Character.NON_SPACING_MARK.toInt() }
        val out = ArrayList<String>(lowered.length)
        val buf = StringBuilder()
        lowered.codePoints().forEach { cp ->
            when {
                Character.isWhitespace(cp) -> flush(buf, out)
                isPunct(cp) -> {
                    flush(buf, out)
                    out.add(String(Character.toChars(cp)))
                }

                isCjk(cp) -> {
                    flush(buf, out)
                    out.add(String(Character.toChars(cp)))
                }

                else -> buf.appendCodePoint(cp)
            }
        }
        flush(buf, out)
        return out
    }

    private fun flush(buf: StringBuilder, out: ArrayList<String>) {
        if (buf.isNotEmpty()) {
            out.add(buf.toString())
            buf.setLength(0)
        }
    }

    private fun isPunct(cp: Int): Boolean = when (cp) {
        in 0x21..0x2F, in 0x3A..0x40, in 0x5B..0x60, in 0x7B..0x7E -> true // ASCII 标点
        in 0xFF01..0xFF5E -> true // 全角标点
        in 0x3001..0x303F -> true // 、。〈〉《》「」『』【】〔〕〖〗
        0x00B7, 0x2013, 0x2014, 0x2018, 0x2019, 0x201C, 0x201D, 0x2026 -> true // · – — ‘ ’ “ ” …
        else -> false
    }

    private fun isCjk(cp: Int): Boolean = cp in 0x4E00..0x9FFF ||
        cp in 0x3400..0x4DBF ||
        cp in 0xF900..0xFAFF ||
        cp in 0x20000..0x2A6DF ||
        cp in 0x2A700..0x2B73F

    companion object {
        private const val CLS_TOKEN = "[CLS]"
        private const val SEP_TOKEN = "[SEP]"
        private const val UNK_TOKEN = "[UNK]"
        private const val MAX_CHARS_PER_WORD = 100

        /** 从 vocab.txt 读取词表：每行一个 token，行号即 id。 */
        fun fromFile(file: File): WordPieceTokenizer {
            val vocab = HashMap<String, Int>(30522)
            var i = 0
            file.useLines { lines ->
                for ((index, raw) in lines.withIndex()) {
                    val line = if (index == 0) raw.removePrefix("\uFEFF") else raw
                    if (line.isEmpty()) {
                        i++
                        continue
                    }
                    vocab[line] = i
                    i++
                }
            }
            require(vocab.isNotEmpty()) { "empty vocab: ${file.absolutePath}" }
            return WordPieceTokenizer(vocab)
        }
    }
}
