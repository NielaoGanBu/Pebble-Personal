package com.quietledger.app.feature.capture

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.android.accessibility.selecttospeak.SelectToSpeakService
import com.quietledger.app.core.backup.BackupRepository
import com.quietledger.app.core.backup.RestoreResult
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.entity.AaReceivableEntity
import com.quietledger.app.core.database.entity.AccountEntity
import com.quietledger.app.core.engine.cmb.CmbQueryMatcher
import com.quietledger.app.core.engine.cmb.CmbQueryParser
import com.quietledger.app.core.engine.ledger.StatsRules
import com.quietledger.app.core.engine.wechat.WeChatBillRowParser
import com.quietledger.app.core.engine.wechat.WeChatPaymentDetail
import com.quietledger.app.core.model.AccountKind
import com.quietledger.app.core.model.AccountType
import com.quietledger.app.core.model.LedgerZone
import com.quietledger.app.core.engine.notify.NotifyEvent
import com.quietledger.app.core.engine.notify.PackageWhitelist
import com.quietledger.app.core.engine.payment.PayChannel
import com.quietledger.app.core.engine.payment.PaymentIntent
import com.quietledger.app.core.engine.payment.PaymentKind
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.TxType
import com.quietledger.app.core.work.CleanupRunner
import com.quietledger.app.feature.capture.accessibility.AccessibilityNodes
import com.quietledger.app.feature.capture.accessibility.CmbBillWriter
import com.quietledger.app.feature.capture.accessibility.WeChatDetailReader
import com.quietledger.app.feature.capture.accessibility.WeChatAccessibilityCoordinator
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.LocalDateTime

/** 使用虚构卡号和样本，从两个真实解析入口到 Room，不依赖通知、网络或设备。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WeChatCmbReconciliationTest {
    private lateinit var db: AppDatabase
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val accounts get() = db.accountDao()
    private val dao get() = db.transactionDao()
    private val zone = LedgerZone.current
    private val at = LocalDateTime.of(2026, 6, 8, 12, 20).atZone(zone).toInstant().toEpochMilli()
    private val now = at + 3_600_000L
    private var card = 0L
    private var wx = 0L
    private var campus = 0L
    private val shop = "纸鸢小馆"
    private val prefix = "财付通-微信支付-"

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries().addCallback(AppDatabase.SEED_CALLBACK)
            .addCallback(com.quietledger.app.core.database.LegacyAccountFixture).build()
        runBlocking {
            card = addCard("1234")
            wx = accounts.findByAccountKey("WECHAT_BALANCE")!!.id
            campus = accounts.findByAccountKey("NEU_CAMPUS")!!.id
            for (id in listOf(card, wx, campus)) {
                accounts.setEnabled(id, true)
                accounts.updateBalance(id, 10_000L, at - 60_000L)
            }
        }
    }

    @After fun tearDown() = db.close()

    private suspend fun addCard(tail: String): Long {
        val key = "CMB_$tail"
        accounts.upsertAccount(AccountEntity(name = "测试招行", accountKey = key, bankName = "招商银行",
            cardLast4 = tail, type = AccountType.BANK_CARD, kind = AccountKind.ASSET,
            balanceCents = 10_000L, isEnabled = true))
        return accounts.findByAccountKey(key)!!.id
    }

    private fun detail(name: String = prefix + shop, time: String = "12:20:15", tail: String = "1234"): CmbQueryMatcher.Verified {
        val labels = listOf("银行卡", "招商银行一卡通($tail)", "子账户", "人民币 活期结算户01", "交易查询",
            "网联协议支付", "余额:88.12", "-11.88", "2026-06-08")
        val row = CmbQueryParser.query(labels)!!.rows.single()
        val fields = listOf("交易详情", "-￥11.88", "余额 ￥88.12", "交易卡号", "**** $tail",
            "交易时间", "2026-06-08 $time", "交易币种", "人民币(￥)", "银行交易类型", "网联协议支付", "备注", name)
        return CmbQueryMatcher.Verified(row, CmbQueryParser.detail(fields, row)!!)
    }

    private suspend fun bank(vararg entries: CmbQueryMatcher.Verified) =
        CmbBillWriter.writeBankRows(db, CmbQueryMatcher.bills(entries.toList().ifEmpty { listOf(detail()) }, zone),
            rulesJson = "", nowMillis = now).also { assertEquals(0, it.failed) }

    private fun page(vararg names: String) = WeChatBillRowParser.parseNodeRows(
        names.toList().ifEmpty { listOf(shop) }.map { "$it,6月8日12点20分,支出11.88元,按钮。点按两次并按住可长按" },
        now, zone).rows.also { assertEquals(names.size.coerceAtLeast(1), it.size) }

    private suspend fun wallet(vararg names: String) = WeChatAccessibilityCoordinator.handleBillRows(db, page(*names), now)
    private suspend fun balance(id: Long) = accounts.findById(id)!!.balanceCents
    private suspend fun rows() = dao.findBetween(0, Long.MAX_VALUE)

    private suspend fun assertSingle() {
        val all = rows()
        assertEquals("只保留一笔支出", 1, all.size)
        val tx = all.single()
        assertEquals(card, tx.accountId)
        assertEquals(TxType.EXPENSE, tx.type)
        assertEquals(1188L, StatsRules.netExpenseCents(all.map { SingleSourceLedger.toDomain(it) }))
        assertEquals(8812L, balance(card))
        assertEquals(10000L, balance(wx))
        assertEquals(10000L, balance(campus))
        assertTrue(dao.reviews().isEmpty())
    }

    @Test fun queryThenWalletRepeatedDoesNotCreateASecondExpense() = runBlocking {
        bank()
        val id = rows().single().id
        repeat(3) {
            wallet()
            bank()
            assertSingle()
            assertEquals(id, rows().single().id)
        }
    }

    @Test fun walletThenQueryMovesTheOriginalOnce() = runBlocking {
        wallet()
        val tx = rows().single()
        assertEquals(wx, tx.accountId)
        assertEquals(8812L, balance(wx))
        repeat(3) {
            bank()
            wallet()
            assertSingle()
            assertEquals(tx.id, rows().single().id)
        }
    }

    @Test fun campusSaleDoesNotBecomeRecharge() = runBlocking {
        bank(detail(prefix + "东北大学"))
        wallet("东北大学")
        assertSingle()
    }

    @Test fun freshLedgerSchoolPaymentUsesOnlyTheBankAndSurvivesResync() = runBlocking {
        accounts.deleteById(campus)
        val name = "东北大学"
        repeat(3) {
            wallet(name)
            bank(detail(prefix + name))
        }
        val tx = rows().single()
        assertEquals(TxType.EXPENSE, tx.type)
        assertEquals(1188L, tx.effectiveAmountCents)
        assertEquals(card, tx.accountId)
        assertNull(tx.targetAccountId)
        assertEquals(8812L, balance(card))
        assertEquals(10000L, balance(wx))
        assertNull(accounts.findByAccountKey("NEU_CAMPUS"))
        assertTrue(dao.reviews().isEmpty())
    }

    @Test fun disabledLegacyCardDoesNotAbsorbMoneyOrTriggerAnExternalTransfer() = runBlocking {
        accounts.setEnabled(campus, false)
        val name = "东北大学_充值_一卡通充值"
        repeat(2) {
            bank(detail(prefix + name))
            wallet(name)
            assertSingle()
            assertNull(rows().single().targetAccountId)
        }
    }

    @Test fun actualCampusTopUpTransfersOnceWithoutSpending() = runBlocking {
        val name = "东北大学_充值_一卡通充值"
        repeat(2) {
            bank(detail(prefix + name))
            wallet(name)
        }
        val tx = rows().single()
        assertEquals(TxType.TRANSFER, tx.type)
        assertEquals(campus, tx.targetAccountId)
        assertEquals(0L, tx.effectiveAmountCents)
        assertEquals(8812L, balance(card))
        assertEquals(10000L, balance(wx))
        assertEquals(11188L, balance(campus))
    }

    @Test fun anotherPaymentChannelNeverClaimsWechatEvenAtSameShop() = runBlocking {
        bank(detail("支付宝-$shop"))
        wallet()
        assertEquals(2, rows().size)
        assertEquals(8812L, balance(wx))
        assertEquals(8812L, balance(card))
    }

    @Test fun sameAmountSameMinuteDifferentShopIsNotAMatch() = runBlocking {
        bank()
        wallet("另一家水果铺")
        assertEquals(2, rows().size)
        assertEquals(8812L, balance(wx))
    }

    @Test fun parallelSyncWithReplaysKeepsOneDebit() = runBlocking {
        List(6) { n -> async { if (n % 2 == 0) bank() else wallet() } }.awaitAll()
        assertSingle()
    }

    @Test fun differentMinutesAreNeverMergedByProximity() = runBlocking {
        bank(detail(time = "12:19:59"))
        wallet()
        assertEquals(2, rows().size)
        assertEquals(8812L, balance(wx))
        assertEquals(8812L, balance(card))
    }

    @Test fun consecutiveIdenticalWalletPurchasesWaitForExactBankEvidence() = runBlocking {
        repeat(2) { wallet(shop, shop) }
        val payments = rows()
        assertEquals(2, payments.size)
        assertEquals(7624L, balance(wx))
        bank()
        val review = dao.reviews().single()
        assertEquals(2, CmbBillWriter.adjacentMatches(db, review).size)
        assertEquals(10000L, balance(card))
        assertTrue(CmbBillWriter.resolveDuplicate(db, review.dedupHash, payments.first().id))
        repeat(2) { bank(); wallet(shop, shop) }
        assertEquals(2, rows().size)
        assertEquals(8812L, balance(wx))
        assertEquals(8812L, balance(card))
        assertTrue(dao.reviews().isEmpty())
    }

    @Test fun oneBankAndTwoBillsRequireReviewBeforeCountingTheSecond() = runBlocking {
        bank()
        repeat(2) { wallet(shop, shop) }
        assertEquals(1, rows().size)
        val id = rows().single().id
        val pending = dao.reviews()
        assertEquals(2, pending.size)
        assertTrue(WalletNotificationGuard.resolve(db, pending.first().dedupHash, id))
        assertFalse(WalletNotificationGuard.resolve(db, pending.last().dedupHash, id))
        assertTrue(WalletNotificationGuard.resolve(db, pending.last().dedupHash, null))
        repeat(2) { wallet(shop, shop); bank() }
        assertEquals(2, rows().size)
        assertEquals(8812L, balance(wx))
        assertEquals(8812L, balance(card))
        assertTrue(dao.reviews().isEmpty())
    }

    @Test fun weakTenpayMarkerDoesNotClaimTheWallet() = runBlocking {
        wallet()
        repeat(2) { bank(detail("财付通-$shop")) }
        val review = dao.reviews().single()
        assertEquals(wx, rows().single().accountId)
        assertEquals(10000L, balance(card))
        assertTrue(CmbBillWriter.resolveDuplicate(db, review.dedupHash, rows().single().id))
        bank(detail("财付通-$shop"))
        wallet()
        assertSingle()
    }

    @Test fun onlyTheMerchantNameContainsWechat() = runBlocking {
        val title = "书店微信支付服务站"
        bank(detail(title))
        wallet(title)
        assertEquals(1, dao.reviews().size)
        assertEquals(10000L, balance(wx))
        assertEquals(8812L, balance(card))
    }

    private suspend fun notice(method: String = "") =
        SingleSourceLedger.recordIntent(db, PaymentIntent(PayChannel.WECHAT, PaymentKind.PAYMENT,
            1188, shop, method, at + 15000L, PackageWhitelist.WECHAT))

    @Test fun explicitChangePaymentSurvivesCleanupAndLaterBankDebit() = runBlocking {
        notice("零钱")
        wallet()
        CleanupRunner.purge(db, at + 40L * 86_400_000L)
        repeat(2) { bank(); wallet() }
        assertEquals(2, rows().size)
        assertEquals(8812L, balance(wx))
        assertEquals(8812L, balance(card))
    }

    @Test fun walletNotificationAfterQueryCannotDuplicateCardPayment() = runBlocking {
        bank()
        notice()
        wallet()
        assertSingle()
    }

    @Test fun bankNotificationThenVerifiedQueryAndWalletOnlyDebitOneCard() = runBlocking {
        CmbCaptureCoordinator.record(db, NotifyEvent.CmbDebit("1234", 1188L, "", at + 17_000, PackageWhitelist.CMB), "")
        val id = rows().single().id
        bank()
        wallet()
        assertEquals(id, rows().single().id)
        assertSingle()
    }

    @Test fun walletFirstKeepsCategoryBudgetAndGetsExactPaymentTime() = runBlocking {
        wallet()
        val tx = rows().single()
        dao.setBudget(tx.id, spread = true, excluded = false, locked = true)
        bank()
        assertSingle()
        val after = rows().single()
        assertTrue(after.monthlySpread && after.budgetLocked)
        assertEquals(tx.categoryId, after.categoryId)
        assertEquals(at + 15_000L, after.occurredAt)
    }

    @Test fun genuineTopUpAfterWalletIsStillAnInternalTransfer() = runBlocking {
        val name = "东北大学_充值_一卡通充值"
        wallet(name)
        repeat(2) { bank(detail(prefix + name)); wallet(name) }
        assertEquals(campus, rows().single().targetAccountId)
        assertEquals(TxType.TRANSFER, rows().single().type)
        assertEquals(8812L, balance(card))
        assertEquals(10000L, balance(wx))
        assertEquals(11188L, balance(campus))
    }

    @Test fun protectedAaIsNotMovedAndNoSecondDebitIsPosted() = runBlocking {
        wallet()
        val id = rows().single().id
        val aaId = db.ledgerExtrasDao().insertAaReceivable(AaReceivableEntity(originTxId = id,
            totalPaidCents = 1188, selfShareCents = 594, remainingCents = 594, createdAt = now))
        dao.applyAaSplit(id, 594L, aaId, ReviewStatus.USER_CONFIRMED)
        repeat(2) { bank() }
        val tx = rows().single()
        assertEquals(aaId, tx.aaReceivableId)
        assertEquals(594L, tx.effectiveAmountCents)
        assertEquals(1, dao.reviews().size)
        assertEquals(10000L, balance(card))
        assertEquals(8812L, balance(wx))
    }

    @Test fun userConfirmedExpenseRequiresExplicitReassignment() = runBlocking {
        wallet()
        val id = rows().single().id
        dao.updateReviewStatus(id, ReviewStatus.USER_CONFIRMED)
        repeat(2) { bank() }
        assertEquals(wx, rows().single().accountId)
        val pending = dao.reviews().single()
        assertTrue(CmbBillWriter.resolveDuplicate(db, pending.dedupHash, id))
        bank()
        wallet()
        assertSingle()
        assertEquals(ReviewStatus.USER_CONFIRMED, rows().single().reviewStatus)
    }

    @Test fun refundMarkRestoresTheBankOnlyOnce() = runBlocking {
        bank()
        repeat(2) {
            WeChatAccessibilityCoordinator.handleBillRows(db, listOf(page().single().copy(refunded = true)), now)
            bank()
        }
        val expense = rows().single { it.type == TxType.EXPENSE }
        assertEquals(0L, expense.effectiveAmountCents)
        assertEquals(card, rows().single { it.refundOfTxId == expense.id }.accountId)
        assertEquals(10000L, balance(card))
        assertEquals(10000L, balance(wx))
    }

    private suspend fun refund() = WeChatAccessibilityCoordinator.handleBillRows(db,
        WeChatBillRowParser.parseNodeRows(listOf("$shop-退款,6月8日12点32分,收入3.00元,按钮"), now, zone).rows, now)

    @Test fun partialWechatRefundAfterPairingCreditsOnlyTheCard() = runBlocking {
        bank()
        wallet()
        repeat(2) { refund(); bank(); wallet() }
        val expense = rows().single { it.type == TxType.EXPENSE }
        assertEquals(888L, expense.effectiveAmountCents)
        assertEquals(card, rows().single { it.refundOfTxId == expense.id }.accountId)
        assertEquals(9112L, balance(card))
        assertEquals(10000L, balance(wx))
    }

    @Test fun existingPartialRefundPreventsSilentWalletMigration() = runBlocking {
        wallet()
        refund()
        repeat(2) { bank(); wallet() }
        assertEquals(2, rows().size)
        assertEquals(888L, rows().single { it.type == TxType.EXPENSE }.effectiveAmountCents)
        assertEquals(1, dao.reviews().size)
        assertEquals(9112L, balance(wx))
        assertEquals(10000L, balance(card))
    }

    private fun receipt(method: String = "招商銀行儲蓄卡(1234)", time: String = "12:20:15", name: String = shop) =
        listOf(name, "-11.88", "目前狀態", "支付成功", "支付時間", "2026/06/08 $time",
            "商家全稱", name, "收單機構", "财付通支付科技有限公司", "支付方式", method, "支付说明",
            "优先支付方式零钱余额不足，已自动更换支付方式完成支付", "交易單號", "9000000000000000000000000001")

    @Test fun ordinaryWalletFirstDoesNotOpenEveryDetail() = runBlocking {
        val rows = page(shop, "点心铺", "小书屋")
        WeChatAccessibilityCoordinator.handleBillRows(db, rows, now)
        assertTrue(WeChatCmbMatcher.pendingRows(db, rows).isEmpty())
        bank()
        assertTrue(WeChatCmbMatcher.pendingRows(db, rows).isEmpty())
        assertEquals(3, dao.count())
    }

    @Test fun onlyTheAmbiguousOrderIsSelectedAndDetailsCanClearTenpay() = runBlocking {
        bank(detail("财付通-$shop"))
        val rows = page(shop, "茶铺")
        WeChatAccessibilityCoordinator.handleBillRows(db, rows, now)
        val target = WeChatCmbMatcher.pendingRows(db, rows).single()
        assertEquals(shop, target.title)
        val proof = WeChatPaymentDetail.parse(receipt(), target)!!
        assertEquals("1234", proof.cardLast4)
        assertEquals(at + 15_000L, proof.paidAt)
        assertEquals(0, WeChatCmbMatcher.confirmDetail(db, target, proof))
        assertEquals(card, dao.findByWechatBill(target.dedupHash)!!.accountId)
        assertTrue(dao.reviews().isEmpty())
        assertTrue(WeChatCmbMatcher.pendingRows(db, rows).isEmpty())
        assertEquals(2, dao.count())
    }

    @Test fun tenpayAfterWalletUsesDetailsInTheNextWechatSync() = runBlocking {
        wallet()
        bank(detail("财付通-$shop"))
        val target = WeChatCmbMatcher.pendingRows(db, page()).single()
        val proof = WeChatPaymentDetail.parse(receipt(), target)!!
        WeChatCmbMatcher.confirmDetail(db, target, proof)
        bank(detail("财付通-$shop"))
        wallet()
        assertSingle()
    }

    @Test fun secondAndTailMustBothMatchBeforeClaimingOneOfTwoCards() = runBlocking {
        val other = addCard("5678")
        bank(detail(), detail(time = "12:20:33", tail = "5678"))
        wallet()
        val row = WeChatCmbMatcher.pendingRows(db, page()).single()
        for (bad in listOf(receipt("招商银行储蓄卡(5678)"), receipt(time = "12:20:35"))) {
            WeChatCmbMatcher.confirmDetail(db, row, WeChatPaymentDetail.parse(bad, row)!!)
            assertNull(dao.findByWechatBill(row.dedupHash))
            assertEquals(1, dao.reviews().size)
        }
        val right = receipt("招商银行储蓄卡(5678)", time = "12:20:33")
        WeChatCmbMatcher.confirmDetail(db, row, WeChatPaymentDetail.parse(right, row)!!)
        assertEquals(other, dao.findByWechatBill(row.dedupHash)!!.accountId)
        assertEquals(2, rows().size)
        assertEquals(10000L, balance(wx))
        assertTrue(dao.reviews().isEmpty())
    }

    @Test fun sameMinuteTwinsCanUseDifferentPaymentMethods() = runBlocking {
        bank()
        wallet(shop, shop)
        val (first, second) = WeChatCmbMatcher.pendingRows(db, page(shop, shop))
        val change = WeChatPaymentDetail.parse(receipt("零錢").dropLast(1) + "9000000000000000000000000002", first)!!
        assertNull(change.cardLast4)
        assertEquals(1, WeChatCmbMatcher.confirmDetail(db, first, change))
        WeChatCmbMatcher.confirmDetail(db, second, WeChatPaymentDetail.parse(receipt(), second)!!)
        repeat(2) { wallet(shop, shop); bank() }
        assertEquals(2, rows().size)
        assertEquals(8812L, balance(wx))
        assertEquals(8812L, balance(card))
        assertTrue(dao.reviews().isEmpty())
    }

    @Test fun unrelatedOrIncompleteDetailNeverAuthorizesAPair() {
        val row = page().single()
        for (bad in listOf(receipt("其他银行储蓄卡(1234)"), receipt("零钱不足"), receipt("招商银行"),
                receipt(time = "12:21:15"), receipt(name = "茶铺"), receipt().dropLast(1),
                receipt() + listOf("支付方式", "零钱"), receipt().map { if (it == "-11.88") "+11.88" else it },
                receipt().map { if (it == "支付成功") "支付失败" else it })) {
            assertNull(WeChatPaymentDetail.parse(bad, row))
        }
    }

    @Test fun manualWalletCalibrationBetweenSyncsIsNotCreditedAgain() = runBlocking {
        wallet()
        assertEquals(8812L, balance(wx))
        accounts.updateBalance(wx, 7654L, now)
        repeat(2) { bank(); wallet() }
        assertEquals(card, rows().single().accountId)
        assertEquals(7654L, balance(wx))
        assertEquals(8812L, balance(card))
    }

    private suspend fun cardNotice(memo: String) = CmbCaptureCoordinator.record(db,
        NotifyEvent.CmbDebit("1234", 1188L, memo, at + 15_000, PackageWhitelist.CMB), "")

    @Test fun bareCardNoticeBetweenWalletAndQueryDoesNotBlockLaterProof() = runBlocking {
        wallet()
        cardNotice("")
        repeat(2) { bank(); wallet() }
        assertSingle()
    }

    @Test fun verifiedCardNotificationFirstAndLaterQueryKeepBothIdentities() = runBlocking {
        cardNotice(prefix + shop)
        wallet()
        assertSingle()
        repeat(2) { bank(); wallet(); cardNotice(prefix + shop) }
        assertSingle()
        assertNotNull(rows().single().cmbBillKey)
        assertNotNull(rows().single().wechatBillKey)
    }

    @Test fun walletThenVerifiedNotificationThenQueryReplayOnlyChargesOnce() = runBlocking {
        wallet()
        val id = rows().single().id
        repeat(2) { cardNotice(prefix + shop); bank(); wallet() }
        assertSingle()
        assertEquals(id, rows().single().id)
        assertTrue(rows().single().cmbBillKey!!.startsWith("cmbq:"))
    }

    @Test fun knownChangePaymentAndExplicitWeChatBankNotificationAreSeparate() = runBlocking {
        notice("零钱")
        wallet()
        cardNotice(prefix + shop)
        repeat(2) { bank(); wallet() }
        assertEquals(2, rows().size)
        assertEquals(8812L, balance(wx))
        assertEquals(8812L, balance(card))
    }

    @Test fun sameMinuteAndMerchantTwoRealCardPaymentsAreBothKept() = runBlocking {
        val entries = arrayOf(detail(time = "12:20:45"), detail())
        bank(*entries)
        wallet(shop, shop)
        val pending = WeChatCmbMatcher.pendingRows(db, page(shop, shop))
        assertEquals(2, pending.size)
        for ((i, target) in pending.withIndex()) {
            val atSecond = if (i == 0) "12:20:45" else "12:20:15"
            val fields = receipt(time = atSecond).dropLast(1) + "900000000000000000000000000$i"
            WeChatCmbMatcher.confirmDetail(db, target, WeChatPaymentDetail.parse(fields, target)!!)
        }
        repeat(2) { bank(*entries); wallet(shop, shop) }
        assertEquals(2, rows().size)
        assertTrue(rows().all { it.accountId == card && it.wechatBillKey != null })
        assertEquals(7624L, balance(card))
        assertEquals(10000L, balance(wx))
        assertTrue(dao.reviews().isEmpty())
    }

    @Test fun ignoringAnAmbiguousWalletItemPersistsDuringRescan() = runBlocking {
        bank(detail("财付通-$shop"))
        wallet()
        val review = dao.reviews().single()
        assertTrue(CmbBillWriter.ignoreBankReview(db, review.dedupHash))
        repeat(2) { wallet(); bank(detail("财付通-$shop")) }
        assertSingle()
        assertNull(rows().single().wechatBillKey)
    }

    @Test fun priorWechatBillIsNotStolenByAnAlipayNotification() = runBlocking {
        wallet()
        cardNotice("支付宝-$shop")
        assertEquals(2, rows().size)
        assertEquals(8812L, balance(wx))
        assertEquals(8812L, balance(card))
    }

    @Test fun paymentChannelMustBeInAnUnambiguousPrefix() {
        assertEquals(CmbQueryParser.Channel.WECHAT, CmbQueryParser.paymentChannel("微信支付：$shop"))
        assertEquals(CmbQueryParser.Channel.WECHAT, CmbQueryParser.paymentChannel("财付通－微信支付—$shop"))
        assertEquals(CmbQueryParser.Channel.TENPAY, CmbQueryParser.paymentChannel("财付通-$shop"))
        assertEquals(CmbQueryParser.Channel.OTHER, CmbQueryParser.paymentChannel("网银在线-京东商城-$shop"))
        assertEquals(CmbQueryParser.Channel.ALIPAY, CmbQueryParser.paymentChannel("支付宝-京东支付-$shop"))
        assertEquals(CmbQueryParser.Channel.OTHER, CmbQueryParser.paymentChannel("支付宝-微信支付-$shop"))
        assertEquals(CmbQueryParser.Channel.UNKNOWN, CmbQueryParser.paymentChannel("商场微信支付服务台"))
    }

    @Suppress("DEPRECATION")
    private fun screen(
        labels: List<String>, pkg: String = PackageWhitelist.WECHAT, onClick: ((Int) -> Unit)? = null,
    ) =
        AccessibilityNodeInfo.obtain().apply {
            packageName = pkg
            isVisibleToUser = true
            labels.forEachIndexed { index, label ->
                val node = AccessibilityNodeInfo.obtain().apply {
                    packageName = pkg
                    text = label
                    isClickable = label.contains("按钮")
                    isVisibleToUser = true
                    val top = 40 + 64 * index
                    setBoundsInScreen(Rect(8, top, 208, top + 56))
                }
                // Robolectric 的 getChild 返回副本，监听器需在原节点加入树前绑定。
                if (node.isClickable && onClick != null) shadowOf(node).setOnPerformActionListener { action, _ ->
                    onClick(action)
                    true
                }
                shadowOf(this).addChild(node)
            }
        }

    private fun visitAmbiguousRows(count: Int, leave: Boolean = false, startCancelled: Boolean = false) = runBlocking {
        val controller = Robolectric.buildService(SelectToSpeakService::class.java).create()
        try {
            val service = controller.get()
            val shadow = shadowOf(service)
            val labels = listOf("支出￥11.88") + List(count) { "$shop,6月8日12点20分,支出11.88元,按钮" }
            val actions = mutableListOf<Int>()
            val page = screen(labels) { action ->
                actions += action
                shadow.setRootInActiveWindow(if (leave) screen(receipt(), "other.package") else screen(receipt()))
            }
            val sorted = WeChatBillRowParser.parseNodeRows(labels, now).rows
            val reader = WeChatDetailReader {
                if (shadow.globalActionsPerformed.size == actions.size) shadow.setRootInActiveWindow(page)
            }
            shadow.setRootInActiveWindow(page)
            val normal = reader.check(db, labels, now, service) { true }
            assertTrue(normal.onList)
            assertTrue(actions.isEmpty())
            bank(detail("财付通-$shop"))
            WeChatAccessibilityCoordinator.handleBillRows(db, sorted, now)
            assertEquals(count, dao.reviews().size)
            val result = reader.check(db, labels, now, service) { !startCancelled }
            assertFalse(reader.busy)
            assertTrue(shadow.gesturesDispatched.isEmpty())
            when {
                startCancelled || leave -> {
                    assertFalse(result.onList)
                    assertEquals(if (leave) 1 else 0, actions.size)
                    assertTrue(shadow.globalActionsPerformed.isEmpty())
                    assertEquals(count, dao.reviews().size)
                }
                else -> {
                    assertTrue(result.onList)
                    assertEquals(List(minOf(count, 4)) { AccessibilityNodeInfo.ACTION_CLICK }, actions)
                    assertEquals(List(actions.size) { AccessibilityService.GLOBAL_ACTION_BACK }, shadow.globalActionsPerformed)
                    // 所有模拟详情都使用同一单号，不能认领两次。
                    assertEquals(count - 1, dao.reviews().size)
                    assertEquals(10000L, balance(wx))
                    assertEquals(8812L, balance(card))
                    val previous = actions.size
                    reader.check(db, labels, now, service) { true }
                    assertEquals(previous, actions.size)
                }
            }
        } finally {
            controller.destroy()
        }
    }

    @Test fun simulatedServiceReadsOnlyAmbiguityThenReturnsToTheList() = visitAmbiguousRows(1)
    @Test fun detailReaderStopsAfterFourAndDoesNotReuseAnOrder() = visitAmbiguousRows(5)
    @Test fun leavingWechatNeverTriggersBackInAnotherApp() = visitAmbiguousRows(1, leave = true)
    @Test fun cancelledSyncNeverClicksOrBacksOut() = visitAmbiguousRows(1, startCancelled = true)

    @Test fun offscreenOrChangedListsAreNeverClickedByPosition() {
        val label = "$shop,6月8日12点20分,支出11.88元,按钮"
        val root = screen(listOf("支出￥11.88", label, label))
        val rows = page(shop, shop)
        assertNull(AccessibilityNodes.wechatRowNode(root, rows, 1, now, 320, 100))
        assertNull(AccessibilityNodes.wechatRowNode(root, page(), 0, now, 320, 800))
        assertNotNull(AccessibilityNodes.wechatRowNode(root, rows, 1, now, 320, 800))
    }

    @Test fun walletRefundNotificationAndBillAgreeOnTheOriginalCard() = runBlocking {
        bank()
        wallet()
        val refundNotice = PaymentIntent(PayChannel.WECHAT, PaymentKind.REFUND, 300L, shop, "",
            at + 12 * 60_000L + 4000L, PackageWhitelist.WECHAT)
        SingleSourceLedger.recordIntent(db, refundNotice)
        assertEquals(9112L, balance(card))
        assertEquals(10000L, balance(wx))
        repeat(2) {
            refund()
            SingleSourceLedger.recordIntent(db, refundNotice)
        }
        assertEquals(2, rows().size)
        assertEquals(888L, rows().single { it.type == TxType.EXPENSE }.effectiveAmountCents)
        assertEquals(9112L, balance(card))
        assertEquals(10000L, balance(wx))
    }

    @Test fun separatePaymentAfterCompletedPairIsNeverAbsorbedByTheSameBankRow() = runBlocking {
        bank()
        wallet()
        val paired = rows().single().id
        repeat(2) { wallet(shop, shop) }
        assertEquals(2, rows().size)
        assertEquals(card, dao.findById(paired)!!.accountId)
        assertEquals(8812L, balance(wx))
        assertEquals(8812L, balance(card))
    }

    @Test fun confirmedCardChoiceDoesNotEnableAlipayToConsumeSameReceipt() = runBlocking {
        val ali = accounts.findByAccountKey("ALIPAY_BALANCE")!!
        accounts.setEnabled(ali.id, true)
        accounts.updateBalance(ali.id, 10000L, at)
        bank()
        SingleSourceLedger.recordIntent(db, PaymentIntent(PayChannel.ALIPAY, PaymentKind.PAYMENT, 1188L, shop,
            "", at + 15_000L, PackageWhitelist.ALIPAY))
        wallet()
        assertEquals(2, dao.count())
        assertEquals(8812L, balance(ali.id))
        assertEquals(8812L, balance(card))
        assertEquals(10000L, balance(wx))
    }

    @Test fun partialScrollCannotTurnAnAmbiguousPairIntoASilentMatch() = runBlocking {
        bank()
        wallet(shop, shop)
        wallet()
        assertEquals(2, dao.reviews().size)
        assertNull(rows().single().wechatBillKey)
        assertEquals(10000L, balance(wx))
    }

    @Test fun separatelyConfirmedBankNotificationCanStillBeFoundByTheQuery() = runBlocking {
        wallet()
        val walletTx = rows().single()
        dao.updateReviewStatus(walletTx.id, ReviewStatus.USER_CONFIRMED)
        cardNotice(prefix + shop)
        val held = dao.reviews().single()
        assertTrue(CmbBillWriter.resolveDuplicate(db, held.dedupHash, null))
        repeat(2) { bank(); wallet() }
        assertEquals(2, rows().size)
        assertEquals(8812L, balance(wx))
        assertEquals(8812L, balance(card))
        assertTrue(dao.reviews().isEmpty())
    }

    @Test fun backupRestoresPairAfterDiagnosticCleanup() = runBlocking {
        bank()
        wallet()
        CleanupRunner.purge(db, at + 40L * 86_400_000L)
        val repo = BackupRepository(db, context.contentResolver)
        val saved = repo.exportText()
        assertTrue(repo.restoreText(saved) is RestoreResult.Restored)
        wallet()
        bank()
        assertSingle()
    }
}
