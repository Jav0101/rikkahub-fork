package me.rerere.rikkahub.ui.components.message

import android.content.ClipData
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
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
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
 * 消息下方的「召回 N」入口：点开是本轮召回的记忆，可以逐条删。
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
) {
    val entries = remember(message.recallSnapshot) {
        MemoryRecall.decodeSnapshot(message.recallSnapshot)
    }
    val trace = remember(message.recallTrace) { RecallTrace.decode(message.recallTrace) }
    var showSheet by remember { mutableStateOf(false) }
    // 删掉的状态挂在入口这一层，而不是面板里：面板关掉再打开时不能又冒出已经删过的条目，
    // 但快照本身不改——它记的是"当时召回了什么"，事后被删是另一回事
    val remaining = remember(message.id) {
        mutableStateListOf<RecallEntry>().apply { addAll(entries) }
    }
    var lastRemoval by remember(message.id) { mutableStateOf<Pair<RecallEntry, List<String>>?>(null) }

    // 没有助手就不知道该删哪个库（全局共享还是助手隔离），宁可不显示也不要删错地方。
    // 没有快照的老消息同样不显示入口。判断放在 remember 之后，重组时槽位对得上
    if (entries.isEmpty() || assistant == null) return

    Text(
        text = stringResource(R.string.chat_message_recall_entry, remaining.size),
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
            trace = trace,
            lastRemoval = lastRemoval,
            onRemove = { entry, lines -> lastRemoval = entry to lines },
            onRestore = { lastRemoval = null },
            onDismissRequest = { showSheet = false },
        )
    }
}

@Composable
private fun ChatMessageRecallSheet(
    memoryId: String,
    remaining: SnapshotStateList<RecallEntry>,
    trace: RecallTrace?,
    lastRemoval: Pair<RecallEntry, List<String>>?,
    onRemove: (RecallEntry, List<String>) -> Unit,
    onRestore: () -> Unit,
    onDismissRequest: () -> Unit,
) {
    val repository: MemoryRepository = koinInject()
    val scope = rememberCoroutineScope()
    var failed by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }

    ModalBottomSheet(onDismissRequest = onDismissRequest) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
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
            RecallTraceSection(trace = trace)
            if (remaining.isEmpty()) {
                Text(
                    text = stringResource(R.string.chat_message_recall_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            remaining.forEach { entry ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = entry.date.toString(),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = entry.text,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                    IconButton(
                        onClick = {
                            if (busy) return@IconButton
                            busy = true
                            scope.launch {
                                val lines = MemoryRecall.removeEntries(
                                    repository = repository,
                                    memoryId = memoryId,
                                    texts = setOf(entry.text),
                                )
                                busy = false
                                if (lines.isEmpty()) {
                                    // 版本冲突或者文件里已经没这行了：如实说没删成，不假装成功
                                    failed = true
                                } else {
                                    failed = false
                                    remaining.remove(entry)
                                    onRemove(entry, lines)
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
            lastRemoval?.let { (entry, lines) ->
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
                                remaining.add(0, entry)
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

/**
 * 打分明细：这一轮从多少条里挑的、每条被哪几个词勾出来、语义有多像。
 *
 * 只留这两样，因为它们是仅有的两个能自己拧的旋钮：命中词对应陪衬词表，余弦对应底闸。
 * 点一下命中词就把它拉黑，下一轮起不再参与匹配——踢误召比看懂公式有用。
 */
@Composable
private fun RecallTraceSection(trace: RecallTrace?) {
    if (trace == null) return
    val settingsStore: SettingsStore = koinInject()
    val toaster = LocalToaster.current
    val resources = LocalResources.current
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var copied by remember(trace) { mutableStateOf(false) }
    // 刚点过的词当场变灰，不用等下一轮检索才看出效果
    val blocked = remember(trace) { mutableStateListOf<String>() }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = stringResource(
                    R.string.chat_message_recall_trace_summary,
                    trace.candidates,
                    trace.entries.size,
                ),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            TextButton(
                onClick = {
                    scope.launch {
                        clipboard.setClipEntry(
                            ClipEntry(ClipData.newPlainText("recall-trace", clipboardText(trace)))
                        )
                        copied = true
                    }
                },
            ) {
                Text(
                    stringResource(
                        if (copied) {
                            R.string.chat_message_recall_trace_copied
                        } else {
                            R.string.chat_message_recall_trace_copy
                        }
                    )
                )
            }
        }

        trace.entries.forEach { entry ->
            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = entry.date.substringAfter('-'),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = entry.text,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f),
                    )
                    entry.cosine?.let { cosine ->
                        Text(
                            text = stringResource(
                                R.string.chat_message_recall_trace_cosine,
                                formatCosine(cosine),
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                if (entry.matched.isNotEmpty()) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        entry.matched.forEach { word ->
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
        }

        Text(
            text = stringResource(R.string.chat_message_recall_trace_hint),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** 明细导出成纯文本，方便贴到别处对照 */
private fun clipboardText(trace: RecallTrace): String = buildString {
    append("从 ${trace.candidates} 条候选里选了 ${trace.entries.size} 条")
    trace.entries.forEach { entry ->
        append('\n').append(entry.date).append(' ').append(entry.text)
        if (entry.matched.isNotEmpty()) {
            append(" ｜ 命中 ").append(entry.matched.joinToString(" "))
        }
        entry.cosine?.let { append(" ｜ 语义 ").append(formatCosine(it)) }
    }
}

private fun formatCosine(value: Double): String =
    String.format(Locale.ROOT, "%.2f", value)
