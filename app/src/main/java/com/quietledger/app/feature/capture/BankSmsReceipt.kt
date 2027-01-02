package com.quietledger.app.feature.capture

import com.quietledger.app.core.engine.notify.BankApp
import com.quietledger.app.core.engine.notify.BankNotificationParser
import com.quietledger.app.core.engine.notify.NotifyEvent.BankMovement.Kind
import com.quietledger.app.core.model.Money

/** 银行短信特有的收款回执。先核验完整原文，再逐字段确认本人卡、收款动作和唯一动账金额。 */
internal object BankSmsReceipt {
    private const val NAME = """[\u4e00-\u9fffA-Za-z*＊×·]{1,32}"""
    private const val INCOMING = """(?:他行|跨行|本行)来账"""
    private const val KIND = """(?:跨行汇款|跨行转账|转账|汇款|工资|薪资|货款|$INCOMING)"""
    private const val ONE = """(?:一笔|1笔)"""
    private const val CURRENT = """(?:本次|当次|此次|本笔|该笔|此笔|这笔)"""
    private const val TAIL = """(?:尾号|尾数|尾码|末四位|后四位|末4位|后4位)"""
    private val receipt = Regex(
        """(?:(?:已经?)?收到了?(?!退货款)$ONE?(?:$KIND|(?:来自|由)?($NAME?)(?:发起|转来|汇来|转给您|汇给您|向您|转入|汇入)?的?$ONE?$KIND)|""" +
            """$INCOMING)(?!退款|退回|退费)""",
    )
    private val creditAdvice = Regex("""(?:(?:跨行汇款|跨行转账|汇款|转账)[，,；;、]?)?(?:账户)?贷记入账""")
    private const val NET_TRANSFER = """手机银行收入[（(]网转[）)]"""
    private val netTransferLabel = Regex(NET_TRANSFER)
    private val creditDetails = Regex("""(?:商户(?:名称)?[:：]($NAME)|资金来源[:：](?:微信支付|支付宝|财付通))""")
    private val memoLabel = Regex("""(?:交易)?(?:备注|摘要|附言|商户|用途)[:：]""")
    private val whitespace = Regex("""[\s\p{Zs}]+""")
    // 数字间空白不能拼成金额；相邻的姓名与金额标签也要保留边界。
    private val fieldBreak = Regex(
        """(?<=\d)[\s\p{Zs}]+(?=\d)|(?<!$CURRENT)(?<![\s\p{Zs}])[\s\p{Zs}]+""" +
            """(?=(?:入账|到账|交易|转账|汇款|实收)?金额|余额|可用余额|实收|交易时间)""",
    )
    private val compactStatus = Regex("""[\s\p{Zs}，,。；;、:：·|｜\-]+""")
    private val conflict = Regex(
        """未|待|撤|拒|驳回|作废|失效|无效|废止|不(?:成立|通过|受理|予|成功|生效|入账|到账|可用)|""" +
            """锁定|拦截|挂账|止付|冻结|终止|中止|阻断|关闭|取消|冲[正销账]|失败|退[回汇费票款还]|""" +
            """尚在|正在|清算|结算中|处理中|入账中|到账中|转账中|在途|审核|复核|核实中|核查|受理|""" +
            """暂存|暂缓|暂停|延迟|延后|挂起|预约|预计|将于|计划|即将|次日|明日|明天|稍后|""" +
            """非本人|非您|对方已到账|异常|过期|提醒设置|仅供|演示|示例|测试|模拟|(?:请|需)确认|""" +
            """延时|不确定|尚需|须确认|缓付|不符|无须|作罢|终结|作销|样例|他人收款|对方收款|""" +
            """下个?(?:周|星期|工作日|月)|后天|后日|未来|""" +
            """(?:同步|核查|审批|汇款|排队|核对|清分|受理|解付|划拨|复查|结转)中""",
    )
    private val unsafe = Regex(
        """申请|确认|请求|点击|参与|活动|领取|奖励|红包|可享|返现|优惠|抽奖|领券|""" +
            """累计|共计|合计|总计|汇总|总额|重复|(?:第[一1]|另有?[一1]?|[多几数两二三四五六七八九十百02-9]|\d{2,})笔|""" +
            """收款[人方]|收款账户|(?:转出|汇出)(?![人方])|消费|扣款|支出|""" +
            """请核对|请查收|退|校验|核验|查看详情|待办|预告|预计|可能|如果|假如""",
    )
    private val specialName = Regex(
        """余额|卡号|$TAIL|账户|账号|对方|他人|向|收款|收到|付款|支付|转账|汇款|到账|入账|转入|交易|笔|""" +
            """预计|尚|正在|将|暂|被|拒|已|未|失败|通知|提醒|提示|撤|退|确认|请求|请|是否|金额|合计|累计|总计""",
    )

    fun conflicts(body: String) = conflict.containsMatchIn(body.replace(compactStatus, ""))

    // “消费12元，摘要：收到转账”仍按消费处理。金额字段也可能排在交易类型之前。
    fun isReceipt(body: String): Boolean {
        if ("收" !in body && "来账" !in body) return false
        val compact = body.replace(whitespace, "")
        val match = netTransferLabel.find(compact) ?: receipt.find(compact) ?: return false
        val prefix = compact.substring(0, match.range.first)
        if (memoLabel.containsMatchIn(prefix.substringAfterLast('，').substringAfterLast(';').substringAfterLast('；'))) return false
        return match.groupValues.getOrNull(1) !in setOf("微信支付", "支付宝", "财付通")
    }

    private const val TITLE = """(?:银行|账户|账号|银行卡|卡片|余额|交易|资金|动账|收款|转账|汇款|入账|到账|收入|收支|温馨)""" +
        """(?:资金|余额|交易|动账|入账|到账|收支|收款|转账|汇款){0,2}(?:变动|变更|变化|明细|成功)?(?:通知|提醒|提示|信息|短信)"""
    private val titleField = Regex("""$TITLE[】\]）)]?[:：]?""")

    // 收款标题可位于账户后，不能单凭“入账通知”给没有收款动作的短信定方向。
    fun hasIndependentCredit(body: String): Boolean {
        val details = body.replace(titleField, "，")
        return details == body || BankNotificationParser.parseFields("", details)?.kind == Kind.CREDIT
    }

    private val header = Regex("""^(?:尊敬的客户[，,：:]?|$TITLE[：:，,]?)""")
    private val sign = Regex("""^[【\[（(][^】\]）)]{2,24}[】\]）)]|[【\[（(][^】\]）)]{2,24}[】\]）)]$""")
    private val title = Regex("""$TITLE|(?:账户|资金|余额)变动|(?:短信|手机)银行""")
    private val bankName = Regex("""[\u4e00-\u9fffA-Za-z]{0,10}银行""")
    private val footer = Regex(
        """(?:(?:如有疑问|详情)[，,]?(?:请)?(?:致电|拨打|咨询)(?:我行)?(?:客服(?:热线|电话)?)?95\d{3}|""" +
            """详情请(?:查询|查阅)?(?:我行)?手机银行(?:查询|查看)?|敬?请您?(?:(?:注意|留意)?查收|知悉|知晓|收悉|留意)|""" +
            """特此通知|感谢(?:您)?(?:使用)?(?:我行)?(?:手机银行|短信服务)?|感谢您的支持|谢谢您?)[。！!;；]?$""",
    )

    private fun isHeader(name: String): Boolean {
        if (title.matches(name)) return true
        val bank = name.removeSuffix("信使")
        if (bank == "招行" || BankApp.forName(bank) != null) return true
        return bankName.matches(name) && !unsafe.containsMatchIn(name) && !specialName.containsMatchIn(name)
    }

    private fun content(body: String): String {
        var text = body.trim().trimEnd('。', '.', '！', '!')
        // 只剥离明确的标题、银行签名与服务尾注，正文中的“收到转账通知”不能当作已到账。
        repeat(3) {
            val rest = text.replace(sign) {
                val name = it.value.drop(1).dropLast(1)
                if (isHeader(name)) "" else it.value
            }.replace(header, "").replace(footer, "").trim(' ', '。', '.', '，', ',', '：', ':', '；', ';', '\n')
            if (rest == text) return text
            text = rest
        }
        return text
    }

    private const val PURPOSE = """(?:工资|代发|薪资|社保|医保|公积金|养老金|退休金|补贴|奖金|理财|备用金|生活费|消费|还款|结算|收款|付款|主|副|电子|数字|校园|公务|交通|ETC)"""
    private const val ACCOUNT = """(?:个人)?(?:[一二三ⅠⅡⅢI]{1,3}类|活期(?:储蓄)?|储蓄|借记|人民币|结算|银行|$PURPOSE)?(?:账户|账号|户(?!名))"""
    private const val CARD = """(?:$ACCOUNT|存折|卡号|(?:信用卡|贷记卡|借记卡|储蓄卡|银行卡|结算卡|龙卡|卡片|卡|${PURPOSE}卡)(?:$ACCOUNT)?)"""
    private val owner = Regex(
        """(?:您(?:的|名下)?|贵户)?(?:$CARD(?:的)?[（(【\[]?)?$TAIL(?:为|是)?[:：]?[（(【\[]?[*＊]*(\d{4})(?!\d|年|月|元)""" +
        """|(?:您(?:的|名下)?|贵户)?$CARD[:：]?(?:[*＊]{2,}|[（(【\[][*＊]*)(\d{4})(?!\d|年|月|元)""" +
            """|(?:您|贵户)(\d{4})(?=的?$CARD)""",
    )
    private val cardSuffix = Regex("""[）)】\]]?(?:的?$CARD)?(?:[（(]活期[）)])?[:：]?""")
    private const val DAY = """(?:今[天日]|[本当]日|(?:\d{4}年)?\d{1,2}月\d{1,2}[日号]|(?:\d{4}[-/])?\d{1,2}[-/]\d{1,2}|\d{4}\.\d{1,2}\.\d{1,2})"""
    private const val CLOCK = """(?:上午|下午|凌晨|晚上)?(?:[01]?\d|2[0-3])(?:[:：][0-5]\d(?:[:：][0-5]\d|分)?|[时点](?:[0-5]?\d分?(?:[0-5]?\d秒)?)?)"""
    private val timestamp = Regex(
        """刚刚|刚才|方才|(?:(?:交易|入账|到账|转账|汇款|发生)?(?:时间|日期)[:：]?|(?:您)?[于在])?(?:$DAY(?:$CLOCK)?|$CLOCK)(?![\d.元])""",
    )
    private const val NUMBER = """(?:\d{1,3}(?:,\d{3})+|\d+)(?:\.\d{1,2})?"""
    private const val YUAN = """(?:(?:人民币|CNY|RMB|[¥￥])[:：]?[¥￥]?\+?${NUMBER}元?|\+?${NUMBER}元)"""
    private const val POSTING = """(?:实际)?(?:到账|入账|实收|收妥)"""
    private const val AMOUNT_LABEL = """$CURRENT?(?:(?:交易|转账|汇款|收款|来账|收入|$POSTING)?金额(?:标签)?|$POSTING)"""
    private val amount = Regex("""(?:${AMOUNT_LABEL}为?[:：]?)?$YUAN""")
    private val balance = Regex(
        """(?:当前|最新|本次交易后|交易后|现有|现)?(?:账户|卡内|卡)?(?:活期|人民币|账面|本币)?(?:可用|可取)?(?:余额|结余|可用额度)为?[:：]?$YUAN""",
    )
    private val channel = Regex("""(?:交易渠道[:：]?)?(?:(?:手机|网上|电子)银行|网银|(?:本行|他行|跨行)(?:来账)?)""")
    // 成功、完成仅描述状态，不能替代收款动作。带金额的“本次到账”优先按金额字段解析。
    private const val SUBJECT = """$CURRENT?(?:[该此本]?(?:款项?|资金|交易|转账|汇款))?"""
    private const val POSTED = """(?:已经?(?:成功|完成)?(?:入账|到账|收妥)(?:成功)?|成功(?:入账|到账|收妥)|(?:入账|到账|收妥)成功)"""
    private val status = Regex("""(?:$SUBJECT(?:$POSTED|已经?完成|(?:已经?)?成功)|$CURRENT$POSTING)[:：]?""")
    // 仅直接收款金额后紧跟明确的金额复述和入账确认，才允许将复述折叠。余额、另一笔交易均不能跨越。
    private val restatedAmount = Regex(
        """($YUAN)[，,；;、|｜]+$CURRENT?金额(?:为[:：]?|[:：])($YUAN)(?=[，,。；;、|｜]+$SUBJECT$POSTED)""",
    )
    private val numeric = Regex(NUMBER)

    private val label = Regex("""(?:交易|业务|动账)(?:类型|种类|内容)[:：]""")
    private val divider = Regex("""[，。；;、|｜（）()\[\]【】]+|(?<!\d),|,(?!\d)""")
    private val singleCount = Regex("""$CURRENT?(?:(?:到账|入账|收款)?(?:数量|笔数)[为是:：]?|已经?|成功|单笔)?$ONE""")
    private val measure = Regex("""(?:金额)?计[:：]?(?=$YUAN)""")
    // 户名可能紧挨“本次到账”等字段，按后续标签划界，不能把金额标签误作人名的一部分。
    private val payer = Regex(
        """(?:(?:汇款|付款|转账|打款|转出|汇出|付)(?:[人方]|单位|户名)|来自|交易对方|对方)""" +
            """(?:姓名|户名|名称)?[:：为]?[“"「『（(]?($NAME?)[”"」』）)]?""" +
            """(?=$|$divider|$AMOUNT_LABEL|$balance|$status|$receipt|人民币|CNY|RMB|[¥￥\d])""",
    )
    private const val NOTE = """(?:交易|转账|汇款)?(?:附言|备注|摘要|用途)"""
    // 没有冒号时，必须同时找到成对的引号。闭引号也可能直接连接下一个字段。
    private val note = Regex(
        """$NOTE(?:[:：]?(?:“([^“”]{1,60})”|「([^「」]{1,60})」|『([^『』]{1,60})』|"([^"]{1,60})")""" +
            """|[:：]([^，,。；;|｜“”「」『』"]{1,60}))""",
    )
    private val unsafeNote = Regex(
        """^(?:已|正|尚|被|暂|非|需|须|请|将|不|无法|禁止|注意)|(?:中|无效|作废|挂起|受限)$|""" +
            """通知|提醒|提示|$TAIL|卡号|账号|账户|收到|到账|入账|转入|汇入|余额|金额|将(?:转账|汇款)|[¥￥]|\d+(?:元|角|分)""",
    )

    // 每次从当前位置消费一个完整字段；出现未识别片段就停止，不能跳过它去找下一个金额。
    private val fields = listOf(
        divider, owner, receipt, creditAdvice, creditDetails, timestamp, titleField, singleCount, label, channel,
        balance, restatedAmount, amount, status, measure, payer, note,
    )

    // 工行网转的收入金额紧跟动作，余额后的对方账号可能也含“****1234”，不能再作为本人卡尾。
    private val netTransfer = Regex("""$NET_TRANSFER[:：]?$YUAN""")
    private val payerAccount = Regex(
        """(?:交易)?对方(?:(?:账号|账户|卡号|银行卡|卡)$TAIL?|$TAIL)?[:：为]?""" +
            """(?:\d{0,6}[*＊]{1,18}\d{4}|\d{4}|\d{12,24})(?=$|$divider)""",
    )
    private val netTransferFields = listOf(
        divider, owner, timestamp, titleField, netTransfer, balance, payerAccount, payer, note, status,
    )
    private val wideDigit = Regex("""[０-９]""")
    private val groupingComma = Regex("""(?<=\d)，(?=\d)""")

    private fun cents(yuan: String): Long? = numeric.find(yuan)?.let { Money.fromYuan(it.value) }?.takeIf { it > 0 }

    fun parse(body: String): BankNotificationParser.Fields? {
        if (conflicts(body) || BankNotificationParser.rejectsBody(body)) return null
        val isNetTransfer = netTransferLabel.containsMatchIn(body.replace(whitespace, ""))
        val patterns = if (isNetTransfer) netTransferFields else fields
        // 先转换原文中数字之间的全角逗号，再插入分隔符，避免把“5 123元”拼成千分位。
        val source = if (isNetTransfer) {
            body.replace(wideDigit) { (it.value.single() - '０').toString() }
                .replace('．', '.').replace(groupingComma, ",")
        } else body
        val text = content(source.replace(fieldBreak, "，").replace(whitespace) {
            if ('\n' in it.value || '\r' in it.value) "，" else ""
        })
        if (unsafe.containsMatchIn(text)) return null

        var tail: String? = null
        var hasAmount = false
        var action: Regex? = null
        var hasPayer = false
        var hasPayerAccount = false
        var counted = false
        var balanceText: String? = null
        val normalized = StringBuilder()
        var pos = 0
        while (pos < text.length) {
            val (field, match) = patterns.firstNotNullOfOrNull { pattern ->
                pattern.matchAt(text, pos)?.let { pattern to it }
            } ?: return null
            pos = match.range.last + 1
            when (field) {
                divider -> continue
                titleField -> {
                    if (action != null) return null
                    continue
                }
                singleCount -> {
                    if (counted) return null
                    counted = true
                }
                measure -> if (!counted || hasAmount) return null
                owner -> {
                    if (tail != null || (hasPayer && !match.value.startsWith("您"))) return null
                    tail = match.groupValues.drop(1).first { it.isNotEmpty() }
                    cardSuffix.matchAt(text, pos)?.let { pos = it.range.last + 1 }
                    normalized.append("尾号").append(tail).append("账户，")
                    continue
                }
                creditDetails -> {
                    if (action != creditAdvice || hasPayer || specialName.containsMatchIn(match.groupValues[1])) return null
                    hasPayer = true
                }
                netTransfer -> {
                    if (tail == null || action != null) return null
                    action = field
                    hasAmount = true
                }
                payerAccount -> {
                    if (action != netTransfer || hasPayerAccount) return null
                    hasPayerAccount = true
                    continue
                }
                receipt, creditAdvice -> {
                    // “收到跨行汇款（他行来账）”中的括注说明渠道，没有第二笔收款。
                    if (action != null && channel.matches(match.value) &&
                        text.getOrNull(match.range.first - 1) in listOf('（', '(') &&
                        text.getOrNull(pos) in listOf('）', ')')) continue
                    if (action != null || tail == null) return null
                    action = field
                    if (match.value.contains("一笔") || match.value.contains("1笔")) counted = true
                    if (text.getOrNull(pos) == ':' || text.getOrNull(pos) == '：') pos++
                    val name = match.groupValues.getOrNull(1).orEmpty()
                    if (name.isNotEmpty()) {
                        if (hasPayer || specialName.containsMatchIn(name)) return null
                        hasPayer = true
                    }
                }
                balance -> {
                    if (balanceText != null) return null
                    balanceText = match.value
                    continue
                }
                restatedAmount -> {
                    if (action == null || hasAmount) return null
                    val (original, repeated) = match.destructured
                    val first = cents(original) ?: return null
                    if (first != cents(repeated)) return null
                    hasAmount = true
                    normalized.append(original).append('，')
                    continue
                }
                amount -> {
                    if (hasAmount) return null
                    hasAmount = true
                }
                payer -> {
                    val name = match.groupValues[1]
                    if (hasPayer || specialName.containsMatchIn(name)) return null
                    if (isNetTransfer && action == null) return null
                    hasPayer = true
                    normalized.append(if (isNetTransfer) "对方户名：" else "付款人").append(name).append('，')
                    continue
                }
                note -> {
                    val memo = match.groupValues.drop(1).first { it.isNotEmpty() }.trim('（', '）', '(', ')')
                    if (unsafeNote.containsMatchIn(memo) || amount.containsMatchIn(memo)) return null
                }
            }
            normalized.append(match.value).append('，')
        }
        if (action == null || tail == null || !hasAmount) return null
        // 余额只移动到末尾，不参与交易金额或方向判断；其余字段保留给共用解析器复核。
        val result = BankNotificationParser.parseFields("入账", normalized.append(balanceText.orEmpty()).toString())
        return result?.takeIf { it.kind == Kind.CREDIT && it.tail == tail }
    }
}
