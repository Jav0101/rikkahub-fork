package me.rerere.rikkahub.ui.pages.assistant.detail

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.launch
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.ScheduledMessage
import me.rerere.rikkahub.data.ai.ScheduledMessageScheduler
import me.rerere.rikkahub.data.ai.ScheduledMessageStore
import me.rerere.rikkahub.data.ai.WEATHER_CITIES
import me.rerere.rikkahub.data.ai.dndWindow
import me.rerere.rikkahub.data.ai.parseWeatherPlace
import me.rerere.rikkahub.data.ai.weatherPlaceLabel
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.repository.memoryId
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.components.ui.switchItem
import me.rerere.rikkahub.ui.theme.CustomColors
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject
import org.koin.core.parameter.parametersOf

@Composable
fun AssistantProactivePage(id: String) {
    val vm: AssistantDetailVM = koinViewModel(
        parameters = {
            parametersOf(id)
        }
    )
    val assistant by vm.assistant.collectAsStateWithLifecycle()
    val settings by vm.settings.collectAsStateWithLifecycle()
    // 同一记忆库里的助手共用这一整套设置：改一个，其余的跟着变
    val sharedLibrary = settings.assistants.count { it.memoryId == assistant.memoryId } > 1
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()

    Scaffold(
        topBar = {
            LargeFlexibleTopAppBar(
                title = { Text(stringResource(R.string.proactive_title)) },
                navigationIcon = { BackButton() },
                scrollBehavior = scrollBehavior,
                colors = CustomColors.topBarColors,
            )
        },
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = CustomColors.topBarColors.containerColor,
    ) { innerPadding ->
        ProactiveContent(
            innerPadding = innerPadding,
            assistant = assistant,
            sharedLibrary = sharedLibrary,
            onUpdate = { vm.update(it) },
        )
    }
}

@Composable
private fun ProactiveContent(
    innerPadding: PaddingValues,
    assistant: Assistant,
    sharedLibrary: Boolean,
    onUpdate: (Assistant) -> Unit,
) {
    val backgroundRestricted = rememberBackgroundRestricted()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp)
            .padding(innerPadding)
            .padding(bottom = 16.dp)
            .imePadding(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = stringResource(R.string.proactive_desc),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        // 同一记忆库共用的说明：改这里的开关等于改整库，不说清楚会让人以为只影响当前助手
        if (sharedLibrary) {
            Text(
                text = stringResource(R.string.proactive_shared_library),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        CardGroup {
            switchItem(
                checked = assistant.enableProactiveMessage,
                onCheckedChange = { onUpdate(assistant.copy(enableProactiveMessage = it)) },
                supportingContent = { Text(stringResource(R.string.proactive_enable_desc)) },
                headlineContent = { Text(stringResource(R.string.proactive_enable)) },
            )
        }

        // 系统把这个应用限制在后台时，JobScheduler 会拒绝派发任何任务，界面上看起来就是
        // "开了但永远不响"。这行提示比让用户以为功能坏了强
        if (assistant.enableProactiveMessage && backgroundRestricted) {
            BackgroundRestrictedCard()
        }

        if (assistant.enableProactiveMessage) {
            IntervalCard(assistant = assistant, onUpdate = onUpdate)
            CardGroup {
                switchItem(
                    checked = assistant.proactiveIncludeUsage,
                    onCheckedChange = { onUpdate(assistant.copy(proactiveIncludeUsage = it)) },
                    headlineContent = { Text(stringResource(R.string.proactive_usage_title)) },
                    supportingContent = { Text(stringResource(R.string.proactive_usage_desc)) },
                )
            }
            WeatherCard(assistant = assistant, onUpdate = onUpdate)
            DndCard(assistant = assistant, onUpdate = onUpdate)
        }
        // 放在随机主动消息的开关外面：定时纸条是独立能力，随机那条关着也能用
        ScheduledMessageCard(assistant = assistant, onUpdate = onUpdate)
    }
}

/**
 * 定时纸条的开关与待发清单。
 *
 * 清单按记忆库展示，不是按助手：纸条本来就会投到这个库里最近活跃的那个窗口，
 * 只显示"本助手的"会让人以为没排上。
 */
@Composable
private fun ScheduledMessageCard(assistant: Assistant, onUpdate: (Assistant) -> Unit) {
    val store: ScheduledMessageStore = koinInject()
    val scheduler: ScheduledMessageScheduler = koinInject()
    val scope = rememberCoroutineScope()
    var pending by remember(assistant.memoryId) { mutableStateOf<List<ScheduledMessage>>(emptyList()) }
    var reload by remember { mutableIntStateOf(0) }

    LaunchedEffect(assistant.memoryId, reload) {
        pending = store.ofMemory(assistant.memoryId)
    }

    CardGroup {
        switchItem(
            checked = assistant.enableScheduledMessage,
            onCheckedChange = { onUpdate(assistant.copy(enableScheduledMessage = it)) },
            // 记忆关着时投递没有落脚点：宁可明说，也不要让人打开开关等半天没动静
            enabled = assistant.enableMemory,
            headlineContent = { Text(stringResource(R.string.proactive_scheduled_title)) },
            supportingContent = {
                Text(
                    stringResource(
                        if (assistant.enableMemory) {
                            R.string.proactive_scheduled_desc
                        } else {
                            R.string.proactive_scheduled_need_memory
                        }
                    )
                )
            },
        )
    }

    if (pending.isEmpty()) {
        CardGroup {
            item(headlineContent = { Text(stringResource(R.string.proactive_scheduled_empty)) })
        }
        return
    }

    CardGroup {
        pending.forEach { message ->
            item(
                headlineContent = {
                    Text(Instant.ofEpochMilli(message.dueAtMs).atZone(ZoneId.systemDefault()).format(SCHEDULED_STAMP))
                },
                supportingContent = {
                    Text(
                        text = message.note,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                trailingContent = {
                    TextButton(
                        onClick = {
                            scope.launch {
                                scheduler.cancel(message.id)
                                store.remove(message.id)
                                reload++
                            }
                        }
                    ) {
                        Text(stringResource(R.string.cancel))
                    }
                },
            )
        }
    }
}

private val SCHEDULED_STAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("M月d日 HH:mm")

@Composable
private fun IntervalCard(assistant: Assistant, onUpdate: (Assistant) -> Unit) {
    // 输入框自己维护文本，避免"清空重输"时被判成非法值又填回去
    var minText by rememberSaveable(assistant.id) {
        mutableStateOf(assistant.proactiveIntervalMinutes.toString())
    }
    var maxText by rememberSaveable(assistant.id) {
        mutableStateOf(assistant.proactiveIntervalMaxMinutes.toString())
    }
    val minValue = minText.toIntOrNull()
    val maxValue = maxText.toIntOrNull()
    // 只拦两种会让人以为开了却什么都不发生的情况：非正数、下限大于上限
    val invalid = minValue == null || maxValue == null || minValue <= 0 || maxValue < minValue

    CardGroup {
        formItem(
            headlineContent = { Text(stringResource(R.string.proactive_interval)) },
            supportingContent = {
                Text(
                    text = if (invalid) {
                        stringResource(R.string.proactive_interval_invalid)
                    } else {
                        stringResource(R.string.proactive_interval_desc)
                    },
                    color = if (invalid) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            },
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                IntervalField(
                    value = minText,
                    onValueChange = {
                        minText = it
                        it.toIntOrNull()?.takeIf { value -> value > 0 }?.let { value ->
                            onUpdate(assistant.copy(proactiveIntervalMinutes = value))
                        }
                    },
                )
                Text("~")
                IntervalField(
                    value = maxText,
                    onValueChange = {
                        maxText = it
                        it.toIntOrNull()?.takeIf { value -> value > 0 }?.let { value ->
                            onUpdate(assistant.copy(proactiveIntervalMaxMinutes = value))
                        }
                    },
                )
                Text(
                    text = stringResource(R.string.proactive_unit_minutes),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
    }
}

@Composable
private fun IntervalField(value: String, onValueChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = { raw -> onValueChange(raw.filter { it.isDigit() }.take(5)) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        modifier = Modifier.width(96.dp),
    )
}

@Composable
private fun DndCard(assistant: Assistant, onUpdate: (Assistant) -> Unit) {
    var editingStart by remember { mutableStateOf<Boolean?>(null) }
    val window = assistant.dndWindow()
    val start = window?.first ?: LocalTime.of(23, 0)
    val end = window?.second ?: LocalTime.of(8, 0)

    CardGroup {
        item(
            onClick = { editingStart = true },
            headlineContent = { Text(stringResource(R.string.proactive_dnd_start)) },
            trailingContent = {
                Text(
                    text = formatTime(start),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.primary,
                )
            },
        )
        item(
            onClick = { editingStart = false },
            headlineContent = { Text(stringResource(R.string.proactive_dnd_end)) },
            supportingContent = { Text(stringResource(R.string.proactive_dnd_desc)) },
            trailingContent = {
                Text(
                    text = formatTime(end),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.primary,
                )
            },
        )
    }

    editingStart?.let { isStart ->
        DndTimeDialog(
            initial = if (isStart) start else end,
            onDismiss = { editingStart = null },
            onConfirm = { picked ->
                onUpdate(
                    if (isStart) {
                        assistant.copy(proactiveDndStart = formatTime(picked))
                    } else {
                        assistant.copy(proactiveDndEnd = formatTime(picked))
                    }
                )
            },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DndTimeDialog(initial: LocalTime, onDismiss: () -> Unit, onConfirm: (LocalTime) -> Unit) {
    val state = rememberTimePickerState(
        initialHour = initial.hour,
        initialMinute = initial.minute,
        is24Hour = true,
    )
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(
                onClick = {
                    onConfirm(LocalTime.of(state.hour, state.minute))
                    onDismiss()
                }
            ) {
                Text(stringResource(R.string.confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel))
            }
        },
        text = { TimePicker(state = state) },
    )
}

private fun formatTime(time: LocalTime): String =
    "%02d:%02d".format(time.hour, time.minute)

/**
 * 系统是否限制了这个应用的后台运行。
 *
 * ColorOS / MIUI 这类系统在用户从最近任务划掉应用后会把 `RUN_ANY_IN_BACKGROUND` 设成
 * ignore，JobScheduler 的隐式约束 `readyNotRestrictedInBg` 随即变成 false，主动消息的
 * 定时任务就再也不会被派发——进程活着、约束满足都没用。切回前台会解除，所以每次回到
 * 这个页面都重新读一次。
 */
@Composable
private fun rememberBackgroundRestricted(): Boolean {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var restricted by remember { mutableStateOf(context.isBackgroundRestricted()) }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                restricted = context.isBackgroundRestricted()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    return restricted
}

private fun Context.isBackgroundRestricted(): Boolean =
    getSystemService(ActivityManager::class.java)?.isBackgroundRestricted == true

@Composable
private fun BackgroundRestrictedCard() {
    val context = LocalContext.current
    CardGroup {
        item(
            onClick = {
                val intent = Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", context.packageName, null),
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                runCatching { context.startActivity(intent) }
            },
            headlineContent = {
                Text(
                    text = stringResource(R.string.proactive_restricted_title),
                    color = MaterialTheme.colorScheme.error,
                )
            },
            supportingContent = { Text(stringResource(R.string.proactive_restricted_desc)) },
        )
    }
}

/**
 * 主动消息附带天气。
 *
 * 开关只是「允许带」，具体这一次带不带还要过频率闸门（每 3 小时、每天 3 次），
 * 那道闸门在发消息的链路里判断，这里只管配置。
 *
 * 地点给模型看的结果里不会出现地名：选择城市只是在本机换算成坐标拿去查天气。
 */
@Composable
private fun WeatherCard(assistant: Assistant, onUpdate: (Assistant) -> Unit) {
    var picking by remember { mutableStateOf(false) }
    CardGroup {
        switchItem(
            checked = assistant.proactiveWeather,
            onCheckedChange = { onUpdate(assistant.copy(proactiveWeather = it)) },
            headlineContent = { Text(stringResource(R.string.proactive_weather_title)) },
            supportingContent = { Text(stringResource(R.string.proactive_weather_desc)) },
        )
        if (assistant.proactiveWeather) {
            item(
                onClick = { picking = true },
                headlineContent = { Text(stringResource(R.string.proactive_weather_place)) },
                supportingContent = { Text(stringResource(R.string.proactive_weather_limits)) },
                trailingContent = {
                    Text(
                        text = weatherPlaceLabel(assistant.proactiveWeatherPlace)
                            ?: stringResource(R.string.proactive_weather_unset),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.primary,
                    )
                },
            )
        }
    }

    if (picking) {
        WeatherPlaceDialog(
            onDismiss = { picking = false },
            onPick = { place ->
                onUpdate(assistant.copy(proactiveWeatherPlace = place))
                picking = false
            },
        )
    }
}

/** 选城市：内置表 + 手输经纬度。不走地理编码接口（那个实测要四秒，还多一次可能失败的网络请求） */
@Composable
private fun WeatherPlaceDialog(onDismiss: () -> Unit, onPick: (String) -> Unit) {
    var query by remember { mutableStateOf("") }
    var manual by remember { mutableStateOf("") }
    val cities = remember(query) {
        val q = query.trim()
        if (q.isEmpty()) {
            WEATHER_CITIES
        } else {
            WEATHER_CITIES.filter { it.name.contains(q) || it.key.contains(q, ignoreCase = true) }
        }
    }
    val manualPlace = parseWeatherPlace(manual)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.proactive_weather_pick)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text(stringResource(R.string.proactive_weather_search)) },
                )
                LazyColumn(modifier = Modifier.heightIn(max = 200.dp)) {
                    items(cities, key = { it.key }) { city ->
                        TextButton(
                            onClick = { onPick(city.key) },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(text = city.name)
                        }
                    }
                }
                OutlinedTextField(
                    value = manual,
                    onValueChange = { manual = it },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.proactive_weather_manual)) },
                    supportingText = {
                        Text(
                            text = if (manual.isNotBlank() && manualPlace == null) {
                                stringResource(R.string.proactive_weather_manual_invalid)
                            } else {
                                stringResource(R.string.proactive_weather_manual_hint)
                            },
                        )
                    },
                    isError = manual.isNotBlank() && manualPlace == null,
                )
                if (manualPlace != null) {
                    TextButton(
                        onClick = { onPick(manual.trim()) },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(stringResource(R.string.confirm))
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel))
            }
        },
    )
}
