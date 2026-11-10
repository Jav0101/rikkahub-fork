package me.rerere.rikkahub.data.repository

import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant

/**
 * 全局记忆下，整理策略是整库共享的，不是每个助手各管一份。
 *
 * 「自动做梦」决定这个库要不要在后台自动整理，「参考人设」决定整理时用不用各自的角色设定。
 * 两者都只作用在记忆库上，却按助手存：同一个库里的助手状态不一致时，页面看着像关了，
 * 实际别的助手还在跑（或者反过来，看着开了却永远轮不到自己那块）。
 * 所以只要两个助手落到同一个记忆库，就把这两项对齐。
 *
 * 私有记忆库的 id 只属于自己，分组后每组只有一个人，天然不受影响。
 *
 * 旧数据里可能已经是一个开一个关。这里取「有一个开着就算开」：这两项本来就在按库生效，
 * 关掉一个并不会真的让整库停下来，取并集才不会把一个正在工作的行为悄悄关掉。
 *
 * 「定时纸条」同理，而且更强：纸条本身就会投到库里的任意一个助手名下，
 * 开关要是各存一份，"谁开了算数"根本没法解释。
 */
internal fun Settings.withUnifiedMemoryPolicy(): Settings {
    val policies = assistants.groupBy { it.memoryId }
        .filterValues { it.size > 1 }
        .mapValues { (_, group) ->
            MemoryPolicy(
                autoConsolidate = group.any { it.autoConsolidateMemory },
                withPersona = group.any { it.consolidateWithPersona },
                scheduled = group.any { it.enableScheduledMessage },
            )
        }
    if (policies.isEmpty()) return this
    return copy(
        assistants = assistants.map { assistant ->
            val policy = policies[assistant.memoryId] ?: return@map assistant
            assistant.copy(
                autoConsolidateMemory = policy.autoConsolidate,
                consolidateWithPersona = policy.withPersona,
                enableScheduledMessage = policy.scheduled,
            )
        }
    )
}

/** 整库共享的那几项 */
private data class MemoryPolicy(
    val autoConsolidate: Boolean,
    val withPersona: Boolean,
    val scheduled: Boolean,
)

/**
 * 用户改动某个助手的整理开关时，把改动同步给同一个记忆库里的其他助手。
 *
 * 只同步改动过的那一项：打开「参考人设」不该顺手把别人的「自动做梦」也翻掉。
 *
 * 刚切进全局记忆（或刚把记忆打开）时不反向覆盖：跟随库里已有的设置。
 * 否则一个助手的旧值会在切进共享库的瞬间把整库的策略翻过来，比状态不一致更难理解。
 */
internal fun Settings.withSharedMemoryPolicy(updated: Assistant): Settings {
    val old = assistants.firstOrNull { it.id == updated.id }
        ?: return copy(assistants = assistants.map { if (it.id == updated.id) updated else it })
    val replaced = assistants.map { if (it.id == updated.id) updated else it }
    val siblings = replaced.filter { it.id != updated.id && it.memoryId == updated.memoryId }
    if (siblings.isEmpty()) return copy(assistants = replaced)

    val joined = updated.useGlobalMemory && updated.enableMemory &&
        (!old.useGlobalMemory || !old.enableMemory)
    if (joined) {
        // 库里已经有人：新来的跟随现成策略；一个都没有（自己是第一个）就保留自己的值
        val source = siblings.firstOrNull { it.enableMemory } ?: siblings.first()
        return copy(
            assistants = replaced.map {
                if (it.id == updated.id) {
                    it.copy(
                        autoConsolidateMemory = source.autoConsolidateMemory,
                        consolidateWithPersona = source.consolidateWithPersona,
                        enableScheduledMessage = source.enableScheduledMessage,
                    )
                } else {
                    it
                }
            }
        )
    }

    val autoChanged = old.autoConsolidateMemory != updated.autoConsolidateMemory
    val personaChanged = old.consolidateWithPersona != updated.consolidateWithPersona
    val scheduledChanged = old.enableScheduledMessage != updated.enableScheduledMessage
    if (!autoChanged && !personaChanged && !scheduledChanged) return copy(assistants = replaced)

    return copy(
        assistants = replaced.map { assistant ->
            when {
                assistant.id == updated.id -> assistant
                assistant.memoryId != updated.memoryId -> assistant
                else -> assistant.copy(
                    autoConsolidateMemory = if (autoChanged) {
                        updated.autoConsolidateMemory
                    } else {
                        assistant.autoConsolidateMemory
                    },
                    consolidateWithPersona = if (personaChanged) {
                        updated.consolidateWithPersona
                    } else {
                        assistant.consolidateWithPersona
                    },
                    enableScheduledMessage = if (scheduledChanged) {
                        updated.enableScheduledMessage
                    } else {
                        assistant.enableScheduledMessage
                    },
                )
            }
        }
    )
}
