package me.rerere.rikkahub.data.ai.prompts

import me.rerere.rikkahub.data.ai.RECALL_PATH
import me.rerere.rikkahub.data.model.MemoryFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class MemoryPromptTest {
    private val today = LocalDate.of(2026, 10, 23)
    private val profile = MemoryFile(MemoryFile.PROFILE_PATH, "- [stated] Name is Lin\n", updatedAt = 0)
    private val food = MemoryFile(
        path = "/topics/food.md",
        content = """
            ---
            name: food
            description: What the user eats and avoids
            aliases: [diet, 饮食]
            ---

            - [stated] Allergic to peanuts
        """.trimIndent(),
        updatedAt = 0,
    )
    private val diary = MemoryFile(
        path = MemoryFile.diaryPathOf(today.minusDays(1)),
        content = "- 早上去了医院，下午回公司加班到十点\n- 说这周不想再聊搬家的事\n",
        updatedAt = 0,
    )
    private val older = MemoryFile(
        path = MemoryFile.diaryPathOf(today.minusDays(3)),
        content = "- 三天前的事\n",
        updatedAt = 0,
    )

    private fun String.block(tag: String) = substringAfter("<$tag").substringAfter(">").substringBefore("</$tag>").trim()

    @Test
    fun `profile is injected in full with its version and other files only appear in the listing`() {
        val prompt = buildMemoryPrompt(listOf(profile, food), today)

        assertTrue(prompt.contains("<profile version=\"${profile.version}\">"))
        assertEquals("- [stated] Name is Lin", prompt.block("profile"))

        val listing = prompt.block("memory_listing")
        assertTrue(listing.startsWith("/topics/food.md | What the user eats and avoids | aliases: diet, 饮食 | updated: "))
        assertFalse(listing.contains(MemoryFile.PROFILE_PATH))
        assertFalse(prompt.contains("Allergic to peanuts"))
    }

    @Test
    fun `a pinned file is injected in full and leaves the listing`() {
        val pinned = food.copy(pinned = true)
        val prompt = buildMemoryPrompt(listOf(profile, pinned), today)

        assertTrue(prompt.contains("<pinned path=\"/topics/food.md\" version=\"${pinned.version}\">"))
        assertTrue(prompt.contains("Allergic to peanuts"))
        assertFalse(prompt.block("memory_listing").contains("/topics/food.md"))
    }

    @Test
    fun `profile is not injected twice when it is also marked pinned`() {
        val prompt = buildMemoryPrompt(listOf(profile.copy(pinned = true)), today)

        assertFalse(prompt.contains("<pinned path=\"/profile.md\""))
        assertTrue(prompt.contains("<profile version="))
    }

    @Test
    fun `missing files are shown as empty and creatable`() {
        val prompt = buildMemoryPrompt(emptyList(), today)

        assertTrue(prompt.contains("<preferences version=\"new\">"))
        assertEquals("(empty)", prompt.block("preferences"))
        assertEquals("(no files yet)", prompt.block("memory_listing"))
    }

    @Test
    fun `the diary is injected in full`() {
        val prompt = buildMemoryPrompt(listOf(profile, diary), today)

        assertTrue(prompt.contains("<diary date=\"2026-10-22\">"))
        assertTrue(prompt.block("diary").contains("早上去了医院"))
    }

    @Test
    fun `every block is injected while it fits the budget, oldest first`() {
        val todays = MemoryFile(MemoryFile.diaryPathOf(today), "- 今天的事\n", updatedAt = 0)

        val prompt = buildMemoryPrompt(listOf(diary, todays, older), today)

        // 预算装得下就都进：按时间正序，和窗口按天无关
        assertEquals(3, Regex("<diary ").findAll(prompt).count())
        assertTrue(prompt.indexOf("2026-10-20") < prompt.indexOf("2026-10-22"))
        assertTrue(prompt.indexOf("2026-10-22") < prompt.indexOf("2026-10-23"))
        assertTrue(prompt.contains("三天前的事"))
        assertTrue(prompt.contains("早上去了医院"))
        assertTrue(prompt.contains("今天的事"))
        // 日记由压缩写入，既不进清单也不通过工具读
        assertFalse(prompt.block("memory_listing").contains("/diary/"))
    }

    @Test
    fun `blocks past the budget are left out instead of being cut in half`() {
        val long = "长".repeat(3000) // ≈2000 token，两份就是 4000，超过 3000 的预算
        val todays = MemoryFile(MemoryFile.diaryPathOf(today), long, updatedAt = 0)
        val yesterday = MemoryFile(MemoryFile.diaryPathOf(today.minusDays(1)), long, updatedAt = 0)

        val prompt = buildMemoryPrompt(listOf(yesterday, todays), today)

        // 最新的先进，装完剩下的不够第二份，更旧的不再进（不塞半截）
        assertEquals(1, Regex("<diary ").findAll(prompt).count())
        assertTrue(prompt.contains("2026-10-23"))
    }

    @Test
    fun `static rules precede the store and the diary sits at the very end`() {
        val prompt = buildMemoryPrompt(listOf(profile, food, diary), today)

        // 规则与格式在前、记忆文件居中、日记殿后：压缩改日记时系统提示词的缓存断点最晚
        assertTrue(prompt.indexOf("## When to read") < prompt.indexOf("<profile version="))
        assertTrue(prompt.indexOf("<memory_format>") < prompt.indexOf("<profile version="))
        assertTrue(prompt.indexOf("<memory_listing>") < prompt.indexOf("<diary date="))
        assertTrue(prompt.trimEnd().endsWith("</diary>\n</memory_system>"))
    }

    @Test
    fun `the proactive prompt carries the newest block only, and no write rules`() {
        val todays = MemoryFile(MemoryFile.diaryPathOf(today), "- 今天的事\n", updatedAt = 0)
        val prompt = buildProactiveMemoryPrompt(listOf(profile, food, older, diary, todays))

        // 主动消息没有工具也不写记忆：规则、写入格式、文件清单都不给它
        assertFalse(prompt.contains("## When to read"))
        assertFalse(prompt.contains("## When to write"))
        assertFalse(prompt.contains("## 写到哪里"))
        assertFalse(prompt.contains("<memory_listing>"))
        // 日记只给最新一块，不看预算也从新到旧——它要的是"最近在聊什么"
        assertEquals(1, Regex("<diary ").findAll(prompt).count())
        assertTrue(prompt.block("diary").contains("今天的事"))
        assertFalse(prompt.contains("三天前的事"))
        // 身份和偏好仍然整篇给
        assertTrue(prompt.block("profile").contains("Name is Lin"))
    }

    @Test
    fun `consolidation input carries the memory state and each conversation's new turns`() {
        val conversation = MemoryConsolidationConversation(
            id = "c-1",
            title = "搬家",
            newTurns = "[USER #4]: I moved to Hangzhou",
            turns = 3,
        )

        val input = buildMemoryConsolidationInput(files = listOf(profile, food), conversations = listOf(conversation))

        assertEquals("- [stated] Name is Lin", input.block("profile"))
        assertTrue(input.block("memory_listing").startsWith("/topics/food.md"))
        assertEquals("<conversation id=\"c-1\" title=\"搬家\" turns=\"3\">", input.lineSequence().elementAt(input.lineSequence().indexOfFirst { it.startsWith("<conversation") }))
        assertEquals("(none is not expected here)".let { "[USER #4]: I moved to Hangzhou" }, input.block("new_turns"))
        // 日记由压缩写入、只注入主对话，不进整理
        assertFalse(input.contains("<diary"))
        // 只发块覆盖的那段对话：不带前情，也不带上一段的摘要
        assertFalse(input.contains("<recent_context>"))
    }

    @Test
    fun `consolidation input says so when there is nothing new`() {
        val input = buildMemoryConsolidationInput(files = listOf(profile), conversations = emptyList())

        assertTrue(input.endsWith("(no new conversation turns)"))
        assertFalse(input.contains("<conversation"))
    }

    @Test
    fun `whole-store tidying is only asked for in a full review`() {
        assertFalse(buildMemoryConsolidationPrompt(fullReview = false).contains("## Full review"))
        assertTrue(buildMemoryConsolidationPrompt(fullReview = true).contains("## Full review"))
    }

    @Test
    fun `no memory-delete tool is handed out, in any mode`() {
        assertFalse(buildMemoryConsolidationPrompt(fullReview = false).contains("memory_delete"))
        assertFalse(buildMemoryConsolidationPrompt(fullReview = true).contains("memory_delete"))
        assertFalse(buildMemoryPrompt(listOf(profile), today).contains("memory_delete"))
    }

    @Test
    fun `a fact is kept when it still holds in a month`() {
        val prompt = buildMemoryConsolidationPrompt(fullReview = false)

        // 判断尺度只有一个：一个月；旧稿里写的是三个月，两处并存时模型会随机挑
        assertTrue(prompt.contains("still hold in a month"))
        assertFalse(prompt.contains("three months"))
    }

    @Test
    fun `consolidation prompt names daily things and checks the batch for misses`() {
        val prompt = buildMemoryConsolidationPrompt(fullReview = false)

        // 吃了什么、对东西的评价这类会很快过期的事，是召回库的正料，清单里必须点名；
        // 只说 facts 的时候，这些事件和看法会被当成"不是事实"整批筛掉
        assertTrue(prompt.contains("what they did, ate, went to or bought"))
        assertTrue(prompt.contains("what they thought of something"))
        // 开场白不能把过滤器设成"长期"——那样短命的日常永远走不到召回库那一步
        assertFalse(prompt.contains("worth keeping long term"))
        // 收尾前的自查：漏了要回去看，但不许为凑数拆条或编造
        assertTrue(prompt.contains("## Before you finish"))
        assertTrue(prompt.contains("never split a fact"))
        // 召回库是固定一步，不是"处理完文件之后顺手"
        assertTrue(prompt.contains("not optional"))
    }

    @Test
    fun `recent-chat guidance names both tools and is a separate block`() {
        val prompt = buildRecentChatsPrompt()

        assertTrue(prompt.startsWith("<recent_chats>"))
        assertTrue(prompt.contains("recent_chats:"))
        assertTrue(prompt.contains("conversation_search:"))
        // 主对话的记忆块里不该混进这份说明
        assertFalse(buildMemoryPrompt(listOf(profile), today).contains("conversation_search"))
    }

    @Test
    fun `consolidation input never carries the recall index`() {
        val recall = MemoryFile(
            path = RECALL_PATH,
            content = "- (2026-10-21) 她说头有点疼\n",
            updatedAt = 0,
        )

        val input = buildMemoryConsolidationInput(files = listOf(profile, recall), conversations = emptyList())

        // 召回库只追加、不查重，整理时既不注入也不让模型读
        assertFalse(input.contains("她说头有点疼"))
        assertFalse(input.contains("<recall"))
        assertFalse(input.block("memory_listing").contains(RECALL_PATH))
    }

    @Test
    fun `the chat prompt carries no recall rules and no calibration`() {
        val prompt = buildMemoryPrompt(listOf(profile), today)

        // 主对话不写 recall，也不判断"什么时候该记"
        assertFalse(prompt.contains("## 召回库"))
        assertFalse(prompt.contains("## 写前判断"))
        assertFalse(prompt.contains("/recall.md"))
        assertFalse(prompt.contains("conversation_search"))
        // 它仍然知道怎么写文件
        assertTrue(prompt.contains("## 写到哪里"))
        assertTrue(prompt.contains("## 文件形状"))
        assertTrue(prompt.contains("## 只写用户说过的话"))
        assertTrue(prompt.contains("## 怎么改"))
    }

    @Test
    fun `the chat prompt forbids writing on its own initiative and defers to the user`() {
        val prompt = buildMemoryPrompt(listOf(profile), today)

        assertTrue(prompt.contains("Never write on your own initiative"))
        assertTrue(prompt.contains("the user's request wins"))
    }

    @Test
    fun `the chat prompt says nothing the chat model cannot act on`() {
        val prompt = buildMemoryPrompt(listOf(profile), today)

        // 入口已经封死，就不在提示词里解释"那个入口不归你"
        assertFalse(prompt.contains("background process"))
        // 删除整个主题由用户在记忆页面手动做，模型手里没有这把刀
        assertFalse(prompt.contains("Forget\" means"))
        assertFalse(prompt.contains("withhold criticism"))
        // "怎么用"整块已删
        assertFalse(prompt.contains("How to apply"))
    }

    @Test
    fun `the consolidation prompt carries the triage and the recall rules`() {
        val prompt = buildMemoryConsolidationPrompt(fullReview = false)

        assertTrue(prompt.contains("## 写前判断"))
        assertTrue(prompt.contains("## 召回库"))
        assertTrue(prompt.contains("memory_append"))
        assertTrue(prompt.contains("## 写到哪里"))
        // 只追加：不给它改写召回库的口子，后台的思考量才不会炸
        assertTrue(prompt.contains("只追加"))
        assertFalse(prompt.contains("memory_str_replace the old one"))
        // 计划按「一周内会不会了结」分流：随手说的小打算进召回库，跨周推进的进文件
        assertTrue(prompt.contains("不写长线计划和项目进度"))
        assertTrue(prompt.contains("几天内会了结的小打算可以写"))
        assertTrue(prompt.contains("几天内就会了结吗"))
        assertTrue(prompt.contains("还要跨几周推进的计划"))
        // 主题文件有结构，且是改写不是追加
        assertTrue(prompt.contains("## 打算"))
        assertTrue(prompt.contains("优先改写已有的那一行"))
    }

    @Test
    fun `the consolidation prompt works on conversation turns, not on the diary`() {
        val prompt = buildMemoryConsolidationPrompt(fullReview = false)

        // 做梦读的是上次整理之后的新轮次（对话原文），日记只注入主对话
        assertTrue(prompt.contains("<new_turns>"))
        // 对话检索工具已经从整理器手里摘掉，提示词里也不再提
        assertFalse(prompt.contains("conversation_read"))
        assertFalse(prompt.contains("conversation_search"))
        assertFalse(prompt.contains("## Reading the diary"))
        assertFalse(prompt.contains("one day's diary"))
    }

    @Test
    fun `the persona is only handed over when the assistant asks for it`() {
        val prompt = buildMemoryConsolidationPrompt(fullReview = false)

        assertFalse(prompt.contains("<assistant_persona>"))
        assertFalse(buildMemoryConsolidationPrompt(fullReview = false, persona = "   ").contains("<assistant_persona>"))
    }

    @Test
    fun `the persona block tells the organizer not to play the part`() {
        val prompt = buildMemoryConsolidationPrompt(
            fullReview = false,
            persona = "你是林的朋友，说话简短。",
        )

        assertTrue(prompt.contains("<assistant_persona>"))
        assertTrue(prompt.block("assistant_persona").contains("你是林的朋友"))
        assertTrue(prompt.contains("Do not adopt this voice"))
        assertTrue(prompt.contains("Record only the user's side"))
        // 人设放在格式规则之前，免得压过规则
        assertTrue(prompt.indexOf("<assistant_persona>") < prompt.indexOf("## 写到哪里"))
    }
}
