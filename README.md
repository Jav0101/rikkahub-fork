<div align="center">
  <img src="docs/icon.png" alt="App Icon" width="100" />
  <h1>RikkaHub</h1>
  <p><b>Unofficial fork · personal build</b></p>

A native Android LLM chat client that supports switching between different providers for
conversations 🤖💬

[简体中文](README_ZH_CN.md) | [繁體中文](README_ZH_TW.md) | English

Questions about this fork 👉 [Open an issue](../../issues)  
Upstream community 👉 [RikkaHub Discord](https://discord.gg/9weBqxe5c4)
</div>

> [!IMPORTANT]
> **Unofficial fork of [RikkaHub](https://github.com/rikkahub/rikkahub). Not affiliated with or endorsed by the upstream project — please report problems here, not upstream.**
>
> - Based on upstream **3.3.1**, licensed AGPL-3.0 like the original — see [LICENSE](LICENSE)
> - Package name is `me.rerere.rikkahub.fork`, so it can sit next to the official app
> - Builds are published in this repo's [Releases](../../releases). The in-app update check is switched off on purpose: the official channel serves an APK this build cannot replace.

### What this fork changes

**Recall**
- When the model dreams, it writes a set of short-term recall entries alongside the memory files: each conversation brings in the 3 most relevant entries from the last 28 days
- Every recalled entry states why it matched: which words it hit and how similar it was
- Tap a matched word to exclude it from future matching
- Recalled entries can be viewed and removed under each reply

**Memory**
- Dreaming works through compressed summaries one by one: with auto-dream on, it fires once every 2 summaries
- In each conversation's context, summaries already turned into memory are added newest first and take at most 2500 tokens; summaries not yet processed do not use that budget and go in full
- One memory file is capped at about 1300 characters
- Up to ten memory files can be pinned; pinned files go in full with every conversation
- When several assistants share one memory library, the dreaming and proactive-message switches stay in sync

**Proactive messages**
- Every 15–30 minutes (interval adjustable) the model is asked whether it wants to speak; if not, nothing is left behind
- Quiet hours supported
- Can include the weather and today's app usage

**Scheduled messages**
- The AI can book a point in time and speak when it arrives
- It may pass when the time comes; several due within five minutes are merged into one

**Everything else**
- Reasoning is auto-translated into your target language, switchable back to the original
- Images are compressed before sending
- The compression prompt is customizable
- Request logs can be exported to a file

<div align="center">
  <img src="docs/img/poster.png" alt="RikkaHub" width="800" />
</div>

## 🚀 Download

**This fork — [Releases](../../releases).** `arm64-v8a`, self-signed. No in-app updates, so check back there.

**Upstream — [Website](https://rikka-ai.com/download) · [Google Play](https://play.google.com/store/apps/details?id=me.rerere.rikkahub)**

> [!WARNING]
> There are many forked versions of RikkaHub. Issues with forks are unrelated to RikkaHub, so please use forks with caution to avoid privacy leaks or excessive permission requests.

## 💖 Sponsors

| Sponsor | Description |
|:---:|:---|
| <img src="docs/sponsors/yuncai.png" alt="云彩 AI" width="120" /><br /><b><a href="https://yuncai.chat/sign-up?utm_source=rik">云彩 AI☁️</a></b> | <b>云彩 AI — 让每一次心动，都在云彩相逢</b><br />站内主打 <b>AI RP（AI 角色扮演）</b>，稳定提供 <b>Claude、Gemini</b>，更有<b>自部署 DeepSeek 毫无限制</b>，畅聊无阻！价格实惠，<b>入站即送免费额度</b> 👉 <a href="https://yuncai.chat/sign-up?utm_source=rik">点击立即体验</a> |
| <img src="docs/sponsors/cheapai.png" alt="CheapAI" width="50" /><br /><b><a href="https://cheapai.info/sign-up?utm_source=rik">CheapAI💸</a></b> | <b>CheapAI — 人如其名，把 API 价格打下来</b><br />独创<b>动态倍率</b>机制，随号池实时调价，花更少的钱跑更多 Token。预算有限直接冲高折扣的<b>跌破底价</b>；需要高稳也有<b>Pro / 官 Key 分组</b>可选，支持多种便捷支付 👉 <a href="https://cheapai.info/sign-up?utm_source=rik">立马省钱</a> |
| <img src="docs/sponsors/sta1n.png" alt="STA1N API" width="50" /><br /><b><a href="https://sta1n.ai">STA1N API🍪</a></b> | 感谢<a href="https://sta1n.ai">STA1N API</a>对本项目的赞助！STA1N API 是一家专注于 RP（角色扮演）的 API 提供商。 |
| <img src="docs/sponsors/api-mart.png" alt="APIMart" width="50" /><br /><b><a href="https://go.apimart.ai/gh-rikkahub">APIMart</a></b> | Thanks to APIMart for sponsoring this project! APIMart is a low-cost API platform for AI image & video generation — GPT-Image-2 from $0.006/image, 160+ images per dollar. One async API covers both image and video: submit a task, get an ID, fetch results via polling or callback. Batch tens of thousands of images without timeouts, switch models without changing code. Pay-as-you-go with no monthly fee — <a href="https://go.apimart.ai/gh-rikkahub">sign up here</a> to get started. |
| <img src="docs/sponsors/naapi.png" alt="NaAPI 钠API" width="50" /><br /><b><a href="https://naapi.cc/register?aff=rikkahub">NaAPI 钠API</a></b> | 感谢<a href="https://naapi.cc/register?aff=rikkahub">NaAPI</a>（naapi.cc）对本项目的赞助！NaAPI 是一个兼容 OpenAI 的 LLM 网关，以优惠价格稳定提供 OpenAI、Anthropic、Google 等厂商的 300+ 款模型。只需一个 Base URL 和一个 Key 即可接入；多线路冗余、自动故障切换，长链路 SSE 不中断；严格按量付费，充值 1:1，无需订阅，无隐藏加价。 |
| <img src="docs/sponsors/maru.png" alt="MaruCode" width="50" /><br /><b><a href="https://api.muteki.site/register?aff=Rikkahub&promo=Rikkahub">MaruCode</a></b> | <b><a href="https://api.muteki.site/register?aff=Rikkahub&promo=Rikkahub">MaruCode</a></b> 是一家偶尔做做慈善的小破站 API，自营号池，主要提供 Codex、Claude Code、GPT Image 等主流模型，支持 Websocket 协议，明码标价(Codex 0.25x, CC 1.5x)，透明汇率(1:1)，<a href="https://api.muteki.site/register?aff=Rikkahub&promo=Rikkahub">新用户注册送 2 刀</a>。<a href="https://images-2.muteki.site">生图工作台🖼️</a> |

## ✨ Features

- 🎨 Material 3 Expressive design
- 📦 Workspace: a proot-based Linux agent environment
- 📱 Phone Use: let the AI operate your phone
- 🎬 Media generation (image and video)
- 🔄 Multiple AI Provider Support: custom API / URL / models (all OpenAI, Google, Anthropic compatible api)
- 🖥️ Web access for multi-platform use
- 🛠️ MCP and Skills support
- 📝 Markdown Rendering (with code highlighting, Latex formulas, tables, Mermaid)
- 🔍 Search capabilities (Exa, Tavily, Zhipu, LinkUp, Brave, Perplexity, etc.)
- 🧩 Prompt variables (model name, time, etc.)
- 🤳 QR code export and import for providers
- 🤖 Agent customization
- 🧠 File-based memory
- 📝 AI Translation
- 🌐 Custom HTTP request headers and request bodies
- 💌 Silly Tavern character card import

## ✨ Development

> [!IMPORTANT]
> This project does not accept pull requests (PRs).

This project is developed using [Android Studio](https://developer.android.com/studio).

Technology stack documentation:

- [Kotlin](https://kotlinlang.org/) (Development language)
- [Koin](https://insert-koin.io/) (Dependency Injection)
- [Jetpack Compose](https://developer.android.com/jetpack/compose) (UI framework)
- [DataStore](https://developer.android.com/topic/libraries/architecture/datastore) (Preference data
  storage)
- [Room](https://developer.android.com/training/data-storage/room) (Database)
- [Coil](https://coil-kt.github.io/coil/) (Image loading)
- [Material 3 Expressive](https://m3.material.io/) (UI design)
- [Navigation 3](https://developer.android.com/guide/navigation/navigation-3) (Navigation)
- [Okhttp](https://square.github.io/okhttp/) (HTTP client)
- [kotlinx.serialization](https://github.com/Kotlin/kotlinx.serialization) (JSON serialization)

> [!TIP]
> You need a `google-services.json` file at `app` folder to build the app.

## 💰 Donate

* [Ko-fi](https://ko-fi.com/reovodev)
* [爱发电](https://afdian.com/a/reovo)

## ⭐ Star History

If you like this project, please give it a star ⭐

<a href="https://www.star-history.com/?type=date&repos=re-ovo%2Frikkahub">
 <picture>
   <source media="(prefers-color-scheme: dark)" srcset="https://api.star-history.com/chart?repos=re-ovo/rikkahub&type=date&theme=dark&legend=top-left&sealed_token=qSytWeq7LkzQQViTjK0MYlvvA_qkfuwjOxOqgbRpLUZZwok5rO6LXhpVL7Mq-q3o89BfKpzE7g66BCy18H6eiqTsD8czD0J-HejLqmHy-npcvCTHu11wZw" />
   <source media="(prefers-color-scheme: light)" srcset="https://api.star-history.com/chart?repos=re-ovo/rikkahub&type=date&legend=top-left&sealed_token=qSytWeq7LkzQQViTjK0MYlvvA_qkfuwjOxOqgbRpLUZZwok5rO6LXhpVL7Mq-q3o89BfKpzE7g66BCy18H6eiqTsD8czD0J-HejLqmHy-npcvCTHu11wZw" />
   <img alt="Star History Chart" src="https://api.star-history.com/chart?repos=re-ovo/rikkahub&type=date&legend=top-left&sealed_token=qSytWeq7LkzQQViTjK0MYlvvA_qkfuwjOxOqgbRpLUZZwok5rO6LXhpVL7Mq-q3o89BfKpzE7g66BCy18H6eiqTsD8czD0J-HejLqmHy-npcvCTHu11wZw" />
 </picture>
</a>

## 📄 License

This project is licensed under the [GNU Affero General Public License v3.0](LICENSE) (AGPL-3.0).
