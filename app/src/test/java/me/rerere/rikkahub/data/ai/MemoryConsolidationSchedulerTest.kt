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
import java.time.LocalDate
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

class MemoryConsolidationSchedulerTest {
    private val memoryId = "memory"
    private val chat = Conversation(assistantId = Uuid.random(), messageNodes = emptyList())
    private val otherChat = Conversation(assistantId = Uuid.random(), messageNodes = emptyList())

    private class Call(val memoryId: String, val diaryPaths: Set<String>, val fullReview: Boolean)

    /** 扮演数据库和模型：[pending] 是还没消化的日记，消化成功后删掉 */
    private inner class FakeWorker : MemoryConsolidationWorker {
        val pending = mutableMapOf<String, PendingMemoryDiary>()

        // 不在这里的对话都属于 memoryId
        val conversationMemory = mutableMapOf<Uuid, String>()

        val calls = mutableListOf<Call>()
        var failure: Exception? = null
        var gate: CompletableDeferred<Unit>? = null

        // 查完数据库、结果还没返回时停在这里
        var scanGate: CompletableDeferred<Unit>? = null

        // 一次消化几份日记
        var diariesPerRun = 1

        // 日记消化不掉（比如删失败）：整理完还是待整理
        var stuck = false

        override suspend fun memoryIdOf(conversation: Conversation): String =
            conversationMemory[conversation.id] ?: memoryId

        override suspend fun pendingOf(conversation: Conversation): List<PendingMemoryDiary> {
            val id = memoryIdOf(conversation)
            return pending.values.filter { it.memoryId == id }
        }

        override suspend fun memoryIdsWithDiaries(): List<String> =
            pending.values.map { it.memoryId }.distinct()

        override suspend fun findPending(memoryId: String): List<PendingMemoryDiary> {
            val found = pending.values.filter { it.memoryId == memoryId }.sortedBy { it.date }
            scanGate?.await()
            return found
        }

        override suspend fun consolidate(
            memoryId: String,
            diaryPaths: Set<String>,
            fullReview: Boolean,
        ): MemoryConsolidationRun? {
            calls += Call(memoryId, diaryPaths, fullReview)
            gate?.await()
            failure?.let { throw it }
            val batch = diaryPaths.sorted().take(diariesPerRun)
            if (batch.isEmpty() && !fullReview) return null
            if (!stuck) batch.forEach { pending.remove(it) }
            return MemoryConsolidationRun(
                memoryId = memoryId,
                finishedAt = 0,
                fullReview = fullReview,
                changedPaths = listOf("/profile.md"),
                ingestedDiaries = if (stuck) emptySet() else batch.toSet(),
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
        maxPendingDiaries = 3,
    )

    private fun diary(day: Int, automatic: Boolean = true, memoryId: String = this.memoryId): PendingMemoryDiary {
        val path = "/diary/2026-10-%02d.md".format(day)
        return PendingMemoryDiary(path, memoryId, LocalDate.of(2026, 10, day), automatic = automatic)
            .also { worker.pending[path] = it }
    }

    private fun MemoryConsolidationScheduler.finishTurn(conversation: Conversation, vararg diaries: PendingMemoryDiary) {
        worker.conversationMemory[conversation.id] = diaries.firstOrNull()?.memoryId ?: memoryId
        onTurnFinished(conversation)
    }

    @Test
    fun `a finished turn is consolidated once the chat goes idle`() = runTest {
        val scheduler = scheduler()
        val first = diary(1)

        scheduler.finishTurn(chat, first)
        advanceTimeBy(2.minutes - 1.seconds)
        assertTrue(worker.calls.isEmpty())
        assertEquals(1, scheduler.statusOf(memoryId).first().pendingDiaries)

        advanceTimeBy(2.seconds)

        assertEquals(listOf(setOf(first.path)), worker.calls.map { it.diaryPaths })
        assertFalse(worker.calls.single().fullReview)
        assertEquals(0, scheduler.statusOf(memoryId).first().pendingDiaries)
    }

    @Test
    fun `turns in quick succession are consolidated once, after the chat goes idle`() = runTest {
        val scheduler = scheduler()

        scheduler.finishTurn(chat, diary(1))
        advanceTimeBy(1.minutes)
        scheduler.finishTurn(chat, diary(2))
        advanceTimeBy(2.minutes - 1.seconds)
        assertTrue(worker.calls.isEmpty())
        assertEquals(2, scheduler.statusOf(memoryId).first().pendingDiaries)

        advanceTimeBy(2.seconds)

        assertEquals(1, worker.calls.size)
        // 一次只消化一份，剩下的等下一次空闲
        assertEquals(1, scheduler.statusOf(memoryId).first().pendingDiaries)
    }

    @Test
    fun `reaching the pending limit consolidates without waiting`() = runTest {
        val scheduler = scheduler()

        scheduler.finishTurn(chat, diary(1), diary(2), diary(3))
        runCurrent()

        assertEquals(1, worker.calls.size)
    }

    @Test
    fun `leaving a conversation consolidates without waiting`() = runTest {
        val scheduler = scheduler()

        scheduler.onConversationLeft(otherChat.id)
        scheduler.finishTurn(chat, diary(1))
        runCurrent()
        assertTrue(worker.calls.isEmpty())

        scheduler.onConversationLeft(chat.id)
        runCurrent()

        assertEquals(1, worker.calls.size)
        // 已经整理过，原来的定时器不该再触发一次
        advanceTimeBy(5.minutes)
        assertEquals(1, worker.calls.size)
    }

    @Test
    fun `the process is kept alive for as long as a run lasts`() = runTest {
        val scheduler = scheduler()
        worker.gate = CompletableDeferred()

        scheduler.finishTurn(chat, diary(1), diary(2), diary(3))
        runCurrent()
        assertEquals(1, activeHolds)

        worker.gate!!.complete(Unit)
        runCurrent()
        assertEquals(0, activeHolds)
    }

    @Test
    fun `hiding the app consolidates pending diaries without waiting`() = runTest {
        val scheduler = scheduler()

        scheduler.onAppHidden()
        scheduler.finishTurn(chat, diary(1))
        runCurrent()
        assertTrue(worker.calls.isEmpty())

        scheduler.onAppHidden()
        runCurrent()

        assertEquals(1, worker.calls.size)
        assertEquals(0, activeHolds)
    }

    @Test
    fun `a turn that finishes while the app is hidden keeps the process alive until it is consolidated`() = runTest {
        val scheduler = scheduler()
        appVisible = false
        worker.gate = CompletableDeferred()

        scheduler.finishTurn(chat, diary(1))
        // 还没查出有没有待整理的内容就先占住保活
        assertEquals(1, activeHolds)
        advanceTimeBy(2.minutes - 1.seconds)
        // 和在前台时一样等空闲，等的时候一直占着
        assertTrue(worker.calls.isEmpty())
        assertEquals(1, activeHolds)

        advanceTimeBy(2.seconds)
        assertEquals(1, worker.calls.size)
        assertTrue(activeHolds > 0)

        worker.gate!!.complete(Unit)
        runCurrent()
        assertEquals(0, activeHolds)
    }

    @Test
    fun `turns that finish in quick succession while the app is hidden are consolidated once`() = runTest {
        val scheduler = scheduler()
        appVisible = false

        scheduler.finishTurn(chat, diary(1))
        advanceTimeBy(1.minutes)
        scheduler.finishTurn(chat, diary(2))
        runCurrent()
        // 前一次的保活随被顶掉的定时器放开，中间没有断过
        assertEquals(1, activeHolds)
        advanceTimeBy(2.minutes + 1.seconds)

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
    fun `a failed run is reported, keeps the diary pending and is not retried on its own`() = runTest {
        val scheduler = scheduler()
        worker.failure = IllegalStateException("model unavailable")

        scheduler.finishTurn(chat, diary(1), diary(2), diary(3))
        advanceTimeBy(10.minutes)

        assertEquals(1, worker.calls.size)
        val status = scheduler.statusOf(memoryId).first()
        assertEquals("model unavailable", status.lastRun?.error)
        assertEquals(3, status.pendingDiaries)
        assertFalse(status.running)

        // 切走应用、离开对话也不会再试
        scheduler.onAppHidden()
        scheduler.onConversationLeft(chat.id)
        runCurrent()
        assertEquals(1, worker.calls.size)

        // 下一轮对话结束时连同之前的一起重试
        worker.failure = null
        scheduler.finishTurn(chat, diary(4))
        runCurrent()
        assertEquals(2, worker.calls.size)
        assertNull(scheduler.statusOf(memoryId).first().lastRun?.error)
    }

    @Test
    fun `a failed run stays quiet until a new diary lands`() = runTest {
        val scheduler = scheduler()
        worker.failure = IllegalStateException("model unavailable")

        scheduler.finishTurn(chat, diary(1), diary(2), diary(3))
        advanceTimeBy(10.minutes)
        assertEquals(1, worker.calls.size)

        // 同一批日记又过了一轮对话：不重试，失败的那份继续等着
        worker.failure = null
        scheduler.finishTurn(chat, diary(1), diary(2), diary(3))
        advanceTimeBy(10.minutes)
        assertEquals(1, worker.calls.size)

        // 新日记落盘后才重试
        scheduler.finishTurn(chat, diary(4))
        advanceTimeBy(1.minutes)
        assertEquals(2, worker.calls.size)
    }

    @Test
    fun `a diary that lands during a run is consolidated in a later run`() = runTest {
        val scheduler = scheduler()
        worker.gate = CompletableDeferred()

        scheduler.finishTurn(chat, diary(1), diary(2), diary(3))
        runCurrent()
        assertTrue(scheduler.statusOf(memoryId).first().running)

        diary(4)
        worker.gate!!.complete(Unit)
        runCurrent()
        assertFalse(scheduler.statusOf(memoryId).first().running)
        // 一次只消化一份，刚落盘的这份和剩下的都还在
        assertEquals(3, scheduler.statusOf(memoryId).first().pendingDiaries)

        advanceTimeBy(2.minutes + 1.seconds)

        assertEquals(2, worker.calls.size)
    }

    @Test
    fun `a diary that lands while the store is being rescanned is not lost`() = runTest {
        val scheduler = scheduler()
        worker.scanGate = CompletableDeferred()

        scheduler.finishTurn(chat, diary(1), diary(2), diary(3))
        runCurrent()
        // 整理完了，正在重新查数据库；这时又落盘了一份日记，查询结果里没有它
        assertEquals(1, worker.calls.size)
        diary(4)
        runCurrent()

        worker.scanGate!!.complete(Unit)
        runCurrent()
        assertTrue(scheduler.statusOf(memoryId).first().pendingDiaries > 0)
        advanceTimeBy(2.minutes + 1.seconds)

        assertEquals(2, worker.calls.size)
        assertEquals(2, scheduler.statusOf(memoryId).first().pendingDiaries)
    }

    @Test
    fun `tapping organize again while it is starting does not queue a second review`() = runTest {
        val scheduler = scheduler()
        diary(1)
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
    fun `organizing with no pending diary does not call the model`() = runTest {
        // 没有可消化的日记就什么都不做：唯一那份日记正整段注入上下文，
        // 让模型照着它重写长期文件既浪费又可能写歪（见 MemoryConsolidator.consolidateStore）
        val scheduler = scheduler()

        scheduler.organize(memoryId)
        runCurrent()

        assertEquals(0, worker.calls.size)
        assertFalse(scheduler.statusOf(memoryId).first().running)
    }

    @Test
    fun `pending diaries found at startup are consolidated after the idle delay`() = runTest {
        val scheduler = scheduler()
        diary(1)
        diary(2)

        scheduler.resumePending()
        assertEquals(2, scheduler.statusOf(memoryId).first().pendingDiaries)
        advanceTimeBy(2.minutes + 1.seconds)

        assertEquals(1, worker.calls.size)
    }

    @Test
    fun `startup resumes every memory store that has pending diaries`() = runTest {
        val scheduler = scheduler()
        diary(1)
        diary(2)
        diary(3, memoryId = "other memory")

        scheduler.resumePending()
        assertEquals(2, scheduler.statusOf(memoryId).first().pendingDiaries)
        assertEquals(1, scheduler.statusOf("other memory").first().pendingDiaries)
        advanceTimeBy(2.minutes + 1.seconds)

        assertEquals(setOf(memoryId, "other memory"), worker.calls.map { it.memoryId }.toSet())
    }

    @Test
    fun `diaries of an assistant without auto consolidation wait for a manual run`() = runTest {
        val scheduler = scheduler()

        scheduler.finishTurn(chat, diary(1, automatic = false), diary(2, automatic = false), diary(3, automatic = false))
        runCurrent()
        scheduler.onConversationLeft(chat.id)
        scheduler.onAppHidden()
        advanceTimeBy(10.minutes)
        assertTrue(worker.calls.isEmpty())
        assertEquals(3, scheduler.statusOf(memoryId).first().pendingDiaries)

        scheduler.organize(memoryId)
        runCurrent()

        // 手动整理逐份消化，跑完为止
        assertEquals(3, worker.calls.size)
        assertTrue(worker.calls.single { it.fullReview }.diaryPaths.isNotEmpty())
    }

    @Test
    fun `startup does not schedule stores whose pending diaries are all manual`() = runTest {
        val scheduler = scheduler()
        diary(1, automatic = false)
        diary(2, automatic = false)

        scheduler.resumePending()
        advanceTimeBy(10.minutes)

        assertEquals(2, scheduler.statusOf(memoryId).first().pendingDiaries)
        assertTrue(worker.calls.isEmpty())
    }

    @Test
    fun `organizing keeps going until every pending diary is consolidated`() = runTest {
        val scheduler = scheduler()
        diary(1, automatic = false)
        diary(2, automatic = false)
        diary(3, automatic = false)

        scheduler.organize(memoryId)
        runCurrent()

        assertEquals(3, worker.calls.size)
        // 只有第一份顺带清理整个记忆库
        assertEquals(listOf(true, false, false), worker.calls.map { it.fullReview })
        val status = scheduler.statusOf(memoryId).first()
        assertEquals(0, status.pendingDiaries)
        assertFalse(status.running)
        // 之后也不会再自动整理
        advanceTimeBy(10.minutes)
        assertEquals(3, worker.calls.size)
    }

    @Test
    fun `organizing stops once a diary makes no progress`() = runTest {
        val scheduler = scheduler()
        diary(1, automatic = false)
        diary(2, automatic = false)
        worker.stuck = true

        scheduler.organize(memoryId)
        runCurrent()

        assertEquals(1, worker.calls.size)
        assertFalse(scheduler.statusOf(memoryId).first().running)
    }

    @Test
    fun `a failed batch stops organizing`() = runTest {
        val scheduler = scheduler()
        diary(1, automatic = false)
        diary(2, automatic = false)
        worker.failure = IllegalStateException("model unavailable")

        scheduler.organize(memoryId)
        runCurrent()

        assertEquals(1, worker.calls.size)
        assertEquals("model unavailable", scheduler.statusOf(memoryId).first().lastRun?.error)
    }
}
