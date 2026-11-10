package me.rerere.rikkahub.data.ai

import java.time.LocalTime
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import kotlinx.serialization.Serializable

/**
 * 一条「定时纸条」：模型在对话里约好某个时刻开口，到点由主动消息的投递管线送出去。
 *
 * 存下来而不是只放在系统任务里，是因为要能查、能取消、能在进程重启后对账；
 * 系统任务那张表查不到已排的内容，只有 id 和触发时间。
 */
@Serializable
data class ScheduledMessage(
    val id: String,
    /** 约下这条的助手；目标窗口全都不在了就退回它的对话 */
    val assistantId: String,
    /** 所属记忆库。投递范围就是这个库里的所有助手 */
    val memoryId: String,
    /** 约下这条时所在的对话，用作最后的兜底 */
    val conversationId: String = "",
    val dueAtMs: Long,
    /** 到点要说什么、用什么口气 */
    val note: String,
    /** 前因：当时发生了什么、为什么定这个点 */
    val context: String = "",
    val createdAtMs: Long = 0,
    /** 因为撞车推迟过几次 */
    val attempts: Int = 0,
)

/** 纸条上写的「哪天」，不让模型自己算日期 */
enum class ScheduledDay(val daysAhead: Long) {
    TODAY(0),
    TOMORROW(1),
    AFTER_TOMORROW(2),
    ;

    companion object {
        fun parse(raw: String?): ScheduledDay? = when (raw?.trim()?.lowercase()) {
            null, "", "today" -> TODAY
            "tomorrow" -> TOMORROW
            "after_tomorrow", "day_after_tomorrow" -> AFTER_TOMORROW
            else -> null
        }
    }
}

sealed interface ScheduledTime {
    data class Ok(val dueAtMs: Long, val adjusted: Boolean) : ScheduledTime
    data class Invalid(val reason: String) : ScheduledTime
}

/** 最近能排到几分钟后：系统定时任务本身有延迟，排得太近等于立刻触发 */
internal const val SCHEDULE_MIN_LEAD_MINUTES = 2L

/** 最远排到多少天之后，防止模型写出一个几年后的时间把清单占满 */
internal const val SCHEDULE_MAX_HORIZON_DAYS = 30L

private val TIME_PATTERN: DateTimeFormatter = DateTimeFormatter.ofPattern("H:mm")

/**
 * 把「哪天 + 几点」换算成绝对时刻。
 *
 * 模型只需要在两个枚举里选一个、再填一个钟点，不用做日期算术——跨零点、大小月、
 * 闰年这些它最容易出错的地方都放在这里。
 *
 * 只说了「今天」但那个钟点已经过去了，视为「明天」并标记 [ScheduledTime.Ok.adjusted]，
 * 由工具如实告诉模型改到了哪天：直接报错会让它反复重试，悄悄改掉又会让它以为排的是今天。
 */
fun resolveScheduledTime(
    now: ZonedDateTime,
    day: ScheduledDay?,
    time: String?,
    inMinutes: Int?,
): ScheduledTime {
    if (inMinutes != null) {
        val raw = inMinutes.toLong()
        val clamped = raw.coerceIn(SCHEDULE_MIN_LEAD_MINUTES, SCHEDULE_MAX_HORIZON_DAYS * 24 * 60)
        return ScheduledTime.Ok(
            dueAtMs = now.plusMinutes(clamped).toInstant().toEpochMilli(),
            adjusted = clamped != raw,
        )
    }

    val clock = parseClock(time) ?: return ScheduledTime.Invalid("time must look like 07:00")
    val targetDay = day ?: ScheduledDay.TODAY
    val date = now.toLocalDate().plusDays(targetDay.daysAhead)
    var candidate = ZonedDateTime.of(date, clock, now.zone)

    val earliest = now.plusMinutes(SCHEDULE_MIN_LEAD_MINUTES)
    var adjusted = false
    if (!candidate.isAfter(earliest)) {
        // 只有「今天」允许往前滚：说今天却过了点，多半是模型没算清楚；
        // 明天/后天过了点说明它给的日子和钟点对不上，宁可让它重来
        if (targetDay != ScheduledDay.TODAY) {
            return ScheduledTime.Invalid("that time has already passed")
        }
        candidate = candidate.plusDays(1)
        adjusted = true
    }
    if (candidate.isAfter(now.plusDays(SCHEDULE_MAX_HORIZON_DAYS))) {
        return ScheduledTime.Invalid("too far in the future")
    }
    return ScheduledTime.Ok(candidate.toInstant().toEpochMilli(), adjusted)
}

/** 接受 `7:00`、`07:00`，也接受模型偶尔写上的秒 */
internal fun parseClock(raw: String?): LocalTime? {
    val text = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val body = text.substringBefore('.').removeSuffix("Z")
    return runCatching { LocalTime.parse(body, TIME_PATTERN) }.getOrNull()
}
