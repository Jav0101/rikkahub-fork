package me.rerere.rikkahub.data.ai.prompts

import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.ai.ProactiveUsage
import me.rerere.rikkahub.data.ai.transformers.transformThinkTags
import kotlin.time.Clock

private val CLOCK_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("M月d日 HH:mm")

/**
 * 主动消息的指令。装配方式和压缩完全一样：system 和历史与正常对话逐字节相同，
 * 所有会变的东西（当前时间、隔了多久）都塞在这最后一条 user 里。
 *
 * 刻意写得很短：不少模型会照着用户输入的篇幅决定自己说多长，指令写得越长，
 * 它越倾向于回一大段。这里只给最少的上下文和三条硬规则。
 */
internal fun buildProactiveInstruction(
    now: ZonedDateTime,
    minutesSinceUserMessage: Long?,
    minutesSinceAssistantMessage: Long?,
    usage: ProactiveUsage? = null,
    weather: String? = null,
    upcomingNote: UpcomingNote? = null,
): String = buildString {
    append("[自动触发] 现在 ")
    append(now.format(CLOCK_FORMAT))
    append("（")
    append(weekdayName(now.dayOfWeek.value))
    appendLine("）。")
    // 两个时间分开给：混成"距最后一条消息"的话，最后一条常常是模型自己刚回的那句，
    // 它会误以为对方刚说完话，于是选择不开口
    if (minutesSinceUserMessage != null) {
        append("距对方最后一条消息 ")
        append(durationText(minutesSinceUserMessage))
        appendLine("。")
    }
    if (minutesSinceAssistantMessage != null) {
        append("距你最后一次发言 ")
        append(durationText(minutesSinceAssistantMessage))
        appendLine("。")
    }
    // 有使用情况就顺带一句：模型能说出"还在看剧啊"这种话，靠的就是这个
    if (usage != null && usage.apps.isNotEmpty()) {
        append("今天屏幕时间 ")
        append(usage.totalMinutes)
        append(" 分钟（")
        append(usage.apps.joinToString("、") { "${it.name} ${it.minutes}" })
        append("）")
        usage.foregroundApp?.let { append("，现在在用 $it") }
        appendLine("。")
    }
    // 天气只给数值和现象：地名、坐标都留在本机，提示词里一个字都不出现
    if (!weather.isNullOrBlank()) {
        append("天气 ")
        append(weather.trim())
        appendLine()
    }
    // 稍后有纸条：只陈述事实，要不要现在开口交给模型自己判断，这里不写任何倾向
    if (upcomingNote != null) {
        append("【稍后有约定】约 ")
        append(durationText(upcomingNote.minutesUntil))
        append("后，还有一条你之前约好的消息要发出去：")
        append(upcomingNote.text.trim().trimEnd('。', '.'))
        appendLine("。")
    }
    appendLine()
    appendLine("你可以开口，也可以不开口。")
    appendLine("- 想说什么就直接说，一到两句，不要铺垫")
    appendLine("- 不要提这条消息是自动发的，不要复述上面的时间")
    appendLine("- 没话说就只回 [PASS]")
    appendLine()
    append("不要调用任何工具。")
}

/**
 * 推送那一刻模型手上有的数据，留下来存进消息里。
 *
 * 和 [buildProactiveInstruction] 里那两段是同一份内容，但剥掉时间、剥掉"你可以开口"这类指令，
 * 只留数字和现象。组装请求时拼回这条消息的开头，模型以后再被问起，手边就有据可查，
 * 不至于把自己真查过的天气认成编的。
 *
 * 两样都没有就返回 null——纯闲聊发起的推送不需要带这一行。
 */
internal fun buildProactiveSnapshot(usage: ProactiveUsage?, weather: String?): String? {
    val parts = buildList {
        weather?.trim()?.trimEnd('。', '.')
            ?.takeIf { it.isNotEmpty() }
            ?.let { add("天气 $it") }
        usage?.takeIf { it.apps.isNotEmpty() }?.let { used ->
            add(
                buildString {
                    append("屏幕时间 ")
                    append(used.totalMinutes)
                    append(" 分钟（")
                    append(used.apps.joinToString("、") { "${it.name} ${it.minutes}" })
                    append("）")
                    used.foregroundApp?.let { append("，现在在用 $it") }
                }
            )
        }
    }
    if (parts.isEmpty()) return null
    return "【推送时数据：" + parts.joinToString("。") + "】"
}

/**
 * 稍后会到点的一张纸条：只带正文和还剩几分钟。
 *
 * 给主动消息当参照，不是去限制它——只把事实摆出来，说还是不说由模型自己判断。
 */
internal data class UpcomingNote(
    val text: String,
    val minutesUntil: Long,
)

/**
 * 定时纸条的指令：到点被唤醒，手上只有当初写给自己的那张纸条。
 *
 * 说不说交给模型自己判断，和随机触发一样——纸条只是"当初想在这个点说这件事"，
 * 隔了一阵之后它可能已经不合适了，硬说一句反而奇怪。
 *
 * 便签的正文和前因分开给，模型才知道哪句是"要说的"、哪句是"背景"。
 */
/** 一张纸条在投递时真正要交代的两件事 */
internal data class ScheduledNote(val note: String, val context: String)

internal fun buildScheduledMessageInstruction(
    now: ZonedDateTime,
    notes: List<ScheduledNote>,
    minutesSinceUserMessage: Long?,
    minutesSinceAssistantMessage: Long?,
): String = buildString {
    append("[定时纸条] 现在 ")
    append(now.format(CLOCK_FORMAT))
    append("（")
    append(weekdayName(now.dayOfWeek.value))
    appendLine("）。")
    if (notes.size <= 1) {
        val only = notes.singleOrNull()
        appendLine("这是你之前写给自己的纸条：")
        appendLine("- 要做什么：${only?.note.orEmpty().trim()}")
        only?.context?.trim()?.takeIf { it.isNotEmpty() }?.let {
            appendLine("- 前因：$it")
        }
    } else {
        // 同一时刻的几张纸条合成一次投递：分开说就是同一件事连着讲两遍
        appendLine("这个时刻你给自己留了 ${notes.size} 张纸条：")
        notes.forEachIndexed { index, item ->
            appendLine("${index + 1}. ${item.note.trim()}")
            item.context.trim().takeIf { it.isNotEmpty() }?.let {
                appendLine("   前因：$it")
            }
        }
        appendLine("合成一条消息说：讲一遍就够，不要逐条复述，也不要按纸条的条数分成几段。")
    }
    if (minutesSinceUserMessage != null) {
        append("距对方最后一条消息 ")
        append(durationText(minutesSinceUserMessage))
        appendLine("。")
    }
    if (minutesSinceAssistantMessage != null) {
        append("距你最后一次发言 ")
        append(durationText(minutesSinceAssistantMessage))
        appendLine("。")
    }
    appendLine()
    appendLine("要不要现在说，你自己判断。")
    appendLine(
        if (notes.size <= 1) "- 要说就一到两句，不要铺垫"
        else "- 要说就两三句讲完，不要铺垫"
    )
    appendLine("- 不要说这是定时消息，也不要提纸条这回事")
    appendLine("- 不说就只回 [PASS]")
    appendLine()
    append("不要调用任何工具。")
}

/**
 * 精简模式下保留的轮数：一轮 = 一次 user + 一次 assistant。
 *
 * 取 16 轮是为了让主动消息能接上前一天的半截话题：8 轮常常刚好切在「刚开了个头」的位置，
 * 模型只能凭记忆文件猜上下文。
 */
private const val PROACTIVE_TRIM_TURNS = 16
/**
 * 精简上下文：最后一个压缩检查点 + 最近几轮。
 *
 * 只裁历史，system 不动——人格、记忆、工具说明保持和正常对话一致，否则行为会明显走样。
 * 检查点必须带上：它上面只有一行「此处之前的对话已压缩」占位符，丢了模型就完全不知道
 * 前面发生过什么。
 */
internal fun List<UIMessage>.trimForProactive(turns: Int = PROACTIVE_TRIM_TURNS): List<UIMessage> {
    if (isEmpty()) return this
    val checkpointIndex = indexOfLast { it.isContextCheckpoint }
    val tail = if (checkpointIndex >= 0) subList(checkpointIndex + 1, size) else this
    // 请求不能以 assistant 开场，裁到哪算哪之后把开头这些丢掉
    val body = tail.takeLast(turns * 2).dropWhile { it.role != MessageRole.USER }
    val head = if (checkpointIndex >= 0) listOf(this[checkpointIndex]) else emptyList()
    val result = head + body
    // 全被丢掉时（例如只有一串 assistant）宁可发完整历史，也别发一条空上下文
    return result.ifEmpty { this }
}

/**
 * 从模型回复里取主动消息的正文。
 *
 * 返回 null 的三种情况都一样处理：发起了工具调用、只有思考没有正文、明确回了 [PASS]。
 * 空回复也当 PASS——否则会走进重试逻辑，白花一次请求。
 */
internal fun UIMessage.proactiveReplyOrNull(): UIMessage? {
    // 指令里写了不要调工具，真调了就整条丢掉，不执行也不落库
    if (getTools().isNotEmpty()) return null
    // 保留转换后的整条消息：<think> 会被拆成 Reasoning part，界面上的思考链和时长都靠它；
    // 只取文本的话，这条消息就和正常回复长得不一样了
    val processed = listOf(this)
        .transformThinkTags(now = Clock.System.now(), generationFinished = true)
        .single()
    val text = processed.toText().trim()
    if (text.isEmpty()) return null
    if (text.startsWith("[PASS]", ignoreCase = true)) return null
    return processed
}

/** 正文：通知栏和会话列表预览用的纯文本，思考内容不算 */
internal fun UIMessage.proactiveText(): String = toText().trim()

private fun durationText(minutes: Long): String = when {
    minutes < 1 -> "不到 1 分钟"
    minutes < 60 -> "$minutes 分钟"
    else -> "${minutes / 60} 小时 ${minutes % 60} 分".replace(" 0 分", "")
}

private fun weekdayName(dayOfWeek: Int): String = when (dayOfWeek) {
    1 -> "周一"
    2 -> "周二"
    3 -> "周三"
    4 -> "周四"
    5 -> "周五"
    6 -> "周六"
    else -> "周日"
}
