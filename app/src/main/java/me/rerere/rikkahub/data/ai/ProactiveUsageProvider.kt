package me.rerere.rikkahub.data.ai

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.pm.PackageManager
import java.time.ZonedDateTime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.ai.tools.local.computeForegroundTime
import me.rerere.rikkahub.data.ai.tools.local.resolveAppName
import me.rerere.rikkahub.data.ai.tools.local.resolveLauncherPackages
import me.rerere.rikkahub.utils.hasUsageStatsPermission

/** 主动消息里带的一句"今天都在干什么"。拿不到权限时为 null，整段省略 */
data class ProactiveUsage(
    val totalMinutes: Long,
    val apps: List<AppUsage>,
    val foregroundApp: String?,
) {
    data class AppUsage(val name: String, val minutes: Long)
}

private const val TOP_APPS = 3
private const val FOREGROUND_LOOKBACK_MS = 15L * 60 * 1000

/**
 * 收集今日应用使用情况。
 *
 * 复用屏幕时间工具的口径（逐个前台/后台事件配对，排除桌面，息屏不计时），和设置里
 * "屏幕使用时间"看到的数字一致。没有 `PACKAGE_USAGE_STATS` 权限就直接返回 null，
 * 不弹申请——主动消息不值得为这个权限打断用户。
 */
internal suspend fun loadProactiveUsage(context: Context): ProactiveUsage? = withContext(Dispatchers.IO) {
    if (!context.hasUsageStatsPermission()) return@withContext null
    val manager = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
        ?: return@withContext null
    val pm = context.packageManager

    val now = System.currentTimeMillis()
    val dayStart = ZonedDateTime.now()
        .toLocalDate()
        .atStartOfDay(java.time.ZoneId.systemDefault())
        .toInstant()
        .toEpochMilli()

    // 今天零点到现在；凌晨刚过时窗口很短，算出来是空的就当作没有
    val foreground = computeForegroundTime(
        usageStatsManager = manager,
        startMs = dayStart,
        endMs = now,
        excludedPackages = resolveLauncherPackages(pm),
    )
    val apps = foreground.entries
        .filter { it.value > 0 }
        .sortedByDescending { it.value }
        .take(TOP_APPS)
        .map { ProactiveUsage.AppUsage(resolveAppName(pm, it.key), it.value / 60_000) }
        .filter { it.minutes > 0 }
    if (apps.isEmpty()) return@withContext null

    ProactiveUsage(
        totalMinutes = foreground.values.sum() / 60_000,
        apps = apps,
        foregroundApp = currentForegroundApp(context, manager, pm),
    )
}

/**
 * 当前正在前台的应用。
 *
 * 用最近 15 分钟的事件重放：最后一次"进入前台"之后没有对应的"退到后台"或息屏，就是它。
 * 一直拿不到（比如刚解锁还没打开任何应用）就返回 null。
 */
private fun currentForegroundApp(
    context: Context,
    manager: UsageStatsManager,
    pm: PackageManager,
): String? {
    val now = System.currentTimeMillis()
    val events = manager.queryEvents(now - FOREGROUND_LOOKBACK_MS, now)
    val event = UsageEvents.Event()
    var current: String? = null
    while (events.hasNextEvent()) {
        events.getNextEvent(event)
        when (event.eventType) {
            UsageEvents.Event.MOVE_TO_FOREGROUND -> current = event.packageName
            UsageEvents.Event.MOVE_TO_BACKGROUND ->
                if (event.packageName == current) current = null
            UsageEvents.Event.SCREEN_NON_INTERACTIVE -> current = null
        }
    }
    // 自己在前台的时候别报"正在用 RikkaHub"，那对模型没有意义
    if (current == null || current == context.packageName) return null
    return resolveAppName(pm, current)
}
