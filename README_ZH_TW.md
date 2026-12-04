<div align="center">
  <img src="docs/icon.png" alt="App 圖標" width="100" />
  <h1>RikkaHub</h1>
  <p><b>非官方修改版 · 個人建置</b></p>

一個原生Android LLM 聊天客戶端，支持切換不同的供應商進行聊天 🤖💬

[English](README.md) | 繁體中文 | [简体中文](README_ZH_CN.md)

這個版本的問題 👉 [提 issue](../../issues)  
上游社群 👉 [RikkaHub Discord](https://discord.gg/9weBqxe5c4)

</div>

> [!IMPORTANT]
> **這是 [RikkaHub](https://github.com/rikkahub/rikkahub) 的非官方修改版，與上游專案無關，也不受其支援——問題請提到這裡，不要提到上游。**
>
> - 基於上游 **3.3.1**，和原版一樣使用 AGPL-3.0 協議——見 [LICENSE](LICENSE)
> - 套件名稱是 `me.rerere.rikkahub.fork`，可以和官方版同時安裝
> - 安裝檔只在本倉庫的 [Releases](../../releases) 發佈。應用內的更新檢查已主動關閉：官方通道發的是官方包，這個版本裝不上。

### 這個版本改了什麼

**召回**

- 做夢時，除了更新原有的記憶檔案，還會寫入一組短期召回條目：每次對話從最近 28 天裡挑最相關的 3 條帶進對話
- 每條召回都寫明匹配理由：命中了哪些詞、相似度多少
- 命中的詞點一下就排除，以後不再靠它匹配
- 召回內容可以在每則回覆下方查看、逐條刪除

**記憶**

- 做夢按壓縮摘要逐段進行：開啟自動做夢後，每積攢 2 篇摘要觸發一次
- 每次對話的上下文裡，已經整理成記憶的摘要從最近往前排，最多佔 2500 token；還沒整理的摘要不佔這個額度，全量注入
- 單個記憶檔案約 1300 字上限
- 最多可以固定十個記憶檔案，固定後每次對話都全量注入
- 幾個助手共用一個記憶庫時，做夢、主動訊息這些設定是同步的

**主動訊息**

- 每隔 15–30 分鐘（間隔可改）隨機問一次模型要不要開口，不想說就什麼都不留
- 可設免打擾時段
- 可附帶天氣和當天應用程式使用情況

**定時訊息**

- AI 可以預約某個時間點，到點開口說話
- 到點不想說就作廢；五分鐘內到期的幾條合併成一條

**其他**

- 思考過程自動翻譯成你設的目標語言，可隨時切回原文
- 傳送圖片前自動壓縮
- 壓縮提示詞可以自訂
- 請求日誌可匯出為檔案

<div align="center">
  <img src="docs/img/poster.png" alt="RikkaHub" width="800" />
</div>

## 🚀 下載

**這個版本——[本倉庫 Releases](../../releases)。** arm64-v8a，自簽章。應用內不推送更新，想升級就回這裡看。

**上游原版——[官網](https://rikka-ai.com/download) · [Google Play](https://play.google.com/store/apps/details?id=me.rerere.rikkahub)**

> [!WARNING]
> RikkaHub 存在許多 fork 版本，fork 版本出現問題與 RikkaHub 無關，請謹慎使用 fork 版本，避免隱私洩露或者過度索要權限問題。

## 💖 贊助商

| 贊助商 | 介紹 |
|:---:|:---|
| <img src="docs/sponsors/yuncai.png" alt="雲彩 AI" width="120" /><br /><b><a href="https://yuncai.chat/sign-up?utm_source=rik">雲彩 AI☁️</a></b> | <b>雲彩 AI — 讓每一次心動，都在雲彩相逢</b><br />站內主打 <b>AI RP（AI 角色扮演）</b>，穩定提供 <b>Claude、Gemini</b>，更有<b>自部署 DeepSeek 毫無限制</b>，暢聊無阻！價格實惠，<b>入站即送免費額度</b> 👉 <a href="https://yuncai.chat/sign-up?utm_source=rik">點擊立即體驗</a> |
| <img src="docs/sponsors/cheapai.png" alt="CheapAI" width="50" /><br /><b><a href="https://cheapai.info/sign-up?utm_source=rik">CheapAI💸</a></b> | <b>CheapAI — 人如其名，把 API 價格打下來</b><br />獨創<b>動態倍率</b>機制，隨號池即時調價，花更少的錢跑更多 Token。預算有限直接衝高折扣的<b>跌破底價</b>；需要高穩也有<b>Pro / 官 Key 分組</b>可選，支援多種便捷支付 👉 <a href="https://cheapai.info/sign-up?utm_source=rik">立馬省錢</a> |
| <img src="docs/sponsors/sta1n.png" alt="STA1N API" width="50" /><br /><b><a href="https://sta1n.ai">STA1N API🍪</a></b> | 感謝<a href="https://sta1n.ai">STA1N API</a>對本項目的贊助！主營 RP 的站。 |
| <img src="docs/sponsors/api-mart.png" alt="APIMart" width="50" /><br /><b><a href="https://go.apimart.ai/gh-rikkahub">APIMart</a></b> | 感謝 APIMart 贊助了本專案！APIMart 是專注 AI 圖片/影片生成的低價 API 平台，GPT-Image-2 低至 $0.006/張，1 美元可出圖 160+ 張。圖片、影片一套非同步 API 通吃，提交任務拿 ID、回呼取結果，批次生成萬張不逾時、換模型不改程式碼。按量付費、無月費，透過<a href="https://go.apimart.ai/gh-rikkahub">此註冊連結</a>註冊即可開始使用。 |
| <img src="docs/sponsors/naapi.png" alt="鈉API" width="50" /><br /><b><a href="https://naapi.cc/register?aff=rikkahub">鈉API</a></b> | 感謝<a href="https://naapi.cc/register?aff=rikkahub">鈉API</a>對本項目的贊助！鈉API（naapi.cc）是 OpenAI 相容的 LLM 閘道，以優惠價格提供 OpenAI、Anthropic、Google 等 300+ 模型存取。一個 base URL 加一個 key 即可接入；多線路冗餘、自動故障切換，長鏈路 SSE 不中斷；按量付費、儲值額度 1:1，無訂閱、無隱藏加價。 |
| <img src="docs/sponsors/maru.png" alt="MaruCode" width="50" /><br /><b><a href="https://api.muteki.site/register?aff=Rikkahub&promo=Rikkahub">MaruCode</a></b> | <b><a href="https://api.muteki.site/register?aff=Rikkahub&promo=Rikkahub">MaruCode</a></b> 是一家偶爾做做慈善的小破站 API，自營號池，主要提供 Codex、Claude Code、GPT Image 等主流模型，支援 Websocket 協定，明碼標價(Codex 0.25x, CC 1.5x)，透明匯率(1:1)，<a href="https://api.muteki.site/register?aff=Rikkahub&promo=Rikkahub">新用戶註冊送 2 刀</a>。<a href="https://images-2.muteki.site">生图工作台🖼️</a> |

## ✨ 功能特色

- 🎨 現代化安卓APP設計（Material 3 Expressive / 預測性返回）
- 📦 工作區：基於 proot 的 Linux 智能體環境
- 📱 Phone Use：讓 AI 操控手機
- 🎬 媒體生成（圖片、影片）
- 🔄 多種類型的供應商支持，自定義 API / URL / 模型（目前支持 OpenAI、Google、Anthropic）
- 🖥️ Web多端訪問支持
- 🛠️ MCP 與 Skills 支持
- 📝 Markdown 渲染（支持代碼高亮、數學公式、表格、Mermaid）
- 🔍 搜尋功能（Exa、Tavily、Zhipu、LinkUp、Brave、Perplexity、..）
- 🧩 Prompt 變量（模型名稱、時間等）
- 🤳 二維碼導出和導入提供商
- 🤖 智能體自定義
- 🧠 基於檔案的記憶
- 📝 AI翻譯
- 🌐 自定義HTTP請求頭和請求體
- 💌 SillyTavern 角色卡匯入

## ✨ 開發

> [!IMPORTANT]
> 本項目不接受 Pull Request（PR）。

本項目使用[Android Studio](https://developer.android.com/studio)開發。

技術棧文檔:

- [Kotlin](https://kotlinlang.org/) (開發語言)
- [Koin](https://insert-koin.io/) (依賴注入)
- [Jetpack Compose](https://developer.android.com/jetpack/compose) (UI 框架)
- [DataStore](https://developer.android.com/topic/libraries/architecture/datastore?hl=zh-cn#preferences-datastore) (
  偏好數據存儲)
- [Room](https://developer.android.com/training/data-storage/room) (數據庫)
- [Coil](https://coil-kt.github.io/coil/) (圖片加載)
- [Material 3 Expressive](https://m3.material.io/) (UI 設計)
- [Navigation 3](https://developer.android.com/guide/navigation/navigation-3) (導航)
- [Okhttp](https://square.github.io/okhttp/) (HTTP 客戶端)
- [kotlinx.serialization](https://github.com/Kotlin/kotlinx.serialization) (Json序列化)

> [!TIP]
> 你需要在 `app` 資料夾下添加 `google-services.json` 檔案才能構建應用。

## 💰 捐贈

* [Ko-fi](https://ko-fi.com/reovodev)
* [愛發電](https://afdian.com/a/reovo)

## ⭐ Star History

如果喜歡這個項目，請給個Star ⭐

<a href="https://www.star-history.com/?type=date&repos=re-ovo%2Frikkahub">
 <picture>
   <source media="(prefers-color-scheme: dark)" srcset="https://api.star-history.com/chart?repos=re-ovo/rikkahub&type=date&theme=dark&legend=top-left&sealed_token=qSytWeq7LkzQQViTjK0MYlvvA_qkfuwjOxOqgbRpLUZZwok5rO6LXhpVL7Mq-q3o89BfKpzE7g66BCy18H6eiqTsD8czD0J-HejLqmHy-npcvCTHu11wZw" />
   <source media="(prefers-color-scheme: light)" srcset="https://api.star-history.com/chart?repos=re-ovo/rikkahub&type=date&legend=top-left&sealed_token=qSytWeq7LkzQQViTjK0MYlvvA_qkfuwjOxOqgbRpLUZZwok5rO6LXhpVL7Mq-q3o89BfKpzE7g66BCy18H6eiqTsD8czD0J-HejLqmHy-npcvCTHu11wZw" />
   <img alt="Star History Chart" src="https://api.star-history.com/chart?repos=re-ovo/rikkahub&type=date&legend=top-left&sealed_token=qSytWeq7LkzQQViTjK0MYlvvA_qkfuwjOxOqgbRpLUZZwok5rO6LXhpVL7Mq-q3o89BfKpzE7g66BCy18H6eiqTsD8czD0J-HejLqmHy-npcvCTHu11wZw" />
 </picture>
</a>

## 📄 許可證

本項目基於 [GNU Affero General Public License v3.0](LICENSE) (AGPL-3.0) 開源。
