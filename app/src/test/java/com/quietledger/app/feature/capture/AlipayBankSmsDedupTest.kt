package com.quietledger.app.feature.capture

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.QuietLedgerApp
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.entity.AccountEntity
import com.quietledger.app.core.engine.classify.CategoryRulesSource
import com.quietledger.app.core.engine.fusion.CaptureRole
import com.quietledger.app.core.engine.notify.NotificationPayload
import com.quietledger.app.core.model.AccountKind
import com.quietledger.app.core.model.AccountType
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.TxType
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AlipayBankSmsDedupTest {
    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private val at = 1_797_600_000_000L
    private val alipayText = "你在麦当劳有一笔32.00元的免密/自动扣款支付，点此查看详情。"
    private val alipay = NotificationPayload(
        packageName = "com.eg.android.AlipayGphone",
        title = "交易提醒",
        text = alipayText,
        postTime = at,
    )
    private val bankSms = "尾号1234通过支付宝快捷支付32.00元，商户：麦当劳，余额100.00元"

    private fun withLedger(block: suspend (AppDatabase) -> Unit) = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java)
            .allowMainThreadQueries().addCallback(AppDatabase.SEED_CALLBACK).build()
        val previous = LedgerCaptureBridge.databaseOrNull()
        val rules = LedgerCaptureBridge.rulesJson
        LedgerCaptureBridge.install(db)
        LedgerCaptureBridge.installRules(app.assets.open(QuietLedgerApp.RULES_ASSET).bufferedReader().use { it.readText() })
        try {
            block(db)
        } finally {
            LedgerCaptureBridge.uninstall(db)
            previous?.let { LedgerCaptureBridge.install(it) }
            LedgerCaptureBridge.installRules(rules)
            if (rules.isBlank()) CategoryRulesSource.resetForTest()
            db.close()
        }
    }

    private suspend fun accounts(db: AppDatabase): Pair<Long, Long> {
        val accounts = db.accountDao()
        val wallet = accounts.findByAccountKey("ALIPAY_BALANCE")!!
        accounts.setEnabled(wallet.id, true)
        accounts.updateBalance(wallet.id, 10_000L, at - 1L)
        val card = accounts.upsertAccount(AccountEntity(
            name = "工商银行1234",
            type = AccountType.BANK_CARD,
            kind = AccountKind.ASSET,
            accountKey = "sms-icbc-1234",
            bankName = "工商银行",
            cardLast4 = "1234",
            balanceCents = 10_000L,
            isEnabled = true,
        ))
        return wallet.id to card
    }

    private suspend fun nativeAlipay(db: AppDatabase, time: Long = at): Long {
        val outcome = PaymentCaptureCoordinator.handle(alipay.copy(postTime = time))
        return outcome.recordedTxIds.singleOrNull()
            ?: db.transactionDao().findBetween(time - 1L, time + 1L).single().id
    }

    private suspend fun bankSms(db: AppDatabase, time: Long, body: String = bankSms) {
        BankSms.handle(db, "95588", body, time)
    }

    @Test
    fun passwordlessAlipayThenBankSmsKeepsOneBankBackedExpense() = withLedger { db ->
        val (wallet, card) = accounts(db)
        val id = nativeAlipay(db)
        bankSms(db, at + 75_000L)

        val row = db.transactionDao().findById(id)!!
        assertEquals(card, row.accountId)
        assertEquals(TxType.EXPENSE, row.type)
        assertEquals(32_00L, row.amountCents)
        assertEquals("麦当劳", row.merchantRaw)
        assertTrue(row.mergedRolesMask and CaptureRole.PAYMENT_NOTIFY.bit != 0)
        assertTrue(row.mergedRolesMask and CaptureRole.BANK_NOTIFY.bit != 0)
        assertEquals(1, db.transactionDao().count())
        assertTrue(db.transactionDao().reviews().isEmpty())
        assertEquals(10_000L, db.accountDao().findById(wallet)!!.balanceCents)
        assertEquals(6_800L, db.accountDao().findById(card)!!.balanceCents)
    }

    @Test
    fun bankSmsThenPasswordlessAlipayReusesTheBankExpense() = withLedger { db ->
        val (wallet, card) = accounts(db)
        bankSms(db, at)
        val id = nativeAlipay(db, at + 75_000L)

        val rows = db.transactionDao().findBetween(at - 1L, at + 75_001L)
        assertEquals(1, rows.size)
        assertEquals(id, rows.single().id)
        assertEquals(card, rows.single().accountId)
        assertEquals("麦当劳", rows.single().merchantRaw)
        assertTrue(rows.single().mergedRolesMask and CaptureRole.PAYMENT_NOTIFY.bit != 0)
        assertTrue(rows.single().mergedRolesMask and CaptureRole.BANK_NOTIFY.bit != 0)
        assertTrue(db.transactionDao().reviews().isEmpty())
        assertEquals(10_000L, db.accountDao().findById(wallet)!!.balanceCents)
        assertEquals(6_800L, db.accountDao().findById(card)!!.balanceCents)
    }

    @Test
    fun sameAmountTwoBankSmsCandidatesHoldAlipayNotificationForReview() = withLedger { db ->
        val (wallet, card) = accounts(db)
        bankSms(db, at)
        bankSms(db, at + 10_000L, bankSms.replace("余额100.00", "余额99.99"))
        assertEquals("pre-alipay", 2, db.transactionDao().count())
        val outcome = PaymentCaptureCoordinator.handle(alipay.copy(postTime = at + 75_000L))

        assertTrue("recorded=${outcome.recordedTxIds.size}, fallbacks=${outcome.fallbacks.size}", outcome.isEmpty)
        assertEquals(2, db.transactionDao().count())
        assertEquals(10_000L, db.accountDao().findById(wallet)!!.balanceCents)
        assertEquals(3_600L, db.accountDao().findById(card)!!.balanceCents)
        val review = db.transactionDao().reviews().single()
        assertEquals(wallet, review.accountId)
        assertEquals(3_200L, review.amountCents)
        assertEquals("麦当劳", review.merchantRaw)
        assertEquals(BankWalletMatcher.REVIEW_HINT, review.fundingHint)
        assertEquals(0L, review.originTxId)
        assertTrue(db.transactionDao().findBetween(at - 1L, at + 10_001L)
            .all { it.reviewStatus == ReviewStatus.AUTO_CONFIRMED })
    }
}
