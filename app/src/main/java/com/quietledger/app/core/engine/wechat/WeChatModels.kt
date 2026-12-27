package com.quietledger.app.core.engine.wechat

import com.quietledger.app.core.engine.notify.PackageWhitelist
import com.quietledger.app.core.engine.payment.*
import com.quietledger.app.core.model.*

enum class WeChatPageKind { PAY_SUCCESS, RECEIPT, RED_PACKET, REFUND }

data class WeChatPageEvent(
    val page: WeChatPageKind, val kind: PaymentKind, val amountCents: Long,
    val counterparty: String = "", val payMethod: String = "", val occurredAt: Long
) {
    init { require(amountCents > 0L) { "页面金额必须是正整数分" }; require(occurredAt > 0L) { "occurredAt 必须是正的 UTC 毫秒" } }
    val type: TxType get() = kind.type
    val categoryId: String get() = if (kind.isSocialTransfer) SOCIAL_TRANSFER else UNCATEGORIZED
    val title: String get() = counterparty.ifBlank { kind.defaultTitle }
    fun toIntent(): PaymentIntent = PaymentIntent(PayChannel.WECHAT, kind, amountCents, counterparty, payMethod, occurredAt,
        PackageWhitelist.WECHAT, CaptureSource.WECHAT_A11Y)
    companion object { const val SOCIAL_TRANSFER: String = "social_transfer"; const val UNCATEGORIZED: String = "uncategorized" }
}
data class WeChatBillRow(
    val title: String, val kind: PaymentKind, val amountCents: Long, val occurredAt: Long,
    /**
     * 页面自己标注「已全額退款」。
     *
     * 部分版本的微信账单页会把退款状态**并进原支出那一行**：
     * `转账-转给DemoPal,11月7日20点0分,支出0.01元,已全額退款,按钮。…`
     * 此时该笔钱已原路退回，**不能按全额计入净支出**。
     *
     * 处理口径：落库时仍保留这条 `EXPENSE` 行（历史事实不可篡改，用户需要看到「曾经付过」），
     * 但把 `effectiveAmountCents` 归零——与 7 天退款冲销规则（`RefundRules`）的净额口径一致。
     * 若解析器不做这件事，账面会永久虚增支出。
     */
    val refunded: Boolean = false,
    val dedupHash: String = DedupHash.txHash(occurredAt, amountCents, title)
) {
    init {
        require(title.isNotBlank()) { "账单标题不可为空" }; require(amountCents > 0L) { "账单金额必须是正整数分" }
        require(occurredAt > 0L) { "账单时间必须是正的 UTC 毫秒" }
    }
    fun toIntent(): PaymentIntent = PaymentIntent(PayChannel.WECHAT, kind, amountCents, title, "", occurredAt,
        PackageWhitelist.WECHAT, CaptureSource.WECHAT_A11Y)
}
object WeChatBillSemantics {
    fun isSocialTransfer(title: String): Boolean = title.contains("红包") || title.contains("转账")
    fun categoryOf(kind: PaymentKind): String = if (kind.isSocialTransfer) "social_transfer" else "uncategorized"
    fun canBeRefundOrigin(kind: PaymentKind): Boolean = kind.type == TxType.EXPENSE
}
