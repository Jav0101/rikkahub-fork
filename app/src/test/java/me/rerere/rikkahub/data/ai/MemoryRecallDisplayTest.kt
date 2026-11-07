package me.rerere.rikkahub.data.ai

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate

/** /recall.md 的查看顺序：倒着看，今天在最上面 */
class MemoryRecallDisplayTest {

    @Test
    fun `查看时新的在上`() {
        val content = """
            - (2026-11-05) 旧的
            - (2026-11-06) 中间
            - (2026-11-07) 新的
        """.trimIndent()

        val shown = MemoryRecall.displayOrder(content)

        assertEquals(
            listOf("(2026-11-07)", "(2026-11-06)", "(2026-11-05)"),
            shown.lines().map { it.substringAfter("- ").take(12) },
        )
    }

    @Test
    fun `空行被去掉 免得一条清单被切成几段`() {
        val shown = MemoryRecall.displayOrder("- (2026-11-06) 甲\n\n- (2026-11-07) 乙\n")

        assertEquals("- (2026-11-07) 乙\n- (2026-11-06) 甲", shown)
    }

    @Test
    fun `倒过来之后每一条都还能解析出原来的日期`() {
        val content = """
            - (2026-11-05) 旧的
            - (2026-11-07) 新的
        """.trimIndent()

        val dates = MemoryRecall.parse(MemoryRecall.displayOrder(content)).map { it.date }

        assertEquals(listOf(LocalDate.of(2026, 11, 7), LocalDate.of(2026, 11, 5)), dates)
    }

    @Test
    fun `空文件不会炸`() {
        assertEquals("", MemoryRecall.displayOrder(""))
    }
}
