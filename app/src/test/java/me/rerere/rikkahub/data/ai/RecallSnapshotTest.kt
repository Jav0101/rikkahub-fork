package me.rerere.rikkahub.data.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

/**
 * 召回留档（消息上的快照）和"删掉某条"的纯 JVM 单测。
 *
 * 两件事分开测：快照只管把条目编成文本再读回来，删除只管从文件内容里摘掉对应的行。
 * 都不碰 Android/仓库，跑起来不依赖数据库。
 */
class RecallSnapshotTest {
    private fun e(date: String, text: String, block: String? = null) =
        RecallEntry(LocalDate.parse(date), text, block)

    @Test
    fun `快照编解码往返不丢内容`() {
        val entries = listOf(
            e("2026-11-04", "准备尝尝蒲烧鳗鱼饭团，之前金枪鱼鱼籽的觉得好吃"),
            e("2026-11-03", "想借远程操作，明天晚上出门也能干活"),
            e("2026-11-02", "远程操作家里的闲置笔记本时断线"),
        )
        val decoded = MemoryRecall.decodeSnapshot(MemoryRecall.encodeSnapshot(entries))
        assertEquals(entries, decoded)
    }

    @Test
    fun `快照为空或格式不对时不抛异常`() {
        assertTrue(MemoryRecall.decodeSnapshot(null).isEmpty())
        assertTrue(MemoryRecall.decodeSnapshot("").isEmpty())
        // 没有分隔符、日期不合法、正文为空，都是坏行，跳过而不是崩掉
        val broken = "没有分隔符\n2026-13-45\t日期不合法\n2026-11-04\t\n"
        assertTrue(MemoryRecall.decodeSnapshot(broken).isEmpty())
    }

    @Test
    fun `快照只保留能读的行`() {
        val text = "2026-11-04\t正常一条\n坏行\n2026-11-03\t另一条"
        val decoded = MemoryRecall.decodeSnapshot(text)
        assertEquals(listOf("正常一条", "另一条"), decoded.map { it.text })
    }

    @Test
    fun `删除按正文匹配并保留其余行`() {
        val content = """
            - (2026-11-04) 准备尝尝蒲烧鳗鱼饭团
            - (2026-11-03) 想借远程操作出门也能干活
            - (2026-11-02) 远程操作家里的笔记本时断线
        """.trimIndent()

        val removal = MemoryRecall.removeEntries(content, setOf("想借远程操作出门也能干活"))

        val kept = removal!!.content.lines().filter { it.isNotBlank() }
        assertEquals(2, kept.size)
        assertTrue(kept.none { it.contains("想借远程操作") })
        assertTrue(kept.any { it.contains("蒲烧鳗鱼饭团") })
        assertTrue(kept.any { it.contains("远程操作家里的笔记本") })
    }

    @Test
    fun `同一句话跨天写成多行时一起删掉`() {
        // 同一件事隔几天又说一遍会写成多行；用户点的是"这件事别再想起来"，
        // 只留其中一行等于没删
        val content = """
            - (2026-11-04) 她的旧手机要格式化
            - (2026-11-01) 她的旧手机要格式化
            - (2026-10-30) 别的话题
        """.trimIndent()

        val removal = MemoryRecall.removeEntries(content, setOf("她的旧手机要格式化"))

        assertEquals(2, removal!!.removedLines.size)
        assertEquals(1, removal.content.lines().count { it.isNotBlank() })
    }

    @Test
    fun `删掉的行原样留下块标记以便撤销`() {
        val content = "- (2026-11-04) 一条记忆 <!-- b:2026-11-04-091200 -->"
        val removal = MemoryRecall.removeEntries(content, setOf("一条记忆"))
        assertEquals(
            listOf("- (2026-11-04) 一条记忆 <!-- b:2026-11-04-091200 -->"),
            removal!!.removedLines,
        )
    }

    @Test
    fun `没匹配到任何行时返回 null 而不是空内容`() {
        val content = "- (2026-11-04) 一条记忆"
        assertNull(MemoryRecall.removeEntries(content, setOf("库里没有的话")))
        // 目标集合为空也当作没删，调用方据此跳过写入
        assertNull(MemoryRecall.removeEntries(content, emptySet()))
    }

    @Test
    fun `删光全部条目时返回空内容`() {
        val content = "- (2026-11-04) 只有这一条"
        val removal = MemoryRecall.removeEntries(content, setOf("只有这一条"))
        assertEquals("", removal!!.content)
    }

    @Test
    fun `解析不出的行不受删除影响`() {
        // 文件头、空行这类行解析不出条目，删除时原样保留，不能顺手清掉
        val content = "# 召回库\n\n- (2026-11-04) 一条记忆\n"
        val removal = MemoryRecall.removeEntries(content, setOf("一条记忆"))
        assertTrue(removal!!.content.contains("# 召回库"))
    }
}
