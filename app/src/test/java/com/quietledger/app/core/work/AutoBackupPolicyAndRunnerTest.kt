package com.quietledger.app.core.work

import android.content.Context
import android.os.Looper
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.core.backup.BackupEncryption
import com.quietledger.app.core.backup.BackupRepository
import com.quietledger.app.core.backup.RestoreResult
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.entity.TransactionEntity
import com.quietledger.app.core.model.TxType
import com.quietledger.app.core.ui.theme.QuietLedgerTheme
import com.quietledger.app.feature.ledger.home.SavingsFundStore
import com.quietledger.app.feature.settings.AutoBackupSheet
import com.quietledger.app.feature.settings.SettingsContent
import com.quietledger.app.feature.settings.SettingsUiState
import com.quietledger.app.feature.settings.autoBackupRowSummary
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import javax.crypto.KeyGenerator
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
class AutoBackupPolicyAndRunnerTest {

    private lateinit var ctx: Context
    private lateinit var db: AppDatabase
    private lateinit var tempDir: File
    private val testKey = KeyGenerator.getInstance("AES").generateKey()
    private val vault = AutoBackupPasswordVault { testKey }
    private val password = java.util.UUID.randomUUID().toString().toCharArray()
    private val zone: ZoneId = ZoneId.of("Asia/Shanghai")

    private fun ts(y: Int, m: Int, d: Int, h: Int, min: Int, sec: Int = 0): Long =
        LocalDate.of(y, m, d).atTime(h, min, sec).atZone(zone).toInstant().toEpochMilli()

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        AutoBackupStore.clearForTest(ctx)
        db = Room.inMemoryDatabaseBuilder(ctx, AppDatabase::class.java)
            .allowMainThreadQueries()
            .addCallback(AppDatabase.SEED_CALLBACK)
            .build()
        tempDir = Files.createTempDirectory("quietledger-auto-backup-test-").toFile()
    }

    @After
    fun tearDown() {
        AutoBackupStore.clearForTest(ctx)
        db.close()
        tempDir.deleteRecursively()
    }

    @Test
    fun hourlySchedulesAlignToUserAnchorAndAdvanceCleanly() {
        val h3 = AutoBackupConfig(enabled = true, interval = AutoBackupInterval.HOURS_3, hour = 1, minute = 30)
        assertEquals(ts(2026, 12, 18, 10, 30), AutoBackupPolicy.computeNextTriggerAt(ts(2026, 12, 18, 10, 0), h3, false, zone))
        assertEquals(ts(2026, 12, 18, 13, 30), AutoBackupPolicy.computeNextTriggerAt(ts(2026, 12, 18, 10, 30, 5), h3, true, zone))

        val h6 = AutoBackupConfig(enabled = true, interval = AutoBackupInterval.HOURS_6, hour = 3, minute = 0)
        assertEquals(ts(2026, 12, 18, 3, 0), AutoBackupPolicy.computeNextTriggerAt(ts(2026, 12, 18, 1, 0), h6, false, zone))
        assertEquals(ts(2026, 12, 18, 21, 0), AutoBackupPolicy.computeNextTriggerAt(ts(2026, 12, 18, 16, 0), h6, false, zone))

        val h12 = AutoBackupConfig(enabled = true, interval = AutoBackupInterval.HOURS_12, hour = 8, minute = 15)
        assertEquals(ts(2026, 12, 18, 20, 15), AutoBackupPolicy.computeNextTriggerAt(ts(2026, 12, 18, 8, 16), h12, false, zone))
        assertEquals(ts(2026, 12, 19, 8, 15), AutoBackupPolicy.computeNextTriggerAt(ts(2026, 12, 18, 22, 0), h12, false, zone))
    }

    @Test
    fun dailyAndCustomDaysSchedulesRespectAnchorAndStep() {
        val daily = AutoBackupConfig(enabled = true, interval = AutoBackupInterval.DAILY, hour = 21, minute = 30)
        assertEquals(ts(2026, 12, 18, 21, 30), AutoBackupPolicy.computeNextTriggerAt(ts(2026, 12, 18, 14, 0), daily, false, zone))
        assertEquals(ts(2026, 12, 19, 21, 30), AutoBackupPolicy.computeNextTriggerAt(ts(2026, 12, 18, 21, 30, 1), daily, true, zone))

        val every5Days = AutoBackupConfig(enabled = true, interval = AutoBackupInterval.CUSTOM_DAYS, customDays = 5, hour = 23, minute = 0)
        assertEquals(ts(2026, 12, 19, 23, 0), AutoBackupPolicy.computeNextTriggerAt(ts(2026, 12, 18, 23, 10), every5Days, false, zone))
        assertEquals(ts(2026, 12, 23, 23, 0), AutoBackupPolicy.computeNextTriggerAt(ts(2026, 12, 18, 23, 0, 5), every5Days, true, zone))
        // 昨天 23:00 逾期到今天 08:00 补跑后，下一次应落在今天算起第 4 天（即原周期 12-18 后第 5 天：12-23）23:00
        assertEquals(ts(2026, 12, 23, 23, 0), AutoBackupPolicy.computeNextTriggerAt(ts(2026, 12, 19, 8, 0), every5Days, true, zone))
    }

    @Test
    fun filesToPruneKeepsLatestFiveAndIgnoresManualFiles() {
        val candidates = listOf(
            AutoBackupFileMeta("manual", "quietledger-backup.json", 10L),
            AutoBackupFileMeta("other", "export.json", 10L),
            AutoBackupFileMeta("legacy", "quietledger-auto-20261218-000000.json", 0L),
            AutoBackupFileMeta("a1", "quietledger-auto-encrypted-20261218-010000.json", 0L),
            AutoBackupFileMeta("a2", "quietledger-auto-encrypted-20261218-020000.json", 200L),
            AutoBackupFileMeta("a3", "quietledger-auto-encrypted-20261218-030000.json", 0L),
            AutoBackupFileMeta("a4", "quietledger-auto-encrypted-20261218-040000.json", 400L),
            AutoBackupFileMeta("a5", "quietledger-auto-encrypted-20261218-050000.json", 500L),
            AutoBackupFileMeta("a6", "quietledger-auto-encrypted-20261218-060000.json", 0L),
            AutoBackupFileMeta("a7", "quietledger-auto-encrypted-20261218-070000.json", 700L),
        )
        assertEquals(listOf("a2", "a1"), AutoBackupPolicy.filesToPrune(candidates, retentionCount = 5))
        assertTrue(AutoBackupPolicy.filesToPrune(candidates, retentionCount = 0).isEmpty())
    }

    @Test
    fun storeDefaultsToFiveAndPersistsAllFields() {
        val initial = AutoBackupStore.load(ctx)
        assertFalse(initial.enabled)
        assertEquals(AutoBackupRetention.DEFAULT_COUNT, initial.retentionCount)
        assertEquals(AutoBackupInterval.DAILY, initial.interval)

        val saved = AutoBackupStore.commitSettings(
            ctx,
            AutoBackupConfig(
                enabled = true,
                treeUri = "content://com.android.externalstorage.documents/tree/primary%3ABackup",
                folderName = "轻账备份",
                interval = AutoBackupInterval.HOURS_6,
                customDays = 7,
                hour = 4,
                minute = 45,
                retentionCount = 10,
                lastBackupAt = 1_700_000_000_000L,
                nextScheduledAt = 1_700_010_000_000L,
            ),
            vault.seal(password),
        )
        val reloaded = AutoBackupStore.load(ctx)
        assertEquals(saved, reloaded)
    }

    @Test
    fun runnerExportsMainLedgerWithoutSavingsFundAndRotatesFiles() = runBlocking {
        val wx = db.accountDao().findByAccountKey("WECHAT_BALANCE")!!
        db.transactionDao().insert(
            TransactionEntity(
                type = TxType.EXPENSE,
                amountCents = 1_850L,
                effectiveAmountCents = 1_850L,
                accountId = wx.id,
                merchantRaw = "AutoBackup手冲咖啡",
                merchantNormalized = "AutoBackup手冲咖啡",
                itemTitle = "咖啡",
                categoryId = "dining",
                dedupHash = "h_auto_backup_test",
                occurredAt = ts(2026, 12, 18, 9, 30),
                createdAt = ts(2026, 12, 18, 9, 30),
            ),
        )
        // 写入存款基金：验证自动备份严格不备份存款基金
        SavingsFundStore.applyDelta(ctx, 987_654L)

        val manualFile = File(tempDir, "quietledger-backup.json").apply { writeText("{\"manual\":true}") }
        val localGateway = object : AutoBackupGateway {
            override fun resolveFolderName(context: Context, treeUriString: String): String = tempDir.name
            override fun verifyWritable(context: Context, treeUriString: String): Boolean = true
            override fun writeAndPrune(
                context: Context,
                treeUriString: String,
                fileName: String,
                jsonText: String,
                retentionCount: Int,
            ): Int {
                File(tempDir, fileName).writeText(jsonText, Charsets.UTF_8)
                val metas = (tempDir.listFiles() ?: emptyArray())
                    .filter { it.isFile }
                    .map { AutoBackupFileMeta(it, it.name, it.lastModified()) }
                var pruned = 0
                for (victim in AutoBackupPolicy.filesToPrune(metas, retentionCount)) {
                    if (victim.delete()) pruned++
                }
                return pruned
            }
        }

        val start = ts(2026, 12, 18, 3, 0)
        AutoBackupStore.commitSettings(
            ctx,
            AutoBackupConfig(
                enabled = true,
                treeUri = tempDir.toURI().toString(),
                folderName = tempDir.name,
                interval = AutoBackupInterval.HOURS_3,
                hour = 3,
                minute = 0,
                retentionCount = AutoBackupRetention.DEFAULT_COUNT,
                nextScheduledAt = start,
            ),
            vault.seal(password),
        )

        // 先手动执行 1 次，再模拟后续 6 次逾期自动触发 -> 目录最终只保留最近 5 份 auto 备份 + 手动备份
        val manualRes = AutoBackupRunner.runNow(ctx, db, nowMillis = start - 60_000L, gateway = localGateway, vault = vault)
        assertTrue(manualRes is AutoBackupRunResult.Success)
        for (idx in 0 until 6) {
            val currentDue = AutoBackupStore.load(ctx).nextScheduledAt.coerceAtLeast(start) + idx * 1_000L
            val res = AutoBackupRunner.runIfOverdue(ctx, db, nowMillis = currentDue, gateway = localGateway, vault = vault)
            assertTrue("run #$idx should succeed: $res", res is AutoBackupRunResult.Success)
        }

        assertTrue("手动备份文件绝不能被清理", manualFile.exists())
        val autoFiles = tempDir.listFiles()!!
            .filter { AutoBackupPolicy.isAutoBackupFileName(it.name) }
            .sortedBy { it.name }
        assertEquals(5, autoFiles.size)

        val encrypted = autoFiles.last().readText(Charsets.UTF_8)
        assertTrue(BackupEncryption.isEncrypted(encrypted))
        assertFalse(encrypted.contains("AutoBackup手冲咖啡"))
        val newestJson = BackupEncryption.decrypt(encrypted, password)
        assertTrue(newestJson.contains("AutoBackup手冲咖啡"))
        assertFalse("主账本自动备份不应夹带存款基金余额", newestJson.contains("987654"))

        val restoreDb = Room.inMemoryDatabaseBuilder(ctx, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val restored = BackupRepository(restoreDb, ctx.contentResolver).restoreText(newestJson)
            assertTrue(restored is RestoreResult.Restored)
            assertNotNull(restoreDb.transactionDao().findByDedupHash("h_auto_backup_test"))
        } finally {
            restoreDb.close()
        }
        val finalCfg = AutoBackupStore.load(ctx)
        assertNull(finalCfg.lastError)
        assertTrue(finalCfg.lastBackupAt > 0L)
        assertTrue(finalCfg.nextScheduledAt > finalCfg.lastBackupAt)
    }

    @Test
    fun runnerFailureRecordsErrorAdvancesScheduleAndRespectsNotifyCooldown() = runBlocking {
        val failingGateway = object : AutoBackupGateway {
            override fun resolveFolderName(context: Context, treeUriString: String): String = "失效目录"
            override fun verifyWritable(context: Context, treeUriString: String): Boolean = false
            override fun writeAndPrune(
                context: Context,
                treeUriString: String,
                fileName: String,
                jsonText: String,
                retentionCount: Int,
            ): Int {
                throw IllegalStateException("目录授权已失效")
            }
        }
        val now = ts(2026, 12, 18, 12, 0)
        AutoBackupStore.commitSettings(
            ctx,
            AutoBackupConfig(
                enabled = true,
                treeUri = "content://invalid/tree",
                folderName = "失效目录",
                interval = AutoBackupInterval.HOURS_6,
                hour = 3,
                minute = 0,
                nextScheduledAt = now - 30_000L,
            ),
            vault.seal(password),
        )

        val res = AutoBackupRunner.runIfOverdue(ctx, db, nowMillis = now, gateway = failingGateway, vault = vault)
        assertTrue(res is AutoBackupRunResult.Failure)
        val after = AutoBackupStore.load(ctx)
        assertEquals("目录授权已失效", after.lastError)
        assertTrue("失败后应把 nextScheduledAt 推到下一窗口，避免 ON_RESUME 空转死循环", after.nextScheduledAt > now)
        assertFalse(AutoBackupPolicy.isOverdue(after, now + 5_000L))

        val cooldownCfg = after.copy(lastNotifiedFailureAt = now)
        assertFalse(AutoBackupPolicy.shouldNotifyFailure(cooldownCfg, now + 60L * 60_000L))
        assertTrue(AutoBackupPolicy.shouldNotifyFailure(cooldownCfg, now + AutoBackupPolicy.FAILURE_NOTIFY_COOLDOWN_MS))
    }

    @Test
    fun settingsSummaryAndAutoBackupUiRenderCleanlyInLightAndDark() {
        val now = ts(2026, 12, 18, 10, 0)
        val (offSub, offChip) = autoBackupRowSummary(AutoBackupConfig(enabled = false), now, zone)
        assertEquals("未开启", offChip)
        assertTrue(offSub.contains("不含存款基金"))

        val (errSub, errChip) = autoBackupRowSummary(
            AutoBackupConfig(enabled = true, lastError = AutoBackupError.DIRECTORY),
            now,
            zone,
        )
        assertEquals("异常", errChip)
        assertEquals(AutoBackupError.DIRECTORY, errSub)

        val activeCfg = AutoBackupConfig(
            enabled = true,
            treeUri = "content://tree/backup",
            folderName = "轻账备份",
            interval = AutoBackupInterval.HOURS_6,
            hour = 3,
            minute = 0,
            retentionCount = 5,
            nextScheduledAt = ts(2026, 12, 18, 15, 0),
        )
        val (onSub, onChip) = autoBackupRowSummary(activeCfg, now, zone)
        assertEquals("已开启", onChip)
        assertTrue(onSub.contains("每 6 小时") && onSub.contains("留 5份"))

        for (dark in listOf(false, true)) {
            val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
            val activity = controller.get()
            activity.setContent {
                QuietLedgerTheme(darkTheme = dark) {
                    SettingsContent(
                        state = SettingsUiState(autoBackup = activeCfg),
                        onAction = {},
                        onDismissToast = {},
                        onOpenAutoBackup = {},
                    )
                    val sheetCfg = if (dark) {
                        activeCfg.copy(interval = AutoBackupInterval.CUSTOM_DAYS, customDays = 4)
                    } else {
                        activeCfg.copy(interval = AutoBackupInterval.HOURS_3, lastError = "目录授权已失效")
                    }
                    AutoBackupSheet(
                        config = sheetCfg,
                        isRunning = false,
                        onRunNow = {},
                        onSave = { _, _ -> null },
                        onDismiss = {},
                    )
                }
            }
            shadowOf(Looper.getMainLooper()).idle()
            activity.window.decorView.measure(
                View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(2400, View.MeasureSpec.EXACTLY),
            )
            activity.window.decorView.layout(0, 0, 1080, 2400)
            shadowOf(Looper.getMainLooper()).idle()
            controller.pause().stop().destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
        assertTrue(Instant.ofEpochMilli(activeCfg.nextScheduledAt).toEpochMilli() > 0L)
    }
}
