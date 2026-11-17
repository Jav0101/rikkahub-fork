package me.rerere.rikkahub.ui.pages.memory

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.MemoryConsolidationRun
import me.rerere.rikkahub.data.model.memoryTitleOf

/**
 * 一句话说明一次整理的结果。
 *
 * 两段按顺序拼：模型改了什么（含删掉的文件），以及有没有块因为读不到原对话被清掉。
 * 后一段是给「某天的块突然没了」留的线索——以前它不留任何痕迹
 */
@Composable
internal fun MemoryConsolidationRun.resultText(): String {
    if (error != null) return stringResource(R.string.assistant_page_memory_dream_failed, error)
    val updated = if (changedPaths.isNotEmpty() || deletedPaths.isNotEmpty()) {
        stringResource(
            R.string.assistant_page_memory_dream_updated,
            (changedPaths.map { titles[it] ?: memoryFileTitle(it) } +
                deletedPaths.map {
                    stringResource(R.string.assistant_page_memory_dream_removed, memoryFileTitle(it))
                }).joinToString(", "),
        )
    } else {
        null
    }
    val orphans = removedOrphanBlocks.takeIf { it.isNotEmpty() }?.let { names ->
        stringResource(
            R.string.assistant_page_memory_dream_orphans,
            names.size,
            names.joinToString(", ") { memoryFileTitle(it) },
        )
    }
    return listOfNotNull(updated, orphans).joinToString("\n").ifEmpty {
        stringResource(R.string.assistant_page_memory_dream_no_changes)
    }
}

// 删掉的文件读不到标题，从文件名推
private fun memoryFileTitle(path: String): String = memoryTitleOf(path.substringAfterLast('/').removeSuffix(".md"))
