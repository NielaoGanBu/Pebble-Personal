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
    private val receipt = Regex(
        """(?:收到了?(?:一笔|1笔)?(?:来自${NAME}的)?(?:跨行汇款|跨行转账|转账|汇款|工资|薪资|货款)|""" +
            """(?:他行|跨行|本行)来账)(?!退款|退回|退费)""",
    )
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
    private val channel = Regex("""(?:手机|网上|电子)银行|网银|(?:本行|他行|跨行)(?:来账)?""")
    private const val NUMBER = """(?:\d{1,3}(?:,\d{3})+|\d+)(?:\.\d{1,2})?"""
    private const val YUAN = """(?:[:：]\s*)?(?:(?:人民币|[¥￥]|CNY|RMB)\s*\+?$NUMBER\s*元?|\+?$NUMBER\s*元)"""
    private val amount = Regex(
        """(?:(?:(?:交易|转账|汇款|入账|到账)?金额|实收(?:金额)?|实际到账)为?\s*)?$YUAN""" +
            """(?:已(?:入账|到账)|成功)?""",
    )
    private val balance = Regex(
        """(?:账户|卡|卡内|当前|最新|交易后)?(?:活期|可用|人民币|账面|本币|可取)?余额为?\s*$YUAN""",
    )
    private val payer = Regex("""(?:(?:汇款|付款|转账)[人方]|对方户名)\s*[:：为]?\s*$NAME""")
    private val note = Regex("""(?:附言|备注|摘要|用途|交易备注)\s*[:：]\s*$NAME""")
    private val timestamp = Regex("""(?:交易|入账|到账)?时间\s*[:：]?\s*$WHEN""")
    private val completed = Regex("""(?:交易|转账|支付)?成功|已完成""")
    private val credited = Regex("""(?:款项)?已(?:入账|到账)""")

    fun parse(body: String): BankNotificationParser.Fields? {
        if (summary.containsMatchIn(body)) return null
        // 金额后的摘要可能提到“收到转账”。普通消费、明确退款等仍走原来的解析路径。
        val incoming = receipt.containsMatchIn(body.substringBefore('元'))
        val existing = if (incoming) null else BankNotificationParser.parseFields("", body)
        if (reversed.containsMatchIn(body)) return existing?.takeIf { it.kind == Kind.REFUND }
        if (existing != null && existing.kind != Kind.CREDIT) return existing

        val text = body.trim().replace(signature) {
            val name = it.value.drop(1).dropLast(1)
            if (name == "招商银行" || name == "招行" || BankApp.forName(name) != null) "" else it.value
        }.trim().replace(fieldComma, "，")
        val card = owner.find(text) ?: return existing
        val action = text.substring(card.range.last + 1)
        if (existing != null) {
            // 对方已到账不代表本人收入。只检查本人发起的动作，不能把“微信支付转入”等渠道当作付款。
            return existing.takeUnless {
                action.startsWith("向") || payment.matchesAt(action, 0) || debit.matchesAt(action, 0)
            }
        }
        if (ambiguous.containsMatchIn(action)) return null
        val verb = when {
            incoming -> receipt.matchAt(action, 0)
            else -> debit.matchAt(action, 0) ?: payment.matchAt(action, 0)
        } ?: return null
        val details = action.substring(verb.range.last + 1).trimEnd().removeSuffix(".")
        if (!validFields(details, incoming, requireSuccess = !incoming && !debit.matches(verb.value))) return null

        // 原文仍交由共用解析器检查敏感信息、拒绝词、对方卡尾、方向冲突和金额溢出。
        val kind = if (incoming) Kind.CREDIT else Kind.DEBIT
        return BankNotificationParser.parseFields(if (incoming) "入账" else "支出", text)
            ?.takeIf { it.kind == kind && it.tail == card.groupValues[1] }
    }

    private fun validFields(details: String, incoming: Boolean, requireSuccess: Boolean): Boolean {
        var posted = false
        var hasBalance = false
        var hasPayer = false
        var success = false
        // 括号内只接受有明确含义的字段，不能把负数、第二笔金额或状态说明当作渠道。
        val separated = details.replace(parentheses) {
            val info = it.groupValues[1].trim()
            if (payer.matches(info) || balance.matches(info) || channel.matches(info)) "，$info，" else it.value
        }
        for (part in separator.split(separated)) {
            val field = part.trim()
            when {
                field.isEmpty() -> continue
                !posted && amount.matches(field) -> {
                    posted = true
                    success = field.endsWith("成功")
                }
                !posted && incoming && field == "一笔" -> continue
                incoming && !hasPayer && payer.matches(field) -> hasPayer = true
                incoming && channel.matches(field) -> continue
                posted && !hasBalance && balance.matches(field) -> hasBalance = true
                posted && note.matches(field) -> continue
                posted && completed.matches(field) -> success = true
                posted && incoming && credited.matches(field) -> continue
                timestamp.matches(field) -> continue
                else -> return false
            }
        }
        return posted && (!requireSuccess || success)
    }
}
