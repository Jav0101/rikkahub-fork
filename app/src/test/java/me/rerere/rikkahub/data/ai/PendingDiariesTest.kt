package me.rerere.rikkahub.data.ai

import me.rerere.rikkahub.data.model.MemoryFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

/**
 * 正在注入的那一份日记（最新的一份）永远不该被当成待整理，手动整理也一样。
 */
class PendingDiariesTest {
    private val memoryId = "m1"

    private fun diary(date: String, content: String = "- 那天的事") =
        MemoryFile(path = "/diary/$date.md", content = content, updatedAt = 0)

    @Test
    fun `只有一份日记时没有待整理的东西`() {
        val pending = pendingDiaries(listOf(diary("2026-10-24")), memoryId, automatic = true)
        assertTrue(pending.isEmpty())
    }

    @Test
    fun `多份日记里最新的那份不算待整理`() {
        val pending = pendingDiaries(
            files = listOf(diary("2026-10-24"), diary("2026-10-22"), diary("2026-10-25")),
            memoryId = memoryId,
            automatic = false,
        )
        assertEquals(listOf("/diary/2026-10-22.md", "/diary/2026-10-24.md"), pending.map { it.path })
        assertEquals(listOf(LocalDate.of(2026, 10, 22), LocalDate.of(2026, 10, 24)), pending.map { it.date })
        assertEquals(memoryId, pending.first().memoryId)
        assertEquals(false, pending.first().automatic)
    }

    @Test
    fun `空日记和普通文件都不占待整理名额`() {
        val pending = pendingDiaries(
            files = listOf(
                MemoryFile(path = "/profile.md", content = "- 住杭州", updatedAt = 0),
                MemoryFile(path = "/recall.md", content = "- (2026-10-20) 一件小事", updatedAt = 0),
                diary("2026-10-20", content = "  \n\n"),
                diary("2026-10-21"),
                diary("2026-10-22"),
            ),
            memoryId = memoryId,
            automatic = true,
        )
        // 空日记不算候选，所以 10-21 才是"最新的一份"之外的那份
        assertEquals(listOf("/diary/2026-10-21.md"), pending.map { it.path })
    }
}