package com.quietledger.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.lifecycleScope
import com.quietledger.app.core.ui.theme.QuietLedgerTheme
import com.quietledger.app.core.ui.theme.ThemeMode
import com.quietledger.app.core.ui.theme.ThemeModeStore
import com.quietledger.app.core.ui.theme.ThemePreference
import com.quietledger.app.feature.capture.ecard.CampusEcardSyncCoordinator
import com.quietledger.app.feature.settings.AppVersionBadge
import com.quietledger.app.feature.settings.ReleaseNotesReminder
import com.quietledger.app.feature.settings.ReleaseNotesSheet
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * 单 Activity 入口：应用壳（Tab 栏 + 首页）由 [AppRoot] 提供，主题取阶段 14 的令牌层。
 *
 * 启动时申请 `POST_NOTIFICATIONS`：本 App 不推送营销通知，该权限只用于两件事——
 * 让 HyperOS/MIUI 正确识别本包的「通知」分类从而放行「通知使用权」，以及
 * 「采集已停止」这一条健康提醒（见 CaptureHealthNotifier）。拒绝授权不影响记账与界面。
 *
 * 外观：`QuietLedgerTheme` 必须包在 `Surface` 外层，所以外观档位的状态留在本 Activity，
 * 通过 [AppRoot] 透传下去；切换时只改 Compose 状态让整棵树重组，**不重建 Activity**。
 */
class MainActivity : ComponentActivity() {

    private var pendingRoute by mutableStateOf<String?>(null)
    private var pendingRelease by mutableStateOf<AppVersionBadge?>(null)
    private var requestingNotifications by mutableStateOf(false)

    private val requestNotification =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { requestingNotifications = false }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ensureNotificationPermission()
        pendingRoute = intent?.getStringExtra(EXTRA_WIDGET_ROUTE)
        pendingRelease = ReleaseNotesReminder.forLaunch(this, intent)
        setContent {
            val appContext = applicationContext
            // 初值同步读盘（只是一个字符串），所以首帧就是用户上次选的档位，不会先闪一下系统色。
            var themeMode by remember { mutableStateOf(ThemeModeStore.read(appContext)) }
            // 「是否深色」的唯一换算入口；SYSTEM 档此时才去问 isSystemInDarkTheme()。
            val darkTheme = ThemePreference.isDark(themeMode, isSystemInDarkTheme())
            QuietLedgerTheme(darkTheme = darkTheme) {
                Surface(modifier = Modifier.fillMaxSize()) {
                    AppRoot(
                        themeMode = themeMode,
                        onSelectThemeMode = { mode: ThemeMode ->
                            themeMode = mode
                            ThemeModeStore.write(appContext, mode)
                        },
                        pendingRoute = pendingRoute,
                        onConsumedRoute = { pendingRoute = null },
                    )
                    if (!requestingNotifications) {
                        pendingRelease?.let { release ->
                            ReleaseNotesSheet(startWithHistory = false) {
                                ReleaseNotesReminder.acknowledge(appContext, release)
                                pendingRelease = null
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        pendingRelease = ReleaseNotesReminder.forLaunch(this, intent)
        intent.getStringExtra(EXTRA_WIDGET_ROUTE)?.let { pendingRoute = it }
    }

    override fun onResume() {
        super.onResume()
        val appCtx = applicationContext
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching {
                CampusEcardSyncCoordinator.syncIfStale(
                    context = appCtx,
                    db = QuietLedgerApp.sharedDatabase(appCtx),
                    minIntervalMs = RESUME_SYNC_MIN_INTERVAL_MS,
                )
            }
        }
    }

    /** 仅 Android 13+ 需要运行时申请；低版本该权限默认授予，直接跳过。 */
    private fun ensureNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return
        requestingNotifications = true
        requestNotification.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    companion object {
        private const val RESUME_SYNC_MIN_INTERVAL_MS = 3L * 60_000L
        const val EXTRA_WIDGET_ROUTE = "extra_widget_route"
        const val ROUTE_HOME = "home"
        const val ROUTE_LEDGER = "ledger"
        const val ROUTE_INBOX = "inbox"
        const val ROUTE_MANUAL = "manual_entry"
        const val ROUTE_CAMPUS_LOGIN = "campus_login"
    }
}
