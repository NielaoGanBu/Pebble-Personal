package com.quietledger.app

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import android.util.Log
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.work.CleanupWorker
import com.quietledger.app.feature.capture.CaptureHealthNotifier
import com.quietledger.app.feature.capture.LedgerCaptureBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * 手动依赖容器。不使用 Hilt / Koin，进程内唯一的 Room 数据库实例与分类规则
 * 统一在这里初始化并注入 [LedgerCaptureBridge]，避免被任何单个 Service 的生命周期连坐。
 *
 * 历史根因：此前 `LedgerCaptureBridge.install(db)` 只放在 `LedgerNotificationListener.onCreate`，
 * 一旦 HyperOS 把通知监听解绑或杀死，微信/支付宝/云闪付三条无障碍服务拿到 `databaseOrNull() == null`
 * 会静默丢账；同时 UI 四个 ViewModel 各自 `AppDatabase.build`，同进程并存多个 Room 实例。
 */
class QuietLedgerApp : Application() {

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        // 仅接入 Shizuku 管理器，不自动初始化其他特权后端。
        rikka.shizuku.ShizukuProvider.disableAutomaticSuiInitialization()
    }

    /** 标准依赖容器，随进程存活，统一提供 Room 实例与各页面 viewModelFactory。 */
    val container: AppContainer by lazy { AppContainer(applicationContext) }

    /** 进程内唯一 Room 实例，随进程存活，不在任何 Service.onDestroy 中关闭。 */
    val database: AppDatabase get() = container.database

    override fun onCreate() {
        super.onCreate()
        instance = this
        com.quietledger.app.feature.capture.accessibility.SyncTrace.attach(this)
        com.quietledger.app.feature.capture.IngestFailures.attach(this)
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityResumed(activity: Activity) { resumedCount++ }
            override fun onActivityPaused(activity: Activity) { resumedCount = (resumedCount - 1).coerceAtLeast(0) }
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
        // 只撤销旧版的联网任务，保留本地提醒、备份与清理排程。
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            com.quietledger.app.core.work.OfflineUpgrade.run(this@QuietLedgerApp)
        }
        // 统一装配采集桥接与分类规则：确保通知监听掉线时，无障碍旁听与巡检依然有库可写、有规则可分。
        runCatching {
            LedgerCaptureBridge.install(database)
            val rules = assets.open(RULES_ASSET).bufferedReader().use { it.readText() }
            LedgerCaptureBridge.installRules(rules)
        }.onFailure { err ->
            com.quietledger.app.core.engine.classify.CategoryRulesSource.markFailure(
                err.message ?: err.javaClass.simpleName,
            )
            Log.w(TAG, "capture bridge init failed: ${err.javaClass.simpleName}")
        }
        // SPEC §6：每日清理（唯一名 + KEEP，重复调用不叠加），放在 Application 入口确保通知监听掉线也能排程。
        runCatching { CleanupWorker.schedule(this) }
            .onFailure { Log.w(TAG, "cleanup schedule failed: ${it.javaClass.simpleName}") }
        // 每晚 21:30 本地低打扰提醒排程
        runCatching { com.quietledger.app.core.work.EveningReviewReminderWorker.syncSchedule(this) }
            .onFailure { Log.w(TAG, "evening reminder schedule failed: ${it.javaClass.simpleName}") }
        // 主账本自动备份：同步周期排程，并在冷启动时补跑因系统限制错过的计划窗口
        runCatching { com.quietledger.app.core.work.AutoBackupWorker.syncSchedule(this) }
            .onFailure { Log.w(TAG, "auto backup schedule failed: ${it.javaClass.simpleName}") }
        if (com.quietledger.app.core.work.AutoBackupPolicy.isOverdue(
                com.quietledger.app.core.work.AutoBackupStore.load(this),
                System.currentTimeMillis(),
            )
        ) {
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                runCatching {
                    com.quietledger.app.core.work.AutoBackupRunner.runIfOverdue(this@QuietLedgerApp, database)
                }.onFailure { Log.w(TAG, "auto backup overdue failed: ${it.javaClass.simpleName}") }
            }
        }
        // 冷启动时体检一次采集链路：HyperOS 会把通知监听服务静默解绑（见 CaptureHealthNotifier 注释），
        // 授权还在但回调不再触发，用户无感丢账。
        runCatching { CaptureHealthNotifier.checkOnColdStart(this) }
        // 冷启动数据自愈：同协程严格顺序执行——先忽略朝朝宝/招银理财等理财转换行，再降级其余孤儿转账行，
        // 避免两个独立协程竞态导致 +¥ 理财赎回被先翻成 EXPENSE 负号。
        runCatching {
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                val moneyFundHealed = database.transactionDao().healMoneyFundRows()
                if (moneyFundHealed > 0) Log.i(TAG, "healed $moneyFundHealed money fund rows")
                val orphanHealed = database.transactionDao().healOrphanTransfers()
                if (orphanHealed > 0) Log.i(TAG, "healed $orphanHealed orphan transfer rows")
                val campusTitleHealed = database.transactionDao().healCampusMealTitles()
                if (campusTitleHealed > 0) Log.i(TAG, "healed $campusTitleHealed campus meal titles")
                val transferMemoriesCleared = database.ledgerExtrasDao().deleteTransferMerchantMemories()
                if (transferMemoriesCleared > 0) Log.i(TAG, "cleared $transferMemoriesCleared transfer merchant memories")
            }
        }.onFailure { Log.w(TAG, "cold-start heal failed: ${it.javaClass.simpleName}") }
    }

    companion object {
        private const val TAG = "QuietLedgerApp"
        const val RULES_ASSET: String = "rules/categories_v1.json"

        lateinit var instance: QuietLedgerApp
            private set

        @Volatile
        private var resumedCount: Int = 0

        val isForeground: Boolean
            get() = resumedCount > 0

        /** 账本变化时静默异步刷新桌面小组件（测试或未初始化 Application 时安全跳过）。 */
        fun notifyLedgerChanged() {
            if (::instance.isInitialized) {
                com.quietledger.app.feature.widget.LedgerWidgetUpdater.refreshAsync(instance)
            }
        }

        /** 获取应用级 [AppContainer]；测试环境非 QuietLedgerApp 上下文时按当前 appContext 兜底创建。 */
        fun containerOf(context: Context): AppContainer {
            val app = context.applicationContext as? QuietLedgerApp
            return app?.container ?: AppContainer(context.applicationContext)
        }

        /**
         * 进程内共享数据库入口：优先复用 `QuietLedgerApp.database`，其次复用测试注入的
         * [LedgerCaptureBridge.databaseOrNull]，最后才兜底新建（仅供极少数非 QuietLedgerApp 上下文）。
         */
        fun sharedDatabase(context: Context): AppDatabase {
            val app = context.applicationContext as? QuietLedgerApp
            return app?.database
                ?: LedgerCaptureBridge.databaseOrNull()
                ?: AppDatabase.build(context.applicationContext)
        }
    }
}
