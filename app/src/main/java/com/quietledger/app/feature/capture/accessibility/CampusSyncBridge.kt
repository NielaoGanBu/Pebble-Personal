package com.quietledger.app.feature.capture.accessibility

import com.quietledger.app.core.database.AppDatabase

/**
 * 「同步」按钮到 RPA 服务的唯一入口（阶段 20 观察项 6 的修复点）。
 *
 * 本对象负责三件服务桥接工作：
 * 1. 判定无障碍服务是否已被用户启用——没启用时给出可执行提示，而不是静默无反应；
 * 2. 从 [CampusAccessibilityService.current] 取系统创建的实例并转交「已入库指纹」做水位线；
 * 3. 把巡检结果回传成一个 [Status]；采集层只负责写库，数据变更由 Room Flow 自动推送至界面。
 */
object CampusSyncBridge {

    /** 同步请求的结果：`Started` 表示巡检已在跑，结果稍后经 [CampusAccessibilityService.onPatrolFinished] 回来。 */
    sealed interface Status {
        data object Started : Status
        data object AlreadyRunning : Status
        data object ServiceNotEnabled : Status
        data class Finished(val result: CampusAccessibilityService.PatrolResult) : Status
    }

    /**
     * 触发一次巡检。`onFinished` 只在巡检真正收尾时回调（可能数秒后）。
     * 返回 [Status.ServiceNotEnabled] 时 UI 应引导用户去设置里开无障碍。
     */
    suspend fun start(
        db: AppDatabase,
        onFinished: (CampusAccessibilityService.PatrolResult) -> Unit,
    ): Status {
        val service = CampusAccessibilityService.current ?: return Status.ServiceNotEnabled
        service.onPatrolFinished = onFinished
        val known = runCatching { CampusLedgerWriter.knownHashes(db) }.getOrDefault(emptySet())
        return if (service.startPatrol(known)) Status.Started else Status.AlreadyRunning
    }

    /** 无障碍服务是否在当前进程中已连接（等价于用户已启用且系统已绑定）。 */
    fun isServiceConnected(): Boolean = CampusAccessibilityService.current != null
}
