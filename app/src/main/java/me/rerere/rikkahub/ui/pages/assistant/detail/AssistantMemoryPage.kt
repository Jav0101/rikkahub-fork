package me.rerere.rikkahub.ui.pages.assistant.detail

import android.text.format.DateUtils
import androidx.annotation.StringRes
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.Brain02
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.Pin
import me.rerere.hugeicons.stroke.PinOff
import me.rerere.hugeicons.stroke.Settings03
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ContainedLoadingIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.fastForEach
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.ai.MemoryBlock
import me.rerere.rikkahub.data.ai.MemoryConsolidationStatus
import me.rerere.rikkahub.data.ai.MemoryRecall
import me.rerere.rikkahub.data.ai.RECALL_PATH
import me.rerere.rikkahub.data.ai.blocksToInject
import me.rerere.rikkahub.data.ai.estimateTokens
import me.rerere.rikkahub.data.ai.OnnxEmbedder
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.MemoryFile
import me.rerere.rikkahub.data.model.groupByDirectory
import me.rerere.rikkahub.data.model.memoryTitleOf
import kotlinx.coroutines.launch
import me.rerere.rikkahub.ui.components.ai.ExtensionEmptyState
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.components.ui.ItemAction
import me.rerere.rikkahub.ui.components.ui.ItemActionMenu
import me.rerere.rikkahub.ui.components.ui.PagerTab
import me.rerere.rikkahub.ui.components.ui.PagerTabs
import me.rerere.rikkahub.ui.components.ui.switchItem
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.pages.memory.resultText
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.ui.components.RikkaConfirmDialog
import org.koin.androidx.compose.koinViewModel
import org.koin.core.parameter.parametersOf
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

// 记忆文件放第一页：从侧边栏的整理入口进来时能直接看到整理状态
private enum class MemoryTab(
    override val icon: ImageVector,
    @param:StringRes private val labelRes: Int,
) : PagerTab {
    FILES(HugeIcons.Brain02, R.string.assistant_page_manage_memory_title),
    SETTINGS(HugeIcons.Settings03, R.string.settings);

    override val label: String
        @Composable get() = stringResource(labelRes)
}

@Composable
fun AssistantMemoryPage(id: String) {
    val vm: AssistantDetailVM = koinViewModel(
        parameters = {
            parametersOf(id)
        }
    )
    val assistant by vm.assistant.collectAsStateWithLifecycle()
    val memories by vm.memories.collectAsStateWithLifecycle()
    val consolidation by vm.memoryConsolidation.collectAsStateWithLifecycle()
    val settings by vm.settings.collectAsStateWithLifecycle()
    val embedderState by vm.embedderState.collectAsStateWithLifecycle()
    val navController = LocalNavController.current
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val pagerState = rememberPagerState { MemoryTab.entries.size }
    val scope = rememberCoroutineScope()

    Scaffold(
        topBar = {
            LargeFlexibleTopAppBar(
                title = {
                    Text(stringResource(R.string.assistant_page_tab_memory))
                },
                navigationIcon = {
                    BackButton()
                },
                actions = {
                    if (MemoryTab.entries[pagerState.currentPage] == MemoryTab.FILES) {
                        IconButton(onClick = { navController.navigate(Screen.MemoryFile(vm.memoryId, null)) }) {
                            Icon(HugeIcons.Add01, contentDescription = stringResource(R.string.add))
                        }
                    }
                },
                scrollBehavior = scrollBehavior,
                colors = CustomColors.topBarColors,
            )
        },
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = CustomColors.topBarColors.containerColor,
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            PagerTabs(
                pagerState = pagerState,
                tabs = MemoryTab.entries,
                modifier = Modifier.padding(bottom = 4.dp),
                contentPadding = PaddingValues(horizontal = 16.dp),
            )

            HorizontalPager(
                state = pagerState,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            ) { page ->
                when (MemoryTab.entries[page]) {
                    MemoryTab.FILES -> MemoryFilesTab(
                        memories = memories,
                        consolidation = consolidation.takeIf { assistant.enableMemory },
                        onOrganizeMemory = { vm.organizeMemory() },
                        onOpenMemory = { path -> navController.navigate(Screen.MemoryFile(vm.memoryId, path)) },
                        onDeleteMemory = { vm.deleteMemory(it) },
                        onTogglePinned = { vm.setMemoryPinned(it, !it.pinned) },
                        onOpenSettings = {
                            scope.launch { pagerState.animateScrollToPage(MemoryTab.SETTINGS.ordinal) }
                        },
                    )

                    MemoryTab.SETTINGS -> MemorySettingsTab(
                        assistant = assistant,
                        recallEnabled = settings.recallEnabled,
                        vectorRecallEnabled = settings.vectorRecallEnabled,
                        fillerWords = settings.recallFillerWords,
                        embedderState = embedderState,
                        onUpdateAssistant = { vm.update(it) },
                        onRecallChange = { vm.setRecallEnabled(it) },
                        onVectorRecallChange = { vm.setVectorRecall(it) },
                        onFillerWordsChange = { vm.setRecallFillerWords(it) },
                    )
                }
            }
        }
    }
}

@Composable
private fun MemorySettingsTab(
    assistant: Assistant,
    recallEnabled: Boolean,
    vectorRecallEnabled: Boolean,
    fillerWords: List<String>,
    embedderState: OnnxEmbedder.State,
    onUpdateAssistant: (Assistant) -> Unit,
    onRecallChange: (Boolean) -> Unit,
    onVectorRecallChange: (Boolean) -> Unit,
    onFillerWordsChange: (List<String>) -> Unit,
) {
    var showTimeReminderIntervalDialog by remember(assistant.id) { mutableStateOf(false) }
    var timeReminderIntervalInput by remember(assistant.id) { mutableStateOf("") }
    var showFillerWordsDialog by remember { mutableStateOf(false) }

    if (showFillerWordsDialog) {
        FillerWordsDialog(
            words = fillerWords,
            onAdd = { word -> onFillerWordsChange(fillerWords + word) },
            onRemove = { word -> onFillerWordsChange(fillerWords - word) },
            onDismissRequest = { showFillerWordsDialog = false },
        )
    }

    if (showTimeReminderIntervalDialog) {
        val interval = timeReminderIntervalInput.toIntOrNull()?.takeIf { it > 0 }
        AlertDialog(
            onDismissRequest = { showTimeReminderIntervalDialog = false },
            title = { Text(stringResource(R.string.assistant_page_time_reminder_interval)) },
            text = {
                TextField(
                    value = timeReminderIntervalInput,
                    onValueChange = { timeReminderIntervalInput = it },
                    label = { Text(stringResource(R.string.assistant_page_time_reminder_interval_label)) },
                    supportingText = { Text(stringResource(R.string.assistant_page_time_reminder_interval_hint)) },
                    isError = interval == null,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                )
            },
            confirmButton = {
                TextButton(
                    enabled = interval != null,
                    onClick = {
                        interval?.let {
                            onUpdateAssistant(assistant.copy(timeReminderIntervalMinutes = it))
                        }
                        showTimeReminderIntervalDialog = false
                    },
                ) {
                    Text(stringResource(R.string.assistant_page_save))
                }
            },
            dismissButton = {
                TextButton(onClick = { showTimeReminderIntervalDialog = false }) {
                    Text(stringResource(R.string.assistant_page_cancel))
                }
            },
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        CardGroup {
            switchItem(
                checked = assistant.enableMemory,
                onCheckedChange = {
                    onUpdateAssistant(
                        assistant.copy(
                            enableMemory = it
                        )
                    )
                },
                supportingContent = { Text(stringResource(R.string.assistant_page_memory_desc)) },
                headlineContent = { Text(stringResource(R.string.assistant_page_memory)) },
            )
            switchItem(
                checked = assistant.useGlobalMemory,
                onCheckedChange = {
                    onUpdateAssistant(
                        assistant.copy(
                            useGlobalMemory = it
                        )
                    )
                },
                enabled = assistant.enableMemory,
                supportingContent = { Text(stringResource(R.string.assistant_page_global_memory_desc)) },
                headlineContent = { Text(stringResource(R.string.assistant_page_global_memory)) },
            )
            switchItem(
                checked = assistant.autoConsolidateMemory,
                onCheckedChange = {
                    onUpdateAssistant(
                        assistant.copy(
                            autoConsolidateMemory = it
                        )
                    )
                },
                enabled = assistant.enableMemory,
                supportingContent = { Text(stringResource(R.string.assistant_page_memory_auto_dream_desc)) },
                headlineContent = { Text(stringResource(R.string.assistant_page_memory_auto_dream)) },
            )
            switchItem(
                checked = assistant.consolidateWithPersona,
                onCheckedChange = {
                    onUpdateAssistant(
                        assistant.copy(
                            consolidateWithPersona = it
                        )
                    )
                },
                enabled = assistant.enableMemory,
                supportingContent = { Text(stringResource(R.string.assistant_page_memory_persona_desc)) },
                headlineContent = { Text(stringResource(R.string.assistant_page_memory_persona)) },
            )
            switchItem(
                checked = assistant.enableRecentChatsReference,
                onCheckedChange = {
                    onUpdateAssistant(
                        assistant.copy(
                            enableRecentChatsReference = it
                        )
                    )
                },
                supportingContent = { Text(stringResource(R.string.assistant_page_recent_chats_desc)) },
                headlineContent = { Text(stringResource(R.string.assistant_page_recent_chats)) },
            )
            switchItem(
                checked = recallEnabled,
                onCheckedChange = onRecallChange,
                enabled = assistant.enableMemory,
                supportingContent = { Text(stringResource(R.string.assistant_page_memory_recall_desc)) },
                headlineContent = { Text(stringResource(R.string.assistant_page_memory_recall)) },
            )
            // 向量检索是召回的加强项：召回关掉时整块折叠，免得看着像还在生效
            if (recallEnabled) {
                switchItem(
                    checked = vectorRecallEnabled,
                    onCheckedChange = onVectorRecallChange,
                    enabled = assistant.enableMemory,
                    supportingContent = { Text(vectorRecallStatusText(vectorRecallEnabled, embedderState)) },
                    headlineContent = { Text(stringResource(R.string.assistant_page_memory_vector)) },
                )
                // 陪衬词：命中的片段不再参与匹配，用来踢掉误召里那个碍事的词。
                // 平时在消息下方的召回明细里点词就能加，这里负责看清单和删
                formItem(
                    headlineContent = { Text(stringResource(R.string.assistant_page_memory_filler_words)) },
                    supportingContent = {
                        Text(
                            if (fillerWords.isEmpty()) {
                                stringResource(R.string.assistant_page_memory_filler_words_empty)
                            } else {
                                fillerWords.joinToString(" · ")
                            }
                        )
                    },
                ) {
                    TextButton(onClick = { showFillerWordsDialog = true }) {
                        Text(stringResource(R.string.assistant_page_memory_filler_words_edit))
                    }
                }
            }
        }

        CardGroup {
            switchItem(
                checked = assistant.enableTimeReminder,
                onCheckedChange = {
                    onUpdateAssistant(
                        assistant.copy(
                            enableTimeReminder = it
                        )
                    )
                },
                supportingContent = { Text(stringResource(R.string.assistant_page_time_reminder_desc)) },
                headlineContent = { Text(stringResource(R.string.assistant_page_time_reminder)) },
            )
            if (assistant.enableTimeReminder) {
                item(
                    headlineContent = { Text(stringResource(R.string.assistant_page_time_reminder_interval)) },
                    supportingContent = { Text(stringResource(R.string.assistant_page_time_reminder_interval_desc)) },
                    trailingContent = {
                        Text(
                            text = stringResource(
                                R.string.assistant_page_time_reminder_interval_value,
                                assistant.timeReminderIntervalMinutes
                            ),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    },
                    onClick = {
                        timeReminderIntervalInput = assistant.timeReminderIntervalMinutes.toString()
                        showTimeReminderIntervalDialog = true
                    },
                )
            }
        }
    }
}

/** 开关关闭显示功能说明；打开后显示嵌入器状态（准备/下载进度/就绪/失败） */
@Composable
private fun vectorRecallStatusText(enabled: Boolean, state: OnnxEmbedder.State): String = when {
    !enabled -> stringResource(R.string.assistant_page_memory_vector_desc)
    state is OnnxEmbedder.State.Downloading ->
        stringResource(R.string.assistant_page_memory_vector_downloading, (state.progress * 100).toInt())

    state is OnnxEmbedder.State.Failed ->
        stringResource(R.string.assistant_page_memory_vector_failed, state.message)

    state is OnnxEmbedder.State.Ready -> stringResource(R.string.assistant_page_memory_vector_ready)
    else -> stringResource(R.string.assistant_page_memory_vector_preparing)
}

@Composable
private fun MemoryFilesTab(
    memories: List<MemoryFile>,
    // 为 null 时不显示整理入口
    consolidation: MemoryConsolidationStatus?,
    onOrganizeMemory: () -> Unit,
    onOpenMemory: (path: String) -> Unit,
    onDeleteMemory: (MemoryFile) -> Unit,
    onTogglePinned: (MemoryFile) -> Unit,
    onOpenSettings: () -> Unit,
) {
    var pendingDeleteMemory by remember { mutableStateOf<MemoryFile?>(null) }
    val memoryGroups = remember(memories) { memories.groupByDirectory() }
    val pinnedCount = memories.count { it.pinned }
    // 这次请求真正会进上下文的块。日记分组默认只列它们，其余折叠——
    // 二十几天的块全铺开能占好几屏，而平时要看的只有「现在说给她听的是什么」
    val injectedPaths = remember(memories) {
        memories.mapNotNull { MemoryBlock.parse(it) }.blocksToInject().map { it.block.path }.toSet()
    }
    // recall 卡片上直接报窗口条数：不用进详情页，列表里就能看到现在有多少条能被检索到
    val recallWindow = remember(memories) {
        MemoryRecall.window(memories.firstOrNull { it.path == RECALL_PATH }?.content.orEmpty())
    }
    var showAllDiary by rememberSaveable { mutableStateOf(false) }
    // 「关于你」那一组钉满能占一整屏，平时要看的只有 profile、preferences、一张钉选和 recall
    var showAllPinned by rememberSaveable { mutableStateOf(false) }

    // 空列表不滚动，占位才能在剩余空间里居中
    if (memoryGroups.isEmpty()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (consolidation != null) {
                MemoryConsolidationSection(
                    status = consolidation,
                    memories = memories,
                    onOrganize = onOrganizeMemory,
                )
            }
            Box(modifier = Modifier.weight(1f)) {
                ExtensionEmptyState(
                    message = stringResource(R.string.assistant_page_memory_empty),
                    description = stringResource(
                        if (consolidation != null) {
                            R.string.assistant_page_memory_empty_hint
                        } else {
                            R.string.assistant_page_memory_empty_disabled_hint
                        }
                    ),
                    buttonText = stringResource(R.string.settings).takeIf { consolidation == null },
                    onAction = onOpenSettings,
                    icon = HugeIcons.Brain02,
                )
            }
        }
        return
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        if (consolidation != null) {
            MemoryConsolidationSection(
                status = consolidation,
                memories = memories,
                onOrganize = onOrganizeMemory,
            )
        }

        memoryGroups.fastForEach { (directory, files) ->
            val isDiary = directory == MemoryFile.DIARY_DIR
            // 根目录这一组是「关于你」：profile、preferences、钉选文件和 recall 都并在这里
            val isYou = directory == "/"
            // 折叠时留下的那些：日记留这次真正注入的块；「关于你」留 profile、preferences、
            // 第一张钉选和 recall。其余钉选收起来，不占着一整屏
            val kept = when {
                isDiary -> files.filter { it.path in injectedPaths }
                isYou -> {
                    val firstPinned = files.firstOrNull { it.pinned }?.path
                    files.filter { !it.pinned || it.path == firstPinned }
                }
                else -> files
            }
            // 一块都没注入时不折叠：空分组比长列表更让人摸不着头脑
            val canCollapse = (isDiary || isYou) && kept.isNotEmpty() && kept.size < files.size
            val expanded = if (isYou) showAllPinned else showAllDiary
            val visible = if (canCollapse && !expanded) kept else files

            CardGroup(
                title = { Text(memorySectionTitle(directory)) },
            ) {
                // 倒序排的、"更早的"都在下面的分组，开关放在列表最前：
                // 展开以后不用一路滑到卡片末尾才收得起来
                if (canCollapse) {
                    item(
                        onClick = {
                            if (isYou) {
                                showAllPinned = !showAllPinned
                            } else {
                                showAllDiary = !showAllDiary
                            }
                        },
                        headlineContent = {
                            Text(
                                if (expanded) {
                                    stringResource(
                                        if (isYou) {
                                            R.string.assistant_page_memory_more_collapse
                                        } else {
                                            R.string.assistant_page_memory_diary_collapse
                                        }
                                    )
                                } else {
                                    stringResource(
                                        if (isYou) {
                                            R.string.assistant_page_memory_more_expand
                                        } else {
                                            R.string.assistant_page_memory_diary_expand
                                        },
                                        files.size - kept.size,
                                    )
                                }
                            )
                        },
                        trailingContent = {
                            Icon(
                                imageVector = if (expanded) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
                                contentDescription = null,
                            )
                        },
                    )
                }
                visible.fastForEach { memory ->
                    val injectedNow = isDiary && memory.path in injectedPaths
                    item(
                        onClick = { onOpenMemory(memory.path) },
                        // 展开后注入中和未注入混在一起，得标一下才知道哪些正在上下文里
                        overlineContent = if (canCollapse && expanded && injectedNow) {
                            {
                                Text(
                                    text = stringResource(R.string.assistant_page_memory_injected_tag),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                        } else {
                            null
                        },
                        trailingContent = {
                            // profile 和 preferences 本来就整篇注入，没有钉不钉这回事
                            val pinnable = memory.path != MemoryFile.PROFILE_PATH &&
                                memory.path != MemoryFile.PREFERENCES_PATH
                            ItemActionMenu(
                                actions = buildList {
                                    if (pinnable) {
                                        add(
                                            ItemAction(
                                                text = stringResource(
                                                    when {
                                                        memory.pinned -> R.string.assistant_page_memory_unpin
                                                        pinnedCount >= MemoryFile.MAX_PINNED_FILES ->
                                                            R.string.assistant_page_memory_pin_limit
                                                        else -> R.string.assistant_page_memory_pin
                                                    }
                                                ),
                                                icon = if (memory.pinned) HugeIcons.PinOff else HugeIcons.Pin,
                                                // 钉满之后还能取消，只是不能再加新的
                                                enabled = memory.pinned ||
                                                    pinnedCount < MemoryFile.MAX_PINNED_FILES,
                                                onClick = { onTogglePinned(memory) },
                                            )
                                        )
                                    }
                                    add(
                                        ItemAction(
                                            text = stringResource(R.string.delete),
                                            icon = HugeIcons.Delete01,
                                            destructive = true,
                                            onClick = { pendingDeleteMemory = memory },
                                        )
                                    )
                                }
                            )
                        },
                        headlineContent = {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                // 钉选的文件每轮都整篇进上下文，给它一个和「注入中」同级的提示
                                if (memory.pinned) {
                                    Icon(
                                        imageVector = HugeIcons.Pin,
                                        contentDescription = stringResource(R.string.assistant_page_memory_pin),
                                        modifier = Modifier.size(14.dp),
                                        tint = MaterialTheme.colorScheme.primary,
                                    )
                                }
                                Text(
                                    text = memory.title,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        },
                        supportingContent = {
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                if (memory.description.isNotEmpty()) {
                                    Text(
                                        text = memory.description,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                // recall 是唯一一张「条数会滚动」的卡片：不进详情页也要能看到窗口现状
                                if (memory.path == RECALL_PATH) {
                                    Text(
                                        text = stringResource(
                                            R.string.assistant_page_memory_recall_window,
                                            recallWindow.count,
                                        ),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                    Text(
                                        text = stringResource(
                                            R.string.assistant_page_memory_recall_window_desc,
                                            recallWindow.keepDays,
                                            recallWindow.maxEntries,
                                        ),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.outline,
                                    )
                                }
                                Text(
                                    text = stringResource(
                                        R.string.assistant_page_memory_updated_at,
                                        relativeTimeOf(memory.updatedAt),
                                    ),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.outline,
                                )
                            }
                        },
                    )
                }
            }
        }
    }

    RikkaConfirmDialog(
        show = pendingDeleteMemory != null,
        title = stringResource(R.string.confirm_delete),
        confirmText = stringResource(R.string.confirm),
        dismissText = stringResource(R.string.cancel),
        onConfirm = {
            pendingDeleteMemory?.let(onDeleteMemory)
            pendingDeleteMemory = null
        },
        onDismiss = { pendingDeleteMemory = null },
        text = {
            Text(
                text = pendingDeleteMemory?.path.orEmpty(),
                maxLines = 8,
                overflow = TextOverflow.Ellipsis
            )
        }
    )
}

/** 后台整理的状态和手动入口 */
@Composable
private fun MemoryConsolidationSection(
    status: MemoryConsolidationStatus,
    memories: List<MemoryFile>,
    onOrganize: () -> Unit,
) {
    val lastRun = status.lastRun
    // 直接数块文件，不用调度器缓存里的计数：块被删掉时那边不会立刻更新，
    // 会一直显示一个已经不存在的「待整理 1 块」
    val pendingBlocks = remember(memories) {
        memories.mapNotNull { MemoryBlock.parse(it) }.count { it.isPending }
    }
    CardGroup {
        item(
            headlineContent = { Text(stringResource(R.string.memory_dream_title)) },
            supportingContent = { Text(memoryConsolidationSummary(status, pendingBlocks)) },
            trailingContent = {
                if (status.running) {
                    ContainedLoadingIndicator(modifier = Modifier.size(32.dp))
                } else {
                    FilledTonalButton(onClick = onOrganize) {
                        Text(
                            stringResource(
                                if (lastRun?.error != null) {
                                    R.string.assistant_page_memory_dream_retry
                                } else {
                                    R.string.assistant_page_memory_dream_now
                                }
                            )
                        )
                    }
                }
            },
        )
        item(
            headlineContent = { Text(stringResource(R.string.assistant_page_memory_injection_title)) },
            supportingContent = { Text(injectionSummary(memories)) },
        )
    }
}

/** 这次请求会注入哪几块压缩块：块数、覆盖的日期、估算的 token。用来核对注入窗口和召回是否对得上 */
@Composable
private fun injectionSummary(memories: List<MemoryFile>): String {
    val injected = remember(memories) {
        memories.mapNotNull { MemoryBlock.parse(it) }.blocksToInject()
    }
    if (injected.isEmpty()) return stringResource(R.string.assistant_page_memory_injection_empty)
    val dates = injected.map { it.block.date }.distinct().sorted()
        .joinToString("、") { "%02d-%02d".format(it.monthValue, it.dayOfMonth) }
    // 两类分开数：预算被待整理吃满时，「已整理 0 块」是唯一能解释「怎么突然只剩这么点」的线索
    val pending = injected.count { it.block.isPending }
    val digested = injected.size - pending
    val counts = listOfNotNull(
        pending.takeIf { it > 0 }?.let {
            stringResource(R.string.assistant_page_memory_injection_pending, it)
        },
        digested.takeIf { it > 0 }?.let {
            stringResource(R.string.assistant_page_memory_injection_digested, it)
        },
    ).joinToString(" · ")
    return stringResource(
        R.string.assistant_page_memory_injection,
        counts,
        dates,
        injected.sumOf { estimateTokens(it.text) },
    )
}

@Composable
private fun memoryConsolidationSummary(status: MemoryConsolidationStatus, pendingBlocks: Int): String {
    val lastRun = status.lastRun
    return when {
        status.running -> stringResource(R.string.memory_dreaming)
        lastRun?.error != null -> lastRun.resultText()
        else -> {
            // 候选是压缩块，不是「又聊了几轮」：没压缩的对话永远不会出现在这里
            val pending = if (pendingBlocks > 0) {
                stringResource(R.string.assistant_page_memory_dream_pending, pendingBlocks)
            } else {
                stringResource(R.string.assistant_page_memory_dream_no_backlog)
            }
            listOfNotNull(
                pending,
                lastRun?.let {
                    // 带上「多少轮、几批」：70 轮分 2 批说明 48 上限在工作，分 3 批说明没工作
                    val scope = if (it.batches > 0) {
                        stringResource(R.string.assistant_page_memory_dream_scope, it.turns, it.batches)
                    } else {
                        ""
                    }
                    "${relativeTimeOf(it.finishedAt)}: ${it.resultText()}$scope (${durationTextOf(it.duration)})"
                },
            ).joinToString("\n")
        }
    }
}

// 按整秒显示成 "42s"、"1m 5s"
private fun durationTextOf(duration: Duration): String = duration.inWholeSeconds.coerceAtLeast(1).seconds.toString()

// 根目录下是 profile 和 preferences，都是关于用户本人的；记忆格式约定的几个目录有译名，其余的从目录名推
@Composable
private fun memorySectionTitle(directory: String): String = when (directory) {
    "/" -> stringResource(R.string.assistant_page_memory_section_you)
    "/topics" -> stringResource(R.string.assistant_page_memory_section_topics)
    "/areas" -> stringResource(R.string.assistant_page_memory_section_areas)
    "/people" -> stringResource(R.string.assistant_page_memory_section_people)
    else -> memoryTitleOf(directory.removePrefix("/"))
}

// 一周内显示"41 分钟前"这样的相对时间，更早的显示日期
private fun relativeTimeOf(time: Long): String = DateUtils.getRelativeTimeSpanString(
    time,
    System.currentTimeMillis(),
    DateUtils.MINUTE_IN_MILLIS,
    DateUtils.FORMAT_ABBREV_MONTH,
).toString()

/**
 * 陪衬词清单：加一个、删一个。
 *
 * 平时在消息下方的召回明细里点词就能加，这里负责看全部和清理——
 * 加错了得有地方能删，否则那个词会一直吃掉召回率。
 */
@Composable
private fun FillerWordsDialog(
    words: List<String>,
    onAdd: (String) -> Unit,
    onRemove: (String) -> Unit,
    onDismissRequest: () -> Unit,
) {
    var input by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismissRequest,
        title = { Text(stringResource(R.string.assistant_page_memory_filler_words)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    text = stringResource(R.string.assistant_page_memory_filler_words_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextField(
                        value = input,
                        onValueChange = { input = it },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                        placeholder = { Text(stringResource(R.string.assistant_page_memory_filler_words_hint)) },
                    )
                    TextButton(
                        enabled = input.isNotBlank(),
                        onClick = {
                            val word = input.trim().lowercase()
                            if (word.isNotEmpty() && word !in words) onAdd(word)
                            input = ""
                        },
                    ) {
                        Text(stringResource(R.string.assistant_page_memory_filler_words_add))
                    }
                }
                if (words.isEmpty()) {
                    Text(
                        text = stringResource(R.string.assistant_page_memory_filler_words_empty),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        words.forEach { word ->
                            Text(
                                text = word,
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier
                                    .background(
                                        color = MaterialTheme.colorScheme.secondaryContainer,
                                        shape = RoundedCornerShape(6.dp),
                                    )
                                    .clickable { onRemove(word) }
                                    .padding(horizontal = 8.dp, vertical = 4.dp),
                            )
                        }
                    }
                    Text(
                        text = stringResource(R.string.assistant_page_memory_filler_words_remove_hint),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismissRequest) {
                Text(stringResource(R.string.confirm))
            }
        },
    )
}
