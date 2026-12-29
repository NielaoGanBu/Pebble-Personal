package com.quietledger.app.feature.settings

import android.app.KeyguardManager
import android.content.Context
import androidx.core.content.edit
import com.quietledger.app.feature.widget.LedgerWidgetUpdater

/** 仅本机偏好。解锁结果不能写进偏好、Intent 或 savedInstanceState。 */
internal class ScreenPrivacyStore(private val context: Context) {
    val prefs = context.getSharedPreferences("screen_privacy", Context.MODE_PRIVATE)

    var protectScreen: Boolean
        get() = prefs.getBoolean(PROTECT_SCREEN, true)
        set(value) = prefs.edit { putBoolean(PROTECT_SCREEN, value) }

    // 仅用于检查能否启用或发起验证。验证服务暂时不可用、移除设备密码都不能解锁。
    val deviceSecure: Boolean?
        get() = runCatching { context.getSystemService(KeyguardManager::class.java)?.isDeviceSecure }.getOrNull()

    val appLockEnabled: Boolean
        get() = prefs.getBoolean(APP_LOCK, false)

    fun setAppLock(enabled: Boolean) {
        if (!enabled || deviceSecure == true) prefs.edit { putBoolean(APP_LOCK, enabled) }
    }

    var showWidgetAmounts: Boolean
        get() = prefs.getBoolean("widget_amounts", false)
        set(value) {
            prefs.edit { putBoolean("widget_amounts", value) }
            LedgerWidgetUpdater.onPrivacyChanged(context)
        }

    var showWidgetCount: Boolean
        get() = prefs.getBoolean("widget_count", false)
        set(value) {
            prefs.edit { putBoolean("widget_count", value) }
            LedgerWidgetUpdater.onPrivacyChanged(context)
        }

    companion object {
        const val PROTECT_SCREEN = "protect_screen"
        const val APP_LOCK = "app_lock"
    }
}
