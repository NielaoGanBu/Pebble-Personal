package com.quietledger.app.feature.capture

import com.quietledger.app.core.engine.notify.BankApp
import com.quietledger.app.core.engine.notify.BankNotificationParser
import com.quietledger.app.core.engine.notify.NotifyEvent.BankMovement.Kind

/** 短信独有的动账表述。只有本人卡、方向和单笔金额同时明确，才补充共用解析器缺少的方向。 */
internal object BankSmsMovement {
    private val reversed = Regex("""(?:交易|转账|转出|汇款|支付|扣款)\s*(?:已经?|已被|被)?\s*撤[销回]|已(?:经|被)?撤销""")
    private val summary = Regex(
        """(?:共计?|累计|合计|总计)\s*[一二三四五六七八九十百千万两\d]+\s*笔|""" +
            """共\s*(?:消费|支付|支出|收入|转入|转出|扣款|收款)(?=\s*(?:人民币|[¥￥\d]))""",
    )
    private val signature = Regex("""^[【\[][^】\]]{2,16}[】\]]|[【\[][^】\]]{2,16}[】\]]$""")
    private val fieldComma = Regex("""(?<!\d),|,(?!\d)""")
    private const val DAY = """(?:今[天日]|(?:\d{4}年)?\d{1,2}月\d{1,2}日|(?:\d{4}[-/])?\d{1,2}[-/]\d{1,2})"""
    private const val CLOCK = """(?:上午|下午|凌晨|晚上)?(?:[01]?\d|2[0-3])[:：时点][0-5]\d(?:[:：分][0-5]\d秒?|分)?"""
    private const val WHEN = """(?:$DAY(?:\s*$CLOCK)?|$CLOCK)"""
    private const val BREAK = """[\s,，。；;、|]*"""
    private const val CARD = """(?:账户|账号|(?:借记卡|储蓄卡|银行卡|卡)(?:账户)?)"""
    private val owner = Regex(
        """^(?:于?$WHEN$BREAK)?(?:您(?:的)?|贵户)?$CARD?(?:尾号|末四位|后四位|尾数|尾码)""" +
            """\s*[为:：]?\s*(\d{4})\s*的?$CARD?$BREAK(?:于?$WHEN$BREAK)?(?:已经?)?""",
    )
    private const val NAME = """[\u4e00-\u9fffA-Za-z*＊·]{2,24}"""
    private val payment = Regex("""(?:向${NAME}转账|支付(?!宝)$NAME)""")
    private val debit = Regex("""(?:发生)?借方交易""")
    // 姓名、附言等自由文本中也不能夹带另一笔动账、否定状态或通知性质的说明。
    private val ambiguous = Regex(
        """待|未|撤|退|冲正|取消|失败|拒绝|处理中|在途|预计|预约|即将|将于|通知|提示|提醒|确认|申请|""" +
            """合计|总计|累计|共计|汇总|总额|转出|汇出|支出|扣款|收款人|收款方|尾号|卡号|""" +
            """活动|点击|参与|领取|领券|奖励|抽奖|红包|可享|返现|优惠|请核对|请查收|核实中|""" +
            """异常|暂缓|延迟|延后|暂停|挂起|审核|核验|受理|过期|次日|明日|明天""",
    )
    // 保留数字之间的千分位逗号，其他标点、换行仅分隔字段。
    private val separator = Regex("""[，。；;、|\r\n]+|(?<=元)\s+""")
    private val parentheses = Regex("""[（(]([^()（）]{1,48})[）)]""")
    private const val NUMBER = """(?:\d{1,3}(?:,\d{3})+|\d+)(?:\.\d{1,2})?"""
    private const val YUAN = """(?:[:：]\s*)?(?:(?:人民币|[¥￥]|CNY|RMB)\s*\+?$NUMBER\s*元?|\+?$NUMBER\s*元)"""
    private val amount = Regex(
        """(?:(?:(?:交易|转账|汇款|入账|到账)?金额|实收(?:金额)?|实际到账)为?\s*)?$YUAN""" +
            """(?:已(?:入账|到账)|成功)?""",
    )
    private val balance = Regex(
        """(?:账户|卡|卡内|当前|最新|交易后)?(?:活期|可用|人民币|账面|本币|可取)?余额为?\s*$YUAN""",
    )
    private val note = Regex("""(?:附言|备注|摘要|用途|交易备注)\s*[:：]\s*$NAME""")
    private val timestamp = Regex("""(?:交易|入账|到账)?时间\s*[:：]?\s*$WHEN""")
    private val completed = Regex("""(?:交易|转账|支付)?成功|已完成""")

    private val reversalBoundary = Regex("""(?<![:：为\s])\s+(?=[^，,。；;|\r\n]{0,32}冲\s*正)""")
    // “消费冲正20元”和“退款金额20元”有自己的金额；“消费已被银行冲正，金额20元”仍是消费状态。
    private val refundLabel = Regex(
        """(?:冲正|退款|退费)(?:款项?|交易)?(?:已?(?:到账|入账|完成)|成功)?[，,；;、:：|]*(?:金额)?[为是]?[:：]?$""",
    )
    private val chargeBeforeStatus = Regex("""(?:消费|支出|扣款|支付|付款|转出|借方交易)(?!冲正|退款|退费)""")
    private val reversalType = Regex("""(?:交易|业务)类型[:：为](?:消费|交易)?冲正(?=$|[，,。；;|【])""")
    private val reversalConflict = Regex(
        """待|未|将|拟|申请|取消|拒|失败|撤[回销]|作废|无效|不成功|无法|尚在|正在|清算|在途|受理|审核|""" +
            """(?:冲正|退款|入账|到账|处理|办理|操作|进行|确认|审批)中|预计|预约|请确认|是否|测试|模拟|金额不(?:详|明|确定)""",
    )
    private val partialReversal = Regex("""部[分份]|差额|非全额|分[笔次]|按比例|半额|一半|仅[退冲]|[%％]""")
    private val otherAmount = Regex(
        """(?:金额|冲正|实退|已退|退款|退回|退还|返还|到账|入账)[为是:：]*[+－-]?\d|(?<![\d.])\d+\.\d+(?![\d.])""",
    )
    private val originalCharge = Regex("""原(?:交易|消费|扣款|支付|订单|流水|凭证)|此前的?消费|上笔交易""")
    private val returnedFunds = Regex(
        """(?:^|[，,。；;、:：|（(]|元|冲正(?:成功|完成)?|并)(?:您的?)?(?:""" +
            """(?:退款|退费|退回款项?|款项|资金|已?冲正(?:款项?)?)(?:已经?)?(?:成功)?(?:到账|入账|入帐)|""" +
            """(?:款项|资金|退款)?已经?(?:成功|全额)?(?:原路)?(?:退款|退回|退还)|(?:退款|原路退回)成功|收到退款""" +
            """)(?=$|[，,。；;、|）)【！!])""",
    )
    private val description = Regex(
        """(?:商户(?:名称|名)?|商家|收款[方人]|付款[方人]|交易对方|对方户名|备注|摘要|附言|用途)\s*[:：为“][^，,。；;\r\n|]*""",
    )

    data class Parsed(val fields: BankNotificationParser.Fields, val reviewOnly: Boolean = false)

    fun parse(body: String): Parsed? {
        val fields = parseFields(body) ?: return null
        if ('冲' !in body) return Parsed(fields)

        val text = body.replace(reversalBoundary, "，").replace('\n', '，').filterNot(Char::isWhitespace)
        if ("冲正" !in text) return Parsed(fields)
        val action = text.replace(description, "，")
        if ("冲正" !in action) {
            // 商户名中的“冲正”不改变方向，备注里的冲正也不能单独作为退款依据。
            if (fields.kind == Kind.REFUND && BankNotificationParser.parseFields("", action)?.kind != Kind.REFUND) return null
            return Parsed(fields)
        }
        val status = action.filterNot { it in "，,。；;、:：|" }
        if (reversalConflict.containsMatchIn(status)) return null

        // 余额后的状态、第二个金额也必须参与判断。始终在原文上校验数值，不拼接空格两侧的数字。
        val withoutBalance = body.replace(balance, "，")
        val (refund, money) = BankNotificationParser.parseSingleMovement(withoutBalance) ?: return null
        if (refund.kind != Kind.REFUND || refund.tail != fields.tail || refund.cents != fields.cents) return null
        val other = withoutBalance.replaceRange(money, "，").replace(description, "，").filterNot(Char::isWhitespace)
        if (otherAmount.containsMatchIn(other)) return null
        val label = withoutBalance.substring(0, money.first).replace(description, "，")
            .filterNot(Char::isWhitespace).replace("微信支付", "").replace("支付宝", "")
        val independent = (refundLabel.containsMatchIn(label) || reversalType.containsMatchIn(action)) &&
            !chargeBeforeStatus.containsMatchIn(label)
        val partial = partialReversal.containsMatchIn(status)
        val referenced = originalCharge.containsMatchIn(action)
        // “消费20元，…冲正”默认只说明消费状态。部分冲正不能借用原消费全额，即使另有到账字样。
        if (!independent) {
            if (partial) return null
            if (!referenced && !returnedFunds.containsMatchIn(action)) return null
        }
        return Parsed(refund, reviewOnly = referenced || partial)
    }

    private fun parseFields(body: String): BankNotificationParser.Fields? {
        if (summary.containsMatchIn(body)) return null
        if (BankSmsReceipt.isReceipt(body)) return BankSmsReceipt.parse(body)
        val existing = BankNotificationParser.parseFields("", body)
        if (reversed.containsMatchIn(body)) return existing?.takeIf { it.kind == Kind.REFUND }
        if (existing != null && existing.kind != Kind.CREDIT) return existing
        // 退款也可能写为“退款…，贷记入账”。先保留明确的退款，其余贷记回执检查余额之后的完整字段。
        if ("贷记入账" in body) return BankSmsReceipt.parse(body)

        val text = body.trim().replace(signature) {
            val name = it.value.drop(1).dropLast(1)
            if (name == "招商银行" || name == "招行" || BankApp.forName(name) != null) "" else it.value
        }.trim().replace(fieldComma, "，")
        if (existing != null && (BankSmsReceipt.conflicts(body) || !BankSmsReceipt.hasIndependentCredit(body))) return null
        val card = owner.find(text) ?: return existing
        val action = text.substring(card.range.last + 1)
        if (existing != null) {
            // 对方已到账不代表本人收入。只检查本人发起的动作，不能把“微信支付转入”等渠道当作付款。
            return existing.takeUnless {
                action.startsWith("向") || payment.matchesAt(action, 0) || debit.matchesAt(action, 0)
            }
        }
        if (ambiguous.containsMatchIn(action)) return null
        val verb = debit.matchAt(action, 0) ?: payment.matchAt(action, 0) ?: return null
        val details = action.substring(verb.range.last + 1).trimEnd().removeSuffix(".")
        if (!validFields(details, requireSuccess = !debit.matches(verb.value))) return null

        // 原文仍交由共用解析器检查敏感信息、拒绝词、对方卡尾、方向冲突和金额溢出。
        return BankNotificationParser.parseFields("支出", text)
            ?.takeIf { it.kind == Kind.DEBIT && it.tail == card.groupValues[1] }
    }

    private fun validFields(details: String, requireSuccess: Boolean): Boolean {
        var posted = false
        var hasBalance = false
        var success = false
        // 括号内只接受明确的余额。
        val separated = details.replace(parentheses) {
            val info = it.groupValues[1].trim()
            if (balance.matches(info)) "，$info，" else it.value
        }
        for (part in separator.split(separated)) {
            val field = part.trim()
            when {
                field.isEmpty() -> continue
                !posted && amount.matches(field) -> {
                    posted = true
                    success = field.endsWith("成功")
                }
                posted && !hasBalance && balance.matches(field) -> hasBalance = true
                posted && note.matches(field) -> continue
                posted && completed.matches(field) -> success = true
                timestamp.matches(field) -> continue
                else -> return false
            }
        }
        return posted && (!requireSuccess || success)
    }
}
