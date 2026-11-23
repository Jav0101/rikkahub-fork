package me.rerere.rikkahub.data.ai

import me.rerere.ai.core.ReasoningLevel
import java.util.concurrent.ConcurrentHashMap

/**
 * 模型不认某个推理档位时的兜底：从报错里读出它支持哪些档，挑最省的一档继续。
 *
 * 有的模型没有 "none"（比如最低只到 low），整次请求会在参数校验阶段被拒：
 * `gpt-6.1-sol does not support reasoning effort "none"; use low, medium, high, xhigh or max`。
 * 硬编码一份「哪些模型不支持关闭」的名单撑不了多久——新模型一直在出，而报错本身通常
 * 就把可用档位列了出来，照着它降一档最省事，也不用人回来改设置。
 *
 * 只处理「档位不被支持」这一类错误；其他错误一律返回 null，由调用方原样抛出。
 */
internal object ReasoningFallback {

    /** 报错里能认出来的档位（不含 auto 和 off：它们不是可用档位，是被拒绝的那个） */
    private val levels = ReasoningLevel.entries.filter {
        it != ReasoningLevel.AUTO && it != ReasoningLevel.OFF
    }

    /**
     * 返回可用来替换的档位；不是档位问题、或者列不出任何档位时返回 null。
     *
     * 报错里没给清单时退到 low：绝大多数模型都支持它。给了清单就从中挑预算最小的，
     * 因为有些模型最低只到 medium，直接猜 low 会再失败一次。
     */
    fun levelFor(error: Throwable): ReasoningLevel? {
        val text = error.message?.lowercase() ?: return null
        if (!isEffortRejection(text)) return null
        val listed = levels.filter { level ->
            Regex("\\b${level.effort}\\b").containsMatchIn(text)
        }
        return listed.minByOrNull { it.budgetTokens } ?: ReasoningLevel.LOW
    }

    /**
     * 判断这是不是「这个档位不行」。
     *
     * 先认 reasoning effort / reasoning.effort 这种明确的说法；再宽一点认
     * "unsupported/invalid effort"。放宽这一步是为了兜住措辞不同的网关，
     * 但仍然要求同时出现 effort 和否定词，普通报错不会被误判成档位问题。
     */
    private fun isEffortRejection(text: String): Boolean =
        text.contains("reasoning effort") ||
            text.contains("reasoning.effort") ||
            (text.contains("effort") && NEGATIVE_WORDS.any { text.contains(it) })

    private val NEGATIVE_WORDS = listOf("not support", "unsupported", "invalid", "unknown")
}

/**
 * 进程内记住「这个模型的这个档位被拒过，该换成哪一档」。
 *
 * 不加这份记忆的话，每次做梦都要先发一次注定被拒的请求。只活在内存里，重启即清空：
 * 不写设置，用户改了档位就是另一个键，不会拿旧结论去覆盖新的选择。
 */
internal object UnsupportedEffortCache {
    private val fallbacks = ConcurrentHashMap<String, ReasoningLevel>()

    fun key(providerId: String, modelId: String, level: ReasoningLevel): String =
        "$providerId:$modelId:${level.name}"

    fun fallbackFor(key: String): ReasoningLevel? = fallbacks[key]

    fun remember(key: String, level: ReasoningLevel) {
        fallbacks[key] = level
    }
}
