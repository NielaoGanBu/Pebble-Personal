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
    private val receipt = "尾号1234通过支付宝快捷支付32.00元，商户：麦当劳，余额68.00元"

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

    private suspend fun nativeAlipay(time: Long = at): PaymentCaptureCoordinator.Outcome {
        val payload = alipay.copy(postTime = time)
        val identity = NotificationIdentityCache.digestOf(payload.packageName, "notification-$time", time, payload.combinedText)
        return PaymentCaptureCoordinator.record(PaymentCaptureCoordinator.decide(payload), identity)
    }

    private suspend fun bankSms(db: AppDatabase, time: Long, body: String = receipt) {
        BankSms.handle(db, "95588", body, time)
    }

    private suspend fun assertSingleDebit(db: AppDatabase, id: Long, wallet: Long, card: Long) {
        val row = db.transactionDao().findById(id)!!
        assertEquals(card, row.accountId)
        assertEquals(TxType.EXPENSE, row.type)
        assertEquals(3_200L, row.amountCents)
        assertEquals(3_200L, row.effectiveAmountCents)
        assertEquals("麦当劳", row.merchantRaw)
        assertEquals("dining", row.categoryId)
        assertEquals(ReviewStatus.AUTO_CONFIRMED, row.reviewStatus)
        assertTrue(row.mergedRolesMask and CaptureRole.PAYMENT_NOTIFY.bit != 0)
        assertTrue(row.mergedRolesMask and CaptureRole.BANK_NOTIFY.bit != 0)
        assertEquals(1, db.transactionDao().count())
        assertTrue(db.transactionDao().reviews().isEmpty())
        assertEquals(10_000L, db.accountDao().findById(wallet)!!.balanceCents)
        assertEquals(6_800L, db.accountDao().findById(card)!!.balanceCents)
    }

    @Test
    fun passwordlessAlipayThenBankSmsKeepsOneBankBackedExpense() = withLedger { db ->
        val (wallet, card) = accounts(db)
        val id = nativeAlipay().recordedTxIds.single()
        assertEquals(6_800L, db.accountDao().findById(wallet)!!.balanceCents)
        assertEquals(10_000L, db.accountDao().findById(card)!!.balanceCents)
        bankSms(db, at + 75_000L)
        assertSingleDebit(db, id, wallet, card)
        bankSms(db, at + 75_000L)
        nativeAlipay()
        assertSingleDebit(db, id, wallet, card)
    }

    @Test
    fun bankSmsThenPasswordlessAlipayReusesTheBankExpense() = withLedger { db ->
        val (wallet, card) = accounts(db)
        bankSms(db, at)
        val original = db.transactionDao().findBetween(at, at).single()
        assertEquals(original.id, nativeAlipay(at + 75_000L).recordedTxIds.single())
        assertSingleDebit(db, original.id, wallet, card)
        nativeAlipay(at + 75_000L)
        bankSms(db, at)
        assertSingleDebit(db, original.id, wallet, card)
    }

    @Test
    fun immediateAlipayFillsMissingShopOnChannelSpecificSms() = withLedger { db ->
        val (wallet, card) = accounts(db)
        bankSms(db, at, "尾号1234通过支付宝快捷支付32.00元，余额68.00元")
        val original = db.transactionDao().findBetween(at, at).single()
        assertTrue(original.merchantRaw.isBlank())
        assertEquals(original.id, nativeAlipay(at + 1_000L).recordedTxIds.single())
        assertSingleDebit(db, original.id, wallet, card)
        assertEquals(original.orderId, db.transactionDao().findById(original.id)!!.orderId)
    }

    @Test
    fun twoPasswordlessPaymentsHoldTheSmsWithoutMovingEitherDebit() = withLedger { db ->
        val (wallet, card) = accounts(db)
        val first = nativeAlipay().recordedTxIds.single()
        val second = nativeAlipay(at + 10_000L).recordedTxIds.single()
        val dao = db.transactionDao()
        val originals = dao.findBetween(at, at + 10_000L)
        assertEquals(2, originals.size)
        repeat(2) { bankSms(db, at + 75_000L) }
        val review = dao.reviews().single()
        assertTrue(BankNotificationLedger.isSms(review.dedupHash))
        assertEquals(card, review.accountId)
        assertEquals(0L, review.originTxId)
        assertEquals(setOf(first, second), BankNotificationLedger.matches(db, review).map { it.id }.toSet())
        assertEquals(originals, dao.findBetween(at, at + 75_000L))
        assertEquals(3_600L, db.accountDao().findById(wallet)!!.balanceCents)
        assertEquals(10_000L, db.accountDao().findById(card)!!.balanceCents)

        assertTrue(BankNotificationLedger.resolve(db, review.dedupHash, second))
        assertEquals(wallet, dao.findById(first)!!.accountId)
        assertEquals(card, dao.findById(second)!!.accountId)
        assertEquals(2, dao.count())
        assertTrue(db.transactionDao().reviews().isEmpty())
        assertEquals(6_800L, db.accountDao().findById(wallet)!!.balanceCents)
        assertEquals(6_800L, db.accountDao().findById(card)!!.balanceCents)
    }

    @Test
    fun sameAmountTwoBankSmsCandidatesHoldAlipayNotificationForReview() = withLedger { db ->
        val (wallet, card) = accounts(db)
        bankSms(db, at)
        bankSms(db, at + 10_000L, receipt.replace("余额68.00", "余额36.00"))
        val originals = db.transactionDao().findBetween(at, at + 10_000L)
        assertEquals(2, originals.size)
        val outcome = nativeAlipay(at + 75_000L)

        assertTrue(outcome.isEmpty)
        assertEquals(2, db.transactionDao().count())
        assertEquals(10_000L, db.accountDao().findById(wallet)!!.balanceCents)
        assertEquals(3_600L, db.accountDao().findById(card)!!.balanceCents)
        val review = db.transactionDao().reviews().single()
        assertEquals(wallet, review.accountId)
        assertEquals(3_200L, review.amountCents)
        assertEquals("麦当劳", review.merchantRaw)
        assertEquals(BankWalletMatcher.REVIEW_HINT, review.fundingHint)
        assertEquals(0L, review.originTxId)
        assertEquals(originals, db.transactionDao().findBetween(at, at + 75_000L))
        assertEquals(originals.toSet(), WalletNotificationGuard.matches(db, review).toSet())
    }
}
