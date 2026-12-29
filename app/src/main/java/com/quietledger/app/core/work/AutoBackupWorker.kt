package com.quietledger.app.core.work

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.quietledger.app.QuietLedgerApp
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.feature.capture.LedgerCaptureBridge
import kotlinx.coroutines.CancellationException
import java.util.concurrent.TimeUnit

/**
 * 定时自动备份 Worker：使用单次链路排程精确贴合用户设定的时间（HH:mm）与周期。
 */
class AutoBackupWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val borrowed = (applicationContext as? QuietLedgerApp)?.database ?: LedgerCaptureBridge.databaseOrNull()
        val ownDb = if (borrowed == null) AppDatabase.build(applicationContext) else null
        return try {
            val db = borrowed ?: ownDb ?: return Result.success()
            AutoBackupRunner.runScheduled(applicationContext, db)
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Auto backup task failed")
            Result.success()
        } finally {
            ownDb?.close()
        }
    }

    companion object {
        const val WORK_NAME = "quietledger_auto_backup"
        const val TAG = "AutoBackupWorker"

        /** 根据当前开关与下次触发时刻同步 WorkManager 排程。 */
        fun syncSchedule(
            context: Context,
            nowMillis: Long = System.currentTimeMillis(),
        ) {
            val appContext = context.applicationContext
            val config = AutoBackupStore.load(appContext)
            if (!config.enabled || config.treeUri.isNullOrBlank()) {
                runCatching { WorkManager.getInstance(appContext).cancelUniqueWork(WORK_NAME) }
                if (config.nextScheduledAt != 0L) {
                    AutoBackupStore.save(appContext, config.copy(nextScheduledAt = 0L))
                }
                return
            }

            val nextAt = if (config.nextScheduledAt > nowMillis) {
                config.nextScheduledAt
            } else if (AutoBackupPolicy.isOverdue(config, nowMillis)) {
                // 已经到点/逾期：保留原 nextScheduledAt，交由冷启动或回到前台补跑，并安排短暂触发兜底
                config.nextScheduledAt
            } else {
                AutoBackupPolicy.computeNextTriggerAt(nowMillis, config, afterBackupSuccess = false).also {
                    AutoBackupStore.save(appContext, config.copy(nextScheduledAt = it))
                }
            }

            val delayMillis = (nextAt - nowMillis).coerceAtLeast(1_000L)
            val request = OneTimeWorkRequestBuilder<AutoBackupWorker>()
                .setInitialDelay(delayMillis, TimeUnit.MILLISECONDS)
                .addTag(TAG)
                .build()
            runCatching {
                WorkManager.getInstance(appContext).enqueueUniqueWork(
                    WORK_NAME,
                    ExistingWorkPolicy.REPLACE,
                    request,
                )
            }.onFailure {
                Log.w(TAG, "Auto backup scheduling failed")
            }
        }
    }
}
