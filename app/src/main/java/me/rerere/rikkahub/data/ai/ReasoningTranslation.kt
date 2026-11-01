package me.rerere.rikkahub.data.ai

/**
 * 思考链要不要自动翻译。
 *
 * 只服务中文用户：目标语言不是中文时整段跳过——把英文思考再翻成英文没有意义。
 * 判断只看汉字占比：推理里夹英文术语、代码、公式都很常见，汉字占比低就按外语处理。
 *
 * 太短的不翻（"OK" 之类），纯数字或表情不翻（翻了也没有内容）。
 */
internal fun shouldAutoTranslateReasoning(text: String, targetLanguageTag: String): Boolean {
    if (!targetLanguageTag.startsWith("zh", ignoreCase = true)) return false
    val trimmed = text.trim()
    if (trimmed.length < 20) return false

    var han = 0
    var letters = 0
    for (ch in trimmed) {
        when {
            // 扩展 A 到统一表意文字：日常推理里的汉字都落在这个范围
            ch.code in 0x3400..0x9FFF -> {
                han++
                letters++
            }

            ch.isLetter() -> letters++
        }
    }
    if (letters == 0) return false
    return han.toDouble() / letters < 0.2
}
