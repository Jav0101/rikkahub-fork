<div align="center">
  <img src="docs/icon.png" alt="App 图标" width="100" />
  <h1>RikkaHub</h1>
  <p><b>非官方修改版 · 个人构建</b></p>

一个原生Android LLM 聊天客户端，支持切换不同的供应商进行聊天 🤖💬

[English](README.md) | [繁體中文](README_ZH_TW.md) | 简体中文

这个版本的问题 👉 [提 issue](../../issues)  
上游社区 👉 [RikkaHub QQ 群](https://qm.qq.com/q/I8MSU0FkOu)

</div>

> [!IMPORTANT]
> **这是 [RikkaHub](https://github.com/rikkahub/rikkahub) 的非官方修改版，与上游项目无关，也不受其支持——问题请提到这里，不要提到上游。**
>
> - 基于上游 **3.3.1**，和原版一样使用 AGPL-3.0 协议——见 [LICENSE](LICENSE)
> - 包名是 `me.rerere.rikkahub.fork`，可以和官方版同时安装
> - 安装包只在本仓库的 [Releases](../../releases) 发布。应用内的更新检查已主动关闭：官方通道发的是官方包，这个版本装不上。

### 这个版本改了什么

**召回**

- 做梦时，除了更新原有的记忆文件，还会写入一组短期召回条目：每次对话从最近 28 天里挑最相关的 3 条带进对话
- 每条召回都写明匹配理由：命中了哪些词、相似度多少
- 命中的词点一下就排除，以后不再靠它匹配
- 召回内容可以在每条回复下方查看、逐条删除

**记忆**

- 做梦按压缩摘要逐段进行：开启自动做梦后，每积攒 2 篇摘要触发一次
- 每次对话的上下文里，已经整理成记忆的摘要从最近往前排，最多占 2500 token；还没整理的摘要不占这个额度，全量注入
- 单个记忆文件约 1300 字上限
- 最多可以固定十个记忆文件，固定后每次对话都全量注入
- 几个助手共用一个记忆库时，做梦、主动消息这些设置是同步的

**主动消息**

- 每隔 15–30 分钟（间隔可改）随机问一次模型要不要开口，不想说就什么都不留
- 可设免打扰时段
- 可附带天气和当天应用使用情况

**定时消息**

- AI 可以预约某个时间点，到点开口说话
- 到点不想说就作废；五分钟内到期的几条合并成一条

**其他**

- 思考过程自动翻译成你设的目标语言，可随时切回原文
- 发送图片前自动压缩
- 压缩提示词可以自定义
- 请求日志可导出为文件

<div align="center">
  <img src="docs/img/poster.png" alt="RikkaHub" width="800" />
</div>


## 🚀 下载

**这个版本——[本仓库 Releases](../../releases)。** arm64-v8a，自签名。应用内不推送更新，想升级就回这里看。

**上游原版——[官网](https://rikka-ai.com/download) · [Google Play](https://play.google.com/store/apps/details?id=me.rerere.rikkahub)**

> [!WARNING]
> RikkaHub 存在许多 fork 版本，fork 版本出现问题与 RikkaHub 无关，请谨慎使用 fork 版本，避免隐私泄露或者过度索要权限问题。

## 💖 赞助商

| 赞助商 | 介绍 |
|:---:|:---|
| <img src="docs/sponsors/yuncai.png" alt="云彩 AI" width="120" /><br /><b><a href="https://yuncai.chat/sign-up?utm_source=rik">云彩 AI☁️</a></b> | <b>云彩 AI — 让每一次心动，都在云彩相逢</b><br />站内主打 <b>AI RP（AI 角色扮演）</b>，稳定提供 <b>Claude、Gemini</b>，更有<b>自部署 DeepSeek 毫无限制</b>，畅聊无阻！价格实惠，<b>入站即送免费额度</b> 👉 <a href="https://yuncai.chat/sign-up?utm_source=rik">点击立即体验</a> |
| <img src="docs/sponsors/cheapai.png" alt="CheapAI" width="50" /><br /><b><a href="https://cheapai.info/sign-up?utm_source=rik">CheapAI💸</a></b> | <b>CheapAI — 人如其名，把 API 价格打下来</b><br />独创<b>动态倍率</b>机制，随号池实时调价，花更少的钱跑更多 Token。预算有限直接冲高折扣的<b>跌破底价</b>；需要高稳也有<b>Pro / 官 Key 分组</b>可选，支持多种便捷支付 👉 <a href="https://cheapai.info/sign-up?utm_source=rik">立马省钱</a> |
| <img src="docs/sponsors/sta1n.png" alt="STA1N API" width="50" /><br /><b><a href="https://sta1n.ai">STA1N API🍪</a></b> | 感谢<a href="https://sta1n.ai">STA1N API</a>对本项目的赞助！主营 RP 的站。 |
| <img src="docs/sponsors/api-mart.png" alt="APIMart" width="50" /><br /><b><a href="https://go.apimart.ai/gh-rikkahub">APIMart</a></b> | 感谢 APIMart 赞助了本项目！APIMart 是专注 AI 图片/视频生成的低价 API 平台，GPT-Image-2 低至 $0.006/张，1 美元可出图 160+ 张。图片、视频一套异步 API 通吃，提交任务拿 ID、回调取结果，跑批万张不超时、换模型不改代码。按量付费、无月费，通过<a href="https://go.apimart.ai/gh-rikkahub">此注册链接</a>注册即可开用。 |
| <img src="docs/sponsors/naapi.png" alt="钠API" width="50" /><br /><b><a href="https://naapi.cc/register?aff=rikkahub">钠API</a></b> | 感谢<a href="https://naapi.cc/register?aff=rikkahub">钠API</a>对本项目的赞助！钠API（naapi.cc）是 OpenAI 兼容的 LLM 网关，以优惠价格提供 OpenAI、Anthropic、Google 等 300+ 模型访问。一个 base URL 加一个 key 即可接入；多线路冗余、自动故障切换，长链路 SSE 不中断；按量付费、充值额度 1:1，无订阅、无隐藏加价。 |
| <img src="docs/sponsors/maru.png" alt="MaruCode" width="50" /><br /><b><a href="https://api.muteki.site/register?aff=Rikkahub&promo=Rikkahub">MaruCode</a></b> | <b><a href="https://api.muteki.site/register?aff=Rikkahub&promo=Rikkahub">MaruCode</a></b> 是一家偶尔做做慈善的小破站 API，自营号池，主要提供 Codex、Claude Code、GPT Image 等主流模型，支持 Websocket 协议，明码标价(Codex 0.25x, CC 1.5x)，透明汇率(1:1)，<a href="https://api.muteki.site/register?aff=Rikkahub&promo=Rikkahub">新用户注册送 2 刀</a>。<a href="https://images-2.muteki.site">生图工作台🖼️</a> |

## ✨ 功能特色

- 🎨 现代化安卓APP设计（Material 3 Expressive / 预测性返回）
- 📦 工作区：基于 proot 的 Linux 智能体环境
- 📱 Phone Use：让 AI 操控手机
- 🎬 媒体生成（图片、视频）
- 🔄 多种类型的供应商支持，自定义 API / URL / 模型（目前支持 OpenAI、Google、Anthropic）
- 🖥️ Web多端访问支持
- 🛠️ MCP 与 Skills 支持
- 📝 Markdown 渲染（支持代码高亮、数学公式、表格、Mermaid）
- 🔍 搜索功能（Exa、Tavily、Zhipu、LinkUp、Brave、Perplexity、..）
- 🧩 Prompt 变量（模型名称、时间等）
- 🤳 二维码导出和导入提供商
- 🤖 智能体自定义
- 🧠 基于文件的记忆
- 📝 AI翻译
- 🌐 自定义HTTP请求头和请求体
- 💌 SillyTavern 角色卡导入

## ✨ 开发

> [!IMPORTANT]
> 本项目不接受 Pull Request（PR）。

本项目使用[Android Studio](https://developer.android.com/studio)开发。

技术栈文档:

- [Kotlin](https://kotlinlang.org/) (开发语言)
- [Koin](https://insert-koin.io/) (依赖注入)
- [Jetpack Compose](https://developer.android.com/jetpack/compose) (UI 框架)
- [DataStore](https://developer.android.com/topic/libraries/architecture/datastore?hl=zh-cn#preferences-datastore) (
  偏好数据存储)
- [Room](https://developer.android.com/training/data-storage/room) (数据库)
- [Coil](https://coil-kt.github.io/coil/) (图片加载)
- [Material 3 Expressive](https://m3.material.io/) (UI 设计)
- [Navigation 3](https://developer.android.com/guide/navigation/navigation-3) (导航)
- [Okhttp](https://square.github.io/okhttp/) (HTTP 客户端)
- [kotlinx.serialization](https://github.com/Kotlin/kotlinx.serialization) (Json序列化)

> [!TIP]
> 你需要在 `app` 文件夹下添加 `google-services.json` 文件才能构建应用。

## 💰 捐赠

* [Ko-fi](https://ko-fi.com/reovodev)
* [爱发电](https://afdian.com/a/reovo)

## ⭐ Star History

如果喜欢这个项目，请给个Star ⭐

<a href="https://www.star-history.com/?type=date&repos=re-ovo%2Frikkahub">
 <picture>
   <source media="(prefers-color-scheme: dark)" srcset="https://api.star-history.com/chart?repos=re-ovo/rikkahub&type=date&theme=dark&legend=top-left&sealed_token=qSytWeq7LkzQQViTjK0MYlvvA_qkfuwjOxOqgbRpLUZZwok5rO6LXhpVL7Mq-q3o89BfKpzE7g66BCy18H6eiqTsD8czD0J-HejLqmHy-npcvCTHu11wZw" />
   <source media="(prefers-color-scheme: light)" srcset="https://api.star-history.com/chart?repos=re-ovo/rikkahub&type=date&legend=top-left&sealed_token=qSytWeq7LkzQQViTjK0MYlvvA_qkfuwjOxOqgbRpLUZZwok5rO6LXhpVL7Mq-q3o89BfKpzE7g66BCy18H6eiqTsD8czD0J-HejLqmHy-npcvCTHu11wZw" />
   <img alt="Star History Chart" src="https://api.star-history.com/chart?repos=re-ovo/rikkahub&type=date&legend=top-left&sealed_token=qSytWeq7LkzQQViTjK0MYlvvA_qkfuwjOxOqgbRpLUZZwok5rO6LXhpVL7Mq-q3o89BfKpzE7g66BCy18H6eiqTsD8czD0J-HejLqmHy-npcvCTHu11wZw" />
 </picture>
</a>

## 📄 许可证

本项目基于 [GNU Affero General Public License v3.0](LICENSE) (AGPL-3.0) 开源。
