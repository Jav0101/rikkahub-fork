package me.rerere.rikkahub.data.ai

import me.rerere.ai.core.ReasoningLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReasoningFallbackTest {

    @Test
    fun `报错里列出可用档位时取最省的一档`() {
        // 原样取自实际报错：模型只到 low，没有 none
        val error = Exception(
            "Failed to get response: 400 {\"error\":{\"message\":\"gpt-6.1-sol does not support " +
                "reasoning effort \\\"none\\\"; use low, medium, high, xhigh or max\"}}"
        )

        assertEquals(ReasoningLevel.LOW, ReasoningFallback.levelFor(error))
    }

    @Test
    fun `最低只到 medium 的模型不会被降到 low`() {
        val error = Exception(
            "does not support reasoning effort \"none\"; supported values are: 'medium', 'high'"
        )

        assertEquals(ReasoningLevel.MEDIUM, ReasoningFallback.levelFor(error))
    }

    @Test
    fun `报错没给清单时退到 low`() {
        val error = Exception("reasoning effort \"none\" is not supported by this model")

        assertEquals(ReasoningLevel.LOW, ReasoningFallback.levelFor(error))
    }

    @Test
    fun `别的错误不降档，原样抛给上层`() {
        assertNull(ReasoningFallback.levelFor(Exception("402 insufficient balance")))
        assertNull(ReasoningFallback.levelFor(Exception("Failed to get response: 500 internal error")))
        assertNull(ReasoningFallback.levelFor(Exception()))
    }

    @Test
    fun `只出现 effort 而没有否定词时不算档位问题`() {
        // "high effort" 这类描述性文字不能被误判成"档位不被支持"
        assertNull(ReasoningFallback.levelFor(Exception("the model spent high effort and timed out")))
    }

    @Test
    fun `换了档位就是另一个缓存键`() {
        val off = UnsupportedEffortCache.key("provider", "gpt-6.1-sol", ReasoningLevel.OFF)
        val low = UnsupportedEffortCache.key("provider", "gpt-6.1-sol", ReasoningLevel.LOW)

        // 用户把档位改掉之后不能拿旧结论去覆盖他的新选择
        assertNotEquals(off, low)
    }
}
