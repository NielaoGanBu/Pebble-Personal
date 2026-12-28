package com.quietledger.app.core.database

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.core.backup.BackupRepository
import com.quietledger.app.core.backup.RestoreResult
import com.quietledger.app.core.database.entity.AaReceivableEntity
import com.quietledger.app.core.database.entity.BudgetConfigEntity
import com.quietledger.app.core.database.entity.MerchantMemoryEntity
import com.quietledger.app.core.database.entity.PendingSignalEntity
import com.quietledger.app.core.database.entity.RawCaptureEventEntity
import com.quietledger.app.core.database.entity.TransactionEntity
import com.quietledger.app.core.model.AaStatus
import com.quietledger.app.core.model.AccountKind
import com.quietledger.app.core.model.AccountType
import com.quietledger.app.core.model.CaptureSource
import com.quietledger.app.core.model.ClassifyTier
import com.quietledger.app.core.model.EnrichmentState
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.SignalSource
import com.quietledger.app.core.model.TxType
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * SPEC §6 八表 schema 与种子数据的契约守卫。
 *
 * 用内存库 + `allowMainThreadQueries` 避开 Robolectric 主线程调度噪声；
 * 种子由 [AppDatabase.SEED_CALLBACK] 写入，因此测试必须 `addCallback` 而不是裸建库。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AppDatabaseTest {

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .addCallback(AppDatabase.SEED_CALLBACK)
            .build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun expense(
        accountId: Long,
        amountCents: Long = 1_001L,
        dedupHash: String = "hash-a",
        occurredAt: Long = 1_700_000_000_000L,
        refundOfTxId: Long? = null,
        aaReceivableId: Long? = null,
        type: TxType = TxType.EXPENSE
    ) = TransactionEntity(
        type = type,
        amountCents = amountCents,
        effectiveAmountCents = amountCents,
        accountId = accountId,
        merchantRaw = "瑞幸咖啡",
        merchantNormalized = "瑞幸咖啡",
        categoryId = "dining",
        classifyTier = ClassifyTier.TIER2_RULE,
        reviewStatus = ReviewStatus.AUTO_CONFIRMED,
        enrichmentState = EnrichmentState.RAW,
        refundOfTxId = refundOfTxId,
        aaReceivableId = aaReceivableId,
        dedupHash = dedupHash,
        occurredAt = occurredAt,
        createdAt = occurredAt
    )

    @Test
    fun freshLedgerOnlyEnablesWechatAndOmitsRetiredAccount() = runBlocking {
        val accounts = db.accountDao().getAll()
        assertEquals(3, accounts.size)
        assertEquals(1, db.accountDao().getEnabled().size)

        val enabledKeys = db.accountDao().getEnabled().map { it.accountKey }.toSet()
        assertEquals(setOf("WECHAT_BALANCE"), enabledKeys)

        assertNull(db.accountDao().findByAccountKey("CMB_4601"))

        val alipay = db.accountDao().findByAccountKey("ALIPAY_BALANCE")
        assertNotNull(alipay)
        assertTrue(!alipay!!.isEnabled)

        assertNull(db.accountDao().findByAccountKey("NEU_CAMPUS"))
        assertTrue(accounts.none { it.type == AccountType.CAMPUS_CARD })

        val huabei = db.accountDao().findByTypeAndKey(AccountType.ALIPAY_HUABEI, "ALIPAY_HUABEI")
        assertNotNull(huabei)
        assertEquals(AccountKind.LIABILITY, huabei!!.kind)
        assertTrue(!huabei.isEnabled)

        // 四张内置分类 + uncategorized 兜底，且 JSON 与代码种子一致
        val categories = db.accountDao().getCategories()
        assertEquals(10, categories.size)
        assertEquals(10, categories.count { it.isBuiltIn })
        assertNotNull(categories.firstOrNull { it.id == SeedData.CATEGORY_UNCATEGORIZED })
    }

    @Test fun unusedLegacySeedIsHiddenOnlyInWalletLists() = runBlocking {
        LegacyAccountFixture.onCreate(db.openHelper.writableDatabase)
        val accounts = db.accountDao()
        val legacy = accounts.findByAccountKey("NEU_CAMPUS")!!
        val current = accounts.getAll().filterNot { it.type == AccountType.CAMPUS_CARD }
        assertEquals(4, accounts.count())
        assertEquals(current, accounts.visibleAccounts())
        assertEquals(current, accounts.observeVisibleAccounts().first())

        accounts.setEnabled(legacy.id, true)
        assertEquals(accounts.getAll(), accounts.visibleAccounts())
        accounts.setEnabled(legacy.id, false)
        accounts.updateBalance(legacy.id, 0L, 0L)
        assertEquals(accounts.getAll(), accounts.visibleAccounts())
    }

    @Test fun oldTransferAloneKeepsAnInactiveUncalibratedAccountVisibleAfterRestore() = runBlocking {
        verifyHistoricalTransfer(balanceApplied = false)
    }

    @Test fun oldTransferWithAnAppliedBalanceRecalculatesBothSidesOnlyOnce() = runBlocking {
        verifyHistoricalTransfer(balanceApplied = true)
    }

    private suspend fun verifyHistoricalTransfer(balanceApplied: Boolean) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val original = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries().addCallback(AppDatabase.SEED_CALLBACK)
            .addCallback(LegacyAccountFixture).build()
        val archive = try {
            val accounts = original.accountDao()
            val legacy = accounts.findByAccountKey("NEU_CAMPUS")!!
            val wallet = accounts.findByAccountKey("WECHAT_BALANCE")!!
            val transfer = expense(wallet.id, type = TxType.TRANSFER).copy(
                targetAccountId = legacy.id, effectiveAmountCents = 0L, categoryId = "social_transfer",
                balanceApplied = balanceApplied)
            original.transactionDao().insert(transfer)
            BackupRepository(original, context.contentResolver).exportText(1_700_000_001_000L)
        } finally {
            original.close()
        }
        val repo = BackupRepository(db, context.contentResolver)
        assertNull(db.accountDao().findByAccountKey("NEU_CAMPUS"))
        assertTrue(repo.restoreText(archive) is RestoreResult.Restored)
        val legacy = db.accountDao().visibleAccounts().single { it.type == AccountType.CAMPUS_CARD }
        assertTrue(!legacy.isEnabled)
        assertEquals(if (balanceApplied) 1_001L else null, legacy.balanceCents)
        assertEquals(if (balanceApplied) -1_001L else null, db.accountDao().findByAccountKey("WECHAT_BALANCE")!!.balanceCents)
        assertEquals(legacy.id, db.transactionDao().findBetween(0, Long.MAX_VALUE).single().targetAccountId)
        val restored = repo.exportText(1_700_000_001_000L)
        if (!balanceApplied) assertEquals(archive, restored)
        assertTrue(repo.restoreText(restored) is RestoreResult.Restored)
        assertEquals(restored, repo.exportText(1_700_000_001_000L))
    }

    @Test fun historicalExpenseAlsoKeepsTheRetiredWalletAccessible() = runBlocking {
        LegacyAccountFixture.onCreate(db.openHelper.writableDatabase)
        val accounts = db.accountDao()
        val legacy = accounts.findByAccountKey("NEU_CAMPUS")!!
        db.transactionDao().insert(expense(legacy.id).copy(orderId = "ECARD:example", balanceApplied = false))
        assertEquals(accounts.getAll(), accounts.observeVisibleAccounts().first())
    }

    @Test
    fun testEightTablesAreWritable() = runBlocking {
        val accountId = db.accountDao().findByAccountKey("WECHAT_BALANCE")!!.id
        val txId = db.transactionDao().insert(expense(accountId = accountId))
        assertEquals(1L, txId)

        assertEquals(1, db.pendingSignalDao().insert(
            PendingSignalEntity(
                source = SignalSource.PDD_NOTIF,
                merchantHint = "拼多多",
                packageName = "com.xunmeng.pinduoduo",
                capturedAt = 1_700_000_000_000L,
                expiresAt = 1_700_000_060_000L
            )
        ).toInt())

        assertEquals(1, db.rawCaptureEventDao().insert(
            RawCaptureEventEntity(
                eventKind = "TRANSACTION",
                source = CaptureSource.CMB_APP_NOTIF,
                packageName = "cmb.pb",
                rawTextSanitized = "您尾号4601的账户扣款人民币10.01元",
                parsedAmountCents = 1_001L,
                linkedTransactionId = txId,
                capturedAt = 1_700_000_000_000L
            )
        ).toInt())

        db.ledgerExtrasDao().upsertMerchantMemory(
            MerchantMemoryEntity(
                merchantNormalized = "瑞幸咖啡", categoryId = "dining",
                hitCount = 2, lastUsedAt = 1_700_000_000_000L
            )
        )
        assertEquals("dining", db.ledgerExtrasDao().findMerchantMemory("瑞幸咖啡")!!.categoryId)

        db.ledgerExtrasDao().insertAaReceivable(
            AaReceivableEntity(
                originTxId = txId, totalPaidCents = 12_000L, selfShareCents = 4_000L,
                remainingCents = 8_000L, note = "火锅 AA", status = AaStatus.OPEN,
                createdAt = 1_700_000_000_000L
            )
        )
        db.ledgerExtrasDao().upsertBudgetConfig(
            BudgetConfigEntity(
                monthKey = "2026-11", monthlyLimitCents = 300_000L,
                fixedReserveCents = 50_000L, updatedAt = 1_700_000_000_000L
            )
        )
        db.ledgerExtrasDao().upsertBudgetConfig(
            BudgetConfigEntity(
                monthKey = "2026-10", monthlyLimitCents = 280_000L,
                fixedReserveCents = 40_000L, updatedAt = 1_690_000_000_000L
            )
        )

        assertEquals("2026-11", db.ledgerExtrasDao().findBudgetConfig("2026-11")!!.monthKey)
        // 缺月沿用：查询键取 2026-11，最近的历史配置必须是 2026-10（严格小于，不取当月）
        assertEquals(
            "2026-10",
            db.ledgerExtrasDao().findLatestBudgetBefore("2026-11")!!.monthKey
        )
        assertNull(db.ledgerExtrasDao().findBudgetConfig("2026-12"))
        assertEquals(1, db.transactionDao().findByReviewStatus(ReviewStatus.AUTO_CONFIRMED).size)
        assertEquals(1, db.transactionDao().findByAmountWithin(1_001L, 1_699_999_000_000L, 1_700_001_000_000L).size)
        assertEquals(10, db.accountDao().countCategories())
    }

    @Test
    fun testDuplicateAccountTypeAndKeyRejected() = runBlocking {
        val existing = db.accountDao().findByAccountKey("WECHAT_BALANCE")!!
        val duplicate = existing.copy(id = 0L, name = "另一个微信零钱")
        assertThrows(Exception::class.java) {
            runBlocking { db.accountDao().upsertAccount(duplicate) }
        }
        // 唯一键是 (type, account_key)，同 key 不同 type 才能共存
        assertEquals(SeedData.accounts().size, db.accountDao().count())
    }

    @Test
    fun testDuplicateDedupHashRejected() = runBlocking {
        val accountId = db.accountDao().findByAccountKey("ALIPAY_BALANCE")!!.id
        db.transactionDao().insert(expense(accountId = accountId, dedupHash = "same-hash"))
        assertThrows(Exception::class.java) {
            runBlocking {
                db.transactionDao().insert(expense(accountId = accountId, dedupHash = "same-hash"))
            }
        }
        assertEquals(1, db.transactionDao().count())
    }

    @Test
    fun testRefundForeignKeyRestrictsDeletingOrigin() = runBlocking {
        val accountId = db.accountDao().findByAccountKey("WECHAT_BALANCE")!!.id
        val originId = db.transactionDao().insert(expense(accountId = accountId, dedupHash = "origin"))
        db.transactionDao().insert(
            expense(
                accountId = accountId,
                amountCents = 500L,
                dedupHash = "refund",
                refundOfTxId = originId,
                type = TxType.INCOME
            )
        )
        // RESTRICT：有退款行引用时删除原支出必须被 SQLite 拒绝
        assertThrows(Exception::class.java) {
            runBlocking { db.transactionDao().deleteById(originId) }
        }
        assertNotNull(db.transactionDao().findById(originId))
        assertEquals(2, db.transactionDao().count())
    }

    @Test
    fun testExpiredSignalsArePurgedPhysically() = runBlocking {
        val dao = db.pendingSignalDao()
        dao.insert(
            PendingSignalEntity(
                source = SignalSource.TAOBAO_NOTIF, merchantHint = "淘宝",
                packageName = "com.taobao.taobao", capturedAt = 1_000L, expiresAt = 2_000L
            )
        )
        dao.insert(
            PendingSignalEntity(
                source = SignalSource.JD_NOTIF, merchantHint = "京东",
                packageName = "com.jingdong.app.mall", capturedAt = 3_000L, expiresAt = 9_000L
            )
        )
        assertEquals(2, dao.count())
        assertEquals(1, dao.purgeExpired(nowMillis = 5_000L))
        assertEquals(1, dao.count())
    }
}
