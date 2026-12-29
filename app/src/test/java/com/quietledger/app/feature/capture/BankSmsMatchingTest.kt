package com.quietledger.app.feature.capture

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.QuietLedgerApp
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.entity.AccountEntity
import com.quietledger.app.core.engine.classify.CategoryRulesSource
import com.quietledger.app.core.engine.notify.BankApp
import com.quietledger.app.core.engine.notify.NotificationPayload
import com.quietledger.app.core.engine.notify.PackageWhitelist
import com.quietledger.app.core.engine.payment.PayChannel
import com.quietledger.app.core.engine.payment.PaymentIntent
import com.quietledger.app.core.engine.payment.PaymentKind
import com.quietledger.app.core.model.AccountKind
import com.quietledger.app.core.model.AccountType
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BankSmsMatchingTest {
    private lateinit var db: AppDatabase
    private val dao get() = db.transactionDao()
    private val accounts get() = db.accountDao()
    private var card = 0L
    private var wallet = 0L
    private val at = 1_800_000_000_000L
    private val body = "尾号1234通过支付宝快捷支付12.00元，商户：青竹书店，余额100.00元"
    private val company = "尾号1234消费12元，商户：杭州青竹文化有限公司"

    @Before fun setup() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries().addCallback(AppDatabase.SEED_CALLBACK).build()
        CategoryRulesSource.resetForTest()
        LedgerCaptureBridge.installRules(context.assets.open(QuietLedgerApp.RULES_ASSET).bufferedReader().use { it.readText() })
        runBlocking {
            card = accounts.upsertAccount(AccountEntity(name = "工行1234", type = AccountType.BANK_CARD,
                kind = AccountKind.ASSET, accountKey = "sms-icbc", bankName = "工商银行", cardLast4 = "1234",
                balanceCents = 10_000L, isEnabled = true))
            wallet = accounts.findByAccountKey(PayChannel.ALIPAY.accountKey)!!.id
            accounts.setEnabled(wallet, true)
            accounts.updateBalance(wallet, 10_000L, at)
        }
    }

    @After fun close() {
        db.close()
        CategoryRulesSource.resetForTest()
    }

    private suspend fun pay(time: Long, method: String = "") = LedgerCaptureBridge.persistPaymentInto(db,
        PaymentIntent(PayChannel.ALIPAY, PaymentKind.PAYMENT, 1200L, "青竹书店", method, time, PackageWhitelist.ALIPAY),
        "payment-$time")

    private suspend fun sms(time: Long, text: String = body) = BankSms.handle(db, "95588", text, time)

    private suspend fun app(time: Long) = BankNotificationCapture().receive(db, BankApp.ICBC, "app-$time", time) {
        NotificationPayload(BankApp.ICBC.packageName, "工商银行", body, postTime = time)
    }.single()

    private suspend fun checkLedger(rows: Int, bankBalance: Long, walletBalance: Long) {
        assertEquals(rows, dao.count())
        assertEquals(bankBalance, accounts.findById(card)!!.balanceCents)
        assertEquals(walletBalance, accounts.findById(wallet)!!.balanceCents)
    }

    @Test fun delayedPaymentAndSmsReuseTheOriginalIdInEitherOrder() = runBlocking {
        val id = pay(at)
        sms(at + 75_000)
        assertEquals(card, dao.findById(id)!!.accountId)
        checkLedger(1, 8_800L, 10_000L)
        sms(at + 300_000)
        val bankId = dao.findBetween(at + 300_000, at + 301_000).single().id
        assertEquals(bankId, pay(at + 375_000))
        checkLedger(2, 7_600L, 10_000L)
        assertTrue(dao.reviews().isEmpty())
    }

    @Test fun twoLateBankReceiptsKeepOnlyOneCharge() = runBlocking {
        val id = pay(at)
        assertEquals(BankNotificationLedger.Outcome.MERGED, app(at + 65_000))
        sms(at + 75_000)
        val review = dao.reviews().single()
        assertEquals(id, BankNotificationLedger.matches(db, review).single().id)
        assertTrue(BankNotificationLedger.resolve(db, review.dedupHash, id))
        checkLedger(1, 8_800L, 10_000L)
    }

    @Test fun companyWithoutChannelWaitsForReviewEvenWhenTheAppLaterIdentifiesTheShop() = runBlocking {
        val id = pay(at)
        sms(at + 1_000, company)
        val review = dao.reviews().single()
        assertEquals(id, BankNotificationLedger.matches(db, review).single().id)
        checkLedger(1, 10_000L, 8_800L)
        assertEquals(BankNotificationLedger.Outcome.MERGED, app(at + 2_000))
        assertTrue(BankNotificationLedger.resolve(db, review.dedupHash, id))
        checkLedger(1, 8_800L, 10_000L)
    }

    @Test fun bankFirstWithoutChannelAllowsAnIndependentWalletPayment() = runBlocking {
        sms(at, company)
        pay(at + 75_000)
        val review = dao.reviews().single()
        assertEquals(card, WalletNotificationGuard.matches(db, review).single().accountId)
        checkLedger(1, 8_800L, 10_000L)
        assertTrue(WalletNotificationGuard.resolve(db, review.dedupHash, null))
        checkLedger(2, 8_800L, 8_800L)
    }

    @Test fun multiplePaymentsAreNotSilentlyChosenForTheSameDelayedReceipt() = runBlocking {
        val first = pay(at)
        val second = pay(at + 10_000)
        sms(at + 75_000)
        val review = dao.reviews().single()
        assertEquals(setOf(first, second), BankNotificationLedger.matches(db, review).map { it.id }.toSet())
        checkLedger(2, 10_000L, 7_600L)
        assertTrue(BankNotificationLedger.resolve(db, review.dedupHash, second))
        checkLedger(2, 8_800L, 8_800L)
    }

    @Test fun delayedReceiptNeedsBothChannelAndExactShopToMoveMoneyAutomatically() = runBlocking {
        val id = pay(at)
        sms(at + 75_000, "尾号1234消费12元，商户：青竹书店")
        sms(at + 90_000, body.replace("青竹书店", "青竹书店西湖店"))
        checkLedger(1, 10_000L, 8_800L)
        assertEquals(2, dao.reviews().size)
        dao.reviews().forEach { assertEquals(id, BankNotificationLedger.matches(db, it).single().id) }
    }

    @Test fun sameBodyWithNewTimestampsNeedsReviewAndCanStillBeANewPayment() = runBlocking {
        sms(at)
        for (delay in listOf(8_000L, 30_000L, 75_000L, 120_000L)) {
            repeat(2) { sms(at + delay) }
        }
        checkLedger(1, 8_800L, 10_000L)
        val pending = dao.reviews()
        assertEquals(4, pending.size)
        val original = dao.findBetween(at, at + 1).single().id
        pending.forEach { assertEquals(original, BankNotificationLedger.matches(db, it).single().id) }
        assertTrue(BankNotificationLedger.resolve(db, pending.first().dedupHash, null))
        sms(pending.first().occurredAt)
        checkLedger(2, 7_600L, 10_000L)
        val traces = db.rawCaptureEventDao().recentNotifications(at, at + 120_000, 1200L, "BANK_DEBIT")
        assertTrue(traces.none { "青竹" in it.rawTextSanitized || "余额" in it.rawTextSanitized })
    }

    @Test fun repeatedSmsUsesReceiptTimeEvenIfWalletTransactionIsOlderThanTwoMinutes() = runBlocking {
        val id = pay(at)
        sms(at + 75_000)
        sms(at + 150_000)
        val review = dao.reviews().single()
        assertEquals(id, BankNotificationLedger.matches(db, review).single().id)
        assertTrue(BankNotificationLedger.resolve(db, review.dedupHash, id))
        checkLedger(1, 8_800L, 10_000L)
    }

    @Test fun repeatOfPendingSmsCannotChargeEvenAfterWalletFallsOutsideTheWindow() = runBlocking {
        val id = pay(at)
        sms(at + 75_000, company)
        sms(at + 150_000, company)
        checkLedger(1, 10_000L, 8_800L)
        val pending = dao.reviews().sortedBy { it.occurredAt }
        assertEquals(2, pending.size)
        pending.forEach { assertTrue(BankNotificationLedger.resolve(db, it.dedupHash, id)) }
        checkLedger(1, 8_800L, 10_000L)
    }

    @Test fun differentShopsExpiredRepeatsAndExplicitWalletPaymentsStayIndependent() = runBlocking {
        sms(at)
        sms(at + 8_000, body.replace("青竹书店", "月光餐厅"))
        sms(at + 120_001)
        pay(at + 195_001, "支付宝余额")
        checkLedger(4, 6_400L, 8_800L)
        assertTrue(dao.reviews().isEmpty())
    }
}
