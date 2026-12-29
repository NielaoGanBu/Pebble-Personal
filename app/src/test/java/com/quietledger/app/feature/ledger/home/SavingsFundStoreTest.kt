package com.quietledger.app.feature.ledger.home

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.core.backup.BackupEncryption
import com.quietledger.app.core.model.Account
import com.quietledger.app.core.model.AccountKind
import com.quietledger.app.core.model.AccountType
import com.quietledger.app.core.model.BudgetConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SavingsFundStoreTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("quietledger_savings_fund", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    @Test
    fun transferCalibrateAndDeleteRecordKeepBalanceConsistent() {
        val s1 = SavingsFundStore.applyTransfer(context, 50_000L, "工资存一笔", nowMillis = 1_000L)
        assertEquals(50_000L, s1.balanceCents)
        assertEquals(1, s1.records.size)
        assertEquals("工资存一笔", s1.records[0].note)

        val s2 = SavingsFundStore.applyTransfer(context, -12_000L, "", nowMillis = 2_000L)
        assertEquals(38_000L, s2.balanceCents)
        assertEquals("手动转出", s2.records[0].note)
        assertEquals(38_000L, s2.records[0].balanceAfterCents)

        val s3 = SavingsFundStore.calibrateBalance(context, 100_000L, nowMillis = 3_000L)
        assertEquals(100_000L, s3.balanceCents)
        assertEquals(3, s3.records.size)
        assertEquals("余额校准", s3.records[0].note)
        assertEquals(62_000L, s3.records[0].deltaCents)

        val same = SavingsFundStore.calibrateBalance(context, 100_000L, nowMillis = 4_000L)
        assertEquals(3, same.records.size)

        // 删除中间那笔 -12_000L，最新余额回升为 112_000L，且后续记录 balanceAfterCents 顺次重算
        val middleId = s3.records[1].id
        val s4 = SavingsFundStore.deleteRecord(context, middleId)
        assertEquals(112_000L, s4.balanceCents)
        assertEquals(2, s4.records.size)
        assertEquals(112_000L, s4.records[0].balanceAfterCents)
        assertEquals(50_000L, s4.records[1].balanceAfterCents)
    }

    @Test
    fun migratesLegacyManualAdjustmentWithoutReimportingAfterDeletion() {
        context.getSharedPreferences("quietledger_savings_fund", Context.MODE_PRIVATE)
            .edit()
            .putLong("manual_adjustment_cents", 75_000L)
            .commit()

        val migrated = SavingsFundStore.snapshot(context, nowMillis = 5_000L)
        assertEquals(75_000L, migrated.balanceCents)
        assertEquals(1, migrated.records.size)
        assertEquals("历史余额结转", migrated.records[0].note)

        val afterDelete = SavingsFundStore.deleteRecord(context, migrated.records[0].id)
        assertEquals(0L, afterDelete.balanceCents)
        assertTrue(afterDelete.records.isEmpty())

        val reloaded = SavingsFundStore.snapshot(context, nowMillis = 6_000L)
        assertEquals(0L, reloaded.balanceCents)
        assertTrue(reloaded.records.isEmpty())
    }

    @Test
    fun homePresenterExcludesSettledBudgetSurplusFromSavingsFund() {
        val zone = ZoneId.of("Asia/Shanghai")
        val now = LocalDate.of(2026, 12, 3).atTime(10, 0).atZone(zone).toInstant().toEpochMilli()
        val accounts = listOf(
            Account(
                id = 1L,
                name = "招行",
                type = AccountType.BANK_CARD,
                kind = AccountKind.ASSET,
                accountKey = "CMB_4601",
                balanceCents = 200_000L,
            ),
        )
        val state = HomePresenter.present(
            accounts = accounts,
            categoryNames = mapOf("dining" to "餐饮"),
            transactions = emptyList(),
            budgets = listOf(BudgetConfig("2026-10", 300_000L, 50_000L)),
            nowMillis = now,
            zone = zone,
            savingsAdjustmentCents = 42_000L,
            savingsRecords = listOf(SavingsFundRecord("r1", now, 42_000L, 42_000L, "手动转入")),
        )
        val savingsWallet = state.wallets.first { it.isSavingsFund }
        assertEquals(42_000L, savingsWallet.balanceCents)
        assertEquals("纯手动管理 · 共 1 笔记录", savingsWallet.subtitle)
        assertEquals(0L, state.savingsSettledCents)
        assertEquals(200_000L, state.netWorthCents)
    }

    private val prefs get() = context.getSharedPreferences("quietledger_savings_fund", Context.MODE_PRIVATE)

    @Test
    fun damagedHistoryLocksAllWritesUntilValidatedRecovery() {
        val original = SavingsFundStore.applyTransfer(context, 42_000L, "存款🎁", 1000)
        val backup = SavingsFundStore.exportText(context)
        for (bad in listOf("[", "[]", "[{}]", """[{"id":"x","deltaCents":1}]""")) {
            prefs.edit().putString("records_json", bad).commit()
            val before = prefs.all
            assertTrue(SavingsFundStore.snapshot(context).problem != null)
            assertTrue(SavingsFundStore.applyTransfer(context, 1).problem != null)
            assertTrue(SavingsFundStore.calibrateBalance(context, 100).problem != null)
            assertTrue(SavingsFundStore.deleteRecord(context, "x").problem != null)
            assertTrue(runCatching { SavingsFundStore.exportText(context) }.isFailure)
            assertEquals(before, prefs.all)
        }
        val plan = SavingsFundStore.preview(context, backup)
        assertTrue(plan.recovering)
        assertEquals(original, SavingsFundStore.confirm(context, plan))
        assertTrue(prefs.all.keys.any { it.startsWith("damaged_") })
        assertEquals(42001L, SavingsFundStore.applyTransfer(context, 1).balanceCents)
    }

    @Test
    fun fileRoundTripMergesWithoutDuplicatesAndDetectsStalePreview() {
        val a = SavingsFundStore.applyTransfer(context, 10000L, "转入,🎁", 1000)
        SavingsFundStore.calibrateBalance(context, 8000L, "修正", 2000)
        val file = java.io.File.createTempFile("fund", ".json", context.cacheDir)
        val uri = android.net.Uri.fromFile(file)
        val password = java.util.UUID.randomUUID().toString().toCharArray()
        val text = try {
            com.quietledger.app.feature.ledger.ledger.writeSavingsFile(context.contentResolver, uri,
                BackupEncryption.encrypt(SavingsFundStore.exportText(context), password))
            val encrypted = com.quietledger.app.feature.ledger.ledger.readSavingsFile(context.contentResolver, uri)
            BackupEncryption.decrypt(encrypted, password)
        } finally {
            password.fill('\u0000')
            file.delete()
        }
        SavingsFundStore.deleteRecord(context, a.records.single().id)
        val stale = SavingsFundStore.preview(context, text)
        SavingsFundStore.applyTransfer(context, 300, "新记录", 3000)
        assertTrue(runCatching { SavingsFundStore.confirm(context, stale) }.isFailure)
        val fresh = SavingsFundStore.preview(context, "\uFEFF$text")
        assertEquals(1, fresh.added)
        assertEquals(8300L, fresh.balance)
        val restored = SavingsFundStore.confirm(context, fresh)
        assertEquals(listOf("新记录", "修正", "转入,🎁"), restored.records.map { it.note })
        assertEquals(listOf(8300L, 8000L, 10000L), restored.records.map { it.balanceAfterCents })
        assertEquals(0, SavingsFundStore.preview(context, text).added)
    }

    @Test
    fun rejectsConflictsBrokenChecksumsAndOverflowWithoutChangingHistory() {
        SavingsFundStore.applyTransfer(context, 800L, "存入", 1000)
        val text = SavingsFundStore.exportText(context)
        prefs.edit().putString("records_json", prefs.getString("records_json", "")!!.replace("存入", "本机备注")).commit()
        val before = prefs.all
        for (bad in listOf(text, text.replace("存入", "改动"), text + "!", "{}", "[]")) {
            assertTrue(runCatching { SavingsFundStore.preview(context, bad) }.isFailure)
        }
        assertTrue(SavingsFundStore.applyTransfer(context, Long.MAX_VALUE).problem != null)
        assertEquals(before, prefs.all)
    }
}
