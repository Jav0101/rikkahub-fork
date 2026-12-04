package me.rerere.rikkahub.data.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

/**
 * 纯 JVM 单测：只测 [MemoryRecall.search] 的排序/门槛逻辑，不碰 Android/ONNX。
 * cosines 数组与 entries 下标一一对应，Double.NaN 表示该条目暂无向量（放行）。
 */
class MemoryRecallTest {
    private val today: LocalDate = LocalDate.of(2026, 10, 20)

    private fun e(date: String, text: String, block: String? = null) =
        RecallEntry(LocalDate.parse(date), text, block)

    @Test
    fun `纯词法路径与旧版行为一致`() {
        val entries = listOf(
            e("2026-10-18", "用户喜欢喝拿铁咖啡"),
            e("2026-10-17", "用户在学吉他"),
            e("2026-10-14", "用户聊过咖啡拉花教程"),
        )
        val out = MemoryRecall.search(entries, "还想喝拿铁咖啡", today, cosines = null)
        // 只有含"拿铁咖啡"钩子的两条命中，按日期降序
        assertEquals(listOf("2026-10-18", "2026-10-14"), out.map { it.date.toString() })
    }

    @Test
    fun `纯向量路径可以召回无词法交集的条目`() {
        val entries = listOf(
            e("2026-10-17", "她养了一只叫小白的猫"),
            e("2026-10-16", "明天要去杭州出差"),
        )
        // 查询"宠物"有词法钩子但两条都没有交集；向量把猫那条排第一
        val cosines = doubleArrayOf(0.72, 0.31)
        val out = MemoryRecall.search(entries, "家里的宠物", today, cosines)
        assertEquals(listOf("她养了一只叫小白的猫"), out.map { it.text })
    }

    @Test
    fun `余弦底闸踢掉低于阈值但词法命中的条目`() {
        val entries = listOf(
            e("2026-10-18", "用户喜欢喝拿铁咖啡"),
            e("2026-10-14", "用户聊过咖啡拉花教程"),
        )
        // e2 词法命中"咖啡"但余弦 0.2，远低于底闸 → 整条踢掉
        val out = MemoryRecall.search(entries, "还想喝拿铁咖啡", today, doubleArrayOf(0.9, 0.2))
        assertEquals(listOf("用户喜欢喝拿铁咖啡"), out.map { it.text })
    }

    @Test
    fun `无向量NaN放行不被底闸误杀`() {
        val entries = listOf(
            e("2026-10-18", "用户喜欢喝拿铁咖啡"),
            e("2026-10-14", "用户聊过咖啡拉花教程"),
        )
        // NaN = 刚写入还没嵌好 → 只按词法排名，两条都放行
        val out = MemoryRecall.search(entries, "还想喝拿铁咖啡", today, doubleArrayOf(Double.NaN, Double.NaN))
        assertEquals(2, out.size)
    }

    @Test
    fun `同文本多日只保留最新一条`() {
        val entries = listOf(
            e("2026-10-18", "项目上线了"),
            e("2026-10-15", "项目上线了"),
            e("2026-10-14", "项目上线了"),
        )
        val out = MemoryRecall.search(entries, "项目上线", today, cosines = null)
        assertEquals(1, out.size)
        assertEquals("2026-10-18", out.first().date.toString())
    }

    @Test
    fun `窗口外条目不参与检索`() {
        val entries = listOf(
            e("2026-09-21", "用户喜欢喝拿铁咖啡"), // 早于 28 天保留窗口
        )
        val out = MemoryRecall.search(entries, "还想喝拿铁咖啡", today, cosines = null)
        assertTrue(out.isEmpty())
    }

    @Test
    fun `长消息整轮跳过召回`() {
        assertEquals(true, MemoryRecall.shouldRecall("还想喝拿铁咖啡"))
        assertEquals(false, MemoryRecall.shouldRecall(""))
        assertEquals(false, MemoryRecall.shouldRecall("   "))
        assertEquals(true, MemoryRecall.shouldRecall("字".repeat(150)))
        assertEquals(false, MemoryRecall.shouldRecall("字".repeat(151)))
    }

    @Test
    fun `合成查询为空时返回空`() {
        val entries = listOf(e("2026-10-18", "用户喜欢喝拿铁咖啡"))
        assertTrue(MemoryRecall.search(entries, "", today, cosines = null).isEmpty())
        assertTrue(MemoryRecall.search(entries, "   ", today, cosines = null).isEmpty())
        assertTrue(MemoryRecall.search(emptyList(), "拿铁咖啡", today, cosines = null).isEmpty())
    }

    @Test
    fun `cosines长度不匹配时回退纯词法`() {
        val entries = listOf(
            e("2026-10-18", "用户喜欢喝拿铁咖啡"),
            e("2026-10-17", "用户在学吉他"),
        )
        // 长度错 → 视为无向量，词法命中的照常返回
        val out = MemoryRecall.search(entries, "还想喝拿铁咖啡", today, doubleArrayOf(0.9))
        assertEquals(listOf("用户喜欢喝拿铁咖啡"), out.map { it.text })
    }

    @Test
    fun `topk上限为3`() {
        val entries = (14..17L).map { d ->
            e("2026-10-%02d".format(d), "用户喜欢喝拿铁咖啡$d")
        }
        val out = MemoryRecall.search(entries, "还想喝拿铁咖啡", today, cosines = null)
        assertEquals(3, out.size)
    }

    @Test
    fun `跨词边界切出来的碎片不算命中`() {
        val entries = listOf(
            e("2026-10-18", "澄说明天主动消息实装到澈这边"),
            e("2026-10-17", "澄去抽打 deepseek 修翻译的 bug"),
        )
        // 「说明」是"澄说"+"明天"跨词切出来的碎片，不能拿它当命中证据
        val out = MemoryRecall.search(entries, "说明deepseek讨人厌", today, cosines = null)
        assertEquals(listOf("澄去抽打 deepseek 修翻译的 bug"), out.map { it.text })
    }

    @Test
    fun `只命中共用词时不召回`() {
        // 「今天」在这个小林子里出现 8 次，靠它匹配等于没匹配
        val entries = (1..8).map { e("2026-10-1$it", "她今天做了第${it}件事") }
        assertTrue(MemoryRecall.search(entries, "今天好累", today, cosines = null).isEmpty())
    }

    @Test
    fun `很久以前的条目会被新鲜度挤出前三条`() {
        val entries = listOf(
            e("2026-10-20", "她吃了饭团"),
            e("2026-10-19", "她买了饭团"),
            e("2026-10-18", "她带了饭团"),
            e("2026-09-30", "她以前天天吃饭团"), // 20 天前，半衰期 7 天只剩一成多
        )
        val out = MemoryRecall.search(entries, "饭团", today, cosines = null)
        assertEquals(3, out.size)
        assertFalse(out.any { it.date.toString() == "2026-09-30" })
    }

    @Test
    fun `写进 recall 的行由系统盖章，模型写的日期被剥掉`() {
        val stamped = MemoryRecall.stamp(
            """
                - (2026-10-19) 她说头有点疼

                (2026-10-01) 她给登录页选了莫兰迪绿
                2026-09-30 她订了周六试驾
                她说要给妈妈买礼物
            """.trimIndent(),
            today,
        )

        assertEquals(
            """
                - (2026-10-20) 她说头有点疼
                - (2026-10-20) 她给登录页选了莫兰迪绿
                - (2026-10-20) 她订了周六试驾
                - (2026-10-20) 她说要给妈妈买礼物
            """.trimIndent(),
            stamped,
        )
    }

    @Test
    fun `盖章后的行能被解析回盖章那天`() {
        val parsed = MemoryRecall.parse(MemoryRecall.stamp("用户喜欢喝拿铁咖啡", today)!!)

        assertEquals(1, parsed.size)
        assertEquals(today, parsed.single().date)
        assertEquals("用户喜欢喝拿铁咖啡", parsed.single().text)
    }

    @Test
    fun `模型写歪的文件头被整段丢掉`() {
        val stamped = MemoryRecall.stamp(
            """
                ---
                name: recall
                title: 短期记忆
                description: 2026年10月22日的短期记录
                aliases: []
                ---
                - 她给登录页选了莫兰迪绿
            """.trimIndent(),
            today,
        )

        assertEquals("- (2026-10-20) 她给登录页选了莫兰迪绿", stamped)
    }

    @Test
    fun `行首的 stated 标签被剥掉`() {
        val stamped = MemoryRecall.stamp(
            """
                - [stated] 她还在 A 和 B 之间犹豫
                [Stated] 她打算周末回杭州
                - (2026-10-19) [stated] 项目下周验收
            """.trimIndent(),
            today,
        )

        assertEquals(
            """
                - (2026-10-20) 她还在 A 和 B 之间犹豫
                - (2026-10-20) 她打算周末回杭州
                - (2026-10-20) 项目下周验收
            """.trimIndent(),
            stamped,
        )
    }

    @Test
    fun `中文斜杠点号日期和行内重复的日期都被剥掉`() {
        val stamped = MemoryRecall.stamp(
            """
                - (2026-10-19) 2026年10月22日：聊到用户喜欢深红色
                2026/10/21 她订了周六试驾
                2026.10.18 她换了头像
            """.trimIndent(),
            today,
        )

        assertEquals(
            """
                - (2026-10-20) 聊到用户喜欢深红色
                - (2026-10-20) 她订了周六试驾
                - (2026-10-20) 她换了头像
            """.trimIndent(),
            stamped,
        )
    }

    @Test
    fun `只剩文件头时盖章结果为空`() {
        val stamped = MemoryRecall.stamp(
            """
                ---
                name: recall
                aliases: []
                ---
            """.trimIndent(),
            today,
        )

        assertEquals("", stamped)
    }

    @Test
    fun `没有定界符时以 description 开头的正文不会被当成文件头丢掉`() {
        val stamped = MemoryRecall.stamp("description: 她在写项目文档", today)

        assertEquals("- (2026-10-20) description: 她在写项目文档", stamped)
    }

    @Test
    fun `纯向量条目要用收紧的底闸`() {
        val entries = listOf(
            e("2026-10-17", "她养了一只叫小白的猫"),
            e("2026-10-16", "决定先把 SOP 写完，再去做机械操作"),
        )
        // 查询与两条都没有词法交集；0.65 过了 0.58 的宽松底闸但低于纯向量底闸 0.7 → 踢掉
        val out = MemoryRecall.search(entries, "忙完再来找你说话", today, doubleArrayOf(0.75, 0.65))
        assertEquals(listOf("她养了一只叫小白的猫"), out.map { it.text })
    }

    @Test
    fun `词法命中的条目维持宽松底闸`() {
        val entries = listOf(
            e("2026-10-18", "用户喜欢喝拿铁咖啡"),
        )
        // 词法命中 + 余弦 0.6：介于两闸之间，因为词法背书所以放行
        val out = MemoryRecall.search(entries, "还想喝拿铁咖啡", today, doubleArrayOf(0.6))
        assertEquals(listOf("用户喜欢喝拿铁咖啡"), out.map { it.text })
    }

    @Test
    fun `解析不出日期的行在滚动清理时被丢掉`() {
        val content = """
            - (2026-10-19) 有效条目
            - 没有日期的垃圾行
            title: 记忆
            - (2026-09-01) 太旧的条目
        """.trimIndent()

        val trimmed = MemoryRecall.trim(content, today)

        assertEquals("- (2026-10-19) 有效条目", trimmed)
    }

    @Test
    fun `同一天讲同一件事的只留一条，隔天的不算重复`() {
        val content = """
            - (2026-10-19) 她今天不想说话
            - (2026-10-19) 她今天不想说话
            - (2026-10-19) 她今天不太想说话
            - (2026-10-18) 她今天不想说话
        """.trimIndent()

        val trimmed = MemoryRecall.trim(content, today)!!

        assertEquals(
            listOf("- (2026-10-19) 她今天不想说话", "- (2026-10-18) 她今天不想说话"),
            trimmed.lines(),
        )
    }

    @Test
    fun `同一批里换个说法写第二遍的，写入时就挡掉`() {
        val stamped = MemoryRecall.stamp(
            """
                她今天不想说话
                她今天不太想说话
                她给登录页选了莫兰迪绿
            """.trimIndent(),
            today,
        )!!

        assertEquals(
            """
                - (2026-10-20) 她今天不想说话
                - (2026-10-20) 她给登录页选了莫兰迪绿
            """.trimIndent(),
            stamped,
        )
    }

    @Test
    fun `和同一天已有的条目太像时不再写一遍，但不同的事照写`() {
        val existing = """
            - (2026-10-20) 她今天不想说话
            - (2026-10-19) 她昨天还在加班
        """.trimIndent()

        val stamped = MemoryRecall.stamp(
            """
                她今天不太想说话
                她想周末去海边
            """.trimIndent(),
            today,
            existing,
        )!!

        assertEquals("- (2026-10-20) 她想周末去海边", stamped)
    }

    @Test
    fun `隔几天的相似条目不折叠，那是真实的再次提及`() {
        val existing = "- (2026-10-15) 她今天不想说话"

        val stamped = MemoryRecall.stamp("她今天不想说话", today, existing)!!

        assertEquals("- (2026-10-20) 她今天不想说话", stamped)
    }

    @Test
    fun `全是重复时返回 null，让调用方跳过写入而不是报错`() {
        val existing = "- (2026-10-20) 她今天不想说话"

        assertNull(MemoryRecall.stamp("她今天不想说话", today, existing))
    }

    @Test
    fun `只是措辞相近的两件事不会被误判成重复`() {
        val stamped = MemoryRecall.stamp(
            """
                她今天去了医院
                她今天去了公司
                她喜欢喝咖啡
                她喜欢拿铁
            """.trimIndent(),
            today,
        )!!

        assertEquals(4, stamped.lines().size)
    }

    @Test
    fun `带块标记的条目解析出块名，正文不含标记`() {
        val parsed = MemoryRecall.parse("- (2026-10-20) 她今天不想说话 <!-- b:2026-10-20-143012 -->")

        assertEquals(1, parsed.size)
        assertEquals("她今天不想说话", parsed.single().text)
        assertEquals("2026-10-20-143012", parsed.single().block)
    }

    @Test
    fun `同一个块写下的条目整块注入后不再召回，别的块照常`() {
        val exclusion = RecallExclusion(blocks = setOf("B1"))
        val inBlock = e("2026-10-20", "她今天不想说话", block = "B1")
        val otherBlock = e("2026-10-20", "她想周末去海边", block = "B2")

        assertTrue(exclusion.excludes(inBlock))
        assertFalse(exclusion.excludes(otherBlock))
    }

    @Test
    fun `老条目没有块名时回退到按天判断`() {
        val exclusion = RecallExclusion(days = setOf(LocalDate.of(2026, 10, 20)))

        assertTrue(exclusion.excludes(e("2026-10-20", "她今天不想说话")))
        assertFalse(exclusion.excludes(e("2026-10-19", "她订了周六试驾")))
    }

    @Test
    fun `写入时把块名挂在行尾`() {
        val stamped = MemoryRecall.stamp("她今天不想说话", today, block = "2026-10-20-143012")

        assertEquals("- (2026-10-20) 她今天不想说话 <!-- b:2026-10-20-143012 -->", stamped)
    }

    @Test
    fun `判重时块标记不参与比较，同一个块重复写照样折叠`() {
        val existing = "- (2026-10-20) 她今天不想说话 <!-- b:2026-10-20-100000 -->"

        assertNull(MemoryRecall.stamp("她今天不太想说话", today, existing, block = "2026-10-20-160000"))
    }

    @Test
    fun `窗口条数只算窗口内的条目`() {
        val content = """
            - (2026-10-20) 今天去了医院
            - (2026-10-19) 昨天在改简历
            - (2026-09-21) 上个月聊过搬家
            - 这行不是条目
        """.trimIndent()

        val window = MemoryRecall.window(content, today)

        assertEquals(2, window.count)
        assertEquals(28L, window.keepDays)
        assertEquals(560, window.maxEntries)
    }

    @Test
    fun `窗口条数不超过条数上限`() {
        val alphabet = "abcdefghijklmnopqrstuvwxyz0123456789"
        val random = java.util.Random(42)
        // 多造一些，确保真的触发裁剪
        val content = (0 until 600).joinToString("\n") {
            val text = (0 until 12).map { alphabet[random.nextInt(alphabet.length)] }.joinToString("")
            "- (2026-10-20) $text"
        }

        assertEquals(560, MemoryRecall.window(content, today).count)
    }

    @Test
    fun `明细记下选中的条目和命中的词`() {
        val entries = listOf(
            e("2026-10-19", "用户喜欢喝拿铁咖啡"),
            e("2026-10-18", "用户在学吉他"),
            e("2026-10-17", "用户聊过咖啡拉花教程"),
            e("2026-10-16", "用户想去杭州出差"),
        )

        val result = MemoryRecall.searchWithDiagnostics(entries, "还想喝拿铁咖啡", today, cosines = null)

        // 结果本身不能因为多记明细而改变
        assertEquals(listOf("2026-10-19", "2026-10-17"), result.entries.map { it.date.toString() })
        val trace = result.trace!!
        assertEquals(4, trace.candidates)
        assertEquals(2, trace.entries.size)
        // 命中词必须写出来：误召时靠它决定屏蔽哪个
        assertTrue(trace.entries.first().matched.toString(), trace.entries.first().matched.contains("拿铁"))
        // 没有向量时余弦留空，不能填 0——0 会被读成"很像"
        assertNull(trace.entries.first().cosine)
    }

    @Test
    fun `陪衬词把命中的片段挡在外面`() {
        val entries = listOf(
            e("2026-10-19", "用户喜欢喝拿铁咖啡"),
            e("2026-10-17", "用户聊过咖啡拉花教程"),
        )

        val result = MemoryRecall.searchWithDiagnostics(
            entries = entries,
            query = "还想喝拿铁咖啡",
            today = today,
            cosines = null,
            fillers = setOf("咖啡"),
        )

        // 屏蔽"咖啡"之后，拉花那条一个钩子都中不了，只剩喝拿铁这条
        assertEquals(listOf("2026-10-19"), result.entries.map { it.date.toString() })
        assertTrue(result.trace!!.entries.first().matched.none { it == "咖啡" })
    }

    @Test
    fun `一条候选都没有时不写明细`() {
        val result = MemoryRecall.searchWithDiagnostics(emptyList(), "拿铁咖啡", today, cosines = null)
        assertTrue(result.entries.isEmpty())
        assertNull(result.trace)
    }
}
