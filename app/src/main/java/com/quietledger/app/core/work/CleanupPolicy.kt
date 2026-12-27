package com.quietledger.app.core.work

/**
 * SPEC §6「日志防膨胀」的清理判据与周期常量。**纯 Kotlin 无 Android 依赖**，便于 JVM 单测。逐行判据与
 * SQL 删除边界共用同一套阈值：[shouldPurgeSignal] 恒等于 `expiresAt < signalPurgeBefore(now)`，余同理。
 */
object CleanupPolicy {
    const val DAY_MS: Long = 86_400_000L
    /** `pending_signals` 的物理清理扫描周期（SPEC §4.2 第三组时间参数：24h）。 */
    const val SIGNAL_CLEANUP_PERIOD_DAYS: Long = 1L
    /** `raw_capture_events` 保留 30 天（SPEC §6）。 */
    const val RAW_EVENT_RETENTION_MS: Long = 30L * DAY_MS
    /** 过期即删：逻辑过期由 `expiresAt` 承担，24h 只是 Worker 扫描周期，不再二次延后。 */
    fun shouldPurgeSignal(expiresAt: Long, now: Long): Boolean = expiresAt < now
    /** 严格早于 30 天前才删，正好 30 天整保留。 */
    fun shouldPurgeRawEvent(capturedAt: Long, now: Long): Boolean = capturedAt < now - RAW_EVENT_RETENTION_MS
    /** SQL 删除边界，分别与 [shouldPurgeSignal] / [shouldPurgeRawEvent] 逐字等价。 */
    fun signalPurgeBefore(now: Long): Long = now
    fun rawEventPurgeBefore(now: Long): Long = now - RAW_EVENT_RETENTION_MS
}
