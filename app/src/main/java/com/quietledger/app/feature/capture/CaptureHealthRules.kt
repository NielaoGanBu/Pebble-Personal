package com.quietledger.app.feature.capture

/**
 * 「要不要提醒用户采集已断开」的纯判定。
 *
 * 这里只放判断、不碰 Android API，因此能在纯 JVM 单测里钉死。三个输入缺一不可：
 *
 * 1. `listenerAccess` —— 设置里「通知使用权」是否仍把本包列为已授权。**未授权一律不提醒**：
 *    用户压根没开启自动采集，此时报「采集已停止」只会变成骚扰。
 * 2. `listenerConnected` —— 本进程内监听服务是否真的被系统连上。**授权在、服务没连上才是故障**，
 *    这正是 HyperOS / MIUI 的实际故障形态；反过来只要服务连着就一定健康，哪怕授权记录一时读不到。
 * 3. `lastNotifiedAt` —— 上次提醒的时刻，用来做节流。
 *
 * 修复的原始缺陷：旧实现在 `Application.onCreate` 里**只看 `listenerAccess` 就发通知**，
 * 于是链路完全健康时每次冷启动都弹一条假故障提醒。
 */
object CaptureHealthRules {

    /** 两次提醒的最小间隔：一天一次。真正断线的用户看得够，健康的用户不会被打扰。 */
    const val NOTIFY_INTERVAL_MS: Long = 24L * 60L * 60L * 1000L

    /**
     * 冷启动后等多久再判定。
     *
     * 20 秒不是拍脑袋：真机实测（测试设备 / 系统服务）`am force-stop` 后重新启动，
     * 进程在 `21:31:19.248` 起来，系统到 `21:31:26.853` 才调 `bindService`——**绑定花了 7.6 秒**。
     * 先前定 5 秒，于是延时任务在 `21:31:24.527` 就判了，比绑定还早 2.3 秒，必然判成「没连上」而误报。
     *
     * 20 秒留出约 2.6 倍余量，覆盖冷启动更慢的机型；同时用户此时通常还在看首页，不算太晚。
     * **不要为了「报得更快」把它调小**——这条阈值是被真机时间线钉死的。
     */
    const val GRACE_MS: Long = 20_000L

    /** @param lastNotifiedAt 上次提醒的 `System.currentTimeMillis()`；从未提醒传 0。 */
    fun shouldReport(listenerAccess: Boolean, listenerConnected: Boolean, lastNotifiedAt: Long, now: Long): Boolean {
        // 服务连着 = 一定健康：授权记录在部分 ROM 上会短暂读不到，不能因此误报。
        if (listenerConnected) return false
        if (!listenerAccess) return false
        if (lastNotifiedAt <= 0L) return true
        // 时钟回拨（now < lastNotifiedAt）时差值算负、不提醒，宁可漏报也不重复轰炸。
        return now - lastNotifiedAt >= NOTIFY_INTERVAL_MS
    }
}
