package me.rerere.rikkahub.data.ai

import java.time.ZoneId
import java.time.ZonedDateTime
import me.rerere.rikkahub.data.ai.prompts.ScheduledNote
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

    private fun instruction(
        note: String,
        context: String = "",
        minutesSinceUserMessage: Long? = null,
        minutesSinceAssistantMessage: Long? = null,
    ) = buildScheduledMessageInstruction(
        now = now,
        notes = listOf(ScheduledNote(note, context)),
        minutesSinceUserMessage = minutesSinceUserMessage,
        minutesSinceAssistantMessage = minutesSinceAssistantMessage,
    )

    @Test
    fun `纸条正文与前因分别出现`() {
        val text = instruction(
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
        val text = instruction(note = "问一句结果")

        assertTrue(text.contains("问一句结果"))
        assertFalse(text.contains("前因"))
    }

    @Test
    fun `保留不说话的退路`() {
        val text = instruction(note = "问一句结果")

        // 隔了半天事情可能已经不需要提了，硬说一句反而奇怪
        assertTrue(text.contains("[PASS]"))
    }

    @Test
    fun `说不说交给模型自己判断，不给任何时机上的限制`() {
        val text = instruction(
            note = "问一句结果",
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
        val text = instruction(note = "问一句结果")

        assertTrue(text.contains("不要提纸条"))
        assertFalse(text.contains("你可以开口，也可以不开口"))
    }

    @Test
    fun `同一时刻的多张纸条要求合成一条`() {
        val text = buildScheduledMessageInstruction(
            now = now,
            notes = listOf(
                ScheduledNote("叫她起床", "她昨晚赶项目到两点"),
                ScheduledNote("提醒她带伞", "预报说下午有雨"),
            ),
            minutesSinceUserMessage = 430,
            minutesSinceAssistantMessage = 480,
        )

        assertTrue(text.contains("2 张纸条"))
        assertTrue(text.contains("叫她起床"))
        assertTrue(text.contains("提醒她带伞"))
        assertTrue(text.contains("合成一条消息"))
        // 单条时那句"一到两句"不能出现，否则模型会当成两条各自说
        assertFalse(text.contains("一到两句"))
    }
}
