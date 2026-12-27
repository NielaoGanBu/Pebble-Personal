package com.quietledger.app.core.work

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.quietledger.app.QuietLedgerApp
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.feature.capture.LedgerCaptureBridge
import com.quietledger.app.feature.capture.ecard.CampusEcardCookieStore
import com.quietledger.app.feature.capture.ecard.CampusEcardSyncCoordinator
import java.util.concurrent.TimeUnit

/**
 * 东北大学校园卡 WebVPN 定期后台同步与会话保活 Worker：
 * - 每 30 分钟运行一次（仅在有网络连接时触发）；
 * - 既同步近 3 天新增消费流水 + 发本地通知，也充当 WebVPN 会话心跳；
 * - 若未绑定 Cookie 则静默跳过；若 Cookie 失效则每天最多发 1 次轻提醒引导重新登录。
 */
class CampusEcardSyncWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        if (CampusEcardCookieStore.getCookie(applicationContext) == null) {
            return Result.success()
        }
        val appDb = (applicationContext as? QuietLedgerApp)?.database
            ?: LedgerCaptureBridge.databaseOrNull()
        val ownDb = if (appDb == null) AppDatabase.build(applicationContext) else null
        val db = appDb ?: ownDb!!

        return try {
            when (val outcome = CampusEcardSyncCoordinator.syncWithContext(applicationContext, db)) {
                is CampusEcardSyncCoordinator.SyncOutcome.Success -> Result.success()
                CampusEcardSyncCoordinator.SyncOutcome.Disabled,
                CampusEcardSyncCoordinator.SyncOutcome.NoCookie -> Result.success()
                CampusEcardSyncCoordinator.SyncOutcome.AuthExpired -> {
                    CampusEcardSyncCoordinator.postAuthExpiredNotificationIfAllowed(applicationContext)
                    Result.success()
                }
                is CampusEcardSyncCoordinator.SyncOutcome.InvalidCredentials -> {
                    CampusEcardSyncCoordinator.postAuthExpiredNotificationIfAllowed(
                        context = applicationContext,
                        title = "校园卡查询密码有误",
                        body = outcome.reason,
                    )
                    Result.success()
                }
                is CampusEcardSyncCoordinator.SyncOutcome.NetworkError -> Result.retry()
            }
        } finally {
            ownDb?.close()
        }
    }

    companion object {
        const val WORK_NAME = "campus_ecard_webvpn_sync"

        fun schedule(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val request = PeriodicWorkRequestBuilder<CampusEcardSyncWorker>(15, TimeUnit.MINUTES)
                .setConstraints(constraints)
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                request,
            )
        }
    }
}
