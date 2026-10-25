package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.single
import kotlinx.coroutines.withContext
import me.rerere.ai.agent.AgentEvent
import me.rerere.ai.agent.AgentFinishReason
import me.rerere.ai.agent.AgentHooks
import me.rerere.ai.agent.AgentRequest
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.agent.runAgent
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.ui.UIMessage
import me.rerere.common.android.Logging
import me.rerere.rikkahub.data.ai.prompts.buildMemoryConsolidationInput
import me.rerere.rikkahub.data.ai.prompts.buildMemoryConsolidationPrompt
import me.rerere.rikkahub.data.ai.tools.MemoryToolNames
import me.rerere.rikkahub.data.ai.tools.buildMemoryTools
import me.rerere.rikkahub.data.ai.tools.memoryWritePath
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MemoryFile
import me.rerere.rikkahub.data.model.getChatModelOf
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.MemoryWriteResult
import me.rerere.rikkahub.data.repository.memoryId
import java.time.LocalDate
import kotlin.uuid.Uuid

private const val TAG = "MemoryConsolidator"

private const val MAX_STEPS = 32

// 整理时每一步的输出上限（思考内容也算在输出里）：保险丝只在模型暴走时生效，
// 正常整理一步用不到它的四分之一，快慢模型都无感
private const val DREAM_MAX_OUTPUT_TOKENS = 8192

// 同一个记忆库的所有批次共用一个会话 ID：一批一批消化日记时，服务端按会话命中缓存
// 的 provider（ResponseAPI 的 prompt_cache_key、opencode 的 x-opencode-session 之类）
// 才能接上前一批的前缀。OpenAI/DeepSeek 那种按正文前缀自动命中的缓存不受影响，
// 这里只是兜底。多个记忆库各用各的，导入的对话也不会串味。
private val consolidationSessionIds = mutableMapOf<String, Uuid>()

/**
 * 后台记忆整理：把每天的日记交给一个只带记忆工具和对话查询工具的 agent，由它决定哪些事实值得长期保存。
 *
 * 对话本身不进这里：压缩时主模型已经把对话写成了日记，整理只读日记，读完就删。
 * 主对话默认不写记忆，只在用户明确要求时才写；日常的积累都靠这里。
 * 什么时候整理由 [MemoryConsolidationScheduler] 决定。
 */
class MemoryConsolidator(
    private val providerManager: ProviderManager,
    private val usageRecorder: UsageRecorder,
    private val memoryRepository: MemoryRepository,
    private val settingsStore: SettingsStore,
    private val recallVectorStore: RecallVectorStore,
) : MemoryConsolidationWorker {

    override suspend fun memoryIdOf(conversation: Conversation): String? = withContext(Dispatchers.IO) {
        settingsStore.awaitLoaded().getAssistantById(conversation.assistantId)
            ?.takeIf { it.enableMemory }
            ?.memoryId
    }

    override suspend fun pendingOf(conversation: Conversation): List<PendingMemoryDiary> =
        withContext(Dispatchers.IO) {
            val memoryId = memoryIdOf(conversation) ?: return@withContext emptyList()
            findPending(memoryId)
        }

    override suspend fun memoryIdsWithDiaries(): List<String> = withContext(Dispatchers.IO) {
        settingsStore.awaitLoaded().assistants
            .filter { it.enableMemory }
            .map { it.memoryId }
            .distinct()
            .filter { findPending(it).isNotEmpty() }
    }

    override suspend fun findPending(memoryId: String): List<PendingMemoryDiary> = withContext(Dispatchers.IO) {
        val settings = settingsStore.awaitLoaded()
        // 同一个记忆库可能被多个助手共用，只要有一个开着自动整理，这些日记就该自动消化
        val automatic = settings.assistants
            .filter { it.enableMemory && it.memoryId == memoryId }
            .any { it.autoConsolidateMemory }
        // 正在注入的那一份（最新的一份日记）永远不消化，手动整理也一样：
        // 它正跟着每一轮请求发给主模型，消化掉就等于把当前上下文里最新的那段回忆抽走。
        // 等下一份日记产生、它退出注入之后再来处理。
        pendingDiaries(
            files = memoryRepository.getFiles(memoryId),
            memoryId = memoryId,
            automatic = automatic,
        )
    }

    override suspend fun consolidate(
        memoryId: String,
        diaryPaths: Set<String>,
        fullReview: Boolean,
    ): MemoryConsolidationRun? = withContext(Dispatchers.IO) {
        try {
            consolidateStore(memoryId, diaryPaths, fullReview)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logging.log(TAG, "consolidate $memoryId: $e")
            throw e
        }
    }

    private suspend fun consolidateStore(
        memoryId: String,
        diaryPaths: Set<String>,
        fullReview: Boolean,
    ): MemoryConsolidationRun? {
        val settings = settingsStore.awaitLoaded()
        val assistants = settings.assistants.filter { it.enableMemory && it.memoryId == memoryId }
        if (assistants.isEmpty()) return null

        val files = memoryRepository.getFiles(memoryId)
        // 一次只消化一份日记：每份日记单独盖章、单独删，一份出问题不会连累别的
        val diary = diaryPaths.sorted().firstNotNullOfOrNull { path ->
            memoryRepository.getFile(memoryId, path)?.takeIf { it.content.isNotBlank() }
        }
        val diaryDate = diary?.let { MemoryFile.diaryDateOf(it.path) }
        // 没有可消化的日记就什么都不做。唯一那份日记正在整段注入上下文，它本身就是最新的记忆，
        // 再让模型照着它重写一遍长期文件既浪费又可能写歪。等下一份日记出现，它才轮到被消化。
        if (diary == null) return null

        // 依次尝试记忆整理模型、快速模型（都要求支持工具调用，推理强度跟着用上的那个），
        // 都不可用时退回对话模型。做梦不传对话上下文，conversation 一律 null
        val (model, reasoningLevel) = settings.consolidationModel(conversation = null, assistant = assistants.first())
            ?: error("No model available")
        val providerSetting = model.findProvider(settings.providers) ?: error("Provider not found")
        // 自动整理只增改；删文件只在用户手动要求清理整个记忆库时才允许。
        // recall 只由这里写：主对话那边传的是 allowRecallWrite = false
        val tools = buildMemoryTools(
            repository = memoryRepository,
            assistantId = memoryId,
            allowRecallWrite = true,
            recallStampDate = diaryDate ?: LocalDate.now(),
        ).filter { fullReview || it.name != MemoryToolNames.DELETE }
        // TODO(recall): conversation_search 暂时不给后台用——它按对话逐条检索，token 和步数都吃得多。
        //  以后跟向量召回配合起来再考虑恢复（见 MEMORY_CONSOLIDATION_WORKFLOW 的"读日记"）。
        val persona = assistants.first()
            .takeIf { it.consolidateWithPersona }
            ?.systemPrompt
            ?.takeIf { it.isNotBlank() }
        val systemPrompt = buildMemoryConsolidationPrompt(fullReview, persona)
        // 整次整理的每一步用同一个会话 ID，服务端才能命中前面几步的缓存。
        // 思考档位钉死为"关"，不跟快速模型的设置漂移：整理是照抄改文件，不需要推理；
        // 每步输出封顶，思考型模型想也想不出预算去
        val params = backgroundTextGenerationParams(
            model,
            consolidationSessionId(memoryId),
            ReasoningLevel.OFF,
            maxTokens = DREAM_MAX_OUTPUT_TOKENS,
        )
        val hooks = object : AgentHooks {
            override suspend fun prepareStep(messages: List<UIMessage>): StepRequest {
                val system = (listOf(systemPrompt) + tools.map { it.systemPrompt(model, messages) })
                    .filter { it.isNotBlank() }
                    .joinToString("\n")
                return StepRequest(messages = listOf(UIMessage.system(system)) + messages, params = params)
            }
        }

        val finished = runAgent(
            request = AgentRequest(
                provider = usageRecorder.wrap(
                    providerManager.getProviderByType(providerSetting),
                    UsageTag(UsageSource.MEMORY),
                ),
                providerSetting = providerSetting,
                messages = listOf(
                    UIMessage.user(
                        buildMemoryConsolidationInput(
                            files = files.filterNot { it.isDiary },
                            diary = diary,
                        )
                    )
                ),
                tools = tools,
                stream = false,
                maxSteps = MAX_STEPS,
                retry = settings.retryPolicy(),
            ),
            hooks = hooks,
        ).filterIsInstance<AgentEvent.Finished>().single()
        if (finished.reason == AgentFinishReason.StepLimitReached) {
            // 步数用满基本等于模型在原地打转：按失败处理。日记不删，下次连同新的日记一起重试；
            // 失败会进调度器的 failed 名单，自动重试被拦下，界面上能看到这次失败
            error("Consolidation stopped after $MAX_STEPS steps without finishing; the diary is still pending.")
        }

        // recall 库滚动清理：丢掉窗口外、超上限的条目；失败不影响整理结果
        runCatching { MemoryRecall.trimStore(memoryRepository, memoryId) }
            .onFailure { Logging.log(TAG, "trim recall $memoryId: $it") }

        // 清理后同步向量侧车索引：补嵌新条目、裁掉旧向量；失败不影响整理结果
        if (settings.vectorRecallEnabled) {
            runCatching { recallVectorStore.syncAfterConsolidation(memoryId) }
                .onFailure { Logging.log(TAG, "sync recall vectors $memoryId: $it") }
        }

        // 消化完才删：删不掉就当这次没消化，日记留着下次再来（否则这段对话永远进不了记忆）
        if (diary != null) {
            val deleted = memoryRepository.deleteFile(memoryId, diary.path, diary.version)
            check(deleted is MemoryWriteResult.Success) {
                "Could not delete ${diary.path} after reading it; it stays pending."
            }
        }

        val touched = finished.message.getTools().mapNotNull { it.memoryWritePath() }
            .map { MemoryFile.normalizePath(it) ?: it }
            .distinct()
        val remaining = memoryRepository.getFiles(memoryId).associateBy { it.path }
        return MemoryConsolidationRun(
            memoryId = memoryId,
            finishedAt = System.currentTimeMillis(),
            fullReview = fullReview,
            changedPaths = touched.filter { it in remaining },
            deletedPaths = touched.filterNot { it in remaining } + listOfNotNull(diary?.path),
            titles = touched.mapNotNull { path -> remaining[path]?.let { path to it.title } }.toMap(),
            ingestedDiaries = setOfNotNull(diary?.path),
        )
    }
}

// 依次用记忆整理模型、快速模型，推理强度跟着用上的那个；整理要调用工具，都不支持时退回对话模型
private fun Settings.consolidationModel(
    conversation: Conversation?,
    assistant: Assistant,
): Pair<Model, ReasoningLevel>? {
    fun toolModel(id: Uuid?) = id?.let { findModelById(it) }?.takeIf { ModelAbility.TOOL in it.abilities }
    val (model, reasoningLevel) = toolModel(memoryModelId)?.let { it to memoryModelReasoningLevel }
        ?: toolModel(fastModelId)?.let { it to fastModelReasoningLevel }
        ?: (conversation?.let { getChatModelOf(it) } ?: findModelById(assistant.chatModelId ?: chatModelId))
            ?.let { it to fastModelReasoningLevel }
        ?: return null
    return model.copy(tools = emptySet()) to reasoningLevel
}

/**
 * 可以消化的日记，按日期从旧到新。
 *
 * 最新的一份不在里面：它正跟着每一轮请求注入给主模型，消化掉就等于把当前上下文里
 * 那段回忆抽走。手动整理也一样跳过它，等下一份日记产生后才轮到它。
 */
internal fun pendingDiaries(
    files: List<MemoryFile>,
    memoryId: String,
    automatic: Boolean,
): List<PendingMemoryDiary> = files
    .filter { it.isDiary && it.content.isNotBlank() }
    .mapNotNull { file ->
        val date = MemoryFile.diaryDateOf(file.path) ?: return@mapNotNull null
        PendingMemoryDiary(
            path = file.path,
            memoryId = memoryId,
            date = date,
            automatic = automatic,
        )
    }
    .sortedByDescending { it.date }
    .drop(1)
    .sortedBy { it.date }

/** 记忆库 -> 稳定的会话 ID；进程内复用，重启后换一个（前缀缓存照样能命中） */
private fun consolidationSessionId(memoryId: String): Uuid =
    synchronized(consolidationSessionIds) {
        consolidationSessionIds.getOrPut(memoryId) { Uuid.random() }
    }
