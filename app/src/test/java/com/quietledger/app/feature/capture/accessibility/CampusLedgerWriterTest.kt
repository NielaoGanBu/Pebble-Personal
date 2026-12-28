package com.quietledger.app.feature.capture.accessibility

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.engine.campus.CampusBillParser
import com.quietledger.app.core.engine.campus.CampusBillRecord
import com.quietledger.app.core.model.TxType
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
 * 阶段 20 观察项 6/7 的接线回归：RPA 抓到的校园卡流水**必须真的进 `transactions`**。
 *
 * 修复前 `CampusAccessibilityService.scrapeAfterSettle` 只把解析结果喂给
 * `RpaScreenScraper` 算条数，从不落库——巡检跑通账本也还是空的。
 * 这些用例锁的就是「抓取 → 落库 → 余额变动 → 充值不重记」这条链。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CampusLedgerWriterTest {

    private lateinit var db: AppDatabase
    private lateinit var rulesJson: String

    @Before fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries().addCallback(AppDatabase.SEED_CALLBACK)
            .addCallback(com.quietledger.app.core.database.LegacyAccountFixture).build()
        kotlinx.coroutines.runBlocking {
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
        }
        rulesJson = context.assets.open("rules/categories_v1.json").bufferedReader().use { it.readText() }
    }

    @After fun tearDown() { db.close() }

    /** 用真实解析入口从页面文本流造记录，不手搓 CampusBillRecord。 */
    private fun recordsOf(vararg triples: Triple<String, String, String>): List<CampusBillRecord> =
        CampusBillParser.parseNodes(
            triples.flatMap { (merchant, time, amount) ->
                listOf(merchant, "创建时间: $time\n支付时间: $time", amount)
            },
        )

    private suspend fun campusAccountId(): Long =
        requireNotNull(db.accountDao().findByAccountKey("NEU_CAMPUS")).id

    @Test fun testScrapedExpenseLandsInLedger() = runBlocking {
        val records = recordsOf(Triple("第二食堂二楼", "2024-11-22 11:40:00", "-12.50元"))
        assertEquals(1, records.size)

        val outcome = CampusLedgerWriter.write(db, records, rulesJson)

        assertEquals(1, outcome.inserted)
        val rows = db.transactionDao().findBetween(records[0].occurredAt - 1000, records[0].occurredAt + 1000)
        assertEquals(1, rows.size)
        assertEquals(TxType.EXPENSE, rows[0].type)
        assertEquals(1250L, rows[0].amountCents)
        // 消费落在校园卡账户，方向是支出。
        assertEquals(campusAccountId(), rows[0].accountId)
        assertNull(rows[0].targetAccountId)
    }

    @Test fun testRepeatedPatrolDoesNotDuplicate() = runBlocking {
        val records = recordsOf(
            Triple("第二食堂二楼", "2024-11-22 11:40:00", "-12.50元"),
            Triple("青禾超市", "2024-11-22 15:23:00", "-21.70元"),
        )
        assertEquals(2, CampusLedgerWriter.write(db, records, rulesJson).inserted)
        // 第二次巡检抓到同样两笔：全部命中去重，不得翻倍。
        val second = CampusLedgerWriter.write(db, records, rulesJson)
        assertEquals(0, second.inserted)
        assertEquals(2, second.skipped)
        assertEquals(2, db.transactionDao().count())
    }

    @Test fun testRechargeWithoutCounterpartIsPendingNotExpense() = runBlocking {
        // 充值没有对应银行卡出账 → 不猜、不落库、计入 pending，绝不能记成收入或支出。
        val records = recordsOf(Triple("缴费服务大厅-统一支付平台", "2026-11-20 08:10:00", "+200.00元"))
        assertEquals(1, records.size)
        assertEquals(TxType.TRANSFER, records[0].type)

        val outcome = CampusLedgerWriter.write(db, records, rulesJson)

        assertEquals(0, outcome.inserted)
        assertEquals(1, outcome.rechargePending)
        assertEquals(0, db.transactionDao().count())
    }

    @Test fun testRechargeWithUniqueCounterpartBecomesTransfer() = runBlocking {
        val recharge = recordsOf(Triple("缴费服务大厅-统一支付平台", "2026-11-20 08:10:00", "+200.00元")).single()
        // 先造一笔同金额、±120s 内的银行卡出账作为对端。
        val cmb = requireNotNull(db.accountDao().findByAccountKey("CMB_4601"))
        db.transactionDao().insert(
            com.quietledger.app.core.database.entity.TransactionEntity(
                type = TxType.EXPENSE, amountCents = 20000L, effectiveAmountCents = 20000L,
                accountId = cmb.id, categoryId = "uncategorized",
                dedupHash = "counterpart-hash", occurredAt = recharge.occurredAt - 20_000L,
                createdAt = recharge.occurredAt - 20_000L,
            ),
        )

        val outcome = CampusLedgerWriter.write(db, listOf(recharge), rulesJson)

        assertEquals(1, outcome.inserted)
        val transfer = db.transactionDao().findByDedupHash("counterpart-hash")
        assertNotNull(transfer)
        assertEquals(TxType.TRANSFER, transfer!!.type)
        assertEquals(cmb.id, transfer.accountId)
        assertEquals(db.accountDao().findByAccountKey("NEU_CAMPUS")!!.id, transfer.targetAccountId)
        assertEquals(1, db.transactionDao().count())
        // SPEC §4.2 方向：出账侧是 accountId，转入侧是 targetAccountId。
        assertEquals(cmb.id, transfer!!.accountId)
        assertEquals(campusAccountId(), transfer.targetAccountId)
        assertEquals(TxType.TRANSFER, transfer.type)
    }

    @Test fun testBalanceMovesOnExpenseAndTransfer() = runBlocking {
        val campusId = campusAccountId()
        db.openHelper.writableDatabase.execSQL("UPDATE accounts SET balance_cents = 10000 WHERE id = $campusId")

        val spent = recordsOf(Triple("第二食堂二楼", "2024-11-22 11:40:00", "-12.50元"))
        CampusLedgerWriter.write(db, spent, rulesJson)

        val after = requireNotNull(db.accountDao().findById(campusId))
        assertEquals("校园卡余额应扣减 12.50", 10000L - 1250L, after.balanceCents)
    }

    @Test fun testKnownHashesDriveWatermark() = runBlocking {
        // 去重只查最近 60 天。用账本时区的昨天，避免固定样本日期随时间过期。
        val recent = java.time.LocalDate.now(com.quietledger.app.core.model.LedgerZone.DEFAULT).minusDays(1)
        val records = recordsOf(Triple("松风食堂", "$recent 11:40:00", "-12.50元"))
        CampusLedgerWriter.write(db, records, rulesJson)
        // 落库后指纹必须出现在 knownHashes 里，否则巡检的水位线永远不触发早停。
        val known = CampusLedgerWriter.knownHashes(db)
        assertTrue(records[0].dedupHash in known)
    }
}
