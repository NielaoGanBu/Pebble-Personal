package com.quietledger.app.feature.capture

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.service.notification.NotificationListenerService
import androidx.core.content.edit
import com.quietledger.app.feature.settings.CapturePermissions

/** 每次真实断连只排一轮。只持有应用上下文，进程退出即失效。所有入口在主线程串行执行。 */
internal class RebindPlan(
    private val canRetry: () -> Boolean,
    private val request: () -> Unit,
    private val handler: Handler = Handler(Looper.getMainLooper()),
) {
    private val delays = longArrayOf(2_000, 5_000, 15_000)
    private var step = 0
    private var scheduled = false
    private val retry = Runnable {
        scheduled = false
        if (canRetry()) {
            step++
            request()
            if (step in 1 until delays.size && canRetry()) schedule()
        }
    }

    private fun schedule() { scheduled = handler.postDelayed(retry, delays[step]) }

    fun disconnected() {
        if (step == 0 && !scheduled && canRetry()) schedule()
    }

    fun cancel() {
        scheduled = false
        handler.removeCallbacks(retry)
        step = 0
    }
}

internal class ListenerRecovery(context: Context) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("listener_recovery", Context.MODE_PRIVATE)
    private val bootReceiver = ComponentName(app, ListenerBootReceiver::class.java)
    private val plan = RebindPlan(
        canRetry = { reconnect && canRequest() },
        request = { repair() },
    )

    // 双重检查让关闭立即生效，即使厂商拒绝修改组件状态也不会恢复。
    val boot: Boolean get() = prefs.getBoolean("boot", false) && runCatching {
        app.packageManager.getComponentEnabledSetting(bootReceiver) == PackageManager.COMPONENT_ENABLED_STATE_ENABLED
    }.getOrDefault(false)

    fun setBoot(enabled: Boolean): Boolean = runCatching {
        if (!enabled) prefs.edit { putBoolean("boot", false) }
        app.packageManager.setComponentEnabledSetting(bootReceiver,
            if (enabled) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            PackageManager.DONT_KILL_APP)
        if (enabled) prefs.edit { putBoolean("boot", true) }
        boot == enabled
    }.getOrDefault(false)

    var reconnect: Boolean
        get() = prefs.getBoolean("reconnect", false)
        set(value) {
            prefs.edit { putBoolean("reconnect", value) }
            if (!value) plan.cancel()
        }

    var showStatus: Boolean
        get() = prefs.getBoolean("show_status", false)
        set(value) {
            prefs.edit { putBoolean("show_status", value) }
            refresh()
        }

    private fun canRequest() = CapturePermissions.state(app) == CapturePermissions.State.ENABLED_BUT_NOT_RUNNING

    /** true 仅表示系统接口未抛异常，连接结果只看 onListenerConnected。 */
    fun repair(): Boolean = canRequest() && runCatching {
        NotificationListenerService.requestRebind(CapturePermissions.component(app))
    }.isSuccess

    fun onBoot() {
        if (!boot) return
        repair()
        refresh()
    }

    fun connected() {
        plan.cancel()
        CaptureHealthNotifier.setListenerConnected(true)
        CaptureHealthNotifier.clear(app)
        refresh()
    }

    fun disconnected() {
        if (!CaptureHealthNotifier.listenerConnected) return
        CaptureHealthNotifier.setListenerConnected(false)
        plan.disconnected()
        refresh()
        CaptureHealthNotifier.checkOnColdStart(app)
    }

    fun refresh() {
        if (!CapturePermissions.listenerGranted(app)) {
            plan.cancel()
            CaptureHealthNotifier.clear(app)
        }
        CaptureStatus.update(app, showStatus)
    }

    companion object {
        // 监听服务、广播、设置页必须共用同一个取消句柄。
        private var instance: ListenerRecovery? = null
        fun get(context: Context): ListenerRecovery {
            val current = instance
            if (current != null && current.app === context.applicationContext) return current
            return ListenerRecovery(context).also { instance = it }
        }
    }
}

class ListenerBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) ListenerRecovery.get(context).onBoot()
    }
}
