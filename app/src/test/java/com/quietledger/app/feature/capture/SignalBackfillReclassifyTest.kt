package com.quietledger.app.feature.capture

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.entity.PendingSignalEntity
import com.quietledger.app.core.database.entity.TransactionEntity
import com.quietledger.app.core.engine.classify.Classifier
import com.quietledger.app.core.model.ClassifyTier
import com.quietledger.app.core.model.PendingSignal
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.SignalSource
import com.quietledger.app.core.model.TxType
import com.quietledger.app.core.engine.notify.PackageWhitelist
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 信号补全商户之后的**分类重跑**回归。
 *
 * 修之前只补 `merchant_raw` 不重跑分类：扣款到达时商户为空，分类器只能给 `uncategorized`，
 * 补成「淘宝」之后分类仍是「待分类」，用户看到「淘宝 · 待分类」——等于白补。
 * 这些用例锁的是「补商户名 → 分类跟着变 → 但绝不覆盖用户手动改过的分类」。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SignalBackfillReclassifyTest {

    private val at = 1_766_200_000_000L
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
            db.accountDao().findByAccountKey("ALIPAY_BALANCE")?.let { db.accountDao().setEnabled(it.id, true) }
        }
    }

    @After fun tearDown() { db.close() }

    /** 造一笔「商户名为空、分类待定」的裸扣款（模拟招行通知刚进来时的状态）。 */
    private suspend fun bareDebit(status: ReviewStatus = ReviewStatus.PENDING, category: String = Classifier.UNCATEGORIZED): Long {
        val cmb = requireNotNull(db.accountDao().findByAccountKey("CMB_4601"))
        return db.transactionDao().insert(
            TransactionEntity(
                type = TxType.EXPENSE, amountCents = 5000L, effectiveAmountCents = 5000L,
                accountId = cmb.id, merchantRaw = "", categoryId = category,
                reviewStatus = status, dedupHash = "bare-$status", occurredAt = at, createdAt = at,
            ),
        )
    }

    private fun signal(hint: String, source: SignalSource = SignalSource.TAOBAO_NOTIF) = PendingSignal(
        id = 1L, source = source, merchantHint = hint, packageName = PackageWhitelist.TAOBAO,
        capturedAt = at, expiresAt = at + 60_000L, consumed = false,
    )

    @Test fun testBackfillReclassifiesWithNewMerchant() = runBlocking {
        val txId = bareDebit()
        // 先确认起点：无商户 → 未分类。
        assertEquals(Classifier.UNCATEGORIZED, db.transactionDao().findById(txId)!!.categoryId)

        val hit = SignalBackfill.applyToExisting(db, signal("淘宝"), rulesJson)

        assertNotNull("±15s 内唯一裸扣款必须被回填", hit)
        val row = db.transactionDao().findById(txId)!!
        assertEquals("淘宝", row.merchantRaw)
        // 关键：分类必须跟着商户名重算，规则 JSON 里「淘宝」命中 shopping。
        assertEquals("补完商户名必须重跑分类，否则用户看到的还是「淘宝 · 待分类」",
            "shopping", row.categoryId)
        assertEquals(ClassifyTier.TIER2_RULE, row.classifyTier)
    }

    @Test fun testBackfillDoesNotOverrideUserConfirmedCategory() = runBlocking {
        // 用户已手动确认过分类：补全不许推翻人工判断。
        val txId = bareDebit(status = ReviewStatus.USER_CONFIRMED, category = "dining")

        assertNotNull(SignalBackfill.applyToExisting(db, signal("淘宝"), rulesJson))

        val row = db.transactionDao().findById(txId)!!
        assertEquals("淘宝", row.merchantRaw)                       // 商户名照补
        assertEquals("人工分类必须保留", "dining", row.categoryId)     // 分类不动
        assertEquals(ReviewStatus.USER_CONFIRMED, row.reviewStatus)  // 状态不被改回 PENDING
    }

    @Test fun testBackfillWithoutRulesOnlyFillsMerchant() = runBlocking {
        // 规则不可用时只补商户名、分类保持原样——宁可留待分类，也不猜。
        val txId = bareDebit()

        assertNotNull(SignalBackfill.applyToExisting(db, signal("淘宝"), rulesJson = ""))

        val row = db.transactionDao().findById(txId)!!
        assertEquals("淘宝", row.merchantRaw)
        assertEquals(Classifier.UNCATEGORIZED, row.categoryId)
    }

    @Test fun testNoBackfillOutsideWindow() = runBlocking {
        val txId = bareDebit()
        // 16 秒 > SIGNAL_WINDOW_MS(15s)：不该回填，也就没有分类重跑。
        // 注意：窗口比的是 `signal.capturedAt` 与 `tx.occurredAt` 的绝对差，
        // 所以要把信号时刻推到窗口外，而不是把交易时刻推出去。
        val late = signal("淘宝").copy(capturedAt = at + 16_000L, expiresAt = at + 76_000L)
        assertNull(SignalBackfill.applyToExisting(db, late, rulesJson))
        val row = db.transactionDao().findById(txId)!!
        assertEquals("", row.merchantRaw)
        assertEquals(Classifier.UNCATEGORIZED, row.categoryId)
    }

    @Test fun testAmbiguousSignalsDoNotBackfillOrReclassify() = runBlocking {
        val txId = bareDebit()
        // 两个候选 → Ambiguous，绝不猜，也就绝不动分类。
        db.transactionDao().insert(
            TransactionEntity(
                type = TxType.EXPENSE, amountCents = 5000L, effectiveAmountCents = 5000L,
                accountId = requireNotNull(db.accountDao().findByAccountKey("CMB_4601")).id,
                merchantRaw = "", categoryId = Classifier.UNCATEGORIZED,
                dedupHash = "second-bare", occurredAt = at + 2_000L, createdAt = at + 2_000L,
            ),
        )
        val ambiguous = PendingSignal(
            id = 2L, source = SignalSource.PDD_NOTIF, merchantHint = "拼多多",
            packageName = PackageWhitelist.PINDUODUO, capturedAt = at, expiresAt = at + 60_000L,
        )
        assertNull("多候选不得绑定", SignalBackfill.applyToExisting(db, ambiguous, rulesJson))
        assertEquals("", db.transactionDao().findById(txId)!!.merchantRaw)
    }

    @Test fun testSignalDaoInsertThenBackfillClearsConsumed() = runBlocking {
        // 端到端：信号入库 → 回填 → 信号被消费（consumed=1），后续不再重复消费。
        val txId = bareDebit()
        val signalId = db.pendingSignalDao().insert(
            PendingSignalEntity(
                source = SignalSource.TAOBAO_NOTIF, merchantHint = "淘宝",
                packageName = PackageWhitelist.TAOBAO, capturedAt = at, expiresAt = at + 60_000L,
            ),
        )
        val domain = signal("淘宝").copy(id = signalId)

        assertNotNull(SignalBackfill.applyToExisting(db, domain, rulesJson))
        // 再查一次：该信号已不可匹配。
        val matchable = db.pendingSignalDao().findMatchable(at - 15_000L, at + 15_000L, at)
        assertEquals("回填后信号必须被消费", 0, matchable.size)
        assertEquals("shopping", db.transactionDao().findById(txId)!!.categoryId)
    }
}
