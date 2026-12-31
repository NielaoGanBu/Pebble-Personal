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
