package com.quietledger.app.core.backup

import android.app.Application
import android.net.Uri
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.entity.AaReceivableEntity
import com.quietledger.app.core.database.entity.BudgetConfigEntity
import com.quietledger.app.core.database.entity.MerchantMemoryEntity
import com.quietledger.app.core.database.entity.SyncReviewEntity
import com.quietledger.app.core.database.entity.TransactionEntity
import com.quietledger.app.core.engine.classify.MerchantNormalizer
import com.quietledger.app.core.model.TxType
import com.quietledger.app.core.privacy.PrivacyCleanup
import com.quietledger.app.feature.ledger.ledger.savingsImportError
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BackupBoundaryRegressionTest {
    private val app get() = ApplicationProvider.getApplicationContext<Application>()

    @Test fun rejectPlaintextAndFakeEnvelopeBeforeTruncatingTheDocument() {
        val file = File.createTempFile("boundary", ".json", app.cacheDir)
        val uri = Uri.fromFile(file)
        val legacy = """{"version":1,"memo":"旧文件"}"""
        try {
            file.writeText(legacy)
            assertEquals(legacy, BackupDocument.read(app.contentResolver, uri, 1024))
            val disguised = """{"format":"quietledger.encrypted","memo":"明文"}"""
            for (text in listOf(legacy, disguised)) {
                assertThrows(IllegalArgumentException::class.java) {
                    BackupDocument.write(app.contentResolver, uri, text, 1024)
                }
                assertEquals(legacy, file.readText())
            }
        } finally {
            file.delete()
        }
    }

    @Test fun malformedFilesAndProviderErrorsDoNotEchoTheirContents() {
        val marker = "synthetic-private-value"
        val invalid = BackupCodec.decode("""{"memo":"$marker",""") as DecodeResult.Invalid
        assertFalse(marker in invalid.reason)
        assertFalse(marker in savingsImportError(IllegalArgumentException(marker)))
        assertFalse(marker in savingsImportError(IllegalStateException(marker)))
        val ledger = BackupCodec.encode(BackupPayload.of(1L, emptyMap()))
        assertTrue(BackupCodec.decode(ledger + ledger) is DecodeResult.Invalid)
        val mixed = JSONObject(ledger).put("format", "quietledger.encrypted")
        assertTrue(BackupCodec.decode(mixed.toString()) is DecodeResult.Invalid)
    }

    @Test fun invalidDomainFieldsCannotReplaceTheCurrentLedger() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java)
            .allowMainThreadQueries().addCallback(AppDatabase.SEED_CALLBACK).build()
        try {
            val repo = BackupRepository(db, app.contentResolver)
            val wallet = db.accountDao().findByAccountKey("WECHAT_BALANCE")!!.id
            val id = db.transactionDao().insert(TransactionEntity(
                type = TxType.EXPENSE, amountCents = 1000, effectiveAmountCents = 500, accountId = wallet,
                categoryId = "daily", occurredAt = 100L, createdAt = 100L, dedupHash = "old-payment",
            ))
            db.ledgerExtrasDao().insertAaReceivable(AaReceivableEntity(
                originTxId = id, totalPaidCents = 1000, selfShareCents = 500, remainingCents = 500, createdAt = 100L,
            ))
            db.ledgerExtrasDao().upsertBudgetConfig(BudgetConfigEntity("2026-12", 1000, updatedAt = 100L))
            val old = JSONObject(repo.exportText(100L))
            val tables = old.getJSONObject("tables")
            tables.remove("merchant_budgets")
            tables.remove("sync_reviews")
            tables.getJSONObject("aa_receivables").getJSONArray("rows").getJSONObject(0).remove("headcount")
            val backup = old.toString()
            db.accountDao().updateBalance(wallet, 12_345L, 200L)
            val current = repo.exportText(200L)
            for ((table, column, value) in listOf(
                Triple("accounts", "card_last4", "123"), Triple("accounts", "name", " "),
                Triple("accounts", "account_key", ""), Triple("budget_configs", "month_key", "2026-13"),
                Triple("aa_receivables", "remaining_cents", 501L), Triple("aa_receivables", "remaining_cents", 0L),
                Triple("aa_receivables", "self_share_cents", Long.MAX_VALUE), Triple("categories", "name", ""),
            )) {
                val bad = JSONObject(backup)
                bad.getJSONObject("tables").getJSONObject(table).getJSONArray("rows").getJSONObject(0).put(column, value)
                assertTrue(column, repo.restoreText(bad.toString()) is RestoreResult.Failed)
                assertEquals(current, repo.exportText(200L))
            }
            assertTrue(repo.restoreText(backup) is RestoreResult.Restored)
        } finally {
            db.close()
        }
    }

    @Test fun normalizedCopiesAreRemovedBeforeTheirSourceDisappears() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java)
            .allowMainThreadQueries().addCallback(AppDatabase.SEED_CALLBACK).build()
        try {
            val repo = BackupRepository(db, app.contentResolver)
            val dao = db.transactionDao()
            val card = db.accountDao().findByAccountKey("WECHAT_BALANCE")!!.id
            val raw = "杂货铺 private-sample@example.invalid"
            val key = MerchantNormalizer.normalize(raw)
            val sample = TransactionEntity(
                type = TxType.EXPENSE, amountCents = 3200, effectiveAmountCents = 3100, accountId = card,
                merchantRaw = raw, merchantNormalized = key, itemTitle = key, syncPrevious = key,
                categoryId = "daily", occurredAt = 100L, createdAt = 100L, dedupHash = "purchase",
            )
            val id = dao.insert(sample)
            val normal = sample.copy(merchantRaw = "鲜奶铺", merchantNormalized = "鲜奶铺",
                itemTitle = "早餐", syncPrevious = "买牛奶", dedupHash = "normal")
            val normalId = dao.insert(normal)
            val memory = MerchantMemoryEntity("鲜奶铺", "daily", 3, 100L, key, raw)
            db.ledgerExtrasDao().upsertMerchantMemory(memory)
            dao.addReview(SyncReviewEntity("merged", card, 3200, 100, key, false, false, id, resolved = true))
            db.accountDao().updateName(card, raw, 100L)
            db.openHelper.writableDatabase.execSQL("UPDATE categories SET name=? WHERE id='daily'", arrayOf(raw))

            val json = repo.exportText()
            assertFalse("private" in json)
            assertFalse("private" in repo.exportCsvText())
            assertEquals(sample.copy(id = id), dao.findById(id))
            val plan = PrivacyCleanup.preview(db)
            assertTrue(PrivacyCleanup.confirm(db, plan))
            assertEquals("", dao.review("merged")!!.merchantRaw)
            assertEquals(memory.copy(rawSample = "", displayAlias = ""), db.ledgerExtrasDao().findMerchantMemory("鲜奶铺"))
            assertEquals(0, PrivacyCleanup.preview(db).total)

            val legacy = JSONObject(json)
            fun rows(name: String) = legacy.getJSONObject("tables").getJSONObject(name).getJSONArray("rows")
            val txRows = rows("transactions")
            val old = (0 until txRows.length()).map { txRows.getJSONObject(it) }.single { it.getLong("id") == id }
            old.put("merchant_raw", raw).put("merchant_normalized", key).put("item_title", key).put("sync_previous", key)
            rows("merchant_memory").getJSONObject(0).put("raw_sample", raw).put("display_alias", key)
            assertTrue(repo.restoreText(legacy.toString()) is RestoreResult.Restored)
            assertEquals(sample.copy(id = id, merchantRaw = "", merchantNormalized = "", itemTitle = "", syncPrevious = ""),
                dao.findById(id))
            assertEquals(normal.copy(id = normalId), dao.findById(normalId))
            assertEquals(memory.copy(rawSample = "", displayAlias = ""), db.ledgerExtrasDao().findMerchantMemory("鲜奶铺"))
            assertTrue(db.accountDao().findById(card)!!.name.isNotBlank())
            assertTrue(repo.snapshot(100L).rows("categories").all { (it["name"] as String).isNotBlank() })
        } finally {
            db.close()
        }
    }
}
