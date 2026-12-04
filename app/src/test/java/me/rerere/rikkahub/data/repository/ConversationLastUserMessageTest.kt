package me.rerere.rikkahub.data.repository

import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import kotlin.uuid.Uuid
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 会话里"最后一条用户消息"的计算。
 *
 * 这里守的是一个把主动消息投递带偏的坑：以前是现扫最近 4 个节点找用户消息，
 * 而主动消息自己每发一条也占一个节点。连发 3 条之后，那个窗口里最近的记录全是助手说的，
 * 用户那句被挤出扫描范围，窗口就被判成"没人说过话"，投递一路往旧对话掉。
 *
 * 现在这个时间跟着会话存进数据库，主动消息发得再多也不影响。
 */
class ConversationLastUserMessageTest {

    private fun at(text: String): LocalDateTime = LocalDateTime.parse(text)

    private fun user(text: String, time: String) =
        UIMessage.user(text).copy(createdAt = at(time))

    private fun assistant(text: String, time: String) =
        UIMessage.assistant(text).copy(createdAt = at(time))

    private fun conversationOf(vararg messages: UIMessage) = Conversation(
        assistantId = Uuid.random(),
        messageNodes = messages.map { MessageNode.of(it) },
    )

    private fun millisOf(time: String): Long =
        at(time).toInstant(TimeZone.currentSystemDefault()).toEpochMilliseconds()

    @Test
    fun `主动消息再多也找得到最后一条用户消息`() {
        // 用户说完之后连着来了 5 条主动消息：回到旧的"只看 4 个节点"就会扫不到
        val conversation = conversationOf(
            user("在吗", "2026-12-03T20:00:00"),
            assistant("在", "2026-12-03T20:00:10"),
            assistant("主动消息 1", "2026-12-03T20:27:00"),
            assistant("主动消息 2", "2026-12-03T20:44:00"),
            assistant("主动消息 3", "2026-12-03T20:59:00"),
            assistant("主动消息 4", "2026-12-03T21:28:00"),
            assistant("主动消息 5", "2026-12-03T21:45:00"),
        )

        assertEquals(millisOf("2026-12-03T20:00:00"), conversation.lastUserMessageAtMillis())
    }

    @Test
    fun `没有用户消息时返回空`() {
        val conversation = conversationOf(
            assistant("主动消息 1", "2026-12-03T20:27:00"),
            assistant("主动消息 2", "2026-12-03T20:44:00"),
        )

        assertNull(conversation.lastUserMessageAtMillis())
    }

    @Test
    fun `切换分支后按选中的那条算`() {
        val early = user("早先那句", "2026-12-01T09:00:00")
        val later = user("后改的那句", "2026-12-03T09:00:00")
        val conversation = Conversation(
            assistantId = Uuid.random(),
            messageNodes = listOf(MessageNode(messages = listOf(early, later), selectIndex = 1)),
        )

        assertEquals(millisOf("2026-12-03T09:00:00"), conversation.lastUserMessageAtMillis())
    }

    @Test
    fun `空会话返回空`() {
        assertNull(Conversation(assistantId = Uuid.random(), messageNodes = emptyList()).lastUserMessageAtMillis())
    }
}
