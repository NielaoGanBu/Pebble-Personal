package com.quietledger.app.feature.capture

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.QuietLedgerApp
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.engine.notify.CmbParser
import com.quietledger.app.core.engine.notify.NotificationPayload
import com.quietledger.app.core.engine.notify.PackageWhitelist
import com.quietledger.app.core.engine.payment.CaptureDecision
import com.quietledger.app.core.engine.payment.PaymentRouter
import com.quietledger.app.core.engine.reconcile.BillReconciler
import com.quietledger.app.core.model.DedupHash
import com.quietledger.app.core.model.EnrichmentState
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.TxType
import com.quietledger.app.feature.capture.accessibility.BillPatrolReconciler
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 第 3 批修复回归测试：
 * 1. S10-7 无匹配退款不再静默丢弃：落 sync_reviews + raw_capture_events，同时不虚增净收入；
 * 2. 花呗开启后，招行「花呗还款」自动记为 TRANSFER 并同步扣减招行余额与花呗待还；
 * 3. DAO 响应式 Flow 可观察交易条数变化；
 * 4. 手机端 BillReconciler + BillPatrolReconciler 对账补漏与回填商户名。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Step3ReconcileAndGapsTest {

    private val t0 = 1_766_700_000_000L
    private lateinit var db: AppDatabase
    private lateinit var rulesJson: String

    @Before
    fun setUp() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(ctx, AppDatabase::class.java)
            .allowMainThreadQueries()
            .addCallback(AppDatabase.SEED_CALLBACK)
            .build()
        rulesJson = ctx.assets.open(QuietLedgerApp.RULES_ASSET).bufferedReader().use { it.readText() }
        LedgerCaptureBridge.installRules(rulesJson)
        runBlocking {
            db.accountDao().upsertAccount(
                com.quietledger.app.core.database.entity.AccountEntity(
                    name = "招商银行卡",
                    type = com.quietledger.app.core.model.AccountType.BANK_CARD,
                    kind = com.quietledger.app.core.model.AccountKind.ASSET,
                    accountKey = "CMB_4601",
                    bankName = "招商银行",
                    cardLast4 = "4601",
                ),
            )
            db.accountDao().findByAccountKey("ALIPAY_BALANCE")?.let { db.accountDao().setEnabled(it.id, true) }
        }
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun testUnmatchedRefundLeavesAuditTrailWithoutInflatingIncome() = runBlocking {
        val intent = (PaymentRouter.route(
            NotificationPayload(PackageWhitelist.WECHAT, "微信支付", "微信支付 退款成功 ¥38.00 商户名称：美团", emptyList(), t0)
        ) as CaptureDecision.DirectRecord).intent

        val tx = SingleSourceLedger.recordIntent(db, intent, rulesJson)
        assertNull("无原单退款不得记为普通收入", tx)
        assertEquals(0, db.transactionDao().count())
        assertEquals(0, db.pendingSignalDao().count())
        assertTrue(AccountRefundLedger.isRefundReview(db.transactionDao().reviews().single().dedupHash))
        assertEquals("必须写入 raw_capture_events 留痕", 1, db.rawCaptureEventDao().count())
    }

    @Test
    fun testHuabeiRepaymentRecordsTransferWhenHuabeiEnabled() = runBlocking {
        val cmb = db.accountDao().findByAccountKey("CMB_4601")!!
        val huabei = db.accountDao().findByAccountKey("ALIPAY_HUABEI")!!
        db.openHelper.writableDatabase.execSQL(
            "UPDATE accounts SET is_enabled = 1, balance_cents = 50000 WHERE id = ?",
            arrayOf(huabei.id),
        )
        db.accountDao().updateBalance(cmb.id, 100_000L, t0 - 1_000L)

        val event = CmbParser.parse(
            NotificationPayload(PackageWhitelist.CMB, text = "您尾号4601的账户扣款人民币200.00元 花呗还款", postTime = t0)
        ).single()
        val outcome = CmbCaptureCoordinator.record(db, event, rulesJson, t0)
        assertTrue(outcome.inserted)

        val row = db.transactionDao().findById(outcome.transactionId!!)!!
        assertEquals(TxType.TRANSFER, row.type)
        assertEquals(0L, row.effectiveAmountCents)
        assertEquals(cmb.id, row.accountId)
        assertEquals(huabei.id, row.targetAccountId)
        assertEquals(80_000L, db.accountDao().findById(cmb.id)!!.balanceCents)
        assertEquals(30_000L, db.accountDao().findById(huabei.id)!!.balanceCents)
        assertEquals(1, db.transactionDao().observeCount().first())
    }

    @Test
    fun testOnDeviceBillReconcilerBackfillsMissingAndEnrichesBlankMerchant() = runBlocking {
        val wx = db.accountDao().findByAccountKey("WECHAT_BALANCE")!!
        val cmb = db.accountDao().findByAccountKey("CMB_4601")!!
        db.accountDao().updateBalance(wx.id, 10_000L, t0 - 1_000L)

        // 本地已有 1 笔招行裸扣款（商户名为空，¥25.00）
        val bare = CmbParser.parse(
            NotificationPayload(PackageWhitelist.CMB, text = "您尾号4601的账户扣款人民币25.00元", postTime = t0)
        ).single()
        val bareOut = CmbCaptureCoordinator.record(db, bare, rulesJson, t0)
        assertTrue(bareOut.inserted)

        // 手机端滚屏抓到 2 条账单：1 条对齐招行裸扣款并带商户「滴滴出行」，1 条是漏记的微信支出「蜜雪冰城 ¥8.00」
        val scraped = listOf(
            BillReconciler.ScrapedBillRow(
                type = TxType.EXPENSE, amountCents = 2_500L, occurredAt = t0 + 15_000L,
                merchantRaw = "滴滴出行", accountKey = "WECHAT_BALANCE", categoryId = "uncategorized",
                dedupHash = DedupHash.txHash(t0 + 15_000L, 2_500L, "滴滴出行"),
            ),
            BillReconciler.ScrapedBillRow(
                type = TxType.EXPENSE, amountCents = 800L, occurredAt = t0 + 600_000L,
                merchantRaw = "蜜雪冰城", accountKey = "WECHAT_BALANCE", categoryId = "uncategorized",
                dedupHash = DedupHash.txHash(t0 + 600_000L, 800L, "蜜雪冰城"),
            ),
        )

        val report = BillPatrolReconciler.reconcileAndApply(db, scraped, rulesJson)
        assertEquals(2, report.scanned)
        assertEquals(1, report.merchantEnriched)
        assertEquals(1, report.backfilled)
        assertEquals(2, db.transactionDao().count())

        // 裸扣款被补上「滴滴出行」并重分类为新增的 transport 分类
        val enriched = db.transactionDao().findById(bareOut.transactionId!!)!!
        assertEquals("滴滴出行", enriched.merchantRaw)
        assertEquals("transport", enriched.categoryId)
        assertEquals(EnrichmentState.ENRICHED, enriched.enrichmentState)

        // 漏记的「蜜雪冰城 ¥8.00」被补录进微信零钱并扣减余额、置 PENDING 进收件箱
        assertEquals(9_200L, db.accountDao().findById(wx.id)!!.balanceCents)
        val backfilled = db.transactionDao().findBetween(t0 + 500_000L, t0 + 700_000L).single()
        assertEquals("蜜雪冰城", backfilled.merchantRaw)
        assertEquals("dining", backfilled.categoryId)
        assertEquals(ReviewStatus.PENDING, backfilled.reviewStatus)
        assertNotNull(backfilled)
    }
}
