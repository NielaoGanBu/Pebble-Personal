package com.quietledger.app.core.engine.notify

import com.quietledger.app.core.engine.notify.NotifyEvent.BankMovement
import com.quietledger.app.core.engine.notify.NotifyEvent.BankMovement.Kind
import com.quietledger.app.core.engine.payment.PayChannel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 合成模板，不含真实通知。 */
class BankNotificationParserTest {
    private val at = 1_797_600_000_000L
    private fun rows(text: String, bank: BankApp = BankApp.ICBC, title: String = bank.label) =
        NotificationRouter.routeAll(NotificationPayload(bank.packageName, title, text, postTime = at))
            .map { it as BankMovement }

    @Test fun thirteenPersonalAppsHandleDifferentDebitsAndStripBalance() {
        val samples = mapOf(
            BankApp.ICBC to "您尾号1234的储蓄卡12月27日12:19在青竹书店消费人民币12.34元，余额999.00元。",
            BankApp.CCB to "您尾号为1234的龙卡快捷支付12.34元，可用余额888.00元",
            BankApp.ABC to "您借记卡(1234)于12月27日支出人民币12.34元。商户名称：青竹书店",
            BankApp.BOC to "您账户尾号1234于12:34通过财付通扣款￥12.34，交易后余额为123.45元",
            BankApp.BOCOM to "您的银行卡（1234）通过支付宝转出12.34元",
            BankApp.PSBC to "您尾号 1234 账户于12月27日消费12.34元，活期余额1,000.40元",
            BankApp.PAB to "您的卡号后四位1234，消费CNY12.34，可用额度9,992.22元",
            BankApp.CITIC to "您尾号为1234的信用卡快捷支付人民币12.34元，商户：财付通-青竹书店",
            BankApp.SPDB to "您尾号1234的卡发生一笔支出，金额：12.34元，余额1.00元",
            BankApp.CEB to "您账户1234于12月27日付款12.34元，商家：青竹书店",
            BankApp.CIB to "您卡号****1234快捷支付RMB12.34元",
            BankApp.CMBC to "尾号1234借记卡支出金额：¥12.34，账户余额为86.12元",
            BankApp.CGB to "您尾号1234银行卡消费人民币￥12.34元，剩余额度20.30元",
        )
        assertEquals(BankApp.entries.toSet(), samples.keys)
        for ((bank, text) in samples) {
            val event = rows(text, bank).singleOrNull()
            assertEquals(text, bank, event?.bank)
            assertEquals(text, "1234", event?.cardLast4)
            assertEquals(text, Kind.DEBIT, event?.kind)
            assertEquals(text, 1234L, event?.amountCents)
            assertEquals(text, at, event?.occurredAt)
        }
    }

    @Test fun creditsRefundsAndChannelsAreDistinct() {
        for (bank in BankApp.entries) {
            val credit = rows("您尾号1234账户工资转入人民币1,234.56元，余额99,000元", bank).single()
            assertEquals(Kind.CREDIT, credit.kind)
            assertEquals(123456L, credit.amountCents)
            val refund = rows("尾号1234的账户收到消费退款入账12.34元，商户：支付宝-青竹书店", bank).single()
            assertEquals(Kind.REFUND, refund.kind)
            assertEquals(PayChannel.ALIPAY, refund.channel)
            assertEquals("青竹书店", refund.merchantRaw)
        }
        val wx = rows("尾号1234财付通-青竹书店消费12.34元").single()
        assertEquals(PayChannel.WECHAT, wx.channel)
        assertEquals("青竹书店", wx.merchantRaw)
        assertEquals("青竹书店", rows("您尾号1234的储蓄卡在【青竹书店】消费12.34元").single().merchantRaw)
        assertEquals("青竹书店", rows("尾号1234消费12.34元\n商户：青竹书店\n余额66.00元").single().merchantRaw)
        assertNull(rows("您已消费12.34元").single().cardLast4)
        assertEquals("1234", rows("尾号1234，余额300元", title = "支出￥12.34").single().cardLast4)
        assertEquals(Kind.DEBIT, rows("您的贷记卡(1234)消费12.34元").single().kind)
        assertEquals("青竹书店", rows("尾号1234于12月27日在青竹书店消费12元").single().merchantRaw)
        assertEquals("", rows("尾号1234消费12.34元，商户：6222 0000 1234 5678").single().merchantRaw)
    }

    @Test fun keepsMerchantAfterBalanceButNeverUsesBalanceOrDateAsCardEvidence() {
        val wx = rows("借记卡(1234)支出12.00元，余额580.30元，商户：财付通-青竹书店").single()
        assertEquals("青竹书店", wx.merchantRaw)
        assertEquals(PayChannel.WECHAT, wx.channel)
        assertEquals(1200L, wx.amountCents)
        assertEquals("青竹书店", rows("尾号1234支出12元，商户：青竹书店 余额120.30元").single().merchantRaw)
        assertNull(rows("您的账户2026-12-27 12:19消费12元").single().cardLast4)
        assertNull(rows("您的账户2026/12/27转入12元").single().cardLast4)
    }

    @Test fun skipSensitiveNonTransactionsAndAmbiguousAmounts() {
        for (text in listOf(
            "尾号1234线上支付12元，验证码234567", "您将于明天扣款12元", "预授权冻结12元", "已消费12美元",
            "消费12.00美元，折合人民币86元", "您消费失败，余额888元", "退款申请已受理12元", "快捷支付失败，12元",
            "满100元立减10元", "您尾号1234的信用卡账单应还款123元", "您活期余额12345.00元", "消费后余额40.00元",
            "支出1.999元", "消费人民币12.345元", "消费0元", "消费12元、消费14元", "转入12.50元并转出",
            "扣款人民币99999999999999999999元", "尾号1234扣款到账户尾号5678，12.00元", "您没有成功支付12元",
            "动态口令：476738，消费12元", "取消退款12元", "退款12元未到账", "交易验证码：123456，消费¥9.00", "消费12元，退款12元", "付款12.00", "您收到一条新消息"
        )) assertTrue(text, rows(text).isEmpty())
        assertTrue(rows("您尾号1234消费12.34元", title = "动态验证码").isEmpty())
    }

    @Test fun rejectAuthenticationEvenAfterMerchantBalanceOrLineBreaks() {
        val debit = "尾号1234快捷支付12元，商户：青竹书店"
        for (code in listOf("验证码", "短信码", "短 信 码", "验\n证码", "动态码", "校验码", "OTP")) {
            assertTrue(code, rows("$debit\r\n$code：123456").isEmpty())
            assertTrue(code, rows("$debit，余额98元，$code：123456").isEmpty())
            assertTrue(code, rows(debit, title = code).isEmpty())
        }
        assertTrue(rows("$debit\n短信码：123456\n转入15元").isEmpty())
        assertEquals("", rows("$debit 123456").single().merchantRaw)
        assertEquals("青竹书店", rows("$debit\r交易时间：12:30").single().merchantRaw)
        assertEquals("HOTPOT", rows("尾号1234消费12元，商户：HOTPOT").single().merchantRaw)
    }

    @Test fun skipProposalsFailuresAndThresholdsButKeepCompletedReminders() {
        for (body in listOf(
            "拟于明日扣款12元，请确保余额充足", "拟快捷支付12元", "将自动扣款12元", "预约转出12元",
            "消费12元未通过", "转入12元未通过审核", "扣款12元未获授权", "支付12元，交易取消",
            "已设置消费提醒，单笔消费超过12元将发送短信", "单笔交易金额大于12元时发送消费提醒",
            "每笔支出12元及以上时提醒您",
        )) assertTrue(body, rows("尾号1234$body").isEmpty())
        assertEquals(Kind.DEBIT, rows("消费提醒：尾号1234已扣款12元，余额30元").single().kind)
        assertEquals(Kind.CREDIT, rows("动账提醒：尾号1234已转入12元").single().kind)
    }

    @Test fun counterpartyTailCannotIdentifyTheCard() {
        for (body in listOf(
            "您已向尾号1234的账户转出12元", "您转出12元至中国银行借记卡(1234)",
            "转出12元，收款方：张某（尾号1234）", "您已转出12元，收款账户1234",
            "转入12元，付款方卡号****1234", "尾号1234的账户向您转入12元",
        )) assertTrue(body, rows(body).isEmpty())
        assertEquals("5678", rows("您尾号5678向尾号1234的账户转出12元").single().cardLast4)
        assertEquals("5678", rows("尾号1234向您尾号5678账户转入12元").single().cardLast4)
        assertTrue(rows("尾号1234、尾号5678，转出12元").isEmpty())
    }

    @Test fun scaleExplicitWanYuanExactlyAndRejectUnsupportedOrOverflowingUnits() {
        for (amount in listOf("人民币1.2万元", "1.20万元", "￥1.2 万元", "CNY1.20万元")) {
            assertEquals(amount, 1_200_000L, rows("尾号1234转入$amount，余额2万元").single().amountCents)
        }
        assertEquals(120L, rows("尾号1234转入人民币1.2，余额2万元").single().amountCents)
        for (amount in listOf("人民币1.2万", "人民币1.2亿元", "￥1.2千元", "人民币1.234万元",
            "人民币9223372036855万元", "1.2万元和12元")) {
            assertTrue(amount, rows("尾号1234转入$amount").isEmpty())
        }
    }

    @Test fun collapsedRowsKeepMultiplicityAndNeverBorrowForeignData() {
        val line = "尾号1234消费12.34元"
        val payload = NotificationPayload(BankApp.CCB.packageName, "账户变动", "共三笔", listOf(line, line, "转入56元"), at)
        assertEquals(listOf(1234L, 1234L, 5600L), NotificationRouter.routeAll(payload).map { (it as BankMovement).amountCents })
        assertTrue(NotificationRouter.routeAll(payload.copy(packageName = "com.icbc.impostor")).isEmpty())
        val own = NotificationNotice("cmb.pb", "a", "shared", "招商银行")
        val other = NotificationNotice(BankApp.CCB.packageName, "b", "shared", text = line)
        assertTrue(assemblePayload(own, listOf(other), at).textLines.isEmpty())
    }
}
