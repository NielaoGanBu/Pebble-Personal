package com.quietledger.app.core.work

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.content.edit
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.quietledger.app.MainActivity
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.model.LedgerZone
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.feature.capture.LedgerCaptureBridge
import java.time.Duration
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.util.concurrent.TimeUnit

/**
 * 每晚核对提醒触发延迟纯函数计算：严格按 [LedgerZone] 计算距离下一个提醒时刻的毫秒延迟。
 */
object EveningReviewReminderPolicy {
    val REMINDER_TIME: LocalTime = LocalTime.of(21, 30)

    fun nextTriggerDelayMillis(nowMillis: Long, zone: ZoneId = LedgerZone.current): Long =
        nextTriggerDelayMillis(nowMillis, REMINDER_TIME, zone)

    fun nextTriggerDelayMillis(
        nowMillis: Long,
        reminderTime: LocalTime,
        zone: ZoneId = LedgerZone.current,
    ): Long {
        val nowZoned = Instant.ofEpochMilli(nowMillis).atZone(zone)
        var target = nowZoned.toLocalDate().atTime(reminderTime).atZone(zone)
        if (!target.isAfter(nowZoned)) {
            target = target.plusDays(1)
        }
        return Duration.between(nowZoned, target).toMillis().coerceAtLeast(1_000L)
    }
}

/** 每晚提醒开关与自定义时间持久化（默认开启，默认 21:30）。 */
object EveningReviewReminderStore {
    private const val PREF = "quietledger_reminder_prefs"
    private const val KEY_ENABLED = "evening_review_enabled"
    private const val KEY_HOUR = "evening_review_hour"
    private const val KEY_MINUTE = "evening_review_minute"

    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit { putBoolean(KEY_ENABLED, enabled) }
    }

    fun getReminderTime(context: Context): LocalTime {
        val prefs = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        val hour = prefs.getInt(KEY_HOUR, EveningReviewReminderPolicy.REMINDER_TIME.hour).coerceIn(0, 23)
        val minute = prefs.getInt(KEY_MINUTE, EveningReviewReminderPolicy.REMINDER_TIME.minute).coerceIn(0, 59)
        return LocalTime.of(hour, minute)
    }

    fun setReminderTime(context: Context, hour: Int, minute: Int) {
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit {
            putInt(KEY_HOUR, hour.coerceIn(0, 23))
            putInt(KEY_MINUTE, minute.coerceIn(0, 59))
        }
    }
}

/**
 * 每晚 21:30 低打扰本地提醒 Worker：
 * 仅当 `ReviewStatus.PENDING > 0` 时发送一条本地通知（点击直达收件箱）；`pendingCount == 0` 静默跳过。
 */
class EveningReviewReminderWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val borrowed = LedgerCaptureBridge.databaseOrNull()
        val owned = if (borrowed == null) runCatching { AppDatabase.build(applicationContext) }.getOrNull() else null
        val db = borrowed ?: owned ?: return Result.retry()
        return try {
            if (EveningReviewReminderStore.isEnabled(applicationContext)) {
                if (db.transactionDao().findByReviewStatus(ReviewStatus.PENDING).isNotEmpty()) {
                    sendNotification(applicationContext)
                }
                scheduleNext(applicationContext)
            }
            Result.success()
        } catch (t: Throwable) {
            Log.w(TAG, "evening reminder failed: ${t.javaClass.simpleName}")
            Result.retry()
        } finally {
            runCatching { owned?.close() }
        }
    }

    companion object {
        const val UNIQUE_NAME = "quietledger-evening-review-reminder"
        private const val CHANNEL_ID = "evening_review_reminder"
        private const val NOTIFICATION_ID = 4201
        private const val TAG = "EveningReviewReminder"

        internal fun sendNotification(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                return
            }
            val mgr = context.getSystemService(NotificationManager::class.java) ?: return
            val channel = NotificationChannel(
                CHANNEL_ID,
                "每晚核对提醒",
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = "每晚仅在有待核对账单时提醒"
                setShowBadge(false)
            }
            mgr.createNotificationChannel(channel)

            val intent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra(MainActivity.EXTRA_WIDGET_ROUTE, MainActivity.ROUTE_INBOX)
            }
            val pi = PendingIntent.getActivity(
                context,
                NOTIFICATION_ID,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val notification = Notification.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle("Pebble · 每晚核对提醒")
                .setContentText("打开 Pebble 核对账单")
                .setVisibility(Notification.VISIBILITY_SECRET)
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(pi)
                .build()
            mgr.notify(NOTIFICATION_ID, notification)
        }

        fun request(
            nowMillis: Long = System.currentTimeMillis(),
            reminderTime: LocalTime = EveningReviewReminderPolicy.REMINDER_TIME,
        ): OneTimeWorkRequest {
            val delayMs = EveningReviewReminderPolicy.nextTriggerDelayMillis(nowMillis, reminderTime, LedgerZone.current)
            return OneTimeWorkRequestBuilder<EveningReviewReminderWorker>()
                .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
                .build()
        }

        fun scheduleNext(context: Context, nowMillis: Long = System.currentTimeMillis()) {
            if (!EveningReviewReminderStore.isEnabled(context)) return
            val reminderTime = EveningReviewReminderStore.getReminderTime(context)
            WorkManager.getInstance(context).enqueueUniqueWork(
                UNIQUE_NAME,
                ExistingWorkPolicy.REPLACE,
                request(nowMillis, reminderTime),
            )
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(UNIQUE_NAME)
        }

        fun syncSchedule(context: Context) {
            if (EveningReviewReminderStore.isEnabled(context)) {
                scheduleNext(context)
            } else {
                cancel(context)
            }
        }
    }
}
