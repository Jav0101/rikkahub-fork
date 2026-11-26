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
 *
 * 主动消息现在也走同一条路：每个库一条倒计时，消息投给库里最近活跃的那个窗口，
 * 由那个窗口的助手开口。既然是"整库共用一个节奏"，开关、间隔、免打扰、带不带用量和天气
 * 就只能存一份——同步成一样的，改哪个都等于改整库。
 */
internal fun Settings.withUnifiedMemoryPolicy(): Settings {
    val policies = assistants.groupBy { it.memoryId }
        .filterValues { it.size > 1 }
        .mapValues { (_, group) ->
            MemoryPolicy(
                autoConsolidate = group.any { it.autoConsolidateMemory },
                withPersona = group.any { it.consolidateWithPersona },
                scheduled = group.any { it.enableScheduledMessage },
                // 有一个人开着就算开；参数跟着那个开着的人走，否则关掉的那个会把大家的间隔改掉
                proactive = (group.firstOrNull { it.enableProactiveMessage } ?: group.first()).proactivePolicy(),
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
            ).withProactivePolicy(policy.proactive)
        }
    )
}

/** 整库共享的那几项 */
private data class MemoryPolicy(
    val autoConsolidate: Boolean,
    val withPersona: Boolean,
    val scheduled: Boolean,
    val proactive: ProactivePolicy,
)

/**
 * 主动消息里整库共用的那几项。
 *
 * 天气额度和上次查询时间（`proactiveWeatherLastAt/Day/Count`）不在里面：它们是运行状态，
 * 跟着谁开口就记在谁身上，同步过去反而会让一次发送把别人的额度也清掉。
 */
internal data class ProactivePolicy(
    val enabled: Boolean,
    val minMinutes: Int,
    val maxMinutes: Int,
    val dndStart: String,
    val dndEnd: String,
    val includeUsage: Boolean,
    val weather: Boolean,
    val weatherPlace: String,
)

internal fun Assistant.proactivePolicy() = ProactivePolicy(
    enabled = enableProactiveMessage,
    minMinutes = proactiveIntervalMinutes,
    maxMinutes = proactiveIntervalMaxMinutes,
    dndStart = proactiveDndStart,
    dndEnd = proactiveDndEnd,
    includeUsage = proactiveIncludeUsage,
    weather = proactiveWeather,
    weatherPlace = proactiveWeatherPlace,
)

internal fun Assistant.withProactivePolicy(policy: ProactivePolicy) = copy(
    enableProactiveMessage = policy.enabled,
    proactiveIntervalMinutes = policy.minMinutes,
    proactiveIntervalMaxMinutes = policy.maxMinutes,
    proactiveDndStart = policy.dndStart,
    proactiveDndEnd = policy.dndEnd,
    proactiveIncludeUsage = policy.includeUsage,
    proactiveWeather = policy.weather,
    proactiveWeatherPlace = policy.weatherPlace,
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
                    ).withProactivePolicy(source.proactivePolicy())
                } else {
                    it
                }
            }
        )
    }

    val autoChanged = old.autoConsolidateMemory != updated.autoConsolidateMemory
    val personaChanged = old.consolidateWithPersona != updated.consolidateWithPersona
    val scheduledChanged = old.enableScheduledMessage != updated.enableScheduledMessage
    // 主动消息一整组一起搬：开关、间隔、免打扰、用量、天气本来就得保持一致，
    // 逐项比对没有意义，改哪一项都是"这套设置变了"
    val proactiveChanged = old.proactivePolicy() != updated.proactivePolicy()
    if (!autoChanged && !personaChanged && !scheduledChanged && !proactiveChanged) {
        return copy(assistants = replaced)
    }

    return copy(
        assistants = replaced.map { assistant ->
            when {
                assistant.id == updated.id -> assistant
                assistant.memoryId != updated.memoryId -> assistant
                else -> {
                    val synced = assistant.copy(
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
                    if (proactiveChanged) synced.withProactivePolicy(updated.proactivePolicy()) else synced
                }
            }
        }
    )
}
