package com.quietledger.app.core.engine.campus

/** 严格金额：只认 `^([+-])(\d+)\.(\d{2})元$`；缺符号/非两位小数/千分位/`圆` 一律 null。零元（`±0.00元`）按契约不合法：`CampusBillRecord.amountCents > 0`，校园卡无 0 元交易，页面零元多为占位，故 `cents <= 0L` 一律作废。 */
object CampusAmountParser {
    private val AMOUNT_REGEX = Regex("^([+-])(\\d+)\\.(\\d{2})元$")

    data class Amount(val isCredit: Boolean, val cents: Long)

    fun isAmountNode(text: String) = AMOUNT_REGEX.matches(text.trim())

    /** 格式不符或超出 Long 安全范围返回 null：丢弃整条而不猜数值。 */
    fun parse(text: String): Amount? {
        val match = AMOUNT_REGEX.matchEntire(text.trim()) ?: return null
        val yuan = match.groupValues[2].toLongOrNull() ?: return null
        val fraction = match.groupValues[3].toLongOrNull() ?: return null
        val cents = try {
            Math.addExact(Math.multiplyExact(yuan, 100L), fraction)
        } catch (_: ArithmeticException) {
            return null
        }
        return if (cents <= 0L) null else Amount(match.groupValues[1] == "+", cents)
    }
}
