package me.rerere.rikkahub.data.ai

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class ProactiveWeatherTest {
    private val today = LocalDate.of(2026, 11, 4)
    private val now = 1_800_000_000_000L

    @Test
    fun `a place is either a builtin city key or a coordinate pair`() {
        assertEquals(WeatherPlace(30.27, 120.15), parseWeatherPlace("hangzhou"))
        assertEquals(WeatherPlace(30.27, 120.15), parseWeatherPlace(" 30.27 , 120.15 "))
        assertNull(parseWeatherPlace(""))
        assertNull(parseWeatherPlace("   "))
        assertNull(parseWeatherPlace("atlantis"))
        assertNull(parseWeatherPlace("30.27"))
        assertNull(parseWeatherPlace("91,120"))     // 纬度越界
        assertNull(parseWeatherPlace("30,181"))     // 经度越界
    }

    @Test
    fun `the label shows a chinese city name or the raw coordinates`() {
        assertEquals("杭州", weatherPlaceLabel("hangzhou"))
        assertEquals("30.27,120.15", weatherPlaceLabel("30.27,120.15"))
        assertNull(weatherPlaceLabel(""))
        assertNull(weatherPlaceLabel("atlantis"))
    }

    @Test
    fun `weather is allowed when it has never been sent`() {
        assertTrue(weatherGateAllows(lastAt = 0, lastDay = "", count = 0, nowMillis = now, today = today))
    }

    @Test
    fun `weather waits at least three hours between two messages`() {
        val justUnder = now - (3 * 60 - 1) * 60_000L
        val justOver = now - (3 * 60 + 1) * 60_000L

        assertFalse(weatherGateAllows(justUnder, today.toString(), 1, now, today))
        assertTrue(weatherGateAllows(justOver, today.toString(), 1, now, today))
    }

    @Test
    fun `weather stops after three messages in the same day`() {
        val longAgo = now - 5 * 60 * 60_000L

        assertTrue(weatherGateAllows(longAgo, today.toString(), 2, now, today))
        assertFalse(weatherGateAllows(longAgo, today.toString(), 3, now, today))
    }

    @Test
    fun `a new day starts counting from zero`() {
        val yesterday = today.minusDays(1).toString()
        val longAgo = now - 5 * 60 * 60_000L

        assertTrue(weatherGateAllows(longAgo, yesterday, 3, now, today))
        assertEquals(WeatherGateState(now, today.toString(), 1), weatherGateAfterSend(yesterday, 3, now, today))
    }

    @Test
    fun `sending on the same day adds one to the count`() {
        assertEquals(
            WeatherGateState(now, today.toString(), 2),
            weatherGateAfterSend(today.toString(), 1, now, today),
        )
    }

    @Test
    fun `the instruction text carries numbers and no place name`() {
        val json = """
            {
              "latitude": 30.25,
              "longitude": 120.15,
              "timezone": "Asia/Shanghai",
              "current": { "time": "2026-11-04T15:00", "temperature_2m": 19.4, "weather_code": 3 },
              "daily": {
                "time": ["2026-11-04", "2026-11-05"],
                "weather_code": [61, 0],
                "temperature_2m_max": [21.2, 23.8],
                "temperature_2m_min": [12.4, 13.1],
                "precipitation_probability_max": [65, 5]
              }
            }
        """.trimIndent()

        val text = composeWeatherText(Json.parseToJsonElement(json).jsonObject)

        assertNotNull(text)
        val body = text!!
        assertTrue(body.contains("现在 19℃"))
        assertTrue(body.contains("阴"))
        assertTrue(body.contains("今天 12~21℃"))
        assertTrue(body.contains("小雨"))
        assertTrue(body.contains("降水概率 65%"))
        assertTrue(body.contains("明天 13~24℃"))
        // 晴天不报降水概率：0% 是噪音
        assertFalse(body.contains("降水概率 5%"))
        // 一段天气里不该出现任何地名或坐标
        assertFalse(body.contains("杭州"))
        assertFalse(body.contains("30.2"))
    }

    @Test
    fun `an empty payload produces nothing`() {
        assertNull(composeWeatherText(Json.parseToJsonElement("{}").jsonObject))
    }

    @Test
    fun `weather codes covered are the common ones`() {
        assertEquals("晴", weatherCodeText(0))
        assertEquals("阴", weatherCodeText(3))
        assertEquals("小雨", weatherCodeText(61))
        assertEquals("雷阵雨", weatherCodeText(95))
        assertNull(weatherCodeText(9999))
    }
}
