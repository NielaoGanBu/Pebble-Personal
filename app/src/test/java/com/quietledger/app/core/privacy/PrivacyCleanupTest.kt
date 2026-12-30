package com.quietledger.app.core.privacy

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.core.backup.BackupRepository
import com.quietledger.app.core.backup.RestoreResult
import com.quietledger.app.feature.ledger.ledger.MerchantGroups
import com.quietledger.app.feature.ledger.ledger.merchantKey
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.entity.MerchantBudgetEntity
import com.quietledger.app.core.database.entity.MerchantMemoryEntity
import com.quietledger.app.core.database.entity.PendingSignalEntity
import com.quietledger.app.core.database.entity.RawCaptureEventEntity
import com.quietledger.app.core.database.entity.SyncReviewEntity
import com.quietledger.app.core.database.entity.TransactionEntity
import com.quietledger.app.core.engine.classify.MerchantNormalizer
import com.quietledger.app.core.model.CaptureSource
import com.quietledger.app.core.model.SignalSource
import com.quietledger.app.core.model.TxType
import com.quietledger.app.feature.capture.CaptureSignal
import com.quietledger.app.feature.capture.LedgerCaptureBridge
import com.quietledger.app.feature.capture.UnifiedLedgerWriter
import com.quietledger.app.feature.ledger.ledger.TxRemovalLedger
import com.quietledger.app.feature.settings.SettingsViewModel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PrivacyCleanupTest {
    private lateinit var db: AppDatabase
    private lateinit var app: Application
    private var card = 0L
    private val now = 1_797_600_000_000L
    private val marker = "测试书店 demo@example.org"
    private val name = MerchantNormalizer.normalize(marker)
    private val token = "sms-" + "a".repeat(64)
    private val receipt = "notice=$token channel=WECHAT decision=held sms=" + "f".repeat(64)
    private val tx get() = db.transactionDao()
    private val extras get() = db.ledgerExtrasDao()
    private val events get() = db.rawCaptureEventDao()

    @Before fun open() = runBlocking {
        app = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java)
            .allowMainThreadQueries().addCallback(AppDatabase.SEED_CALLBACK).build()
        card = db.accountDao().findByAccountKey("WECHAT_BALANCE")!!.id
        db.accountDao().updateBalance(card, 50_000L, now)
    }

    @After fun close() = db.close()

    @Test fun cleanupAlsoRemovesSensitiveGroupLabelsAndNormalizedMemberCopiesOnly() = runBlocking {
        val groups = MerchantGroups(app)
        tx.insert(legacy())
        val prefs = app.getSharedPreferences("merchant_groups_v1", Application.MODE_PRIVATE)
        prefs.edit().clear().putStringSet(marker, setOf("甲", "乙"))
            .putStringSet("早餐", setOf(merchantKey(marker), "包子", "豆浆"))
            .putStringSet("午餐", setOf("饭店", "面馆"))
            .putStringSet("晚餐", setOf("小炒店", "138****5678")).commit()
        val stale = PrivacyCleanup.preview(db, now, groups)
        assertEquals(3, stale.merchantGroups)
        prefs.edit().remove(marker).putStringSet("顾客 alice@example.org", setOf("甲", "乙")).commit()
        assertFalse(PrivacyCleanup.confirm(db, stale, now, groups))
        assertEquals(marker, tx.findByDedupHash("ledger")!!.merchantRaw)
        val current = PrivacyCleanup.preview(db, now, groups)
        assertTrue(PrivacyCleanup.confirm(db, current, now, groups))
        assertEquals(mapOf("早餐" to setOf("包子", "豆浆"), "午餐" to setOf("饭店", "面馆")), groups.read())
        assertEquals(0, PrivacyCleanup.preview(db, now, groups).total)
    }

    @Test fun groupOnlyCleanupNeedsConfirmationAndRestoresPrefsOnLateFailure() = runBlocking {
        val groups = MerchantGroups(app)
        val prefs = app.getSharedPreferences("merchant_groups_v1", Application.MODE_PRIVATE)
        prefs.edit().clear().putStringSet(marker, setOf("甲", "乙")).commit()
        val preview = PrivacyCleanup.preview(db, now, groups)
        assertEquals(1, preview.total)
        val original = groups.read()
        assertTrue(runCatching {
            groups.withLedgerChange { _, replace ->
                replace(emptyMap())
                error("模拟数据库最终提交失败")
            }
        }.isFailure)
        assertEquals(original, groups.read())
        assertTrue(PrivacyCleanup.confirm(db, preview, now, groups))
        assertTrue(groups.read().isEmpty())
    }

    @Test fun replacingLedgerDiscardsLocalGroupsOnlyOnSuccessfulRestore() = runBlocking {
        val groups = MerchantGroups(app)
        app.getSharedPreferences("merchant_groups_v1", Application.MODE_PRIVATE).edit().clear().commit()
        assertNull(groups.change("旧商家", setOf("甲", "乙"), false))
        val repo = BackupRepository(db, app.contentResolver, groups)
        val backup = repo.exportText(now)
        assertFalse("旧商家" in backup)
        assertTrue(repo.restoreText("bad") is RestoreResult.Failed)
        assertEquals(setOf("旧商家"), groups.read().keys)
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER stop_restore BEFORE INSERT ON accounts BEGIN SELECT RAISE(ABORT, 'test'); END")
        assertTrue(repo.restoreText(backup) is RestoreResult.Failed)
        assertEquals(setOf("旧商家"), groups.read().keys)
        db.openHelper.writableDatabase.execSQL("DROP TRIGGER stop_restore")
        assertTrue(repo.restoreText(backup) is RestoreResult.Restored)
        assertTrue(groups.read().isEmpty())
    }

    private suspend fun capture(merchant: String, offset: Long, refundOf: Long? = null): TransactionEntity =
        UnifiedLedgerWriter.withIngestLock(db) {
            val signal = CaptureSignal(
                source = CaptureSource.BANK_APP_NOTIF, packageName = "bank.sms",
                type = if (refundOf == null) TxType.EXPENSE else TxType.INCOME,
                amountCents = 1200, accountId = card, merchantRaw = merchant, fixedCategoryId = "daily",
                occurredAt = now + offset, dedupHash = "tx-$offset", refundOfTxId = refundOf,
                traceEventKind = "BANK_DEBIT", traceSanitizedText = "普通摘要", applyBalanceDelta = true,
            )
            (UnifiedLedgerWriter.ingestInTx(db, signal) as UnifiedLedgerWriter.ItemOutcome.Inserted).entity
        }

    private fun legacy() = TransactionEntity(
        type = TxType.EXPENSE, amountCents = 1200L, effectiveAmountCents = 900L, accountId = card,
        merchantRaw = marker, merchantNormalized = name, itemTitle = name, syncPrevious = "身份核验码：6789",
        categoryId = "daily", occurredAt = now, createdAt = now, dedupHash = "ledger",
        wechatBillKey = "wechat", cmbBillKey = "cmb", alipayBillKey = "alipay", paymentChannel = "WECHAT",
    )

    private fun event(kind: String, text: String, id: Long? = null) = RawCaptureEventEntity(
        eventKind = kind, rawTextSanitized = text, linkedTransactionId = id, source = CaptureSource.BANK_APP_NOTIF,
        parsedAmountCents = 1200, capturedAt = now, packageName = "bank.sms",
    )

    private fun held(origin: Long = 0L) = SyncReviewEntity(
        "bank-notice:ICBC:DEBIT:$token", card, 1200, now, "书店", false, false, origin,
        fundingHint = "1234|WECHAT",
    )

    @Test fun lastRemovalOnlyForgetsAutomaticMemoryInItsOwnScope() = runBlocking {
        val first = capture("书店", 1)
        val second = capture("书店", 2)
        val auto = extras.findExactMerchantMemory("书店", card, "EXPENSE")!!
        assertEquals("", auto.rawSample)
        val user = auto.copy(hitCount = 1, categoryId = "shopping", txType = "INCOME")
        extras.upsertMerchantMemory(user)
        TxRemovalLedger.remove(db, first.id)
        assertEquals(second.occurredAt, extras.findExactMerchantMemory("书店", card, "EXPENSE")!!.lastUsedAt)
        assertEquals(1, events.count())
        TxRemovalLedger.remove(db, second.id)
        assertNull(extras.findExactMerchantMemory("书店", card, "EXPENSE"))
        assertEquals(user, extras.getAllMerchantMemories().single())
        assertEquals(0, events.count())
        assertEquals(50_000L, db.accountDao().findById(card)!!.balanceCents)
    }

    @Test fun manualClassificationAndAliasSurviveWithoutRecreatingSamples() = runBlocking {
        val row = capture("面包店", 1)
        val auto = extras.findMerchantMemory("面包店")!!
        val settings = SettingsViewModel(BackupRepository(db, app.contentResolver), db)
        settings.updateMerchantMemoryCategoryInTx(auto, "dining", now + 3)
        TxRemovalLedger.remove(db, row.id)
        assertEquals("dining", extras.findMerchantMemory("面包店")!!.categoryId)
        LedgerCaptureBridge.upsertMemoryWithAlias(db, "咖啡店", "daily", now, "早咖啡",
            accountId = card, txType = "EXPENSE")
        val coffee = capture("咖啡店", 2)
        assertEquals("早咖啡", coffee.itemTitle)
        TxRemovalLedger.remove(db, coffee.id)
        assertEquals("早咖啡", extras.findMerchantMemory("咖啡店")!!.displayAlias)
        assertTrue(extras.getAllMerchantMemories().all { it.rawSample.isEmpty() })
        assertEquals(0, PrivacyCleanup.preview(db, now).total)
    }

    @Test fun blockedRemovalDoesNothingAndRefundGroupCleansBothRows() = runBlocking {
        val origin = capture("鲜花店", 1)
        capture("花店退款", 2, origin.id)
        assertTrue(TxRemovalLedger.remove(db, origin.id) is TxRemovalLedger.Result.Rejected)
        assertEquals(2, events.count())
        assertEquals(2, extras.getAllMerchantMemories().size)
        TxRemovalLedger.removeWithRefunds(db, origin.id)
        assertEquals(0, tx.count())
        assertEquals(0, events.count())
        assertTrue(extras.getAllMerchantMemories().isEmpty())
        assertEquals(50_000L, db.accountDao().findById(card)!!.balanceCents)
    }

    @Test fun oldSensitiveKeyDisappearsButHeldNotificationKeepsItsProof() = runBlocking {
        val id = tx.insert(legacy())
        extras.upsertMerchantMemory(MerchantMemoryEntity(name, "daily", lastUsedAt = now, rawSample = marker,
            accountId = card, txType = "EXPENSE"))
        tx.addReview(held(id))
        tx.addReview(held(id).copy(dedupHash = "resolved", merchantRaw = marker, resolved = true))
        val merged = held(id).copy(dedupHash = "merged", merchantRaw = "校园超市", resolved = true)
        tx.addReview(merged)
        events.insert(event("BANK_DEBIT", "$marker $receipt", id))
        events.insert(event("CSV_IMPORT", "冗余", id))
        TxRemovalLedger.remove(db, id)
        assertTrue(extras.getAllMerchantMemories().isEmpty())
        assertEquals("", tx.review("resolved")!!.merchantRaw)
        assertEquals(merged, tx.review("merged"))
        assertEquals(0, PrivacyCleanup.preview(db, now).total)
        assertEquals(held(id), tx.reviews().single())
        assertEquals(1, events.count())
        val proof = events.recentNotifications(now, now, 1200, "BANK_DEBIT").single()
        assertNull(proof.linkedTransactionId)
        assertEquals(receipt, proof.rawTextSanitized.trim())
    }

    @Test fun previewIsReadOnlyAndCleanupPreservesLedgerAndDedupThenBecomesNoOp() = runBlocking {
        val id = tx.insert(legacy())
        val original = tx.findById(id)!!
        tx.saveMerchantBudget(MerchantBudgetEntity(card, name, "SPREAD"))
        val safe = MerchantMemoryEntity("咖啡店", "dining", 3, now, "早咖啡", "历史样本")
        extras.upsertMerchantMemory(safe)
        extras.upsertMerchantMemory(safe.copy(merchantNormalized = name, rawSample = marker))
        extras.upsertMerchantMemory(MerchantMemoryEntity("已删商户", "daily", 0, now, accountId = card, txType = "EXPENSE"))
        val review = held().copy(merchantRaw = "动态令牌：4321")
        tx.addReview(review)
        events.insert(event("BANK_DEBIT", "$marker $receipt"))
        events.insert(event("CSV_IMPORT", "导入记录", id))
        events.insert(event("PAYMENT", "普通摘要", id))
        events.insert(event("BANK_DEBIT", "已删除流水摘要", id + 7))
        val live = PendingSignalEntity(source = SignalSource.JD_NOTIF, merchantHint = "咖啡店",
            packageName = "test", capturedAt = now, expiresAt = now + 5000)
        db.pendingSignalDao().insert(live)
        db.pendingSignalDao().insert(live.copy(merchantHint = marker))
        db.pendingSignalDao().insert(live.copy(consumed = true))
        db.accountDao().updateName(card, "客户邮箱：demo@example.org", now)
        val plan = PrivacyCleanup.preview(db, now)
        assertFalse("example" in plan.toString())
        assertEquals(1, plan.transactions)
        assertEquals(1, plan.memories)
        assertEquals(2, plan.forgotten)
        assertEquals(1, plan.budgets)
        assertEquals(4, plan.receipts)
        assertEquals(2, plan.signals)
        assertEquals(1, plan.otherNamesAndNotes)
        assertEquals(1, plan.reviews)
        assertEquals(original, tx.findById(id))
        assertEquals(4, events.count())
        assertEquals(3, extras.getAllMerchantMemories().size)
        assertTrue(PrivacyCleanup.confirm(db, plan, now))
        assertEquals(original.copy(merchantRaw = "", merchantNormalized = "", itemTitle = "", syncPrevious = ""),
            tx.findByDedupHash("ledger"))
        assertEquals(safe.copy(rawSample = ""), extras.getAllMerchantMemories().single())
        assertEquals(review.copy(merchantRaw = ""), tx.review(review.dedupHash))
        assertNull(tx.merchantBudget(card, name))
        assertEquals(1, db.pendingSignalDao().count())
        assertEquals("咖啡店", db.pendingSignalDao().findMatchable(now, now, now).single().merchantHint)
        assertEquals(2, events.count())
        assertEquals(receipt, events.recentNotifications(now, now, 1200, "BANK_DEBIT").single().rawTextSanitized.trim())
        assertEquals("", events.recentNotifications(now, now, 1200, "CSV_IMPORT").single().rawTextSanitized)
        assertEquals(50_000L, db.accountDao().findById(card)!!.balanceCents)
        assertTrue(db.accountDao().findById(card)!!.name.isNotBlank())
        assertEquals(0, PrivacyCleanup.preview(db, now).total)
    }

    @Test fun stalePreviewAndWriteFailureCannotPartiallyApply() = runBlocking {
        val id = tx.insert(legacy())
        events.insert(event("PAYMENT", "旧摘要", id))
        val before = PrivacyCleanup.preview(db, now)
        tx.markSync(id, "updated", "动态令牌：4321")
        assertFalse(PrivacyCleanup.confirm(db, before, now))
        val changed = tx.findById(id)!!
        assertEquals(marker, changed.merchantRaw)
        val fresh = PrivacyCleanup.preview(db, now)
        assertEquals(before.total, fresh.total)
        db.openHelper.writableDatabase.execSQL("""CREATE TRIGGER fail_cleanup BEFORE DELETE ON raw_capture_events
            BEGIN SELECT RAISE(ABORT, 'forced rollback'); END""")
        assertTrue(runCatching { PrivacyCleanup.confirm(db, fresh, now) }.isFailure)
        assertEquals(changed, tx.findById(id))
        assertEquals(1, events.count())
    }
}
