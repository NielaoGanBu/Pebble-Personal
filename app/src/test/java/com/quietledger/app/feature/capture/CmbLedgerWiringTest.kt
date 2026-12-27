package com.quietledger.app.feature.capture

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.engine.classify.Classifier
import com.quietledger.app.core.engine.notify.CmbParser
import com.quietledger.app.core.engine.notify.NotificationPayload
import com.quietledger.app.core.engine.notify.NotifyEvent
import com.quietledger.app.core.engine.notify.PackageWhitelist
import com.quietledger.app.core.model.EnrichmentState
import com.quietledger.app.core.model.PendingSignal
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.SignalSource
import com.quietledger.app.core.model.TxType
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 阶段 20 观察项 2/3 的接线回归：**招行通知必须真的变成 `transactions` 行**，
 * 且 ±15s 内的电商信号必须把裸扣款的商户名补上（信号先到 / 后到两种时序）。
 *
 * 这些用例在接线前必然失败（`transactions` 恒 0 行、`FusionEngine` 无调用点），
 * 因此它们锁的是「链路真的通了」，而不是「解析函数返回了对象」。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CmbLedgerWiringTest {

    private val t0 = 1_766_000_000_000L
    private lateinit var db: AppDatabase
    private lateinit var rulesJson: String

    @Before fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries().addCallback(AppDatabase.SEED_CALLBACK).build()
        rulesJson = context.assets.open("rules/categories_v1.json").bufferedReader().use { it.readText() }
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
            listOf("ALIPAY_BALANCE", "NEU_CAMPUS").forEach { key ->
                db.accountDao().findByAccountKey(key)?.let { db.accountDao().setEnabled(it.id, true) }
            }
        }
    }

    @After fun tearDown() { db.close() }

    /** 招行文案 → 事件；真正的解析入口，不手搓 NotifyEvent。 */
    private fun cmbEvent(text: String, postTime: Long = t0): NotifyEvent.CmbDebit =
        CmbParser.parse(NotificationPayload(PackageWhitelist.CMB, text = text, postTime = postTime)).first()

    private fun signal(source: SignalSource, hint: String, at: Long) = PendingSignal(
        source = source, merchantHint = hint, packageName = PackageWhitelist.TAOBAO,
        capturedAt = at, expiresAt = at + 60_000L, consumed = false,
    )

    @Test fun testCmbDebitBecomesTransaction() = runBlocking {
        val event = cmbEvent("您尾号4601的账户扣款人民币10.01元")
        assertEquals(1001L, event.amountCents)

        val outcome = CmbCaptureCoordinator.record(db, event, rulesJson, event.occurredAt)

        assertTrue("招行扣款必须落 transactions", outcome.inserted)
        val rows = db.transactionDao().findBetween(t0 - 1000, t0 + 1000)
        assertEquals(1, rows.size)
        assertEquals(TxType.EXPENSE, rows[0].type)
        assertEquals(1001L, rows[0].amountCents)
        assertEquals(1001L, rows[0].effectiveAmountCents)
        // 裸扣款文案里没有商户 → 分类器给兜底并置 PENDING，交收件箱核对。
        assertEquals(Classifier.UNCATEGORIZED, rows[0].categoryId)
        assertEquals(ReviewStatus.PENDING, rows[0].reviewStatus)
        // 账户必须是招行卡（尾号 4601 的种子账户），不能落到别的钱包。
        val cmb = db.accountDao().findByAccountKey("CMB_4601")
        assertNotNull(cmb)
        assertEquals(cmb!!.id, rows[0].accountId)
    }

    @Test fun testSameNotificationTwiceIsIdempotent() = runBlocking {
        val event = cmbEvent("您尾号4601的账户扣款人民币10.01元")
        assertTrue(CmbCaptureCoordinator.record(db, event, rulesJson, event.occurredAt).inserted)
        assertFalse(
            "同一指纹重复推送不得落第二行",
            CmbCaptureCoordinator.record(db, event, rulesJson, event.occurredAt).inserted,
        )
        assertEquals(1, db.transactionDao().count())
    }

    @Test fun testUnknownCardLast4IsSkipped() = runBlocking {
        val event = cmbEvent("您尾号9999的账户扣款人民币10.01元")
        val outcome = CmbCaptureCoordinator.record(db, event, rulesJson, event.occurredAt)
        assertFalse(outcome.inserted)
        assertNotNull(outcome.skippedReason)
        assertEquals(0, db.transactionDao().count())
    }

    @Test fun testRepaymentIsNotRecordedAsExpense() = runBlocking {
        val event = cmbEvent("您尾号4601的账户扣款人民币100.00元 花呗还款")
        assertTrue("识别还款语义", event.isRepayment)
        val outcome = CmbCaptureCoordinator.record(db, event, rulesJson, event.occurredAt)
        assertFalse("还款属内部转账，缺目标账户不得记成支出", outcome.inserted)
        assertEquals(0, db.transactionDao().count())
    }

    @Test fun testSignalEarlierFillsMerchant() = runBlocking {
        // 信号先到（早 5 秒），扣款后到：第一路匹配。
        db.pendingSignalDao().insert(
            com.quietledger.app.core.database.entity.PendingSignalEntity(
                source = SignalSource.TAOBAO_NOTIF, merchantHint = "淘宝",
                packageName = PackageWhitelist.TAOBAO, capturedAt = t0 - 5_000, expiresAt = t0 + 55_000, consumed = false,
            ),
        )
        val event = cmbEvent("您尾号4601的账户扣款人民币88.00元")
        val outcome = CmbCaptureCoordinator.record(db, event, rulesJson, event.occurredAt)

        assertTrue(outcome.inserted)
        assertTrue("商户名应由信号回填", outcome.merchantFilled)
        val row = db.transactionDao().findBetween(t0 - 1000, t0 + 1000).single()
        assertEquals("淘宝", row.merchantRaw)
        assertEquals(EnrichmentState.CONTEXT_LINKED, row.enrichmentState)
    }

    @Test fun testSignalLaterBackfillsExistingRow() = runBlocking {
        // 扣款先到（无商户），信号后到：第二路反向回填。
        val event = cmbEvent("您尾号4601的账户扣款人民币20.00元")
        assertTrue(CmbCaptureCoordinator.record(db, event, rulesJson, event.occurredAt).inserted)
        assertEquals("", db.transactionDao().findBetween(t0 - 1000, t0 + 1000).single().merchantRaw)

        val backfilled = SignalBackfill.applyToExisting(db, signal(SignalSource.TAOBAO_NOTIF, "淘宝", t0 + 4_000))

        assertNotNull("±15s 内唯一裸扣款必须被回填", backfilled)
        val row = db.transactionDao().findBetween(t0 - 1000, t0 + 1000).single()
        assertEquals("淘宝", row.merchantRaw)
        assertEquals(EnrichmentState.CONTEXT_LINKED, row.enrichmentState)
    }

    @Test fun testSignalLaterOutOfWindowDoesNotBackfill() = runBlocking {
        val event = cmbEvent("您尾号4601的账户扣款人民币20.00元")
        CmbCaptureCoordinator.record(db, event, rulesJson, event.occurredAt)
        // 16 秒 > SIGNAL_WINDOW_MS(15s)：不该被回填，宁可留空交收件箱。
        assertNull(SignalBackfill.applyToExisting(db, signal(SignalSource.TAOBAO_NOTIF, "淘宝", t0 + 16_000)))
        assertEquals("", db.transactionDao().findBetween(t0 - 1000, t0 + 1000).single().merchantRaw)
    }

    @Test fun testAmbiguousSignalsDoNotBind() = runBlocking {
        val event = cmbEvent("您尾号4601的账户扣款人民币20.00元")
        CmbCaptureCoordinator.record(db, event, rulesJson, event.occurredAt)
        val a = com.quietledger.app.core.database.entity.PendingSignalEntity(
            source = SignalSource.TAOBAO_NOTIF, merchantHint = "淘宝", packageName = PackageWhitelist.TAOBAO,
            capturedAt = t0 + 1_000, expiresAt = t0 + 61_000, consumed = false,
        )
        val b = com.quietledger.app.core.database.entity.PendingSignalEntity(
            source = SignalSource.PDD_NOTIF, merchantHint = "拼多多", packageName = PackageWhitelist.PINDUODUO,
            capturedAt = t0 + 2_000, expiresAt = t0 + 62_000, consumed = false,
        )
        val idA = db.pendingSignalDao().insert(a)
        db.pendingSignalDao().insert(b)

        // 第一路：两个候选 → Ambiguous，不得绑定。
        val outcome = CmbCaptureCoordinator.record(db, cmbEvent("您尾号4601的账户扣款人民币30.00元"), rulesJson, t0 + 1_500)
        assertTrue(outcome.inserted)
        assertFalse("多候选不猜", outcome.merchantFilled)
        // 第二路同样不猜。
        assertNull(SignalBackfill.applyToExisting(db, signal(SignalSource.JD_NOTIF, "京东", t0 + 2_000)))
        assertEquals(0, db.pendingSignalDao().count().let { it - 2 }.coerceAtLeast(0))
        assertNotNull(idA)
    }
}
