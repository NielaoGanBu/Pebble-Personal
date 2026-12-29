package com.quietledger.app.core.work

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import javax.crypto.KeyGenerator

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AutoBackupGrantRegressionTest {
    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private val key = KeyGenerator.getInstance("AES").generateKey()
    private val vault = AutoBackupPasswordVault { key }
    private val original = "content://example.invalid/tree/original"
    private val replacement = "content://example.invalid/tree/second"
    private val held = mutableSetOf(original)
    private var failTake = false
    private var failRelease = false
    private val grants = object : AutoBackupGrants {
        override fun persisted() = held.toSet()
        override fun take(tree: String) {
            held.add(tree)
            if (failTake) error("provider copied $tree")
        }
        override fun release(tree: String) {
            if (failRelease) error("cannot release $tree")
            held.remove(tree)
        }
    }

    private val gateway = object : AutoBackupGateway {
        override fun resolveFolderName(context: Context, treeUriString: String) = "备份"
        override fun verifyWritable(context: Context, treeUriString: String) = treeUriString in held
        override fun writeAndPrune(
            context: Context, treeUriString: String, fileName: String, jsonText: String, retentionCount: Int,
        ): Int = error("Unexpected write")
    }

    @Before fun prepare() {
        AutoBackupStore.clearForTest(app)
        AutoBackupStore.commitSettings(app, AutoBackupConfig(treeUri = original),
            vault.seal("initial phrase".toCharArray()))
    }

    @After fun clear() = AutoBackupStore.clearForTest(app)

    @Test fun partialGrantFailureRollsBackAndCannotExposeProviderDetails() = runBlocking {
        val before = AutoBackupStore.wrappedPassword(app)
        val secret = "replacement phrase".toCharArray()
        failTake = true
        val error = runCatching {
            AutoBackupRunner.saveSettings(app, AutoBackupConfig(treeUri = replacement), secret, gateway, grants, vault)
        }.exceptionOrNull()
        assertEquals(AutoBackupError.SAVE, error?.message)
        assertNull(error?.cause)
        assertTrue(secret.all { it == '\u0000' })
        assertEquals(setOf(original), held)
        assertEquals(original, AutoBackupStore.load(app).treeUri)
        assertEquals(before, AutoBackupStore.wrappedPassword(app))
    }

    @Test fun failedReleaseIsRetriedAfterUnbindingWithoutRestoringPassword() = runBlocking {
        failRelease = true
        val result = AutoBackupRunner.saveSettings(app, AutoBackupConfig(), null, gateway, grants, vault)
        assertEquals(AutoBackupError.RELEASE, result.lastError)
        assertNull(result.treeUri)
        assertNull(AutoBackupStore.wrappedPassword(app))
        failRelease = false
        AutoBackupRunner.reconcilePermissions(app, grants)
        assertTrue(held.isEmpty())
        assertNull(AutoBackupStore.load(app).lastError)
        assertNull(AutoBackupStore.wrappedPassword(app))
    }

    @Test fun savingPausedScheduleCannotSilentlyReuseAnUnavailablePassword() = runBlocking {
        val paused = AutoBackupStore.update(app) { it.copy(lastError = AutoBackupError.PASSWORD_REQUIRED) }
        val result = AutoBackupRunner.saveSettings(app, paused, null, gateway, grants, vault)
        assertNull(AutoBackupStore.wrappedPassword(app))
        assertTrue(!result.enabled && !result.hasPassword)
        assertEquals(setOf(original), held)
    }
}
