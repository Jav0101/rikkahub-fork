package me.rerere.rikkahub.data.ai

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReasoningTranslationTest {
    @Test
    fun `english reasoning is translated for a chinese target`() {
        val text = "The user is asking about the weather. I should check the tool output first, then answer briefly."
        assertTrue(shouldAutoTranslateReasoning(text, "zh-CN"))
    }

    @Test
    fun `chinese reasoning is left alone`() {
        val text = "她问的是明天的天气，我需要先查一下工具返回，再简短回答，不要展开太多。"
        assertFalse(shouldAutoTranslateReasoning(text, "zh-CN"))
    }

    @Test
    fun `chinese reasoning with english terms still counts as chinese`() {
        val text = "这里用的是 Compose 的 remember，key 不能写错，否则重组时会丢失状态，得提醒她。"
        assertFalse(shouldAutoTranslateReasoning(text, "zh-CN"))
    }

    @Test
    fun `a non-chinese target disables the feature`() {
        val text = "The user is asking about the weather. I should check the tool output first."
        assertFalse(shouldAutoTranslateReasoning(text, "en-US"))
    }

    @Test
    fun `very short or symbol-only text is skipped`() {
        assertFalse(shouldAutoTranslateReasoning("OK", "zh-CN"))
        assertFalse(shouldAutoTranslateReasoning("123 456 7890 !!!", "zh-CN"))
    }
}
