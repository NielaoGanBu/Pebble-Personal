package com.quietledger.app.feature.capture

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.edit
import com.quietledger.app.MainActivity
import com.quietledger.app.R

/**
 * 采集链路健康提醒。
 *
 * 真机实测（测试设备 / 系统服务）：通知监听服务会在系统侧静默掉线——
 * 授权记录还在、`ServiceRecord` 也绑着，但不再出现在 `Live notification listeners` 里，
 * 回调从此不触发，用户完全无感地丢账。App 内部无法重新拉起被系统解绑的监听器，
 * 只能**告知用户去设置里重开一次**，因此这条通知是必要的，而不是装饰。
 *
 * 设计约束：
 * - 只在「本应能采集但链路断了」且「用户已授权通知监听」时才发，避免未授权就骚扰；
 * - 同一状态不重复提醒：用 [NotificationManager] 的固定 id + `setOnlyAlertOnce`；
 * - 通知内容不含任何账目或商户信息（SPEC §2 脱敏约定）。
 */
object CaptureHealthNotifier {

    private const val CHANNEL_ID = "capture_health"
    private const val NOTIFICATION_ID = 4101

    /**
     * 通知监听在 onListenerConnected 后才算连通，断开或销毁时清除标记。
     *
     * 这是判断「链路断了」的唯一可靠信号：`enabled_notification_listeners` 只能证明**授权记录还在**，
     * 而 HyperOS 的故障形态恰恰是「记录还在、服务被解绑」，只看授权会把断线判成健康。
     */
    @Volatile
    var listenerConnected: Boolean = false
        private set

    /** 由 [LedgerNotificationListener] 的生命周期回调维护，其它地方不要写。 */
    internal fun setListenerConnected(connected: Boolean) { listenerConnected = connected }

    /**
     * 已知限制：HyperOS 如果在**本进程存活期间**静默解绑服务且没回调 `onDestroy`，这个标记会停在 `true`，
     * 本次进程内就检测不到。能被检测到的是「下次冷启动」——那时是新进程、标记为 `false`。
     * 这与真机实测的故障表现一致（重新授权后能工作一次、随后掉线，用户下次开 App 时才看到提醒）。
     */

    /** 权限未授予时静默跳过——不得因为「发不出通知」而崩溃或阻塞采集。 */
    fun notifyListenerStopped(context: Context) {
        val now = System.currentTimeMillis()
        // 只有真发出去了才记时刻：发不出去（权限没给）却记了，等于把下次提醒也一起吞掉。
        if (send(context, healthText(context, R.string.capture_health_title_off, R.string.capture_health_body_off))) {
            markNotified(context, now)
        }
    }

    /**
     * 冷启动体检：授权还在、但本进程内监听服务没被系统连上 → 判定链路断了，提醒一次。
     *
     * **为什么要轮询而不是一次性延时**：真机实测（测试设备 / 系统服务）`bindService` 耗时 7.6 秒，
     * 且不同机型差异大。一次性延时无论定多少都可能两头不讨好——定短了误报，定长了用户等太久。
     * 这里改成每秒看一次：**服务一被连上就立刻按健康处理并退出**（正常机型几百毫秒到几秒内结束），
     * 只有一直等到 [CaptureHealthRules.GRACE_MS] 仍没连上才判故障。
     */
    fun checkOnColdStart(context: Context, graceMs: Long = CaptureHealthRules.GRACE_MS) {
        val app = context.applicationContext
        val handler = Handler(Looper.getMainLooper())
        val deadline = System.currentTimeMillis() + graceMs
        val task = object : Runnable {
            override fun run() {
                // 服务连上了 = 链路健康，什么都不用做（服务自己会 clear 掉旧提醒）。
                if (listenerConnected) return
                if (System.currentTimeMillis() < deadline) {
                    handler.postDelayed(this, POLL_INTERVAL_MS)
                    return
                }
                runCatching {
                    if (CaptureHealthRules.shouldReport(
                            listenerAccess = hasListenerAccess(app),
                            listenerConnected = listenerConnected,
                            lastNotifiedAt = lastNotifiedAt(app),
                            now = System.currentTimeMillis(),
                        )
                    ) notifyListenerStopped(app)
                }.onFailure { Log.w(TAG, "cold start check failed: ${it.javaClass.simpleName}") }
            }
        }
        handler.postDelayed(task, POLL_INTERVAL_MS)
    }

    /** 链路恢复：撤掉提醒，避免用户点开发现已经好了。 */
    fun clear(context: Context) {
        runCatching { manager(context).cancel(NOTIFICATION_ID) }
    }

    /**
     * 上次提醒时刻（节流用）。用 `SharedPreferences` 而不是内存变量：冷启动是**跨进程**的，
     * 记在内存里等于每次启动都是「从没提醒过」，节流就失效了。
     */
    private fun lastNotifiedAt(context: Context): Long = runCatching {
        prefs(context).getLong(KEY_LAST_NOTIFIED_AT, 0L)
    }.getOrDefault(0L)

    private fun markNotified(context: Context, at: Long) {
        runCatching { prefs(context).edit { putLong(KEY_LAST_NOTIFIED_AT, at) } }
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** 通知监听是否已授权（设置里的「通知使用权」）。复用 ComponentName 解析以兼容短类名格式。 */
    fun hasListenerAccess(context: Context): Boolean =
        com.quietledger.app.feature.settings.CapturePermissions.isListenerEnabled(context)

    private fun healthText(context: Context, titleRes: Int, bodyRes: Int): Pair<String, String> =
        context.getString(titleRes) to context.getString(bodyRes)

    /**
     * 真正发出提醒。
     *
     * @return `true` = 已 `notify`，调用方据此记节流时刻；`false` = 没发（无 POST_NOTIFICATIONS 权限、
     *   或 `notify` 抛异常），此时**不能**记节流时刻，否则会把下一次真正的提醒一起吞掉。
     */
    private fun send(context: Context, text: Pair<String, String>): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        val manager = manager(context)
        ensureChannel(manager)
        // 文案说「点这里到设置里重新打开」，那就必须真的把用户送到通知使用权页面。
        // 只开 App 首页会让用户在设置里自己翻，等于文案骗人（`Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS`
        // 是系统公开入口，所有 ROM 都能落到对应页；万一某 ROM 没有该页则退回 App 首页，不许坠死）。
        val target = Intent(android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val open = PendingIntent.getActivity(
            context, 0,
            target.takeIf { it.resolveActivity(context.packageManager) != null }
                ?: Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        // minSdk = 26（`Build.VERSION_CODES.O`），带 channel 的构造永远可用，不做版本分支。
        val notification = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync_noanim)
            .setContentTitle(text.first)
            .setContentText(text.second)
            .setStyle(Notification.BigTextStyle().bigText(text.second))
            .setVisibility(Notification.VISIBILITY_SECRET)
            .setContentIntent(open)
            .setAutoCancel(true)
            // 同一状态只响一次，避免每次进程重启都打扰。
            .setOnlyAlertOnce(true)
            .build()
        return runCatching { manager.notify(NOTIFICATION_ID, notification) }
            .onFailure { Log.w(TAG, "health notify failed: ${it.javaClass.simpleName}") }
            .isSuccess
    }

    private fun ensureChannel(manager: NotificationManager) {
        // 同上：minSdk 26 恒 >= O，无需 SDK_INT 判断。
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            // LOW：这是状态提示而非提醒，不该响铃打断。
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_LOW).apply {
                    setShowBadge(false)
                },
            )
        }
    }

    private fun manager(context: Context): NotificationManager =
        context.getSystemService(NotificationManager::class.java)

    private const val CHANNEL_NAME = "采集状态"
    private const val TAG = "CaptureHealth"
    private const val PREFS_NAME = "capture_health"
    private const val KEY_LAST_NOTIFIED_AT = "last_notified_at"

    /** 轮询间隔：一秒一次。正常机型几秒内就能命中 `listenerConnected`，对电量无感。 */
    private const val POLL_INTERVAL_MS = 1_000L
}
