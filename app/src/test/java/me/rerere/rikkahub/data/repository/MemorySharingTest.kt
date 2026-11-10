package me.rerere.rikkahub.data.repository

import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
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
}
