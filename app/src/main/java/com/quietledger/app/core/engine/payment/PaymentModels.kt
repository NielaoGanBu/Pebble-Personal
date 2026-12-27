package com.quietledger.app.core.engine.payment

import com.quietledger.app.core.engine.notify.PackageWhitelist
import com.quietledger.app.core.model.CaptureSource
import com.quietledger.app.core.model.TxType

/** SPEC §3.3 第 1 层：零钱与零钱通、余额与余额宝各合并记入同一钱包账户。 */
enum class PayChannel(val label: String, val accountKey: String, val notifSource: CaptureSource, val a11ySource: CaptureSource) {
    WECHAT("微信", "WECHAT_BALANCE", CaptureSource.WECHAT_NOTIF, CaptureSource.WECHAT_A11Y),
    ALIPAY("支付宝", "ALIPAY_BALANCE", CaptureSource.ALIPAY_NOTIF, CaptureSource.ALIPAY_A11Y);
    companion object {
        /** 只认白名单里的两个支付 App；包名常量复用 [PackageWhitelist]，禁止调用侧再写字面量。 */
        val PACKAGES: Map<String, PayChannel> = linkedMapOf(PackageWhitelist.WECHAT to WECHAT, PackageWhitelist.ALIPAY to ALIPAY)
        fun of(packageName: String?): PayChannel? = packageName?.let(PACKAGES::get)
    }
}

/** 红包/转账收发三态默认 `social_transfer`；[RECEIPT_IN] 只兜收入文案，绝不落成支出扣零钱。 */
enum class PaymentKind(val type: TxType, val defaultTitle: String, val isSocialTransfer: Boolean) {
    PAYMENT(TxType.EXPENSE, "支付", false), REFUND(TxType.INCOME, "退款", false), RECEIPT_IN(TxType.INCOME, "收款", false),
    TRANSFER_OUT(TxType.EXPENSE, "转账", true), TRANSFER_IN(TxType.INCOME, "转账", true),
    RED_PACKET_OUT(TxType.EXPENSE, "红包", true), RED_PACKET_IN(TxType.INCOME, "红包", true)
}

/** 一条可直接入账的支付事件；`amountCents > 0` 由 init 硬保证，缺金额走降级分支而非 0 元占位。 */
data class PaymentIntent(
    val channel: PayChannel, val kind: PaymentKind, val amountCents: Long, val merchantRaw: String = "",
    val payMethod: String = "", val capturedAt: Long, val packageName: String, val captureSource: CaptureSource = channel.notifSource
) {
    init {
        require(amountCents > 0L) { "支付通知金额必须为正整数分，禁止 0 元占位" }; require(capturedAt > 0L) { "capturedAt 必须取自通知 postTime" }
    }
    val accountKey: String get() = channel.accountKey; val type: TxType get() = kind.type
    /** 幂等指纹用的稳定标题：商户缺失时退化为事件类型名；支付方式不参与，避免指纹漂移。 */
    val title: String get() = merchantRaw.ifBlank { kind.defaultTitle }
    val awaitingRefundMatch: Boolean get() = kind == PaymentKind.REFUND
    val categoryId: String get() = if (kind.isSocialTransfer) SOCIAL_TRANSFER else UNCATEGORIZED
    companion object { const val SOCIAL_TRANSFER = "social_transfer"; const val UNCATEGORIZED = "uncategorized" }
}

/** [DirectRecord] 直录；[NeedsAccessibilityFallback] 是缺金额时的第 2 层入参（**绝不入库**）。 */
sealed interface CaptureDecision {
    data class DirectRecord(val intent: PaymentIntent) : CaptureDecision
    data class NeedsAccessibilityFallback(
        val packageName: String, val capturedAt: Long, val channel: PayChannel? = null, val reason: String = REASON_MISSING_AMOUNT
    ) : CaptureDecision {
        companion object { const val REASON_MISSING_AMOUNT: String = "通知折叠或不含金额，需降级到页面直录" }
    }
    object Ignore : CaptureDecision
}
