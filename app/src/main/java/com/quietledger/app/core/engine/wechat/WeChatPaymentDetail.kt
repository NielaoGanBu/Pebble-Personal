package com.quietledger.app.core.engine.wechat

import com.quietledger.app.core.engine.classify.MerchantNormalizer
import com.quietledger.app.core.engine.payment.PaymentKind
import com.quietledger.app.core.model.DedupHash
import com.quietledger.app.core.model.LedgerZone
import com.quietledger.app.core.model.Money
import java.time.LocalDateTime
import java.time.ZoneId

/** 仅在一次主动同步内使用。交易单号只生成防重指纹，不写入账本或日志。 */
internal data class WeChatPaymentDetail(
    val paidAt: Long, val cardLast4: String?, val fingerprint: String,
) {
    companion object {
        private val debit = Regex("""^[-−][¥￥]?([\d,]+(?:\.\d{1,2})?)$""")
        private val card = Regex("""^招商银行(?:储蓄卡|借记卡|信用卡|一卡通)[(（](?:\*+|尾号)?(\d{4})[)）]$""")
        private val order = Regex("""\d{16,40}""")

        private fun clean(value: String) = WeChatTextNormalizer.toSimplified(value.trim())
            .replace('間', '间').replace('狀', '状').replace('稱', '称')

        /** 只读取「支付方式」紧邻的值，说明里的“零钱不足”以及收单机构均不是付款凭据。 */
        fun parse(labels: List<String>, row: WeChatBillRow, zone: ZoneId = LedgerZone.current): WeChatPaymentDetail? {
            if (row.kind != PaymentKind.PAYMENT) return null
            val nodes = labels.map(::clean).filter { it.isNotEmpty() }
            fun field(key: String): String? {
                val i = nodes.indices.singleOrNull { nodes[it].trimEnd(':', '：') == key } ?: return null
                return nodes.getOrNull(i + 1)
            }
            if (field("目前状态") != "支付成功" && field("当前状态") != "支付成功") return null
            val paidAt = field("支付时间")?.replace('/', '-')?.replace(' ', 'T')?.let {
                if (it.length != 19) return null
                runCatching { LocalDateTime.parse(it).atZone(zone).toInstant().toEpochMilli() }.getOrNull()
            } ?: return null
            if (paidAt / 60_000 != row.occurredAt / 60_000) return null
            val amount = nodes.singleOrNull { debit.matches(it) } ?: return null
            if (Money.fromYuan(amount.drop(1).trimStart('¥', '￥')) != row.amountCents) return null
            val name = MerchantNormalizer.normalize(clean(row.title)).takeIf { it.isNotBlank() } ?: return null
            val header = nodes.take(nodes.indexOf(amount)).lastOrNull()
            if (listOfNotNull(header, field("商家全称")).none { MerchantNormalizer.normalize(it) == name }) return null
            val number = field("交易单号")?.takeIf(order::matches) ?: return null
            val method = field("支付方式")?.replace(" ", "") ?: return null
            val tail = if (method == "零钱" || method == "微信零钱") null
                else card.matchEntire(method)?.groupValues?.get(1) ?: return null
            return WeChatPaymentDetail(paidAt, tail, DedupHash.sha256Hex("wx-detail", number))
        }
    }
}
