package me.rerere.rikkahub.data.event

import me.rerere.ai.ui.UIMessage
import kotlin.uuid.Uuid

sealed class AppEvent {
    data class Speak(val text: String) : AppEvent()
    data object OpenUsageAccessSettings : AppEvent()

    /** 聊天生成过程中的流式更新，由 ChatNotificationManager 消费用于 Live Update 通知。 */
    data class ChatGenerationUpdate(
        val conversationId: Uuid,
        val lastMessage: UIMessage,
        val senderName: String,
    ) : AppEvent()

    /**
     * 聊天生成结束（完成、失败或取消）。
     * [contentPreview] 为 null 时仅取消 Live Update 通知，不发送完成通知。
     */
    data class ChatGenerationEnded(
        val conversationId: Uuid,
        val senderName: String,
        val contentPreview: String?,
    ) : AppEvent()

    /**
     * 用户刚发出一条消息，[assistantId] 是这个对话所属的助手。
     *
     * 主动消息的间隔从「上一次触发」算起，用户插一句话不会让它顺延，于是常出现刚聊完不久
     * 又被问一句。调度器收到这条事件就把待定的那次推到重新抽的间隔之后。
     */
    data class UserMessageSent(val assistantId: Uuid) : AppEvent()
}
