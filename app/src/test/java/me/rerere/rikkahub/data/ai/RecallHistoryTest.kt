package me.rerere.rikkahub.data.ai

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.prompts.buildRecallReminder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

/**
 * 召回块随回复常驻历史：位置要还原成当初发出去的那一份，否则前缀变了，
 * 缓存白算，模型也会看到自己没说过的话。
 */
class RecallHistoryTest {
    private val entries = listOf(
        RecallEntry(LocalDate.of(2026, 11, 18), "她说想去杭州出差"),
        RecallEntry(LocalDate.of(2026, 11, 16), "下周三出发"),
    )

    private fun assistantWith(snapshot: String?) = UIMessage.assistant("好呀").copy(recallSnapshot = snapshot)

    @Test
    fun `留档的块回到那条回复的正前方`() {
        val messages = listOf(
            UIMessage.user("明天要去杭州"),
            assistantWith(MemoryRecall.encodeSnapshot(entries)),
            UIMessage.user("那边天气怎么样"),
        )

        val out = messages.withRecallBlocks(emptyList())

        assertEquals(4, out.size)
        assertEquals(MessageRole.USER, out[1].role)
        assertTrue(out[1].isSynthetic)
        // 逐字节等于当初发出去的那一段，前缀对得上才谈得上缓存
        assertEquals(buildRecallReminder(entries), (out[1].parts.single() as UIMessagePart.Text).text)
    }

    @Test
    fun `没有留档也没有新召回时原样返回`() {
        val messages = listOf(UIMessage.user("在吗"), UIMessage.assistant("在"))

        assertSame(messages, messages.withRecallBlocks(emptyList()))
    }

    @Test
    fun `本轮的召回接在最后一条用户消息之后`() {
        val messages = listOf(UIMessage.user("在吗"))

        val out = messages.withRecallBlocks(entries)

        assertEquals(2, out.size)
        assertTrue(out.last().isSynthetic)
        assertEquals(MessageRole.USER, out.last().role)
    }

    @Test
    fun `正在生成的回复不会补第二遍`() {
        // 第二步起回复已经带上留档，这时不能再按本轮召回补一次，否则同一段出现两遍
        val messages = listOf(
            UIMessage.user("在吗"),
            assistantWith(MemoryRecall.encodeSnapshot(entries)),
        )

        val out = messages.withRecallBlocks(entries)

        assertEquals(3, out.size)
        assertEquals(buildRecallReminder(entries), (out[1].parts.single() as UIMessagePart.Text).text)
        assertEquals(MessageRole.ASSISTANT, out[2].role)
    }

    @Test
    fun `还没写留档的回复用本轮召回补在前面`() {
        val messages = listOf(UIMessage.user("在吗"), UIMessage.assistant(""))

        val out = messages.withRecallBlocks(entries)

        assertEquals(3, out.size)
        assertTrue(out[1].isSynthetic)
        assertEquals(MessageRole.ASSISTANT, out.last().role)
    }

    @Test
    fun `历史里出现过的条目不再重复召回`() {
        val history = listOf(
            UIMessage.user("在吗"),
            assistantWith(MemoryRecall.encodeSnapshot(entries)),
        )

        val recalled = MemoryRecall.recalledInHistory(history)

        assertEquals(entries.map { it.id }.toSet(), recalled)
        // 同一批条目再检索一次，全被排除掉：一个分项都不该被算进来
        val result = MemoryRecall.searchWithDiagnostics(
            entries = entries,
            query = "想去杭州出差",
            today = LocalDate.of(2026, 11, 20),
            exclusion = RecallExclusion(entries = recalled),
        )
        assertTrue(result.entries.isEmpty())
    }

    @Test
    fun `删掉一条之后留档里不再有它`() {
        val snapshot = MemoryRecall.encodeSnapshot(entries)

        val stripped = MemoryRecall.dropFromSnapshot(snapshot, "下周三出发")

        assertEquals(MemoryRecall.encodeSnapshot(entries.take(1)), stripped)
        assertFalse(stripped!!.contains("下周三出发"))
    }

    @Test
    fun `删掉唯一一条后留档清空`() {
        val snapshot = MemoryRecall.encodeSnapshot(entries.take(1))
        assertEquals(null, MemoryRecall.dropFromSnapshot(snapshot, "她说想去杭州出差"))
    }

    @Test
    fun `留档里没有这条时原样返回`() {
        val snapshot = MemoryRecall.encodeSnapshot(entries)
        assertSame(snapshot, MemoryRecall.dropFromSnapshot(snapshot, "完全无关的一句话"))
    }
}
