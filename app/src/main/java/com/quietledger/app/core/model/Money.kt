package com.quietledger.app.core.model

/** 金额一律 Long 整数分；Float / Double / BigDecimal 全流程禁用。 */
object Money {

    const val CENTS_PER_YUAN: Long = 100L

    private const val YUAN_SIGN = "¥"

    // 可带符号与元符号；整数可带规范千分位；小数最多 2 位。科学计数法与非规范千分位不匹配。
    private val AMOUNT_REGEX =
        Regex("^([+-])?[¥￥]?((?:\\d{1,3}(?:,\\d{3})+)|(?:\\d+))(?:\\.(\\d{1,2}))?$")

    /**
     * 解析元文本为整数分：接受 `¥1,234.56` / `1234.56` / `-12.00` / `0.5`；
     * 拒绝 3 位及以上小数、科学计数法、空串、非数字与任何 Long 溢出，无法安全解析返回 null。
     */
    fun fromYuan(text: String): Long? {
        val match = AMOUNT_REGEX.matchEntire(text.trim()) ?: return null
        val intPart = match.groupValues[2].replace(",", "").toLongOrNull() ?: return null
        val fracDigits = match.groupValues[3]
        val fracPart = if (fracDigits.isEmpty()) 0L else fracDigits.padEnd(2, '0').toLong()
        val cents = try {
            Math.addExact(Math.multiplyExact(intPart, CENTS_PER_YUAN), fracPart)
        } catch (_: ArithmeticException) {
            return null
        }
        return if (match.groupValues[1] == "-") -cents else cents
    }

    /** 分 → `1,234.56`（千分位 + 恒两位小数，负值前置 `-`，不带元符号）；纯字符串运算不溢出。 */
    fun format(cents: Long): String {
        val raw = cents.toString()
        val negative = raw.startsWith("-")
        val digits = if (negative) raw.substring(1) else raw
        val padded = digits.padStart(3, '0')
        val intPart = padded.dropLast(2)
        val grouped = StringBuilder(intPart.length + intPart.length / 3)
        intPart.forEachIndexed { index, ch ->
            if (index > 0 && (intPart.length - index) % 3 == 0) grouped.append(',')
            grouped.append(ch)
        }
        val sign = if (negative) "-" else ""
        return "$sign$grouped.${padded.takeLast(2)}"
    }

    /** 分 → 带人民币符号的金额（负值前置 `-¥`，如 `-¥1,234.56`）。 */
    fun formatYuan(cents: Long): String =
        if (cents < 0L) "-$YUAN_SIGN${format(cents).removePrefix("-")}" else "$YUAN_SIGN${format(cents)}"

    /** SPEC §7.A.3：支出 `-¥`，收入与内部转账 `+¥`；符号只由 TxType 决定。 */
    fun formatSigned(cents: Long, type: TxType): String {
        val sign = if (type == TxType.EXPENSE) "-" else "+"
        return sign + YUAN_SIGN + format(cents).removePrefix("-")
    }
}
