package com.quietledger.app.core.engine.cmb

import com.quietledger.app.core.engine.cmb.CmbQueryMatcher.Verified
import com.quietledger.app.core.engine.cmb.CmbQueryParser.Evidence
import com.quietledger.app.core.engine.cmb.CmbQueryParser.Key
import com.quietledger.app.core.engine.cmb.CmbQueryParser.Row
import com.quietledger.app.core.model.LedgerZone
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime

class CmbQueryParserTest {
    private val date = LocalDate.of(2026, 12, 26)
    private val header = listOf("最近一周", "银行卡", "招商银行一卡通(1234)", "子账户", "人民币 活期结算户01", "交易查询")
    private val payment = listOf("网联协议支付", "余额:0.00", "-18.31", "2026-12-26")
    private val refund = listOf("境外线上消费退款", "余额：26.35", "+26.35", "2026-12-25")
    private val row = CmbQueryParser.query(header + payment)!!.rows.single()
    private val detail = listOf("-￥18.31", "余额 ￥0.00", "交易卡号", "**** 1234", "交易时间",
        "2026-12-26 12:16:15", "交易币种", "人民币(￥)", "银行交易类型", "网联协议支付", "备注", "京东支付-测试店", "交易详情")
    private val purchase = listOf("快捷支付扣款", "12-26 12:16", "支付金额", "￥", "18.31", "交易账户", "尾号1234",
        "交易备注", "支付宝-支付宝-测试店")
    private fun messages(labels: List<String>) = CmbQueryParser.messages(labels + "动账通知", date)
    private fun verified(row: Row, at: String = "12:16:15", memo: String = "测试店") =
        Verified(row, Evidence(row.key, LocalTime.parse(at), memo))

    @Test fun queryUsesExplicitDateForEveryTransaction() {
        val list = CmbQueryParser.query(header + payment + refund)!!
        assertEquals(listOf(date, date.minusDays(1)), list.rows.map { it.key.date })
        assertEquals(listOf(-1831L, 2635L), list.rows.map { it.key.signed })
        assertTrue(list.rows.last().refund)
        assertEquals(0, list.incomplete)
    }

    @Test fun noInheritingDatesOrParsingBalancesAsPayments() {
        val list = CmbQueryParser.query(header + payment + refund.dropLast(1))!!
        assertEquals(1, list.rows.size)
        assertEquals(1, list.incomplete)
        assertEquals("-18.31", (header + payment)[row.node])
    }

    @Test fun invalidDateAndUnsignedAmountAreRejected() {
        for (bad in listOf(payment.dropLast(1) + "2026-02-29", payment.map { it.removePrefix("-") },
                payment.map { if (it == "-18.31") "-1,2.00" else it })) {
            assertTrue(CmbQueryParser.query(header + bad)!!.rows.isEmpty())
        }
    }

    @Test fun recognizesThousandSeparatorsAndSigns() {
        val labels = header + listOf("入账", "余额:2,345.68", "+1,234.56", "2026-12-25")
        val result = CmbQueryParser.query(labels)!!.rows.single()
        assertEquals(123456L, result.key.signed)
        assertEquals(234568L, result.balance)
    }

    @Test fun refusesPickerTwoCardsAndOtherCurrency() {
        assertNull(CmbQueryParser.query(header + payment + "选择银行卡"))
        assertNull(CmbQueryParser.query(header + payment + "招商银行一卡通(5678)"))
        assertNull(CmbQueryParser.query(header.map { it.replace("人民币", "美元") } + payment))
        assertNull(CmbQueryParser.query(payment))
    }

    @Test fun selectsOnlyIdentifiedCardControls() {
        assertEquals("5678", CmbQueryParser.cardNumber("招商银行一卡通(II类)(5678)"))
        assertEquals("5678", CmbQueryParser.optionNumber("选项 2 卡片名称 招商银行一卡通(II类) 卡片尾号5678"))
        assertNull(CmbQueryParser.optionNumber("转账给测试人(5678)"))
        assertNull(CmbQueryParser.cardNumber("对方卡号(5678)"))
    }

    @Test fun detailsGiveSecondsAndUnprefixedMerchant() {
        val event = CmbQueryParser.detail(detail, row)!!
        assertEquals(LocalTime.of(12, 16, 15), event.time)
        assertEquals("测试店", event.merchant)
    }

    @Test fun staleDetailOnNavigatingBetweenCardsNeverAccepted() {
        for ((before, after) in listOf("**** 1234" to "**** 9876", "-￥18.31" to "+￥18.31", "-￥18.31" to "-￥18.32",
            "2026-12-26 12:16:15" to "2026-12-25 12:16:15", "网联协议支付" to "银联快捷支付",
            "余额 ￥0.00" to "余额 ￥3.50", "人民币(￥)" to "美元")) {
            assertNull(after, CmbQueryParser.detail(detail.map { if (it == before) after else it }, row))
        }
    }

    @Test fun invalidDetailTimeNeverInventsNoon() {
        assertNull(CmbQueryParser.detail(detail.map { it.replace("12:16:15", "29:19:15") }, row))
        assertNull(CmbQueryParser.detail(detail - "交易时间", row))
    }

    @Test fun onlyPrimaryRenminbiAmountFromNotificationCounts() {
        val event = messages(purchase + listOf("当地金额", "￥", "51.30", "手续费", "￥", "0.01")).single()
        assertEquals(Key("1234", date, -1831), event.key)
        assertEquals("测试店", event.merchant)
        assertTrue(messages(purchase - "尾号1234").isEmpty())
        assertTrue(messages(purchase.map { if (it == "￥") "$" else it }).isEmpty())
    }

    @Test fun removesPaymentAndConsumptionPrefixesWithoutRemovingMerchantText() {
        val text = purchase.dropLast(1) + "支付宝-支付宝-消费-深圳测试店…"
        assertEquals("深圳测试店…", messages(text).single().merchant)
        assertEquals("测试餐厅…", messages(purchase.dropLast(1) + "网银在线-京东商城-测试餐厅…").single().merchant)
        assertEquals("消费电子商城", messages(purchase.dropLast(1) + "消费电子商城").single().merchant)
    }

    @Test fun freezeAndCancellationAreNeverIndependentTransactions() {
        val freeze = listOf("预授权冻结", "12-24 18:29", "冻结金额", "￥", "246.82", "交易账户", "尾号1234")
        val cancel = listOf("预授权撤销", "12-25 10:29", "退款金额", "￥", "246.82", "交易账户", "尾号1234")
        assertTrue(messages(freeze + cancel).isEmpty())
        assertEquals(1, messages(freeze + purchase + cancel).size)
    }

    @Test fun settlementUsesFreezeTimeAcrossNewYearButFingerprintsUsePostedTime() {
        val text = listOf("动账通知", "境外消费扣款", "01-02 00:18", "扣款金额", "￥", "246.82", "交易账户", "尾号1234",
            "授权时间", "12月31日18:29", "交易备注", "商户A")
        val e = CmbQueryParser.messages(text, LocalDate.of(2027, 1, 3)).single()
        val foreign = row.copy(key = e.key, kind = "境外线上消费")
        val bill = CmbQueryMatcher.bills(listOf(Verified(foreign, e))).single()
        assertEquals("2026-12-31T18:29", Instant.ofEpochMilli(bill.occurredAt).atZone(LedgerZone.current).toLocalDateTime().toString())
        assertTrue(bill.bankTime > bill.occurredAt)
        assertEquals(bill.dedupHash, CmbQueryMatcher.bills(listOf(Verified(foreign, e.copy(authorized = null)))).single().dedupHash)
    }

    @Test fun sweepsExcludedEvenWhenEqualToPurchase() {
        val rows = CmbQueryParser.query(header + payment + listOf("朝朝宝赎回", "余额:18.31", "+18.31", "2026-12-26"))!!.rows
        assertEquals(listOf(row), rows.filterNot { it.fund })
    }

    private val overseas = row.copy(kind = "境外线上消费")
    private val auth = date.minusDays(2).atTime(8, 30)
    private val event = Evidence(row.key, LocalTime.of(12, 16), "通知简称", auth, refund = true, peer = "他人")

    @Test fun sameDayEqualAmountsOnlyAcceptAuthorizationForMatchingMinute() {
        val a = verified(overseas)
        val b = verified(overseas.copy(node = 22), "11:00:30")
        val result = CmbQueryMatcher.supplementAuthorizations(listOf(a, b), listOf(event))
        assertEquals(a.copy(evidence = a.evidence.copy(authorized = auth)), result.first())
        assertEquals(b, result.last())
        assertEquals(2, CmbQueryMatcher.bills(result).distinctBy { it.dedupHash }.size)
    }

    @Test fun duplicateMessagesWrongCardSignDateTimeOrInvalidAuthorizationNeverSupplyATime() {
        val rows = listOf(verified(overseas))
        val invalid = listOf(event.copy(key = event.key.copy(card = "5678")),
            event.copy(key = event.key.copy(signed = 1831)), event.copy(key = event.key.copy(date = date.minusDays(1))),
            event.copy(time = event.time.plusMinutes(1)), event.copy(authorized = auth.plusDays(3)),
            event.copy(authorized = auth.minusDays(61)))
        for (e in invalid.map { listOf(it) } + listOf(listOf(event, event)))
            assertEquals(rows, CmbQueryMatcher.supplementAuthorizations(rows, e))
    }

    @Test fun oneNoticeCannotGiveTheSameTimeToTwoDebitsOrOverwriteAnExistingTime() {
        val a = verified(overseas)
        val b = verified(overseas.copy(node = 22), "12:16:48")
        val known = b.copy(evidence = b.evidence.copy(authorized = auth.minusHours(1)))
        for (rows in listOf(listOf(a, b), listOf(a, known), listOf(known), listOf(verified(row)))) {
            assertTrue(CmbQueryMatcher.missingAuthorizations(rows).isEmpty())
            assertEquals(rows, CmbQueryMatcher.supplementAuthorizations(rows, listOf(event)))
        }
    }

    @Test fun transferPeerCanBeVerifiedFromDetailWithoutReadingMessages() {
        val transfer = row.copy(kind = "转账汇款")
        for (label in listOf("对方户名", "交易对方")) {
            val labels = detail.map { it.replace("网联协议支付", transfer.kind) } + listOf(label, "测试姓名")
            assertEquals("测试姓名", CmbQueryParser.detail(labels, transfer)?.peer)
        }
    }

    @Test fun repeatedMerchantUpdatesAndSecondsDontChangeIdentity() {
        val before = verified(row, "12:16:00", "短名称")
        val after = verified(row, "12:16:55", "短名称更完整")
        assertEquals(CmbQueryMatcher.bills(listOf(before)).single().dedupHash, CmbQueryMatcher.bills(listOf(after)).single().dedupHash)
        val other = verified(row.copy(key = row.key.copy(card = "5678")))
        assertNotEquals(CmbQueryMatcher.bills(listOf(before)).single().dedupHash, CmbQueryMatcher.bills(listOf(other)).single().dedupHash)
    }

    @Test fun identicalPaymentsInOneMinuteKeepSeparateStableIds() {
        val one = verified(row)
        val two = verified(row.copy(node = 16), "12:16:40")
        val old = CmbQueryMatcher.bills(listOf(one))
        val both = CmbQueryMatcher.bills(listOf(two, one))
        assertEquals(old.first().dedupHash, both.first().dedupHash)
        assertNotEquals(both.first().dedupHash, both.last().dedupHash)
    }

    @Test fun intraBankTransferRequiresMutualUniqueCounterparty() {
        val a = row.copy(kind = "转账汇款")
        val b = row.copy(kind = "行内转入", key = Key("5678", date, 1831))
        val pair = listOf(verified(a, memo = "转账 甲"), verified(b, memo = "转账 甲"))
        assertEquals(setOf("转账-甲(5678)", "转账-甲(1234)"), CmbQueryMatcher.bills(pair).map { it.merchantRaw }.toSet())
        assertTrue(CmbQueryMatcher.bills(pair + verified(b, memo = "转账 甲")).all { it.needsManualReview })
        assertTrue(CmbQueryMatcher.bills(listOf(pair.first(), verified(b, memo = "乙"))).all { it.needsManualReview })
    }

    @Test fun missingMemoNeverUsesGenericNetworkTypeAsTransferMerchant() {
        val bill = CmbQueryMatcher.bills(listOf(verified(row, memo = ""))).single()
        assertEquals("银行卡消费", bill.merchantRaw)
        assertTrue(bill.needsManualReview)
    }

    @Test fun creditRefundRetainsItsMeaningWithoutMerchant() {
        val r = CmbQueryParser.query(header + refund)!!.rows.single()
        val bill = CmbQueryMatcher.bills(listOf(verified(r, memo = ""))).single()
        assertTrue(bill.merchantRaw.contains("退款"))
        assertTrue(bill.isCredit)
    }
}
