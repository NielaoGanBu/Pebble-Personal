package com.quietledger.app.feature.capture

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import com.quietledger.app.MainActivity
import com.quietledger.app.feature.settings.CapturePermissions

/** 普通低打扰通知，只显示最近一次检查结果。不是前台服务，也不在后台轮询。 */
internal object CaptureStatus {
    const val CHANNEL = "capture_status"
    const val ID = 4102
    const val STOP = "com.quietledger.app.STOP_RECOVERY"
    const val DISMISS = "com.quietledger.app.DISMISS_STATUS"
    private const val FLAGS = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT

    fun allowed(context: Context): Boolean = runCatching {
        val manager = context.getSystemService(NotificationManager::class.java)
        (Build.VERSION.SDK_INT < 33 ||
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) &&
            manager.areNotificationsEnabled() &&
            manager.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
    }.getOrDefault(false)

    fun update(context: Context, enabled: Boolean) {
        // 设备拒绝发通知或权限在检查之后撤回时，不能影响正常记账。
        runCatching {
            val manager = context.getSystemService(NotificationManager::class.java)
            if (!enabled || !allowed(context)) {
                manager.cancel(ID)
                return
            }
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, "通知监听状态", NotificationManager.IMPORTANCE_LOW).apply {
                    setShowBadge(false)
                },
            )
            val open = PendingIntent.getActivity(context, ID,
                Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP), FLAGS)
            fun action(name: String) = PendingIntent.getBroadcast(context, ID,
                Intent(context, StopCaptureStatusReceiver::class.java).setAction(name), FLAGS)
            val notification = Notification.Builder(context, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_notify_sync_noanim)
                .setContentTitle("Pebble · 通知监听")
                .setContentText("上次检查 · ${CapturePermissions.state(context).label}")
                .setShowWhen(true)
                .setContentIntent(open)
                .setDeleteIntent(action(DISMISS))
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .setVisibility(Notification.VISIBILITY_SECRET)
                .addAction(Notification.Action.Builder(null, "返回应用", open).build())
                .addAction(Notification.Action.Builder(null, "停止恢复和提示", action(STOP)).build())
                .build()
            manager.notify(ID, notification)
        }
    }
}

class StopCaptureStatusReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != CaptureStatus.STOP && intent.action != CaptureStatus.DISMISS) return
        val recovery = ListenerRecovery.get(context)
        if (intent.action == CaptureStatus.STOP) {
            recovery.reconnect = false
            recovery.setBoot(false)
        }
        // 划掉只关闭本条状态通知。系统权限、短信接收、电池设置均不变。
        recovery.showStatus = false
    }
}
