package com.quietledger.app.core.engine.payment

import com.quietledger.app.core.model.DedupHash
import com.quietledger.app.core.model.LedgerZone
import com.quietledger.app.core.model.Money
import java.time.DateTimeException
import java.time.LocalDateTime
import java.time.ZoneId

/** 只保留支付宝订单号的摘要。商家订单号、付款码、流水号不能代替支付宝订单号。 */
data class AlipayPayment internal constructor(
    val orderHash: String,
    val paidAt: Long,
    val funding: AlipayFunding,
    val payee: String,
    val title: String,
) {
    companion object {
        private val time = Regex("""(\d{4})[-/.年](\d{1,2})[-/.月](\d{1,2})日?\s+(\d{1,2}):(\d{2}):(\d{2})""")
        private val number = Regex("""[0-9]{16,40}""")
        private val amounts = Regex("""[-−]?[¥￥]?\d[\d,]*\.\d{2}""")

        internal fun parseTime(value: String, zone: ZoneId = LedgerZone.current): Long? {
            val p = time.matchEntire(value.trim())?.groupValues?.drop(1)?.map(String::toInt) ?: return null
            return try {
                LocalDateTime.of(p[0], p[1], p[2], p[3], p[4], p[5]).atZone(zone).toInstant().toEpochMilli()
            } catch (_: DateTimeException) {
                null
            }
        }

        internal fun matchesAmount(value: String, cents: Long): Boolean {
            val amount = value.replace(" ", "").replace('−', '-')
            return amounts.matches(amount) && Money.fromYuan(amount.removePrefix("-")) == cents
        }

        /** 列表时间是下单分钟。跨分钟付款用详情时间匹配，但不移动原账单。 */
        internal fun parse(
            row: AlipayBillPageParser.Row, paidAt: Long, amount: String, method: String,
            orderNumber: String, payee: String, title: String, success: Boolean, refunded: Boolean,
        ): AlipayPayment? {
            if (!success || refunded || row.isCredit || row.amountCents <= 0L ||
                paidAt - row.occurredAt !in 0L..120_000L || !matchesAmount(amount, row.amountCents)) return null
            val order = orderNumber.filterNot(Char::isWhitespace)
            if (!number.matches(order)) return null
            return AlipayPayment(DedupHash.sha256Hex("alipay-order", order), paidAt,
                AlipayFunding.detect(method), payee.trim(), title.trim())
        }
    }
}
