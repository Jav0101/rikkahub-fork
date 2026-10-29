package me.rerere.rikkahub.data.ai

import me.rerere.rikkahub.data.model.MemoryFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

class MemoryBlockTest {

    private fun file(path: String, content: String) = MemoryFile(path, content, updatedAt = 0)

    /** [name] 就是文件名（不带 .md），日期从它前十个字符取，[at] 决定覆盖范围的起点 */
    private fun block(
        name: String,
        status: String?,
        at: String = "12:00",
        body: String = "某天的事",
    ): MemoryFile {
        val date = LocalDate.parse(name.take(10))
        val (hour, minute) = at.split(":").map { it.toInt() }
        val from = date.atTime(hour, minute).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val frontmatter = if (status == null) "" else """
            ---
            name: $name
            status: $status
            conversation: 3f2a8c1e
            fromMs: $from
            toMs: ${from + 3_600_000}
            ---
            
        """.trimIndent()
        return file("/diary/$name.md", frontmatter + body)
    }

    @Test
    fun `压缩块按 frontmatter 解析出状态与覆盖范围`() {
        val parsed = MemoryBlock.parse(
            block("2026-10-29-143012", "pending", at = "14:30", body = "去了医院")
        )!!
        assertEquals(MemoryBlock.Status.PENDING, parsed.status)
        assertTrue(parsed.isPending)
        assertEquals("3f2a8c1e", parsed.conversationId)
        assertEquals("去了医院", parsed.summary)
        assertEquals(LocalDate.of(2026, 10, 29), parsed.date)
        assertTrue(parsed.fromMs != null && parsed.toMs != null)
    }

    @Test
    fun `没有状态的老日记当成已整理`() {
        val legacy = MemoryBlock.parse(block("2026-10-22", null, body = "老日记"))!!
        assertEquals(MemoryBlock.Status.DIGESTED, legacy.status)
        assertNull(legacy.fromMs)
        assertEquals(LocalDate.of(2026, 10, 22), legacy.date)
    }

    @Test
    fun `日记目录之外的文件不是块`() {
        assertNull(MemoryBlock.parse(file("/topics/food.md", "拿铁")))
    }

    @Test
    fun `待整理的块按覆盖时间正序`() {
        val blocks = listOf(
            block("2026-10-29-160000", "pending", at = "16:00"),
            block("2026-10-29-140000", "pending", at = "14:00"),
        ).mapNotNull { MemoryBlock.parse(it) }
        assertEquals(
            listOf("2026-10-29-140000", "2026-10-29-160000"),
            blocks.pendingBlocks().map { it.name },
        )
    }

    @Test
    fun `锚点取今天之前最近一天和今天，今天有待整理时不重复注入`() {
        val today = LocalDate.of(2026, 10, 29)
        val blocks = listOf(
            block("2026-10-28", "digested"),
            block("2026-10-20", "digested"),
            block("2026-10-29-143012", "pending", at = "14:30"),
        ).mapNotNull { MemoryBlock.parse(it) }

        // 今天有待整理的块：锚点只到昨天，今天那篇不再注入（内容马上要再出现一遍）
        assertEquals(
            listOf(LocalDate.of(2026, 10, 28)),
            blocks.anchorBlocks(today).map { it.date },
        )
    }

    @Test
    fun `今天的块整理完之后，今天和昨天都留在锚点里`() {
        val today = LocalDate.of(2026, 10, 29)
        val blocks = listOf(
            block("2026-10-28", "digested"),
            block("2026-10-29-143012", "digested", at = "14:30"),
        ).mapNotNull { MemoryBlock.parse(it) }

        assertEquals(
            listOf(LocalDate.of(2026, 10, 28), LocalDate.of(2026, 10, 29)),
            blocks.anchorBlocks(today).map { it.date },
        )
    }

    @Test
    fun `锚点覆盖的日期不召回`() {
        val today = LocalDate.of(2026, 10, 29)
        val blocks = listOf(block("2026-10-28", "digested")).mapNotNull { MemoryBlock.parse(it) }
        assertEquals(setOf(LocalDate.of(2026, 10, 28)), blocks.anchorDates(today))
    }
}
