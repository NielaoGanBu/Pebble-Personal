package com.quietledger.app.feature.capture

import com.quietledger.app.core.engine.notify.BankApp
import com.quietledger.app.core.engine.notify.BankNotificationParser
import com.quietledger.app.core.engine.notify.NotificationPayload
import com.quietledger.app.core.engine.notify.NotifyEvent.BankMovement.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BankSmsParsingTest {
    private fun assertIncoming(body: String, tail: String, cents: Long) {
        val fields = BankSms.parse(body)
        assertEquals(body, Kind.CREDIT, fields?.kind)
        assertEquals(body, tail, fields?.tail)
        assertEquals(body, cents, fields?.cents)
    }

    @Test fun purposeCardNamesMaskedPayersTitlesAndPoliteFootersRemainFields() {
        for (body in listOf(
            "您工资卡尾号1234收到转账，付款人户名：张*，入账金额12.30元，余额90元",
            "您备用金账户（尾号1234）收到一笔跨行汇款，付款人：李**，交易金额12.30元，余额90元",
            "【账户变动通知】您社保卡尾号1234收到转账，付款方姓名“王某”，到账金额12.30元，余额90元。谢谢",
            "动账提醒：您主卡尾号1234收到转账，本次一笔，付款人户名（陈某），实收12.30元，余额90元，请知悉",
            "您尾号1234的生活费账户收到跨行汇款，来自赵某，入账金额12.30元，余额90元",
        )) assertIncoming(body, "1234", 1230L)
    }

    @Test fun titlesCountsLabelsAndFutureStatesAreDistinguished() {
        for (body in listOf(
            "【银行交易提醒】您尾号1234的借记卡收到转账，交易成功，到账金额12.30元，余额90元",
            "您尾号1234的卡收到一笔转账，已入账，入账金额12.30元，余额90元，感谢您使用手机银行",
            "收支信息：您尾号1234的卡收到跨行汇款，收妥金额12.30元，余额90元",
            "您尾号1234的卡收到一笔跨行汇款，金额标签：12.30元，余额90元",
        )) assertIncoming(body, "1234", 1230L)
        for (status in listOf("测试数据", "未来周次到账", "下周到账", "下个工作日到账", "尚在清算")) {
            assertNull(status, BankSms.parse("您尾号1234的卡收到转账12.30元，余额90元，附言：“$status”"))
        }
    }

    @Test fun payerStopsBeforeThePostingVerbEvenWithoutAComma() {
        for (action in listOf("收到转账", "收到跨行汇款")) {
            for (payer in listOf("付款户名：林＊", "付款人户名“何某”", "付款方户名:周×明", "汇款户名李**")) {
                for (posted in listOf("本次到账", "当次入账金额为", "，本笔实际到账：", " 此次实收金额",
                    "，本次到账，金额为", "，本笔 入账金额：")) {
                    assertIncoming("您尾号0316的卡$action，$payer${posted}人民币1,056.07元，余额63元", "0316", 105607L)
                }
            }
        }
    }

    @Test fun aSuccessStatusCanTouchAnAmountLabelOrAQuotedNote() {
        for (action in listOf("收到转账", "收到跨行汇款")) {
            for (detail in listOf(
                "成功，本笔金额：12.30元，附言“日常”", "已成功该笔入账金额12.30元，摘要：「餐补」",
                "交易成功本次到账金额为12.30元，转账附言“差旅费”", "入账成功，此笔金额人民币12.30，备注『家用』",
                "，附言“材料费”本笔金额12.30元", "，金额12.30元，汇款附言“项目，尾款”",
                "已成功，本笔 金额12.30元，交易摘要：“出差”", "成功：本笔交易金额12.30元，备注“餐费”",
            )) assertIncoming("您尾号0316卡$action$detail，可用余额950元", "0316", 1230L)
        }
    }

    @Test fun aSingleReceiptCanSpecifyTheCountAndUseAMeasureBeforeItsAmount() {
        for (action in listOf("收到转账", "收到跨行汇款")) {
            for (detail in listOf(
                "一笔计人民币56.07元，敬请查收。", "1笔，计56.07元。请您知悉！", "一笔，计￥56.07，余额12元，敬请知悉",
                "，到账数量1笔，金额56.07元，余额90元", "，数量：1笔，金额56.07元，余额90元",
                "一笔，计人民币56.07元，余额99元，请留意查收。【中国银行】",
                "一笔，计人民币56.07元，敬请知晓。", "一笔，金额计56.07元，余额500元，谢谢您！",
            )) assertIncoming("您尾号0316的卡$action$detail", "0316", 5607L)
        }
    }

    @Test fun titlesAfterTheAccountAreSeparateFromTheCompletedReceipt() {
        for (action in listOf("收到转账", "收到跨行汇款")) {
            for (title in listOf("账户入账交易通知，", "【资金入账通知】：", "转账到账提醒：", "入账成功通知：")) {
                for (status in listOf("款项已成功到账", "该笔款项已入账", "款已到账", "这笔资金已经入账")) {
                    assertIncoming("您尾号0316的卡，$title${action}12.30元，余额800元，$status", "0316", 1230L)
                }
            }
            assertIncoming("您尾号0316的卡：资金入账交易通知，${action}12.30元，该款项已到账", "0316", 1230L)
            assertIncoming("您尾号0316的卡入账通知：${action}12.30元，该笔款项已完成入账", "0316", 1230L)
        }
        assertIncoming("您尾号0316的卡入账通知：已转入12.30元，余额800元", "0316", 1230L)
    }

    @Test fun aTitleOrAQuotedNoteNeverSuppliesPaymentEvidence() {
        val account = "您尾号0316的银行卡"
        for (detail in listOf(
            "入账通知：金额12元", "资金入账通知：余额50元", "收到转账通知，金额50元，余额90元",
            "收到转账，转账入账通知：金额12元", "收到转账，收到跨行汇款12元", "收到转账一笔，计12元，计20元",
            "收到转账两笔计12元", "收到转账，付款户名：对方尾号0001，本次到账12元", "收到转账，付款户名林*，余额12元",
            "收到转账，附言“到账12元”，余额90元", "收到转账12元，附言“另收9元”", "收到转账12元，备注“尾号9999”",
            "收到转账，付款户名林*本次到账12元，余额13元，到账15元", "收到转账，付款户名：甲*本次到账-12元",
            "收到转账，付款人户名“李*”，本笔金额1,23.40元", "收到转账，附言“车费，金额12元，余额60元",
            "收到转账，计12元", "收到转账一笔合计12元", "收到转账一笔共计12元", "收到转账一笔计-12元",
            "收到转账，付款户名：张某，附言“尾码9999”，本次到账12元", "收到转账，付款账号****1234元",
            "收到转账12元，付款人张某提示", "收到转账12元，附言“收款提醒”", "收到转账，付款人王某尚需入账12元",
        )) assertNull(detail, BankSms.parse(account + detail))
        for (state in listOf("交易作废", "已拒收", "尚在清算", "待确认", "测试数据", "模拟交易", "下周二到账",
            "下个星期三入账", "后天到账", "付款方已撤回", "尚未到账", "他人收款", "点击参加活动", "验证码1368")) {
            val message = "${account}资金入账通知：收到转账一笔计12元，余额80元，附言“$state”，敬请查收"
            assertNull(message, BankSms.parse(message))
            assertNull(state, BankSms.parse("${account}收到跨行汇款12元，备注“$state”"))
        }
    }

    @Test fun aNegativeStatusAnywhereOverridesAPostedLookingReceipt() {
        for (status in listOf("已拒收", "交易作废", "尚在清算", "已拒付", "已失效", "款项被拦截",
            "银行已驳回", "正在结算", "尚在核查", "已挂账", "暂不入账", "入账中", "非本人收款",
            "收款待复核", "已冲销", "交易被终止", "已止付", "对方取消", "转账未完成", "交易不成立",
            "拒 收", "尚在清\u200b算", "暂存款项", "计划明天入账", "已退汇", "款项被锁定")) {
            for (verb in listOf("收到跨行汇款", "收到转账", "转入")) {
                val body = "尾号0234的借记卡${verb}87元；可用余额1,234元，附言：$status"
                assertNull(body, BankSms.parse(body))
            }
        }
    }

    @Test fun aNoticeHeaderIsSeparateFromWhetherTheTransactionWasCompleted() {
        for (body in listOf(
            "【中国工商银行】动账提醒：您的尾号0046的借记卡收到转账300.70元。余额721元。",
            "【账户变动通知】您尾号0046的银行卡收到跨行汇款，入账金额为300.70元【交通银行】",
            "【建设银行】您尾号0046卡收到转账300.70元，余额88元。如有疑问请致电95533。",
            "账户通知：您尾号0046的储蓄卡收到跨行汇款人民币300.70元，请注意查收。",
            "【农行】交易提醒\n卡号：****0046｜交易类型：收到转账｜金额：300.70元｜可用余额：20元",
        )) assertIncoming(body, "0046", 30070L)
        for (body in listOf(
            "【入账提醒】您尾号0046账户收到转账申请，实收300元", "尾号0046账户收到转账通知，入账金额300元",
            "【转账通知】尾号0046账户将收到转账300元", "【交易失败】您尾号0046借记卡收到转账300元",
            "【账户提醒】您尾号0046账户收到转账300元，请点击链接查收", "尾号0046卡收到转账300元，请确认收款",
            "【收款提醒】对方尾号0046的卡收到转账300元", "【交易通知】收款方尾号0046卡收到跨行汇款300元",
        )) assertNull(body, BankSms.parse(body))
    }

    @Test fun ownCardEvidenceAndTransactionTimeHaveMultiplePositions() {
        for (account in listOf("您的信用卡（尾号0891）", "您尾号为0891的贷记卡", "您尾号0891的一类账户",
            "您借记卡(0891)", "您尾号0891的活期账户", "您卡号末四位0891", "您的银行卡尾号：0891",
            "您尾号[0891]的储蓄卡", "您尾号0891的借记卡账户", "您账号****0891")) {
            for (time in listOf("于3月7日8时", "于03/07 08:12:50", "在2026年3月7日 08:10", "今日08:12")) {
                assertIncoming("$account${time}收到跨行汇款7.05元", "0891", 705L)
            }
        }
        assertIncoming("2026-03-07 08:09:10，您尾号0891的卡收到转账7.05元，余额123元", "0891", 705L)
        assertIncoming("您于3月7日08:10尾号0891的银行卡收到转账7.05元，交易时间08:10。", "0891", 705L)
        assertIncoming("您尾号0891账户收到转账7.05元（03月07日08:10），余额23元", "0891", 705L)
    }

    @Test fun payerAmountAndBalanceAreDistinctRegardlessOfFieldOrder() {
        for (body in listOf(
            "您尾号1703借记卡收到周某的跨行汇款12.30元，余额19.52元",
            "尾号1703的卡收到来自张**转账人民币12.30元，账户余额6000元",
            "尾号1703的银行卡收到李某转账12.30元（手机银行）",
            "尾号1703卡收到了由赵某发起的一笔跨行汇款，金额12.30元",
            "您1703账户收到转账（付款方户名：李某），实际入账金额：12.30元，余额为800元",
            "【工商银行】尾号1703的借记卡收到转账，付款人陈某，余额800元；实收金额12.30元",
            "您尾号1703账户收到跨行汇款，入账金额12.30元；余额800元；汇款人姓名：刘某。",
            "动账通知：您尾号1703的卡于09:30收到转账，来自王某，摘要：劳务收入，金额为人民币12.30元",
            "卡号尾号1703，交易金额：12.30元，交易类型：收到转账，当前余额67元",
            "【交通银行】您尾号1703的借记卡收到跨行汇款，金额：12.30元，交易对方：陈某，交易后可用余额20元。",
            "您尾号1703的活期储蓄账户于12月5号12:23收到转账 付款人：陈某 入账金额12.30元 可用余额764元",
            "您尾号1703的信用卡收到一笔来自王某转入的跨行汇款12.30元，款项已入账。",
            "您1703的卡收到转账，付款方（李某），金额为12.30元，交易后账户余额80元。",
        )) assertIncoming(body, "1703", 1230L)
    }

    @Test fun aPayerLabelCannotSubstituteForTheOwnerOrTheAmount() {
        for (body in listOf(
            "收到张某向李某的转账12元，付款人卡尾号1234，已到账", "收款人卡号****1234收到转账12元",
            "您尾号1234账户收到转账，付款人卡号****5678，入账金额12元",
            "尾号1234借记卡收到跨行汇款，汇款人王某，余额12元", "您尾号1234账户收到余额12元的转账",
            "您尾号1234的卡收到转账，余额12元，金额20元，另收1元", "您尾号1234卡收到转账12元，交易金额12元",
            "尾号1234账户收到汇款失败通知，金额12元", "您尾号1234账户收到对方的转账请求，金额为12元",
            "您尾号1234卡收到即将到账的转账12元", "您尾号1234卡收到已作废的跨行汇款12元",
            "尾号1234卡收到对方尾号5678的转账12元", "您的手机尾号1234收到转账12元",
            "您的账户收到转账12元，付款人尾号1234", "【银行通知】尾号1234卡收到退款的转账12元",
            "尾号1234卡收到转账1 234.56元", "尾号1234卡收到转账1-234元", "尾号1234卡收到跨行汇款12元，详情请登录手机银行查询。",
        )) assertNull(body, BankSms.parse(body))
    }

    @Test fun recentReceiptsAndInterbankAdviceHaveOneOwnerAndOnePostedAmount() {
        for (verb in listOf("收到他行来账", "已收到一笔跨行来账", "收到了本行来账", "收到货款",
            "收到一笔汇款", "收到转账", "收到跨行汇款", "账户贷记入账")) {
            for (time in listOf("刚刚", "刚才", "于9月3日 16:45", "本日09:27")) {
                assertIncoming("【招商银行】贵户尾号0031的借记卡$time$verb" + "16.05元，余额2,005元", "0031", 1605L)
            }
        }
        assertIncoming("您的银行卡尾号0031 2026-06-17 07:45收到他行来账16.05元；款项已入账", "0031", 1605L)
        assertIncoming("您尾号0031账户贷记入账16.05元，附言：交通费，已到账", "0031", 1605L)
    }

    @Test fun singleCreditsAndRefundsKeepTheirOriginalEvidence() {
        val card = "您尾号0031的借记卡"
        assertIncoming(card + "收到跨行汇款16.05元（他行来账）", "0031", 1605L)
        assertIncoming(card + "跨行汇款，贷记入账16.05元", "0031", 1605L)
        val credit = card + "贷记入账16.05元"
        assertEquals("云山", BankSms.parse("$credit，商户：云山")?.merchant)
        assertEquals("WECHAT", BankSms.parse("$credit，资金来源：微信支付")?.channel?.name)
        assertEquals(Kind.REFUND, BankSms.parse(card + "退款16.05元，贷记入账")?.kind)
    }

    @Test fun aSinglePostedReceiptMayRepeatItsOwnAmountWithDifferentYuanFormatting() {
        for (verb in listOf("收到跨行汇款", "账户贷记入账", "收到他行来账", "收到一笔汇款", "收到转账", "收到货款")) {
            for (detail in listOf(
                "1,201.30元，金额为1201.3元，款项已入账", "人民币1201.30元；\n本笔金额：￥1,201.30，已到账。余额1元",
                "1201.3元，\n金额为：人民币1,201.30元；入账成功，余额1201.30元",
            )) assertIncoming("您尾号0412借记卡今日09:52$verb$detail", "0412", 120130L)
        }
    }

    @Test fun repeatedNumbersMustNotMergeBalancesOtherCardsOrTwoReceipts() {
        for (verb in listOf("收到跨行汇款", "账户贷记入账", "收到他行来账", "收到转账")) {
            val prefix = "您尾号0412账户刚刚$verb"
            for (detail in listOf(
                "12元，金额为12.01元，已到账", "12元，金额为12元", "12元，12元，已到账",
                "12元，另一笔金额为12元，已到账", "12元，余额60元，金额为12元，已到账",
                "12元，金额为12元，款项已入账，收到货款12元", "12元，金额为12元，已到账，金额为12元",
                "12元，金额为12元，已到账，尾号1234账户", "12元，金额为12元，已到账，付款人卡号****1234",
                "12元，金额为-12元，已入账", "12元，金额为12.001元，已到账", "12元，交易金额12元，已入账",
                "余额12元", "12元，金额为12元，已入账，余额30元，余额90元",
                "12元，金额为12元，已到账，附言：另有一笔", "12元，金额为12元，已入账，合计2笔",
                "0元，金额为0元，已到账", "92233720368547759元，金额为92233720368547759元，已入账",
            )) assertNull(prefix + detail, BankSms.parse(prefix + detail))
        }
        for (verb in listOf("收到两笔他行来账", "收到多笔转账", "收到第二笔汇款", "收到转账又收到他行来账",
            "收到重复的转账", "收到两笔的转账", "收到汇款，另收到他行来账")) {
            val body = "您尾号0412的卡刚刚" + verb + "12元，金额为12元，已入账"
            assertNull(body, BankSms.parse(body))
        }
    }

    @Test fun recentOrRepeatedReceiptNeverOverridesAnExplicitConflict() {
        for (verb in listOf("收到他行来账", "收到跨行汇款", "贷记入账", "收到货款")) {
            val body = "尾号0072的卡刚刚" + verb + "26.04元"
            for (suffix in listOf("，款项已到账", "，金额为26.04元，已入账")) {
                for (warning in listOf("已撤回", "预计明日到账", "交易作废", "尚在清算", "测试交易", "下周到账",
                    "交易失败", "模拟入账", "验证码7265", "点击领取", "对方收款", "请确认", "转出1元", "资金将转账")) {
                    val message = "$body$suffix，备注：“$warning”"
                    assertNull(message, BankSms.parse(message))
                }
                for (who in listOf("对方", "汇款人", "付款人", "手机", "收款方")) {
                    assertNull(who, BankSms.parse(who + body + suffix))
                }
            }
        }
    }

    @Test fun postedInterbankRemittanceIsIncome() {
        assertIncoming("尾号8807账户收到跨行汇款1,514.70元", "8807", 151470L)
        assertIncoming("您尾号0087的账户已收到跨行汇款人民币15.07元。", "0087", 1507L)
    }

    @Test fun postedTransferUsesItsOwnAmountEvenWithABalance() {
        assertIncoming("您尾号6507账户收到转账1,833.70元，余额5005.51元", "6507", 183370L)
        assertIncoming("尾号6507账户收到转账0.01元，可用余额5,005.51元。", "6507", 1L)
        assertIncoming("【交通银行】您尾号6507账户收到转账12元，已到账", "6507", 1200L)
        assertIncoming("您6507账户收到转账12元，余额33元【交通银行】", "6507", 1200L)
    }

    @Test fun receiptKeepsThePayeesCardAndOnlyThePostedAmount() {
        assertIncoming("您9215账户收到跨行汇款，汇款人张某，入账金额26.35元；活期余额人民币50,649.75元", "9215", 2635L)
        assertIncoming("【中国银行】您尾号0089的储蓄卡于11月6日09:32收到转账，付款人：陈某，实收3,001.05元。可用余额80,000元", "0089", 300105L)
        assertIncoming("尾号3129的卡今日收到跨行汇款一笔，金额为人民币1.09元\n余额：233元", "3129", 109L)
        assertIncoming("您尾号8654借记卡于08:16收到跨行汇款34.50元", "8654", 3450L)
        assertIncoming("您8286账户收到转账2.16元；活期余额人民币20,284.76元", "8286", 216L)
    }

    @Test fun datesBankChannelsAndNotesAreIndependentOfTheReceiptAmount() {
        for (verb in listOf("收到跨行汇款", "收到转账")) {
            for (detail in listOf("（手机银行）12元，备注：出差餐费", "（他行来账）12元；附言：设计费",
                "：12元", "\n人民币12.00元", "，金额为12元", "一笔，金额12元")) {
                assertIncoming("您尾号7001的银行卡\n$verb$detail。可用余额32元", "7001", 1200L)
            }
            assertIncoming("【中国农业银行】今日08:07，您尾号7001借记卡已${verb}12元,余额:33元", "7001", 1200L)
            assertIncoming("您尾号7001的卡于2026年3月7日 09:12:05${verb}12元；交易时间：09:12:05【农业银行】", "7001", 1200L)
        }
    }

    @Test fun postedReceiptsAndConfirmedPaymentsAreDirectional() {
        for (action in listOf("收到工资", "收到货款", "收到一笔汇款", "他行来账", "收到来自周某的转账")) {
            assertIncoming("您尾号0234借记卡于09:13${action}76.01元；活期余额99元", "0234", 7601L)
        }
        for (action in listOf("向王某转账89.05元成功", "发生借方交易89.05元", "支付物业费89.05元，交易成功")) {
            val body = "您0234账户今日$action，余额3,000元"
            val fields = BankSms.parse(body)
            assertEquals(body, Kind.DEBIT, fields?.kind)
            assertEquals(body, "0234", fields?.tail)
            assertEquals(body, 8905L, fields?.cents)
        }
    }

    @Test fun amountLabelsPayerAndBalanceCanFollowTheTimeAndCardInDifferentOrders() {
        for (body in listOf(
            "您的借记卡尾号0876于3月1日9时32分收到跨行汇款，汇款金额为56.07元，付款人：唐某，余额33元",
            "您尾号0876的银行卡今日下午3:15收到转账（网银），转账金额人民币56.07元；交易后余额为175元",
            "您尾号0876的账户于03-01 09:10收到转账（付款人：周某）56.07元（余额230元）",
            "您尾号0876借记卡收到转账，付款人王**，实际到账56.07元 余额90元",
            "您尾号0876借记卡收到了来自王某的转账人民币56.07，余额人民币90.00",
            "【招行】您尾号0876卡收到转账,56.07元,可用余额3,225.70元",
            "您尾号0876银行卡于15:34收到跨行汇款，汇款人：陈某，入账金额为人民币56.07元，账户可用余额100元",
            "【中国银行】您尾号0876的借记卡收到转账，交易金额为：56.07元，入账时间：03-14 19:05",
            "【中国银行】您尾号0876的卡收到跨行汇款56.07元，款项已入账，交易时间2026-12-30 09:17:08。",
        )) assertIncoming(body, "0876", 5607L)
    }

    @Test fun aPaymentChannelInTheDescriptionDoesNotReverseIncome() {
        for (action in listOf("微信支付转入", "微信支付收入", "收到微信支付转账入账")) {
            assertIncoming("您尾号1234的借记卡${action}1,234.56元", "1234", 123456L)
        }
        for (action in listOf("向李某转账", "支付房租", "向尾号2345的银行卡转账")) {
            assertNull(BankSms.parse("您尾号1234的卡${action}12元，对方已到账"))
        }
    }

    @Test fun reversedPaymentsAndCountsDoNotPostButConfirmedRefundsStillDo() {
        for (body in listOf(
            "尾号4321的卡今日转出87元，交易已撤销", "您4321账户转出12元，余额3元，转账已撤回",
            "您4321账户昨日共消费15.36元，合计3笔；活期余额23元", "尾号4321借记卡本周共消费8元",
            "尾号4321的卡消费98元，余额123元，共计3笔", "您尾号4321借记卡向孙某转账1元，待确认",
            "您尾号4321借记卡支付房租12元，交易失败", "您尾号4321借记卡向孙某转账1元",
            "您尾号4321借记卡将发生借方交易12元", "您尾号4321借记卡昨日收到工资共计1,200元",
            "您尾号4321借记卡发生借方交易12元，已到账", "您尾号4321借记卡发生借方交易12元成功，次日到账",
        )) assertNull(body, BankSms.parse(body))
        assertEquals(Kind.REFUND, BankSms.parse("尾号4321消费撤销12元")?.kind)
        assertEquals(Kind.REFUND, BankSms.parse("尾号4321交易已撤销，12元已原路退回")?.kind)
    }

    @Test fun neverTrustAnotherCardStatusOrAnAmbiguousAmountInAReceipt() {
        val owner = "您尾号0101借记卡于08:16"
        val receipt = "${owner}收到跨行汇款"
        for (body in listOf(
            "收款方尾号0101的卡收到转账12元", "汇款人尾号0101借记卡收到转账12元",
            "您向尾号0101的卡转账12元成功", "尾号0101的卡向尾号2345账户收到转账12元",
            "转账已到账，付款人卡号0101，12元", "您绑定手机尾号0101收到转账12元",
            "${receipt}，汇款人尾号9999，入账金额12元", "${receipt}，汇款人李某，余额55元",
            "${receipt}12元，实收10元", "${receipt}1元；活期余额55元；入账2元",
            "${receipt}一笔，金额为12.345元", "${receipt}（待确认）12元",
            "${receipt}通知，入账金额12元", "${receipt}，入账金额12元，备注：已撤销",
            "${receipt}12元。可用余额55元，附言：尚未到账", "${receipt}12元，附言：退款",
            "${receipt}12元，附言：点击参与活动", "${receipt}12元，余额33元\n动态校验号：4532",
            "${receipt}12元，备注：请核对到账", "${receipt}12元，附言：付款已撤销",
            "${receipt}12元，备注：暂缓入账", "${receipt}12元，备注：转账异常",
            "${receipt}12元，付款人：甲某，汇款人：乙某", "${receipt}12元（余额15元），余额23元",
            "${receipt}12元，汇款金额13元", "${receipt}（付款人：尾号1234）12元",
            "${receipt}，汇款金额21元，交易已撤销，已退款", "${owner}向王某转账12元，已到账",
            "${owner}收到转账，付款人张某，实收12元；余额55元，转账失败",
            "${owner}收到转账12元，即可参与活动", "${owner}收到货款12元，预计明天入账",
            "${owner}收到工资入账通知12元", "${owner}收到一笔汇款，合计12元",
        )) assertNull(body, BankSms.parse(body))
    }

    @Test fun incomingTransferRequiresOneUnambiguousCompletedMovement() {
        for (verb in listOf("收到跨行汇款", "收到转账")) {
            val receipt = "尾号6507账户${verb}12元"
            for (body in listOf(
                "尾号6507账户即将${verb}12元", "尾号6507账户未${verb}12元",
                "尾号6507账户将${verb}12元，次日到账", "尾号6507账户尚未${verb}12元，请核对到账情况",
                "尾号6507账户本月累计${verb}12元，已到账", "尾号6507账户未${verb}12元，请确认是否已入账",
                "$receipt，待到账", "$receipt，预计明日入账", "$receipt，交易失败",
                "$receipt，已撤销", "$receipt，余额33元，入账已撤销", "$receipt，已取消",
                "$receipt，已退款", "$receipt，原路退回", "$receipt，退款处理中",
                "尾号6507账户本月累计${verb}12元", "$receipt，合计2笔",
                "$receipt，验证码123456", "$receipt，点击领取奖励", "【待处理】$receipt",
                "$receipt，已转出", "$receipt，余额33元，转出1元",
                "$receipt，手续费1元", "$receipt、15元", "$receipt，余额33元，另有15元",
                "尾号6507账户$verb，余额33元", "尾号6507账户${verb}-12元",
                "尾号6507账户${verb}1,23.40元", "尾号6507账户${verb}0元",
                "对方尾号6507账户${verb}12元", "绑定手机尾号6507账户${verb}12元",
            )) assertNull(body, BankSms.parse(body))
        }
        assertEquals(Kind.DEBIT, BankSms.parse("尾号6507账户转出12元，余额33元")?.kind)
        assertEquals(Kind.DEBIT, BankSms.parse("尾号6507账户消费12元，摘要：收到转账")?.kind)
        assertEquals(Kind.REFUND, BankSms.parse("尾号6507账户收到退款12元")?.kind)
        assertEquals(Kind.REFUND, BankSms.parse("尾号6507账户收到转账退款12元，已入账")?.kind)
    }

    @Test fun aggregateAmountsInEitherWordOrderAreNotPostedMovements() {
        val bank = BankApp.ICBC
        for (summary in listOf("累计转入", "转入累计", "合计转出", "共计收入", "累计 入账", "汇总扣款", "总计转入")) {
            val body = "尾号1234账户本月${summary}500元"
            assertNull(body, BankSms.parse(body))
            val notice = NotificationPayload(bank.packageName, bank.label, body, postTime = 1L)
            assertTrue(body, BankNotificationParser.parse(notice, bank).isEmpty())
        }
        assertEquals(Kind.CREDIT, BankSms.parse("尾号1234账户转入500元，余额900元")?.kind)
        assertEquals(Kind.DEBIT, BankSms.parse("尾号1234账户消费12元，商户：累计消费书店")?.kind)
    }

    @Test fun summariesCancellationsAndScheduledChargesAreNotMovements() {
        for (body in listOf(
            "尾号1234信用卡本期账单消费总额5000元",
            "尾号1234本月支出合计5000元",
            "尾号1234消费12元交易已取消",
            "尾号1234消费12元，余额88元，交易已经取消",
            "您尾号1234卡将在明日10时扣款12元请保持余额充足",
            "您尾号1234卡将在明日10时扣款12元，请保持余额充足。",
        )) assertNull(body, BankSms.parse(body))
    }

    @Test fun phoneSuffixCannotSupplyOrOverrideCardEvidence() {
        for (suffix in listOf("绑定手机尾号1234", "预留手机号后四位1234", "联系电话（尾号为1234）")) {
            assertNull(suffix, BankSms.parse("您的账户支出12元，$suffix"))
            assertEquals(suffix, "5678", BankSms.parse("您尾号5678账户支出12元，$suffix")?.tail)
        }
    }

    @Test fun shortCodesNeverReachMerchantExtractionEvenWithoutAWarning() {
        val debit = "尾号1234账户支出12元，商户：书店"
        for (suffix in listOf(
            " 动态校验号：4532，切勿泄漏", " 动态校验号：4532", " 校\u200b验 号：4532",
            "，余额88元\n校验号4532", " 4532，切勿泄露",
        )) assertNull(suffix, BankSms.parse(debit + suffix))

        val bank = BankApp.ICBC
        val notice = NotificationPayload(bank.packageName, bank.label, debit, postTime = 1L)
        assertTrue(BankNotificationParser.parse(notice.copy(title = "动态校验号"), bank).isEmpty())
        assertTrue(BankNotificationParser.parse(notice.copy(text = "$debit\n校验号4532\n转入1元"), bank).isEmpty())
    }

    @Test fun reversedChargeInTheSameMessageIsNotASecondMovement() {
        for (body in listOf(
            "尾号1234消费20.20元，本笔已冲正",
            "【工商银行】您尾号1234借记卡消费人民币20.20元，本笔交易已经冲正。",
            "尾号1234扣款20.20元，商户：青竹书店\n该笔交易已被冲正",
            "尾号1234支付20.20元，余额300元；本次支付冲正成功",
            "尾号1234支出￥20.20，此笔 已 冲正【工商银行】",
            "尾号1234消费20.20元已冲正，备注：退款已到账",
            "尾号1234消费20.20元，本笔已冲正，商户：原交易退款到账",
            "尾号1234消费20.20元，本笔已冲正，退款尚未到账",
            "尾号1234消费20.20元，商户：青竹书店 本笔已冲正",
            "尾号1234消费20.20元，该笔交易已由系统自动冲正",
            "尾号1234消费20.20元，本笔已冲正，若退款到账，请留意",
            "尾号1234消费20.20元，本笔已冲正，退款到账时间以银行为准",
            "尾号1234消费20.20元，备注：本笔已冲正",
            "尾号1234消费20.20元，本笔已冲正，退款预计明日到账",
            "尾号1234消费20.20元，余额300元，本笔已冲正，退款已到账18元",
            "尾号1234消费20.20元，本笔待冲正",
            "尾号1234消费20.20元，冲正中",
            "尾号1234消费20.20元，冲正已取消",
        )) assertNull(body, BankSms.parse(body))
        assertEquals(Kind.DEBIT, BankSms.parse("尾号1234消费20.20元，商户：冲正书店")?.kind)
    }

    @Test fun aChargeAmountDoesNotBecomeARefundWhenTheStatusWordingChanges() {
        for (charge in listOf("消费20.20元", "扣款人民币20.20元", "支出￥20.20")) {
            for (suffix in listOf(
                "本笔已全额冲正", "该交易已被银行冲正", "本笔已完成冲正", "交易冲正",
                "系统已在后台自动整笔冲正", "该笔交易由发卡行原额冲正", "本笔已处理完毕（冲 正）",
                "本次已做冲正处理，备注：退款已到账", "本笔已完成冲正，商户：原交易退款到账",
            )) {
                for (separator in listOf("，商户：青竹书店，", "，商户：青竹书店 ", "，余额100元；", "\n")) {
                    val body = "尾号1234$charge$separator$suffix"
                    assertNull(body, BankSms.parse(body))
                }
            }
        }
        assertNull(BankSms.parse("尾号1234本笔消费已被银行冲正，金额20.20元"))
        assertNull(BankSms.parse("尾号1234本笔已全额冲正，消费金额20.20元"))
        assertEquals(Kind.DEBIT, BankSms.parse("尾号1234消费20.20元，商户： 冲正书店")?.kind)
    }

    @Test fun partialOrUnsettledReversalsNeverBorrowTheChargeAmount() {
        val charge = "尾号1234消费20.20元，商户：青竹书店，"
        for (suffix in listOf(
            "本笔已部分冲正", "本笔已完成部分冲正，退款已到账", "本次冲正50%，款项已到账",
            "本笔已部 分冲正，退款已到账", "本笔已完成冲正，退款已到账，退还8",
            "本笔已冲正，退款已到账，冲正金额不详", "交易类型：冲正",
            "已全额冲正，退款已到账9元", "原交易流水号A103，部分冲正", "本笔冲正，已退回，实退金额为8.20",
            "已全额冲正，可用额度100元，退款已到账9元", "余额100元，冲正金额9.00元",
            "冲正已受理，原交易流水号A103", "该交易尚未全额冲正，原订单号A103",
            "该交易已被银行冲正，退款尚在清算", "该交易已冲正，退款已到账，冲正失败",
            "已冲正，退款已到账，原交易已作废", "该笔已完成冲正，退款已到账，实退金额5",
        )) assertNull(suffix, BankSms.parse(charge + suffix))
        for (prefix in listOf("尚待系统自动", "申请", "未完成", "正在办理", "模拟")) {
            assertNull(prefix, BankSms.parse("尾号1234" + prefix + "冲正金额20.20元"))
        }
    }

    @Test fun aReversalWithItsOwnAmountOrAnExplicitReferenceKeepsItsEvidence() {
        for (detail in listOf(
            "交易冲正金额为20.20元", "消费冲正人民币20.20元，商户：青竹书店",
            "交易金额20.20元，交易类型：冲正，商户：青竹书店",
            "消费20.20元，商户：青竹书店，已全额冲正，退款已到账，余额100元",
            "消费20.20元，已被银行冲正，款项已原路退回", "收到退款20.20元，商户：冲正书店",
        )) {
            val result = requireNotNull(BankSmsMovement.parse("尾号1234$detail")) { detail }
            assertEquals(detail, Kind.REFUND, result.fields.kind)
            assertEquals(detail, 2020L, result.fields.cents)
            assertEquals(detail, false, result.reviewOnly)
        }
        for (detail in listOf(
            "原消费20.20元已全额冲正", "本笔已完成冲正，原订单号A332，金额20.20元",
            "消费20.20元，交易冲正，原交易流水号：A332", "部分冲正金额20.20元，已入账",
            "退款20.20元已到账，原交易部分冲正", "消费20.20元，本笔已被银行冲正，原交易时间2026.12.21 11:10",
            "消费20.20元，本笔余额异常，该交易执行冲正处理，原订单号：A332",
        )) {
            val result = requireNotNull(BankSmsMovement.parse("尾号1234$detail")) { detail }
            assertEquals(detail, Kind.REFUND, result.fields.kind)
            assertEquals(detail, 2020L, result.fields.cents)
            assertTrue(detail, result.reviewOnly)
        }
    }

    @Test fun independentReversalPostedRefundAndOriginalReferenceKeepRefundSemantics() {
        for (body in listOf(
            "尾号1234冲正20.20元", "尾号1234消费冲正20.20元，余额300元",
            "尾号1234消费20.20元，本笔已冲正，退款已到账",
            "尾号1234消费20.20元，本笔已冲正，款项已原路退回",
            "尾号1234消费20.20元，余额300元，本笔已冲正，退款已到账",
            "尾号1234消费20.20元，已冲正入账",
            "尾号1234消费20.20元，本笔已冲正，您的退款已到账",
            "尾号1234消费20.20元，本笔已冲正，已全额退款",
            "尾号1234原消费20.20元已冲正",
            "尾号1234消费20.20元，本笔已冲正，原交易流水号：A1028",
        )) {
            val fields = BankSms.parse(body)
            assertEquals(body, Kind.REFUND, fields?.kind)
            assertEquals(body, "1234", fields?.tail)
            assertEquals(body, 2020L, fields?.cents)
        }
    }

    @Test fun pendingAndCancelledRefundsCannotReverseTheOriginalDebit() {
        for (body in listOf(
            "您尾号5678消费的12元正在退款，请耐心等待。",
            "您尾号5678消费的12元正在为您办理退款",
            "尾号5678退款12元，退款已取消",
            "尾号5678交易已取消，退款12元待到账",
            "尾号5678消费的12元将原路退回",
        )) assertNull(body, BankSms.parse(body))
    }

    @Test fun preservesPostedChargesCreditsAndRefunds() {
        val debit = requireNotNull(BankSms.parse("您1234账户今日10时已扣款12元\n商户：书店\n余额88元"))
        assertEquals(Kind.DEBIT, debit.kind)
        assertEquals("1234", debit.tail)
        assertEquals("书店", debit.merchant)
        assertEquals(1200L, debit.cents)
        assertEquals("明日书店", BankSms.parse("您尾号1234在明日书店消费12元")?.merchant)
        assertEquals(Kind.CREDIT, BankSms.parse("尾号1234账户工资已到账5000元")?.kind)
        for (body in listOf(
            "您尾号5678消费的12元已退款到账",
            "尾号5678交易已取消，退款12元已入账",
            "尾号5678订单已取消，12元已原路退回",
            "尾号5678收到消费退款入账12元，商户：书店",
            "尾号5678退款12元，商户：书店",
            "尾号5678消费撤销12元",
        )) {
            val refund = requireNotNull(BankSms.parse(body)) { body }
            assertEquals(body, Kind.REFUND, refund.kind)
            assertEquals(body, 1200L, refund.cents)
            assertEquals(body, "5678", refund.tail)
        }
    }
}
