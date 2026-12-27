package com.quietledger.app.core.work

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequest
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.feature.capture.LedgerCaptureBridge
import java.util.concurrent.TimeUnit

/** 一次清理的真实结果；各项计数即 DAO 返回的受影响行数。 */
data class CleanupReport(val purgedSignals: Int, val purgedRawEvents: Int, val purgedReviews: Int)
/** SPEC §6「日志防膨胀」：`pending_signals` 过期即物理删除，原始事件和已处理的核对记录保留 30 天。
 *  阈值唯一来源是 [CleanupPolicy]，本对象只做「取 now → 问策略要边界 → 调 DAO」。 */
object CleanupRunner {
    suspend fun purge(db: AppDatabase, now: Long): CleanupReport = CleanupReport(
        purgedSignals = db.pendingSignalDao().purgeExpired(CleanupPolicy.signalPurgeBefore(now)),
        purgedRawEvents = db.rawCaptureEventDao().purgeOlderThan(CleanupPolicy.rawEventPurgeBefore(now)),
        purgedReviews = db.transactionDao().purgeResolvedReviews(CleanupPolicy.rawEventPurgeBefore(now)),
    )
}
/** 每日一次的清理 Worker：优先复用采集层已注入的 Room 实例，缺失才自建并在 `finally` 关闭；
 *  失败返回 `retry` 交给 WorkManager 退避重试，绝不静默吞掉。 */
class CleanupWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val borrowed = LedgerCaptureBridge.databaseOrNull()
        val owned = if (borrowed == null) runCatching { AppDatabase.build(applicationContext) }.getOrNull() else null
        val db = borrowed ?: owned ?: return retry("数据库不可用")
        return try {
            val r = CleanupRunner.purge(db, System.currentTimeMillis())
            Log.i(TAG, "cleanup purged signals=${r.purgedSignals} rawEvents=${r.purgedRawEvents} reviews=${r.purgedReviews}")
            Result.success()
        } catch (t: Throwable) {
            retry("清理失败 ${t.javaClass.simpleName}")
        } finally { runCatching { owned?.close() } }
    }
    private fun retry(reason: String): Result = Result.retry().also { Log.w(TAG, reason) }
    companion object {
        const val UNIQUE_NAME: String = "quietledger-daily-cleanup"
        /** 每日一次、`KEEP`：已有排期不重置进度，重复调用不叠加任务。 */
        val REPEAT_POLICY: ExistingPeriodicWorkPolicy = ExistingPeriodicWorkPolicy.KEEP
        private const val TAG = "CleanupWorker"
        /** 排程请求：周期来自 [CleanupPolicy]；生产入口由 `LedgerNotificationListener.onCreate` 调用。 */
        fun request(): PeriodicWorkRequest =
            PeriodicWorkRequestBuilder<CleanupWorker>(CleanupPolicy.SIGNAL_CLEANUP_PERIOD_DAYS, TimeUnit.DAYS).build()
        fun schedule(context: Context) {
            val m = WorkManager.getInstance(context)
            schedule { n, p, r -> m.enqueueUniquePeriodicWork(n, p, r) }
        }
        /** 可注入入口：单测用记录器替换 `WorkManager`，断言排程参数无需全局单例。 */
        fun schedule(enqueue: (String, ExistingPeriodicWorkPolicy, PeriodicWorkRequest) -> Unit) =
            enqueue(UNIQUE_NAME, REPEAT_POLICY, request())
    }
}
