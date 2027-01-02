package com.quietledger.app.feature.capture

import com.quietledger.app.core.engine.notify.NotifyEvent.BankMovement.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class IcbcNetTransferSmsTest {
    private val prefix = "尾号1234卡1月2日15:08手机银行收入(网转)"
    private val receipt = "${prefix}5,000元，余额11,761.03元"

    private fun assertCredit(body: String, cents: Long = 500_000L, tail: String = "1234") {
        val fields = BankSms.parse(body)
        assertEquals(body, Kind.CREDIT, fields?.kind)
        assertEquals(body, tail, fields?.tail)
        assertEquals(body, cents, fields?.cents)
        assertNull(body, fields?.channel)
    }

    @Test fun visibleAmountDoesNotDependOnTheBalanceOrPayerName() {
        assertCredit(receipt)
        assertCredit("$receipt，对方户名：林某。【工商银行】")
        assertCredit("【中国工商银行】$receipt，对方：张*")
        assertCredit("${prefix}人民币5,000.00元，对方尾号5678，余额5,000.00元")
        assertCredit("${prefix}￥0.01元，余额9,999.99元，对方卡尾号：5678", 1L)
    }

    @Test fun maskedCounterpartyAccountNeverProvidesTheOwnerTail() {
        val body = "$receipt，对方户名：林某，对方账号：6222****5678。【工商银行】"
        assertCredit(body)
        assertEquals("林某", BankSms.parse(body)?.merchant)
        assertNull(BankSms.parse(body.removePrefix("尾号1234卡")))
        val masked = "$receipt，对方账户：６２２２＊＊＊＊５６７８，对方户名：张＊。附言：生活费【工行】"
        assertCredit(masked)
        assertEquals("", BankSms.parse(masked)?.merchant)
        assertCredit("$receipt，对方：****5678，附言：转账。【中国工商银行】")
        assertCredit("$receipt，对方账号尾号5678，对方户名：李某【工商银行】")
    }

    @Test fun groupedAmountsSupportBothCharacterWidthsWithoutLosingLeadingGroups() {
        assertCredit("尾号００４６卡１月２日１５：０８手机银行收入（网转）５，０００元，余额１１，７６１．０３元，对方林＊", tail = "0046")
        assertCredit("【工行】您尾号1234的储蓄卡于01月02日 15：08 手机银行收入（网转） 5000.00元，余额：0.01元")
        assertCredit("${prefix}1,005,001.07元，余额0元，对方户名李某", 100_500_107L)
    }

    @Test fun aFullWidthThousandsCommaIsNotAFieldBoundary() {
        assertCredit("${prefix}5，123.04元,余额11,761.03元,对方账户尾号5678", 512_304L)
    }

    @Test fun onlyTheCardBeforeThePostingCanBeTheOwner() {
        for (owner in listOf("", "尾号12345卡", "手机尾号1234", "对方尾号1234卡", "尾号4321卡，尾号1234卡")) {
            val body = receipt.replace("尾号1234卡", owner) + "，对方尾号5678"
            assertNull(body, BankSms.parse(body))
        }
    }

    @Test fun laterFieldsCannotHideConflictingMovements() {
        for (extra in listOf(
            "另收8元", "支出1元", "收入5,000元", "金额5,000元", "余额7元", "尾号5678卡", "尾号1234卡",
            "手机银行收入(网转)5,000元", "对方户名：张某", "对方尾号5678，对方账号：****6789",
            "交易已撤销", "款项处理中", "对方已到账", "未入账", "短信验证码123456", "备注：另收8元",
            "另收8元，备注：收到转账", "对方账号：6222****5678元", "对方账号：****5678，扣款3元",
        )) {
            val body = "$receipt，对方户名：林某，$extra【工商银行】"
            assertNull(body, BankSms.parse(body))
        }
    }

    @Test fun incompleteOrInvalidAmountsNeverBorrowDigitsFromOtherFields() {
        for (amount in listOf(
            "", "0元", "-5,000元", "5,00元", "5，00.03元", "5 000.12元", "1.234元",
            "5,000美元", "92233720368547758.08元", "5,,000元", "5，0000元", "５ １２３元",
        )) {
            val body = "$prefix$amount，余额11,761.03元，对方尾号5678"
            assertNull(body, BankSms.parse(body))
        }
    }

    @Test fun netTransferAloneDoesNotDecideDirectionOrOverrideADebit() {
        assertNull(BankSms.parse(receipt.replace("收入", "")))
        assertNull(BankSms.parse(receipt.replace("收入", "支出收入")))
        assertNull(BankSms.parse(receipt.replace("收入", "预计收入")))
        assertEquals(Kind.DEBIT, BankSms.parse(receipt.replace("收入", "支出"))?.kind)
        assertEquals(Kind.DEBIT, BankSms.parse("尾号1234卡消费12元，摘要：手机银行收入(网转)")?.kind)
    }
}
