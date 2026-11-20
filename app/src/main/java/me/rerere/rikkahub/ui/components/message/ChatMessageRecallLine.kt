package me.rerere.rikkahub.ui.components.message

import android.content.ClipData
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import me.rerere.ai.ui.UIMessage
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.MemoryRecall
import me.rerere.rikkahub.data.ai.RecallEntry
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.memoryId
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
            trace = message.recallTrace,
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
    trace: String?,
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
 * 打分明细：默认折叠，展开后是等宽多行文本，可以整段复制。
 *
 * 放在条目列表上方而不是塞进每一条里——明细回答的是「这一轮怎么选出这三条的」，
 * 属于整轮的上下文，拆散了反而读不出因果。用等宽字体是为了让分数列能对上。
 */
@Composable
private fun RecallTraceSection(trace: String?) {
    if (trace.isNullOrBlank()) return
    var expanded by remember(trace) { mutableStateOf(false) }
    var copied by remember(trace) { mutableStateOf(false) }
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(
                if (expanded) {
                    R.string.chat_message_recall_trace_hide
                } else {
                    R.string.chat_message_recall_trace_show
                }
            ),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier
                .weight(1f)
                .clip(RoundedCornerShape(8.dp))
                .clickable { expanded = !expanded }
                .padding(vertical = 4.dp),
        )
        TextButton(
            onClick = {
                scope.launch {
                    clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("recall-trace", trace)))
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
    if (expanded) {
        SelectionContainer {
            Text(
                text = trace,
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}
