package com.quietledger.app.feature.capture

import com.quietledger.app.core.engine.notify.BankApp
import com.quietledger.app.core.engine.notify.BankNotificationParser
import com.quietledger.app.core.engine.notify.NotifyEvent.BankMovement.Kind

/** 银行短信特有的收款回执。先核验完整原文，再逐字段确认本人卡、收款动作和唯一动账金额。 */
internal object BankSmsReceipt {
    private const val NAME = """[\u4e00-\u9fffA-Za-z*＊·]{1,32}"""
    private const val KIND = """(?:跨行汇款|跨行转账|转账|汇款|工资|薪资|货款)"""
    private const val ONE = """(?:一笔|1笔)"""
    private val receipt = Regex(
        """(?:(?:已经?)?收到了?(?!退货款)$ONE?(?:$KIND|(?:来自|由)?($NAME?)(?:发起|转来|汇来|转给您|汇给您|向您|转入|汇入)?的?$ONE?$KIND)|""" +
            """(?:他行|跨行|本行)来账)(?!退款|退回|退费)""",
    )
    private val memoLabel = Regex("""(?:交易)?(?:备注|摘要|附言|商户|用途)[:：]""")
    private val whitespace = Regex("""[\s\p{Zs}]+""")
    // 数字间空白不能拼成金额；相邻的姓名与金额标签也要保留边界。
    private val fieldBreak = Regex(
        """(?<=\d)[\s\p{Zs}]+(?=\d)|[\s\p{Zs}]+(?=(?:入账|到账|交易|转账|汇款|实收)?金额|余额|可用余额|实收|交易时间)""",
    )
    private val compactStatus = Regex("""[\s\p{Zs}，,。；;、:：·|｜\-]+""")
    private val conflict = Regex(
        """未|待|撤|拒|驳回|作废|失效|无效|废止|不(?:成立|通过|受理|予|成功|生效|入账|到账|可用)|""" +
            """锁定|拦截|挂账|止付|冻结|终止|中止|阻断|关闭|取消|冲[正销账]|失败|退[回汇费票款还]|""" +
            """尚在|正在|清算|结算中|处理中|入账中|到账中|转账中|在途|审核|复核|核实中|核查|受理|""" +
            """暂存|暂缓|暂停|延迟|延后|挂起|预约|预计|将于|计划|即将|次日|明日|明天|稍后|""" +
            """非本人|非您|对方已到账|异常|过期|提醒设置|仅供|演示|示例|测试短信|模拟交易|(?:请|需)确认|""" +
            """延时|不确定|尚需|须确认|缓付|不符|无须|作罢|终结|作销|测试数据|测试样本|样例|""" +
            """下周|下星期|下个工作日|下月|未来|""" +
            """(?:同步|核查|审批|汇款|排队|核对|清分|受理|解付|划拨|复查|结转)中""",
    )
    private val unsafe = Regex(
        """通知|提醒|提示|申请|确认|请求|点击|参与|活动|领取|奖励|红包|可享|返现|优惠|抽奖|领券|""" +
            """累计|共计|合计|总计|汇总|总额|收款[人方]|收款账户|(?:转出|汇出)(?![人方])|消费|扣款|支出|""" +
            """请核对|请查收|退|校验|核验|查看详情|待办|预告|预计|可能|如果|假如""",
    )
    private val specialName = Regex(
        """余额|卡号|尾号|账户|账号|对方|他人|向|收款|付款|支付|转账|汇款|到账|入账|转入|交易|""" +
            """预计|尚|正在|将|暂|被|拒|已|未|失败|通知|撤|退|确认|请求|请|是否|金额|合计|累计|总计""",
    )

    fun conflicts(body: String) = conflict.containsMatchIn(body.replace(compactStatus, ""))

    // “消费12元，摘要：收到转账”仍按消费处理。金额字段也可能排在交易类型之前。
    fun isReceipt(body: String): Boolean {
        if ("收" !in body && "来账" !in body) return false
        val compact = body.replace(whitespace, "")
        val match = receipt.find(compact) ?: return false
        val prefix = compact.substring(0, match.range.first)
        if (memoLabel.containsMatchIn(prefix.substringAfterLast('，').substringAfterLast(';').substringAfterLast('；'))) return false
        return match.groupValues[1] !in setOf("微信支付", "支付宝", "财付通")
    }

    private const val TITLE = """(?:银行|账户|账号|银行卡|卡片|余额|交易|资金|动账|收款|转账|汇款|入账|到账|收入|收支|温馨)""" +
        """(?:资金|余额|交易|动账|入账|收支)?(?:变动|变更|变化|明细|成功)?(?:通知|提醒|提示|信息|短信)"""
    private val header = Regex("""^(?:尊敬的客户[，,：:]?|$TITLE[：:，,]?)""")
    private val sign = Regex("""^[【\[（(][^】\]）)]{2,24}[】\]）)]|[【\[（(][^】\]）)]{2,24}[】\]）)]$""")
    private val title = Regex("""$TITLE|(?:账户|资金|余额)变动|(?:短信|手机)银行""")
    private val bankName = Regex("""[\u4e00-\u9fffA-Za-z]{0,10}银行""")
    private val footer = Regex(
        """(?:(?:如有疑问|详情)[，,]?(?:请)?(?:致电|拨打|咨询)(?:我行)?(?:客服(?:热线|电话)?)?95\d{3}|""" +
            """详情请(?:查询|查阅)?(?:我行)?手机银行(?:查询|查看)?|请(?:您)?(?:注意查收|知悉|查收)|""" +
            """特此通知|感谢(?:您)?(?:使用)?(?:我行)?(?:手机银行|短信服务)?|谢谢|请知悉|请留意)[。！!;；]?$""",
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
    private const val ACCOUNT = """(?:个人)?(?:[一二三ⅠⅡⅢI]{1,3}类|活期(?:储蓄)?|储蓄|借记|人民币|结算|银行|$PURPOSE)?(?:账户|账号|户)"""
    private const val CARD = """(?:$ACCOUNT|存折|卡号|(?:信用卡|贷记卡|借记卡|储蓄卡|银行卡|结算卡|龙卡|卡片|卡|${PURPOSE}卡)(?:$ACCOUNT)?)"""
    private const val TAIL = """(?:尾号|尾数|尾码|末四位|后四位|末4位|后4位)"""
    private val owner = Regex(
        """(?:您(?:的|名下)?|贵户)?(?:$CARD(?:的)?[（(【\[]?)?$TAIL(?:为|是)?[:：]?[（(【\[]?[*＊]*(\d{4})(?!\d|年|月|元)""" +
        """|(?:您(?:的|名下)?|贵户)?$CARD[:：]?(?:[*＊]{2,}|[（(【\[][*＊]*)(\d{4})(?!\d|年|月|元)""" +
            """|(?:您|贵户)(\d{4})(?=的?$CARD)""",
    )
    private val cardSuffix = Regex("""[）)】\]]?(?:的?$CARD)?(?:[（(]活期[）)])?""")
    private const val DAY = """(?:今[天日]|[本当]日|(?:\d{4}年)?\d{1,2}月\d{1,2}[日号]|(?:\d{4}[-/])?\d{1,2}[-/]\d{1,2}|\d{4}\.\d{1,2}\.\d{1,2})"""
    private const val CLOCK = """(?:上午|下午|凌晨|晚上)?(?:[01]?\d|2[0-3])(?:[:：][0-5]\d(?:[:：][0-5]\d|分)?|[时点](?:[0-5]?\d分?(?:[0-5]?\d秒)?)?)"""
    private val timestamp = Regex(
        """(?:(?:交易|入账|到账|转账|汇款|发生)?(?:时间|日期)[:：]?|(?:您)?[于在])?(?:$DAY(?:$CLOCK)?|$CLOCK)(?![\d.元])""",
    )
    private const val NUMBER = """(?:\d{1,3}(?:,\d{3})+|\d+)(?:\.\d{1,2})?"""
    private const val YUAN = """(?:(?:人民币|CNY|RMB|[¥￥])[:：]?[¥￥]?\+?${NUMBER}元?|\+?${NUMBER}元)"""
    private val amount = Regex(
        """(?:(?:(?:交易|转账|汇款|收款|到账|入账|来账|收入|实收|收妥|本次|实际到账|实际入账)?金额(?:标签)?|实收|收妥|实际到账|实际入账|到账|入账)为?[:：]?)?($YUAN)""",
    )
    private val balance = Regex(
        """(?:当前|最新|本次交易后|交易后|现有|现)?(?:账户|卡内|卡)?(?:活期|人民币|账面|本币)?(?:可用|可取)?(?:余额|结余|可用额度)为?[:：]?$YUAN""",
    )
    private val payer = Regex(
        """(?:(?:汇款|付款|转账|打款|转出|汇出|付)(?:[人方]|单位|户名|账号)|来自|交易对方|对方(?:账号)?)""" +
            """(?:姓名|户名|名称)?[:：为]?[“"「『（(]?($NAME)[”"」』）)]?""",
    )
    private val note = Regex("""(?:交易|转账|汇款)?(?:附言|备注|摘要|用途)[:：]\s*([“"「『]?[^，,。；;\r\n|]{1,60}[”"」』]?)""")
    private val channel = Regex("""(?:交易渠道[:：]?)?(?:(?:手机|网上|电子)银行|网银|(?:本行|他行|跨行)(?:来账)?)""")
    private val status = Regex("""(?:该笔|本笔)?(?:款项|交易|转账|汇款)?(?:已(?:经)?(?:入账|到账|完成|收妥)|成功|入账成功|到账成功)""")
    private val label = Regex("""(?:(?:交易|业务|动账)(?:类型|种类|内容|摘要)[:：]|(?:已经?|成功)?$ONE)""")
    private val divider = Regex("""[，。；;、|｜（）()\[\]【】]+|(?<!\d),|,(?!\d)""")
    private val statusInNote = Regex("""^(?:[“"「『]?(?:已|正|尚|被|暂|非|需|须|请|将|不|无法|禁止|注意)|(?:中|无效|作废|挂起|受限)[”"」』]?)$""")
    private val singleCount = Regex("""(?:本次|该笔|单笔|共)?(?:一笔|1笔)""")
    private val titleField = Regex("""(?:账户|资金|余额|交易|动账|银行|收支|入账|到账|转账|汇款|收款)(?:变动|提醒|通知|提示|信息|短信)(?:[:：])?""")

    // 每次从当前位置消费一个完整字段；出现未识别片段就停止，不能跳过它去找下一个金额。
    private val fields = listOf(divider, owner, receipt, timestamp, titleField, singleCount, label, channel, status, balance, amount, payer, note)

    fun parse(body: String): BankNotificationParser.Fields? {
        if (conflicts(body) || BankNotificationParser.rejectsBody(body)) return null
        val text = content(body.replace(fieldBreak, "，").replace(whitespace) {
            if ('\n' in it.value || '\r' in it.value) "，" else ""
        })
        if (unsafe.containsMatchIn(text)) return null

        var tail: String? = null
        var hasAmount = false
        var received = false
        var hasPayer = false
        var balanceText: String? = null
        val normalized = StringBuilder()
        var pos = 0
        while (pos < text.length) {
            val (field, match) = fields.firstNotNullOfOrNull { pattern ->
                pattern.matchAt(text, pos)?.let { pattern to it }
            } ?: return null
            pos = match.range.last + 1
            when (field) {
                divider -> continue
                owner -> {
                    if (tail != null || (hasPayer && !match.value.startsWith("您"))) return null
                    tail = match.groupValues.drop(1).first { it.isNotEmpty() }
                    cardSuffix.matchAt(text, pos)?.let { pos = it.range.last + 1 }
                    normalized.append("尾号").append(tail).append("账户，")
                    continue
                }
                receipt -> {
                    // “收到跨行汇款（他行来账）”中的括注说明渠道，没有第二笔收款。
                    if (received && channel.matches(match.value)) continue
                    if (received || tail == null) return null
                    received = true
                    if (text.getOrNull(pos) == ':' || text.getOrNull(pos) == '：') pos++
                    val name = match.groupValues[1]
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
                amount -> {
                    if (hasAmount) return null
                    hasAmount = true
                }
                payer -> {
                    val name = match.groupValues[1]
                    if (hasPayer || specialName.containsMatchIn(name)) return null
                    hasPayer = true
                    normalized.append("付款人").append(name).append('，')
                    continue
                }
                note -> {
                    val memo = match.groupValues[1].trim(' ', '“', '”', '「', '」', '『', '』', '（', '）', '(', ')')
                    if (statusInNote.containsMatchIn(memo) || conflict.containsMatchIn(memo)) return null
                }
            }
            normalized.append(match.value).append('，')
        }
        if (!received || tail == null || !hasAmount) return null
        // 余额只移动到末尾，不参与交易金额或方向判断；其余字段保留给共用解析器复核。
        val result = BankNotificationParser.parseFields("入账", normalized.append(balanceText.orEmpty()).toString())
        return result?.takeIf { it.kind == Kind.CREDIT && it.tail == tail }
    }
}
