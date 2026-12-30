package com.quietledger.app.feature.ledger.home

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.entity.TransactionEntity
import com.quietledger.app.core.engine.manual.ManualEntry
import com.quietledger.app.core.model.ClassifyTier
import com.quietledger.app.core.model.DedupHash
import com.quietledger.app.core.model.EnrichmentState
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.TxType
import com.quietledger.app.feature.ledger.ledger.TxRemovalLedger
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 手动记账的落库回归。
 *
 * **断言全部落在数据库行上**，而不是「函数返回了对象」——这是本项目阶段 20 复查留下的硬教训：
 * 有五个组件单测全绿却在产品里零调用点。所以这里每一例都去查 `transactions` 的行数/字段，
 * 以及 `accounts.balance_cents` 的真实变化。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ManualLedgerTest {

    private lateinit var db: AppDatabase
    private val now = 1_800_000_000_000L

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        // 必须显式挂 `SEED_CALLBACK`：基础种子在 onCreate 里写入；本测试额外补齐一张测试银行卡并开启默认关闭账户。
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .addCallback(AppDatabase.SEED_CALLBACK)
            .build()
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
            listOf("ALIPAY_BALANCE", "NEU_CAMPUS", "ALIPAY_HUABEI").forEach { key ->
                db.accountDao().findByAccountKey(key)?.let { db.accountDao().setEnabled(it.id, true) }
            }
            // 种子账户的 balance 为 null（未校准）：按 SQL 语义 null 不参与加减，
            // 要验证扣减必须先给一个真实余额。
            db.openHelper.writableDatabase.execSQL(
                "UPDATE accounts SET balance_cents = 100000 WHERE account_key = 'CMB_4601'",
            )
        }
    }

    @After
    fun tearDown() = db.close()

    private suspend fun accountId(key: String = "CMB_4601"): Long =
        requireNotNull(db.accountDao().findByAccountKey(key)).id

    private suspend fun balanceOf(key: String = "CMB_4601"): Long? =
        db.accountDao().findByAccountKey(key)?.balanceCents

    private suspend fun draft(
        cents: Long = 999L,
        type: TxType = TxType.EXPENSE,
        merchant: String = "二食堂",
        occurredAt: Long = now - 1_000L,
        categoryId: String = "dining",
    ) = ManualEntry.Draft(cents, type, accountId(), categoryId, merchant, occurredAt)

    @Test fun deleteAfterFirstCalibrationDoesNotReverseAnUnappliedManualEntry() = runBlocking {
        val wallet = accountId("WECHAT_BALANCE")
        val entry = draft(cents = 1_000L).copy(accountId = wallet)
        val id = (ManualLedger.record(db, entry, now) as ManualLedger.Result.Inserted).txId
        val stored = db.transactionDao().findById(id)!!
        db.accountDao().updateBalance(wallet, 10_000L, now + 1)
        TxRemovalLedger.remove(db, id, now + 2)
        assertEquals(10_000L, balanceOf("WECHAT_BALANCE"))
        assertEquals(false, stored.balanceApplied)
    }

    @Test fun startupHealingPreservesConfirmedPurchaseAndStillHealsLegacyFundMovement() = runBlocking {
        val entry = draft(cents = 1_000L, merchant = "现金宝文具店")
        val id = (ManualLedger.record(db, entry, now) as ManualLedger.Result.Inserted).txId
        val stored = db.transactionDao().findById(id)!!
        val fundId = db.transactionDao().insert(stored.copy(
            id = 0L, merchantRaw = "朝朝宝快赎", reviewStatus = ReviewStatus.AUTO_CONFIRMED,
            dedupHash = "legacy-fund", balanceApplied = false,
        ))
        assertEquals(1, db.transactionDao().healMoneyFundRows())
        assertEquals(stored, db.transactionDao().findById(id))
        assertEquals(ReviewStatus.IGNORED, db.transactionDao().findById(fundId)!!.reviewStatus)
        TxRemovalLedger.remove(db, id)
        assertEquals(100_000L, balanceOf())
    }

    // ---- 核心：真的多了一行，且字段逐项对得上 ----

    @Test
    fun testInsertWritesExactlyOneRowWithExpectedFields() = runBlocking {
        val before = db.transactionDao().count()
        val result = ManualLedger.record(db, draft(cents = 999L, merchant = "二食堂"), now)
        assertTrue("必须返回 Inserted", result is ManualLedger.Result.Inserted)

        assertEquals("必须恰好新增 1 行", before + 1, db.transactionDao().count())
        val row = requireNotNull(db.transactionDao().findById((result as ManualLedger.Result.Inserted).txId))
        assertEquals(999L, row.amountCents)
        assertEquals(999L, row.effectiveAmountCents)
        assertEquals(TxType.EXPENSE, row.type)
        assertEquals("二食堂", row.merchantRaw)
        assertEquals("dining", row.categoryId)
        // 用户亲手记的账：直接已确认，不进收件箱。
        assertEquals(ReviewStatus.USER_CONFIRMED, row.reviewStatus)
        assertEquals(ClassifyTier.TIER1_MEMORY, row.classifyTier)
        assertEquals(EnrichmentState.RAW, row.enrichmentState)
    }

    // ---- 余额：走同一条原子扣减 ----

    @Test
    fun testExpenseDeductsBalanceExactly() = runBlocking {
        val before = requireNotNull(balanceOf())
        ManualLedger.record(db, draft(cents = 999L), now)
        assertEquals("支出必须精确扣 999 分", before - 999L, balanceOf())
    }

    @Test
    fun testIncomeAddsBalanceExactly() = runBlocking {
        val before = requireNotNull(balanceOf())
        ManualLedger.record(db, draft(cents = 2500L, type = TxType.INCOME), now)
        assertEquals("收入必须精确加 2500 分", before + 2500L, balanceOf())
    }

    /** 有符号真实余额：0 余额下记一笔 5000 分支出，应记为 -5000 分以保证删除可逆。 */
    @Test
    fun testBalanceNeverGoesNegative() = runBlocking {
        db.openHelper.writableDatabase.execSQL(
            "UPDATE accounts SET balance_cents = 0 WHERE account_key = 'CMB_4601'",
        )
        ManualLedger.record(db, draft(cents = 5000L), now)
        assertEquals(-5000L, balanceOf())
    }

    /** `balance_cents IS NULL`（未校准）不参与加减：记流水但不动余额，不能把 null 当 0。 */
    @Test
    fun testNullBalanceIsNotTreatedAsZero() = runBlocking {
        db.openHelper.writableDatabase.execSQL(
            "UPDATE accounts SET balance_cents = NULL WHERE account_key = 'CMB_4601'",
        )
        val result = ManualLedger.record(db, draft(cents = 999L), now)
        assertTrue(result is ManualLedger.Result.Inserted)
        assertEquals("null 余额必须保持 null", null, balanceOf())
    }

    // ---- 幂等：同账户同方向，按分钟、金额和说明去重 ----

    @Test
    fun testSameMomentSameAmountIsDuplicated() = runBlocking {
        val d = draft(cents = 888L, merchant = "便利店", occurredAt = now - 5_000L)
        assertTrue(ManualLedger.record(db, d, now) is ManualLedger.Result.Inserted)
        val second = ManualLedger.record(db, d, now)
        assertTrue("同一指纹必须判为重复", second is ManualLedger.Result.Duplicated)
        assertEquals("重复时不能多写行", 1, db.transactionDao().count())
        assertEquals("重复时不能再扣余额", 100_000L - 888L, balanceOf())
    }

    @Test
    fun testSameMinuteAllowsDifferentAccountsAndDirectionsWithOrWithoutTitle() = runBlocking {
        val otherId = accountId("ALIPAY_BALANCE")
        db.accountDao().setBalanceValue(otherId, 10_000L, now)
        for (title in listOf("便利店", "")) {
            val expense = draft(merchant = title, occurredAt = now - 60_000L)
            for (d in listOf(expense, expense.copy(accountId = otherId), expense.copy(type = TxType.INCOME))) {
                val inserted = ManualLedger.record(db, d, now) as ManualLedger.Result.Inserted
                val retry = d.copy(merchant = " $title ", occurredAt = now - 1L)
                assertEquals(ManualLedger.Result.Duplicated(inserted.txId), ManualLedger.record(db, retry, now))
            }
        }
        assertEquals(6, db.transactionDao().count())
        assertEquals(100_000L, balanceOf())
        assertEquals(10_000L - 2 * 999L, balanceOf("ALIPAY_BALANCE"))
    }

    @Test
    fun testLegacyHashOnlyBlocksSameAccountDirectionAndTitle() = runBlocking {
        val d = draft(merchant = "甲店", occurredAt = now - 50_000L)
        val legacyId = db.transactionDao().insert(
            TransactionEntity(
                type = d.type, accountId = d.accountId, categoryId = d.categoryId,
                amountCents = d.amountCents, effectiveAmountCents = d.amountCents,
                merchantRaw = d.merchant, merchantNormalized = d.merchant, itemTitle = d.merchant,
                reviewStatus = ReviewStatus.USER_CONFIRMED, classifyTier = ClassifyTier.TIER1_MEMORY,
                dedupHash = DedupHash.txHash(d.occurredAt, d.amountCents, "甲店#manual"),
                occurredAt = d.occurredAt, createdAt = now,
            ),
        )
        val retry = d.copy(merchant = " 甲店 ", occurredAt = now - 1L)
        assertEquals(ManualLedger.Result.Duplicated(legacyId), ManualLedger.record(db, retry, now))
        assertEquals(100_000L, balanceOf())
        val otherAccount = d.copy(accountId = accountId("ALIPAY_BALANCE"))
        assertTrue(ManualLedger.record(db, otherAccount, now) is ManualLedger.Result.Inserted)
        assertTrue(ManualLedger.record(db, d.copy(type = TxType.INCOME), now) is ManualLedger.Result.Inserted)
        assertTrue(ManualLedger.record(db, d.copy(merchant = "乙店"), now) is ManualLedger.Result.Inserted)
        assertEquals(ManualLedger.Result.Duplicated(legacyId), ManualLedger.record(db, d, now))
        assertEquals(4, db.transactionDao().count())
        assertEquals(100_000L, balanceOf())
    }

    /** 同一金额、不同时刻：**必须**都能记上（这是「补两笔同样的饭钱」的真实用法）。 */
    @Test
    fun testSameAmountDifferentMomentBothAccepted() = runBlocking {
        ManualLedger.record(db, draft(cents = 800L, merchant = "食堂", occurredAt = now - 60_000L), now)
        ManualLedger.record(db, draft(cents = 800L, merchant = "食堂", occurredAt = now - 120_000L), now)
        assertEquals("不同时刻应各记一行", 2, db.transactionDao().count())
        assertEquals(100_000L - 1_600L, balanceOf())
    }

    /** 同一时刻、同一金额、不同商户：也要能记上（盐不能吃掉标题，见 ManualEntryTest）。 */
    @Test
    fun testSameMomentDifferentMerchantBothAccepted() = runBlocking {
        val at = now - 30_000L
        ManualLedger.record(db, draft(cents = 500L, merchant = "A店", occurredAt = at), now)
        ManualLedger.record(db, draft(cents = 500L, merchant = "B店", occurredAt = at), now)
        assertEquals(2, db.transactionDao().count())
    }

    /** 手记指纹与自动采集指纹不同：模拟采集先写了一行同参数的账，手记仍应成功。 */
    @Test
    fun testManualDoesNotCollideWithAutoCaptureHash() = runBlocking {
        val at = now - 10_000L
        val autoHash = com.quietledger.app.core.model.DedupHash.txHash(at, 700L, "食堂")
        db.openHelper.writableDatabase.execSQL(
            "INSERT INTO transactions (type, amount_cents, effective_amount_cents, account_id, " +
                "merchant_raw, merchant_normalized, item_title, category_id, classify_tier, is_first_seen, " +
                "review_status, enrichment_state, dedup_hash, occurred_at, created_at) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            arrayOf<Any?>(
                TxType.EXPENSE.name, 700L, 700L, accountId(), "食堂", "食堂", "食堂", "dining",
                ClassifyTier.UNCLASSIFIED.name, 0, ReviewStatus.PENDING.name, EnrichmentState.RAW.name,
                autoHash, at, at,
            ),
        )
        val result = ManualLedger.record(db, draft(cents = 700L, merchant = "食堂", occurredAt = at), now)
        assertTrue("手记不该被自动采集的指纹拦掉", result is ManualLedger.Result.Inserted)
        assertEquals(2, db.transactionDao().count())
    }

    // ---- 拒绝路径不写任何东西 ----

    @Test
    fun testRejectedWritesNothing() = runBlocking {
        val before = db.transactionDao().count()
        val result = ManualLedger.record(db, draft(cents = 0L), now)
        assertTrue(result is ManualLedger.Result.Rejected)
        assertEquals("被拒时不能写行", before, db.transactionDao().count())
        assertEquals("被拒时不能动余额", 100_000L, balanceOf())
    }

    /** 停用账户不能记账：宁可拒绝，也不把支付塞进一个用户已经关掉的钱包。 */
    @Test
    fun testDisabledAccountRejected() = runBlocking {
        db.openHelper.writableDatabase.execSQL(
            "UPDATE accounts SET is_enabled = 0 WHERE account_key = 'CMB_4601'",
        )
        val result = ManualLedger.record(db, draft(), now)
        assertTrue(result is ManualLedger.Result.Rejected)
        assertEquals(
            ManualEntry.Rejection.ACCOUNT_MISSING,
            (result as ManualLedger.Result.Rejected).reason,
        )
    }

    /** 不存在的账户同样拒绝，不抛异常。 */
    @Test
    fun testMissingAccountRejected() = runBlocking {
        val d = ManualEntry.Draft(500L, TxType.EXPENSE, 999_999L, "dining", "x", now - 1_000L)
        val result = ManualLedger.record(db, d, now)
        assertEquals(ManualEntry.Rejection.ACCOUNT_MISSING, (result as ManualLedger.Result.Rejected).reason)
    }

    /** 手记行必须能被首页「今日流水」查到（时间落在今天）。 */
    @Test
    fun testRowVisibleInTodayWindow() = runBlocking {
        ManualLedger.record(db, draft(cents = 1_200L, occurredAt = now - 1_000L), now)
        val rows = db.transactionDao().findBetween(now - 86_400_000L, now + 86_400_000L)
        assertEquals(1, rows.size)
        assertEquals(1_200L, rows.first().amountCents)
    }

    /** 去重指纹真的落了库且非空——空指纹会让唯一索引形同虚设。 */
    @Test
    fun testDedupHashPersistedAndNonBlank() = runBlocking {
        val result = ManualLedger.record(db, draft(cents = 333L), now) as ManualLedger.Result.Inserted
        val row = requireNotNull(db.transactionDao().findById(result.txId))
        assertTrue(row.dedupHash.isNotBlank())
        assertEquals(64, row.dedupHash.length)
        assertNotEquals(
            "手记指纹必须带盐，不能等于自动采集拼法",
            com.quietledger.app.core.model.DedupHash.txHash(row.occurredAt, row.amountCents, row.merchantRaw),
            row.dedupHash,
        )
        assertNotNull(db.transactionDao().findByDedupHash(row.dedupHash))
    }
}
