package com.quietledger.app.core.engine.wechat

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.engine.ledger.StatsRules
import com.quietledger.app.core.engine.payment.PaymentKind
import com.quietledger.app.core.model.LedgerZone
import com.quietledger.app.core.model.TxType
import com.quietledger.app.feature.capture.AccountRefundLedger
import com.quietledger.app.feature.capture.SingleSourceLedger
import com.quietledger.app.feature.capture.accessibility.WeChatAccessibilityCoordinator as WeChat
import com.quietledger.app.feature.capture.accessibility.WeChatAccessibilityHandler
import com.quietledger.app.feature.ledger.ledger.LedgerViewModel
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDateTime

/** 虚构账单。转账原单有收款人，独立的「转账-退款」行只有金额和时间。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WeChatTransferRefundTest {
    private lateinit var db: AppDatabase
    private val at = LocalDateTime.of(2026, 6, 15, 19, 59).atZone(LedgerZone.current).toInstant().toEpochMilli()
    private val now = at + 600_000L
    private val sent = "转账-转给小林,6月15日19点59分,支出0.01元"
    private val marked = "$sent,對方已退還,按钮。点按两次并按住可长按"
    private val other = sent.replace("小林", "小陈")
    private val refund = "转账-退款,6月15日20点0分,收入0.01元,按钮。"

    @Before fun setUp() = runBlocking {
        WeChat.clearPendingCheckout()
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java)
            .allowMainThreadQueries().addCallback(AppDatabase.SEED_CALLBACK).build()
        db.accountDao().updateBalance(wallet().id, 10_000L, at)
        Unit
    }

    @After fun tearDown() {
        WeChat.clearPendingCheckout()
        db.close()
    }

    private suspend fun wallet() = db.accountDao().findByAccountKey("WECHAT_BALANCE")!!
    private suspend fun all() = db.transactionDao().findBetween(0L, Long.MAX_VALUE)
    private suspend fun refunds() = all().filter { it.refundOfTxId != null }
    private suspend fun scan(vararg lines: String) =
        WeChat.handleBillRows(db, WeChatBillRowParser.parseNodeRows(lines.toList(), now).rows, now)

    @Test fun completedStatusIsReadInBothScriptsWithoutChangingTheBillKey() {
        val plain = WeChatBillRowParser.rowOf(sent, now)!!
        for (status in listOf("对方已退还", "對方已退還", "已全额退还", "已全額退還", "已全额退款", "已退款")) {
            val parsed = WeChatBillRowParser.rowOf("$sent,$status,按钮。", now)!!
            assertEquals(status, plain.copy(refunded = true), parsed)
        }
        val traditional = "轉帳-轉給小林,6月15日19點59分,支出0.01元,對方已退還"
        assertTrue(WeChatBillRowParser.rowOf(traditional, now)!!.refunded)
    }

    @Test fun pendingPartialFailedAndIncomingRowsCannotMarkAnExpense() {
        for (status in listOf("待对方收款", "对方未退还", "对方已退还部分", "對方已退還中",
            "退款中", "已部分退款", "已退款失败", "已全额退还中", "按钮。对方已退还")) {
            assertFalse(status, WeChatBillRowParser.rowOf("$sent,$status", now)!!.refunded)
        }
        assertFalse(WeChatBillRowParser.rowOf(marked.replace("支出", "收入"), now)!!.refunded)
        assertFalse(WeChatBillRowParser.rowOf(marked.replace("转账-转给小林", "文具店"), now)!!.refunded)
        assertFalse(WeChatBillRowParser.rowOf(sent.replace("小林", "對方已退還"), now)!!.refunded)
        assertEquals(PaymentKind.REFUND, WeChatBillRowParser.rowOf(refund, now)!!.kind)
    }

    @Test fun checkoutThenReturnNextMinuteOnlyOffsetsTheMarkedPersonAcrossThreeScans() = runBlocking {
        WeChat.handlePage(db, listOf("向小林轉賬", "￥0.01", "Weixin Pay"), at + 8_000)
        val original = WeChat.handlePage(db, listOf("付款成功", "待 小林 確認收款", "¥0.01", "完成"), at + 9_000)
        assertTrue(original.created)
        val neighbour = scan(other, sent).first().txId
        assertEquals(9_998L, wallet().balanceCents)
        repeat(3) { pass ->
            val result = scan(refund, other, marked)
            assertEquals(original.txId, result.last().txId)
            assertEquals(neighbour, result[1].txId)
            val credit = refunds().single()
            assertEquals(credit.id, result.first().txId)
            assertEquals(pass == 0, result.first().created)
            assertEquals(original.txId, credit.refundOfTxId)
            assertEquals(at + 60_000L, credit.occurredAt)
            assertEquals(0L, db.transactionDao().findById(original.txId)!!.effectiveAmountCents)
            assertEquals(1L, db.transactionDao().findById(neighbour)!!.effectiveAmountCents)
            assertEquals(3, all().size)
            assertEquals(9_999L, wallet().balanceCents)
            val transactions = all().map(SingleSourceLedger::toDomain)
            assertEquals(1L, StatsRules.netExpenseCents(transactions))
            assertEquals(0L, StatsRules.netIncomeCents(transactions))
        }
    }

    @Test fun statusChangeWithoutNewBillOnTheSameScreenIsNotSkipped() = runBlocking {
        val handler = WeChatAccessibilityHandler()
        suspend fun screen(line: String) {
            handler.handleScreen(db, listOf("收支统计", "支出￥0.01", line), now, at, false)
        }
        screen(sent)
        assertEquals(9_999L, wallet().balanceCents)
        screen(marked)
        screen(marked)
        handler.onWindowStateChanged()
        screen(marked)
        assertEquals(2, all().size)
        assertEquals(all().single { it.type == TxType.EXPENSE }.id, refunds().single().refundOfTxId)
        assertEquals(10_000L, wallet().balanceCents)
    }

    @Test fun genericRefundOnAnotherScreenMustNotConsumeAnUnrelatedTransfer() = runBlocking {
        val unrelated = scan(other).single().txId
        scan(refund)
        assertTrue(refunds().isEmpty())
        val original = scan(marked).single().txId
        repeat(2) { scan(refund, other) }
        assertEquals(original, refunds().single().refundOfTxId)
        assertEquals(1L, db.transactionDao().findById(unrelated)!!.effectiveAmountCents)
        assertEquals(9_999L, wallet().balanceCents)
    }

    @Test fun markFirstThenLateGenericRefundStillOnlyCreditsOnce() = runBlocking {
        val original = scan(marked, other).first().txId
        assertEquals(original, refunds().single().refundOfTxId)
        val late = refund.replace("20点0分", "20点59分")
        val later = now + 3_600_000L
        val rows = WeChatBillRowParser.parse(listOf(late, other, marked), later).rows
        repeat(2) { WeChat.handleBillRows(db, rows, later) }
        assertEquals(original, refunds().single().refundOfTxId)
        assertEquals(9_999L, wallet().balanceCents)
    }

    @Test fun identicalMinuteAndRecipientWithTwoMarkedRowsProduceTwoCreditsNotOne() = runBlocking {
        repeat(2) {
            val origins = scan(refund, refund, marked, marked, other).drop(2)
            val credits = refunds()
            assertEquals(2, credits.size)
            assertEquals(origins.take(2).map { it.txId }.toSet(), credits.map { it.refundOfTxId }.toSet())
            assertEquals(5, all().size)
            assertEquals(9_999L, wallet().balanceCents)
        }
    }

    @Test fun isolatedMarkedRowAfterPartialScrollCannotRefundTheSecondIdenticalTransfer() = runBlocking {
        scan(sent, marked)
        val firstCredit = refunds().single()
        scan(marked)
        scan(sent, marked)
        assertEquals(firstCredit.id, refunds().single().id)
        assertEquals(9_999L, wallet().balanceCents)
    }

    @Test fun seeingTheReturnedTransferFirstThenRevealingItsTwinPreservesBothExpenses() = runBlocking {
        val paid = scan(marked).single().txId
        repeat(2) {
            val results = scan(sent, marked)
            assertEquals(paid, results.last().txId)
            assertNotEquals(paid, results.first().txId)
            assertEquals(paid, refunds().single().refundOfTxId)
            assertEquals(3, all().size)
            assertEquals(9_999L, wallet().balanceCents)
        }
    }

    @Test fun returningTheOnlyTransferLeavesZeroNetExpenseEvenOnConcurrentReplay() = runBlocking {
        val paid = scan(sent).single().txId
        List(3) { async { scan(refund, marked) } }.awaitAll()
        assertEquals(paid, refunds().single().refundOfTxId)
        assertEquals(2, all().size)
        val transactions = all().map(SingleSourceLedger::toDomain)
        assertEquals(0L, StatsRules.netExpenseCents(transactions))
        assertEquals(0L, StatsRules.netIncomeCents(transactions))
        assertEquals(10_000L, wallet().balanceCents)
    }

    @Test fun fullReturnAfterPartialCreditOnlyRestoresTheRemainder() = runBlocking {
        val paid = scan(sent.replace("0.01", "1.00")).single().txId
        scan("转账-转给小林-退款,6月15日19点59分,收入0.40元")
        assertEquals(9_940L, wallet().balanceCents)
        repeat(2) { scan(refund.replace("0.01", "1.00"), marked.replace("0.01", "1.00")) }
        assertEquals(listOf(40L, 60L), refunds().map { it.amountCents }.sorted())
        assertTrue(refunds().all { it.refundOfTxId == paid })
        assertEquals(0L, db.transactionDao().findById(paid)!!.effectiveAmountCents)
        assertEquals(10_000L, wallet().balanceCents)
    }

    @Test fun aaReturnStillRequiresConfirmationAndDoesNotCreditTheWalletEarly() = runBlocking {
        val paid = scan(sent.replace("0.01", "1.00")).single().txId
        assertTrue(LedgerViewModel(db, LedgerZone.current).splitAaByHeadcountInTx(paid, 2, at + 30_000L))
        repeat(2) { scan(refund.replace("0.01", "1.00"), marked.replace("0.01", "1.00")) }
        val plan = AccountRefundLedger.aaPlan(db, refunds().single())!!
        assertTrue(plan.cancel)
        assertEquals(100L, plan.refunded)
        assertEquals(9_900L, wallet().balanceCents)
    }

    @Test fun crossMonthReturnUsesTheCreditDateAndPreservesLastMonthsNetExpense() = runBlocking {
        val july = LocalDateTime.of(2026, 7, 1, 0, 0).atZone(LedgerZone.current).toInstant().toEpochMilli()
        val rows = WeChatBillRowParser.parse(listOf(
            "轉帳-退款,7月1日0點0分,收入0.01元",
            "轉帳-轉給小林,6月30日23點59分,支出0.01元,對方已退還",
        ), july + 60_000L).rows
        repeat(2) { WeChat.handleBillRows(db, rows, july + 60_000L) }
        val credit = refunds().single()
        assertEquals(july, credit.occurredAt)
        assertEquals(1L, db.transactionDao().findById(credit.refundOfTxId!!)!!.effectiveAmountCents)
        assertEquals(10_000L, wallet().balanceCents)
    }

    @Test fun genericRefundWithoutProofDoesNotOffsetAPurchaseOrAnIncomingTransfer() = runBlocking {
        val shop = sent.replace("转账-转给小林", "文具店")
        val receipt = "转账-来自小陈,6月15日19点59分,收入0.01元,对方已退还"
        repeat(2) { scan(refund, receipt, shop) }
        assertTrue(refunds().isEmpty())
        assertEquals(2, all().size)
        assertEquals(10_000L, wallet().balanceCents)
    }

    @Test fun separateTextNodesAssociateTheStatusWithOneTransferOnly() = runBlocking {
        val flat = listOf("全部交易", "收支统计", "今天 20:00", "转账-退款", "+0.01",
            "今天 19:59", "转账-转给小林", "對方已退還", "-0.01",
            "今天 19:59", "转账-转给小陈", "-0.01")
        val rows = WeChatBillParser.parseNodes(flat, now)
        assertEquals(listOf("转账-退款", "转账-转给小林", "转账-转给小陈"), rows.map { it.title })
        assertEquals(listOf(false, true, false), rows.map { it.refunded })
        repeat(2) { WeChat.handleBillPage(db, flat, now) }
        assertEquals(rows[1].title, db.transactionDao().findById(refunds().single().refundOfTxId!!)!!.merchantRaw)
        assertEquals(9_999L, wallet().balanceCents)
    }

    @Test fun aDifferentBillMinuteOnThePreviousScreenCannotBeTheReturnedTransfer() = runBlocking {
        val earlier = sent.replace("59分", "58分")
        val previous = scan(earlier).single().txId
        val returned = scan(refund, marked).last().txId
        assertNotEquals(previous, returned)
        repeat(2) {
            assertEquals(previous, scan(earlier).single().txId)
            assertEquals(returned, scan(marked).single().txId)
            assertEquals(returned, refunds().single().refundOfTxId)
            assertEquals(1L, db.transactionDao().findById(previous)!!.effectiveAmountCents)
            assertEquals(9_999L, wallet().balanceCents)
        }
    }

    @Test fun aStatusAfterAnotherTimestampCannotBeBorrowedByThePreviousRow() {
        val first = listOf("全部交易", "今天 19:59", "转账-转给小林", "-0.01")
        val next = listOf("今天 19:58", "對方已退還", "转账-转给小陈", "-0.01")
        assertFalse(WeChatBillParser.parseNodes(first + next, now).first().refunded)
        assertTrue(WeChatBillParser.parseNodes(first + "对方已退还", now).single().refunded)
        val timeLast = listOf("全部交易", "转账-转给小林", "-0.01", "今天 19:59", "對方已退還")
        assertTrue(WeChatBillParser.parseNodes(timeLast, now).single().refunded)
    }

    @Test fun newMarkOnTheSecondOfTwoExistingIdenticalRowsPreservesItsOriginalId() = runBlocking {
        val ids = scan(sent, sent).map { it.txId }
        assertEquals(2, ids.toSet().size)
        repeat(2) {
            val result = scan(refund, sent, marked)
            assertEquals(ids, result.drop(1).map { it.txId })
            assertEquals(ids.last(), refunds().single().refundOfTxId)
            assertEquals(9_999L, wallet().balanceCents)
        }
    }
}
