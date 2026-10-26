package me.rerere.rikkahub.data.ai.prompts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CompressPromptTest {

    @Test
    fun `the recall block is split off the summary`() {
        val (body, entries) = splitRecallBlock(
            """
            [Summary of previous conversation]

            ## Current State
            正在改登录页。

            <recall>
            - 她说头有点疼，改用听语音
            - 她给登录页选了莫兰迪绿
            </recall>
            """.trimIndent()
        )

        assertTrue(body.startsWith("[Summary of previous conversation]"))
        assertTrue(body.endsWith("正在改登录页。"))
        // 清单不能留在摘要里，否则会写进叙事体的日记
        assertFalse(body.contains("<recall>"))
        assertEquals(
            "- 她说头有点疼，改用听语音\n- 她给登录页选了莫兰迪绿",
            entries,
        )
    }

    @Test
    fun `a summary without a recall block yields no entries`() {
        val (body, entries) = splitRecallBlock("  [Summary of previous conversation]\n\n## User Goals\n做二改  ")

        assertEquals("[Summary of previous conversation]\n\n## User Goals\n做二改", body)
        assertEquals("", entries)
    }

    @Test
    fun `an unterminated recall block still keeps the entries out of the summary`() {
        // 输出被截断时模型会漏掉 </recall>，这时按 <recall 的位置切开
        val (body, entries) = splitRecallBlock(
            "[Summary]\n\n## Current State\n在改登录页。\n\n<recall>\n她说头有点疼"
        )

        assertEquals("[Summary]\n\n## Current State\n在改登录页。", body)
        assertEquals("她说头有点疼", entries)
    }

    @Test
    fun `the default prompt asks for the recall block`() {
        val prompt = buildCompressPrompt(additionalPrompt = "", locale = "Chinese", customPrompt = "")

        assertTrue(prompt.contains("<recall>"))
        assertTrue(prompt.contains("## Current State"))
        assertTrue(prompt.contains("The system stamps every line"))
    }

    @Test
    fun `a custom prompt still gets the recall contract and the tool ban`() {
        val prompt = buildCompressPrompt(
            additionalPrompt = "",
            locale = "Chinese",
            customPrompt = "用自己的结构总结。",
        )

        assertTrue(prompt.startsWith("用自己的结构总结。"))
        // 自定义提示词只替换正文结构，请求形态的约束由代码补，用户不用抄
        assertTrue(prompt.contains(COMPRESS_RECALL_BLOCK))
        assertTrue(prompt.contains(COMPRESS_NO_TOOLS))
        assertFalse(prompt.contains("## Current State"))
    }
}
