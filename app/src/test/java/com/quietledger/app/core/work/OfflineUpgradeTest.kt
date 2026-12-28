package com.quietledger.app.core.work

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.Constraints
import androidx.work.NetworkType
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class OfflineUpgradeTest {
    private val app get() = ApplicationProvider.getApplicationContext<Context>()
    private fun prefs(name: String) = app.getSharedPreferences(name, Context.MODE_PRIVATE)
    private val oldPrefs = "campus_ecard_prefs"
    private val oldWork = "campus_ecard_webvpn_sync"

    @Test fun removesOnlyRetiredSecretsWorkAndNotifications() = runBlocking {
        prefs(oldPrefs).edit()
            .putString("webvpn_cookie", "demo")
            .putString("auto_relogin_student_id", "demo")
            .putString("auto_relogin_query_pwd", "enc_v1:fixture")
            .putLong("last_sync_at", 42L).commit()
        prefs("backup_settings").edit().putString("target", "documents").commit()
        val manager = app.getSystemService(NotificationManager::class.java)
        for (id in listOf("campus_consume_alert", "review")) {
            manager.createNotificationChannel(NotificationChannel(id, id, NotificationManager.IMPORTANCE_LOW))
        }
        val calls = mutableListOf<String>()
        repeat(2) {
            OfflineUpgrade.run(app, { calls += it }, { calls += it }, { calls += "session" })
        }
        assertTrue(prefs(oldPrefs).all.isEmpty())
        assertEquals("documents", prefs("backup_settings").getString("target", null))
        assertEquals(listOf(oldWork, "pebble_ecard_cookie_aes", "session"), calls)
        assertNull(manager.getNotificationChannel("campus_consume_alert"))
        assertNotNull(manager.getNotificationChannel("review"))
    }

    @Test fun unavailableKeystoreDoesNotPreventClearingPreferencesOrCancellingWork() = runBlocking {
        prefs(oldPrefs).edit().putString("webvpn_cookie", "demo").commit()
        var attempts = 0
        var cancelled = 0
        var sessions = 0
        repeat(3) {
            OfflineUpgrade.run(app, { cancelled++ }, {
                if (++attempts == 1) throw java.security.KeyStoreException("locked")
            }, { sessions++ })
            assertTrue(prefs(oldPrefs).all.isEmpty())
        }
        assertEquals(2, attempts)
        assertEquals(2, cancelled)
        assertEquals(2, sessions)
    }

    @Test fun interruptedCancellationAndUnavailableWebSessionBothRetry() = runBlocking {
        var tries = 0
        var sessions = 0
        repeat(4) {
            OfflineUpgrade.run(app, {
                if (++tries == 1) throw IllegalStateException("worker not ready")
            }, {}, {
                if (++sessions == 2) throw IllegalStateException("web provider not ready")
            })
        }
        assertEquals(3, tries)
        assertEquals(3, sessions)
    }

    @Test fun firstLaunchWithoutAWebSessionDoesNotCreateOne() = runBlocking {
        val directory = java.io.File(app.dataDir, "app_webview")
        assertFalse(directory.exists())
        OfflineUpgrade.run(app, cancelWork = {}, deleteKey = {})
        assertFalse(directory.exists())
        assertTrue(prefs("offline_upgrade_v1").getBoolean("retired_login_removed", false))
    }

    @Test fun removesTheOldPrivateWebSessionWithoutOpeningTheLoginPage() = runBlocking {
        app.getDir("webview", Context.MODE_PRIVATE)
        val store = android.webkit.CookieManager.getInstance()
        val url = "https://school.example.invalid"
        store.setCookie(url, "example=fixture")
        assertTrue(store.hasCookies())
        OfflineUpgrade.run(app, cancelWork = {}, deleteKey = {})
        assertFalse(store.hasCookies())
        assertTrue(prefs("offline_upgrade_v1").getBoolean("retired_login_removed", false))
    }

    @Test fun nativeWorkManagerOnlyCancelsOldPeriodicWork() = runBlocking {
        val wm = try {
            WorkManager.getInstance(app)
        } catch (_: IllegalStateException) {
            WorkManager.initialize(app, Configuration.Builder().build())
            WorkManager.getInstance(app)
        }
        val local = "fixture-local-maintenance"
        for (name in listOf(oldWork, local)) {
            // 复用本地 Worker 模拟旧任务的名字和联网约束。延时只为保证测试期间不执行任务。
            val constraints = Constraints.Builder()
            if (name == oldWork) constraints.setRequiredNetworkType(NetworkType.CONNECTED)
            val request = PeriodicWorkRequestBuilder<CleanupWorker>(15, TimeUnit.MINUTES)
                .setConstraints(constraints.build()).setInitialDelay(1, TimeUnit.DAYS).build()
            wm.enqueueUniquePeriodicWork(name, ExistingPeriodicWorkPolicy.KEEP, request).result.get(15, TimeUnit.SECONDS)
        }
        fun status(name: String) = wm.getWorkInfosForUniqueWork(name).get(10, TimeUnit.SECONDS).single().state
        assertEquals(WorkInfo.State.ENQUEUED, status(oldWork))
        assertEquals(NetworkType.CONNECTED, wm.getWorkInfosForUniqueWork(oldWork)
            .get(10, TimeUnit.SECONDS).single().constraints.requiredNetworkType)
        OfflineUpgrade.run(app, deleteKey = {}, clearSession = {})
        assertEquals(WorkInfo.State.CANCELLED, status(oldWork))
        assertEquals(WorkInfo.State.ENQUEUED, status(local))
        wm.cancelUniqueWork(local).result.get(10, TimeUnit.SECONDS)
        Unit
    }
}
