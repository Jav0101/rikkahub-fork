package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.repository.FakeMemoryDAO
import me.rerere.rikkahub.data.repository.MemoryRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryToolsTest {
    private val repository = MemoryRepository(FakeMemoryDAO())
    private val tools = buildMemoryTools(repository, "assistant").associateBy { it.name }

    private suspend fun call(name: String, args: JsonObjectBuilder.() -> Unit): JsonObject {
        val output = tools.getValue(name).execute(buildJsonObject(args))
        return Json.parseToJsonElement((output.single() as UIMessagePart.Text).text).jsonObject
    }

    private fun JsonObject.string(key: String) = this[key]?.jsonPrimitive?.content

    @Test
    fun `a written file can be read back and edited with the returned version`() = runBlocking {
        val written = call(MemoryToolNames.WRITE) {
            put("path", "/topics/food.md")
            put("content", "- [stated] Likes noodles\n")
            put("if_version", "new")
        }
        val read = call(MemoryToolNames.READ) {
            put("path", buildJsonArray { add("/topics/food.md"); add("/topics/none.md") })
        }
        val file = read.getValue("files").jsonArray.single().jsonObject

        assertEquals(written.string("version"), file.string("version"))
        assertEquals("- [stated] Likes noodles\n", file.string("content"))
        assertEquals(listOf("/topics/none.md"), read.getValue("not_found").jsonArray.map { it.jsonPrimitive.content })

        val appended = call(MemoryToolNames.APPEND) {
            put("path", "/topics/food.md")
            put("content", "- [stated] Allergic to peanuts")
            put("if_version", file.string("version"))
        }
        assertNull(appended["error"])
        assertEquals(
            "- [stated] Likes noodles\n- [stated] Allergic to peanuts\n",
            repository.getFile("assistant", "/topics/food.md")?.content,
        )
    }

    @Test
    fun `memory_read accepts a single path string`() = runBlocking {
        repository.writeFile("assistant", "/topics/note.md", "- [stated] Likes tea\n")

        val read = call(MemoryToolNames.READ) { put("path", "/topics/note.md") }

        assertEquals("/topics/note.md", read.getValue("files").jsonArray.single().jsonObject.string("path"))
    }

    @Test
    fun `files that are always in context give up their version but not their text`() = runBlocking {
        repository.writeFile("assistant", "/profile.md", "- [stated] Name is Lin\n")
        repository.writeFile("assistant", "/preferences.md", "- [stated] Prefers short answers\n")
        repository.writeFile("assistant", "/topics/food.md", "- [stated] Likes noodles\n")
        repository.setPinned("assistant", "/topics/food.md", true)

        val read = call(MemoryToolNames.READ) {
            put(
                "path",
                buildJsonArray {
                    add("/profile.md")
                    add("/preferences.md")
                    add("/topics/food.md")
                },
            )
        }

        // 正文已经在 system prompt 里，不再回传，否则模型会以为自己没看过而反复读
        assertTrue(read.getValue("files").jsonArray.isEmpty())
        val inContext = read.getValue("already_in_context").jsonArray.map { it.jsonObject }
        assertEquals(
            listOf("/profile.md", "/preferences.md", "/topics/food.md"),
            inContext.map { it.string("path") },
        )
        inContext.forEach { file ->
            assertNull(file["content"])
            // 版本还得给，不然模型改不动这几个文件
            assertNotNull(file.string("version"))
        }
    }

    @Test
    fun `unpinning a file makes it readable again`() = runBlocking {
        repository.writeFile("assistant", "/topics/food.md", "- [stated] Likes noodles\n")
        repository.setPinned("assistant", "/topics/food.md", true)
        repository.setPinned("assistant", "/topics/food.md", false)

        val read = call(MemoryToolNames.READ) {
            put("path", buildJsonArray { add("/topics/food.md") })
        }

        assertEquals(
            "- [stated] Likes noodles\n",
            read.getValue("files").jsonArray.single().jsonObject.string("content"),
        )
    }

    @Test
    fun `a version conflict returns the latest content so the edit can be retried`() = runBlocking {
        repository.writeFile("assistant", "/topics/food.md", "- [stated] Likes noodles\n")
        val current = repository.getFile("assistant", "/topics/food.md")!!

        val conflict = call(MemoryToolNames.STR_REPLACE) {
            put("path", "/topics/food.md")
            put("old_str", "noodles")
            put("new_str", "rice")
            put("if_version", "stale")
        }

        assertNotNull(conflict["error"])
        assertEquals(current.version, conflict.string("current_version"))
        assertEquals(current.content, conflict.string("current_content"))

        val retried = call(MemoryToolNames.STR_REPLACE) {
            put("path", "/topics/food.md")
            put("old_str", "noodles")
            put("new_str", "rice")
            put("if_version", conflict.string("current_version"))
        }
        assertNull(retried["error"])
        assertEquals("- [stated] Likes rice\n", repository.getFile("assistant", "/topics/food.md")?.content)
    }

    @Test
    fun `editing a missing file points to creating it`() = runBlocking {
        val result = call(MemoryToolNames.APPEND) {
            put("path", "/topics/none.md")
            put("content", "- line")
            put("if_version", "abc")
        }

        assertTrue(result.string("error")!!.contains("does not exist"))
        assertNull(result["current_content"])
    }

    @Test
    fun `card and ID numbers are refused and nothing is written`() = runBlocking {
        val card = call(MemoryToolNames.WRITE) {
            put("path", "/topics/finance.md")
            put("content", "- [stated] Card number is 4111 1111 1111 1111\n")
            put("if_version", "new")
        }
        val id = call(MemoryToolNames.WRITE) {
            put("path", "/profile.md")
            put("content", "- [stated] 身份证号11010519491231002X\n")
            put("if_version", "new")
        }

        assertTrue(card.string("error")!!.contains("bank card number"))
        assertTrue(id.string("error")!!.contains("ID number"))
        assertTrue(repository.getFiles("assistant").isEmpty())
    }

    @Test
    fun `ordinary numbers are not mistaken for card or ID numbers`() {
        assertNull(findForbiddenMemoryContent("Phone is +86 138 0013 8000, order 2026100812345678"))
        assertNull(findForbiddenMemoryContent("Born 1990-05-17, moved in 2021"))
        assertNotNull(findForbiddenMemoryContent("SSN 123-45-6789"))
    }

    @Test
    fun `the recall index can be appended to but never read back`() = runBlocking {
        val appended = call(MemoryToolNames.APPEND) {
            put("path", "/recall.md")
            put("content", "- 她说头有点疼")
            put("if_version", "")
        }
        assertNull(appended["error"])
        assertTrue(repository.getFile("assistant", "/recall.md")!!.content.startsWith("- ("))
        // recall 只由检索注入，读工具看不见它
        val read = call(MemoryToolNames.READ) { put("path", buildJsonArray { add("/recall.md") }) }
        assertTrue(read.getValue("files").jsonArray.isEmpty())
        assertEquals(listOf("/recall.md"), read.getValue("not_found").jsonArray.map { it.jsonPrimitive.content })
    }

    @Test
    fun `the chat side cannot touch the recall index at all`() = runBlocking {
        val chatTools = buildMemoryTools(repository, "assistant", allowRecallWrite = false)
            .associateBy { it.name }

        suspend fun chatCall(name: String, args: JsonObjectBuilder.() -> Unit): JsonObject {
            val output = chatTools.getValue(name).execute(buildJsonObject(args))
            return Json.parseToJsonElement((output.single() as UIMessagePart.Text).text).jsonObject
        }

        val appended = chatCall(MemoryToolNames.APPEND) {
            put("path", "/recall.md")
            put("content", "- 她说头有点疼")
            put("if_version", "")
        }
        val written = chatCall(MemoryToolNames.WRITE) {
            put("path", "/recall.md")
            put("content", "- 她说头有点疼")
            put("if_version", "new")
        }

        assertTrue(appended.string("error")!!.contains("background memory process"))
        assertTrue(written.string("error")!!.contains("only accepts memory_append"))
        assertTrue(repository.getFiles("assistant").isEmpty())
    }

    @Test
    fun `the chat side's append description says nothing about the recall index`() {
        val chatTools = buildMemoryTools(repository, "assistant", allowRecallWrite = false)
            .associateBy { it.name }
        val chatAppend = chatTools.getValue(MemoryToolNames.APPEND).parameters().toString()
        val backgroundAppend = tools.getValue(MemoryToolNames.APPEND).parameters().toString()

        // 主对话写不了 recall，描述里连这个名字都不该出现
        assertFalse(chatAppend.contains("recall", ignoreCase = true))
        assertTrue(backgroundAppend.contains("recall", ignoreCase = true))
    }

    @Test
    fun `every writable file shares one size limit and only topics may split`() = runBlocking {
        val big = "字".repeat(1500) // ≈4.5KB，超过统一上限

        val topic = call(MemoryToolNames.WRITE) {
            put("path", "/topics/big.md")
            put("content", big)
            put("if_version", "new")
        }
        val profile = call(MemoryToolNames.WRITE) {
            put("path", "/profile.md")
            put("content", big)
            put("if_version", "new")
        }

        assertTrue(topic.string("error")!!.contains("4KB"))
        assertTrue(topic.string("error")!!.contains("split"))
        // profile 同样是 4KB，但只许就地压缩，不给拆分的建议
        assertTrue(profile.string("error")!!.contains("4KB"))
        assertTrue(profile.string("error")!!.contains("Compress it in place"))
        assertFalse(profile.string("error")!!.contains("split the subject"))
    }
}
