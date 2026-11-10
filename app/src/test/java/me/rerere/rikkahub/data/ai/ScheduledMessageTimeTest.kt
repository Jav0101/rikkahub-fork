package me.rerere.rikkahub.data.ai

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 纸条时间的换算。这块错一个边界，纸条就会晚一天或者当场触发，
 * 所以日期一律用固定值，不读系统时钟。
 */
class ScheduledMessageTimeTest {

    private val zone: ZoneId = ZoneId.of("Asia/Shanghai")

    private fun at(hour: Int, minute: Int, day: Int = 10): ZonedDateTime =
        ZonedDateTime.of(LocalDateTime.of(LocalDate.of(2026, 11, day), java.time.LocalTime.of(hour, minute)), zone)

    private fun millis(hour: Int, minute: Int, day: Int = 10): Long =
        at(hour, minute, day).toInstant().toEpochMilli()

    @Test
    fun `今天还没到点就排今天`() {
        val result = resolveScheduledTime(at(20, 30), ScheduledDay.TODAY, "23:00", null)

        assertTrue(result is ScheduledTime.Ok)
        result as ScheduledTime.Ok
        assertEquals(millis(23, 0), result.dueAtMs)
        assertFalse(result.adjusted)
    }

    @Test
    fun `说今天但已经过了点，顺延到明天并标记改过`() {
        val result = resolveScheduledTime(at(20, 30), ScheduledDay.TODAY, "07:00", null) as ScheduledTime.Ok

        assertEquals(millis(7, 0, day = 11), result.dueAtMs)
        assertTrue(result.adjusted)
    }

    @Test
    fun `明天就是明天，不受当前时刻影响`() {
        val result = resolveScheduledTime(at(20, 30), ScheduledDay.TOMORROW, "07:00", null) as ScheduledTime.Ok

        assertEquals(millis(7, 0, day = 11), result.dueAtMs)
        assertFalse(result.adjusted)
    }

    @Test
    fun `后天也能排`() {
        val result = resolveScheduledTime(at(20, 30), ScheduledDay.AFTER_TOMORROW, "09:15", null) as ScheduledTime.Ok

        assertEquals(millis(9, 15, day = 12), result.dueAtMs)
    }

    @Test
    fun `不填哪天默认今天`() {
        val result = resolveScheduledTime(at(8, 0), null, "09:00", null) as ScheduledTime.Ok

        assertEquals(millis(9, 0), result.dueAtMs)
        assertFalse(result.adjusted)
    }

    @Test
    fun `钟点支持一位数小时`() {
        val result = resolveScheduledTime(at(8, 0), ScheduledDay.TODAY, "9:05", null) as ScheduledTime.Ok

        assertEquals(millis(9, 5), result.dueAtMs)
    }

    @Test
    fun `钟点写坏就报错，不要瞎猜`() {
        assertTrue(resolveScheduledTime(at(8, 0), ScheduledDay.TODAY, "25:00", null) is ScheduledTime.Invalid)
        assertTrue(resolveScheduledTime(at(8, 0), ScheduledDay.TODAY, "", null) is ScheduledTime.Invalid)
        assertTrue(resolveScheduledTime(at(8, 0), ScheduledDay.TODAY, null, null) is ScheduledTime.Invalid)
    }

    @Test
    fun `多少分钟后按相对时间算`() {
        val result = resolveScheduledTime(at(20, 30), null, null, 90) as ScheduledTime.Ok

        assertEquals(millis(22, 0), result.dueAtMs)
        assertFalse(result.adjusted)
    }

    @Test
    fun `排得太近会被抬到最小提前量`() {
        val result = resolveScheduledTime(at(20, 30), null, null, 0) as ScheduledTime.Ok

        assertEquals(at(20, 30).plusMinutes(SCHEDULE_MIN_LEAD_MINUTES).toInstant().toEpochMilli(), result.dueAtMs)
        assertTrue(result.adjusted)
    }

    @Test
    fun `排得太远会被压回上限`() {
        val result = resolveScheduledTime(at(20, 30), null, null, 999999) as ScheduledTime.Ok

        assertEquals(
            at(20, 30).plusDays(SCHEDULE_MAX_HORIZON_DAYS).toInstant().toEpochMilli(),
            result.dueAtMs,
        )
        assertTrue(result.adjusted)
    }

    @Test
    fun `跨月也能排对`() {
        val monthEnd = ZonedDateTime.of(
            LocalDateTime.of(LocalDate.of(2026, 11, 30), java.time.LocalTime.of(22, 0)),
            zone,
        )
        val result = resolveScheduledTime(monthEnd, ScheduledDay.TOMORROW, "07:00", null) as ScheduledTime.Ok

        assertEquals(
            ZonedDateTime.of(LocalDateTime.of(LocalDate.of(2026, 12, 1), java.time.LocalTime.of(7, 0)), zone)
                .toInstant().toEpochMilli(),
            result.dueAtMs,
        )
    }
}
