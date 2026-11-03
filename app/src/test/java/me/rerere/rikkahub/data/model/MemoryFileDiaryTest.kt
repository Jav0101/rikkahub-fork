package me.rerere.rikkahub.data.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class MemoryFileDiaryTest {
    private fun file(path: String) = MemoryFile(path = path, content = "- x\n", updatedAt = 0)

    @Test
    fun `a diary path round trips through its date`() {
        val date = LocalDate.of(2026, 10, 22)

        assertEquals("/diary/2026-10-22.md", MemoryFile.diaryPathOf(date))
        assertEquals(date, MemoryFile.diaryDateOf(MemoryFile.diaryPathOf(date)))
    }

    @Test
    fun `only dated files under the diary directory are diaries`() {
        assertTrue(file("/diary/2026-10-22.md").isDiary)
        assertFalse(file("/profile.md").isDiary)
        assertFalse(file("/topics/2026-10-22.md").isDiary)
        assertFalse(file("/diary/notes.md").isDiary)
        assertFalse(file("/diary").isDiary)
    }

    @Test
    fun `a path that is not a diary has no date`() {
        assertNull(MemoryFile.diaryDateOf("/profile.md"))
        assertNull(MemoryFile.diaryDateOf("/diary/notes.md"))
        assertNull(MemoryFile.diaryDateOf("/diary/2026-10-22.txt"))
    }

    @Test
    fun `diaries sort right after the pinned files and before topics`() {
        val groups = listOf(
            file("/topics/food.md"),
            file("/diary/2026-10-21.md"),
            file("/recall.md"),
            file("/preferences.md"),
            file("/profile.md"),
        ).groupByDirectory()

        assertEquals(
            listOf("/", "/diary", "/topics"),
            groups.map { it.first },
        )
        // recall 排在根目录这一组的最后
        assertEquals(listOf("/profile.md", "/preferences.md", "/recall.md"), groups[0].second.map { it.path })
        assertEquals(listOf("/diary/2026-10-21.md"), groups[1].second.map { it.path })
        assertEquals(listOf("/topics/food.md"), groups[2].second.map { it.path })
    }

    @Test
    fun `diary blocks are listed newest first`() {
        val groups = listOf(
            file("/diary/2026-10-30-091500.md"),
            file("/diary/2026-11-03.md"),
            file("/diary/2026-10-22-204512.md"),
            file("/diary/2026-11-03-101530.md"),
            file("/topics/food.md"),
        ).groupByDirectory()

        // 界面按时间倒序：越新的越靠上，展开全部时正在上下文里的那几块仍留在顶部
        assertEquals("/diary", groups[0].first)
        assertEquals(
            listOf(
                "/diary/2026-11-03-101530.md",
                "/diary/2026-11-03.md",
                "/diary/2026-10-30-091500.md",
                "/diary/2026-10-22-204512.md",
            ),
            groups[0].second.map { it.path },
        )
        // 其他目录还是按名字正序
        assertEquals(listOf("/topics/food.md"), groups[1].second.map { it.path })
    }
}
