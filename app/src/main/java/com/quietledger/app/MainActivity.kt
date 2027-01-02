package com.quietledger.app

import android.Manifest
import android.app.KeyguardManager
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.hardware.biometrics.BiometricManager.Authenticators
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.provider.Settings
import android.view.View
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresApi
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.quietledger.app.core.ui.theme.QuietLedgerTheme
import com.quietledger.app.core.ui.theme.ThemeMode
import com.quietledger.app.core.ui.theme.ThemeModeStore
import com.quietledger.app.core.ui.theme.ThemePreference
import com.quietledger.app.feature.settings.AppVersionBadge
import com.quietledger.app.feature.settings.AppLockScreen
import com.quietledger.app.feature.settings.ReleaseNotesReminder
import com.quietledger.app.feature.settings.ReleaseNotesSheet
import com.quietledger.app.feature.settings.ScreenPrivacyStore
import com.quietledger.app.feature.settings.RecentTaskVisibility
import com.quietledger.app.feature.capture.ListenerRecovery
import java.util.UUID

/**
 * 单 Activity 入口：应用壳（Tab 栏 + 首页）由 [AppRoot] 提供，主题取阶段 14 的令牌层。
 *
 * 验证完成前不装载账本、处理外部路由、弹出版本说明或请求通知权限。
 *
 * 外观：`QuietLedgerTheme` 必须包在 `Surface` 外层，所以外观档位的状态留在本 Activity，
 * 通过 [AppRoot] 透传下去；切换时只改 Compose 状态让整棵树重组，**不重建 Activity**。
 */
class MainActivity : ComponentActivity() {

    private var pendingRoute by mutableStateOf<String?>(null)
    private var pendingRelease by mutableStateOf<AppVersionBadge?>(null)
    private var requestingNotifications by mutableStateOf(false)
    private var checkedNotifications = false
    private val privacy by lazy { ScreenPrivacyStore(this) }
    private var locked by mutableStateOf(false)
    private var lockMessage by mutableStateOf<String?>(null)
    private var needsDeviceLock by mutableStateOf(false)
    private var resumed = false
    private var promptOnResume = false
    private var biometric: CancellationSignal? = null
    private var credential: ActivityResultLauncher<Intent>? = null
    private val privacyListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == ScreenPrivacyStore.PROTECT_SCREEN || key == ScreenPrivacyStore.APP_LOCK) {
            if (!resumed && privacy.appLockEnabled) lockForReturn()
            updateWindowProtection()
        }
    }

    private val requestNotification =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { requestingNotifications = false }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        locked = privacy.appLockEnabled
        promptOnResume = locked
        updateWindowProtection()
        privacy.prefs.registerOnSharedPreferenceChangeListener(privacyListener)
        // 重建时原始 Intent 仍可能带有已处理的小组件入口，只恢复尚未消费的请求。
        pendingRoute = if (savedInstanceState == null) {
            intent?.getStringExtra(EXTRA_WIDGET_ROUTE)
        } else {
            savedInstanceState.getString(STATE_PENDING_ROUTE)
        }
        pendingRelease = ReleaseNotesReminder.forLaunch(this, intent)
        setContent {
            val appContext = applicationContext
            // 初值同步读盘（只是一个字符串），所以首帧就是用户上次选的档位，不会先闪一下系统色。
            var themeMode by remember { mutableStateOf(ThemeModeStore.read(appContext)) }
            // 「是否深色」的唯一换算入口；SYSTEM 档此时才去问 isSystemInDarkTheme()。
            val darkTheme = ThemePreference.isDark(themeMode, isSystemInDarkTheme())
            val stateHolder = rememberSaveableStateHolder()
            QuietLedgerTheme(darkTheme = darkTheme) {
                Surface(modifier = Modifier.fillMaxSize()) {
                    if (locked) {
                        AppLockScreen(
                            message = lockMessage,
                            onUnlock = { requestUnlock() },
                            onCredential = if (canUseBiometrics() && !needsDeviceLock) {
                                { requestUnlock(credentialOnly = true) }
                            } else null,
                            onSecuritySettings = if (needsDeviceLock) {
                                { runCatching { startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS)) }; Unit }
                            } else null,
                        )
                        // 隐藏的旧帧只能在锁屏已经替换账本和弹窗之后恢复显示。
                        SideEffect { setContentVisible(true) }
                        return@Surface
                    }
                    stateHolder.SaveableStateProvider("ledger") {
                        val route = pendingRoute
                        AppRoot(
                            themeMode = themeMode,
                            onSelectThemeMode = { mode: ThemeMode ->
                                themeMode = mode
                                ThemeModeStore.write(appContext, mode)
                            },
                            pendingRoute = route,
                            onConsumedRoute = { if (pendingRoute == route) pendingRoute = null },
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
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(STATE_PENDING_ROUTE, pendingRoute)
        super.onSaveInstanceState(outState)
    }

    override fun onNewIntent(intent: Intent) {
        // singleTop 可能在前台直接收到桌面组件或提醒跳转，不依赖 onStop。
        if (privacy.appLockEnabled && intent.hasExtra(EXTRA_WIDGET_ROUTE)) {
            cancelAuthentication()
            lockForReturn()
            promptOnResume = true
        }
        super.onNewIntent(intent)
        setIntent(intent)
        pendingRelease = ReleaseNotesReminder.forLaunch(this, intent)
        intent.getStringExtra(EXTRA_WIDGET_ROUTE)?.let { pendingRoute = it }
        if (resumed) checkAccess()
    }

    private fun updateWindowProtection() {
        val protect = privacy.protectScreen
        if (protect || locked) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            setRecentsScreenshotEnabled(!protect && !privacy.appLockEnabled)
        }
    }

    private fun setContentVisible(visible: Boolean) {
        findViewById<View>(android.R.id.content)?.visibility = if (visible) View.VISIBLE else View.INVISIBLE
    }

    private fun lockForReturn() {
        if (locked || !privacy.appLockEnabled) return
        setContentVisible(false)
        locked = true
        promptOnResume = true
        updateWindowProtection()
    }

    override fun onPostResume() {
        super.onPostResume()
        resumed = true
        if (RecentTaskVisibility.hidden(this)) RecentTaskVisibility.apply(this, true)
        ListenerRecovery.get(this).refresh()
        // 系统确认页正常结束时，结果在 onResume 前分发。被其他入口顶掉时放弃旧请求。
        credential?.unregister()
        credential = null
        checkAccess()
    }

    private fun checkAccess() {
        if (!locked) {
            if (!checkedNotifications) {
                checkedNotifications = true
                ensureNotificationPermission()
            }
        } else if (promptOnResume) {
            // 必须先消费这一次自动提示。取消、认证错误或系统凭据页自身的暂停都不自动重试。
            promptOnResume = false
            requestUnlock()
        }
    }

    override fun onPause() {
        resumed = false
        if (!requestingNotifications) lockForReturn()
        super.onPause()
    }

    override fun onStop() {
        lockForReturn()
        cancelBiometric()
        // API 26 起，系统锁屏密码由另一个 Activity 验证。不要在这里撤销其结果回调。
        super.onStop()
    }

    override fun onDestroy() {
        privacy.prefs.unregisterOnSharedPreferenceChangeListener(privacyListener)
        cancelAuthentication()
        super.onDestroy()
    }

    private fun cancelBiometric() {
        val current = biometric
        biometric = null
        current?.cancel()
    }

    private fun cancelAuthentication() {
        cancelBiometric()
        credential?.unregister()
        credential = null
    }

    private fun unlock() {
        if (!locked || isFinishing || isDestroyed || privacy.deviceSecure != true) return
        locked = false
        promptOnResume = false
        lockMessage = null
        setContentVisible(true)
        updateWindowProtection()
        if (resumed) checkAccess()
    }

    private fun canUseBiometrics() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
        checkSelfPermission(Manifest.permission.USE_BIOMETRIC) == PackageManager.PERMISSION_GRANTED

    private fun requestUnlock(credentialOnly: Boolean = false) {
        if (!resumed || !locked || biometric != null || credential != null || isFinishing || isDestroyed) return
        needsDeviceLock = privacy.deviceSecure != true
        if (needsDeviceLock) {
            lockMessage = "请先在系统设置中设置锁屏密码，再返回解锁"
            return
        }
        lockMessage = null
        if (!credentialOnly && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && canUseBiometrics()) {
            if (runCatching { promptBiometric() }.isSuccess) return
            cancelBiometric()
        }
        promptCredential()
    }

    @RequiresApi(Build.VERSION_CODES.P)
    private fun promptBiometric() {
        val signal = CancellationSignal()
        biometric = signal
        val builder = BiometricPrompt.Builder(this).setTitle("解锁 Pebble")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            builder.setAllowedAuthenticators(Authenticators.BIOMETRIC_STRONG or Authenticators.DEVICE_CREDENTIAL)
        } else {
            builder.setNegativeButton("使用锁屏密码", mainExecutor) { _, _ ->
                if (biometric === signal) {
                    biometric = null
                    requestUnlock(credentialOnly = true)
                }
            }
        }
        builder.build().authenticate(signal, mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                if (biometric !== signal) return
                biometric = null
                if (resumed) unlock()
            }

            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                if (biometric !== signal) return
                biometric = null
                if (errorCode != BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED &&
                    errorCode != BiometricPrompt.BIOMETRIC_ERROR_CANCELED
                ) requestUnlock(credentialOnly = true)
            }
        })
    }

    @Suppress("DEPRECATION")
    private fun promptCredential() {
        val intent = runCatching {
            getSystemService(KeyguardManager::class.java)?.createConfirmDeviceCredentialIntent(
                "解锁 Pebble", "请验证锁屏密码后查看账本",
            )
        }.getOrNull()
        if (intent != null) {
            // 每次只接受本 Activity 本次发起的系统结果，避免重建或小组件重新进入后复用旧结果。
            val launcher = activityResultRegistry.register(
                "unlock-${UUID.randomUUID()}", ActivityResultContracts.StartActivityForResult(),
            ) { result ->
                credential?.unregister()
                credential = null
                if (result.resultCode == RESULT_OK) unlock()
            }
            credential = launcher
            if (runCatching { launcher.launch(intent) }.isSuccess) return
            cancelAuthentication()
        }
        lockMessage = "无法启动系统验证，请检查锁屏设置后重试"
        needsDeviceLock = true
    }

    /** 仅 Android 13+ 需要运行时申请；低版本该权限默认授予，直接跳过。 */
    private fun ensureNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return
        requestingNotifications = true
        requestNotification.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    companion object {
        private const val STATE_PENDING_ROUTE = "pending_widget_route"
        const val EXTRA_WIDGET_ROUTE = "extra_widget_route"
        const val ROUTE_HOME = "home"
        const val ROUTE_LEDGER = "ledger"
        const val ROUTE_INBOX = "inbox"
        const val ROUTE_MANUAL = "manual_entry"
    }
}
