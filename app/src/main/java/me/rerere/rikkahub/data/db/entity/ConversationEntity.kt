package me.rerere.rikkahub.data.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity
data class ConversationEntity(
    @PrimaryKey
    val id: String,
    @ColumnInfo("assistant_id", defaultValue = "0950e2dc-9bd5-4801-afa3-aa887aa36b4e")
    val assistantId: String,
    @ColumnInfo("title")
    val title: String,
    @ColumnInfo("nodes")
    val nodes: String,
    @ColumnInfo("create_at")
    val createAt: Long,
    @ColumnInfo("update_at")
    val updateAt: Long,
    @ColumnInfo("suggestions", defaultValue = "[]")
    val chatSuggestions: String,
    @ColumnInfo("is_pinned", defaultValue = "0")
    val isPinned: Boolean,
    @ColumnInfo("custom_system_prompt", defaultValue = "")
    val customSystemPrompt: String = "",
    @ColumnInfo("mode_injection_ids", defaultValue = "[]")
    val modeInjectionIds: String = "[]",
    @ColumnInfo("lorebook_ids", defaultValue = "[]")
    val lorebookIds: String = "[]",
    @ColumnInfo("workspace_cwd", defaultValue = "")
    val workspaceCwd: String = "",
    @ColumnInfo("folder_id", defaultValue = "")
    val folderId: String = "",
    @ColumnInfo("config", defaultValue = "")
    val config: String = "",
    /**
     * 最后一条用户消息的时刻（epoch millis）。
     *
     * 主动消息和定时纸条靠它挑"这个记忆库里最近在用的窗口"。以前是现扫最近 4 个节点去找，
     * 而主动消息自己每发一条也占一个节点，攒够几条就把用户那句话挤出扫描范围，
     * 于是窗口被判定成"没人说过话"，投递一路往旧对话掉。
     *
     * 0 表示这个会话没有用户消息（或者还没回填），回填见 ConversationRepository。
     */
    @ColumnInfo("last_user_message_at", defaultValue = "0")
    val lastUserMessageAt: Long = 0,
)
