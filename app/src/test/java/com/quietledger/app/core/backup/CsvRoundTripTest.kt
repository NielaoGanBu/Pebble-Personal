package com.quietledger.app.core.backup

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.SeedData
import com.quietledger.app.core.engine.classify.MerchantNormalizer
import com.quietledger.app.core.engine.manual.ManualEntry
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.TxType
import com.quietledger.app.feature.ledger.home.ManualLedger
import com.quietledger.app.feature.settings.summary
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CsvRoundTripTest {
    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private val rules by lazy { app.assets.open("rules/categories_v1.json").bufferedReader().use { it.readText() } }
    private val at = Instant.parse("2026-11-30T16:05:43Z").toEpochMilli()

    private suspend fun <T> withLedger(block: suspend (AppDatabase) -> T): T {
        val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java)
            .allowMainThreadQueries().addCallback(AppDatabase.SEED_CALLBACK).build()
        return try { block(db) } finally { db.close() }
    }

    private suspend fun AppDatabase.wallet() = requireNotNull(accountDao().findByAccountKey("WECHAT_BALANCE"))
    private suspend fun AppDatabase.load(csv: String, sync: Boolean = false) =
        CsvBillImporter.import(this, csv, sync, ZoneOffset.UTC, rules)

    private fun row(
        name: String = "便利店", type: String = "EXPENSE", status: String = "AUTO_CONFIRMED",
    ) = mapOf<String, Any?>(
        "occurred_at" to at, "type" to type, "amount_cents" to 1234L, "effective_amount_cents" to 1234L,
        "account_id" to 1L, "category_id" to "dining", "merchant_raw" to name, "review_status" to status,
    )

    private fun export(vararg rows: Map<String, Any?>) =
        CsvExporter.export(rows.toList(), mapOf(1L to "微信零钱", 2L to "支付宝余额"), mapOf("dining" to "餐饮"))

    @Test fun manualExportWithBomIsIdempotentAndRestoresYuanAndBeijingSeconds() = runBlocking {
        val csv = withLedger { source ->
            val id = source.wallet().id
            val spend = ManualEntry.Draft(1234L, TxType.EXPENSE, id, "dining", "TestCafe", at + 987)
            val income = ManualEntry.Draft(5000L, TxType.INCOME, id, "daily", "TestIncome", at + 54_123)
            for (draft in listOf(spend, income)) {
                assertTrue(ManualLedger.record(source, draft, at + 60_000) is ManualLedger.Result.Inserted)
            }
            val text = "\uFEFF" + BackupRepository(source, app.contentResolver).exportCsvText()
            assertTrue(text.contains("2026-12-01 00:05:43,EXPENSE,12.34,12.34,微信零钱,餐饮,testcafe,USER_CONFIRMED"))
            assertTrue(text.contains("INCOME,50.00,50.00,微信零钱,日用,testincome,USER_CONFIRMED"))
            val preview = CsvBillImporter.preview(source, text, ZoneOffset.UTC)
            assertNull(preview.headerError)
            assertEquals(2, preview.duplicateCount)
            assertEquals(0, preview.newCount)
            assertEquals(2, source.load(text, sync = true).skippedDuplicateCount)
            assertEquals(2, source.transactionDao().count())
            text
        }
        withLedger { fresh ->
            fresh.accountDao().updateBalance(fresh.wallet().id, 80_000L, at)
            assertEquals(2, CsvBillImporter.preview(fresh, csv, ZoneOffset.UTC).newCount)
            assertEquals(2, CsvBillImporter.import(fresh, csv, zone = ZoneOffset.UTC, rulesJson = rules).insertedCount)
            val rows = fresh.transactionDao().findBetween(0L, Long.MAX_VALUE).sortedBy { it.occurredAt }
            assertEquals(listOf(TxType.EXPENSE, TxType.INCOME), rows.map { it.type })
            assertEquals(listOf(1234L, 5000L), rows.map { it.amountCents })
            assertEquals(listOf(1234L, 5000L), rows.map { it.effectiveAmountCents })
            assertEquals(listOf(at, at + 54_000), rows.map { it.occurredAt })
            assertEquals(listOf("testcafe", "testincome"), rows.map { it.merchantNormalized })
            assertEquals(listOf("dining", "daily"), rows.map { it.categoryId })
            assertTrue(rows.all { it.reviewStatus == ReviewStatus.USER_CONFIRMED && !it.balanceApplied })
            val again = BackupRepository(fresh, app.contentResolver).exportCsvText()
            assertEquals(csv.removePrefix("\uFEFF"), again)
            assertEquals(0, CsvBillImporter.preview(fresh, again).newCount)
            assertEquals(2, fresh.load(again, sync = true).skippedDuplicateCount)
            assertEquals(80_000L, fresh.wallet().balanceCents)
        }
    }

    @Test fun sameSecondAndAdjacentPaymentsAreMatchedOnceEachAcrossReplays() = runBlocking {
        withLedger { db ->
            val same = row("小店")
            val csv = export(same, same + ("occurred_at" to at + 900), same + ("occurred_at" to at + 1000),
                row("另一店"), same + ("account_id" to 2L), row("小店", "INCOME"))
            assertEquals(1, db.load(export(same)).insertedCount)
            assertEquals(5, CsvBillImporter.preview(db, csv).newCount)
            assertEquals(5, db.load(csv).insertedCount)
            assertEquals(6, db.transactionDao().count())
            assertEquals(6, CsvBillImporter.preview(db, csv).duplicateCount)
            assertEquals(6, db.load(csv).skippedDuplicateCount)
            assertEquals(6, db.load(BackupRepository(db, app.contentResolver).exportCsvText()).skippedDuplicateCount)
        }
    }

    @Test fun formulaGuardAndRfcFieldsDecodeOnlyInExportFormat() = runBlocking {
        withLedger { db ->
            val merchant = "@Coffee, \"West\"\r\n门店"
            val csv = export(row(merchant))
            assertTrue(csv.contains("\"'@Coffee, \"\"West\"\"\r\n门店\""))
            assertEquals(1, db.load(csv).insertedCount)
            val entry = db.transactionDao().findBetween(0L, Long.MAX_VALUE).single()
            assertEquals(merchant, entry.merchantRaw)
            assertEquals(MerchantNormalizer.normalize(merchant), entry.merchantNormalized)
            assertEquals(ReviewStatus.AUTO_CONFIRMED, entry.reviewStatus)
            assertEquals(1, db.load(csv).skippedDuplicateCount)
            val chinese = "\uFEFF${CsvBillImporter.EXPECTED_HEADER}\r\n2026-12-01 00:05,收入,5,微信,\"'@店,内\",餐饮,"
            assertEquals(1, db.load(chinese).insertedCount)
            val income = db.transactionDao().findBetween(0L, Long.MAX_VALUE).single { it.type == TxType.INCOME }
            assertEquals("'@店,内", income.merchantRaw)
            assertEquals(500L, income.amountCents)
            assertEquals(Instant.parse("2026-12-01T00:05:00Z").toEpochMilli(), income.occurredAt)
            assertFalse(income.balanceApplied)
        }
    }

    @Test fun nonOrdinaryRowsAreCountedAndNeverChangeBalanceEvenWhenOptedIn() = runBlocking {
        withLedger { db ->
            db.accountDao().updateBalance(db.wallet().id, 10_000L, at)
            val csv = export(
                row(type = "TRANSFER"), row(type = "REFUND"), row(status = "PENDING"), row(status = "IGNORED"),
                row() + ("effective_amount_cents" to 1200L), row(type = "INCOME") + ("effective_amount_cents" to 0L),
                row() + ("id" to 42L), row("没有提示词", "INCOME") + ("refund_of_tx_id" to 42L),
                row("退款到账", "INCOME"), row() + ("aa_receivable_id" to 7L),
                row() + ("exclude_from_stats" to 1L), row() + ("monthly_spread" to 1L),
            )
            assertEquals(2, csv.lines().count { it.endsWith(":REFUND") })
            val preview = CsvBillImporter.preview(db, csv)
            assertEquals(0, preview.newCount)
            assertEquals(0, preview.duplicateCount)
            assertEquals(12, preview.skippedUnsupportedCount)
            assertTrue(preview.summary().contains("转账、退款、AA、待核对"))
            assertTrue(preview.summary().contains("12 条"))
            val out = db.load(csv, true)
            assertEquals(12, out.skippedUnsupportedCount)
            assertTrue(out.summary().contains("无法还原的记录 12 条"))
            assertEquals(0, db.transactionDao().count())
            assertEquals(10_000L, db.wallet().balanceCents)
            assertEquals(SeedData.accounts().size, db.accountDao().count())
        }
    }

    @Test fun explicitBalanceSyncHonorsDirectionCalibrationAndReimport() = runBlocking {
        withLedger { db ->
            db.accountDao().updateBalance(db.wallet().id, 10_000L, at)
            val csv = export(row(), row("工资", "INCOME") + mapOf("amount_cents" to 5000L,
                "effective_amount_cents" to 5000L), row() + ("account_id" to 2L))
            assertEquals(3, db.load(csv, true).insertedCount)
            assertEquals(13_766L, db.wallet().balanceCents)
            assertEquals(3, db.load(csv, true).skippedDuplicateCount)
            assertEquals(13_766L, db.wallet().balanceCents)
            val other = requireNotNull(db.accountDao().findByAccountKey("ALIPAY_BALANCE"))
            assertNull(other.balanceCents)
            assertFalse(db.transactionDao().findBetween(0L, Long.MAX_VALUE)
                .single { it.accountId == other.id }.balanceApplied)
        }
    }

    @Test fun rejectsAmbiguousUnitsWrongColumnsAndUnmatchedAccountOrCategoryWithoutGuessing() = runBlocking {
        withLedger { db ->
            val csv = export(row())
            val data = csv.lines()[1]
            val mixed = listOf(
                CsvExporter.HEADER, data.replace("12.34", "1234"), data.replace("12.34", "0.00"),
                data.replace("12.34", "1.234"), data.replace("12.34", "92233720368547758.08"),
                data.replace("微信零钱", "微信未知卡"), data.replace("餐饮", "未知分类"),
                data.replace("便利店", ""), data.replace("00:05:43", "24:05:43"), "$data,多余列",
                data.replace("便利店,", ""), data,
            ).joinToString("\r\n")
            val preview = CsvBillImporter.preview(db, mixed)
            assertEquals(1, preview.newCount)
            assertEquals(10, preview.invalidCount)
            val result = db.load(mixed)
            assertEquals(1, result.insertedCount)
            assertEquals(10, result.invalidCount)
            assertEquals(1234L, db.transactionDao().findBetween(0L, Long.MAX_VALUE).single().amountCents)
            assertTrue(CsvBillImporter.preview(db, csv.replace("amountCents", "amount")).headerError != null)
            val truncated = csv.replace("AUTO_CONFIRMED", "\"AUTO_CONFIRMED")
            assertTrue(CsvBillImporter.preview(db, truncated).headerError.orEmpty().contains("未闭合"))
            assertEquals(0, db.load(truncated, true).insertedCount)
            val wallet = db.wallet()
            db.accountDao().upsertAccount(wallet.copy(id = 0L, accountKey = "OTHER_WALLET"))
            assertEquals(1, CsvBillImporter.preview(db, csv).invalidCount)
        }
    }
}
