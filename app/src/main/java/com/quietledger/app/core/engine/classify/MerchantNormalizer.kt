package com.quietledger.app.core.engine.classify

/**
 * SPEC §5 商户名归一化：小写、去空白与常见前后缀、去标点；**绝不**读 `Locale.getDefault()`
 * （Kotlin 无参 `lowercase()` 固定走 `Locale.ROOT`）。
 */
object MerchantNormalizer {
    private val PUNCTUATION = Regex("[\\p{P}\\p{S}]+")
    private val PREFIXES = listOf("微信支付", "支付宝支付", "财付通", "银联")
    private val SUFFIXES = listOf("商户收款", "收款方", "有限公司")

    fun normalize(raw: String): String {
        var text = raw.lowercase()
        PREFIXES.forEach { text = text.removePrefix(it) }
        SUFFIXES.forEach { text = text.removeSuffix(it) }
        return PUNCTUATION.replace(text, " ").split(' ').filter { it.isNotBlank() }.joinToString(" ")
    }
}
