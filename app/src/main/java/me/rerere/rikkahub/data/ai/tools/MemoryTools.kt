package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.MemoryRecall
import me.rerere.rikkahub.data.ai.RECALL_PATH
import me.rerere.rikkahub.data.model.MemoryFile
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.MemoryWriteResult
import java.time.Instant
import java.time.LocalDate

object MemoryToolNames {
    const val READ = "memory_read"
    const val WRITE = "memory_write"
    const val STR_REPLACE = "memory_str_replace"
    const val APPEND = "memory_append"
    const val DELETE = "memory_delete"
    const val LIST = "memory_list"

    /** 会改动记忆库的工具 */
    val WRITES = setOf(WRITE, STR_REPLACE, APPEND, DELETE)
}

private const val MAX_READ_PATHS = 20

private const val IF_VERSION_DESCRIPTION =
    "The version returned by the most recent read or write of this file"

/**
 * 主对话里给写工具加上的限定句，见 [buildMemoryTools] 的 writeHint。
 *
 * 后台整理不能带这句——那边的任务本来就是主动写记忆。主对话的默认节奏是"对话期间不写，
 * 停下来后由后台整理"，但总有模型无视 system prompt 里的软约束自己动手，所以这句挂在工具描述上：
 * 模型对工具参数的注意力比隔着几千字 system prompt 高得多。
 */
const val MEMORY_CHAT_WRITE_HINT =
    " Only use this when the user explicitly asked to remember, save, update or forget something."

/**
 * 记忆库的读写工具，[assistantId] 决定操作哪个记忆库（助手自己的或全局的）。
 *
 * 何时读、何时写由 system prompt 里的记忆片段约束，这里只描述每个工具本身。
 *
 * [onRecallWrite] 在写工具成功改动了 /recall.md 之后调用：主对话用它补向量索引。
 *
 * [writeHint] 会附加到写工具的 description 上。主对话传 [MEMORY_CHAT_WRITE_HINT]，后台整理不传
 * （那边的工作就是主动写记忆）。模型对工具描述的敏感度高于 system prompt，"别乱写"这句话
 * 挂在工具上比写在提示词里管用。
 *
 * [allowRecallWrite] 为 false 时写 /recall.md 直接报错：主对话只维护 profile/preferences/topics，
 * 召回库由后台整理独占，免得聊天模型随手往里塞东西。
 *
 * [recallStampDate] 是给 /recall.md 的行首日期盖章用的日期。后台整理按"这一天的日记的日期"传，
 * 不让模型自己写日期。
 *
 * [recallBlockName] 是产出这批条目的压缩块名，会挂在每行末尾。主对话不写 recall，所以不传。
 */
fun buildMemoryTools(
    repository: MemoryRepository,
    assistantId: String,
    onRecallWrite: suspend () -> Unit = {},
    writeHint: String = "",
    allowRecallWrite: Boolean = true,
    recallStampDate: LocalDate = LocalDate.now(),
    recallBlockName: String? = null,
): List<Tool> = listOf(
    Tool(
        name = MemoryToolNames.READ,
        description = "Read one or more memory files. Returns each file's content and version.",
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("path", buildJsonObject {
                        put("type", "array")
                        put("items", buildJsonObject { put("type", "string") })
                        put("maxItems", MAX_READ_PATHS)
                        put("description", "Paths of the files to read, e.g. [\"/topics/food.md\"]")
                    })
                },
                required = listOf("path")
            )
        },
        execute = toolBody@{ args ->
            // 有些模型只读一个文件时会直接传字符串
            val paths = when (val path = args.jsonObject["path"]) {
                is JsonArray -> path.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                is JsonPrimitive -> listOfNotNull(path.contentOrNull)
                else -> emptyList()
            }.take(MAX_READ_PATHS)
            if (paths.isEmpty()) error("path is required")

            val files = paths.associateWith { path ->
                // 日记由压缩写入、由后台整理整段消费；召回库只由检索注入，两者都不给对话模型读
                if (isDiary(path) || isRecall(path)) null else repository.getFile(assistantId, path)
            }
            toolOutput {
                put("files", buildJsonArray {
                    files.values.filterNotNull().forEach { file ->
                        add(buildJsonObject {
                            put("path", file.path)
                            put("version", file.version)
                            put("content", file.content)
                        })
                    }
                })
                val notFound = files.filterValues { it == null }.keys
                if (notFound.isNotEmpty()) {
                    put("not_found", buildJsonArray { notFound.forEach { add(it) } })
                }
            }
        }
    ),
    Tool(
        name = MemoryToolNames.WRITE,
        description = """
            Create a memory file or overwrite it entirely. content is the complete file; lines not included are removed.
            if_version: pass "new" for a new file, or the version returned by the most recent read or write of an existing file.
        """.trimIndent() + writeHint,
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("path", stringSchema("Path of the file, e.g. /topics/food.md"))
                    put("content", stringSchema("The complete file content"))
                    put("if_version", stringSchema("\"new\" for a new file, otherwise the file's current version"))
                },
                required = listOf("path", "content", "if_version")
            )
        },
        execute = toolBody@{ args ->
            val path = args.string("path")
            recallRefusal(path, allowAppend = true, isAppend = false)?.let { return@toolBody MemoryWriteResult.Rejected(it).toToolOutput(path) }
            val content = args.string("content")
            val result = guarded(content) {
                repository.writeFile(assistantId, path, stampRecall(repository, assistantId, path, content, recallStampDate, recallBlockName) ?: content, args.string("if_version"))
            }
            notifyRecallWrite(path, result, onRecallWrite)
            result.toToolOutput(path)
        }
    ),
    Tool(
        name = MemoryToolNames.STR_REPLACE,
        description = """
            Replace the single occurrence of old_str in a memory file with new_str. An empty new_str deletes it.
            Rejected when old_str matches zero or several places.
        """.trimIndent() + writeHint,
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("path", stringSchema("Path of the file"))
                    put("old_str", stringSchema("Text to replace; must match exactly one place"))
                    put("new_str", stringSchema("Replacement text; empty to delete"))
                    put("if_version", stringSchema(IF_VERSION_DESCRIPTION))
                },
                required = listOf("path", "old_str", "new_str", "if_version")
            )
        },
        execute = toolBody@{ args ->
            val path = args.string("path")
            recallRefusal(path, allowAppend = true, isAppend = false)?.let { return@toolBody MemoryWriteResult.Rejected(it).toToolOutput(path) }
            val newStr = args.string("new_str")
            val result = guarded(newStr) {
                repository.replaceInFile(
                    assistantId = assistantId,
                    path = path,
                    oldStr = args.string("old_str"),
                    newStr = stampRecall(repository, assistantId, path, newStr, recallStampDate, recallBlockName) ?: newStr,
                    ifVersion = args.string("if_version"),
                )
            }
            notifyRecallWrite(path, result, onRecallWrite)
            result.toToolOutput(path)
        }
    ),
    Tool(
        name = MemoryToolNames.APPEND,
        description = "Append one line to the end of a memory file." + writeHint,
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("path", stringSchema("Path of the file"))
                    put("content", stringSchema("The line to append"))
                    put(
                        "if_version",
                        stringSchema(
                            "Optional. Pass an empty string to skip the version check (the recall index is " +
                                "appended without reading); otherwise the version returned by the most recent read or write"
                        )
                    )
                },
                required = listOf("path", "content")
            )
        },
        execute = toolBody@{ args ->
            val path = args.string("path")
            recallRefusal(path, allowAppend = allowRecallWrite, isAppend = true)?.let { return@toolBody MemoryWriteResult.Rejected(it).toToolOutput(path) }
            val content = args.string("content")
            if (content.isBlank()) error("content must not be blank")
            val result = guarded(content) {
                val stamped = stampRecall(repository, assistantId, path, content, recallStampDate, recallBlockName)
                if (stamped == null) {
                    // 全是已经记过的重复条目：文件一个字不动，但对模型算成功
                    return@guarded MemoryWriteResult.Success(repository.getFile(assistantId, path))
                }
                // 召回库第一次写入时文件还不存在，append 会失败，这里顺手建出来
                if (isRecall(path) && repository.getFile(assistantId, path) == null) {
                    repository.writeFile(
                        assistantId = assistantId,
                        path = path,
                        content = "$stamped\n",
                        ifVersion = MemoryRepository.NEW_FILE_VERSION,
                    )
                } else {
                    repository.appendToFile(
                        assistantId = assistantId,
                        path = path,
                        line = stamped,
                        ifVersion = args.string("if_version")?.takeIf { it.isNotBlank() },
                    )
                }
            }
            notifyRecallWrite(path, result, onRecallWrite)
            result.toToolOutput(path)
        }
    ),
    Tool(
        name = MemoryToolNames.DELETE,
        description = "Delete an entire memory file. Only use when the user explicitly asks to forget a whole topic.",
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("path", stringSchema("Path of the file"))
                    put("if_version", stringSchema(IF_VERSION_DESCRIPTION))
                },
                required = listOf("path", "if_version")
            )
        },
        execute = toolBody@{ args ->
            val path = args.string("path")
            recallRefusal(path, allowAppend = true, isAppend = false)?.let { return@toolBody MemoryWriteResult.Rejected(it).toToolOutput(path) }
            val result = repository.deleteFile(assistantId, path, args.string("if_version"))
            notifyRecallWrite(path, result, onRecallWrite)
            result.toToolOutput(path)
        }
    ),
    Tool(
        name = MemoryToolNames.LIST,
        description = "List memory files (path, size, update time), optionally filtered by path prefix.",
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("path_prefix", stringSchema("Only list files whose path starts with this, e.g. /people/"))
                }
            )
        },
        execute = toolBody@{ args ->
            val prefix = (args.jsonObject["path_prefix"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            // /recall.md 是只追加的召回索引：不进 memory_listing，模型也不需要读它。
            // 文件还在库里，只是不通过工具暴露，免得列出来引诱模型去读。
            // 日记同理：它由压缩写入、由后台整理整段消费
            val files = repository.getFiles(assistantId)
                .filter { it.path.startsWith(prefix) && !isRecall(it.path) && !it.isDiary }
            toolOutput {
                put("files", buildJsonArray {
                    files.forEach { file ->
                        add(buildJsonObject {
                            put("path", file.path)
                            put("size", file.content.toByteArray().size)
                            put("updated_at", Instant.ofEpochMilli(file.updatedAt).toString())
                        })
                    }
                })
            }
        }
    ),
)

/** 这次工具调用成功改动的记忆文件路径；不是写工具、还没执行或写入被拒绝时返回 null */
fun UIMessagePart.Tool.memoryWritePath(): String? {
    if (toolName !in MemoryToolNames.WRITES || !isExecuted) return null
    val result = runCatching {
        Json.parseToJsonElement(output.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text })
    }.getOrNull() as? JsonObject ?: return null
    if ("error" in result) return null
    return (result["path"] as? JsonPrimitive)?.contentOrNull
}

private fun stringSchema(description: String) = buildJsonObject {
    put("type", "string")
    put("description", description)
}

private fun isRecall(path: String): Boolean = MemoryFile.normalizePath(path) == RECALL_PATH

/** 日记按路径前缀判断，规范化失败时也不当成日记 */
private fun isDiary(path: String): Boolean = MemoryFile.normalizePath(path)?.let {
    it.startsWith("${MemoryFile.DIARY_DIR}/")
} ?: false

/** recall 只接受 memory_append；主对话（allowAppend=false）连 append 都不给 */
private fun recallRefusal(path: String, allowAppend: Boolean, isAppend: Boolean): String? {
    if (!isRecall(path)) return null
    if (!isAppend) return "/recall.md only accepts memory_append; it is never rewritten, merged or deleted."
    if (!allowAppend) {
        return "/recall.md is maintained by the background memory process; do not write it during the conversation."
    }
    return null
}

/**
 * /recall.md 的行首日期由系统盖章：模型写进来的日期一律剥掉，换成 [date]。
 *
 * 顺带在写入口挡掉重复：同一批里换个说法写两遍的、跟同一天已有条目太像的，都不写进去。
 * 返回 null 表示「有正文，但全是重复」——文件不动，但对模型算成功，
 * 报错只会让它换个说法再写一遍。
 */
private suspend fun stampRecall(
    repository: MemoryRepository,
    assistantId: String,
    path: String,
    content: String,
    date: LocalDate,
    block: String?,
): String? {
    if (!isRecall(path)) return content
    // 空串是"删掉这一行"的正常写法（str_replace 把 new_str 留空），原样放行
    if (content.isBlank()) return content
    val existing = repository.getFile(assistantId, path)?.content.orEmpty()
    val stamped = MemoryRecall.stamp(content, date, existing, block) ?: return null
    // 只写了个文件头、或者整行都是分隔符时清成了空串：报错让模型在同一轮里重试，
    // 比默默写进一个空行好
    return stamped.ifEmpty {
        error("content has no entries once the file header and dates are removed")
    }
}

/** 写工具真的改动了 /recall.md 时通知调用方（冲突或被拒时不算） */
private suspend fun notifyRecallWrite(path: String, result: MemoryWriteResult, onRecallWrite: suspend () -> Unit) {
    if (result is MemoryWriteResult.Success && isRecall(path)) onRecallWrite()
}

private fun JsonElement.string(key: String): String =
    (jsonObject[key] as? JsonPrimitive)?.contentOrNull ?: error("$key is required")

private fun toolOutput(builder: JsonObjectBuilder.() -> Unit): List<UIMessagePart> =
    listOf(UIMessagePart.Text(buildJsonObject(builder).toString()))

private inline fun guarded(content: String, write: () -> MemoryWriteResult): MemoryWriteResult {
    val forbidden = findForbiddenMemoryContent(content) ?: return write()
    return MemoryWriteResult.Rejected(
        "Refused: the content looks like it contains $forbidden, which is never stored in memory. " +
            "Leave it out, and tell the user in one sentence that it cannot be saved."
    )
}

// 冲突时带上最新内容和版本，模型可以在同一轮里合并后重试
private fun MemoryWriteResult.toToolOutput(path: String): List<UIMessagePart> = toolOutput {
    when (val result = this@toToolOutput) {
        is MemoryWriteResult.Success -> {
            val file = result.file
            put("path", file?.path ?: path)
            if (file != null) put("version", file.version) else put("deleted", true)
        }

        is MemoryWriteResult.Conflict -> putConflict(path, result.current)
        is MemoryWriteResult.Rejected -> put("error", result.reason)
    }
}

private fun JsonObjectBuilder.putConflict(path: String, current: MemoryFile?) {
    if (current == null) {
        put(
            "error",
            "$path does not exist. Create it with ${MemoryToolNames.WRITE} and " +
                "if_version=\"${MemoryRepository.NEW_FILE_VERSION}\"."
        )
        return
    }
    put(
        "error",
        "Version conflict: $path already exists or has changed since you read it. " +
            "Merge your change into current_content and retry with current_version."
    )
    put("current_version", current.version)
    put("current_content", current.content)
}
