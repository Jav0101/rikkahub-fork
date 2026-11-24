package me.rerere.rikkahub.ui.components.message

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import java.util.Locale
import kotlinx.coroutines.launch
import me.rerere.ai.ui.UIMessage
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.MemoryRecall
import me.rerere.rikkahub.data.ai.RecallEntry
import me.rerere.rikkahub.data.ai.RecallTrace
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.memoryId
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.ui.toast.ToastType
import org.koin.compose.koinInject

/**
 * 消息下方的「召回 N」入口：点开是本轮召回的记忆，可以逐条删、逐个忽略命中词。
 *
 * 召回结果只存在于生成那一刻的请求里，说完就没了。这条消息上留了快照
 * （[UIMessage.recallSnapshot]），才能在事后指认"刚才不该想起这条"。
 *
 * 删掉一条就是从 /recall.md 里移掉那一行：下一轮检索读不到它，自然由后面一条补上，
 * 不需要另记黑名单。没有快照的老消息不显示入口。
 */
@Composable
fun ChatMessageRecallLine(
    message: UIMessage,
    assistant: Assistant?,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.secondary.copy(alpha = 0.5f),
    /** 删掉一条之后回调：调用方负责把历史留档里的同名条目一起清掉 */
    onEntryForgotten: (String) -> Unit = {},
) {
    val entries = remember(message.recallSnapshot) {
        MemoryRecall.decodeSnapshot(message.recallSnapshot)
    }
    val trace = remember(message.recallTrace) { RecallTrace.decode(message.recallTrace) }
    var showSheet by remember { mutableStateOf(false) }
    // 正文以快照为准（完整），命中词和语义分从明细按位置取（明细里的正文是截断的）
    val items = remember(trace, entries) { merge(trace, entries) }
    // 删掉的状态挂在入口这一层，而不是面板里：面板关掉再打开时不能又冒出已经删过的条目，
    // 但快照本身不改——它记的是"当时召回了什么"，事后被删是另一回事
    val remaining = remember(message.id) {
        mutableStateListOf<RecallItem>().apply { addAll(items) }
    }
    var lastRemoval by remember(message.id) { mutableStateOf<Pair<RecallItem, List<String>>?>(null) }

    // 没有助手就不知道该删哪个库（全局共享还是助手隔离），宁可不显示也不要删错地方。
    // 没有快照的老消息同样不显示入口。判断放在 remember 之后，重组时槽位对得上
    if (assistant == null) return
    // 删掉最后一条之后留档就空了，但面板还开着：这时候不能把整个入口撤掉，
    // 否则正在点的面板会突然消失。关掉之后再走"没有留档就不显示"的老路
    if (entries.isEmpty() && !showSheet) return

    // 没有明细的老消息面板里是空的（也就删不了），入口仍按当时召回的数量显示
    val shownCount = if (items.isEmpty()) entries.size else remaining.size

    Text(
        text = stringResource(R.string.chat_message_recall_entry, shownCount),
        style = MaterialTheme.typography.labelSmall,
        color = color,
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .clickable { showSheet = true }
            .padding(horizontal = 4.dp, vertical = 2.dp),
    )

    if (showSheet) {
        ChatMessageRecallSheet(
            memoryId = assistant.memoryId,
            remaining = remaining,
            lastRemoval = lastRemoval,
            onRemove = { item, lines -> lastRemoval = item to lines },
            onRestore = { lastRemoval = null },
            onDismissRequest = { showSheet = false },
            onEntryForgotten = onEntryForgotten,
        )
    }
}

/**
 * 面板里展示的一条：正文来自快照（完整、可用来删），命中词和语义分来自明细。
 *
 * 明细里的正文是截断过的，只能用来对位，不能拿来删——删是按正文精确匹配的。
 */
private data class RecallItem(
    val entry: RecallEntry,
    val matched: List<String>,
    val cosine: Double?,
)

/**
 * 把两份数据按位置对齐。两边的条目都来自同一次召回的同一个列表，
 * 顺序和条数一致；万一对不上（老版本留下的数据），宁可不显示命中词也不要显示到别的条目头上。
 */
private fun merge(trace: RecallTrace?, entries: List<RecallEntry>): List<RecallItem> {
    if (trace == null) return emptyList()
    return entries.mapIndexed { index, entry ->
        val detail = trace.entries.getOrNull(index)?.takeIf { it.date == entry.date.toString() }
        RecallItem(
            entry = entry,
            matched = detail?.matched.orEmpty(),
            cosine = detail?.cosine,
        )
    }
}

@Composable
private fun ChatMessageRecallSheet(
    memoryId: String,
    remaining: SnapshotStateList<RecallItem>,
    lastRemoval: Pair<RecallItem, List<String>>?,
    onRemove: (RecallItem, List<String>) -> Unit,
    onRestore: () -> Unit,
    onDismissRequest: () -> Unit,
    onEntryForgotten: (String) -> Unit,
) {
    val repository: MemoryRepository = koinInject()
    val settingsStore: SettingsStore = koinInject()
    val toaster = LocalToaster.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    var failed by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    // 刚点过的词当场变灰，不用等下一轮检索才看出效果
    val blocked = remember { mutableStateListOf<String>() }

    ModalBottomSheet(onDismissRequest = onDismissRequest) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text(
                text = stringResource(R.string.chat_message_recall_title),
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = stringResource(R.string.chat_message_recall_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (remaining.isEmpty()) {
                Text(
                    text = stringResource(R.string.chat_message_recall_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            remaining.forEach { item ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Row {
                            Text(
                                text = item.entry.date.toString().substringAfter('-'),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(top = 3.dp),
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = item.entry.text,
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.weight(1f),
                            )
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            item.cosine?.let { cosine ->
                                Text(
                                    text = stringResource(
                                        R.string.chat_message_recall_trace_cosine,
                                        formatCosine(cosine),
                                    ),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Spacer(Modifier.width(8.dp))
                            }
                            FlowRow(
                                modifier = Modifier.weight(1f),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                item.matched.forEach { word ->
                                    val muted = word in blocked
                                    Text(
                                        text = word,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (muted) {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        } else {
                                            MaterialTheme.colorScheme.onSecondaryContainer
                                        },
                                        modifier = Modifier
                                            .background(
                                                color = if (muted) {
                                                    MaterialTheme.colorScheme.surfaceVariant
                                                } else {
                                                    MaterialTheme.colorScheme.secondaryContainer
                                                },
                                                shape = RoundedCornerShape(6.dp),
                                            )
                                            .clickable(enabled = !muted) {
                                                scope.launch {
                                                    settingsStore.update { current ->
                                                        if (word in current.recallFillerWords) {
                                                            current
                                                        } else {
                                                            current.copy(
                                                                recallFillerWords = current.recallFillerWords + word,
                                                            )
                                                        }
                                                    }
                                                    blocked += word
                                                    toaster.show(
                                                        resources.getString(
                                                            R.string.chat_message_recall_trace_muted,
                                                            word,
                                                        ),
                                                        type = ToastType.Success,
                                                    )
                                                }
                                            }
                                            .padding(horizontal = 7.dp, vertical = 3.dp),
                                    )
                                }
                            }
                        }
                    }
                    IconButton(
                        onClick = {
                            if (busy) return@IconButton
                            busy = true
                            scope.launch {
                                val lines = MemoryRecall.removeEntries(
                                    repository = repository,
                                    memoryId = memoryId,
                                    texts = setOf(item.entry.text),
                                )
                                busy = false
                                if (lines.isEmpty()) {
                                    // 版本冲突或者文件里已经没这行了：如实说没删成，不假装成功
                                    failed = true
                                } else {
                                    failed = false
                                    remaining.remove(item)
                                    onRemove(item, lines)
                                    // 历史里的留档一起清掉：否则下一轮又把这条还原给模型，等于没删
                                    onEntryForgotten(item.entry.text)
                                }
                            }
                        },
                        enabled = !busy,
                    ) {
                        Icon(
                            imageVector = HugeIcons.Delete01,
                            contentDescription = stringResource(R.string.chat_message_recall_delete),
                            modifier = Modifier.size(20.dp),
                            tint = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
            lastRemoval?.let { (item, lines) ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(R.string.chat_message_recall_deleted),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(
                        onClick = {
                            if (busy) return@TextButton
                            busy = true
                            scope.launch {
                                MemoryRecall.restoreEntries(repository, memoryId, lines)
                                busy = false
                                remaining.add(0, item)
                                onRestore()
                            }
                        },
                    ) {
                        Text(stringResource(R.string.chat_message_recall_undo))
                    }
                }
            }
            if (failed) {
                Text(
                    text = stringResource(R.string.chat_message_recall_failed),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

private fun formatCosine(value: Double): String =
    String.format(Locale.ROOT, "%.2f", value)
