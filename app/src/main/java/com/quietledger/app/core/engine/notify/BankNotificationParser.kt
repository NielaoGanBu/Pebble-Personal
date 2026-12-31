package com.quietledger.app.core.engine.notify

import com.quietledger.app.core.engine.notify.NotifyEvent.BankMovement
import com.quietledger.app.core.engine.notify.NotifyEvent.BankMovement.Kind
import com.quietledger.app.core.engine.payment.PayChannel
import com.quietledger.app.core.model.Money
import com.quietledger.app.core.privacy.SensitiveText

/** 只从手机银行明确的人民币动账中取一笔。卡尾缺失可以核对，金额和方向不能猜。 */
internal object BankNotificationParser {
    private const val SUMMARY = """(?:总额|总金额|合计|共计|累计|总计|汇总)"""
    private const val MOVEMENT = """(?:账单|消费|支出|交易|支付|收入|扣款|转入|转出|入账|到账|汇入|汇出)"""
    private val summary = Regex("""$MOVEMENT(?:金额)?\s*$SUMMARY|$SUMMARY\s*$MOVEMENT""")

    private val reject = Regex(
        """登录|风险提示|交易提醒服务|开通提醒|""" +
            """将于|即将|预计|待支付|待付款|待入账|待到账|待扣|待还|还款日|还款金额|应还|还款|账单日|账单已出|""" +
            """拟于|拟从|拟向|将从|将向|(?:拟|将|将在[^，,。；;]{0,24}|(?:明日|明天|后天|次日)[\d时点分:：\s]*|计划|准备|正在|请您?|尚未|未能)""" +
            """(?:自动|快捷|进行)?(?:支付|消费|扣款|代扣|扣费|转出|转入|付款|入账|退款)|""" +
            """(?:正在|拟|将|尚未|未能)\s*(?:为您)?(?:进行|办理|处理|原路)?\s*(?:退款|退回|退费|冲正)|退款\s*(?:已经?|已被|被)?\s*取消|""" +
            """未通过|未获(?:批准|授权|通过)|未执行|未成交|未生效|已驳回|已撤回|""" +
            """(?:设置|修改|调整)了?(?:消费|交易|动账|支出)提醒|提醒(?:金额|阈值|门槛|起点|设置)|""" +
            """(?:消费|支出|交易|扣款|转入|转出|支付)(?:金额)?\s*(?:超[过出]|超(?=\s*[人￥¥\d])|达到|大于|高于|低于|不低于|不少于|>=|≥)|元及以[上下]|""" +
            """失败|未成功|没有成功|未完成|未支付|未到账|拒绝|余额不足|处理中|退款中|待确认|待退|取消退款|受理中|已受理|申请|预约|限额|预授权|冻结|解冻|""" +
            """优惠券|立减金|抽奖|积分兑换|满\s*\d|最高可|有机会|点击领取|""" +
            """美元|美金|港币|港元|欧元|日元|英镑|外币|USD|HKD|EUR|JPY|GBP|[$]""", RegexOption.IGNORE_CASE)
    private val cancelled = Regex("""(?:交易|支付|消费|扣款|订单|转账|付款)\s*(?:已经?|已被|被)?\s*取消|已经?取消|取消支付""")
    private val postedRefund = Regex("""已(?:经)?(?:原路)?(?:退款|退回|到账|入账|入帐)|退款(?:成功|到账|入账|入帐)""")
    private val phone = Regex("""(?:手机|电话)(?:号码?)?的?[\s:：为是(（【\[]*$""")
    private val tail = Regex(
        """(?:尾号(?:为|是)?|末四位|后四位|尾数|尾码|账户|账号|卡号|借记卡|贷记卡|储蓄卡|信用卡|银行卡|龙卡|卡片|[*＊]{2,})""" +
            """[\s:：为(（【\[＊*]*(\d{4})(?!\d|年|月|元|[./-]\d)""")
    private val counterparty = Regex(
        """(?:向|给|至|转到|汇到|元到|转往|来自|收到|对方|汇款[方人]|[收付]款(?:方|人|账户|账号|卡))[^您，,。；;\d]{0,24}$""")
    private val toSelf = Regex("""^\s*的?(?:账户|账号|银行卡|卡)?(?:向|给|转给|汇给|转入|汇入|转至)您""")
    private val balance = Regex("""(?:账户|活期|可用|当前|最新|人民币|账面|本币|可取|交易后)?余额|结余|可用额度|剩余额度|可用信用额|可用金额""")
    private const val NUMBER = """(?:\d{1,3}(?:,\d{3})+|\d+)(?:\.\d{1,2})?"""
    private val amount = Regex(
        """(?:人民币|CNY|RMB|[¥￥])\s*[:：]?\s*[¥￥]?\s*([+-]?$NUMBER)(?![\d.]|,\d)(?:\s*(?:万元|元)|(?!\s*[十百千万亿角分]))""" +
            """|(?<![\d.,十百千万亿])([+-]?$NUMBER)\s*(?:万元|元|人民币)""", RegexOption.IGNORE_CASE)
    private val refund = Regex("""退款|退货|冲正|退回|消费撤销|撤销消费|退汇|退费""")
    private val credit = Regex("""收入|入账|到账|转入|汇入|存入|贷记(?!卡)|入金|收款(?!方|人)|代发|转存|入帐|收妥""")
    private val debit = Regex("""支出|消费|扣款|扣收|扣费|扣划|扣除|扣账|转出|汇出|取款|取现|支付成功|付款(?!方|人)|缴费|借记(?!卡)|代扣|快捷支付|网银支付|扫码支付|在线支付|刷卡支付|支付(?=[人民币￥¥\d])""")
    private val wechat = Regex("""微信|财付通|財付通|WX支付""")
    private val alipay = Regex("""支付宝|支付寶""")
    private val seller = Regex(
        """(?:交易商户|商户(?:名称|名)?|商家|收款方|收款人|付款方|付款人|交易对方|对方户名|交易摘要|交易备注|摘要|附言)\s*[:：为]\s*([^，,。；;\r\n|]+)""")
    private val atStore = Regex("""(?:在|向|于(?!\d))([^,，。:：；;\r\n]{2,42}?)(?:完成|发生|进行|消费|支付|付款|扣款|转出|转入|退款|刷卡)""")
    private val byChannel = Regex("""(?:财付通|財付通|微信支付|微信|支付宝|支付寶)(?:快捷支付|支付)?\s*[-－—:：·]\s*([^,，。；;\r\n|]+)""")
    private val channelPrefix = Regex("""^(?:财付通|財付通|微信支付|微信|支付宝|支付寶)(?:快捷支付|支付)?\s*[-－—:：·]\s*""")
    private val endSeller = Regex("""(?:完成)?(?:消费|支付|付款|扣款|转出|转入|退款|入账)?\s*(?:人民币|[￥¥]|\d+[.]\d+元|\d+元)|(?:交易)?时间[:：]|尾号""")

    fun parse(payload: NotificationPayload, bank: BankApp): List<BankMovement> {
        if (payload.packageName != bank.packageName || payload.postTime <= 0 ||
            payload.isSensitive || reject.containsMatchIn(payload.title)) {
            return emptyList()
        }
        val lines = payload.textLines.ifEmpty { listOf(payload.text) }
        val title = payload.title.substringBeforeBalance()
        if (lines.size == 1 && amount.containsMatchIn(title) &&
            !amount.containsMatchIn(lines.single().substringBeforeBalance())) {
            return listOfNotNull(parseRow(bank, "", title + "，" + lines.single(), payload.postTime))
        }
        return lines.flatMap { body ->
            // 展开文本既可能是多笔流水，也可能只把一笔的商户、金额、余额分行展示。
            val rows = body.lines().filter { amount.containsMatchIn(it.substringBeforeBalance()) }
            when {
                rows.size <= 1 -> listOfNotNull(parseRow(bank, payload.title, body, payload.postTime))
                else -> rows.mapNotNull { parseRow(bank, payload.title, it, payload.postTime) }
            }
        }
    }

    private fun String.substringBeforeBalance() = balance.find(this)?.let { substring(0, it.range.first) } ?: this

    private fun parseRow(bank: BankApp, title: String, body: String, at: Long): BankMovement? =
        parseFields(title, body)?.movement(bank, at)

    data class Fields(val tail: String?, val kind: Kind, val cents: Long, val merchant: String, val channel: PayChannel?) {
        fun movement(bank: BankApp, at: Long) = BankMovement(bank, tail, kind, cents, merchant, channel, at)
    }

    // 短信会重排余额等字段，先对原文执行相同的拒绝规则。
    fun rejectsBody(body: String) = reject.containsMatchIn(body)

    fun parseFields(title: String, body: String): Fields? = parseFields(title, body, wholeAmount = null)

    // 短信已剔除明确的余额数值。必须在整条消息中定位唯一金额，并保留“余额异常”等文字之后的状态。
    fun parseSingleMovement(body: String): Pair<Fields, IntRange>? {
        val match = amount.findAll(body).singleOrNull() ?: return null
        val fields = parseFields("", body, wholeAmount = match) ?: return null
        return fields to match.range
    }

    private fun parseFields(title: String, body: String, wholeAmount: MatchResult?): Fields? {
        val full = "$title $body"
        if (body.isBlank() || SensitiveText.isSensitive(full) || rejectsBody(body)) return null
        val text = if (wholeAmount == null) body.substringBeforeBalance() else body
        val match = wholeAmount ?: amount.findAll(text).singleOrNull() ?: return null
        val value = match.groupValues[1].ifEmpty { match.groupValues[2] }
        val base = Money.fromYuan(value.removePrefix("-"))?.takeIf { it > 0 } ?: return null
        val multiplier = if (match.value.endsWith("万元")) 10_000L else 1L
        if (base > Long.MAX_VALUE / multiplier) return null
        val cents = base * multiplier
        // 只有手机号或对方卡尾时也不能按“缺卡尾”进入核对。多种尾号并存时仅采用本人卡尾。
        val tails = tail.findAll(full).toList()
        val own = tails.filterNot {
            phone.containsMatchIn(full.substring(0, it.range.first)) ||
                counterparty.containsMatchIn(full.substring(0, it.groups[1]!!.range.first)) ||
                toSelf.containsMatchIn(full.substring(it.range.last + 1))
        }.map { it.groupValues[1] }.distinct()
        if (tails.isNotEmpty() && own.size != 1) return null
        val context = "$title $text"
        // 有些通知把商户写在余额之后。只补读标明的商户字段，余额不能参与金额、方向判断。
        val merchantField = seller.find(body)?.groupValues?.get(1)?.substringBeforeBalance()
        val channelText = if (merchantField == null) context else "$context $merchantField"
        val isWechat = wechat.containsMatchIn(channelText)
        val isAlipay = alipay.containsMatchIn(channelText)
        if (isWechat && isAlipay) return null
        val channel = when {
            isWechat -> PayChannel.WECHAT
            isAlipay -> PayChannel.ALIPAY
            else -> null
        }
        // 通道名“微信支付”“支付宝”本身不表示钱已扣，商户名也不能决定收支方向。
        val action = seller.replace(context, "").replace("支付宝", "").replace("支付寶", "")
        if (summary.containsMatchIn(seller.replace(full, ""))) return null
        val kind = when {
            refund.containsMatchIn(action) -> Kind.REFUND
            credit.containsMatchIn(action) && debit.containsMatchIn(action) -> return null
            credit.containsMatchIn(action) -> Kind.CREDIT
            debit.containsMatchIn(action) -> Kind.DEBIT
            else -> return null
        }
        // 取消原交易的通知可能同时确认退款到账。仅有取消状态不能作为动账依据。
        if (cancelled.containsMatchIn(full) && !(kind == Kind.REFUND && postedRefund.containsMatchIn(action))) return null
        if ((value.startsWith('-') && kind != Kind.DEBIT) || (value.startsWith('+') && kind == Kind.DEBIT)) return null
        val merchant = (merchantField ?: (byChannel.find(text) ?: atStore.find(text))?.groupValues?.get(1))
            .orEmpty().trim().replace(channelPrefix, "")
            .let { endSeller.split(it, limit = 2).first() }
            .trim(' ', '【', '】', '[', ']', '(', ')', '（', '）', '-', '。')
            .safeNotificationMerchant()
        return Fields(own.singleOrNull(), kind, cents, merchant, channel)
    }
}
