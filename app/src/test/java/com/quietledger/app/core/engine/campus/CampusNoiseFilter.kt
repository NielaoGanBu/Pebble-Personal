package com.quietledger.app.core.engine.campus

/** 噪声清单：提示条、标题、筛选控件与流水共用一层 TextView，不剔除就会被当成商户名。 */
object CampusNoiseFilter {

    val rejectKeywords: List<String> = listOf("受网络延迟或系统同步时效影响", "交易明细", "筛选")

    /** 纯月份标题如 `11月`；只匹配 1~2 位，避免误伤 `11月21日食堂` 这类真实商户。 */
    private val MONTH_TITLE_REGEX = Regex("^\\d{1,2}月$")
    private val PRIVATE_USE_REGEX = Regex("^[\\uE000-\\uF8FF]+$")

    fun isNoise(text: String): Boolean {
        val trimmed = text.trim()
        return trimmed.isEmpty() || rejectKeywords.any { trimmed.contains(it) } ||
            MONTH_TITLE_REGEX.matches(trimmed) || PRIVATE_USE_REGEX.matches(trimmed)
    }

    fun isMerchantCandidate(text: String): Boolean =
        !isNoise(text) && !CampusTimeParser.isTimeNode(text) && !CampusAmountParser.isAmountNode(text)
}
