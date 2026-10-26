package me.rerere.rikkahub.data.ai.prompts

// 压缩请求带着工具定义发出去，模型若真的调用工具，压缩就失败了；
// 这句属于请求形态的保命约束，用户自定义提示词时也要补上
internal const val COMPRESS_NO_TOOLS =
    "Do not call any tools. Respond with the summary and the recall block only."

// 召回库的条目由主模型在压缩时顺手写下：它正对着逐字原文，是判断"哪句话值得留几天"最干净的位置，
// 而且搭在已经付过费的压缩调用上，不额外多一次请求。
// 和 [COMPRESS_NO_TOOLS] 一样属于请求形态约束，用户自定义提示词时也要补上，否则 recall 会静默停止生长
internal const val COMPRESS_RECALL_BLOCK = """After the summary, add a recall index wrapped in a <recall> block:

<recall>
one fact per line, no bullet, no date
</recall>

- Only what the user said, did, planned or felt. Nothing the assistant said about itself, promised, felt or planned.
- Short-lived only: what was done today, a passing mood, an undecided plan, a promise, an appointment. Anything that will still hold in a few months belongs in the long-term memory files, not here.
- One fact per line, two sentences at most, and the line must make sense on its own without the rest of the conversation.
- Keep the names, places, products and numbers exactly as the user said them; that wording is what makes an entry findable again.
- Never write a date, and never write a relative time word ("today", "just now", "soon", "recently"). The system stamps every line.
- Write these lines in the same language as the conversation.
- Leave the block out entirely when there is nothing worth keeping."""

/**
 * 压缩指令，作为一条 user 消息追加在对话末尾，模型直接总结上方的对话历史。
 * 摘要会替代之前的全部历史，按固定的结构输出，避免遗漏继续对话需要的信息。
 *
 * 设置里自定义的 [customPrompt] 非空时整体替换内置结构，只追加 [COMPRESS_NO_TOOLS] 兜底。
 */
internal fun buildCompressPrompt(
    additionalPrompt: String,
    locale: String,
    customPrompt: String = "",
): String {
    val custom = customPrompt.trim()
    val body = if (custom.isEmpty()) {
        // 召回块契约跟在内置结构之后：两者都是请求形态的一部分，不该由用户来抄
        listOf(defaultCompressPrompt(locale), COMPRESS_RECALL_BLOCK).joinToString("\n\n")
    } else {
        // 自定义时语言由提示词自己约束；工具禁令与召回块契约始终保留
        listOf(custom, COMPRESS_RECALL_BLOCK, COMPRESS_NO_TOOLS).joinToString("\n\n")
    }
    return buildString {
        appendLine(body)
        if (additionalPrompt.isNotBlank()) {
            appendLine()
            appendLine("Additional instructions from user: $additionalPrompt")
        }
    }.trimEnd()
}

private val recallBlockRegex = Regex("""(?is)<recall>(.*?)</recall>""")
private val recallTagRegex = Regex("""(?i)</?recall>""")

/**
 * 把压缩产物拆成"摘要正文"和"召回条目"两部分。
 *
 * 召回块必须从摘要里剥掉再写日记：日记是给人读的叙事，混进一截干巴巴的清单会毁掉它。
 * 模型偶尔会漏掉 `</recall>`（输出被截断），那种情况按 `<recall` 出现的位置切开，剩下的都算条目。
 *
 * @return 第一项是摘要正文，第二项是召回条目；没有召回块时第二项为空串
 */
internal fun splitRecallBlock(summary: String): Pair<String, String> {
    val match = recallBlockRegex.find(summary)
    if (match != null) {
        return summary.removeRange(match.range).trim() to match.groupValues[1].trim()
    }
    val open = summary.indexOf("<recall", ignoreCase = true)
    if (open >= 0) {
        return summary.substring(0, open).trim() to recallTagRegex.replace(summary.substring(open), "").trim()
    }
    return summary.trim() to ""
}

private fun defaultCompressPrompt(locale: String): String = buildString {
    appendLine(
        """
        Stop the current task and write a structured summary of the conversation so far. The summary will replace the conversation history as the context for continuing it, so anything not in the summary will be lost.

        Do not call any tools. Respond with the summary using exactly the following Markdown structure, then the recall block described after it. Omit a section if there is nothing to put in it.

        [Summary of previous conversation]

        ## User Goals
        What the user wants to achieve, including how their requests evolved over the conversation.

        ## Key Context
        Facts, background, constraints, and preferences the user stated or that were established, including any earlier summary at the start of the conversation.

        ## Decisions and Conclusions
        Choices that were made, answers that were reached, and the reasons behind them.

        ## Tool Results and Artifacts
        Important details from tool calls and their results that are needed to continue: file paths, commands, code, data, links, and search findings. Quote exact values instead of describing them.

        ## Errors and Resolutions
        Problems that came up and how they were resolved, or that they remain unresolved.

        ## Open Items
        Unfinished tasks, open questions, and anything the user is waiting for.

        ## Current State
        What was being worked on right before this summary, and the next step if one is clear.

        Requirements:
        - Keep the section headings as given above, but write the content in the same language as the conversation; if unclear, use $locale
        - Be specific and concrete; prefer exact names and values over general descriptions
        - Do not add any explanation or commentary outside the summary and the recall block
        """.trimIndent()
    )
}.trimEnd()
