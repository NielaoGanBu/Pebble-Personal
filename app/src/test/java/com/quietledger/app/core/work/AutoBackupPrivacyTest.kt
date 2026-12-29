package com.quietledger.app.core.work

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.feature.settings.autoBackupRowSummary
import javax.crypto.KeyGenerator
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AutoBackupPrivacyTest {
    private lateinit var app: Application
    private lateinit var db: AppDatabase
    private val key = KeyGenerator.getInstance("AES").generateKey()
    private val vault = AutoBackupPasswordVault { key }
    private val old = "content://files/tree/old"
    private val selected = "content://files/tree/selected"
    private val secret = "仅测试-Backup-2026"
    private val sensitive = "content://files/tree/PrivateDirectory?secret=123456"
    private val draft = AutoBackupConfig(enabled = true, treeUri = selected)
    private val grants = TestGrants()
    private val gateway = TestGateway()

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        AutoBackupStore.clearForTest(app)
        db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).build()
    }

    @After
    fun tearDown() {
        db.close()
        AutoBackupStore.clearForTest(app)
    }

    @Test
    fun legacyConfigurationPausesBeforeAnyReadOrWriteAndScrubsOldErrors() = runBlocking {
        val prefs = app.getSharedPreferences("quietledger_auto_backup_prefs", Context.MODE_PRIVATE)
        prefs.edit().putBoolean("enabled", true).putString("tree_uri", old)
            .putLong("next_scheduled_at", 1L).putString("last_error", sensitive).commit()
        val config = AutoBackupStore.load(app)
        assertFalse(config.enabled)
        assertFalse(config.hasPassword)
        assertEquals(0L, config.nextScheduledAt)
        assertEquals(old, config.treeUri)
        assertEquals(AutoBackupError.PASSWORD_REQUIRED, config.lastError)
        assertEquals("请设口令", autoBackupRowSummary(config).second)
        assertFalse(prefs.all.toString().contains(sensitive))
        assertEquals(AutoBackupRunResult.Skipped, AutoBackupRunner.runScheduled(app, db, gateway = gateway))
        assertEquals(AutoBackupRunResult.Skipped, AutoBackupRunner.runIfOverdue(app, db, gateway = gateway))
        val immediate = AutoBackupRunner.runNow(app, db, gateway = gateway) as AutoBackupRunResult.Failure
        assertEquals(AutoBackupError.PASSWORD_REQUIRED, immediate.reason)
        assertEquals(0, gateway.accesses)
        assertTrue(runCatching { save(draft, null) }.isFailure)
        assertTrue(grants.held.isEmpty())
    }

    @Test
    fun changingOrUnbindingDirectoryReleasesOnlyObsoleteTreesAndClearsPassword() = runBlocking {
        val password = secret.toCharArray()
        save(draft.copy(treeUri = old), password)
        assertTrue(password.all { it == '\u0000' })
        val wrapped = requireNotNull(AutoBackupStore.wrappedPassword(app))
        assertFalse(wrapped.contains(secret))
        assertTrue(vault.open(wrapped).contentEquals(secret.toCharArray()))
        assertTrue(AutoBackupStore.load(app).hasPassword)
        assertEquals(setOf(old), grants.held)
        gateway.writable = false
        assertTrue(runCatching { save(draft, "new passphrase".toCharArray()) }.isFailure)
        assertEquals(setOf(old), grants.held)
        assertEquals(old, AutoBackupStore.load(app).treeUri)
        assertEquals(wrapped, AutoBackupStore.wrappedPassword(app))
        gateway.writable = true
        save(draft, null)
        assertEquals(setOf(selected), grants.held)
        assertEquals(wrapped, AutoBackupStore.wrappedPassword(app))
        save(draft.copy(enabled = false, treeUri = null), null)
        assertTrue(grants.held.isEmpty())
        assertNull(AutoBackupStore.load(app).treeUri)
        assertNull(AutoBackupStore.wrappedPassword(app))
        assertFalse(AutoBackupStore.load(app).hasPassword)
    }

    @Test
    fun startupReleasesOrphanedTreeGrantsButKeepsCurrentTreeAndSingleDocuments() = runBlocking {
        val resolver = app.contentResolver
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        val file = "content://files/document/invoice"
        val readOnly = "content://files/tree/readOnly"
        for (value in listOf(old, selected, file)) {
            resolver.takePersistableUriPermission(Uri.parse(value), flags)
        }
        resolver.takePersistableUriPermission(Uri.parse(readOnly), Intent.FLAG_GRANT_READ_URI_PERMISSION)
        AutoBackupStore.save(app, draft.copy(enabled = false))
        AutoBackupRunner.reconcilePermissions(app)
        val remaining = resolver.persistedUriPermissions.map { it.uri.toString() }.toSet()
        assertEquals(setOf(file, readOnly, selected), remaining)
    }

    @Test
    fun missingDeviceKeyPausesWithoutRecreatingKeyOrWritingPlaintext() = runBlocking {
        AutoBackupStore.commitSettings(app, draft, vault.seal(secret.toCharArray()))
        val missing = AutoBackupPasswordVault { create ->
            assertFalse(create)
            error(sensitive)
        }
        val result = AutoBackupRunner.runScheduled(app, db, gateway = gateway, vault = missing)
        assertEquals(AutoBackupError.PASSWORD_REQUIRED, (result as AutoBackupRunResult.Failure).reason)
        assertEquals(0, gateway.accesses)
        assertFalse(AutoBackupStore.load(app).enabled)
        assertEquals(0L, AutoBackupStore.load(app).nextScheduledAt)
    }

    @Test
    fun providerExceptionNeverAppearsInNotificationsLogsOrSettings() = runBlocking {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        AutoBackupStore.commitSettings(app, draft, vault.seal(secret.toCharArray()))
        gateway.failWith = sensitive
        val result = AutoBackupRunner.runScheduled(app, db, gateway = gateway, vault = vault)
        assertEquals(AutoBackupError.WRITE, (result as AutoBackupRunResult.Failure).reason)
        assertTrue(result.notified)
        val manager = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val notification = manager.activeNotifications.single { it.id == 4102 }.notification
        assertEquals(Notification.VISIBILITY_PRIVATE, notification.visibility)
        for (field in listOf(Notification.EXTRA_TITLE, Notification.EXTRA_TEXT, Notification.EXTRA_BIG_TEXT)) {
            assertFalse(notification.extras.getCharSequence(field).toString().contains(sensitive))
        }
        assertEquals(AutoBackupError.WRITE, AutoBackupStore.load(app).lastError)
        assertFalse(autoBackupRowSummary(draft.copy(lastError = sensitive)).first.contains(sensitive))
        assertTrue(ShadowLog.getLogsForTag("AutoBackupRunner").none { it.msg.contains(sensitive) || it.throwable != null })
    }

    private suspend fun save(config: AutoBackupConfig, password: CharArray?) =
        AutoBackupRunner.saveSettings(app, config, password, gateway, grants, vault)

    private class TestGrants : AutoBackupGrants {
        val held = mutableSetOf<String>()
        override fun persisted() = held.toSet()
        override fun take(tree: String) { held.add(tree) }
        override fun release(tree: String) { held.remove(tree) }
    }

    private class TestGateway : AutoBackupGateway {
        var writable = true
        var accesses = 0
        var failWith: String? = null
        override fun resolveFolderName(context: Context, treeUriString: String) = "备份"
        override fun verifyWritable(context: Context, treeUriString: String): Boolean {
            accesses++
            failWith?.let { error(it) }
            return writable
        }
        override fun writeAndPrune(
            context: Context, treeUriString: String, fileName: String, jsonText: String, retentionCount: Int,
        ): Int = error("Unexpected write")
    }
}
