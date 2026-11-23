package me.rerere.rikkahub.data.ai

import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlin.uuid.Uuid
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.prompts.UpcomingNote
import me.rerere.rikkahub.data.ai.prompts.buildProactiveInstruction
import me.rerere.rikkahub.data.ai.prompts.proactiveText
import me.rerere.rikkahub.data.ai.prompts.trimForProactive
import me.rerere.rikkahub.data.ai.prompts.proactiveReplyOrNull
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.toMessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProactiveMessageTest {

    private fun reply(vararg parts: UIMessagePart) = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = parts.toList(),
    )

    // ---- 回复判定 ----

    @Test
    fun `pass reply is dropped`() {
        assertNull(reply(UIMessagePart.Text("[PASS]")).proactiveReplyOrNull())
    }

    @Test
    fun `pass is case insensitive and may carry a reason`() {
        assertNull(reply(UIMessagePart.Text("[pass]")).proactiveReplyOrNull())
        assertNull(reply(UIMessagePart.Text("[PASS]（没什么好说的）")).proactiveReplyOrNull())
        assertNull(reply(UIMessagePart.Text("  [PASS]  ")).proactiveReplyOrNull())
    }

    @Test
    fun `blank reply is dropped instead of retried`() {
        assertNull(reply(UIMessagePart.Text("   \n ")).proactiveReplyOrNull())
    }

    @Test
    fun `thinking only reply is dropped`() {
        assertNull(reply(UIMessagePart.Text("<think>她好像不在，算了</think>")).proactiveReplyOrNull())
    }

    @Test
    fun `plain text is the message`() {
        assertEquals(
            "在做什么呢",
            reply(UIMessagePart.Text("  在做什么呢 ")).proactiveReplyOrNull()?.proactiveText(),
        )
    }

    @Test
    fun `think tags are stripped and the rest kept`() {
        assertEquals(
            "刚看到楼下在放烟花",
            reply(UIMessagePart.Text("<think>随便说点什么</think>\n刚看到楼下在放烟花"))
                .proactiveReplyOrNull()?.proactiveText(),
        )
    }

    @Test
    fun `thinking is kept as a reasoning part so the bubble matches a normal reply`() {
        val message = reply(UIMessagePart.Text("<think>她好像不在</think>\n那我先睡了"))
            .proactiveReplyOrNull()

        assertTrue(message!!.parts.any { it is UIMessagePart.Reasoning })
        assertEquals("那我先睡了", message.proactiveText())
    }

    @Test
    fun `reply with a tool call is dropped even if it has text`() {
        assertNull(
            reply(
                UIMessagePart.Text("我先看看"),
                UIMessagePart.Tool(toolCallId = "call_1", toolName = "workspace_shell", input = "{}"),
            ).proactiveReplyOrNull()
        )
    }

    // ---- 间隔 ----

    @Test
    fun `fixed interval always returns the same value`() {
        val schedule = ProactiveSchedule(minMinutes = 7, maxMinutes = 7)
        repeat(20) { assertEquals(7L, schedule.nextDelayMinutes()) }
    }

    @Test
    fun `random interval stays inside the range`() {
        val schedule = ProactiveSchedule(minMinutes = 15, maxMinutes = 30)
        repeat(200) {
            val delay = schedule.nextDelayMinutes()
            assertTrue("$delay out of range", delay in 15L..30L)
        }
    }

    @Test
    fun `invalid interval is clamped instead of never firing`() {
        assertEquals(1L, ProactiveSchedule(minMinutes = 0, maxMinutes = 0).nextDelayMinutes())
        assertEquals(5L, ProactiveSchedule(minMinutes = 5, maxMinutes = 1).nextDelayMinutes())
        val delay = ProactiveSchedule(minMinutes = -3, maxMinutes = 10).nextDelayMinutes()
        assertTrue("$delay out of range", delay in 1L..10L)
    }

    // ---- 免打扰 ----

    @Test
    fun `dnd across midnight`() {
        val start = LocalTime.of(23, 0)
        val end = LocalTime.of(8, 0)

        assertTrue(isInDnd(LocalTime.of(23, 30), start, end))
        assertTrue(isInDnd(LocalTime.of(0, 30), start, end))
        assertTrue(isInDnd(LocalTime.of(7, 59), start, end))
        assertFalse(isInDnd(LocalTime.of(8, 0), start, end))
        assertFalse(isInDnd(LocalTime.of(12, 0), start, end))
        assertFalse(isInDnd(LocalTime.of(22, 59), start, end))
    }

    @Test
    fun `dnd inside the same day`() {
        val start = LocalTime.of(12, 0)
        val end = LocalTime.of(14, 0)

        assertTrue(isInDnd(LocalTime.of(12, 0), start, end))
        assertTrue(isInDnd(LocalTime.of(13, 59), start, end))
        assertFalse(isInDnd(LocalTime.of(14, 0), start, end))
    }

    @Test
    fun `same start and end means dnd is off`() {
        val time = LocalTime.of(9, 0)
        assertFalse(isInDnd(time, time, time))
    }

    @Test
    fun `minutes until dnd ends rolls over to tomorrow`() {
        val start = LocalTime.of(23, 0)
        val end = LocalTime.of(8, 0)

        assertEquals(510L, minutesUntilDndEnd(LocalTime.of(23, 30), start, end))
        assertEquals(60L, minutesUntilDndEnd(LocalTime.of(7, 0), start, end))
        assertEquals(0L, minutesUntilDndEnd(LocalTime.of(12, 0), start, end))
    }

    @Test
    fun `结束前最后一分钟按一分钟算 不会被当成已经结束`() {
        val start = LocalTime.of(22, 30)
        val end = LocalTime.of(5, 0)

        // 只剩 30 秒时截断成 0，原来会被算成「已经过了」，直接排到明天
        assertEquals(1L, minutesUntilDndEnd(LocalTime.of(4, 59, 30), start, end))
        assertEquals(1L, minutesUntilDndEnd(LocalTime.of(4, 59, 0), start, end))
    }

    @Test
    fun `免打扰结束后能算出过了多少分钟`() {
        val start = LocalTime.of(22, 30)
        val end = LocalTime.of(5, 0)

        assertEquals(58L, minutesSinceDndEnd(LocalTime.of(5, 58), start, end))
        assertEquals(0L, minutesSinceDndEnd(LocalTime.of(5, 0), start, end))
        assertNull(minutesSinceDndEnd(LocalTime.of(3, 0), start, end))
    }

    @Test
    fun `同一天的免打扰也算得对`() {
        val start = LocalTime.of(12, 0)
        val end = LocalTime.of(14, 0)

        assertEquals(10L, minutesSinceDndEnd(LocalTime.of(14, 10), start, end))
        assertNull(minutesSinceDndEnd(LocalTime.of(13, 0), start, end))
    }

    @Test
    fun `休眠被压到醒来才跑时 这一轮重新锚到免打扰结束时刻`() {
        val start = LocalTime.of(22, 30)
        val end = LocalTime.of(5, 0)
        val schedule = ProactiveSchedule(minMinutes = 90, maxMinutes = 120)

        // 用户实际遇到的那次：5:00 结束，5:58 才发——比最短间隔还早 32 分钟
        val delay = dndCooldownMinutes(LocalTime.of(5, 58), start, end, schedule)!!

        val fireAt = LocalTime.of(5, 58).plusMinutes(delay)
        assertTrue("实际排到 $fireAt", fireAt >= LocalTime.of(6, 30) && fireAt <= LocalTime.of(7, 0))
    }

    @Test
    fun `已经过了最短间隔就不再推迟`() {
        val start = LocalTime.of(22, 30)
        val end = LocalTime.of(5, 0)
        val schedule = ProactiveSchedule(minMinutes = 90, maxMinutes = 120)

        assertNull(dndCooldownMinutes(LocalTime.of(7, 30), start, end, schedule))
    }

    // ---- 指令 ----

    @Test
    fun `instruction carries the time and the pass escape hatch`() {
        val text = buildProactiveInstruction(
            now = ZonedDateTime.of(2026, 10, 31, 19, 50, 0, 0, ZoneId.of("Asia/Shanghai")),
            minutesSinceUserMessage = 47,
            minutesSinceAssistantMessage = 133,
        )

        assertTrue(text.contains("[自动触发]"))
        assertTrue(text.contains("10月31日 19:50"))
        assertTrue(text.contains("周六"))
        assertTrue(text.contains("47 分钟"))
        assertTrue(text.contains("2 小时 13 分"))
        assertTrue(text.contains("[PASS]"))
        // 指令要短：模型会照着输入的篇幅决定自己说多长
        assertTrue("instruction is too long: ${text.length}", text.length < 260)
    }

    @Test
    fun `instruction omits the last speech line when it never spoke`() {
        val text = buildProactiveInstruction(
            now = ZonedDateTime.of(2026, 10, 31, 9, 5, 0, 0, ZoneId.of("Asia/Shanghai")),
            minutesSinceUserMessage = 5,
            minutesSinceAssistantMessage = null,
        )

        assertFalse(text.contains("最后一次发言"))
        assertTrue(text.contains("5 分钟"))
    }

    @Test
    fun `instruction still reads well without any history timing`() {
        val text = buildProactiveInstruction(
            now = ZonedDateTime.of(2026, 10, 31, 9, 5, 0, 0, ZoneId.of("Asia/Shanghai")),
            minutesSinceUserMessage = null,
            minutesSinceAssistantMessage = null,
        )

        assertTrue(text.contains("[自动触发]"))
        assertTrue(text.contains("[PASS]"))
        // 没有任何历史时间也要能读通，不能留下空行或半句话
        assertFalse(text.contains("距对方"))
        assertFalse(text.contains("距你"))
        assertTrue(text.length < 200)
    }

    @Test
    fun `稍后有纸条时只陈述事实，不给任何倾向`() {
        val text = buildProactiveInstruction(
            now = ZonedDateTime.of(2026, 10, 31, 19, 50, 0, 0, ZoneId.of("Asia/Shanghai")),
            minutesSinceUserMessage = 47,
            minutesSinceAssistantMessage = 133,
            upcomingNote = UpcomingNote("提醒她吃药", minutesUntil = 25),
        )

        assertTrue(text.contains("【稍后有约定】"))
        assertTrue(text.contains("25 分钟后"))
        assertTrue(text.contains("提醒她吃药"))
        // 说不说由模型自己判断：不写"会像连发两条"、不写"不要提前说掉"、也不额外加一条 PASS 指引
        assertFalse(text.contains("连发"))
        assertFalse(text.contains("提前"))
        assertEquals(1, Regex("\\[PASS]").findAll(text).count())
    }

    @Test
    fun `没有待发纸条时提示词里不出现这一段`() {
        val text = buildProactiveInstruction(
            now = ZonedDateTime.of(2026, 10, 31, 19, 50, 0, 0, ZoneId.of("Asia/Shanghai")),
            minutesSinceUserMessage = 47,
            minutesSinceAssistantMessage = 133,
        )

        assertFalse(text.contains("稍后有约定"))
        assertFalse(text.contains("之前约好的消息"))
    }

    // ---- 配置 ----

    @Test
    fun `schedule reads the assistant settings`() {
        val schedule = ProactiveSchedule.of(
            Assistant(proactiveIntervalMinutes = 3, proactiveIntervalMaxMinutes = 9)
        )
        assertEquals(3, schedule.minMinutes)
        assertEquals(9, schedule.maxMinutes)
    }

    @Test
    fun `dnd window is null when either end cannot be parsed`() {
        assertNull(Assistant(proactiveDndStart = "oops").dndWindow())
        assertNull(Assistant(proactiveDndStart = "23:00", proactiveDndEnd = "23:00").dndWindow())
        assertEquals(
            LocalTime.of(23, 0) to LocalTime.of(8, 0),
            Assistant().dndWindow(),
        )
    }

    // ---- 精简上下文 ----

    private fun uiMessage(role: MessageRole, text: String, checkpoint: Boolean = false) =
        UIMessage(role = role, parts = listOf(UIMessagePart.Text(text)), isContextCheckpoint = checkpoint)

    @Test
    fun `trimmed context keeps the checkpoint and the last turns`() {
        val messages = buildList {
            repeat(20) { add(uiMessage(MessageRole.USER, "u$it")); add(uiMessage(MessageRole.ASSISTANT, "a$it")) }
            add(uiMessage(MessageRole.USER, "总结", checkpoint = true))
            repeat(20) { add(uiMessage(MessageRole.USER, "b$it")); add(uiMessage(MessageRole.ASSISTANT, "c$it")) }
        }

        val trimmed = messages.trimForProactive(turns = 3)

        assertEquals("总结", trimmed.first().toText())
        assertEquals(1 + 6, trimmed.size)   // 检查点 + 最近 3 轮
        assertEquals("b19", trimmed[5].toText())
        assertEquals("c19", trimmed[6].toText())
    }

    @Test
    fun `trimmed context never starts with an assistant message`() {
        // a1 是主动消息：历史里会出现连续两条 assistant，窗口正好从它开始时要丢掉
        val messages = listOf(
            uiMessage(MessageRole.USER, "u0"),
            uiMessage(MessageRole.ASSISTANT, "a0"),
            uiMessage(MessageRole.ASSISTANT, "a1"),
            uiMessage(MessageRole.USER, "u1"),
            uiMessage(MessageRole.ASSISTANT, "a2"),
            uiMessage(MessageRole.ASSISTANT, "a3"),
        )

        val trimmed = messages.trimForProactive(turns = 2)   // 取最后 4 条，开头是 a1

        assertEquals(MessageRole.USER, trimmed.first().role)
        assertEquals("u1", trimmed.first().toText())
    }

    @Test
    fun `trimmed context falls back when nothing user-like is left`() {
        val messages = listOf(
            uiMessage(MessageRole.ASSISTANT, "a0"),
            uiMessage(MessageRole.ASSISTANT, "a1"),
        )
        // 全被丢掉时宁可发完整历史，也不能发空上下文
        assertEquals(messages, messages.trimForProactive(turns = 1))
    }

    // ---- 用户活跃度 ----

    private val shanghai = TimeZone.of("Asia/Shanghai")
    private val now = Instant.parse("2026-11-02T02:00:00Z")

    private fun userMessage(minutesAgo: Long, text: String = "在吗") = UIMessage(
        role = MessageRole.USER,
        parts = listOf(UIMessagePart.Text(text)),
        createdAt = (now - minutesAgo.minutes).toLocalDateTime(shanghai),
    )

    private fun conversationOf(vararg messages: UIMessage) =
        Conversation.ofId(Uuid.random()).copy(messageNodes = messages.map { it.toMessageNode() })

    @Test
    fun `no user message means unknown`() {
        assertNull(emptyList<Conversation>().minutesSinceLatestUserMessage(now, shanghai))
        // 只有助手的发言不算：主动消息自己也会被记成助手消息，不能拿它当活跃依据
        assertNull(
            listOf(conversationOf(reply(UIMessagePart.Text("在"))))
                .minutesSinceLatestUserMessage(now, shanghai)
        )
    }

    @Test
    fun `the latest user message decides`() {
        val conversation = conversationOf(
            userMessage(minutesAgo = 40),
            reply(UIMessagePart.Text("嗯")),
            userMessage(minutesAgo = 3),
            reply(UIMessagePart.Text("好")),
        )

        assertEquals(3L, listOf(conversation).minutesSinceLatestUserMessage(now, shanghai))
    }

    @Test
    fun `speaking in another conversation also counts`() {
        val quiet = conversationOf(userMessage(minutesAgo = 90))
        val justSpoke = conversationOf(userMessage(minutesAgo = 2))

        assertEquals(2L, listOf(quiet, justSpoke).minutesSinceLatestUserMessage(now, shanghai))
    }

    @Test
    fun `idle threshold sits at five minutes`() {
        val threshold = PROACTIVE_USER_IDLE_MINUTES
        assertEquals(5L, threshold)

        val justInside = listOf(conversationOf(userMessage(minutesAgo = threshold - 1)))
            .minutesSinceLatestUserMessage(now, shanghai)!!
        val atThreshold = listOf(conversationOf(userMessage(minutesAgo = threshold)))
            .minutesSinceLatestUserMessage(now, shanghai)!!

        // 正好 5 分钟算已经安静下来，可以开口；4 分钟还在聊，必须让路
        assertEquals(threshold - 1, justInside)
        assertEquals(threshold, atThreshold)
        assertTrue(justInside < threshold)
    }

    // ---- 使用情况 ----

    @Test
    fun `usage line is compact and mentions the foreground app`() {
        val text = buildProactiveInstruction(
            now = ZonedDateTime.of(2026, 10, 31, 22, 10, 0, 0, ZoneId.of("Asia/Shanghai")),
            minutesSinceUserMessage = 30,
            minutesSinceAssistantMessage = 30,
            usage = ProactiveUsage(
                totalMinutes = 214,
                apps = listOf(
                    ProactiveUsage.AppUsage("微信", 82),
                    ProactiveUsage.AppUsage("小红书", 41),
                ),
                foregroundApp = "小红书",
            ),
        )

        assertTrue(text.contains("214 分钟"))
        assertTrue(text.contains("微信 82"))
        assertTrue(text.contains("现在在用 小红书"))
    }

    @Test
    fun `no usage means no usage line`() {
        val text = buildProactiveInstruction(
            now = ZonedDateTime.of(2026, 10, 31, 22, 10, 0, 0, ZoneId.of("Asia/Shanghai")),
            minutesSinceUserMessage = 30,
            minutesSinceAssistantMessage = null,
            usage = null,
        )

        assertFalse(text.contains("屏幕时间"))
    }
}
