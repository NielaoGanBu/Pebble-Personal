package com.quietledger.app.core.backup

import android.content.Context
import android.net.Uri
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.entity.MerchantMemoryEntity
import com.quietledger.app.core.database.entity.PendingSignalEntity
import com.quietledger.app.core.database.entity.RawCaptureEventEntity
import com.quietledger.app.core.database.entity.SyncReviewEntity
import com.quietledger.app.core.database.entity.TransactionEntity
import com.quietledger.app.core.model.CaptureSource
import com.quietledger.app.core.model.SignalSource
import com.quietledger.app.core.model.TxType
import com.quietledger.app.feature.ledger.home.SavingsFundStore
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BackupPrivacyTest {
    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var repo: BackupRepository

    @Before fun prepare() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries().addCallback(AppDatabase.SEED_CALLBACK).build()
        repo = BackupRepository(db, context.contentResolver)
    }

    @After fun close() { db.close() }

    @Test fun exportAndLegacyRestoreMinimizeWithoutLosingDedupOrPendingReview() = runBlocking {
        val account = db.accountDao().findByAccountKey("WECHAT_BALANCE")!!
        val dao = db.transactionDao()
        val marker = "测试书店 身份核验码：123456"
        val id = dao.insert(TransactionEntity(
            type = TxType.EXPENSE, amountCents = 900, effectiveAmountCents = 900, accountId = account.id,
            merchantRaw = marker, merchantNormalized = marker, itemTitle = "客户邮箱：demo@example.org",
            syncPrevious = "动态令牌：123456", categoryId = "daily", dedupHash = "ledger-id",
            occurredAt = 1000, createdAt = 1000, wechatBillKey = "wx-key", paymentChannel = "WECHAT",
        ))
        db.ledgerExtrasDao().upsertMerchantMemory(MerchantMemoryEntity("书店", "daily",
            lastUsedAt = 1000, displayAlias = "图书", rawSample = "仅本机样本"))
        db.pendingSignalDao().insert(PendingSignalEntity(source = SignalSource.JD_NOTIF,
            merchantHint = "临时信号", packageName = "demo", capturedAt = 1000, expiresAt = 2000))
        val token = "sms-" + "a".repeat(64)
        val review = SyncReviewEntity("bank-notice:ICBC:DEBIT:$token", 0L, 900, 1000,
            "待选卡商户", false, false, 0L, fundingHint = "1234|WECHAT")
        dao.addReview(review)
        val structured = "notice=$token channel=WECHAT decision=held sms=" + "f".repeat(64)
        db.rawCaptureEventDao().insert(RawCaptureEventEntity(
            eventKind = "BANK_DEBIT", source = CaptureSource.BANK_APP_NOTIF, packageName = "bank.sms",
            rawTextSanitized = "$marker $structured", parsedAmountCents = 900, capturedAt = 1000,
        ))
        val json = repo.exportText()
        val csv = repo.exportCsvText()
        for (secret in listOf("123456", "demo@example.org", "仅本机样本", "临时信号")) {
            assertFalse(secret in json)
            assertFalse(secret in csv)
        }
        assertTrue(structured in json)
        assertEquals(marker, dao.findById(id)!!.merchantRaw)
        assertEquals(1, db.pendingSignalDao().count())

        val legacy = JSONObject(json)
        val tables = legacy.getJSONObject("tables")
        fun rows(name: String) = tables.getJSONObject(name).getJSONArray("rows")
        rows("transactions").getJSONObject(0).put("merchant_raw", marker)
        rows("merchant_memory").getJSONObject(0).put("raw_sample", marker)
        rows("raw_capture_events").getJSONObject(0).put("raw_text_sanitized", "$structured $marker")
        rows("pending_signals").put(JSONObject().put("id", 1).put("source", "JD_NOTIF")
            .put("merchant_hint", marker).put("package_name", "demo").put("captured_at", 1)
            .put("expires_at", 2).put("consumed", 0))
        assertTrue(repo.restoreText("\uFEFF$legacy") is RestoreResult.Restored)
        assertEquals("", dao.findById(id)!!.merchantRaw)
        assertEquals("wx-key", dao.findByDedupHash("ledger-id")!!.wechatBillKey)
        assertEquals(review, dao.review(review.dedupHash))
        assertEquals(0, db.pendingSignalDao().count())
        val memory = db.ledgerExtrasDao().findMerchantMemory("书店")!!
        assertEquals("", memory.rawSample)
        assertEquals("图书", memory.displayAlias)
        val receipt = db.rawCaptureEventDao().recentNotifications(0, 2000, 900, "BANK_DEBIT").single()
        assertEquals(structured, receipt.rawTextSanitized.trim())
    }

    @Test fun failedAuthenticationCannotApplyLedgerOrSavingsAndLegacySavingsRemainReadable() = runBlocking {
        val password = java.util.UUID.randomUUID().toString().toCharArray()
        val wrong = "错误口令1234".toCharArray()
        val ledger = BackupEncryption.encrypt(repo.exportText(), password)
        val account = db.accountDao().findByAccountKey("WECHAT_BALANCE")!!
        db.accountDao().updateBalance(account.id, 777L, 10L)
        assertTrue(runCatching { repo.restoreText(BackupEncryption.decrypt(ledger, wrong)) }.isFailure)
        assertEquals(777L, db.accountDao().findById(account.id)!!.balanceCents)

        val prefs = context.getSharedPreferences("quietledger_savings_fund", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val file = File.createTempFile("savings", ".json", context.cacheDir)
        try {
            val saved = SavingsFundStore.applyTransfer(context, 100L, "存款备注", 1000)
            val legacy = SavingsFundStore.exportText(context)
            val encrypted = BackupEncryption.encrypt(legacy, password)
            val uri = Uri.fromFile(file)
            val size = legacy.encodeToByteArray().size
            BackupDocument.write(context.contentResolver, uri, encrypted, size)
            val read = BackupDocument.read(context.contentResolver, uri, size)
            assertFalse("存款备注" in read)
            SavingsFundStore.deleteRecord(context, saved.records.single().id)
            val before = prefs.all
            assertTrue(runCatching {
                SavingsFundStore.preview(context, BackupEncryption.decrypt(read, wrong))
            }.isFailure)
            assertEquals(before, prefs.all)
            assertEquals(1, SavingsFundStore.preview(context, legacy).added)
            val plan = SavingsFundStore.preview(context, BackupEncryption.decrypt(read, password))
            assertEquals(saved, SavingsFundStore.confirm(context, plan))
        } finally {
            file.delete()
            prefs.edit().clear().commit()
        }
    }
}
