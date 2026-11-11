package me.rerere.rikkahub.data.ai.prompts

// 压缩请求带着工具定义发出去，模型若真的调用工具，压缩就失败了；
// 这句属于请求形态的保命约束，用户自定义提示词时也要补上
internal const val COMPRESS_NO_TOOLS = "Do not call any tools. Respond with the summary only."

// 中途压缩比普通压缩多一条要求：接下来要接着干活，摘要必须写清做到哪了
private const val MID_TURN_HINT =
    "This summary is being written in the middle of your work on the user's latest request, " +
        "because the context is almost full. Right after it you will continue that work with only " +
        "the summary as context, and the user will not see or answer anything in between. In " +
        "\"Current State\", state exactly which steps are already done, which remain, and the very " +
        "next action to take, so the work resumes without repeating finished steps."

/**
 * 压缩指令，作为一条 user 消息追加在对话末尾，模型直接总结上方的对话历史。
 * 摘要会替代之前的全部历史，按固定的结构输出，避免遗漏继续对话需要的信息。
 *
 * 设置里自定义的 [customPrompt] 非空时整体替换内置结构，只追加 [COMPRESS_NO_TOOLS] 兜底。
 *
 * [midTurn] 表示压缩发生在一轮回复的中途：压缩完模型只凭摘要接着干活，摘要得写清楚做到哪了。
 */
internal fun buildCompressPrompt(
    additionalPrompt: String,
    locale: String,
    customPrompt: String = "",
    midTurn: Boolean = false,
): String {
    val custom = customPrompt.trim()
    val body = if (custom.isEmpty()) {
        defaultCompressPrompt(locale, midTurn)
    } else {
        // 自定义时语言由提示词自己约束；工具禁令始终保留
        listOfNotNull(
            custom,
            COMPRESS_NO_TOOLS,
            MID_TURN_HINT.takeIf { midTurn },
        ).joinToString("\n\n")
    }
    return buildString {
        appendLine(body)
        if (additionalPrompt.isNotBlank()) {
            appendLine()
            appendLine("Additional instructions from user: $additionalPrompt")
        }
    }.trimEnd()
}

private fun defaultCompressPrompt(locale: String, midTurn: Boolean): String = buildString {
    appendLine(
        """
        Stop the current task and write a structured summary of the conversation so far. The summary will replace the conversation history as the context for continuing it, so anything not in the summary will be lost.

        Do not call any tools. Respond with the summary only, using exactly the following Markdown structure. Omit a section if there is nothing to put in it.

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
        - Do not add any explanation or commentary outside the summary
        """.trimIndent()
    )
    if (midTurn) {
        appendLine()
        appendLine(MID_TURN_HINT)
    }
}.trimEnd()
