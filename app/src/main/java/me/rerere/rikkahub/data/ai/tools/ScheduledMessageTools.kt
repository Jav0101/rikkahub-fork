package me.rerere.rikkahub.data.ai.tools

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.uuid.Uuid
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.MAX_SCHEDULED_MESSAGES_PER_MEMORY
import me.rerere.rikkahub.data.ai.ScheduledDay
import me.rerere.rikkahub.data.ai.ScheduledMessage
import me.rerere.rikkahub.data.ai.ScheduledMessageScheduler
import me.rerere.rikkahub.data.ai.ScheduledMessageStore
import me.rerere.rikkahub.data.ai.ScheduledTime
import me.rerere.rikkahub.data.ai.resolveScheduledTime
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.repository.memoryId

private val STAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("M月d日 HH:mm")

/** 纸条正文与前因的长度上限：再长就不是纸条了，而是一篇日记 */
private const val MAX_NOTE_CHARS = 300
private const val MAX_CONTEXT_CHARS = 500

/**
 * 「定时纸条」的三个工具：安排、查看、取消。
 *
 * 只在这个助手打开开关时才创建——关掉之后工具定义和下面这段说明都不进请求，
 * 既不占 token，也不会让模型惦记着一个它没有的能力。
 *
 * 投递不在这里做：到点由系统任务唤醒，走主动消息那条管线，
 * 所以这里的 execute 只负责落盘和排期，一句话都不说。
 */
fun createScheduledMessageTools(
    store: ScheduledMessageStore,
    scheduler: ScheduledMessageScheduler,
    assistant: Assistant,
    conversationId: Uuid,
): List<Tool> = listOf(
    scheduleTool(store, scheduler, assistant, conversationId),
    listTool(store, assistant),
    cancelTool(store, scheduler, assistant),
)

private fun scheduleTool(
    store: ScheduledMessageStore,
    scheduler: ScheduledMessageScheduler,
    assistant: Assistant,
    conversationId: Uuid,
) = Tool(
    name = "schedule_message",
    description = """
        Arrange to speak up at a specific moment later, without being prompted.
        Useful when the user asks to be reminded or greeted at a certain time, or when
        something you are waiting for will only be knowable later (a result, a deadline).
        Pick `day` + `time` in local clock, or `in_minutes` for a relative offset.
        You never compute dates yourself: choose today/tomorrow/the day after, and the app
        resolves the actual date. Calling `list_scheduled_messages` first helps avoid
        scheduling the same thing twice.
    """.trimIndent(),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("day", buildJsonObject {
                    put("type", "string")
                    put("enum", buildJsonArray {
                        add("today")
                        add("tomorrow")
                        add("after_tomorrow")
                    })
                    put("description", "Which day to speak up (local). Ignored when in_minutes is given.")
                })
                put("time", buildJsonObject {
                    put("type", "string")
                    put("description", "Local clock time, 24-hour, like 07:00 or 21:30.")
                })
                put("in_minutes", buildJsonObject {
                    put("type", "integer")
                    put("description", "Alternative to day+time: minutes from now. Use for 'in an hour' style requests.")
                })
                put("note", buildJsonObject {
                    put("type", "string")
                    put("description", "What to say when the time comes, and in what tone. Written for your future self, who will not see this conversation.")
                })
                put("context", buildJsonObject {
                    put("type", "string")
                    put("description", "Why this moment matters: what happened, what was promised, what to follow up on.")
                })
            },
            required = listOf("note", "context"),
        )
    },
    systemPrompt = { _, _ ->
        """
        <scheduled_message>
        你可以给自己定一个时刻，到点再开口，不用等人来问。

        适合排一条的时候比想象中多：对方说「明早叫我」「过一会儿提醒我」，或者你们聊到一件还没有结果的事、一个说好的时间点。这种时候与其口头答应，不如真的排上——排了才算数。

        - schedule_message：安排一条。时间选「哪天」加「几点」，或者填多少分钟后就行；具体日期由程序换算，不用你自己推。
        - list_scheduled_messages：排之前可以先看一眼已经排了什么，免得同一件事排两次。
        - cancel_scheduled_message：对方改主意，或者你发现排错了，撤掉就好。

        纸条是写给未来的自己的：到点你看不到这段对话，手上只有纸条本身。所以 note 要写清楚那时候想说什么、用什么口气，context 要写清楚当时发生了什么、为什么挑这个时刻。一两句话说清就够，不用写成日记。
        </scheduled_message>
        """.trimIndent()
    },
    execute = {
        val args = it.jsonObject
        val note = args["note"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val context = args["context"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (note.isEmpty()) return@Tool listOf(UIMessagePart.Text("note is required"))
        if (context.isEmpty()) return@Tool listOf(UIMessagePart.Text("context is required"))

        val pending = store.ofMemory(assistant.memoryId)
        if (pending.size >= MAX_SCHEDULED_MESSAGES_PER_MEMORY) {
            return@Tool listOf(
                UIMessagePart.Text(
                    "Too many scheduled messages (${pending.size}). Cancel one with " +
                        "cancel_scheduled_message before adding another."
                )
            )
        }

        val zone = ZoneId.systemDefault()
        val resolved = resolveScheduledTime(
            now = java.time.ZonedDateTime.now(zone),
            day = ScheduledDay.parse(args["day"]?.jsonPrimitive?.contentOrNull),
            time = args["time"]?.jsonPrimitive?.contentOrNull,
            inMinutes = args["in_minutes"]?.jsonPrimitive?.intOrNull,
        )
        val due = when (resolved) {
            is ScheduledTime.Invalid -> return@Tool listOf(
                UIMessagePart.Text("Cannot schedule: ${resolved.reason}")
            )

            is ScheduledTime.Ok -> resolved
        }

        val message = ScheduledMessage(
            id = Uuid.random().toString(),
            assistantId = assistant.id.toString(),
            memoryId = assistant.memoryId,
            conversationId = conversationId.toString(),
            dueAtMs = due.dueAtMs,
            note = note.take(MAX_NOTE_CHARS),
            context = context.take(MAX_CONTEXT_CHARS),
            createdAtMs = System.currentTimeMillis(),
        )
        store.upsert(message)
        scheduler.enqueue(message)

        val whenText = Instant.ofEpochMilli(due.dueAtMs).atZone(zone).format(STAMP)
        val shifted = if (due.adjusted) "（那个时间已经过了，顺延到最近的这一次）" else ""
        listOf(UIMessagePart.Text("已安排：$whenText$shifted"))
    }
)

private fun listTool(store: ScheduledMessageStore, assistant: Assistant) = Tool(
    name = "list_scheduled_messages",
    description = "List the messages you have already scheduled but not yet delivered, " +
        "with their ids and due times.",
    parameters = { InputSchema.Obj(properties = buildJsonObject { }) },
    execute = {
        val zone = ZoneId.systemDefault()
        val pending = store.ofMemory(assistant.memoryId)
        if (pending.isEmpty()) {
            return@Tool listOf(UIMessagePart.Text("No scheduled messages."))
        }
        val payload = buildJsonArray {
            pending.forEach { message ->
                add(buildJsonObject {
                    put("id", message.id)
                    put(
                        "due_at",
                        Instant.ofEpochMilli(message.dueAtMs).atZone(zone).format(STAMP),
                    )
                    put("note", message.note)
                    if (message.context.isNotBlank()) put("context", message.context)
                })
            }
        }
        listOf(UIMessagePart.Text(payload.toString()))
    }
)

private fun cancelTool(
    store: ScheduledMessageStore,
    scheduler: ScheduledMessageScheduler,
    assistant: Assistant,
) = Tool(
    name = "cancel_scheduled_message",
    description = "Cancel a scheduled message by id, or pass all=true to clear every pending one.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("id", buildJsonObject {
                    put("type", "string")
                    put("description", "Id returned by list_scheduled_messages.")
                })
                put("all", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Cancel every pending scheduled message.")
                })
            }
        )
    },
    execute = {
        val args = it.jsonObject
        val pending = store.ofMemory(assistant.memoryId)
        if (args["all"]?.jsonPrimitive?.contentOrNull?.toBoolean() == true) {
            pending.forEach {
                scheduler.cancel(it.id)
                store.remove(it.id)
            }
            return@Tool listOf(UIMessagePart.Text("已取消全部 ${pending.size} 条。"))
        }
        val id = args["id"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val target = pending.firstOrNull { it.id == id }
            ?: return@Tool listOf(
                UIMessagePart.Text("No such scheduled message. Call list_scheduled_messages for ids.")
            )
        scheduler.cancel(target.id)
        store.remove(target.id)
        val whenText = Instant.ofEpochMilli(target.dueAtMs)
            .atZone(ZoneId.systemDefault())
            .format(STAMP)
        listOf(UIMessagePart.Text("已取消：$whenText 那条。"))
    }
)
