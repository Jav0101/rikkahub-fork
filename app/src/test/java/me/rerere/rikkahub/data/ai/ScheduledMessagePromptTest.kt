package me.rerere.rikkahub.data.ai

import java.time.ZoneId
import java.time.ZonedDateTime
import me.rerere.rikkahub.data.ai.prompts.buildScheduledMessageInstruction
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 到点唤醒时喂给模型的指令。纸条的正文和前因必须分开出现，
 * 否则模型分不清哪句是要说的、哪句只是背景。
 */
class ScheduledMessagePromptTest {

    private val now: ZonedDateTime =
        ZonedDateTime.of(2026, 11, 11, 7, 0, 0, 0, ZoneId.of("Asia/Shanghai"))

    @Test
    fun `纸条正文与前因分别出现`() {
        val text = buildScheduledMessageInstruction(
            now = now,
            note = "叫她起床，语气轻一点",
            context = "她昨晚赶项目到两点",
            minutesSinceUserMessage = 430,
            minutesSinceAssistantMessage = 480,
        )

        assertTrue(text.contains("叫她起床，语气轻一点"))
        assertTrue(text.contains("她昨晚赶项目到两点"))
        assertTrue(text.contains("要做什么"))
        assertTrue(text.contains("前因"))
    }

    @Test
    fun `没有前因就不出现那一行`() {
        val text = buildScheduledMessageInstruction(
            now = now,
            note = "问一句结果",
            context = "",
            minutesSinceUserMessage = null,
            minutesSinceAssistantMessage = null,
        )

        assertTrue(text.contains("问一句结果"))
        assertFalse(text.contains("前因"))
    }

    @Test
    fun `保留不说话的退路`() {
        val text = buildScheduledMessageInstruction(
            now = now,
            note = "问一句结果",
            context = "",
            minutesSinceUserMessage = null,
            minutesSinceAssistantMessage = null,
        )

        // 隔了半天事情可能已经不需要提了，硬说一句反而奇怪
        assertTrue(text.contains("[PASS]"))
    }

    @Test
    fun `说不说交给模型自己判断，不给任何时机上的限制`() {
        val text = buildScheduledMessageInstruction(
            now = now,
            note = "问一句结果",
            context = "",
            minutesSinceUserMessage = 5,
            minutesSinceAssistantMessage = 2,
        )

        assertTrue(text.contains("要不要现在说，你自己判断"))
        // 旧措辞是命令式的，模型基本不会用它那条退路
        assertFalse(text.contains("照着纸条说"))
        // 只给事实（隔了多久），不写"刚说过话就别发"这类倾向
        assertTrue(text.contains("距你最后一次发言"))
        assertFalse(text.contains("刚说过"))
    }

    @Test
    fun `不提纸条这回事`() {
        val text = buildScheduledMessageInstruction(
            now = now,
            note = "问一句结果",
            context = "",
            minutesSinceUserMessage = null,
            minutesSinceAssistantMessage = null,
        )

        assertTrue(text.contains("不要提纸条"))
        assertFalse(text.contains("你可以开口，也可以不开口"))
    }
}
