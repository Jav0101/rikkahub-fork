package me.rerere.rikkahub.data.repository

import kotlin.uuid.Uuid
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 定时纸条投给哪个窗口。
 *
 * 这里守的是一个具体的坑：主动消息自己也会把对话的更新时间顶上去，
 * 所以"按更新时间"或者"最后一条是不是它自己说的"都不行——
 * 前者会一直选中刚收到消息的那个，后者会在投过之后把那个窗口判成没人看，来回跳。
 */
class ActiveConversationTest {

    private fun conversation(name: String) = ActiveConversation(
        id = Uuid.random(),
        assistantId = Uuid.random(),
    )

    @Test
    fun `选最后说话时间最晚的那个`() {
        val old = conversation("old")
        val recent = conversation("recent")

        // 两个都说过话，recent 更晚
        val picked = pickMostRecentlyActive(listOf(old to 1_000L, recent to 9_000L))

        assertEquals(recent.id, picked?.id)
    }

    @Test
    fun `刚收到主动消息的对话不会因为它更新就被优先`() {
        val justGotProactive = conversation("proactive")
        val talkedEarlier = conversation("talked")

        // 候选顺序按更新时间：proactive 在前；但用户最后说话是在 talked
        val picked = pickMostRecentlyActive(
            listOf(justGotProactive to 1_000L, talkedEarlier to 5_000L)
        )

        assertEquals(talkedEarlier.id, picked?.id)
    }

    @Test
    fun `都没说过话时退回最近更新的那个`() {
        val first = conversation("first")
        val second = conversation("second")

        val picked = pickMostRecentlyActive(listOf(first to null, second to null))

        assertEquals(first.id, picked?.id)
    }

    @Test
    fun `有人说过话就优先于没说过话的`() {
        val silent = conversation("silent")
        val talked = conversation("talked")

        // silent 更新更近（排在前面），但它的历史里一条用户消息都没有
        val picked = pickMostRecentlyActive(listOf(silent to null, talked to 3_000L))

        assertEquals(talked.id, picked?.id)
    }

    @Test
    fun `没有候选时返回 null`() {
        assertNull(pickMostRecentlyActive(emptyList()))
    }
}
