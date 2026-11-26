package me.rerere.rikkahub.data.ai

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.datetime.LocalDateTime
import me.rerere.ai.agent.AgentHooks
import me.rerere.ai.agent.AgentRequest
import me.rerere.ai.agent.RetryPolicy
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.agent.expandNotices
import me.rerere.ai.agent.withRetry
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.limitContext
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.prompts.buildMemoryPrompt
import me.rerere.rikkahub.data.ai.prompts.buildProactiveMemoryPrompt
import me.rerere.rikkahub.data.ai.prompts.buildRecallReminder
import me.rerere.rikkahub.data.ai.prompts.buildRecentChatsPrompt
import me.rerere.rikkahub.data.ai.tools.ChatToolFactory
import me.rerere.rikkahub.data.ai.transformers.Base64ImageToLocalFileTransformer
import me.rerere.rikkahub.data.ai.transformers.DocumentAsPromptTransformer
import me.rerere.rikkahub.data.ai.transformers.InputMessageTransformer
import me.rerere.rikkahub.data.ai.transformers.OcrTransformer
import me.rerere.rikkahub.data.ai.transformers.OutputMessageTransformer
import me.rerere.rikkahub.data.ai.transformers.PlaceholderTransformer
import me.rerere.rikkahub.data.ai.transformers.PromptInjectionTransformer
import me.rerere.rikkahub.data.ai.transformers.RegexOutputTransformer
import me.rerere.rikkahub.data.ai.transformers.TemplateTransformer
import me.rerere.rikkahub.data.ai.transformers.ThinkTagTransformer
import me.rerere.rikkahub.data.ai.transformers.TimeReminderTransformer
import me.rerere.rikkahub.data.ai.transformers.WorkspaceReminderTransformer
import me.rerere.rikkahub.data.ai.transformers.onGenerationFinish
import me.rerere.rikkahub.data.ai.transformers.transformThinkTags
import me.rerere.rikkahub.data.ai.transformers.transforms
import me.rerere.rikkahub.data.ai.transformers.visualTransforms
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MemoryFile
import me.rerere.rikkahub.data.model.getAssistantOf
import me.rerere.rikkahub.data.model.getChatModelOf
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.data.repository.memoryId
import kotlin.time.Clock
import kotlin.uuid.Uuid

private const val TAG = "ChatRequestFactory"

// 主动消息的输出上限：不指望它长，但得给关不掉思考的中转站留出思考 token 的位置
private const val PROACTIVE_MAX_TOKENS = 800

/**
 * 一轮对话的请求上下文，按会话固定的配置解析一次。
 *
 * 正常对话和压缩用同一份上下文组装请求，系统提示词、工具定义、参数和 sessionId 都相同，
 * 压缩请求的前缀才能和上一轮对话一致，命中提示词缓存。
 */
class ChatTurnContext(
    val settings: Settings,
    val assistant: Assistant,
    val model: Model,
    val providerSetting: ProviderSetting,
    val conversationId: Uuid,
    val conversationSystemPrompt: String?,
    val workspaceCwd: String?,
    val memories: List<MemoryFile>,
    // 本轮按她最新发言从 /recall.md 检索出的短期条目；注入在上下文末尾，不进 system prompt 以免打爆缓存
    val recallEntries: List<RecallEntry>,
    // 这轮召回的打分明细：只给界面看，不参与请求组装
    val recallTrace: RecallTrace? = null,
    val tools: List<Tool>,
)

/** 把会话变成发给模型的请求：系统提示词、上下文裁剪、输入输出转换都在这里 */
class ChatRequestFactory(
    private val context: Context,
    private val providerManager: ProviderManager,
    private val usageRecorder: UsageRecorder,
    private val chatToolFactory: ChatToolFactory,
    private val memoryRepository: MemoryRepository,
    private val recallVector: RecallVector,
    templateTransformer: TemplateTransformer,
    workspaceRepository: WorkspaceRepository,
) {
    private val inputTransformers: List<InputMessageTransformer> = listOf(
        TimeReminderTransformer,
        PromptInjectionTransformer,
        PlaceholderTransformer,
        DocumentAsPromptTransformer,
        OcrTransformer,
        templateTransformer,
        WorkspaceReminderTransformer(workspaceRepository),
    )

    private val outputTransformers: List<OutputMessageTransformer> = listOf(
        ThinkTagTransformer,
        Base64ImageToLocalFileTransformer,
        RegexOutputTransformer,
    )

    /** 解析本轮的助手、模型、记忆和工具；MCP 服务名不合法时抛出 InvalidMcpServerNamesException */
    suspend fun createContext(
        settings: Settings,
        conversation: Conversation,
        /** 这一轮实际会发出去的历史：重生成时是那条回复之前的部分，压缩时是检查点到压缩点之间 */
        history: List<UIMessage> = conversation.currentMessages,
    ): ChatTurnContext {
        // 模型、思考级别、搜索、工具等以会话上固定的配置为准
        val assistant = settings.getAssistantOf(conversation)
        val model = settings.getChatModelOf(conversation)
            ?: throw IllegalStateException("No chat model selected")
        val provider = model.findProvider(settings.providers) ?: error("Provider not found")
        // 向量检索开关打开才走 RRF 融合；否则传 null 走纯词法。
        // 条目和打分明细一起取回来，省得为了写明细分两次检索
        // 已经在历史里的条目不再召回：召回块会跟着回复一直留下去，重复召回等于同一件事说两遍。
        // 只看这一轮真会发出去的那一段——重生成时被替换掉的那条回复、压缩时留在检查点之后的部分
        // 都不在上下文里，它们记过的条目该召回还是要召回
        val recall = if (assistant.enableMemory && settings.recallEnabled) {
            val vector = if (settings.vectorRecallEnabled) recallVector else null
            MemoryRecall.searchForConversation(
                repository = memoryRepository,
                memoryId = assistant.memoryId,
                conversation = conversation,
                vector = vector,
                // 她自己加进黑名单的片段：这些片段不再算命中
                fillers = settings.recallFillerWords.toSet(),
                alreadyRecalled = MemoryRecall.recalledInHistory(
                    history.limitContext(assistant.contextMessageLimit)
                ),
            )
        } else {
            RecallResult(emptyList())
        }
        return ChatTurnContext(
            settings = settings,
            assistant = assistant,
            model = model,
            providerSetting = provider,
            conversationId = conversation.id,
            conversationSystemPrompt = conversation.customSystemPrompt,
            workspaceCwd = conversation.workspaceCwd,
            memories = if (assistant.enableMemory) memoryRepository.getFiles(assistant.memoryId) else emptyList(),
            recallEntries = recall.entries,
            recallTrace = recall.trace,
            tools = chatToolFactory.createTools(
                settings = settings,
                assistant = assistant,
                model = model,
                conversationId = conversation.id,
                workspaceCwd = conversation.workspaceCwd,
            ),
        )
    }

    /**
     * 本轮交给 runAgent 的请求和钩子。[messages] 的最后一条是助手消息时从它继续，否则新建一条助手消息。
     * [processingStatus] 用来显示 OCR 这类输入转换的进度；[takePendingParts] 取出要在请求模型前写进助手消息的通知。
     * [pauseAfterTools] 在一批工具执行完之后调用，返回 true 时这次运行以 Paused 结束。
     */
    fun createAgent(
        turn: ChatTurnContext,
        messages: List<UIMessage>,
        processingStatus: MutableStateFlow<String?>,
        takePendingParts: suspend () -> List<UIMessagePart> = { emptyList() },
        pauseAfterTools: (UIMessage) -> Boolean = { false },
    ): Pair<AgentRequest, AgentHooks> {
        val request = AgentRequest(
            provider = usageRecorder.wrap(
                providerManager.getProviderByType(turn.providerSetting),
                UsageTag(UsageSource.CHAT, turn.assistant.id, turn.conversationId),
            ),
            providerSetting = turn.providerSetting,
            messages = messages,
            tools = turn.tools,
            stream = turn.assistant.streamOutput,
            retry = turn.settings.retryPolicy(),
        )
        val hooks = object : AgentHooks {
            override suspend fun prepareStep(messages: List<UIMessage>): StepRequest {
                Log.i(TAG, "prepareStep: ${turn.model.id}")
                return buildStep(turn, messages, processingStatus)
            }

            override suspend fun previewStep(message: UIMessage, newPartsFrom: Int) =
                message.transformNewParts(newPartsFrom) {
                    it.visualTransforms(outputTransformers, context, turn.model, turn.assistant, turn.settings)
                }

            override suspend fun finishStep(message: UIMessage, newPartsFrom: Int) =
                message.transformNewParts(newPartsFrom) {
                    it.transforms(outputTransformers, context, turn.model, turn.assistant, turn.settings)
                        .visualTransforms(outputTransformers, context, turn.model, turn.assistant, turn.settings)
                        .onGenerationFinish(outputTransformers, context, turn.model, turn.assistant, turn.settings)
                }

            override suspend fun pendingParts() = takePendingParts()

            override suspend fun shouldPause(message: UIMessage) = pauseAfterTools(message)
        }
        return request to hooks
    }

    /**
     * 生成压缩摘要。
     *
     * 请求按正常对话组装（系统提示词、工具定义、参数和 sessionId 都相同），只在末尾追加压缩指令，
     * 前缀与上一轮对话一致，可以命中提示词缓存，模型也能看到工具调用和结果。
     * 工具定义必须保留：它属于请求前缀，去掉或改动 tool_choice 都会让缓存失效。
     */
    suspend fun generateCompressionSummary(
        turn: ChatTurnContext,
        messages: List<UIMessage>,
        compressPrompt: String,
    ): String {
        // 组装请求要把全部历史过一遍输入转换器，长对话要算好几秒：不能放在调用方的主线程上，
        // 这段纯计算里也检查不到取消。放进独立的协程，调用方取消时 await 立刻返回、不用等它算完；
        // 没算完的那份同时被取消，在下一个挂起点停下，最迟在发出请求之前
        val work = CoroutineScope(Dispatchers.IO).async { requestCompressionSummary(turn, messages, compressPrompt) }
        return try {
            work.await()
        } finally {
            work.cancel()
        }
    }

    private suspend fun requestCompressionSummary(
        turn: ChatTurnContext,
        messages: List<UIMessage>,
        compressPrompt: String,
    ): String {
        val (requestMessages, params) = buildStep(turn, messages)
        // 压缩指令不经过输入转换器，模板转换器会把其中的花括号当成模板语法
        val result = withRetry(
            policy = turn.settings.retryPolicy(),
            onRetry = { Log.w(TAG, "Compression request failed, retrying in ${it.delay}", it.cause) },
        ) {
            // 走流式：非流式要等整段摘要写完网关才收到第一个字节，大模型写长摘要超过一百秒，
            // 前置的 Cloudflare 会直接掐成 524。流式边写边回，那条超时就不会触发。
            // 每次重试都从空消息重新拼，不会把上一次的半截摘要接在后面
            val handler = StreamChunkHandler(params.model)
            var streamed = listOf(
                UIMessage(role = MessageRole.ASSISTANT, parts = emptyList(), modelId = params.model.id)
            )
            usageRecorder.wrap(
                providerManager.getProviderByType(turn.providerSetting),
                UsageTag(UsageSource.COMPRESSION, turn.assistant.id, turn.conversationId),
            ).streamText(
                providerSetting = turn.providerSetting,
                messages = requestMessages + UIMessage.user(compressPrompt),
                // 助手的输出上限是给聊天回复定的，结构化摘要写不完会被截断；max_tokens 不属于请求前缀，改了不影响缓存
                params = params.copy(maxTokens = null),
            ).collect { chunk ->
                streamed = handler.handle(streamed, chunk)
            }
            streamed.last()
        }
        val summary = result.compressionSummaryOrNull()
            ?: error(context.getString(R.string.chat_page_compress_tool_call_response))
        return summary.ifBlank { error("Failed to generate compressed summary") }
    }

    /**
     * 主动消息：和正常对话共用同一套 system + 历史，只在末尾多一条指令。
     * 前缀逐字节相同才能命中提示词缓存，所以这里除了最后那条 user 之外什么都不要改。
     */
    suspend fun generateProactiveMessage(
        turn: ChatTurnContext,
        messages: List<UIMessage>,
        instruction: String,
    ): TextGenerationResult {
        // 关掉缓存折扣的（多是中转站）走精简：不挂工具定义，记忆只给背景。
        // 开着折扣的供应商前缀要和正常对话逐字节相同，缓存省下的比这几千 token 值钱
        val lean = !turn.providerSetting.cacheHitDiscount
        val (requestMessages, params) = buildStep(turn, messages, lean = lean)
        return withRetry(
            policy = turn.settings.retryPolicy(),
            onRetry = { Log.w(TAG, "Proactive request failed, retrying in ${it.delay}", it.cause) },
        ) {
            // 走流式：有的网关只放了流式入口，非流式直接 400；
            // 顺带也不会因为整段生成太久被前置代理掐超时。过程不展示，收完再用
            val handler = StreamChunkHandler(params.model)
            var streamed = listOf(
                UIMessage(
                    role = MessageRole.ASSISTANT,
                    parts = emptyList(),
                    modelId = params.model.id,
                )
            )
            usageRecorder.wrap(
                providerManager.getProviderByType(turn.providerSetting),
                UsageTag(UsageSource.PROACTIVE, turn.assistant.id, turn.conversationId),
            ).streamText(
                providerSetting = turn.providerSetting,
                messages = requestMessages + UIMessage.user(instruction),
                // 有的中转站关不掉思考，800 给思考和正文留出余量；助手自己配得更小就听助手的。
                // max_tokens 不属于请求前缀，改了不影响缓存
                params = params.copy(
                    maxTokens = minOf(params.maxTokens ?: PROACTIVE_MAX_TOKENS, PROACTIVE_MAX_TOKENS),
                ),
            ).collect { chunk ->
                streamed = handler.handle(streamed, chunk)
            }
            val message = streamed.last()
            TextGenerationResult(
                id = Uuid.random().toString(),
                model = params.model.modelId,
                message = message,
                usage = message.usage,
            )
        }
    }

    /** 一步请求实际发出的消息和参数；正常对话和压缩共用，二者的请求前缀必须一致才能命中提示词缓存。
     *
     * [lean] 只给主动消息用：不挂工具定义、不写记忆规则，前缀因此和正常对话不同——那条路径本来
     * 也不指望命中缓存（能命中缓存的供应商走的是另一支）。 */
    private suspend fun buildStep(
        turn: ChatTurnContext,
        messages: List<UIMessage>,
        processingStatus: MutableStateFlow<String?> = MutableStateFlow(null),
        lean: Boolean = false,
    ): StepRequest {
        val assistant = turn.assistant
        val requestMessages = buildList {
            val system = buildString {
                val effectiveSystemPrompt =
                    if (assistant.allowConversationSystemPrompt && !turn.conversationSystemPrompt.isNullOrBlank()) {
                        turn.conversationSystemPrompt
                    } else {
                        assistant.systemPrompt
                    }
                if (effectiveSystemPrompt.isNotBlank()) {
                    append(effectiveSystemPrompt)
                }

                // 工具prompt（静态，放在记忆块之前；记忆块末尾的日记随压缩变化，越靠后缓存断点越晚）
                if (!lean) {
                    turn.tools.forEach { tool ->
                        appendLine()
                        append(tool.systemPrompt(turn.model, messages))
                    }
                }
                // 记忆
                if (assistant.enableMemory) {
                    appendLine()
                    // 主动消息没有工具也没有写入需求：只给背景，不给"怎么记"
                    append(
                        if (lean) buildProactiveMemoryPrompt(turn.memories)
                        else buildMemoryPrompt(turn.memories)
                    )
                }
                // 参考最近对话：工具在开关打开时才挂上，说明也跟着一起进；关掉时两者都不出现
                if (assistant.enableRecentChatsReference) {
                    appendLine()
                    append(buildRecentChatsPrompt())
                }
            }
            if (system.isNotBlank()) {
                add(UIMessage.system(prompt = system).copy(isSynthetic = true))
            }
            addAll(
                messages.limitContext(assistant.contextMessageLimit)
                    .withContinuationHint()
                    .map { it.withProactiveSnapshot() }
                    .withRecallBlocks(turn.recallEntries)
            )
        }.transforms(
            transformers = inputTransformers,
            context = context,
            model = turn.model,
            assistant = assistant,
            settings = turn.settings,
            processingStatus = processingStatus,
            workspaceCwd = turn.workspaceCwd,
        ).expandNotices()
        val params = TextGenerationParams(
            model = turn.model,
            temperature = assistant.temperature,
            topP = assistant.topP,
            maxTokens = assistant.maxTokens,
            // 精简路径不挂工具：指令本来就要求不要调用，而这条路径没有工具执行循环，
            // 真调了整条回复也会被丢弃，定义发过去纯是白花
            tools = if (lean) emptyList() else turn.tools,
            reasoningLevel = assistant.reasoningLevel,
            customHeaders = buildList {
                addAll(assistant.customHeaders)
                addAll(turn.model.customHeaders)
            },
            customBody = buildList {
                addAll(assistant.customBodies)
                addAll(turn.model.customBodies)
            },
            sessionId = turn.conversationId.toString(),
        )
        return StepRequest(requestMessages, params)
    }
}

private const val CONTINUATION_HINT =
    "The conversation history before this point was replaced by the summary above. " +
        "If a task was in progress, continue it from where it left off: do not reply to the summary itself, " +
        "and do not ask the user to repeat anything."

/**
 * 检查点后面不是用户消息时（一轮中途压缩，后面直接是助手的回复或什么都没有），告诉模型接着干活，
 * 否则它会把摘要当成用户发来的内容去回应。
 *
 * 按"后面不是用户消息"而不是"在末尾"判断：这一轮之后的请求里检查点仍然带着这段话，前缀不变，不影响提示词缓存。
 */
internal fun List<UIMessage>.withContinuationHint(): List<UIMessage> {
    val index = indexOfLast { it.isContextCheckpoint }
    if (index < 0 || getOrNull(index + 1)?.role == MessageRole.USER) return this
    val checkpoint = this[index]
    return toMutableList().also {
        it[index] = checkpoint.copy(parts = checkpoint.parts + UIMessagePart.Text(CONTINUATION_HINT))
    }
}

/**
 * 取出压缩请求回复里的摘要正文。
 *
 * 指令要求不调用工具，模型仍可能发起调用。这时附带的文本只是"我先看看文件"之类的说明，
 * 当成摘要保存会让之后的请求丢掉全部历史，所以返回 null 交给调用方报错。
 * 压缩请求不经过输出转换器，正文开头的 <think> 思考内容也要在这里剥掉，否则会存进摘要。
 */
internal fun UIMessage.compressionSummaryOrNull(): String? {
    if (getTools().isNotEmpty()) return null
    return listOf(this)
        .transformThinkTags(now = Clock.System.now(), generationFinished = true)
        .single()
        .toText()
        .trim()
}

/**
 * 输出转换只处理这一步新生成的 part：之前步骤的内容已经处理过，再处理一遍会让正则这类改写叠加，
 * 也能让每一步开头的 <think> 都被识别出来。
 */
internal suspend fun UIMessage.transformNewParts(
    newPartsFrom: Int,
    transform: suspend (List<UIMessage>) -> List<UIMessage>,
): UIMessage {
    val transformed = transform(listOf(copy(parts = parts.drop(newPartsFrom)))).single()
    return transformed.copy(parts = parts.take(newPartsFrom) + transformed.parts)
}

/** 标题、建议、记忆整理这类后台请求的参数：只带模型自己的自定义请求头和请求体 */
internal fun backgroundTextGenerationParams(
    model: Model,
    sessionId: Uuid,
    reasoningLevel: ReasoningLevel = ReasoningLevel.AUTO,
    maxTokens: Int? = null,
): TextGenerationParams = TextGenerationParams(
    model = model,
    maxTokens = maxTokens,
    reasoningLevel = reasoningLevel,
    customHeaders = model.customHeaders,
    customBody = model.customBodies,
    sessionId = sessionId.toString(),
)

internal fun Settings.retryPolicy() =
    if (networkSetting.enableAutoRetry) RetryPolicy.NETWORK else RetryPolicy.NONE

/**
 * 老版本发出去的主动消息没有存数据，只能给一句中性的出处。
 *
 * 只说明「这是到点推的」，不谎称有数据——那次可能既没开天气也没开用量，说"数据来自实时结果"
 * 就成了新的胡说。升级之后发的推送都带真数据，走不到这里。
 */
private const val PROACTIVE_LEGACY_ORIGIN = "（这条是到点自己发起推送的）"

/**
 * 把历史里留档的召回块放回它当初待的位置：那条回复的正前方。
 *
 * 以前召回块是每轮临时拼在上下文末尾的，下一轮它就没了——模型看到自己上一轮提到过某件事，
 * 上下文里却找不到出处，会以为自己当时在胡说。现在按回复上的留档还原，位置和当初发出去时
 * 一模一样，前缀逐字节相同，提示词缓存照样命中。
 *
 * 本轮的块还没有留档可依（第一步连回复都还没有），接在末尾或最后一条回复之前；
 * 从第二步起回复已经带上留档，直接按留档还原，拼出来的前缀和第一步一致。
 */
internal fun List<UIMessage>.withRecallBlocks(entries: List<RecallEntry>): List<UIMessage> {
    val hasSnapshot = any { !it.recallSnapshot.isNullOrBlank() }
    if (entries.isEmpty() && !hasSnapshot) return this
    val source = this
    return buildList(source.size + 8) {
        // 这里的接收者是正在攒的列表，遍历必须显式写 source，否则会遍历自己
        source.forEachIndexed { index, message ->
            val restored = MemoryRecall.decodeSnapshot(message.recallSnapshot)
            // 时间戳跟着前一条走：块当初就是在那一轮请求里拼上去的。用"现在"会让时间提醒
            // 把它当成刚发生的事，还会把下一条真实发言的间隔算歪
            val at = lastOrNull()?.createdAt ?: message.createdAt
            if (restored.isNotEmpty()) {
                add(recallBlock(restored, at))
            } else if (entries.isNotEmpty() && index == source.lastIndex && message.role == MessageRole.ASSISTANT) {
                // 这条回复还没写过留档：用本轮的召回填在它前面
                add(recallBlock(entries, at))
            }
            add(message)
        }
        // 最后一条是她刚说的话，回复还没开始：块的落点就是末尾
        val last = source.last()
        if (entries.isNotEmpty() && last.role == MessageRole.USER) add(recallBlock(entries, last.createdAt))
    }
}

private fun recallBlock(entries: List<RecallEntry>, createdAt: LocalDateTime): UIMessage =
    UIMessage.user(buildRecallReminder(entries)).copy(isSynthetic = true, createdAt = createdAt)

/**
 * 主动消息在模型眼里补上当时查到的数据，其他消息原样放行。
 *
 * 数据是发那条消息时存下来的（[UIMessage.proactiveSnapshot]），拼在正文前面，中间隔一个换行。
 * 只改发给模型的那一份：数据库里的消息、界面上显示的气泡、复制出来的文本都不带它。
 *
 * 没有数据就不动（纯闲聊发起的推送不带），挂在第一个文本片段上，没有文本片段也不动。
 */
internal fun UIMessage.withProactiveSnapshot(): UIMessage {
    if (!isProactive) return this
    val snapshot = proactiveSnapshot?.takeIf { it.isNotBlank() } ?: PROACTIVE_LEGACY_ORIGIN
    val index = parts.indexOfFirst { it is UIMessagePart.Text }
    if (index < 0) return this
    val part = parts[index] as UIMessagePart.Text
    if (part.text.startsWith(snapshot)) return this
    return copy(
        parts = parts.toMutableList().also {
            it[index] = part.copy(text = snapshot + "\n" + part.text)
        }
    )
}
