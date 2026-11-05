package me.rerere.rikkahub.data.ai

import kotlin.uuid.Uuid
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 整理批次的切分规则：均分而不是硬切，块内的小日期堆并回最大的那天。
 *
 * 这两条都是为了少发几次请求——每多一批就要把整份记忆库重发一遍，
 * 而单独为两三句轮跑一次整理，提炼出来的内容还不一定够一条 recall。
 */
class MemoryUnitSplitTest {

    private fun split(size: Int) = evenChunks((1..size).toList())

    @Test
    fun `a batch at or below the limit stays in one piece`() {
        assertTrue(split(0).isEmpty())
        assertEquals(1, split(1).size)
        assertEquals(1, split(MAX_TURNS_PER_UNIT).size)
        assertEquals(48, split(MAX_TURNS_PER_UNIT).single().size)
    }

    @Test
    fun `a slightly oversized batch is not cut into a big piece and a crumb`() {
        // 34 轮按 32 硬切会得到 32 + 2，第二批只有两句，却要重发整份记忆库
        val batches = split(34)
        assertEquals(1, batches.size)
        assertEquals(34, batches.single().size)
    }

    @Test
    fun `batches are divided evenly instead of greedily filled`() {
        assertEquals(listOf(27, 27), split(54).map { it.size })
        assertEquals(listOf(35, 35), split(70).map { it.size })
        assertEquals(listOf(45, 45), split(90).map { it.size })
        assertEquals(listOf(34, 33, 33), split(100).map { it.size })
    }

    @Test
    fun `no turn is dropped or duplicated by the split`() {
        for (size in listOf(49, 70, 96, 97, 153)) {
            val batches = split(size)
            assertEquals(size, batches.sumOf { it.size })
            assertEquals((1..size).toList(), batches.flatten())
            assertTrue(batches.all { it.size <= MAX_TURNS_PER_UNIT })
        }
    }

    @Test
    fun `a block that stays within one day needs no merging`() {
        val targets = mergeTargets(mapOf("2026-11-01" to 20))

        assertEquals(mapOf("2026-11-01" to "2026-11-01"), targets)
    }

    @Test
    fun `a small tail day joins the largest day of the same block`() {
        // 昨晚留了 3 轮，今天聊了 20 轮：3 轮并进今天，只跑一次整理
        val targets = mergeTargets(mapOf("2026-10-31" to 3, "2026-11-01" to 20))

        assertEquals("2026-11-01", targets.getValue("2026-10-31"))
        assertEquals("2026-11-01", targets.getValue("2026-11-01"))
    }

    @Test
    fun `a day of its own size is never swallowed`() {
        // 10 轮已经够提炼出几条，日期更是不要盖歪
        val targets = mergeTargets(mapOf("2026-10-31" to 10, "2026-11-01" to 20))

        assertEquals("2026-10-31", targets.getValue("2026-10-31"))
    }

    @Test
    fun `a small tail that would overflow the limit is left alone`() {
        // 44 + 5 超过上限，并了照样要切，日期还盖歪了，白并
        val targets = mergeTargets(mapOf("2026-10-31" to 5, "2026-11-01" to 44))

        assertEquals("2026-10-31", targets.getValue("2026-10-31"))
        assertEquals("2026-11-01", targets.getValue("2026-11-01"))
    }

    @Test
    fun `several small tails join until the target is full`() {
        val targets = mergeTargets(mapOf("d1" to 3, "d2" to 4, "d3" to 40))

        // 40 + 3 + 4 = 47，装得下，两个尾巴都并进 d3
        assertEquals("d3", targets.getValue("d1"))
        assertEquals("d3", targets.getValue("d2"))
        assertEquals("d3", targets.getValue("d3"))
    }

    @Test
    fun `a tail that no longer fits stays on its own day`() {
        val targets = mergeTargets(mapOf("d1" to 5, "d2" to 5, "d3" to 40))

        // 40 + 5 = 45 装得下第一堆，再 +5 就到 50，第二堆只能自己留着
        assertEquals("d3", targets.getValue("d1"))
        assertEquals("d2", targets.getValue("d2"))
    }

    @Test
    fun `a tail also joins a day that is already split into several batches`() {
        // 那天本来就要切三批（100 轮），6 轮的尾巴并进去还是三批：不能因为"超过 48"就单开一批
        val targets = mergeTargets(mapOf("d1" to 6, "d2" to 100))

        assertEquals("d2", targets.getValue("d1"))
    }

    @Test
    fun `an empty block has nothing to merge`() {
        assertTrue(mergeTargets(emptyMap<String, Int>()).isEmpty())
    }

    // ---- 这一轮该做哪些块 ----

    private val conversationA = Uuid.parse("00000000-0000-0000-0000-000000000001")
    private val conversationB = Uuid.parse("00000000-0000-0000-0000-000000000002")

    private fun block(path: String, conversationId: Uuid? = conversationA) = MemoryBlock(
        path = path,
        name = path.substringAfterLast('/').removeSuffix(".md"),
        status = MemoryBlock.Status.PENDING,
        conversationId = conversationId?.toString(),
        fromMs = 0L,
        toMs = 1L,
        summary = "",
    )

    @Test
    fun `blocks outside the list are left for the assistant that owns them`() {
        // 关了自动整理的助手，它的块不该被别人的整理顺手消化
        val mine = block("/diary/a.md", conversationA)
        val theirs = block("/diary/b.md", conversationB)

        val selected = listOf(mine, theirs).selectForRun(setOf(conversationA))

        assertEquals(listOf("/diary/a.md"), selected.map { it.path })
    }

    @Test
    fun `a block with no conversation is never picked up`() {
        val orphan = block("/diary/a.md", conversationId = null)

        assertTrue(listOf(orphan).selectForRun(setOf(conversationA)).isEmpty())
    }

    @Test
    fun `one run never takes more than the limit`() {
        val blocks = (1..10).map { block("/diary/$it.md") }

        val selected = blocks.selectForRun(setOf(conversationA), limit = 6)

        assertEquals(6, selected.size)
        assertEquals(6, MAX_BLOCKS_PER_RUN)
    }

    // ---- 块的完成度 ----

    @Test
    fun `a block is stamped only after its last batch`() {
        val progress = BlockProgress(mapOf("/diary/a.md" to 2))

        assertFalse(progress.finish("/diary/a.md"))
        assertTrue(progress.finish("/diary/a.md"))
    }

    @Test
    fun `a block that fits in one batch is stamped right away`() {
        val progress = BlockProgress(mapOf("/diary/a.md" to 1))

        assertTrue(progress.finish("/diary/a.md"))
    }

    @Test
    fun `one block finishing does not stamp another`() {
        val progress = BlockProgress(mapOf("/diary/a.md" to 1, "/diary/b.md" to 2))

        assertTrue(progress.finish("/diary/a.md"))
        assertFalse(progress.finish("/diary/b.md"))
        assertTrue(progress.finish("/diary/b.md"))
    }
}
