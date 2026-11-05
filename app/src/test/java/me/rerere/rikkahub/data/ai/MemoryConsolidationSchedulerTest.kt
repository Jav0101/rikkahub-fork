package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import me.rerere.rikkahub.data.model.Conversation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

class MemoryConsolidationSchedulerTest {
    private val memoryId = "memory"
    private val chat = Conversation(assistantId = Uuid.random(), messageNodes = emptyList())
    private val otherChat = Conversation(assistantId = Uuid.random(), messageNodes = emptyList())

    private class Call(val conversationIds: Set<Uuid>, val fullReview: Boolean)

    /** 扮演数据库和模型：[pending] 是还没整理的轮数、[blocks] 是还没整理的块数，整理成功后清掉 */
    private inner class FakeWorker : MemoryConsolidationWorker {
        val pending = mutableMapOf<Uuid, Int>()
        val blocks = mutableMapOf<Uuid, Int>()

        // 不在这里的对话都属于 memoryId
        val memoryIdOf = mutableMapOf<Uuid, String>()

        // 助手关了自动整理的对话
        val manual = mutableSetOf<Uuid>()
        val calls = mutableListOf<Call>()
        var failure: Exception? = null
        var gate: CompletableDeferred<Unit>? = null

        // 查完数据库、结果还没返回时停在这里
        var scanGate: CompletableDeferred<Unit>? = null

        // 一次最多整理这么多个对话，模拟长度预算
        var perRun = Int.MAX_VALUE

        // 每个对话一次最多整理这么多轮，模拟每个对话的轮数上限
        var turnsPerRun = Int.MAX_VALUE

        // 进度写不进去：整理完对话还是待整理
        var stuck = false

        private fun item(id: Uuid, turns: Int) =
            PendingMemoryConversation(
                id,
                memoryIdOf[id] ?: memoryId,
                turns,
                blocks = blocks[id] ?: 1,
                automatic = id !in manual,
            )

        override suspend fun pendingOf(conversation: Conversation) =
            pending[conversation.id]?.let { item(conversation.id, it) }

        override suspend fun memoryIdsWithUpdates() =
            pending.map { (id, turns) -> item(id, turns).memoryId }.distinct()

        override suspend fun findPending(memoryId: String): List<PendingMemoryConversation> {
            val found = pending.map { (id, turns) -> item(id, turns) }.filter { it.memoryId == memoryId }
            scanGate?.await()
            return found
        }

        override suspend fun markConsolidated(conversation: Conversation) {
            pending.remove(conversation.id)
            blocks.remove(conversation.id)
        }

        override suspend fun consolidate(
            memoryId: String,
            conversationIds: Set<Uuid>,
            fullReview: Boolean,
        ): MemoryConsolidationRun? {
            calls += Call(conversationIds, fullReview)
            gate?.await()
            failure?.let { throw it }
            val batch = conversationIds.take(perRun)
            if (batch.isEmpty() && !fullReview) return null
            if (!stuck) {
                batch.forEach { id ->
                    val left = pending.getValue(id) - turnsPerRun
                    if (left > 0) pending[id] = left else pending.remove(id)
                    if (left > 0) blocks[id] = 1 else blocks.remove(id)
                }
            }
            return MemoryConsolidationRun(
                memoryId = memoryId,
                finishedAt = 0,
                fullReview = fullReview,
                changedPaths = listOf("/profile.md"),
                advancedConversations = if (stuck) emptySet() else batch.toSet(),
            )
        }
    }

    private val worker = FakeWorker()
    private var appVisible = true
    private var activeHolds = 0
    private var totalHolds = 0

    private fun TestScope.scheduler() = MemoryConsolidationScheduler(
        scope = backgroundScope,
        worker = worker,
        keepAlive = {
            activeHolds++
            totalHolds++
            AutoCloseable { activeHolds-- }
        },
        isAppVisible = { appVisible },
        idleDelay = 2.minutes,
        minPendingBlocks = 2,
    )

    private fun MemoryConsolidationScheduler.finishTurn(
        conversation: Conversation,
        pendingTurns: Int,
        pendingBlocks: Int = 1,
    ) {
        worker.pending[conversation.id] = pendingTurns
        worker.blocks[conversation.id] = pendingBlocks
        onTurnFinished(conversation)
    }

    @Test
    fun `a single pending block waits for a second one`() = runTest {
        val scheduler = scheduler()

        scheduler.finishTurn(chat, pendingTurns = 1)
        advanceTimeBy(30.minutes)
        assertTrue(worker.calls.isEmpty())
        val waiting = scheduler.statusOf(memoryId).first()
        assertEquals(1, waiting.pendingBlocks)
        assertEquals(1, waiting.pendingTurns)

        // 第二块落地才整理：两块一起消化，整份记忆库只重发一次
        scheduler.finishTurn(chat, pendingTurns = 4, pendingBlocks = 2)
        runCurrent()

        assertEquals(listOf(setOf(chat.id)), worker.calls.map { it.conversationIds })
        assertFalse(worker.calls.single().fullReview)
        assertEquals(0, scheduler.statusOf(memoryId).first().pendingBlocks)
        assertEquals(0, scheduler.statusOf(memoryId).first().pendingTurns)
    }

    @Test
    fun `enough pending blocks consolidate without waiting`() = runTest {
        val scheduler = scheduler()

        scheduler.finishTurn(chat, pendingTurns = 3, pendingBlocks = 2)
        runCurrent()

        assertEquals(1, worker.calls.size)
    }

    @Test
    fun `turning auto-organize on checks the database right away`() = runTest {
        val scheduler = scheduler()
        // 之前一直关着，块在数据库里等着
        worker.pending[chat.id] = 9
        worker.blocks[chat.id] = 2

        // 打开开关立刻查一次，够门槛就开始，不用等下一轮对话或切后台
        scheduler.checkNow(memoryId)
        runCurrent()

        assertEquals(listOf(setOf(chat.id)), worker.calls.map { it.conversationIds })
    }

    @Test
    fun `turning auto-organize on still waits when only one block is pending`() = runTest {
        val scheduler = scheduler()
        worker.pending[chat.id] = 5
        worker.blocks[chat.id] = 1

        scheduler.checkNow(memoryId)
        runCurrent()

        assertTrue(worker.calls.isEmpty())
    }

    @Test
    fun `leaving a conversation does not consolidate a single block`() = runTest {
        val scheduler = scheduler()

        scheduler.finishTurn(chat, pendingTurns = 1)
        runCurrent()
        scheduler.onConversationLeft(chat.id)
        runCurrent()

        assertTrue(worker.calls.isEmpty())
    }

    @Test
    fun `the process is kept alive for as long as a run lasts`() = runTest {
        val scheduler = scheduler()
        worker.gate = CompletableDeferred()

        scheduler.finishTurn(chat, pendingTurns = 3, pendingBlocks = 2)
        runCurrent()
        assertEquals(1, activeHolds)

        worker.gate!!.complete(Unit)
        runCurrent()
        assertEquals(0, activeHolds)
    }

    @Test
    fun `hiding the app does not consolidate a single block`() = runTest {
        val scheduler = scheduler()

        scheduler.finishTurn(chat, pendingTurns = 1)
        runCurrent()
        scheduler.onAppHidden()
        runCurrent()

        assertTrue(worker.calls.isEmpty())
        assertEquals(0, activeHolds)
    }

    @Test
    fun `a single block that finishes while the app is hidden releases the process at once`() = runTest {
        val scheduler = scheduler()
        appVisible = false

        scheduler.finishTurn(chat, pendingTurns = 1)
        runCurrent()

        // 不够整理，没理由占着保活等下去
        assertTrue(worker.calls.isEmpty())
        assertEquals(1, totalHolds)
        assertEquals(0, activeHolds)
    }

    @Test
    fun `a second block that lands while the app is hidden keeps the process alive until it is consolidated`() = runTest {
        val scheduler = scheduler()
        appVisible = false
        worker.gate = CompletableDeferred()

        scheduler.finishTurn(chat, pendingTurns = 1)
        runCurrent()
        assertEquals(0, activeHolds)

        scheduler.finishTurn(chat, pendingTurns = 3, pendingBlocks = 2)
        runCurrent()
        assertEquals(1, worker.calls.size)
        assertTrue(activeHolds > 0)

        worker.gate!!.complete(Unit)
        runCurrent()
        assertEquals(0, activeHolds)
    }

    @Test
    fun `enough pending blocks while the app is hidden consolidate without waiting`() = runTest {
        val scheduler = scheduler()
        appVisible = false

        scheduler.finishTurn(chat, pendingTurns = 3, pendingBlocks = 2)
        runCurrent()

        assertEquals(1, worker.calls.size)
        assertEquals(0, activeHolds)
    }

    @Test
    fun `nothing is held once a hidden turn turns out to have nothing new`() = runTest {
        val scheduler = scheduler()
        appVisible = false

        scheduler.onTurnFinished(chat)
        runCurrent()

        assertTrue(worker.calls.isEmpty())
        assertEquals(1, totalHolds)
        assertEquals(0, activeHolds)
    }

    @Test
    fun `one run covers every pending conversation of the store`() = runTest {
        val scheduler = scheduler()

        // 两个对话各一块，凑够门槛，一起整理
        scheduler.finishTurn(chat, pendingTurns = 1)
        scheduler.finishTurn(otherChat, pendingTurns = 1)
        runCurrent()

        assertEquals(listOf(setOf(chat.id, otherChat.id)), worker.calls.map { it.conversationIds })
    }

    @Test
    fun `a failed run is reported, keeps the blocks pending and is not retried on its own`() = runTest {
        val scheduler = scheduler()
        worker.failure = IllegalStateException("model unavailable")

        scheduler.finishTurn(chat, pendingTurns = 3, pendingBlocks = 2)
        runCurrent()

        assertEquals(1, worker.calls.size)
        val status = scheduler.statusOf(memoryId).first()
        assertEquals("model unavailable", status.lastRun?.error)
        assertEquals(2, status.pendingBlocks)
        assertEquals(3, status.pendingTurns)
        assertFalse(status.running)

        // 切走应用、离开对话也不会再试
        scheduler.onAppHidden()
        scheduler.onConversationLeft(chat.id)
        runCurrent()
        assertEquals(1, worker.calls.size)

        // 又聊了几轮也不重试：内容没变，失败了就是失败了，等用户手动来
        worker.failure = null
        scheduler.finishTurn(chat, pendingTurns = 4, pendingBlocks = 2)
        runCurrent()
        assertEquals(1, worker.calls.size)

        // 压缩出了新块才算内容变了，这时允许自动重试
        worker.blocks[chat.id] = 3
        scheduler.onBlockCreated(chat)
        runCurrent()
        assertEquals(2, worker.calls.size)
        assertNull(scheduler.statusOf(memoryId).first().lastRun?.error)
    }

    @Test
    fun `blocks that land during a run are consolidated in a later run`() = runTest {
        val scheduler = scheduler()
        worker.gate = CompletableDeferred()

        scheduler.finishTurn(chat, pendingTurns = 3, pendingBlocks = 2)
        runCurrent()
        assertTrue(scheduler.statusOf(memoryId).first().running)

        // 整理期间另一个对话攒够了两块
        worker.pending[otherChat.id] = 2
        worker.blocks[otherChat.id] = 2
        worker.gate!!.complete(Unit)
        runCurrent()
        assertFalse(scheduler.statusOf(memoryId).first().running)
        assertEquals(2, scheduler.statusOf(memoryId).first().pendingTurns)

        advanceTimeBy(2.minutes + 1.seconds)

        assertEquals(listOf(setOf(chat.id), setOf(otherChat.id)), worker.calls.map { it.conversationIds })
    }

    @Test
    fun `a turn that finishes while the store is being rescanned is not lost`() = runTest {
        val scheduler = scheduler()
        worker.scanGate = CompletableDeferred()

        scheduler.finishTurn(chat, pendingTurns = 3, pendingBlocks = 2)
        runCurrent()
        // 整理完了，正在重新查数据库；这时另一个对话的一轮结束了，查询结果里没有它
        assertEquals(1, worker.calls.size)
        scheduler.finishTurn(otherChat, pendingTurns = 1)
        runCurrent()

        worker.scanGate!!.complete(Unit)
        runCurrent()
        // 没跟着这一批被整理，但也没丢：还在待整理里，等它自己的块够门槛再处理
        assertEquals(1, scheduler.statusOf(memoryId).first().pendingTurns)
    }

    @Test
    fun `tapping organize again while it is starting does not queue a second review`() = runTest {
        val scheduler = scheduler()
        worker.scanGate = CompletableDeferred()

        scheduler.organize(memoryId)
        runCurrent()
        assertTrue(scheduler.statusOf(memoryId).first().running)
        scheduler.organize(memoryId)

        worker.scanGate!!.complete(Unit)
        runCurrent()

        assertEquals(1, worker.calls.size)
        assertFalse(scheduler.statusOf(memoryId).first().running)
    }

    @Test
    fun `organizing the store reviews it even when no conversation is pending`() = runTest {
        val scheduler = scheduler()

        scheduler.organize(memoryId)
        runCurrent()

        assertEquals(1, worker.calls.size)
        assertTrue(worker.calls.single().fullReview)
        assertTrue(worker.calls.single().conversationIds.isEmpty())
    }

    @Test
    fun `a single block found at startup stays pending`() = runTest {
        val scheduler = scheduler()
        worker.pending[chat.id] = 2

        scheduler.resumePending()
        assertEquals(2, scheduler.statusOf(memoryId).first().pendingTurns)
        advanceTimeBy(30.minutes)

        assertTrue(worker.calls.isEmpty())
    }

    @Test
    fun `pending blocks found at startup are consolidated after the idle delay`() = runTest {
        val scheduler = scheduler()
        worker.pending[chat.id] = 2
        worker.blocks[chat.id] = 2

        scheduler.resumePending()
        assertEquals(2, scheduler.statusOf(memoryId).first().pendingBlocks)
        advanceTimeBy(2.minutes + 1.seconds)

        assertEquals(listOf(setOf(chat.id)), worker.calls.map { it.conversationIds })
    }

    @Test
    fun `startup resumes every memory store that has pending blocks`() = runTest {
        val scheduler = scheduler()
        worker.pending[chat.id] = 2
        worker.blocks[chat.id] = 2
        worker.pending[otherChat.id] = 1
        worker.blocks[otherChat.id] = 2
        worker.memoryIdOf[otherChat.id] = "other memory"

        scheduler.resumePending()
        assertEquals(2, scheduler.statusOf(memoryId).first().pendingTurns)
        assertEquals(1, scheduler.statusOf("other memory").first().pendingTurns)
        advanceTimeBy(2.minutes + 1.seconds)

        assertEquals(setOf(setOf(chat.id), setOf(otherChat.id)), worker.calls.map { it.conversationIds }.toSet())
    }

    @Test
    fun `turns of an assistant without auto consolidation wait for a manual run`() = runTest {
        val scheduler = scheduler()
        worker.manual += chat.id

        scheduler.finishTurn(chat, pendingTurns = 3)
        runCurrent()
        scheduler.onConversationLeft(chat.id)
        scheduler.onAppHidden()
        advanceTimeBy(10.minutes)
        assertTrue(worker.calls.isEmpty())
        assertEquals(3, scheduler.statusOf(memoryId).first().pendingTurns)

        scheduler.organize(memoryId)
        runCurrent()

        assertEquals(listOf(setOf(chat.id)), worker.calls.map { it.conversationIds })
        assertTrue(worker.calls.single().fullReview)
    }

    @Test
    fun `an automatic run of a shared store leaves out conversations without auto consolidation`() = runTest {
        val scheduler = scheduler()
        worker.manual += otherChat.id

        scheduler.finishTurn(otherChat, pendingTurns = 1)
        scheduler.finishTurn(chat, pendingTurns = 3, pendingBlocks = 2)
        runCurrent()

        assertEquals(listOf(setOf(chat.id)), worker.calls.map { it.conversationIds })
        assertEquals(1, scheduler.statusOf(memoryId).first().pendingTurns)
        // 整理完重新查数据库时找到的也只是它，不会再排一次自动整理
        advanceTimeBy(10.minutes)
        assertEquals(1, worker.calls.size)
    }

    @Test
    fun `the threshold counts blocks across conversations of the same store`() = runTest {
        val scheduler = scheduler()

        // 两个对话各一块：单独看都不够门槛，合起来就该整理
        scheduler.finishTurn(chat, pendingTurns = 2)
        runCurrent()
        assertTrue(worker.calls.isEmpty())

        scheduler.finishTurn(otherChat, pendingTurns = 2)
        runCurrent()

        assertEquals(1, worker.calls.size)
        assertEquals(setOf(chat.id, otherChat.id), worker.calls.single().conversationIds)
    }

    @Test
    fun `startup does not schedule stores whose pending conversations are all manual`() = runTest {
        val scheduler = scheduler()
        worker.pending[chat.id] = 2
        worker.manual += chat.id

        scheduler.resumePending()
        advanceTimeBy(10.minutes)

        assertEquals(2, scheduler.statusOf(memoryId).first().pendingTurns)
        assertTrue(worker.calls.isEmpty())
    }

    @Test
    fun `organizing keeps going until every pending conversation is consolidated`() = runTest {
        val scheduler = scheduler()
        val third = Conversation(assistantId = Uuid.random(), messageNodes = emptyList())
        listOf(chat, otherChat, third).forEach {
            worker.pending[it.id] = 1
            worker.manual += it.id
        }
        worker.perRun = 1

        scheduler.organize(memoryId)
        runCurrent()

        assertEquals(3, worker.calls.size)
        // 只有第一批顺带清理整个记忆库
        assertEquals(listOf(true, false, false), worker.calls.map { it.fullReview })
        val status = scheduler.statusOf(memoryId).first()
        assertEquals(0, status.pendingTurns)
        assertFalse(status.running)
        // 之后也不会再自动整理
        advanceTimeBy(10.minutes)
        assertEquals(3, worker.calls.size)
    }

    @Test
    fun `organizing a long backlog keeps going for as long as it makes progress`() = runTest {
        val scheduler = scheduler()
        worker.pending[chat.id] = 241
        worker.manual += chat.id
        worker.turnsPerRun = 12

        scheduler.organize(memoryId)
        runCurrent()

        assertEquals(21, worker.calls.size)
        assertEquals(0, scheduler.statusOf(memoryId).first().pendingTurns)
    }

    @Test
    fun `organizing stops once a batch makes no progress`() = runTest {
        val scheduler = scheduler()
        worker.pending[chat.id] = 1
        worker.pending[otherChat.id] = 1
        worker.manual += chat.id
        worker.stuck = true

        scheduler.organize(memoryId)
        runCurrent()

        assertEquals(1, worker.calls.size)
        assertFalse(scheduler.statusOf(memoryId).first().running)
    }

    @Test
    fun `a failed batch stops organizing`() = runTest {
        val scheduler = scheduler()
        worker.pending[chat.id] = 1
        worker.pending[otherChat.id] = 1
        worker.perRun = 1
        worker.failure = IllegalStateException("model unavailable")

        scheduler.organize(memoryId)
        runCurrent()

        assertEquals(1, worker.calls.size)
        assertEquals("model unavailable", scheduler.statusOf(memoryId).first().lastRun?.error)
    }

    @Test
    fun `块被删掉后，待整理的计数跟着归零`() = runTest {
        val scheduler = scheduler()

        scheduler.finishTurn(chat, pendingTurns = 3, pendingBlocks = 1)
        runCurrent()
        assertEquals(1, scheduler.statusOf(memoryId).first().pendingBlocks)

        // 用户手动把块文件删了：下一次查询就找不到待整理的东西
        worker.pending.remove(chat.id)
        worker.blocks.remove(chat.id)
        scheduler.onTurnFinished(chat)
        runCurrent()

        assertEquals(0, scheduler.statusOf(memoryId).first().pendingBlocks)
        assertEquals(0, scheduler.statusOf(memoryId).first().pendingTurns)
    }

    @Test
    fun `merged runs add up the turns and batches they covered`() {
        // 手动整理会连跑好几批，每一批各自的轮数和批次数要累加，界面才看得出总共做了多少
        val first = MemoryConsolidationRun(memoryId, 1_000, fullReview = false, turns = 35, batches = 1)
        val second = MemoryConsolidationRun(memoryId, 2_000, fullReview = false, turns = 35, batches = 1)

        val merged = first + second

        assertEquals(70, merged.turns)
        assertEquals(2, merged.batches)
    }
}
