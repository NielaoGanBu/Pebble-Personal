package com.quietledger.app.core.engine.notify

import com.quietledger.app.core.engine.fusion.SignalHints
import com.quietledger.app.core.model.PendingSignal
import com.quietledger.app.core.model.SignalSource
import com.quietledger.app.core.model.TimeWindows

/**
 * 电商（拼多多 / 淘宝 / 京东）无金额支付上下文信号（SPEC §3、§4.1 规则 B）。
 * **只**产出待关联信号，绝不伪造金额；`merchantHint` 一律由 [SignalHints] 派生。
 */
object EcommerceParser {
    /** 各平台「确实付过钱」的显式文案；营销推送（发货/优惠券/物流）不得命中。 */
    private val PAY_KEYWORDS: Map<SignalSource, List<String>> = mapOf(
        SignalSource.PDD_NOTIF to listOf("拼单已发起", "拼单成功", "恭喜您完成支付", "支付成功", "支付完成"),
        SignalSource.TAOBAO_NOTIF to listOf("支付成功", "付款成功", "订单已付款", "买家已付款", "交易成功"),
        SignalSource.JD_NOTIF to listOf("支付成功", "付款成功", "订单支付成功", "已付款", "交易完成")
    )

    fun parse(payload: NotificationPayload): NotifyEvent.EcommerceSignal? {
        val source = PackageWhitelist.ecommerceSourceOf(payload.packageName) ?: return null
        val text = payload.combinedText
        if (text.isBlank() || payload.postTime <= 0L || payload.isSensitive) return null
        val keywords = PAY_KEYWORDS[source] ?: return null
        if (keywords.none { text.contains(it) }) return null
        val hint = SignalHints.hintOf(source)
        if (hint.isBlank()) return null
        val capturedAt = payload.postTime
        return NotifyEvent.EcommerceSignal(
            PendingSignal(
                source = source, merchantHint = hint, packageName = payload.packageName,
                capturedAt = capturedAt, expiresAt = capturedAt + TimeWindows.SIGNAL_EXPIRE_MS, consumed = false))
    }
}
