package me.rerere.rikkahub.data.ai

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * 一次召回的打分明细，只记两样能直接拿来调参的东西：命中了哪些词、语义相似度多少。
 *
 * 早先版本记的是「命中强度 × 新鲜度 × 重复度 + 融合分」，一串没有名字的乘算——
 * 隔几天连写它的人都读不懂，更别说拿它做判断。实际会去动的只有两个旋钮：
 * 陪衬词表（对应命中词）和余弦底闸（对应余弦），其余记了也没人用。
 *
 * 只保存被选中的条目：做这份明细的目的是踢误召，落选的那些本来就不在眼前，
 * 列出来只是噪音。
 */
@Serializable
data class RecallTrace(
    /** 这一轮参与打分的候选条数，用来判断"从多少条里挑出来的" */
    val candidates: Int,
    val entries: List<RecallTraceEntry> = emptyList(),
) {
    fun encode(): String = json.encodeToString(this)

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        /** 老消息没有这份数据、或者格式对不上时返回 null，界面按"没有明细"处理 */
        fun decode(raw: String?): RecallTrace? {
            if (raw.isNullOrBlank()) return null
            return runCatching { json.decodeFromString<RecallTrace>(raw) }.getOrNull()
        }
    }
}

/** 明细里的一条：这条为什么被想起来 */
@Serializable
data class RecallTraceEntry(
    /** 记忆写下的日期，形如 2026-11-18 */
    val date: String,
    /** 正文开头几个字，够认出是哪条 */
    val text: String,
    /** 她那句话切开后命中的片段，想屏蔽哪个就点哪个 */
    val matched: List<String> = emptyList(),
    /** 语义相似度；这条还没嵌向量时为 null */
    val cosine: Double? = null,
)
