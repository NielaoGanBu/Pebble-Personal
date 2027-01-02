package com.quietledger.app.core.update

import android.content.Context
import androidx.core.content.edit

class UpdatePreferences(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var startupCheckEnabled: Boolean
        get() = prefs.getBoolean(KEY_STARTUP_CHECK, false)
        set(value) = prefs.edit { putBoolean(KEY_STARTUP_CHECK, value) }

    fun shouldCheckOnLaunch(nowMs: Long = System.currentTimeMillis()): Boolean {
        if (!startupCheckEnabled) return false
        val last = prefs.getLong(KEY_LAST_STARTUP_CHECK, 0L)
        return last == 0L || last > nowMs || nowMs - last >= STARTUP_CHECK_INTERVAL_MS
    }

    fun markStartupCheck(nowMs: Long = System.currentTimeMillis()) {
        prefs.edit { putLong(KEY_LAST_STARTUP_CHECK, nowMs) }
    }

    fun shouldPromptFor(versionCode: Long): Boolean =
        versionCode > 0L && prefs.getLong(KEY_LAST_PROMPTED_VERSION, -1L) < versionCode

    fun markPrompted(versionCode: Long) {
        if (shouldPromptFor(versionCode)) prefs.edit { putLong(KEY_LAST_PROMPTED_VERSION, versionCode) }
    }

    companion object {
        const val PREFS_NAME = "update_preferences"
        const val KEY_STARTUP_CHECK = "startup_check_enabled"
        const val KEY_LAST_STARTUP_CHECK = "last_startup_check_at"
        const val KEY_LAST_PROMPTED_VERSION = "last_prompted_version_code"
        const val STARTUP_CHECK_INTERVAL_MS = 24L * 60L * 60L * 1_000L
    }
}
