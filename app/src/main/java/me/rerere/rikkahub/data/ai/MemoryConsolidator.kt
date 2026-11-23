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
import me.rerere.rikkahub.data.ai.tools.buildMemoryTools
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

/**
 * 一次整理最多消化几个块；超出的留给下一轮。
 *
 * findPending 那边的截断只管「待整理名单有多长」，真正干活的是这里：
 * 一轮把整个记忆库的块全跑完，很容易撞上调度器的超时上限。
 */
internal const val MAX_BLOCKS_PER_RUN = 6

/**
 * 一次请求最多带多少轮。块超过这个数就均分成几批，全部成功才把块标成已整理。
 *
 * 取值看的是步数余量：实测约 0.34 步/轮，48 轮大约 16 步，离 [MAX_STEPS] 还有一倍。
 */
internal const val MAX_TURNS_PER_UNIT = 48

/**
 * 块里某一天不够这么多轮，就当小尾巴并回最大的那天。
 *
 * 一条 recall 条目通常对应两三轮对话，不到 8 轮的一天最多提炼出一两条，
 * 为它单独跑一次整理（还要整份重发记忆库）完全不划算。
 */
internal const val SMALL_TAIL_TURNS = 8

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
            consolidateStore(memoryId, conversationIds, fullReview)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logging.log(TAG, "consolidate $memoryId: $e")
            throw e
        }
    }

    private suspend fun consolidateStore(
        memoryId: String,
        conversationIds: Set<Uuid>,
        fullReview: Boolean,
    ): MemoryConsolidationRun? {
        val settings = settingsStore.awaitLoaded()
        val assistants = settings.assistants.filter { it.enableMemory && it.memoryId == memoryId }
        if (assistants.isEmpty()) return null
        val assistantsById = assistants.associateBy { it.id }

        val files = memoryRepository.getFiles(memoryId)
        val blocks = files.mapNotNull { MemoryBlock.parse(it) }
        // 只做这一轮点到名的对话：关了自动整理的助手，它的块不该被别人的整理顺手消化掉。
        // 手动整理传的是全集，所以这条对「立即做梦」不设限
        val pending = blocks.pendingBlocks().selectForRun(conversationIds, MAX_BLOCKS_PER_RUN)
        // 没有待整理的块时，只有手动清理且记忆库里有东西才值得调用模型
        if (pending.isEmpty() && (!fullReview || files.isEmpty())) return null

        val plan = buildUnits(memoryId, pending, assistantsById.keys)
        val units = plan.units
        // 一个单元都排不出来（块都被跳过）：自动整理就到此为止，别为几个取不到原文的块
        // 白跑一次全库清理。手动整理才需要那一次纯清理
        if (units.isEmpty() && !fullReview) {
            // 只清掉了孤立块、没有可整理的内容：也得把结果带回去。
            // 直接返回 null 的话，这次删除又变成无声的了
            if (plan.removedBlocks.isEmpty()) return null
            return MemoryConsolidationRun(
                memoryId = memoryId,
                finishedAt = System.currentTimeMillis(),
                fullReview = false,
                removedOrphanBlocks = plan.removedBlocks,
            )
        }
        val modelAssistant = units.firstOrNull()?.conversations?.firstOrNull()?.id
            ?.let { runCatching { Uuid.parse(it) }.getOrNull() }
            ?.let { conversationRepo.getConversationById(it) }
        val (model, configuredLevel) = settings.consolidationModel(modelAssistant, assistants.first())
            ?: error("No model available")
        val providerSetting = model.findProvider(settings.providers) ?: error("Provider not found")
        // 之前撞过「这个模型没有这一档」的话，直接用记下的档位，不再重复发一次注定被拒的请求
        val effortKey = UnsupportedEffortCache.key(
            providerId = providerSetting.id.toString(),
            modelId = model.modelId,
            level = configuredLevel,
        )
        var reasoningLevel = UnsupportedEffortCache.fallbackFor(effortKey) ?: configuredLevel
        val fallbackPrompt = buildMemoryConsolidationPrompt(fullReview, assistants.first().personaOrNull())

        val blocksByPath = pending.associateBy { it.path }
        val progress = BlockProgress(units.groupBy { it.blockPath }.mapValues { it.value.size })

        val touched = mutableListOf<String>()
        // 跑一个单元，撞上「模型没有这一档」就降一档重试；降下来的档位记住，
        // 同一轮剩下的批次直接用，不再挨个撞同一堵墙
        suspend fun runOneUnit(
            conversations: List<MemoryConsolidationConversation>,
            stampDate: LocalDate,
            blockName: String?,
            systemPrompt: String,
        ): List<String> {
            val (paths, usedLevel) = runUnitWithFallback(
                memoryId = memoryId,
                conversations = conversations,
                files = files,
                stampDate = stampDate,
                blockName = blockName,
                model = model,
                providerSetting = providerSetting,
                reasoningLevel = reasoningLevel,
                systemPrompt = systemPrompt,
                settings = settings,
            )
            if (usedLevel != reasoningLevel) {
                reasoningLevel = usedLevel
                UnsupportedEffortCache.remember(effortKey, usedLevel)
            }
            return paths
        }

        if (units.isEmpty()) {
            // 纯清理：不消化任何块，只让模型过一遍记忆库
            touched += runOneUnit(
                conversations = emptyList(),
                stampDate = LocalDate.now(),
                blockName = null,
                systemPrompt = fallbackPrompt,
            )
        } else {
            for (unit in units) {
                // 角色设定跟着这段对话所属的助手走：几个助手可能各有各的提示词，
                // 拿第一个助手的去判断别人的对话，口径会串
                val systemPrompt = assistantsById[unit.assistantId]?.personaOrNull()
                    ?.let { buildMemoryConsolidationPrompt(fullReview, it) }
                    ?: fallbackPrompt
                touched += runOneUnit(
                    conversations = unit.conversations,
                    stampDate = unit.date,
                    blockName = unit.blockName,
                    systemPrompt = systemPrompt,
                )
                // 一个块的最后一个单元跑完就盖章：中途断了只重做没跑完的块，不用整批重来。
                // 跳过的块不在这里，所以它保持待整理，不会"没读就打了勾"
                if (progress.finish(unit.blockPath)) {
                    blocksByPath[unit.blockPath]?.let { markBlockDigested(memoryRepository, memoryId, it) }
                }
            }
        }

        // recall 库滚动清理：丢掉窗口外、超上限的条目；失败不影响整理结果
        runCatching { MemoryRecall.trimStore(memoryRepository, memoryId) }
            .onFailure { Logging.log(TAG, "trim recall $memoryId: $it") }

        // 已整理的日记过了保鲜期就删：内容早就榨成 recall 条目了，再留着只是占地方。
        // 放在整理之后而不是启动时，是为了让「整理完成」成为唯一的触发点
        runCatching { purgeDigestedBlocks(memoryRepository, memoryId) }
            .onFailure { Logging.log(TAG, "purge diary $memoryId: $it") }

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
            // 界面上要能看到「这批处理了多少轮、切成几批」，用来核对 48 轮的上限有没有生效
            turns = units.sumOf { it.turns },
            batches = units.size,
            removedOrphanBlocks = plan.removedBlocks,
        )
    }

    /**
     * 跑一个单元；如果模型不接受当前推理档位，降一档再跑一次，并返回实际用的档位。
     *
     * 这种错只可能出现在第一个请求上：档位是随请求一起发的参数，被拒就是整次请求没执行，
     * 模型还没读到内容、也没调过工具。所以重跑整个单元不会把已经写入的记忆再写一遍。
     * 其他任何错误原样抛出，不在这里假装重试。
     */
    private suspend fun runUnitWithFallback(
        memoryId: String,
        conversations: List<MemoryConsolidationConversation>,
        files: List<MemoryFile>,
        stampDate: LocalDate,
        blockName: String?,
        model: Model,
        providerSetting: ProviderSetting,
        reasoningLevel: ReasoningLevel,
        systemPrompt: String,
        settings: Settings,
    ): Pair<List<String>, ReasoningLevel> {
        var used = reasoningLevel
        val paths = try {
            runUnit(
                memoryId = memoryId,
                conversations = conversations,
                files = files,
                stampDate = stampDate,
                blockName = blockName,
                model = model,
                providerSetting = providerSetting,
                reasoningLevel = used,
                systemPrompt = systemPrompt,
                settings = settings,
            )
        } catch (error: Throwable) {
            if (error is CancellationException) throw error
            val fallback = ReasoningFallback.levelFor(error) ?: throw error
            // 没有更低的档可换（已经是 low 了），再试一次也是一样的结果，直接把原错误抛出去
            if (fallback == used) throw error

            Logging.log(TAG, "${model.modelId} 不接受 $used，改用 $fallback 重试：${error.message}")
            used = fallback
            runUnit(
                memoryId = memoryId,
                conversations = conversations,
                files = files,
                stampDate = stampDate,
                blockName = blockName,
                model = model,
                providerSetting = providerSetting,
                reasoningLevel = used,
                systemPrompt = systemPrompt,
                settings = settings,
            )
        }
        return paths to used
    }

    /** 跑一个单元，返回这次模型改过的记忆文件路径 */
    private suspend fun runUnit(
        memoryId: String,
        conversations: List<MemoryConsolidationConversation>,
        files: List<MemoryFile>,
        stampDate: LocalDate,
        blockName: String?,
        model: Model,
        providerSetting: ProviderSetting,
        reasoningLevel: ReasoningLevel,
        systemPrompt: String,
        settings: Settings,
    ): List<String> {
        // recall 只由这里写：主对话那边传的是 allowRecallWrite = false。
        // 盖章日期跟着这一批对话走，不再用"整理跑起来的那天"。
        val tools = buildMemoryTools(
            repository = memoryRepository,
            assistantId = memoryId,
            allowRecallWrite = true,
            recallStampDate = stampDate,
            recallBlockName = blockName,
        )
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
                // 走流式：非流式要等整段写完网关才有第一个字节，整理这种一写就是几千 token
                // 的长回答很容易被前置的 Cloudflare 掐成 524/502。流式边写边回，不干等
                stream = true,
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
     * 把待整理的块排成一次性的整理单元：同一个块内按天分开，超过 [MAX_TURNS_PER_UNIT] 轮再均分。
     *
     * 跨天的块按每一轮的发言日期拆到各自的日期里，这样 recall 条目的日期能对上，
     * 而不用让模型自己推算"这段是哪天的"。拆出来只剩几轮的那天会并回同块最大的一天
     * （见 [mergeTargets]）：为三两句轮单独跑一次整理，光重发记忆库就不划算。
     */
    private suspend fun buildUnits(
        memoryId: String,
        pending: List<MemoryBlock>,
        assistantIds: Set<Uuid>,
    ): UnitPlan {
        // 块 -> 对话 -> 日期 -> 轮次。按块归拢是为了合并小尾巴时能看见这个块一共有几天，
        // 顺手把块本身留住：单元要拿它的路径盖章、拿它的名字写 recall 标记
        val byBlock = mutableMapOf<MemoryBlock, MutableMap<String, MutableMap<LocalDate, MutableList<MemoryTurn>>>>()
        val conversations = mutableMapOf<String, Conversation>()
        // 读不到原对话、被删掉的块：日志里记原因，结果里报块名
        val removed = mutableListOf<String>()
        for (block in pending) {
            val conversationId = block.conversationId ?: continue
            // 读对话这一步会抛异常：数据库一时被占、内存不够解一份长对话、某条消息解析不了。
            // 以前一律当成「对话不存在」，删完不留任何痕迹，事后只能靠推理。
            // 行为不变，只把原因和块名留下来
            val read = runCatching { Uuid.parse(conversationId) }
                .mapCatching { conversationRepo.getConversationById(it) }
            val conversation = read.getOrNull()
            if (conversation == null) {
                val reason = read.exceptionOrNull()?.toString() ?: "conversation not found"
                Logging.log(TAG, "remove ${block.name}: conversation $conversationId, $reason")
                // 对话被删掉了：块留着也没人能消化，会永远注入，直接删
                memoryRepository.deleteFile(memoryId, block.path)
                removed += block.name
                continue
            }
            // 助手暂时关了记忆或换了记忆库：块先留着，等它回来还能继续整理
            if (conversation.assistantId !in assistantIds) continue
            val turns = turnsOf(messagesOf(conversation, block))
            if (turns.isEmpty()) {
                // 块说自己盖了一段对话，那段里却一条消息都找不到：不动它，留在待整理里。
                // 以前这里会一路走到最后被盖章，内容等于没整理就丢了
                Logging.log(TAG, "skip ${block.path}: no turns in range")
                continue
            }
            conversations[conversationId] = conversation
            val perDay = byBlock.getOrPut(block) { mutableMapOf() }
                .getOrPut(conversationId) { mutableMapOf() }
            for (turn in turns) perDay.getOrPut(turn.date()) { mutableListOf() }.add(turn)
        }

        // 一块里的轮次按「日期堆 → 合并小尾巴 → 均分」拆成切片
        val slices = mutableListOf<DigestSlice>()
        for ((block, perConversation) in byBlock) {
            for ((conversationId, perDay) in perConversation) {
                val targets = mergeTargets(perDay.mapValues { it.value.size })
                val merged = mutableMapOf<LocalDate, MutableList<MemoryTurn>>()
                for ((date, turns) in perDay) {
                    merged.getOrPut(targets.getValue(date)) { mutableListOf() } += turns
                }
                for ((date, turns) in merged) {
                    // 小尾巴并进来的轮次排在它们本来的位置上，别把顺序打乱
                    val ordered = turns.sortedBy { it.messages.first().index }
                    for (chunk in evenChunks(ordered)) {
                        slices += DigestSlice(block, date, conversationId, chunk)
                    }
                }
            }
        }

        val units = mutableListOf<DigestUnit>()
        val ordered = slices.sortedWith(compareBy({ it.date }, { it.block.name }))
        for ((key, group) in ordered.groupBy { it.date to it.block.path }) {
            val date = key.first
            val block = group.first().block
            // 同一天同一块的不同对话尽量并进同一个单元，总量凑够上限再开下一个
            var current = mutableListOf<DigestSlice>()
            var count = 0
            fun flush() {
                if (current.isEmpty()) return
                units += DigestUnit(
                    date = date,
                    blockName = block.name,
                    blockPath = block.path,
                    assistantId = conversations.getValue(current.first().conversationId).assistantId,
                    turns = count,
                    conversations = current.map { inputOf(conversations.getValue(it.conversationId), it.turns) },
                )
                current = mutableListOf()
                count = 0
            }
            for (slice in group) {
                if (count > 0 && count + slice.turns.size > MAX_TURNS_PER_UNIT) flush()
                current += slice
                count += slice.turns.size
            }
            flush()
        }
        return UnitPlan(units = units, removedBlocks = removed)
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
            turns = turns.size,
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
 * 排完单元的结果：要跑的单元，以及这一轮被删掉的孤立块。
 *
 * 孤立块以前删了就删了，日志和界面都不留痕，事后只能靠推理才想得起有这回事。
 * 带上块名是为了让「整理结果」那一行能说清是哪一块没了。
 */
private class UnitPlan(
    val units: List<DigestUnit>,
    val removedBlocks: List<String> = emptyList(),
)

/**
 * 一次整理的输入单元：同一个块、同一天、同一批对话。
 *
 * 单元只装一个块：块名要盖在它写下的每条 recall 条目上，混进第二个块就分不清哪条是谁写的了。
 * 代价是一天压了三次就发三次请求；好处是「哪段内容进了上下文」可以精确到块。
 */
private class DigestUnit(
    val date: LocalDate,
    val blockName: String,
    /** 这个单元属于哪个块：跑完要按路径给它盖章，块和单元是多对一 */
    val blockPath: String,
    /** 这段对话属于哪个助手：角色设定跟着它走，不能一律用列表里第一个 */
    val assistantId: Uuid,
    /** 这一批带了多少轮，界面上用来核对 [MAX_TURNS_PER_UNIT] 有没有生效 */
    val turns: Int,
    val conversations: List<MemoryConsolidationConversation>,
)

/** 一个块在某一天、某个对话里的一段轮次，还没合并成整理单元 */
private class DigestSlice(
    val block: MemoryBlock,
    val date: LocalDate,
    val conversationId: String,
    val turns: List<MemoryTurn>,
)

/**
 * 记一个块已经跑完几个单元，用来判断它什么时候能盖章。
 *
 * 块和单元是一对多：一块 70 轮会切成两个单元，两个都跑完才算整理过。
 * 按块记而不是按整批记，中途断了就只重做没跑完的那块，二十批断在最后一批不会让前面十九批白跑。
 */
internal class BlockProgress(private val totals: Map<String, Int>) {
    private val finished = mutableMapOf<String, Int>()

    /** 记这个块的一个单元跑完了，返回它是不是全部跑完 */
    fun finish(blockPath: String): Boolean {
        val count = (finished[blockPath] ?: 0) + 1
        finished[blockPath] = count
        return count >= (totals[blockPath] ?: return true)
    }
}

/**
 * 这一轮该整理哪些块：只留点到名的对话，最多 [limit] 个。
 *
 * 名单外的是「助手关了自动整理」的对话，不该被别人的整理顺手消化；上限是为了不让一轮
 * 把整个记忆库跑完——那样子最长的整理会撞上调度器的超时上限，然后整批重来。
 * 没有归属对话的块也丢掉：它取不到原文，谁也叫不动它。
 */
internal fun List<MemoryBlock>.selectForRun(
    conversationIds: Set<Uuid>,
    limit: Int = MAX_BLOCKS_PER_RUN,
): List<MemoryBlock> = filter { block ->
    val id = block.conversationId?.let { runCatching { Uuid.parse(it) }.getOrNull() }
    id != null && id in conversationIds
}.take(limit)

/** 助手自己的角色设定；没开「带角色整理」或提示词是空的都返回 null */
private fun Assistant.personaOrNull(): String? =
    takeIf { it.consolidateWithPersona }?.systemPrompt?.takeIf { it.isNotBlank() }

/**
 * 把 [items] 均分成若干份，每份不超过 [limit]。
 *
 * 硬切 48 的话，50 轮会切成 48 + 2：第二批只有两句，却要把整份记忆库重发一遍。
 * 均分后每份一样大，份数不变，但不会留下没法提炼的碎片。
 */
internal fun <T> evenChunks(items: List<T>, limit: Int = MAX_TURNS_PER_UNIT): List<List<T>> {
    if (items.isEmpty()) return emptyList()
    if (items.size <= limit) return listOf(items)
    val parts = (items.size + limit - 1) / limit
    val base = items.size / parts
    val extra = items.size % parts
    val result = mutableListOf<List<T>>()
    var start = 0
    for (index in 0 until parts) {
        val size = base + if (index < extra) 1 else 0
        result += items.subList(start, start + size)
        start += size
    }
    return result
}

/**
 * 块内的小日期堆该并到哪一天：返回 日期 -> 目标日期（自己就是目标时映射到自己）。
 *
 * 两个条件同时满足才并：这一堆不到 [smallTail] 轮，并且并进最大的那堆之后不会多切出一批。
 * 少了后一条就是白并——并完照样要切，日期还盖歪了。
 */
internal fun <K> mergeTargets(
    sizes: Map<K, Int>,
    smallTail: Int = SMALL_TAIL_TURNS,
    limit: Int = MAX_TURNS_PER_UNIT,
): Map<K, K> {
    val self = sizes.keys.associateWith { it }
    if (sizes.size < 2) return self
    // 这一天要切成几批
    fun batches(n: Int) = (n + limit - 1) / limit
    val biggest = sizes.entries.sortedByDescending { it.value }.first()
    var filled = biggest.value
    val result = mutableMapOf<K, K>()
    for ((key, size) in sizes.entries.sortedByDescending { it.value }) {
        // 并进来只要不多开一批就并。以前卡的是「并完不超过 48 轮」，于是最大的那天本来
        // 就要切成三批（100 轮）时，6 轮的尾巴并进去还是三批，却被判成"装不下"单开了一批
        if (key != biggest.key && size < smallTail && batches(filled + size) == batches(filled)) {
            result[key] = biggest.key
            filled += size
        } else {
            result[key] = key
        }
    }
    return result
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
 * 转成给整理器看的文本，每条消息带上位置编号；太长的消息截断并留下 "..."，
 * 提醒它这段不完整，别拿残缺的半句当事实。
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
