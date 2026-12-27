package com.quietledger.app.core.engine.payment

import com.quietledger.app.core.engine.notify.NotificationPayload
import com.quietledger.app.core.engine.notify.PackageWhitelist
import com.quietledger.app.core.model.Money

/** SPEC §3.3 第 1 层 · 微信：零钱与零钱通合并记 `WECHAT_BALANCE`，银行卡付款交给招行推送。 */
object WechatPayParser {
    private val CARD_WORDS = listOf("银行", "銀行", "储蓄卡", "儲蓄卡", "借记卡", "借記卡", "信用卡", "尾号", "尾號", "零钱提现")
    /** 逐条解析；折叠通知里的多笔支付各出一条，重复文本只出一次。 */
    fun parse(payload: NotificationPayload): List<CaptureDecision> {
        if (payload.packageName != PackageWhitelist.WECHAT) return emptyList()
        return PaymentText.lines(payload).mapNotNull { PaymentText.decide(PayChannel.WECHAT, payload, it, ::acceptsBalance) }
    }
    /** 支付方式含「零钱/零钱通」或未标明时记零钱；明确写了银行卡则交给招行推送。 */
    fun acceptsBalance(text: String): Boolean {
        val method = PaymentText.payMethod(text); return method.isEmpty() || method.contains("零钱") || CARD_WORDS.none(method::contains)
    }
}
/** SPEC §3.3 第 1 层 · 支付宝：`余额` / `余额宝` 合并记 `ALIPAY_BALANCE`。 */
object AlipayParser {
    fun parse(payload: NotificationPayload): List<CaptureDecision> {
        if (payload.packageName != PackageWhitelist.ALIPAY) return emptyList()
        return PaymentText.lines(payload).mapNotNull { PaymentText.decide(PayChannel.ALIPAY, payload, it, ::acceptsBalance) }
    }
    /** 只有明确写在余额/余额宝（或未标明）才直录；花呗与银行卡不在本阶段直录。 */
    fun acceptsBalance(text: String): Boolean {
        val method = PaymentText.payMethod(text)
        return method.isEmpty() || AlipayFunding.detect(method).kind == AlipayFunding.Kind.WALLET
    }
}

/**
 * 支付通知的唯一分发点。**刻意不并入 `notify.NotificationRouter`**：阶段 9 的 router 契约（招行 + 电商信号）
 * 已被既有测试锁定。本入口只覆盖 SPEC §3.3 第 1 层的微信 / 支付宝。
 */
object PaymentRouter {
    fun routeAll(payload: NotificationPayload): List<CaptureDecision> = when (payload.packageName) {
        PackageWhitelist.WECHAT -> WechatPayParser.parse(payload); PackageWhitelist.ALIPAY -> AlipayParser.parse(payload)
        else -> emptyList()
    }
    fun route(payload: NotificationPayload): CaptureDecision? = routeAll(payload).firstOrNull()
}

/** 第 1 层安全阀：只有正整数分才直录；缺金额一律降级，绝不写 0 元交易或猜金额。 */
object PaymentSignal {
    /** 脱敏留痕：只写渠道、金额与支付方式，绝不写通知原文或商户细节（SPEC §2）。 */
    fun sanitizedText(intent: PaymentIntent): String = "${intent.channel.label} ${Money.format(intent.amountCents)} 元" +
        intent.payMethod.takeIf(String::isNotBlank)?.let { " $it" }.orEmpty()
}
