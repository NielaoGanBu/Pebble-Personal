package com.quietledger.app.feature.capture

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.QuietLedgerApp
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.engine.fusion.FusionTx
import com.quietledger.app.core.engine.manual.ManualEntry
import com.quietledger.app.core.model.CaptureSource
import com.quietledger.app.core.model.TxType
import com.quietledger.app.feature.ledger.home.ManualLedger
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 手记行不得参与跨源合并。
 *
 * 缺陷形态（升级版引入）：[CrossSourceMerger] 靠 `inferSource(account)` 从**账户类型**反推来源，
 * 而「招商卡」这一账户上既可能躺着通知采集来的行，也可能躺着用户手记的行。
 * 于是「手记 ¥50 招商卡吃饭」+「微信 ¥50 支付」这种**两笔真实发生的支出**，
 * 会因为层级互补、同额、时间相近而被合并成一条——**少记一笔账**。
 *
 * 判据选择：手记行的指纹带 [ManualEntry.MANUAL_SALT]，但哈希不可反查，不能靠它识别。
 * 真正稳定可查的组合是 `classifyTier == TIER1_MEMORY && reviewStatus == USER_CONFIRMED`——
 * 它同时覆盖两种「人的判断已经落定」的行：手记行、以及用户在收件箱手工改过分类的行。
 * 这两类都**不应该**被自动合并改动。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ManualEntryMergeExclusionTest {

    private val t0 = 1_766_500_000_000L
    private lateinit var context: Context
    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .addCallback(AppDatabase.SEED_CALLBACK)
            .build()
        val rulesJson = context.assets.open(QuietLedgerApp.RULES_ASSET).bufferedReader().use { it.readText() }
        LedgerCaptureBridge.install(db)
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
            listOf("ALIPAY_BALANCE", "NEU_CAMPUS").forEach { key ->
                db.accountDao().findByAccountKey(key)?.let { db.accountDao().setEnabled(it.id, true) }
            }
        }
    }

    @After
    fun tearDown() {
        LedgerCaptureBridge.uninstall(db)
        db.close()
    }

    private suspend fun cmbId(): Long = requireNotNull(db.accountDao().findByAccountKey("CMB_4601")).id

    /** 记一笔手记到招商卡。 */
    private suspend fun manualExpense(cents: Long, at: Long, merchant: String = "朋友聚餐") {
        val draft = ManualEntry.Draft(
            amountCents = cents, type = TxType.EXPENSE, accountId = cmbId(),
            categoryId = "dining", merchant = merchant, occurredAt = at,
        )
        val r = ManualLedger.record(db, draft, at + 1_000L)
        assertTrue("手记必须成功：$r", r is ManualLedger.Result.Inserted)
    }

    /**
     * 核心回归位：手记一笔 ¥50，紧接着来一条同额微信支付（层级互补、时间相近），
     * **不许合并**——这是两笔各自真实发生的支出。
     */
    @Test
    fun testManualRowIsNotMergedByIncomingWechatPay() = runBlocking {
        manualExpense(5_000L, t0)
        assertEquals("前置：手记应写入 1 行", 1, db.transactionDao().count())

        val incoming = FusionTx(
            amountCents = 5_000L,
            occurredAt = t0 + 10_000L,   // 10 秒后，远在 ±60s 窗口内
            source = CaptureSource.WECHAT_A11Y,
            merchantRaw = "微信支付",
        )
        val merged = CrossSourceMerger.tryMergeInTx(db, incoming)

        assertNull("手记行绝不能被跨源合并吞并，否则两笔真实支出会少记一笔", merged)
        assertEquals("手记行必须原样保留", 1, db.transactionDao().count())
    }

    /**
     * 反向：**采集来的**招行行仍然可以被微信同额支付合并（规则 A 的本意不能因此失效）。
     * 这一例是防止「修过头把正常合并也关掉了」。
     */
    @Test
    fun testCapturedRowStillMergesNormally() = runBlocking {
        // 模拟招行通知采集落下的裸扣款：UNCLASSIFIED + PENDING（非人工判断）。
        db.openHelper.writableDatabase.execSQL(
            "INSERT INTO transactions (type, amount_cents, effective_amount_cents, account_id, " +
                "merchant_raw, merchant_normalized, item_title, category_id, classify_tier, is_first_seen, " +
                "review_status, enrichment_state, dedup_hash, occurred_at, created_at) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            arrayOf<Any?>(
                TxType.EXPENSE.name, 8_000L, 8_000L, cmbId(), "", "", "招商银行扣款", "uncategorized",
                "UNCLASSIFIED", 0, "PENDING", "RAW", "captured-row-hash", t0, t0,
            ),
        )
        val incoming = FusionTx(
            amountCents = 8_000L,
            occurredAt = t0 + 5_000L,
            source = CaptureSource.WECHAT_A11Y,
            merchantRaw = "瑞幸咖啡",
        )
        val merged = CrossSourceMerger.tryMergeInTx(db, incoming)

        assertTrue("采集行应当正常合并（规则 A 不能因本次修复失效）", merged != null)
        assertEquals("合并不得新增第二行", 1, db.transactionDao().count())
        val row = requireNotNull(db.transactionDao().findById(requireNotNull(merged).targetId))
        assertEquals("瑞幸咖啡", row.merchantRaw)
    }

    /** 用户手工改过分类的行（同为 TIER1_MEMORY + USER_CONFIRMED）同样不许被合并改动。 */
    @Test
    fun testUserConfirmedRowIsAlsoExcluded() = runBlocking {
        db.openHelper.writableDatabase.execSQL(
            "INSERT INTO transactions (type, amount_cents, effective_amount_cents, account_id, " +
                "merchant_raw, merchant_normalized, item_title, category_id, classify_tier, is_first_seen, " +
                "review_status, enrichment_state, dedup_hash, occurred_at, created_at) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            arrayOf<Any?>(
                TxType.EXPENSE.name, 6_000L, 6_000L, cmbId(), "已确认的店", "已确认的店", "已确认的店", "dining",
                "TIER1_MEMORY", 0, "USER_CONFIRMED", "RAW", "user-confirmed-hash", t0, t0,
            ),
        )
        val incoming = FusionTx(
            amountCents = 6_000L,
            occurredAt = t0 + 3_000L,
            source = CaptureSource.WECHAT_A11Y,
            merchantRaw = "别家店",
        )
        assertNull("人工确认过的行不该被自动合并改写", CrossSourceMerger.tryMergeInTx(db, incoming))
    }
}
