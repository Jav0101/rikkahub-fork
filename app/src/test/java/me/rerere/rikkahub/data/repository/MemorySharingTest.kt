package me.rerere.rikkahub.data.repository

import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class MemorySharingTest {

    private fun assistant(
        name: String,
        global: Boolean = true,
        memory: Boolean = true,
        auto: Boolean = true,
        persona: Boolean = false,
        scheduled: Boolean = false,
    ) = Assistant(
        id = Uuid.random(),
        name = name,
        enableMemory = memory,
        useGlobalMemory = global,
        autoConsolidateMemory = auto,
        consolidateWithPersona = persona,
        enableScheduledMessage = scheduled,
    )

    private fun Settings.byName(name: String): Assistant =
        assistants.first { it.name == name }

    @Test
    fun `turning auto dream off on one assistant turns it off for the whole library`() {
        val a = assistant("a", auto = true)
        val b = assistant("b", auto = true)
        val settings = Settings(assistants = listOf(a, b))

        val updated = settings.withSharedMemoryPolicy(a.copy(autoConsolidateMemory = false))

        assertFalse(updated.byName("a").autoConsolidateMemory)
        assertFalse(updated.byName("b").autoConsolidateMemory)
    }

    @Test
    fun `turning persona on for one assistant turns it on for the whole library`() {
        val a = assistant("a", persona = false)
        val b = assistant("b", persona = false)
        val settings = Settings(assistants = listOf(a, b))

        val updated = settings.withSharedMemoryPolicy(a.copy(consolidateWithPersona = true))

        assertTrue(updated.byName("a").consolidateWithPersona)
        assertTrue(updated.byName("b").consolidateWithPersona)
    }

    @Test
    fun `editing one switch does not touch the other`() {
        val a = assistant("a", auto = true, persona = false)
        val b = assistant("b", auto = true, persona = false)
        val settings = Settings(assistants = listOf(a, b))

        val updated = settings.withSharedMemoryPolicy(a.copy(autoConsolidateMemory = false))

        assertFalse(updated.byName("b").autoConsolidateMemory)
        assertFalse(updated.byName("b").consolidateWithPersona)
    }

    @Test
    fun `assistants on private libraries are independent`() {
        val a = assistant("a", global = false, auto = true)
        val b = assistant("b", global = false, auto = true)
        val settings = Settings(assistants = listOf(a, b))

        val updated = settings.withSharedMemoryPolicy(a.copy(autoConsolidateMemory = false))

        assertFalse(updated.byName("a").autoConsolidateMemory)
        assertTrue(updated.byName("b").autoConsolidateMemory)
    }

    @Test
    fun `joining global memory adopts the library policy instead of overriding it`() {
        val a = assistant("a", auto = false, persona = true)
        val b = assistant("b", global = false, auto = true, persona = false)
        val settings = Settings(assistants = listOf(a, b))

        // b 切进全局记忆：它自己那份旧值（自动做梦开、人设关）不该把 a 翻掉
        val updated = settings.withSharedMemoryPolicy(
            b.copy(useGlobalMemory = true)
        )

        assertFalse(updated.byName("a").autoConsolidateMemory)
        assertTrue(updated.byName("a").consolidateWithPersona)
        assertFalse(updated.byName("b").autoConsolidateMemory)
        assertTrue(updated.byName("b").consolidateWithPersona)
    }

    @Test
    fun `legacy mixed state is unified with any-on-wins`() {
        val a = assistant("a", auto = false, persona = true)
        val b = assistant("b", auto = true, persona = false)
        val settings = Settings(assistants = listOf(a, b))

        val unified = settings.withUnifiedMemoryPolicy()

        assertTrue(unified.byName("a").autoConsolidateMemory)
        assertTrue(unified.byName("b").autoConsolidateMemory)
        assertTrue(unified.byName("a").consolidateWithPersona)
        assertTrue(unified.byName("b").consolidateWithPersona)
    }

    @Test
    fun `turning scheduled messages on for one assistant turns it on for the whole library`() {
        val a = assistant("a", scheduled = false)
        val b = assistant("b", scheduled = false)
        val settings = Settings(assistants = listOf(a, b))

        val updated = settings.withSharedMemoryPolicy(a.copy(enableScheduledMessage = true))

        assertTrue(updated.byName("a").enableScheduledMessage)
        // 纸条会投到库里任意一个助手名下，开关分裂就没法解释"谁开了算数"
        assertTrue(updated.byName("b").enableScheduledMessage)
    }

    @Test
    fun `scheduled switch does not drag the other two along`() {
        val a = assistant("a", auto = true, persona = false, scheduled = false)
        val b = assistant("b", auto = true, persona = false, scheduled = false)
        val settings = Settings(assistants = listOf(a, b))

        val updated = settings.withSharedMemoryPolicy(a.copy(enableScheduledMessage = true))

        assertTrue(updated.byName("b").autoConsolidateMemory)
        assertFalse(updated.byName("b").consolidateWithPersona)
        assertTrue(updated.byName("b").enableScheduledMessage)
    }

    @Test
    fun `legacy mixed state unifies scheduled messages with any-on-wins`() {
        val a = assistant("a", scheduled = false)
        val b = assistant("b", scheduled = true)
        val settings = Settings(assistants = listOf(a, b))

        val unified = settings.withUnifiedMemoryPolicy()

        assertTrue(unified.byName("a").enableScheduledMessage)
        assertTrue(unified.byName("b").enableScheduledMessage)
    }

    @Test
    fun `assistant with memory off still follows the library so it is ready when turned on`() {
        val a = assistant("a", auto = true)
        val b = assistant("b", memory = false, auto = true)
        val settings = Settings(assistants = listOf(a, b))

        val updated = settings.withSharedMemoryPolicy(a.copy(autoConsolidateMemory = false))

        assertFalse(updated.byName("a").autoConsolidateMemory)
        assertFalse(updated.byName("b").autoConsolidateMemory)
    }

    // ---- 主动消息：整库一套节奏 ----

    @Test
    fun `turning proactive messages on for one assistant turns them on for the whole library`() {
        val a = assistant("a")
        val b = assistant("b")
        val settings = Settings(assistants = listOf(a, b))

        val updated = settings.withSharedMemoryPolicy(a.copy(enableProactiveMessage = true))

        assertTrue(updated.byName("a").enableProactiveMessage)
        // 每个库只有一条倒计时、消息投给最近活跃的窗口，开关分裂就没法解释"谁开着算数"
        assertTrue(updated.byName("b").enableProactiveMessage)
    }

    @Test
    fun `changing the interval on one assistant changes it for the whole library`() {
        val a = assistant("a")
        val b = assistant("b")
        val settings = Settings(assistants = listOf(a, b))

        val updated = settings.withSharedMemoryPolicy(
            a.copy(proactiveIntervalMinutes = 30, proactiveIntervalMaxMinutes = 60)
        )

        assertEquals(30, updated.byName("b").proactiveIntervalMinutes)
        assertEquals(60, updated.byName("b").proactiveIntervalMaxMinutes)
    }

    @Test
    fun `dnd usage and weather follow the library too`() {
        val a = assistant("a")
        val b = assistant("b")
        val settings = Settings(assistants = listOf(a, b))

        val updated = settings.withSharedMemoryPolicy(
            a.copy(
                proactiveDndStart = "22:30",
                proactiveDndEnd = "06:30",
                proactiveIncludeUsage = false,
                proactiveWeather = true,
                proactiveWeatherPlace = "hangzhou",
            )
        )

        val sibling = updated.byName("b")
        assertEquals("22:30", sibling.proactiveDndStart)
        assertEquals("06:30", sibling.proactiveDndEnd)
        assertFalse(sibling.proactiveIncludeUsage)
        assertTrue(sibling.proactiveWeather)
        assertEquals("hangzhou", sibling.proactiveWeatherPlace)
    }

    @Test
    fun `weather quota counters stay on the assistant that actually spoke`() {
        val a = assistant("a")
        val b = assistant("b")
        val settings = Settings(assistants = listOf(a, b))

        val updated = settings.withSharedMemoryPolicy(
            a.copy(proactiveWeatherLastAt = 123L, proactiveWeatherDay = "2026-11-25", proactiveWeatherCount = 2)
        )

        // 额度是运行状态：B 没开口过，不该因为 A 发了一次就以为自己今天已经带过天气
        assertEquals(0L, updated.byName("b").proactiveWeatherLastAt)
        assertEquals(0, updated.byName("b").proactiveWeatherCount)
    }

    @Test
    fun `proactive settings do not leak into another library`() {
        val a = assistant("a", global = true)
        val b = assistant("b", global = true)
        val solo = assistant("solo", global = false)
        val settings = Settings(assistants = listOf(a, b, solo))

        val updated = settings.withSharedMemoryPolicy(a.copy(enableProactiveMessage = true))

        assertTrue(updated.byName("b").enableProactiveMessage)
        assertFalse(updated.byName("solo").enableProactiveMessage)
    }

    @Test
    fun `legacy mixed state unifies proactive messages with any-on-wins`() {
        val off = assistant("off")
        val on = assistant("on").copy(
            enableProactiveMessage = true,
            proactiveIntervalMinutes = 40,
            proactiveIntervalMaxMinutes = 80,
        )
        val settings = Settings(assistants = listOf(off, on))

        val unified = settings.withUnifiedMemoryPolicy()

        assertTrue(unified.byName("off").enableProactiveMessage)
        // 参数跟着开着的那个人：关掉的那个用的是默认值，照搬会把整库的间隔改掉
        assertEquals(40, unified.byName("off").proactiveIntervalMinutes)
        assertEquals(80, unified.byName("off").proactiveIntervalMaxMinutes)
    }
}
