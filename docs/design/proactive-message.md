# 主动消息设计

> 状态：草案
> 前置：压缩块（`MemoryBlock`）、记忆整理（做梦）、recall
> 参考：`sue1231513/orangechat` 的 `ProactiveMessageService`

## 0. 一句话

开关打开后，每隔 N~M 分钟（随机）触发一次，用**和正常对话逐字节相同的 system + 历史**发一次请求，只在末尾多一条 user 指令。模型想说话就把回复存进对话并发通知，不想说话就回 `[PASS]`，什么都不留。

这样做的唯一理由：**只有末尾几十个 token 是新增的**，前面几万 token 全部命中提示词缓存。

## 1. 目标与非目标

### 目标

- 每隔 N~M 分钟（区间随机）触发一次，AI 自己决定说不说
- 请求前缀与正常对话完全一致，缓存命中
- 免打扰时段（跨零点）
- 不做任何节流：没有每日上限、没有最短发言间隔
- 说话这件事要克制：没有内容就 `[PASS]`

### 非目标（v1 明确不做）

- **静默判断**。周期到了就问一句，不看对话空不空（§4.1）。
- **保温缓存**。见 §9.5：两种 provider 都不需要，等接入 5 分钟 TTL 的 provider 再说。
- **前台服务常驻**。见 §4.4：WorkManager 就能活过进程死亡，不需要一直挂着通知。
- **工具调用**。主动消息不执行工具，模型发起工具调用就整条丢弃。
- **流式**。先拿到完整结果再落库；用户正开着这个对话时表现为"突然出现一条消息"。
- **设备事件触发**（切应用、亮屏）。橙瓣有，我们不做。
- **多对话**。一次只对"最近活跃的那个对话"发。

## 2. 请求形状

### 2.1 为什么不能照抄橙瓣

橙瓣的 `buildSystemPrompt` 把「距上次聊天多久 + 当前时间 + 定位 + 今日应用使用 TOP5 + 当前前台应用 + ## 主动消息触发」全部拼进 **system prompt 末尾**。

后果是主动消息的 system 和正常对话的 system 从第一个字节就分叉：

- 主动消息：全价 token，包括几万 token 的历史
- 而且它自己写了一套 `streamText + handleMessageChunk + 工具执行` 循环，绕开了 `ChatService`

橙瓣是 fork 早期版本，那时代码里还没有 `buildStep`。我们没有这个借口。

**正确形状压缩已经验证过了**：`ChatRequestFactory.generateCompressionSummary` 用 `buildStep(turn, messages)` 拿到和正常对话一模一样的 system，只在末尾追加指令。那行注释写得很清楚——「正常对话和压缩共用，二者的请求前缀必须一致才能命中提示词缓存」。

### 2.2 三段请求的形状

| 段 | 正常对话 | 压缩 | 主动消息 |
|---|---|---|---|
| system（人格 + 工具说明 + 记忆） | A | A | **A** |
| 历史消息 | H | H[0, end) | **H（全部）** |
| 末尾 user | 用户输入 | 压缩指令 | **主动指令** |
| 之后 | 生成回复 | 只取摘要 | 生成回复 |

A + H 完全相同 ⇒ 缓存命中，付费的只有最后那条指令和模型输出。

动态内容（当前时间、距她最后一条消息多久、应用使用）**全部放进最后那条指令**，不碰 system。这是整个设计的地基。

### 2.3 硬约束：请求必须以 user 结尾

不能"把历史原样发过去，让模型接着往下写"：

- Claude 会把以 assistant 结尾的请求当成 **prefill**，让模型续写**上一条回复**，而不是新开一条
- `buildStep` 末尾可能追加 recall 的 synthetic user 消息，位置也在历史之后

所以主动指令必须是最后一条 user 消息。这和压缩完全同构。

### 2.4 唯一的例外

计费里**不含缓存命中折扣**的 provider（典型是纯按量计费的中转站），保持前缀一致一点好处都没有，反而多付了历史那几万 token。这类 provider 上改用精简上下文更省——那是**故意放弃缓存**，不是规则失效。见 §10。

判断依据不是"是不是中转站"，而是"命中价是不是明显低于未命中价"。这个字段配在 `ProviderSetting` 上，不是配在助手上——同一个助手今天挂中转站、明天挂官网。

## 3. 请求（代码级）

### 3.1 方法

在 `ChatRequestFactory` 里加一个和 `generateCompressionSummary` 并列的方法：

```kotlin
suspend fun generateProactiveMessage(
    turn: ChatTurnContext,
    messages: List<UIMessage>,
    instruction: String,
): UIMessage {
    val (requestMessages, params) = buildStep(turn, messages)
    return withRetry(policy = turn.settings.retryPolicy()) {
        usageRecorder.wrap(
            providerManager.getProviderByType(turn.providerSetting),
            UsageTag(UsageSource.PROACTIVE, turn.assistant.id, turn.conversationId),
        ).generateText(
            providerSetting = turn.providerSetting,
            messages = requestMessages + UIMessage.user(instruction),
            params = params,
        )
    }
}
```

### 3.2 工具必须留着

**不能** `params.copy(tools = emptyList())`：

- `buildStep` 按 `turn.tools` 往 system 里写工具说明，去掉 params 里的 tools 而 system 还留着说明 → 模型会调一个不存在的工具
- 两处都去掉 → system 从工具说明那个位置就分叉，后面的记忆和历史全部不命中缓存

所以：**工具原样保留，指令里写"不要调用任何工具"，真发起了就整条丢弃**（不重试、不执行、不落库）。压缩已经是这个策略（`compressionSummaryOrNull` 遇到 tool call 就直接报错）。

### 3.3 参数：思考不要按请求切

- `maxTokens`：压到 800。压缩设成 null 是因为结构化摘要会被截断；主动消息本来就不该长，但有的中转站关不掉思考，得给思考 token 留出余量
- `reasoningLevel`：**原样继承助手的设置，不要在 ping 时强制关掉**

第二条是踩过的坑，值得写清楚。

代码里 `api.deepseek.com` 的思考是请求体参数，不碰 system：

```kotlin
"api.deepseek.com" -> {
    put("thinking", buildJsonObject { put("type", if (!level.isEnabled) "disabled" else "enabled") })
}
```

看起来改它不影响前缀。**但服务端如果把它实现成另一套 chat template，实际 token 序列就变了**——那等于换了一条前缀，而且是第 0 个 token 就分叉的那种。这时一次"关思考的 ping"要把整条上下文按未命中价重算：

| 做法 | 命中 | 未命中 | 合计（token 当量） |
|---|---|---|---|
| 完整上下文 + 跟随助手设置 | F | 0 | **F** |
| 完整上下文 + 强制关思考 | 0 | F × 50 | **50F** |

相差 50 倍。官方文档没写它到底怎么实现，赌不起。

**要省就把整个助手的思考关掉（聊天也一起关），要么就整段时间开着。** 不要在会话中间来回切。

## 4. 触发

### 4.1 周期触发，不看沉默

开关打开后，每 **N~M 分钟**触发一次（区间内随机取值），触发后重新进入下一个周期。不判断对话是否沉默、不判断用户是不是刚说过话、不判断上一条是谁发的。

不做静默判断的理由：等你 8 小时不说话本来就是小概率事件，为了它维护一套 `silentSince` / 重排 / "刚说完就触发"的判定，复杂度换不来几次请求。

真正管住"别烦人"的是模型自己的 `[PASS]`，以及你会直接关掉开关——不是代码里的节流。

### 4.2 随机间隔

固定间隔的节奏很快就会被察觉"它每整半小时说一句"。每次触发后重新在 `[N, M]` 里抽一个。

三个实现细节：

1. **不要存 `nextDue`。** WorkManager 的 `delay` 本身就是状态，到点执行、执行完再排下一次。存一份 deadline 只会多一个不一致的来源
2. **均匀分布就够。** 想更像人可以让短间隔概率略高（`N + (M-N) × u²`）——人开口的间隔是长尾，不是均匀
3. **不做上下限校验。** 面板允许填 `N = M = 1` 分钟，方便调试；只拦 `N > M` 和 `≤ 0`

### 4.3 调度器：WorkManager 自续期

WorkManager 依赖**已经在项目里**（`androidx.work:work-runtime-ktx` + `koin-androidx-workmanager`），只是一直没用。v1 是第一个。

```
enqueueUniqueWork("proactive:<assistantId>", REPLACE,
    OneTimeWorkRequest(delay = rand(N, M)))
```

Worker 每次执行完（无论说没说话），都再排一次。

- 被跳过（生成中、DND、整理中）→ 同样排下一次，不重试、不补发
- 设置里改了 N/M → 取消重排
- 关掉开关 → `cancelUniqueWork`

Worker 取依赖有两条路，项目里已经铺好了第一条：

- `startKoin { workManagerFactory() }` 已经写了，补一个 `Application : Configuration.Provider` 把 `WorkerFactory` 交给 WorkManager，就能用构造函数注入
- 不想动 Application 就在 worker 里 `KoinComponent` + `get()`，效果一样，只是依赖写在 `doWork()` 里

WorkManager 的 delay 是"至少"，Doze 下可能晚十几分钟甚至更久。对主动消息来说可以接受——晚到半小时总比不发好。

### 4.4 为什么不用前台服务常驻

常驻前台服务在这里没有存在理由：

- 它的用处是"进程活着，好每隔几分钟发一次请求"，而 WorkManager 自己就能活过进程死亡和重启
- 代价是一条常驻通知 + 一直占着 `dataSync` 的前台配额
- 进程一被杀就全停，反而更不可靠

**代价**：国产 ROM 的省电策略可能直接掐掉后台任务，需要在系统设置里给应用"允许后台活动"。这是这个方案唯一的软肋，得在验收时确认（§14）。

### 4.5 目标对话

在该助手的对话里，取「最后一条非主动消息」最新的那个。

附加约束（防呆）：

- 最后一条非主动消息在 3 天内，否则不发（给上周的对话发消息很怪）
- 对话没有被归档/删除
- 助手开启记忆时，记忆库不是正在整理的状态（见 §8.4）

### 4.6 免打扰

`start` / `end` 两个 LocalTime，支持跨零点（`23:00–08:00` 判定为 `now >= start || now < end`）。

落在区间内：**排到 DND 结束 + `rand(N, M)`**。

不排到结束那一刻：憋了一夜，醒来第一秒弹一条消息，比不发更糟。往后错一个间隔，正好接上正常节奏。

### 4.7 不设任何节流

没有每日上限、没有最短发言间隔、没有"连续未回应就闭嘴"。

量级自己心里有数就行：

| | 上限 |
|---|---|
| 请求数 | `24 × 60 / N`，N=M=1 时是 1440 次（调试用，别长时间开着） |
| 真正开口 | 每次触发都可能说，模型 PASS 的比例决定实际条数 |

成本见 §9：按 N=20 分钟算，官网 100k 上下文一天不到一分钱；中转站是每次全价，靠把 N 调大来控制。

## 5. 指令

### 5.1 模板（P0 实际实现）

```
[自动触发] 现在 10月31日 19:50（周六）。
距对方最后一条消息 47 分钟。
距你最后一次发言 2 小时 13 分。

你可以开口，也可以不开口。
- 想说什么就直接说，一到两句，不要铺垫
- 不要提这条消息是自动发的，不要复述上面的时间
- 没话说就只回 [PASS]

不要调用任何工具。
```

**两行时间必须分开写。** 合成一行「距最后一条消息 47 分钟」会骗到模型：最后一条经常是它自己刚回的那句，它会以为"对方刚说完"，于是选择不开口——恰好把要做的追问压掉了。

- 距**对方**最后一条：她多久没说话了
- 距**你**最后一次发言：你刚说过没有。主动消息也算在内，否则连着自言自语时它看不见自己上一条

任一方没有历史就整行省略。指令总长控制在 50 字上下：不少模型会照着输入的篇幅决定自己说多长，指令写长它就越回越长。

### 5.2 应用使用情况

复用 `ScreenTimeTool` 里的 `computeForegroundTime`（按前台/后台事件配对算真实前台时长，比 `queryAndAggregateUsageStats` 准）。

- 没有 `PACKAGE_USAGE_STATS` 权限 → 整段省略，不发权限申请
- 只取 TOP3，不取 TOP5（省 token，也够用）
- 前台应用单独一行

### 5.3 `[PASS]` 判定

```kotlin
fun UIMessage.proactiveReplyOrNull(): String? {
    if (getTools().isNotEmpty()) return null          // 发起了工具调用，整条丢掉
    val text = transformThinkTags(...).toText().trim() // 只有思考也算空
    if (text.isEmpty()) return null
    if (text.startsWith("[PASS]", ignoreCase = true)) return null
    return text
}
```

用前缀而不是等值：模型经常回 `[PASS]（没什么好说的）`。

空回复也当 PASS——否则会走进重试逻辑，白花钱。只有思考没有正文同理，`<think>` 剥掉之后就是空串。

## 6. 落库

### 6.1 只存 assistant 消息

**指令不落库。** 原因很具体：

`UIMessage.isSynthetic` 标了 `@Transient`，注释写着「该标记仅在内存中使用」。存进数据库再读出来，它就变成一条普通的用户消息，在聊天页明晃晃地显示出来。

要在 UI 里藏起来就得加一个持久化字段 + 渲染层过滤 + 阻止它参与 recall 取样 + 压缩块里把它剔掉——四处改动，而且压缩块里混进"今日微信 82 分钟"会污染记忆整理。

所以：**只存模型那句话，加一个持久化标记**：

```kotlin
// UIMessage 加字段，nodes 是 JSON，有默认值，不需要数据库迁移
val isProactive: Boolean = false
```

### 6.2 插入要防并发

生成期间用户可能发了新消息（`sendMessage` 会 `setJob(cancelPrevious = true)` 直接取消我们的任务，但存在"已经生成完、还没插入"的窗口）：

```kotlin
session.tryUpdate { latest ->
    if (latest.messageNodes.lastOrNull()?.id != expectedLastNodeId) null   // 期间有新消息，丢弃
    else latest.copy(messageNodes = latest.messageNodes + message.toMessageNode())
}
```

插入前再 check 一次 `!session.isGenerating`。

### 6.3 副作用

| 副作用 | 处理 |
|---|---|
| 连续两条 assistant（上一条回复 + 主动消息） | 不处理。Anthropic 会把连续同角色合并成一条；其余 provider 原样。用户已确认不管 |
| 压缩块里会带上这条消息 | 不处理。它本来就是对话的一部分，摘要当普通发言处理是对的 |
| 重新生成 | v1 在这条消息上隐藏"重新生成"入口（没有前置 user，语义不明） |
| 编辑/删除/分叉 | 正常可用 |
| 记忆整理 | **不调 `onTurnFinished`**。否则每次主动消息都触发一次整理，做梦会被刷爆——这是最容易踩的坑 |

### 6.4 通知

`NotificationUtil.notify` + 新渠道 `proactive`（IMPORTANCE_DEFAULT，可单独静音）。点击打开对应对话。

只在应用不在前台时发；在前台时消息直接出现在界面里，不再弹通知。

## 7. 一次触发的完整流程

```
WorkManager 到点
  ├─ 目标对话还在吗？最后一条非主动消息 < 3 天？
  ├─ 免打扰？→ 排到 DND 结束 + rand(N, M)，结束
  ├─ session.isGenerating / 消息队列非空 / 等工具审批？→ 跳过，排下一次
  ├─ 记忆库正在整理？→ 跳过，排下一次
  ↓
buildStep(turn, conversation.currentMessages)  // 与正常对话逐字节一致
  ↓
+ UIMessage.user(instruction)
  ↓
generateText（非流式）
  ↓
  ├─ [PASS] / 空 / tool call → 丢弃，排下一次
  └─ 有内容 → tryUpdate 插入 → 通知 → 排下一次
```

前台不拦：正开着这个对话也照发，否则没法调试。唯一的硬拦是"正在生成"，因为那是并发写同一个会话。

## 8. 和整理（做梦）的关系

### 8.1 现在已经是"压缩驱动"了

`ChatService:911` 压缩写完块之后调 `memoryConsolidationScheduler.onBlockCreated(conversation)`。调度器内部：

- `blocks >= 2` → 立刻整理
- 否则 → 排一个 **2 分钟空闲计时器**，期间每来一条新消息就重置

所以你设想的"压缩完成后自动发给后台整理"**不用改，它就是这个行为**。差的是那 2 分钟的等待。

### 8.2 不要去掉那 2 分钟

"压缩完立刻整理"会变差：

- 压缩经常发生在**你还聊着**的时候（上下文满了就压）
- 整理会重写记忆文件 → system prompt 里的记忆块一变 → **下一次正常对话的缓存从头断掉**
- 恰好是用户最可能马上再发一条的时刻

让它等 2 分钟、等你停下来，是对缓存更友好的选择。这也是它现在这么写的原因。

### 8.3 真正的冲突不是"抢时段"

两者没有共享锁，不会互相锁住。实际会发生的只有三件小事：

1. 两条请求同时跑，多一份 CPU/网络
2. 两个后台任务同时占位（WorkManager 任务不算前台服务，没有通知）
3. 主动消息请求读到的记忆可能是整理前的快照

第 3 点不用担心：记忆存在 Room 里，读写都是事务，不会读到写了一半的文件。最坏是这次用的旧记忆，不影响正确性。

### 8.4 会撞上的情况

| 情况 | 概率 | 处理 |
|---|---|---|
| 整理比预期慢（大记忆库 / 慢 provider） | 低 | 触发时查 `statusOf(memoryId).running`，在跑就跳过这一次 |
| 用户手动点"整理" | 任意时刻 | 同上 |
| 切后台时 `onAppHidden` 立刻开跑 | 常见 | 它 1 分钟内结束，主动消息最早也在 15 分钟后，撞不上 |

结论：**N_min ≥ 15 时基本不会冲突**（2 分钟空闲 + 1 分钟整理 = 3 分钟）。加一行 `running` 判断兜底就够了，不需要做互斥队列。

### 8.5 一个必须防的坑

主动消息插入后**绝对不能**调 `memoryConsolidationScheduler.onTurnFinished()`。

那会让做梦把"AI 自己说了句话"当成一轮新对话：每次主动消息都触发一次整理，每次整理重写记忆 → 每次 system 都变 → 缓存永远命中不了，同时账单爆炸。

## 9. 成本

### 9.1 单价

DeepSeek-V4.1-Flash（闲时，美元 / 1M token）：

| 项 | 单价 |
|---|---|
| 输入（缓存命中） | $0.003 |
| 输入（未命中） | $0.15 |
| 输出（含思考） | $0.60 |

命中是未命中的 **1/50**。高峰时段（工作日 UTC 01:00–04:00、06:00–10:00）整体 ×2，周末全天闲时。

### 9.2 一次请求多少钱

| 场景 | 上下文 | 单价计算 | 单次 |
|---|---|---|---|
| 官网，完整上下文 | 20k | 20k × $0.003/M | **$0.00006** |
| 官网，完整上下文 | 100k | 100k × $0.003/M | **$0.0003** |
| 中转站，完整上下文 | 20k | 20k × $0.15/M | $0.003 |
| 中转站，精简到 9k | 9k | 9k × $0.15/M | $0.00135 |

按一天 22 次算：

| 场景 | 一天 |
|---|---|
| 官网 + 完整（100k） | **$0.0066** |
| 中转站 + 完整（20k） | $0.066 |
| 中转站 + 精简（9k） | **$0.030** |

**在官网 DeepSeek 上，这个功能一天不到一分钱。** 中转站才是需要算账的那个。

### 9.3 成本在输出，不在输入

1/50 之后 ping 的输入基本是零头，占比最大的是模型自己吐的字：

| 动作 | 成本 |
|---|---|
| 回 `[PASS]`（2~10 token） | ≈ $0.000006 |
| 思考 1000 token | 1000 × $0.6/M = **$0.0006**（20k 上下文缓存读取的 10 倍） |
| 真说一句话（300 token） | $0.00018 |

所以省钱的杠杆是 **PASS 率**和**回复长度**，不是上下文裁剪。

但不要靠"ping 时关思考"来省——见 §3.3，那是另一条前缀，代价是整条上下文按全价重算，比思考本身贵 50 倍。

### 9.4 精简上下文在官网上永远亏

```
完整 = F × 1
精简 = P × 1 + (S − P) × 50
```

要更便宜得 `S < F/50 + P`，也就是精简请求要小到完整上下文的 2%——做不到。

代入 20 轮场景（F≈20k，S≈9k，P≈4k）：完整 20k，精简 4k + 5k×50 = **254k**，贵 12.7 倍。

中转站（无命中折扣、1:1 计费）正好相反：20k vs 9k，精简省 55%。

### 9.5 保温：暂时不做

把两头都算完，会发现**保温这个前提在两种 provider 上都不成立**：

| provider | 缓存寿命 | 4 分钟一次的 ping 有意义吗 |
|---|---|---|
| 中转站 | 没有缓存 | 没有 |
| DeepSeek 官网 | 小时级到天级，命中还会续期 | 没有——你聊得再慢也不会过期 |
| Claude 默认档 | 5 分钟 | **有**，而且必须小于 5 分钟 |

所以 v1 **不做保温层**：

- N 是产品参数（你希望离开多久之后它开口），不是缓存参数
- 不做"到点必须打一次请求、但强制 `[PASS]`"的那套机制，实现少一半
- 以后接入 Claude 5 分钟档时再加：N 缩到 3~4 分钟 + 最短发言间隔 + 保温指令

顺带记一下那时的盈亏平衡（真做的时候要改这个数）：

```
敲 T 分钟 = T / N × 0.02C
重建一次 = 1.0C
平衡点：T = 50 × N   （DeepSeek，无缓存写入加价）
```

N=4 → 200 分钟。换到 Claude（命中 1/10、写入 1.25 倍）是 12.5N ≈ 50 分钟。

## 10. provider 差异：两种上下文模式 + 两种节奏

### 10.1 判据

不是"是不是中转站"，而是**命中价是否明显低于未命中价**。缓存命中打 1/50 和 1:1 计费是两种完全不同的数学问题。

所以字段加在 `ProviderSetting` 上：

```kotlin
/** 这个 provider 的缓存命中价是否明显低于未命中价。中转站一般填 false */
val cacheHitDiscount: Boolean = true
```

同一个助手今天挂中转站、明天挂官网，模式必须跟着 provider 走。

### 10.2 两种模式

| | 完整上下文（`cacheHitDiscount = true`） | 精简上下文（`false`） |
|---|---|---|
| system | 与正常对话逐字节一致 | **也一致**（人格 / 工具 / 记忆都留着） |
| 历史 | 全部 | 最后一个检查点 + 最近 K 轮（K=8） |
| 前缀 | 命中，只有指令是新 token | 故意不追求命中 |
| 理由 | 命中价 1/50，全量读比裁剪便宜 | 没有折扣，少发 token 就是省钱 |

精简模式下 system 仍然不改：人格、记忆、工具说明都留着，只裁历史。否则行为会和正常对话明显不一致。

### 10.3 两种节奏

| | 官网 / 有缓存折扣 | 中转站 / 无折扣 |
|---|---|---|
| 触发间隔 | `[15, 30]` 分钟 | `[25, 45]` 分钟 |
| 成本 | 100k 上下文一天不到一分钱 | 每次都是全价，靠稀疏节奏控制 |

节奏跟着**计费**走，上下文长度也跟着计费走，两件事同一个原因，所以放在同一节。

这两档是建议值：切换 provider 时设置页给一行提示（"这个 provider 没有缓存折扣，建议把间隔调到 25~45 分钟"），但不自动改，免得覆盖用户手调的值。

### 10.4 实现

精简模式只在组装消息时生效：

```kotlin
val contextMessages = if (turn.providerSetting.cacheHitDiscount) {
    conversation.currentMessages
} else {
    conversation.currentMessages.trimForProactive()   // 检查点 + 最近 16 轮
}
```

`limitContext` 本来就会丢掉检查点之前的内容，所以精简模式只是把"检查点之后"那一段再裁短。
裁完必须保证请求不以 assistant 开场（历史里出现连续两条 assistant 是常态，主动消息之后就是），
全被裁光时回退到完整历史，不能发一条空上下文。

检查点必须补进去：它上面只有一行「此处之前的对话已压缩｜块 xxx」占位符，丢了模型就完全不知道前面发生过什么。

## 11. 设置项

挂在 `Assistant` 上（跟着助手走，因为要绑定一个具体人格）：

| 项 | 默认 | 说明 |
|---|---|---|
| `proactiveEnabled` | false | 总开关，关掉时取消对应的 WorkManager 任务 |
| `proactiveIntervalMinutes` / `Max` | 15 / 30 | 触发间隔区间，每次触发后重新抽。不设上下限，`1 / 1` 也允许 |
| `proactiveDndStart` / `End` | 23:00 / 08:00 | 免打扰，支持跨零点 |
| `proactiveIncludeUsage` | true | 附带今日应用使用情况，没授权自动跳过 |
| `proactiveIncludeUsage` | true | 附带应用使用情况（无权限时自动失效） |
| `proactiveContextMode` | 跟随 provider | 完整 / 精简 / 跟随 |

另有一个**不属于助手**的字段，加在 `ProviderSetting` 上：

```
cacheHitDiscount: Boolean = true
```

界面：助手详情 → 主动消息。用 `CardGroup` + 分段，和现有设置页一致。

校验只有两条：`Min > 0`、`Min ≤ Max`。不做"至少 15 分钟"这类限制——调试时你要把它设到 1 分钟。

## 12. 分阶段

### P0 — 能跑

开开关、每 N~M 分钟问一次模型、说话就落库发通知、PASS 就什么都不留。

**交付内容**

1. 字段
   - `Assistant`：`proactiveEnabled`、`proactiveIntervalMinutes`、`proactiveIntervalMaxMinutes`、`proactiveDndStart`、`proactiveDndEnd`
   - `UIMessage`：`isProactive`（持久化，`nodes` 是 JSON，有默认值，不用迁移）
2. 请求
   - `ChatRequestFactory.generateProactiveMessage`：复用 `buildStep`，工具保留，`maxTokens = 200`，思考跟随助手
   - `ProactivePrompt`：指令模板（时间、距她最后一条消息多久、`[PASS]` 规则）
3. 调度
   - `ProactiveMessageScheduler`：`enqueueUniqueWork` / `cancel`、`rand(N, M)`、DND 排期
   - `ProactiveMessageWorker`：`CoroutineWorker`，跑完自续期
4. 执行
   - `ChatService.proactiveTick(conversationId)`：选对话 → 四项检查（生成中 / 队列非空 / 整理中 / 已有触发）→ `buildStep` → 生成 → `[PASS]` 判定 → `tryUpdate` 插入
   - 通知：新渠道 `proactive`，点击打开对话
5. 设置页：助手详情 → 主动消息（开关、区间、DND）
6. 用量：`UsageSource.PROACTIVE` + 统计页一行
7. 单测：§13 里除"精简模式"外的全部

### P1 — 好用（已完成）

- 应用使用情况：复用 `computeForegroundTime`，今日 TOP3 + 当前前台应用，写进指令最后一行
- 精简上下文模式：`ProviderSetting.cacheHitDiscount`（默认 true），关掉后只发检查点 + 最近 16 轮
- 后台限制检测：`ActivityManager.isBackgroundRestricted()`，设置页红字提示 + 跳转
- DND 时间选择器已经是 Material3 `TimePicker`（P0 顺手做了）

### P2 — 体验

- 流式：正开着这个对话时能看到打字
- 前台时补一条进程内计时器，减少 WorkManager 的延迟抖动（靠 `isGenerating` 和插入保护去重）
- 触发记录（调试页能看到每次为什么 PASS、上下文多少 token）

### P3 — 可选

- 保温模式：N 缩到 3~4 分钟 + 强制 PASS 指令，给 5 分钟 TTL 的 provider 用

### 改动的文件

```
新增
  app/src/main/java/me/rerere/rikkahub/data/ai/ProactiveMessageScheduler.kt
  app/src/main/java/me/rerere/rikkahub/data/ai/ProactiveMessageWorker.kt
  app/src/main/java/me/rerere/rikkahub/data/ai/prompts/ProactivePrompt.kt
  app/src/main/java/me/rerere/rikkahub/ui/pages/assistant/detail/AssistantProactivePage.kt

改动
  data/ai/ChatRequestFactory.kt         + generateProactiveMessage
  data/model/Assistant.kt               + 5 个字段（P1 再加 2 个）
  service/ChatService.kt                + proactiveTick，插入与并发保护
  data/ai/UsageRecorder.kt              + PROACTIVE
  ui/pages/stats/StatsPage.kt           + 一行 source 分支
  RikkaHubApp.kt                        + 通知渠道、Configuration.Provider（可选）
  res/values*/strings.xml                + 文案
```

WorkManager 依赖已存在，不用改 `build.gradle.kts`。

## 12.5 系统会偷偷关掉你（实测记录）

真机验证"划掉后台还响不响"时踩到的，值得单独记一笔。

现象：应用在前台时每分钟都触发，划掉之后再也不触发，控制台也没有请求。手动点开应用，
那一分钟立刻收到一条——看起来像"重启就补跑"。

实测（ColorOS / OPPO，`adb` 全程可复现）：

```
22:32:21  Killing 14652 (adj 400): remove task          ← 划掉，进程死了
22:32:27  Start proc 18818 for next_app {RouteActivity}  ← 6 秒后系统又预启动回来
22:34+    JOB 已到点，约束全满足，bucket=ACTIVE，进程活着，但没派发
          Implicit constraints: readyNotRestrictedInBg: false
          Ready: false (job=false ...)
```

`readyNotRestrictedInBg` 是 JobScheduler 的隐式约束：应用一旦被系统判定"后台受限"，
**所有 job 一律不派发**，跟约束、待机桶、进程是否存活都无关。对应的 appop：

```
me.rerere.rikkahub.fork   RUN_ANY_IN_BACKGROUND: ignore   ← 被显式设过
com.tencent.tim           No operations                   ← 默认允许
```

全系统只有这一个应用是 `false`，其他应用（含系统应用）都是 `true`。

**三条落地结论**：

1. 这不是 WorkManager 的问题，换 AlarmManager 也一样会被拦（前台服务除外，代价太大）
2. 因为被拦的是"派发"，不是"进程"，所以"进程被预启动"完全没用——不要指望保活
3. 解法只有让系统别把它标成受限：电池优化白名单 + ROM 的自启动/后台活动开关

应用侧能做的是**检测并提示**：`ActivityManager.isBackgroundRestricted()` 读的就是这个状态，
设置页在 `ON_RESUME` 时重读一次，受限就显示红字 + 跳转应用详情。否则用户只会以为功能坏了。

## 13. 单测

| 用例 | 断言 |
|---|---|
| 随机区间 | 注入固定 RNG，抽值落在 `[N, M]`；`N = M` 时恒定 |
| 区间校验 | `N ≤ 0` 压到 1，`M < N` 压到 `N`——宁可把它跑起来，也不要静默失效；`1 / 1` 允许 |
| DND 跨零点 | 23:30 在 23:00–08:00 内；07:59 在内；08:00 不在内 |
| DND 排期 | 落在区间内时排到 `end + rand(N, M)`，不是 `end` |
| PASS 判定 | `[PASS]` / `[pass]` / `[PASS]（理由）` / 空串 都算 PASS；`我不太想说[PASS]` 不算 |
| 并发跳过 | isGenerating / 队列非空 / 整理在跑 / 已有触发在跑，四种都跳过并重排 |
| 自续期 | Worker 跑完（说话、PASS、跳过三种结局）都排了下一次 |
| 插入保护 | 生成期间最后一条变了 → 不插入 |
| 前缀一致 | 构造同一 turn，`buildStep` 的输出与正常对话的 system 逐字节相同（照 `ClaudePromptCacheRequestTest` 的写法） |
| 精简模式 | 检查点不在窗口内时被补回；system 与完整模式逐字节相同 |
| 不喂调度器 | `proactiveTick` 执行完，`onTurnFinished` 调用次数为 0 |

## 14. 验收

1. 关掉 DND，区间设 `1 / 1`，打开开关。一分钟后应该收到通知（或看到 PASS 后什么都没发生），再一分钟又一次。杀掉进程再等一分钟，仍然应该触发（这是 WorkManager 相对前台服务的意义）
2. 统计页里 `PROACTIVE` 请求的 `cache_read` 应该接近整个上下文长度，和正常对话一个量级
3. 把区间改成 `15 / 30`，确认间隔确实落在区间内且每次都不同
4. 免打扰设成"现在开始"，确认跳过并在结束后一个间隔才触发
5. 主动消息插入后，记忆页的"待整理"计数不应该变化（说明没喂给做梦）
6. 生成期间发一条消息：不应该出现两条交错的回复
7. 关掉开关，确认任务被取消（不再有新的 `PROACTIVE` 请求）
8. 把 provider 的 `cacheHitDiscount` 改成 false，确认改用精简上下文，且 `cache_read` 归零

## 15. 待确认

1. **主动消息要不要标出来？** 草案是普通气泡；也可以在时间戳旁边加一个"主动"小标，方便你自己回顾。
2. **单位用分钟还是秒？** 现在按分钟（最小 1）。如果要测 30 秒级，得改成秒，或者允许填小数。
3. **国产 ROM 的后台限制**：验收第 1 条如果拿不到通知，先去系统设置里给应用开"允许后台活动"，再判断是不是实现问题。

## 16. 定时纸条（v2）

模型在**正常对话**里给未来的自己留一张纸条，到点由主动消息的投递管线送出去。

### 16.1 为什么不放在主动消息的 tick 里

主动消息那条链是"一问一答、没有多轮、指令明写不要调工具"。要在里面加"自己定闹钟"，
等于要给它一个工具循环，还要推翻"不调工具"这条约束——顺手把睡眠时段的成本也放大了。

放到正常对话里就都绕开了：那里本来就有工具循环、有完整上下文，用户说"明早叫我"是**一次明确动作**，
而不是每天二十多次"它要不要排点什么"的自发作。

### 16.2 形态

- 三个工具：`schedule_message` / `list_scheduled_messages` / `cancel_scheduled_message`。
- 只在**记忆开着 + 开关打开**时挂载。工具定义和它那段 `<scheduled_message>` 说明一起进出，
  关掉后连一个 token 都不占。
- 时间只填「今天/明天/后天」+「HH:mm」，或「N 分钟后」。日期由程序换算，不让模型做日期算术。
- 纸条分两栏：`note`（到时候说什么、什么口气）、`context`（前因）。自由文本的便签一律写得太短，
  到点没有信息可用。

### 16.3 投递

- **跨助手**：纸条属于记忆库，投到库里**最近还活跃**的那个对话。判据是**用户最后说话的时间**，
  不是对话的更新时间，也不是"最后一条是不是它自己说的"——主动消息自己会把更新时间顶上去，
  而按"最后一条是谁说的"筛，会在刚投过之后把这个窗口判成没人看，投一次换一个地方。
  用目标对话所属助手的人设和模型生成。
- **不看免打扰**：时间是约好的，说好的点就该响。这也是"取消"必须做，而不是可选的原因。
- **不看随机主动消息的开关**：两个能力独立。
- **撞车不丢弃**：正在生成 / 队列非空 / 工具待确认 / 插入时对话变了，一律推迟 5 分钟重试，
  最多三次后丢弃并留日志。随机消息错过还有下个周期，纸条没有。
- **一律弹通知**：系统可能把任务压到解锁才执行，那时应用可能就在前台，
  而消息落在另一个对话里，不提示等于没发。

### 16.4 开关按库统一

纸条会投到库里任意一个助手名下，"谁开了算数"无法解释，所以 `enableScheduledMessage`
跟着 `MemorySharing` 一起同步，旧数据取「有一个开着就算开」。

### 16.5 已知限制

- 纸条投递是单次请求，**不能在投递里再排一条**：那条路径会丢弃带工具调用的回复。
- WorkManager 不保证准点：深度休眠下可能晚几十分钟，甚至等到解锁才执行。
- 内存里的 `attempts` 记在纸条上，进程被杀后仍然有效；但推迟期间重复的触发已被同名任务覆盖。
- 找窗口时每个对话只往回看最近 4 条节点：连续多条主动消息把用户那条挤到更后面时，
  会当成"没说过话"，退回按更新时间选。
