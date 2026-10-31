package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.single
import kotlinx.coroutines.withContext
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import me.rerere.ai.agent.AgentEvent
import me.rerere.ai.agent.AgentFinishReason
import me.rerere.ai.agent.AgentHooks
import me.rerere.ai.agent.AgentRequest
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.agent.runAgent
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.common.android.Logging
import me.rerere.rikkahub.data.ai.prompts.MemoryConsolidationConversation
import me.rerere.rikkahub.data.ai.prompts.buildMemoryConsolidationInput
import me.rerere.rikkahub.data.ai.prompts.buildMemoryConsolidationPrompt
import me.rerere.rikkahub.data.ai.tools.MemoryToolNames
import me.rerere.rikkahub.data.ai.tools.buildMemoryTools
import me.rerere.rikkahub.data.ai.tools.createMemoryConversationTools
import me.rerere.rikkahub.data.ai.tools.dialogueMessages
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
import me.rerere.rikkahub.data.repository.memoryId
import java.time.LocalDate
import kotlin.uuid.Uuid

private const val TAG = "MemoryConsolidator"

private const val MAX_STEPS = 32

/** 一次整理最多带几个对话的块；超出的留给下一次，免得一次请求塞爆 */
private const val MAX_CONVERSATIONS_PER_RUN = 8

/** 一次请求最多带多少轮。块超过这个数就切成几批，全部成功才把块标成已整理 */
private const val MAX_TURNS_PER_UNIT = 32

private const val USER_MESSAGE_LENGTH = 8000
private const val ASSISTANT_MESSAGE_LENGTH = 2000

// 整理时每一步的输出上限（思考内容也算在输出里）：保险丝只在模型暴走时生效，
// 正常整理一步用不到它的四分之一，快慢模型都无感
private const val DREAM_MAX_OUTPUT_TOKENS = 8192

// 同一个记忆库的所有批次共用一个会话 ID：一批一批消化时，服务端按会话命中缓存
// 的 provider（ResponseAPI 的 prompt_cache_key、opencode 的 x-opencode-session 之类）
// 才能接上前一批的前缀。OpenAI/DeepSeek 那种按正文前缀自动命中的缓存不受影响，
// 这里只是兜底。多个记忆库各用各的，导入的对话也不会串味。
private val consolidationSessionIds = mutableMapOf<String, Uuid>()

/**
 * 后台记忆整理：只消化**压缩块**。
 *
 * 候选就是记忆库里 `status: pending` 的块——用户没压缩过的对话永远不会进这里，
 * 这是刻意的：压缩是「这段我要记住」的信号。整理读的是块覆盖的那段**对话原文**，
 * 不是压缩摘要；摘要只用于给主对话看。
 *
 * 什么时候整理由 [MemoryConsolidationScheduler] 决定。
 */
class MemoryConsolidator(
    private val providerManager: ProviderManager,
    private val usageRecorder: UsageRecorder,
    private val memoryRepository: MemoryRepository,
    private val conversationRepo: ConversationRepository,
    private val settingsStore: SettingsStore,
    private val recallVectorStore: RecallVectorStore,
) : MemoryConsolidationWorker {

    override suspend fun pendingOf(conversation: Conversation): PendingMemoryConversation? =
        withContext(Dispatchers.IO) {
            val assistant = settingsStore.awaitLoaded().getAssistantById(conversation.assistantId)
                ?.takeIf { it.enableMemory } ?: return@withContext null
            val blocks = pendingBlocksOf(assistant.memoryId)
                .filter { it.conversationId == conversation.id.toString() }
            if (blocks.isEmpty()) return@withContext null
            PendingMemoryConversation(
                conversationId = conversation.id,
                memoryId = assistant.memoryId,
                turns = blocks.sumOf { messagesOf(conversation, it).count { m -> m.value.role == MessageRole.USER } },
                blocks = blocks.size,
                automatic = assistant.autoConsolidateMemory,
            )
        }

    override suspend fun memoryIdsWithUpdates(): List<String> = withContext(Dispatchers.IO) {
        val memoryIds = settingsStore.awaitLoaded().assistants
            .filter { it.enableMemory }
            .map { it.memoryId }
            .distinct()
        memoryIds.filter { pendingBlocksOf(it).isNotEmpty() }
    }

    override suspend fun findPending(memoryId: String): List<PendingMemoryConversation> =
        withContext(Dispatchers.IO) {
            val assistants = settingsStore.awaitLoaded().assistants
                .filter { it.enableMemory && it.memoryId == memoryId }
            if (assistants.isEmpty()) return@withContext emptyList()
            val byConversation = pendingBlocksOf(memoryId).groupBy { it.conversationId ?: "" }
            val found = mutableListOf<PendingMemoryConversation>()
            for ((conversationId, blocks) in byConversation) {
                if (found.size >= MAX_CONVERSATIONS_PER_RUN * 2) break
                val id = runCatching { Uuid.parse(conversationId) }.getOrNull() ?: continue
                val conversation = conversationRepo.getConversationById(id) ?: continue
                val assistant = assistants.firstOrNull { it.id == conversation.assistantId } ?: continue
                val turns = blocks.sumOf { b -> messagesOf(conversation, b).count { it.value.role == MessageRole.USER } }
                if (turns == 0) continue
                found += PendingMemoryConversation(
                    conversationId = id,
                    memoryId = memoryId,
                    turns = turns,
                    blocks = blocks.size,
                    automatic = assistant.autoConsolidateMemory,
                )
            }
            // 开着和关了自动整理的助手分开截断：混在一起的话，关了的助手会一直占着名额
            val (auto, manual) = found.partition { it.automatic }
            auto.take(MAX_CONVERSATIONS_PER_RUN) + manual.take(MAX_CONVERSATIONS_PER_RUN)
        }

    /** 分叉出来的对话复制的是原对话的轮次，块只属于原对话，这里没有要推进的东西 */
    override suspend fun markConsolidated(conversation: Conversation) = Unit

    override suspend fun consolidate(
        memoryId: String,
        conversationIds: Set<Uuid>,
        fullReview: Boolean,
    ): MemoryConsolidationRun? = withContext(Dispatchers.IO) {
        try {
            consolidateStore(memoryId, fullReview)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logging.log(TAG, "consolidate $memoryId: $e")
            throw e
        }
    }

    private suspend fun consolidateStore(
        memoryId: String,
        fullReview: Boolean,
    ): MemoryConsolidationRun? {
        val settings = settingsStore.awaitLoaded()
        val assistants = settings.assistants.filter { it.enableMemory && it.memoryId == memoryId }
        if (assistants.isEmpty()) return null
        val assistantIds = assistants.map { it.id }.toSet()

        val files = memoryRepository.getFiles(memoryId)
        val blocks = files.mapNotNull { MemoryBlock.parse(it) }
        val pending = blocks.pendingBlocks()
        // 没有待整理的块时，只有手动清理且记忆库里有东西才值得调用模型
        if (pending.isEmpty() && (!fullReview || files.isEmpty())) return null

        val units = buildUnits(memoryId, pending, assistantIds)
        val modelAssistant = units.firstOrNull()?.conversations?.firstOrNull()?.id
            ?.let { runCatching { Uuid.parse(it) }.getOrNull() }
            ?.let { conversationRepo.getConversationById(it) }
        val (model, reasoningLevel) = settings.consolidationModel(modelAssistant, assistants.first())
            ?: error("No model available")
        val providerSetting = model.findProvider(settings.providers) ?: error("Provider not found")
        val persona = assistants.first()
            .takeIf { it.consolidateWithPersona }
            ?.systemPrompt
            ?.takeIf { it.isNotBlank() }
        val systemPrompt = buildMemoryConsolidationPrompt(fullReview, persona)

        val touched = mutableListOf<String>()
        var digested = false
        try {
            if (units.isEmpty()) {
                // 纯清理：不消化任何块，只让模型过一遍记忆库
                touched += runUnit(
                    memoryId = memoryId,
                    conversations = emptyList(),
                    files = files,
                    stampDate = LocalDate.now(),
                    blockName = null,
                    fullReview = fullReview,
                    assistantIds = assistantIds,
                    model = model,
                    providerSetting = providerSetting,
                    reasoningLevel = reasoningLevel,
                    systemPrompt = systemPrompt,
                    settings = settings,
                )
            } else {
                for (unit in units) {
                    touched += runUnit(
                        memoryId = memoryId,
                        conversations = unit.conversations,
                        files = files,
                        stampDate = unit.date,
                        blockName = unit.blockName,
                        fullReview = fullReview && unit === units.first(),
                        assistantIds = assistantIds,
                        model = model,
                        providerSetting = providerSetting,
                        reasoningLevel = reasoningLevel,
                        systemPrompt = systemPrompt,
                        settings = settings,
                    )
                }
            }
            digested = true
        } catch (e: Exception) {
            // 中途失败：块仍然待整理——下次会重做，顶多多几条重复的 recall 条目，
            // 比"内容没了还以为整理过"好
            Logging.log(TAG, "digest $memoryId: $e")
            throw e
        } finally {
            if (digested) {
                pending.forEach { markBlockDigested(memoryRepository, memoryId, it) }
            }
        }

        // recall 库滚动清理：丢掉窗口外、超上限的条目；失败不影响整理结果
        runCatching { MemoryRecall.trimStore(memoryRepository, memoryId) }
            .onFailure { Logging.log(TAG, "trim recall $memoryId: $it") }

        // 清理后同步向量侧车索引：补嵌新条目、裁掉旧向量；失败不影响整理结果
        if (settings.vectorRecallEnabled) {
            runCatching { recallVectorStore.syncAfterConsolidation(memoryId) }
                .onFailure { Logging.log(TAG, "sync recall vectors $memoryId: $it") }
        }

        val remaining = memoryRepository.getFiles(memoryId).associateBy { it.path }
        val normalized = touched.map { MemoryFile.normalizePath(it) ?: it }.distinct()
        return MemoryConsolidationRun(
            memoryId = memoryId,
            finishedAt = System.currentTimeMillis(),
            fullReview = fullReview,
            changedPaths = normalized.filter { it in remaining },
            deletedPaths = normalized.filterNot { it in remaining },
            titles = normalized.mapNotNull { path -> remaining[path]?.let { path to it.title } }.toMap(),
            advancedConversations = units.flatMap { it.conversations }
                .mapNotNull { runCatching { Uuid.parse(it.id) }.getOrNull() }
                .toSet(),
        )
    }

    /** 跑一个单元，返回这次模型改过的记忆文件路径 */
    private suspend fun runUnit(
        memoryId: String,
        conversations: List<MemoryConsolidationConversation>,
        files: List<MemoryFile>,
        stampDate: LocalDate,
        blockName: String?,
        fullReview: Boolean,
        assistantIds: Set<Uuid>,
        model: Model,
        providerSetting: ProviderSetting,
        reasoningLevel: ReasoningLevel,
        systemPrompt: String,
        settings: Settings,
    ): List<String> {
        // 自动整理只增改；删文件只在用户手动要求清理整个记忆库时才允许。
        // recall 只由这里写：主对话那边传的是 allowRecallWrite = false。
        // 盖章日期跟着这一批对话走，不再用"整理跑起来的那天"。
        val tools = buildMemoryTools(
            repository = memoryRepository,
            assistantId = memoryId,
            allowRecallWrite = true,
            recallStampDate = stampDate,
            recallBlockName = blockName,
        ).filter { fullReview || it.name != MemoryToolNames.DELETE } +
            createMemoryConversationTools(conversationRepo, assistantIds)
        val params = backgroundTextGenerationParams(
            model,
            consolidationSessionId(memoryId),
            reasoningLevel,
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
                        buildMemoryConsolidationInput(files = files, conversations = conversations)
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
            error("Consolidation stopped after $MAX_STEPS steps without finishing; the blocks are still pending.")
        }
        return finished.message.getTools().mapNotNull { it.memoryWritePath() }
    }

    /**
     * 把待整理的块排成一次性的整理单元：同一天的块合在一起，超过 [MAX_TURNS_PER_UNIT] 轮再切开。
     *
     * 跨天的块按每一轮的发言日期拆到各自的日期里，这样 recall 条目的日期能对上，
     * 而不用让模型自己推算"这段是哪天的"。
     */
    private suspend fun buildUnits(
        memoryId: String,
        pending: List<MemoryBlock>,
        assistantIds: Set<Uuid>,
    ): List<DigestUnit> {
        // (date, 块名) -> conversationId -> (conversation, turns)
        val byUnit = mutableMapOf<Pair<LocalDate, String>, MutableMap<String, MutableList<MemoryTurn>>>()
        val conversations = mutableMapOf<String, Conversation>()
        for (block in pending) {
            val conversationId = block.conversationId ?: continue
            val conversation = runCatching { Uuid.parse(conversationId) }.getOrNull()
                ?.let { conversationRepo.getConversationById(it) }
            if (conversation == null) {
                // 对话被删掉了：块留着也没人能消化，会永远注入，直接删
                memoryRepository.deleteFile(memoryId, block.path)
                continue
            }
            // 助手暂时关了记忆或换了记忆库：块先留着，等它回来还能继续整理
            if (conversation.assistantId !in assistantIds) continue
            conversations[conversationId] = conversation
            val turns = turnsOf(messagesOf(conversation, block))
            for (turn in turns) {
                val key = turn.date() to block.name
                byUnit.getOrPut(key) { mutableMapOf() }
                    .getOrPut(conversationId) { mutableListOf() }
                    .add(turn)
            }
        }

        val units = mutableListOf<DigestUnit>()
        val ordered = byUnit.entries.sortedWith(compareBy({ it.key.first }, { it.key.second }))
        for ((key, perConversation) in ordered) {
            val (date, blockName) = key
            // 每个对话的轮次按上限切片；不同对话之间不混切，免得一次请求里指代混乱
            val slices = perConversation.entries.flatMap { (conversationId, turns) ->
                turns.chunked(MAX_TURNS_PER_UNIT).map { chunk -> conversationId to chunk }
            }
            // 同一天同一块的不同对话尽量并进同一个单元，总量凑够上限再开下一个
            var current = mutableListOf<Pair<String, List<MemoryTurn>>>()
            var count = 0
            fun flush() {
                if (current.isEmpty()) return
                units += DigestUnit(
                    date,
                    blockName,
                    current.map { (id, turns) -> inputOf(conversations.getValue(id), turns) },
                )
                current = mutableListOf()
                count = 0
            }
            for (slice in slices) {
                if (count > 0 && count + slice.second.size > MAX_TURNS_PER_UNIT) flush()
                current += slice
                count += slice.second.size
            }
            flush()
        }
        return units
    }

    /**
     * 一次整理的输入：只有块覆盖的那几轮对话原文。
     *
     * 刻意不带「块开始之前的前情」：块边界就是整理边界，前情会把上一次已经消化的内容再喂一遍；
     * 检查点（上一段的摘要/块名）也不算对话，一律不进转录。
     */
    private fun inputOf(conversation: Conversation, turns: List<MemoryTurn>): MemoryConsolidationConversation =
        MemoryConsolidationConversation(
            id = conversation.id.toString(),
            title = conversation.title,
            newTurns = turns
                .flatMap { it.messages }
                .toMemoryTranscript(USER_MESSAGE_LENGTH, ASSISTANT_MESSAGE_LENGTH),
        )

    private suspend fun pendingBlocksOf(memoryId: String): List<MemoryBlock> =
        memoryRepository.getFiles(memoryId).mapNotNull { MemoryBlock.parse(it) }.pendingBlocks()

    /** 块覆盖范围内的消息，检查点不算（它是模型写的摘要，不是用户说的话） */
    private fun messagesOf(
        conversation: Conversation,
        block: MemoryBlock,
    ): List<IndexedValue<UIMessage>> {
        val from = block.fromMs ?: return emptyList()
        val to = block.toMs ?: return emptyList()
        val zone = TimeZone.currentSystemDefault()
        return conversation.dialogueMessages().withIndex()
            .filterNot { it.value.isContextCheckpoint }
            .filter { it.value.createdAt.toInstant(zone).toEpochMilliseconds() in from..to }
    }

    private fun turnsOf(messages: List<IndexedValue<UIMessage>>): List<MemoryTurn> {
        val starts = messages.indices.filter { messages[it].value.role == MessageRole.USER }
        return starts.mapIndexed { index, start ->
            MemoryTurn(messages.subList(start, starts.getOrElse(index + 1) { messages.size }))
        }
    }
}

/**
 * 一次整理的输入单元：同一个块、同一天、同一批对话。
 *
 * 单元只装一个块：块名要盖在它写下的每条 recall 条目上，混进第二个块就分不清哪条是谁写的了。
 * 代价是一天压了三次就发三次请求；好处是「哪段内容进了上下文」可以精确到块。
 */
private class DigestUnit(
    val date: LocalDate,
    val blockName: String,
    val conversations: List<MemoryConsolidationConversation>,
)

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
 * 一轮对话：一条用户消息和它之后直到下一条用户消息之前的回复
 */
internal class MemoryTurn(val messages: List<IndexedValue<UIMessage>>) {
    val userMessage: UIMessage get() = messages.first().value

    /** 这一轮属于哪天，做梦按它把块拆到各自的日期里 */
    fun date(): LocalDate = userMessage.createdAt.date.let {
        LocalDate.of(it.year, it.monthNumber, it.dayOfMonth)
    }
}

/**
 * 转成给整理器看的文本，每条消息带上位置编号，方便它用 conversation_read 读被截断的部分。
 *
 * 主对话里按用户要求改过记忆的地方单独标一行，整理器要以用户的明确修改为准。
 */
internal fun List<IndexedValue<UIMessage>>.toMemoryTranscript(userLength: Int, assistantLength: Int): String =
    flatMap { (position, message) ->
        val maxLength = if (message.role == MessageRole.USER) userLength else assistantLength
        val text = message.toText().trim().let { if (it.length > maxLength) it.take(maxLength) + "..." else it }
        val memoryWrites = message.getTools().mapNotNull { tool ->
            tool.memoryWritePath()?.let { "[assistant updated memory: ${tool.toolName} $it]" }
        }
        listOfNotNull("[${message.role.name} #$position]: $text".takeIf { text.isNotEmpty() }) + memoryWrites
    }.joinToString("\n\n")

/** 记忆库 -> 稳定的会话 ID；进程内复用，重启后换一个（前缀缓存照样能命中） */
private fun consolidationSessionId(memoryId: String): Uuid =
    synchronized(consolidationSessionIds) {
        consolidationSessionIds.getOrPut(memoryId) { Uuid.random() }
    }
