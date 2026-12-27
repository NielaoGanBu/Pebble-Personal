package com.quietledger.app.core.model

/**
 * 时间窗口常量（SPEC §4.1 / §4.2）。
 * 所有比较都用 abs(t1 - t2) 的 UTC 毫秒差，自然日、时区、零点都不参与。
 */
object TimeWindows {

    const val MERGE_WINDOW_MS: Long = 60_000L
    const val SIGNAL_WINDOW_MS: Long = 15_000L
    const val SIGNAL_EXPIRE_MS: Long = 60_000L
    const val TRANSFER_WINDOW_MS: Long = 120_000L
    const val DELAYED_ENRICH_WINDOW_MS: Long = 300_000L
    const val BURST_GUARD_MS: Long = 15_000L
    const val REFUND_WINDOW_DAYS: Int = 30

    private const val MILLIS_PER_DAY: Long = 86_400_000L

    /** 两个时间戳是否落在同一窗口内（含边界）；用差值比较避免 Long 极值相加溢出。 */
    fun within(t1: Long, t2: Long, windowMs: Long): Boolean {
        if (windowMs < 0L) return false
        return if (t1 >= t2) t1 - t2 <= windowMs else t2 - t1 <= windowMs
    }

    /** 退款窗口的毫秒形式，供引擎做区间查询。 */
    fun refundWindowMs(): Long = REFUND_WINDOW_DAYS.toLong() * MILLIS_PER_DAY
}
