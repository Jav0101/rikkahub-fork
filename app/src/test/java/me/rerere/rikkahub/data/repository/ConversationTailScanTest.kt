package me.rerere.rikkahub.data.repository

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.serialization.encodeToString
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.db.entity.MessageNodeEntity
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 补算历史会话时的反向扫描。
 *
 * 老做法是把整个会话读进来再倒着找；对话一长，内存和时间都花在跟这件事无关的历史上。
 * 这里守两件事：一是从末尾往前翻、翻到就停，二是分页边界别漏。
 */
class ConversationTailScanTest {

    private fun at(text: String): LocalDateTime = LocalDateTime.parse(text)

    private fun millisOf(text: String): Long =
        at(text).toInstant(TimeZone.currentSystemDefault()).toEpochMilliseconds()

    private fun user(text: String, time: String) =
        UIMessage.user(text).copy(createdAt = at(time))

    private fun assistant(text: String, time: String) =
        UIMessage.assistant(text).copy(createdAt = at(time))

    private fun node(index: Int, messages: List<UIMessage>, selectIndex: Int = messages.lastIndex) =
        MessageNodeEntity(
            id = "node-$index",
            conversationId = "conversation",
            nodeIndex = index,
            messages = JsonInstant.encodeToString(messages),
            selectIndex = selectIndex,
        )

    /** 按节点倒序排好的分页装载器，记录被读了几页 */
    private class Pages(
        private val nodes: List<MessageNodeEntity>,
        private val failingOffsets: Set<Int> = emptySet(),
    ) {
        var loads = 0
            private set

        suspend fun load(limit: Int, offset: Int): List<MessageNodeEntity>? {
            loads++
            if (offset in failingOffsets) return null
            if (offset >= nodes.size) return emptyList()
            return nodes.subList(offset, minOf(offset + limit, nodes.size))
        }
    }

    @Test
    fun `最后一条就是用户消息时，第一页就停`() = runBlocking {
        val nodes = (0 until 100).map { index ->
            if (index == 99) {
                node(index, listOf(user("最后一句", "2026-12-03T21:00:00")))
            } else {
                node(index, listOf(assistant("第 $index 条", "2026-12-03T20:00:00")))
            }
        }.reversed()
        val pages = Pages(nodes)

        val result = scanLastUserMessageAt { limit, offset -> pages.load(limit, offset) }

        assertEquals(millisOf("2026-12-03T21:00:00"), result)
        assertEquals("读完第一页就该停，不该继续往前翻", 1, pages.loads)
    }

    @Test
    fun `用户消息在一百多条之前也能翻到，且不多读`() = runBlocking {
        // 200 个节点，用户那句在最开头；倒序翻页要翻到最后一页才命中
        val nodes = (0 until 200).map { index ->
            if (index == 0) {
                node(index, listOf(user("很早那句", "2026-12-01T09:00:00")))
            } else {
                node(index, listOf(assistant("第 $index 条", "2026-12-02T09:00:00")))
            }
        }.reversed()
        val pages = Pages(nodes)

        val result = scanLastUserMessageAt { limit, offset -> pages.load(limit, offset) }

        assertEquals(millisOf("2026-12-01T09:00:00"), result)
        // 200 条、每页 32 条：第 7 页才装到第 1 条，命中后不再往下读
        assertEquals(7, pages.loads)
    }

    @Test
    fun `全是助手消息时返回空，读到最后一页就停`() = runBlocking {
        val nodes = (0 until 50).map { index ->
            node(index, listOf(assistant("主动消息 $index", "2026-12-03T20:00:00")))
        }.reversed()
        val pages = Pages(nodes)

        val result = scanLastUserMessageAt { limit, offset -> pages.load(limit, offset) }

        assertNull(result)
        // 50 条 = 32 + 18，第二页不满，说明到头了
        assertEquals(2, pages.loads)
    }

    @Test
    fun `某一页读不出来时跳过，继续往前翻`() = runBlocking {
        val nodes = (0 until 100).map { index ->
            if (index == 60) {
                node(index, listOf(user("被夹在中间那句", "2026-12-02T18:00:00")))
            } else {
                node(index, listOf(assistant("第 $index 条", "2026-12-02T19:00:00")))
            }
        }.reversed()
        // 第一页（最近 32 条）读失败，模拟单行过大
        val pages = Pages(nodes, failingOffsets = setOf(0))

        val result = scanLastUserMessageAt { limit, offset -> pages.load(limit, offset) }

        assertEquals(millisOf("2026-12-02T18:00:00"), result)
    }

    @Test
    fun `切过分支时按选中的那条算`() = runBlocking {
        val early = user("早先那句", "2026-12-01T09:00:00")
        val later = user("后改的那句", "2026-12-03T09:00:00")
        val nodes = listOf(node(0, listOf(early, later), selectIndex = 1))
        val pages = Pages(nodes)

        val result = scanLastUserMessageAt { limit, offset -> pages.load(limit, offset) }

        assertEquals(millisOf("2026-12-03T09:00:00"), result)
    }
}
