package com.quietledger.app.feature.capture

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.QuietLedgerApp
import com.quietledger.app.core.backup.CsvBillImporter
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.engine.cmb.CmbBillPageParser
import com.quietledger.app.feature.capture.accessibility.CmbBillWriter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class IngestFailuresTest {
    private lateinit var db: AppDatabase
    private lateinit var context: Context
    private lateinit var rules: String
    private val now = 1_800_000_000_000L

    @Before fun setup() {
        context = ApplicationProvider.getApplicationContext()
        IngestFailures.attach(context)
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries().addCallback(AppDatabase.SEED_CALLBACK).build()
        rules = context.assets.open(QuietLedgerApp.RULES_ASSET).bufferedReader().use { it.readText() }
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
        }
        db.openHelper.writableDatabase.execSQL("UPDATE accounts SET balance_cents = 100000 WHERE account_key = 'CMB_4601'")
    }

    @After fun cleanup() {
        db.close()
        IngestFailures.history.value.forEach { IngestFailures.dismiss(it.id) }
    }

    private suspend fun balance() = db.accountDao().findByAccountKey("CMB_4601")!!.balanceCents

    @Test fun csvFailureIsSeparateFromDuplicatesAndRetryIsIdempotent() = runBlocking {
        val sql = db.openHelper.writableDatabase
        sql.execSQL("""CREATE TRIGGER reject_one BEFORE INSERT ON transactions WHEN NEW.amount_cents = 230
            BEGIN SELECT RAISE(ABORT, 'sensitive detail'); END""")
        val csv = """
            ${CsvBillImporter.EXPECTED_HEADER}
            2026-12-13 11:10,支出,1.20,招商银行,早餐,餐饮,
            2026-12-13 11:30,支出,2.30,招商银行,饮料,餐饮,
            2026-12-13 11:50,支出,3.40,招商银行,点心,餐饮,
        """.trimIndent()
        val out = CsvBillImporter.import(db, csv, updateBalance = true, rulesJson = rules)
        assertEquals(2, out.insertedCount)
        assertEquals(1, out.failedCount)
        assertEquals(0, out.skippedDuplicateCount)
        assertEquals(99540L, balance())
        assertEquals(2, db.transactionDao().count())
        IngestFailures.attach(context)
        val failure = IngestFailures.history.value.single()
        assertEquals(230L, failure.cents)
        assertFalse(failure.reason.contains("sensitive"))
        sql.execSQL("DROP TRIGGER reject_one")
        val retry = CsvBillImporter.import(db, csv, updateBalance = true, rulesJson = rules)
        assertEquals(1, retry.insertedCount)
        assertEquals(2, retry.skippedDuplicateCount)
        assertEquals(0, retry.failedCount)
        assertEquals(99310L, balance())
        IngestFailures.dismiss(failure.id)
        IngestFailures.attach(context)
        assertTrue(IngestFailures.history.value.isEmpty())
        assertEquals(3, db.transactionDao().count())
    }

    @Test fun failingAfterWalletUpdateRollsBackOnlyThatRow() = runBlocking {
        db.openHelper.writableDatabase.execSQL("""CREATE TRIGGER fail_trace BEFORE INSERT ON raw_capture_events
            WHEN NEW.parsed_amount_cents = 230 BEGIN SELECT RAISE(ABORT, 'trace failure'); END""")
        val rows = listOf(120L, 230L, 340L).mapIndexed { i, amount ->
            CmbBillPageParser.Row("餐厅$i", amount, false, now + i * 300000L, "test-$i")
        }
        val out = CmbBillWriter.write(db, rows, rules, now)
        assertEquals(1, out.failed)
        assertEquals(2, out.inserted)
        assertEquals(0, out.skipped)
        assertEquals(setOf("test-0", "test-2"), out.newHashes)
        assertEquals(99540L, balance())
        assertNull(db.transactionDao().findByDedupHash("test-1"))
        assertEquals(2, db.rawCaptureEventDao().count())
        assertEquals("招商银行", IngestFailures.history.value.single().source)
    }

    @Test fun merchantMemoryFailureDoesNotReportRolledBackRowsAsSuccessful() = runBlocking {
        db.openHelper.writableDatabase.execSQL("""CREATE TRIGGER fail_memory BEFORE INSERT ON merchant_memory
            WHEN NEW.merchant_normalized = '饮料店' BEGIN SELECT RAISE(ABORT, 'memory failure'); END""")
        val rows = listOf("早餐店", "饮料店", "面包店").mapIndexed { i, merchant ->
            CmbBillPageParser.Row(merchant, 100L + i, false, now + i * 300000L, "memory-$i")
        }
        val out = CmbBillWriter.write(db, rows, rules, now)
        assertEquals(1, out.failed)
        assertEquals(2, out.inserted)
        assertEquals(setOf("memory-0", "memory-2"), out.newHashes)
        assertEquals(2, db.transactionDao().count())
        assertEquals(99798L, balance())
        assertEquals(101L, IngestFailures.history.value.single().cents)
    }

    @Test fun recoveryKeepsSeparateSameAmountPurchases() = runBlocking {
        db.openHelper.writableDatabase.execSQL("""CREATE TRIGGER fail_one BEFORE INSERT ON transactions
            WHEN NEW.amount_cents = 230 BEGIN SELECT RAISE(ABORT, 'failure'); END""")
        val rows = listOf(120L, 230L, 120L).mapIndexed { i, amount ->
            CmbBillPageParser.Row("商店$i", amount, false, now + i * 30000L, "repeat-$i")
        }
        val out = CmbBillWriter.write(db, rows, rules, now)
        assertEquals(1, out.failed)
        assertEquals(2, out.inserted)
        assertEquals(setOf("商店0", "商店2"), db.transactionDao().findBetween(0L, Long.MAX_VALUE).map { it.merchantRaw }.toSet())
        assertEquals(99760L, balance())
    }

    @Test fun newFailureForOlderTransactionSurvivesTheHistoryLimit() {
        repeat(IngestFailures.MAX_HISTORY) { i ->
            IngestFailures.record(IngestFailures.Item("新流水", now + i, 100), android.database.SQLException())
        }
        IngestFailures.record(IngestFailures.Item("补录旧流水", now - 86400000, 100), android.database.SQLException())
        IngestFailures.attach(context)
        assertEquals("补录旧流水", IngestFailures.history.value.first().source)
        assertEquals(IngestFailures.MAX_HISTORY, IngestFailures.history.value.size)
    }

    @Test fun cancellationIsNeverRetriedAsDatabaseFailure() = runBlocking {
        var calls = 0
        val result = runCatching {
            IngestFailures.batch(listOf(1, 2), { IngestFailures.Item("test", now, 100) }, 0, Int::plus) {
                calls++
                throw CancellationException()
            }
        }
        assertTrue(result.exceptionOrNull() is CancellationException)
        assertEquals(1, calls)
        assertTrue(IngestFailures.history.value.isEmpty())
    }

    @Test fun recordCapsHistoryAtFiftyNewestEntriesInMemoryAndPrefs() {
        val total = IngestFailures.MAX_HISTORY + 15
        for (i in 0 until total) {
            IngestFailures.record(
                IngestFailures.Item(source = "源$i", at = now + i * 1_000L, cents = 100L + i, id = "fail-$i"),
                android.database.SQLException("boom $i"),
            )
        }
        assertEquals(IngestFailures.MAX_HISTORY, IngestFailures.history.value.size)
        assertEquals("fail-${total - 1}", IngestFailures.history.value.first().id)
        assertEquals("fail-15", IngestFailures.history.value.last().id)

        // 重挂 SharedPreferences，确认磁盘上也已裁掉最旧的 15 条，仅保留最新 50 条
        IngestFailures.attach(context)
        assertEquals(IngestFailures.MAX_HISTORY, IngestFailures.history.value.size)
        val prefs = context.getSharedPreferences("ledger_write_failures", Context.MODE_PRIVATE)
        assertEquals(IngestFailures.MAX_HISTORY, prefs.all.size)
        for (i in 0 until 15) {
            assertFalse("最旧记录 fail-$i 应已被清理", prefs.contains("fail-$i"))
        }
    }
}
