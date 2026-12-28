package com.quietledger.app.core.work

import android.app.NotificationManager
import android.content.Context
import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebStorage
import androidx.core.content.edit
import androidx.work.WorkManager
import java.io.File
import java.security.KeyStore
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** 只在升级后清理已退役的登录数据和任务。不打开账本，不读取凭据，也不影响其他定时任务。 */
internal object OfflineUpgrade {
    private const val WORK = "campus_ecard_webvpn_sync"
    private const val PREFS = "campus_ecard_prefs"
    private const val KEY = "pebble_ecard_cookie_aes"
    private const val CHANNEL = "campus_consume_alert"
    private const val DONE = "retired_login_removed"

    /** 在应用的 IO 协程中执行。各项独立尝试，部分失败时下次冷启动重试。 */
    suspend fun run(
        context: Context,
        cancelWork: (String) -> Unit = { name ->
            WorkManager.getInstance(context).cancelUniqueWork(name).result.get(10, TimeUnit.SECONDS)
        },
        deleteKey: (String) -> Unit = { alias ->
            KeyStore.getInstance("AndroidKeyStore").apply {
                load(null)
                if (containsAlias(alias)) deleteEntry(alias)
            }
        },
        clearSession: suspend () -> Unit = { clearOldWebSession(context) },
    ) {
        val state = context.getSharedPreferences("offline_upgrade_v1", Context.MODE_PRIVATE)
        if (state.getBoolean(DONE, false)) return
        var complete = true
        suspend fun attempt(action: suspend () -> Unit) {
            try {
                action()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                complete = false
                Log.w("OfflineUpgrade", "Will retry local cleanup: ${e.javaClass.simpleName}")
            }
        }
        attempt { check(context.deleteSharedPreferences(PREFS)) }
        attempt { cancelWork(WORK) }
        attempt { deleteKey(KEY) }
        attempt { context.getSystemService(NotificationManager::class.java).deleteNotificationChannel(CHANNEL) }
        attempt { clearSession() }
        if (complete) state.edit { putBoolean(DONE, true) }
    }

    // 旧版只有登录页使用应用私有的网页会话。新装时不初始化网页组件，也不访问外部浏览器。
    private suspend fun clearOldWebSession(context: Context) {
        if (!File(context.dataDir, "app_webview").isDirectory) return
        val cookies = withContext(Dispatchers.Main.immediate) {
            val store = CookieManager.getInstance()
            val completed = withTimeoutOrNull(5_000L) {
                suspendCancellableCoroutine { cont ->
                    store.removeAllCookies { if (cont.isActive) cont.resume(true) }
                }
            }
            check(completed == true)
            store
        }
        cookies.flush()
        withContext(Dispatchers.Main.immediate) { WebStorage.getInstance().deleteAllData() }
    }
}
