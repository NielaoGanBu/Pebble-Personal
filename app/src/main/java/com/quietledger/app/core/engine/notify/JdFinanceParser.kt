package com.quietledger.app.core.engine.notify

import com.quietledger.app.core.engine.fusion.SignalHints
import com.quietledger.app.core.model.Money
import com.quietledger.app.core.model.PendingSignal
import com.quietledger.app.core.model.SignalSource
import com.quietledger.app.core.model.TimeWindows

/**
 * 京东金融（`com.jd.jrapp`）通知解析（模拟样本）：
 * - 退款：`退款成功通知 / 您使用【微信】支付的订单于2026年12月09日退款23.60元，查看详情`
 *   `您使用【招商银行储蓄卡(4601)】支付的订单于2026年12月09日退款18.52元`
 * - 支付：`你有支付信息待确认 / 2026年12月09日通过【微信】支付23.60元`
 *
 * 京东订单走微信支付时，微信自己的退款通知**不带金额**，这里是唯一的实时金额来源。
 * 支付通知**不记账**（微信 / 招行各自已经记过），只产出「京东」商户线索，供招行空商户扣款回填。
 * 认不出的文案（营销、白条账单、理财）一律丢弃。
 */
object JdFinanceParser {
    private val REFUND_REGEX = Regex("使用【([^】]{1,30})】支付的订单.{0,30}?退款\\s*([0-9][0-9,]*(?:\\.[0-9]{1,2})?)\\s*元")
    private val PAY_REGEX = Regex("通过【([^】]{1,30})】支付\\s*([0-9][0-9,]*(?:\\.[0-9]{1,2})?)\\s*元")
    private val CARD_REGEX = Regex("[(（](\\d{4})[)）]")
    private val NOT_DONE = listOf("退款失败", "退款中", "申请退款", "退款申请")

    fun parse(payload: NotificationPayload): NotifyEvent? {
        if (payload.packageName != PackageWhitelist.JD_FINANCE || payload.postTime <= 0L) return null
        val text = payload.combinedText
        if (text.isBlank() || payload.isSensitive) return null
        REFUND_REGEX.find(text)?.let { m ->
            if (NOT_DONE.any { text.contains(it) }) return null
            val channel = m.groupValues[1].trim()
            val cents = Money.fromYuan(m.groupValues[2]) ?: return null
            if (cents <= 0L) return null
            return NotifyEvent.JdFinanceRefund(
                channel = channel,
                cardLast4 = CARD_REGEX.find(channel)?.groupValues?.get(1),
                amountCents = cents,
                occurredAt = payload.postTime,
                packageName = payload.packageName,
            )
        }
        if (PAY_REGEX.containsMatchIn(text)) {
            val hint = SignalHints.hintOf(SignalSource.JD_NOTIF)
            if (hint.isBlank()) return null
            return NotifyEvent.EcommerceSignal(
                PendingSignal(
                    source = SignalSource.JD_NOTIF, merchantHint = hint, packageName = payload.packageName,
                    capturedAt = payload.postTime, expiresAt = payload.postTime + TimeWindows.SIGNAL_EXPIRE_MS, consumed = false,
                )
            )
        }
        return null
    }

    /** 渠道原文是否微信（零钱或微信绑卡都记在「微信」账户上，与微信支付页采集同口径）。 */
    fun isWeChatChannel(channel: String): Boolean = channel.contains("微信")
}
