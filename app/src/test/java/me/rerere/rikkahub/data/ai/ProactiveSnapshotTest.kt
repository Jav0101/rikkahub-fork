package me.rerere.rikkahub.data.ai

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.prompts.buildProactiveSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 主动消息要把「当时查到的数据」留在历史里。
 *
 * 不留的话，用户回头问"刚才那个天气准吗"，模型只看见自己凭空说了句 19℃，
 * 找不到任何出处，就会顺着道歉说那是编的——明明说过的话，它自己不认。
 */
class ProactiveSnapshotTest {

    private fun message(
        text: String,
        proactive: Boolean = true,
        snapshot: String? = null,
    ) = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = listOf(UIMessagePart.Text(text)),
        isProactive = proactive,
        proactiveSnapshot = snapshot,
    )

    private fun UIMessage.text() = (parts.first() as UIMessagePart.Text).text

    @Test
    fun `数据拼在正文前面`() {
        val out = message("今天可能下雨，记得带伞", snapshot = "【推送时数据：天气 现在 19℃，阴】")
            .withProactiveSnapshot()

        val lines = out.text().lines()
        assertEquals("【推送时数据：天气 现在 19℃，阴】", lines[0])
        assertEquals("今天可能下雨，记得带伞", lines[1])
    }

    @Test
    fun `没有数据的老消息只给一句中性出处`() {
        // 升级前发出去的推送没存数据，也不能让它继续被认成"编的"；
        // 但也不能谎称有数据——那次可能既没开天气也没开用量
        val out = message("在忙吗", snapshot = null).withProactiveSnapshot()

        val lines = out.text().lines()
        assertEquals("（这条是到点自己发起推送的）", lines[0])
        assertEquals("在忙吗", lines[1])
    }

    @Test
    fun `普通回复不动`() {
        val original = message("好，那我们明天见", proactive = false, snapshot = "【推送时数据：天气 晴】")
        assertEquals(original, original.withProactiveSnapshot())
    }

    @Test
    fun `补两次也只补一遍`() {
        val once = message("外面在下雨", snapshot = "【推送时数据：天气 小雨】").withProactiveSnapshot()
        val twice = once.withProactiveSnapshot()

        assertEquals(once.text(), twice.text())
    }

    @Test
    fun `没有文本片段时原样返回`() {
        val original = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Reasoning("想了想，还是提醒她带伞")),
            isProactive = true,
            proactiveSnapshot = "【推送时数据：天气 小雨】",
        )
        assertEquals(original, original.withProactiveSnapshot())
    }

    @Test
    fun `只有天气也能拼`() {
        val snapshot = buildProactiveSnapshot(usage = null, weather = "现在 19℃，阴；今天 12~21℃，小雨。")

        assertEquals("【推送时数据：天气 现在 19℃，阴；今天 12~21℃，小雨】", snapshot)
    }

    @Test
    fun `只有使用情况也能拼`() {
        val usage = ProactiveUsage(
            totalMinutes = 320,
            apps = listOf(
                ProactiveUsage.AppUsage("微信", 80),
                ProactiveUsage.AppUsage("B站", 45),
            ),
            foregroundApp = "B站",
        )

        val snapshot = buildProactiveSnapshot(usage = usage, weather = null)

        assertTrue(snapshot!!.contains("屏幕时间 320 分钟（微信 80、B站 45）"))
        assertTrue(snapshot.contains("现在在用 B站"))
        assertFalse(snapshot.contains("天气"))
    }

    @Test
    fun `两样都没有就不留`() {
        assertNull(buildProactiveSnapshot(usage = null, weather = null))
        assertNull(buildProactiveSnapshot(usage = ProactiveUsage(0, emptyList(), null), weather = "  "))
    }
}
