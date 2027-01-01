package com.quietledger.app.core.engine.payment

import com.quietledger.app.core.engine.ledger.TransferRules
import com.quietledger.app.core.engine.notify.NotificationPayload
import com.quietledger.app.core.engine.notify.safeNotificationMerchant
import com.quietledger.app.core.model.Money

/** 微信/支付宝通知与支付页共用解析：全显式中文关键词与正则，**禁止 Locale 分支**；金额只认 ¥/￥ 与「元」。 */
internal object PaymentText {
    private val YUAN = Regex("[¥￥]\\s*([0-9][0-9,]*(?:\\.[0-9]{1,2})?)")
    private val YUAN_SUFFIX = Regex("([0-9][0-9,]*(?:\\.[0-9]{1,2})?)\\s*元")
    private val ACTUAL_PAID = Regex("(?:实付金额|实付款|实付|实际支付)\\s*[:：]?\\s*[¥￥]?\\s*([0-9][0-9,]*(?:\\.[0-9]{1,2})?)\\s*元?")
    /** 真实支付成功页/通知里常见的行内优惠子句：抽金额前先剥离，防止把「立减 ¥2.00」误当成实付金额。 */
    private val INLINE_DISCOUNT = Regex("(?:已优惠|随机立减|立减|优惠|满减|抵扣|券减)\\s*[:：]?\\s*[¥￥]?\\s*[0-9][0-9,]*(?:\\.[0-9]{1,2})?\\s*元?")
    private val MERCHANT = Regex("(?:商户名称|商户|收款方|收款对象|收款人|付款给|转账给|转给)\\s*[:：]?\\s*([^\\s，,。;；、¥￥]+)")
    private val MERCHANT_INLINE = Regex("在\\s*([^\\s，,。;；、]+?)\\s*(?:消费|付款)")
    private val METHOD = Regex("(?:支付方式|付款方式|扣款方式|支付渠道|付款渠道)\\s*[:：]?\\s*([^\\s，,。;；、]+)")
    /** 成功态短语：只认「钱已经出去了」的完整成功态（含支付宝「交易提醒：你有一笔X元的支出」），裸「支付」「消费」一律不算。 */
    private val PAY_SUCCESS = listOf("支付成功", "付款成功", "已支付", "消费成功", "扣款成功", "的支出")
    // 免密扣款回执没有「成功」字样。只认支付宝的完整单笔模板，不把「自动扣款」当作通用成功词。
    private val ALIPAY_AUTO_DEBIT = Regex(
        """[你您]在([^\s，,。;；、¥￥]{2,48}?)有一笔([0-9][0-9,.]{0,24})元的免密[/／]自动扣款支付[，,]点此查看详情[。.]?"""
    )
    // 「在某店将有一笔…」会把预告词吞进商户名。
    private val INVALID_DEBIT_MERCHANT = Regex(
        """将|预计|预约|预定|预告|可能|明[天日]|后[天日]|下[周月]|待确认|待支付|待扣|未支付|失败|取消|关闭|拟|[没未会]$|有一笔|\d元"""
    )
    /** 账单/凭证/汇总推送：金额是统计值而非本笔实付，任何方向都不产裁决。 */
    private val STATEMENT = listOf("账单", "凭证", "汇总", "本月", "消费报告", "点击查看")
    private val REFUND = listOf("退款", "退货", "过期退还", "已退回")
    /** 收款成功态：**绝不含裸「收款」**，否则「收款方：张三」会把一笔支出误判成收入。 */
    private val RECEIVE = listOf("收款到账", "收款成功", "已收款", "收到", "已领取", "存入零钱", "已到账")
    /** 营销/返券话术：在没有明确支付成功态时一律拦截（SPEC §3.3 只认成功态支付）。 */
    private val MARKETING = listOf("立减", "优惠", "满减", "抽奖", "待领取")
    private val FULL_REDUCTION = Regex("满\\s*\\d+(?:\\.\\d{1,2})?\\s*元?\\s*(?:可减|立减|减)\\s*\\d")

    /**
     * 优先取「实付/实付款」后的金额；否则先剥离「已优惠/立减 ¥X」这类折扣子句再取首金额，
     * 避免真实支付成功页里的优惠金额抢占主金额。
     */
    fun amountCents(text: String): Long? {
        ACTUAL_PAID.find(text)?.groupValues?.get(1)?.let(Money::fromYuan)?.takeIf { it > 0L }?.let { return it }
        val cleaned = INLINE_DISCOUNT.replace(text, " ")
        return (YUAN.find(cleaned) ?: YUAN_SUFFIX.find(cleaned))?.groupValues?.get(1)?.let(Money::fromYuan)?.takeIf { it > 0L }
    }

    private val DIRTY_MERCHANTS = setOf("支付", "付款", "付款成功", "支付成功", "消费", "成功", "商户", "元")

    fun merchant(text: String): String {
        val raw = (MERCHANT.find(text) ?: MERCHANT_INLINE.find(text))?.groupValues?.get(1)?.trim().orEmpty()
        return if (raw in DIRTY_MERCHANTS) "" else raw.safeNotificationMerchant()
    }
    fun payMethod(text: String): String = METHOD.find(text)?.groupValues?.get(1)?.trim().orEmpty()
    fun hasRefund(text: String): Boolean = REFUND.any(text::contains)
    fun hasPaySuccess(text: String): Boolean = PAY_SUCCESS.any(text::contains)
    fun hasReceipt(text: String): Boolean = RECEIVE.any(text::contains)
    fun isMarketing(text: String): Boolean = MARKETING.any(text::contains) || FULL_REDUCTION.containsMatchIn(text)
    fun isStatement(text: String): Boolean = STATEMENT.any(text::contains)
    /** 提现/还款/充值属内部转账（阶段 6 的 ±120s 配对），绝不记成消费，也不在本层直录。 */
    fun isInternalTransfer(text: String): Boolean = TransferRules.transferKeywords.any(text::contains)

    /**
     * 判定方向：`null` 表示本层不认（账单/营销/无成功态的叙述性文案）；退款优先于红包/转账。
     *
     * 真实支付成功文案常附带「已优惠 ¥1.50 / 随机立减 ¥0.30」：只要具备明确成功态（[hasPaySuccess]）且不是账单汇总，
     * 不再被营销词一刀切误杀，交由 [amountCents] 剥离折扣金额后提取实付。
     */
    fun kindOf(text: String): PaymentKind? {
        if (hasRefund(text)) return PaymentKind.REFUND
        if (isStatement(text)) return null
        val paySuccess = hasPaySuccess(text)
        if (!paySuccess && isMarketing(text)) return null
        val received = hasReceipt(text)
        return when {
            text.contains("红包") -> if (received) PaymentKind.RED_PACKET_IN else PaymentKind.RED_PACKET_OUT
            text.contains("转账") -> if (received) PaymentKind.TRANSFER_IN else PaymentKind.TRANSFER_OUT
            paySuccess -> PaymentKind.PAYMENT
            received -> PaymentKind.RECEIPT_IN
            else -> null
        }
    }

    /** 逐条文本；**绝不把 title 拼进来**，否则「优惠券已到账」这类推送会被关键词闸门误放行。 */
    fun lines(payload: NotificationPayload): List<String> {
        // 在分行和缺金额降级之前检查整条通知，包含标题与折叠正文。
        if (payload.isSensitive) return emptyList()
        val own = payload.textLines.map(String::trim).filter(String::isNotEmpty).distinct()
        return if (own.isNotEmpty()) own else listOf(payload.text.trim()).filter(String::isNotEmpty)
    }

    /** 先检查时间、内部转账和钱包归属，再按完整单行判定交易。 */
    fun decide(channel: PayChannel, payload: NotificationPayload, line: String, acceptsWallet: (String) -> Boolean): CaptureDecision? {
        if (payload.postTime <= 0L || isInternalTransfer(line) || !acceptsWallet(line)) return null
        val kind = kindOf(line) ?: return alipayAutoDebit(channel, payload, line)
        val text = if (payload.title.isBlank()) line else "${payload.title} $line"
        val amountCents = amountCents(text) ?: return CaptureDecision.NeedsAccessibilityFallback(payload.packageName, payload.postTime, channel)
        return CaptureDecision.DirectRecord(PaymentIntent(channel, kind, amountCents, merchant(text), payMethod(text), payload.postTime, payload.packageName))
    }

    private fun alipayAutoDebit(channel: PayChannel, payload: NotificationPayload, line: String): CaptureDecision? {
        if (channel != PayChannel.ALIPAY || payload.title.trim() != "交易提醒") return null
        val match = ALIPAY_AUTO_DEBIT.matchEntire(line) ?: return null
        val merchant = match.groupValues[1].safeNotificationMerchant()
        if (merchant.isEmpty() || merchant in DIRTY_MERCHANTS || INVALID_DEBIT_MERCHANT.containsMatchIn(merchant) ||
            isMarketing(line) || isStatement(line)) return null
        val amount = Money.fromYuan(match.groupValues[2])?.takeIf { it > 0L } ?: return null
        // 免密是授权方式，不能据此断定用余额付款。保留未知渠道，供后续银行回执核对。
        return CaptureDecision.DirectRecord(PaymentIntent(channel, PaymentKind.PAYMENT, amount, merchant,
            capturedAt = payload.postTime, packageName = payload.packageName))
    }
}
