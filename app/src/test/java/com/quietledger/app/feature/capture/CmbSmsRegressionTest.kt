package com.quietledger.app.feature.capture

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.QuietLedgerApp
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.entity.AccountEntity
import com.quietledger.app.core.engine.classify.CategoryRulesSource
import com.quietledger.app.core.engine.cmb.CmbQueryParser.Channel
import com.quietledger.app.core.engine.notify.NotifyEvent
import com.quietledger.app.core.engine.notify.PackageWhitelist
import com.quietledger.app.core.engine.payment.PayChannel
import com.quietledger.app.core.engine.payment.PaymentIntent
import com.quietledger.app.core.engine.payment.PaymentKind
import com.quietledger.app.core.model.AccountKind
import com.quietledger.app.core.model.AccountType
import com.quietledger.app.core.model.DedupHash
import com.quietledger.app.feature.capture.accessibility.CmbBillWriter
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDateTime
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CmbSmsRegressionTest {
    private lateinit var db: AppDatabase
    private val accounts get() = db.accountDao()
    private val dao get() = db.transactionDao()
    private val at = LocalDateTime.of(2026, 12, 27, 11, 10).atZone(ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli()
    private val shop = "青竹书店"
    private val debit = "尾号5678消费12元，商户：$shop，余额88元"
    private var card = 0L
    private var wallet = 0L

    @Before fun prepare() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries().addCallback(AppDatabase.SEED_CALLBACK).build()
        CategoryRulesSource.resetForTest()
        LedgerCaptureBridge.installRules(context.assets.open(QuietLedgerApp.RULES_ASSET).bufferedReader().use { it.readText() })
        runBlocking {
            card = addCard("5678")
            wallet = accounts.findByAccountKey(PayChannel.WECHAT.accountKey)!!.id
            accounts.setEnabled(wallet, true)
            accounts.updateBalance(wallet, 10_000L, at)
        }
    }

    @After fun close() {
        db.close()
        CategoryRulesSource.resetForTest()
    }

    private suspend fun addCard(tail: String) = accounts.upsertAccount(AccountEntity(
        name = "招商银行$tail", type = AccountType.BANK_CARD, kind = AccountKind.ASSET,
        accountKey = "CMB_$tail", bankName = "招商银行", cardLast4 = tail,
        balanceCents = 10_000L, isEnabled = true,
    ))

    private suspend fun balance(id: Long) = accounts.findById(id)!!.balanceCents!!
    private suspend fun sms(body: String, offset: Long = 0L) = BankSms.handle(db, "95555", body, at + offset)
    private suspend fun pay(offset: Long = 0L, method: String = "", identity: String = "wx-order") =
        LedgerCaptureBridge.persistPaymentInto(db, PaymentIntent(
            PayChannel.WECHAT, PaymentKind.PAYMENT, 1200L, shop, method, at + offset, PackageWhitelist.WECHAT,
        ), identity)

    private suspend fun app(merchant: String, offset: Long, tail: String = "5678"): CmbCaptureCoordinator.Outcome {
        val event = NotifyEvent.CmbDebit(tail, 1200L, merchant, at + offset, PackageWhitelist.CMB)
        val trace = CmbNotificationGuard.Trace(LedgerCaptureBridge.persistInto(db, event), "app-$tail-$offset")
        return CmbCaptureCoordinator.record(db, event, LedgerCaptureBridge.rulesJson, trace = trace)
    }

    @Test fun wechatThenCmbSmsAndAppMoveTheOriginalToTheCardOnlyOnce() = runBlocking {
        val original = pay()
        sms("尾号5678消费12元，商户：微信支付-$shop", 10_000)
        assertFalse(app("微信支付-$shop", 20_000).inserted)
        assertEquals(1, dao.count())
        val row = dao.findById(original)!!
        assertEquals(card, row.accountId)
        assertEquals(shop, row.merchantRaw)
        assertEquals(Channel.WECHAT.name, row.paymentChannel)
        assertEquals(8_800L, balance(card))
        assertEquals(10_000L, balance(wallet))
    }

    @Test fun tenpayAloneDoesNotAutomaticallyMoveWalletMoney() = runBlocking {
        val original = pay()
        sms("尾号5678消费12元，商户：财付通-$shop", 10_000)
        assertEquals(1, dao.count())
        assertEquals(wallet, dao.findById(original)!!.accountId)
        val pending = dao.reviews().single()
        assertEquals(WeChatCmbMatcher.CARD_REVIEW, pending.fundingHint)
        assertEquals(8_800L, balance(wallet))
        assertEquals(10_000L, balance(card))
        assertTrue(CmbBillWriter.resolveDuplicate(db, pending.dedupHash, null))
        assertEquals(Channel.TENPAY.name, dao.findByDedupHash(pending.dedupHash)!!.paymentChannel)
        assertFalse(app("财付通-$shop", 45_000).inserted)
        assertEquals(2, dao.count())
        assertEquals(8_800L, balance(card))
    }

    @Test fun confirmedNewSmsIsTheCandidateForALaterAppReceipt() = runBlocking {
        val first = app("另一商户", 0).transactionId!!
        sms("尾号5678消费12元，商户：微信支付-$shop", 1_000)
        val pending = dao.reviews().single()
        assertEquals(first, pending.originTxId)
        assertTrue(CmbBillWriter.resolveDuplicate(db, pending.dedupHash, null))
        val second = dao.findByDedupHash(CmbNotificationGuard.transactionHash(pending))!!
        assertTrue(first != second.id)
        assertEquals(shop, second.merchantRaw)
        assertEquals(Channel.WECHAT.name, second.paymentChannel)
        assertFalse(app("微信支付-$shop", 45_000).inserted)
        val receipt = dao.reviews().single()
        assertEquals(second.id, CmbBillWriter.adjacentMatches(db, receipt).single().id)
        assertTrue(CmbBillWriter.resolveDuplicate(db, receipt.dedupHash, second.id))
        assertEquals(2, dao.count())
        assertEquals(7_600L, balance(card))
    }

    @Test fun confirmedMergeAlsoKeepsTheSmsAsEvidenceForAFollowingAppReceipt() = runBlocking {
        val first = app(shop, 0).transactionId!!
        sms(debit, 10_000)
        assertTrue(CmbBillWriter.resolveDuplicate(db, dao.reviews().single().dedupHash, first))
        assertFalse(app(shop, 45_000).inserted)
        assertEquals(first, dao.reviews().single().originTxId)
        assertEquals(1, dao.count())
        assertEquals(8_800L, balance(card))
    }

    @Test fun smsRebroadcastResendAndChangedBalanceHaveDifferentIdentities() = runBlocking {
        repeat(2) { sms(debit) }
        assertTrue(dao.reviews().isEmpty())
        repeat(2) { sms(debit, 8_000) }
        val pending = dao.reviews().single()
        val first = CmbBillWriter.adjacentMatches(db, pending).single()
        assertEquals(1, dao.count())
        assertEquals(8_800L, balance(card))
        assertTrue(CmbBillWriter.resolveDuplicate(db, pending.dedupHash, first.id))
        sms(debit.replace("88元", "76元"), 16_000)
        assertEquals(2, dao.count())
        assertEquals(7_600L, balance(card))
        assertTrue(dao.reviews().isEmpty())
        val audit = db.rawCaptureEventDao().recentNotifications(at, at + 16_000, 1200L, LedgerCaptureBridge.EVENT_CMB_DEBIT)
        assertTrue(audit.none { shop in it.rawTextSanitized || "余额" in it.rawTextSanitized })
    }

    @Test fun identicalCreditsCanStillBeConfirmedAsSeparateTransactions() = runBlocking {
        val body = "尾号5678工资入账12元，余额112元"
        sms(body)
        sms(body, 8_000)
        assertEquals(11_200L, balance(card))
        val pending = dao.reviews().single()
        assertTrue(CmbBillWriter.resolveDuplicate(db, pending.dedupHash, null))
        sms(body, 8_000)
        assertEquals(2, dao.count())
        assertEquals(12_400L, balance(card))
    }

    @Test fun simultaneousIdenticalRefundsRestoreEachCardOnce() = runBlocking {
        val other = addCard("5679")
        val first = app(shop, 0).transactionId!!
        val second = app(shop, 0, "5679").transactionId!!
        repeat(2) {
            sms("尾号5678退款12元，商户：$shop", 60_000)
            sms("尾号5679退款12元，商户：$shop", 60_000)
        }
        assertEquals(card, dao.findRefundsOf(first).single().accountId)
        assertEquals(other, dao.findRefundsOf(second).single().accountId)
        assertEquals(0L, dao.findById(first)!!.effectiveAmountCents)
        assertEquals(0L, dao.findById(second)!!.effectiveAmountCents)
        assertEquals(10_000L, balance(card))
        assertEquals(10_000L, balance(other))
        assertEquals(4, dao.count())
        assertTrue(dao.reviews().isEmpty())
    }

    @Test fun oldRefundReviewOnlyBlocksReplaysOnItsOwnCard() = runBlocking {
        val other = addCard("5679")
        val legacy = DedupHash.txHash(at, 1200L, "$shop-退款#招行退款")
        AccountRefundLedger.holdRefund(db, card, 1200L, at, "$shop-退款", legacy)
        repeat(2) {
            sms("尾号5678退款12元，商户：$shop")
            sms("尾号5679退款12元，商户：$shop")
        }
        assertEquals(listOf(card, other).sorted(), dao.reviews().map { it.accountId }.sorted())
        assertEquals(0, dao.count())
    }

    @Test fun wechatJustBeforeTheMinuteAndCmbJustAfterOnlyChargeTheCard() = runBlocking {
        val id = pay(59_000)
        repeat(2) { sms("尾号5678消费12元，商户：微信支付-$shop", 61_000) }
        assertEquals(card, dao.findById(id)!!.accountId)
        assertFalse(app("微信支付-$shop", 70_000).inserted)
        assertEquals(1, dao.count())
        assertEquals(10_000L, balance(wallet))
        assertEquals(8_800L, balance(card))
    }

    @Test fun cmbBeforeWechatAlsoUsesElapsedTimeAcrossMinutes() = runBlocking {
        sms("尾号5678消费12元，商户：微信支付-$shop", 59_000)
        val id = dao.findBetween(at, at + 60_000).single().id
        assertEquals(id, pay(134_000))
        assertEquals(1, dao.count())
        assertTrue(dao.reviews().isEmpty())
        assertEquals(10_000L, balance(wallet))
        assertEquals(8_800L, balance(card))
    }

    @Test fun missingShopWaitsForConfirmationAndKeepsTheWalletCandidate() = runBlocking {
        val id = pay()
        val body = "您尾号5678账户微信支付消费12元，余额88元"
        repeat(2) { sms(body, 10_000) }
        val pending = dao.reviews().single()
        assertEquals(WeChatCmbMatcher.CARD_REVIEW, pending.fundingHint)
        assertEquals(id, CmbBillWriter.adjacentMatches(db, pending).single().id)
        assertEquals(10_000L, balance(card))
        assertEquals(8_800L, balance(wallet))
        assertTrue(CmbBillWriter.resolveDuplicate(db, pending.dedupHash, id))
        sms(body, 10_000)
        assertEquals(1, dao.count())
        assertEquals(shop, dao.findById(id)!!.merchantRaw)
        assertEquals(8_800L, balance(card))
        assertEquals(10_000L, balance(wallet))
        assertTrue(dao.reviews().isEmpty())
    }

    @Test fun missingShopOnFirstReceiptDoesNotDebitWechatAgain() = runBlocking {
        sms("您尾号5678账户微信支付消费12元，余额88元")
        val id = dao.findBetween(at, at).single().id
        pay(75_000)
        val pending = dao.reviews().single()
        assertEquals(id, WalletNotificationGuard.matches(db, pending).single().id)
        assertTrue(WalletNotificationGuard.resolve(db, pending.dedupHash, id))
        pay(75_000)
        assertEquals(1, dao.count())
        assertEquals(8_800L, balance(card))
        assertEquals(10_000L, balance(wallet))
        assertTrue(dao.reviews().isEmpty())
    }

    @Test fun identicalWalletPaymentsAcrossMinutesAreNotSilentlyReassigned() = runBlocking {
        val first = pay()
        val second = pay(61_000, identity = "another-payment")
        sms("尾号5678消费12元，商户：微信支付-$shop", 65_000)
        val pending = dao.reviews().single()
        assertEquals(setOf(first, second), CmbBillWriter.adjacentMatches(db, pending).map { it.id }.toSet())
        assertEquals(10_000L, balance(card))
        assertEquals(7_600L, balance(wallet))
    }

    @Test fun explicitWalletAndExpiredPaymentsRemainIndependent() = runBlocking {
        pay(method = "零钱")
        sms("您尾号5678账户微信支付消费12元，余额88元", 61_000)
        pay(240_000, identity = "later-payment")
        sms("尾号5678消费12元，商户：微信支付-$shop", 360_001)
        assertEquals(4, dao.count())
        assertTrue(dao.reviews().isEmpty())
        assertEquals(7_600L, balance(card))
        assertEquals(7_600L, balance(wallet))
    }

    @Test fun differentOrMissingRefundShopCannotCancelTheOnlyEqualExpense() = runBlocking {
        sms(debit)
        val id = dao.findBetween(at, at).single().id
        repeat(2) {
            sms("尾号5678退款12元，商户：大山超市", 100_000)
            sms("尾号5678退款12元", 110_000)
        }
        assertEquals(2, dao.reviews().size)
        assertTrue(dao.reviews().all { AccountRefundLedger.isRefundReview(it.dedupHash) })
        assertEquals(1, dao.count())
        assertTrue(dao.findRefundsOf(id).isEmpty())
        assertEquals(1_200L, dao.findById(id)!!.effectiveAmountCents)
        assertEquals(8_800L, balance(card))
    }

    @Test fun commonShopPrefixDoesNotAuthorizeRefundButTheMatchingBranchDoes() = runBlocking {
        val id = app("青竹书店东店", 0).transactionId!!
        sms("尾号5678退款12元，商户：微信支付-青竹书店西店", 60_000)
        assertEquals(1, dao.reviews().size)
        assertTrue(dao.findRefundsOf(id).isEmpty())
        assertEquals(8_800L, balance(card))
        repeat(2) { sms("尾号5678退款12元，商户：微信支付-青竹书店东店", 90_000) }
        assertEquals(1, dao.findRefundsOf(id).size)
        assertEquals(0L, dao.findById(id)!!.effectiveAmountCents)
        assertEquals(10_000L, balance(card))
    }
}
