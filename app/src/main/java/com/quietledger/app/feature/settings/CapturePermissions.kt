package com.quietledger.app.feature.settings

import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import com.quietledger.app.feature.capture.BankSms
import com.quietledger.app.feature.capture.CaptureHealthNotifier
import com.quietledger.app.feature.capture.CaptureHealthRules
import com.quietledger.app.feature.capture.LedgerNotificationListener

/** 系统授权和本进程绑定各自检查。通知使用权不影响银行短信。 */
object CapturePermissions {
    enum class State(val label: String) {
        ENABLED("已连接"),
        ENABLED_BUT_NOT_RUNNING("已授权 · 未连接"),
        DISABLED("未授权"),
        UNKNOWN("无法核实授权"),
    }

    private val processStartedElapsedMs = SystemClock.elapsedRealtime()

    fun coldStartRemainingMs(
        nowElapsedMs: Long = SystemClock.elapsedRealtime(),
        startedElapsedMs: Long = processStartedElapsedMs,
    ): Long {
        val elapsed = (nowElapsedMs - startedElapsedMs).coerceAtLeast(0L)
        return (CaptureHealthRules.GRACE_MS - elapsed).coerceAtLeast(0L)
    }

    internal fun component(context: Context) = ComponentName(context, LedgerNotificationListener::class.java)

    // Android 8.0 没有组件级查询接口。只读本用户的列表，不按包名或子串猜测。
    private fun access(context: Context): Boolean? = runCatching {
        val target = component(context)
        if (Build.VERSION.SDK_INT >= 27) {
            context.getSystemService(NotificationManager::class.java)?.isNotificationListenerAccessGranted(target)
        } else {
            Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners")
                .orEmpty().split(':').any { ComponentName.unflattenFromString(it.trim()) == target }
        }
    }.getOrNull().also { granted ->
        // 系统撤权后，旧的连接回调不能在重新授权时复用。查询失败仅显示未知。
        if (granted == false) CaptureHealthNotifier.setListenerConnected(false)
    }

    internal fun listenerGranted(context: Context) = access(context) == true

    fun state(context: Context) = when (access(context)) {
        null -> State.UNKNOWN
        false -> State.DISABLED
        true -> if (CaptureHealthNotifier.listenerConnected) State.ENABLED else State.ENABLED_BUT_NOT_RUNNING
    }

    fun hasAnyEffective(context: Context) = state(context) == State.ENABLED || BankSms.enabled(context)

    /** 手记、导入、仅短信都不需要通知使用权。只在已授权且持续断开时提示修复。 */
    fun warningText(context: Context, withinGrace: Boolean = coldStartRemainingMs() > 0): String? =
        if (!withinGrace && state(context) == State.ENABLED_BUT_NOT_RUNNING)
            "通知已授权但未连接，点此检查或手动重连" else null
}
