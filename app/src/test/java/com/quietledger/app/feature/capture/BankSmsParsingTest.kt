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
