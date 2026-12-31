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
