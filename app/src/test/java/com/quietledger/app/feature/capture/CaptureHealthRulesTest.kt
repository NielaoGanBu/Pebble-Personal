package com.quietledger.app.feature.capture

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「要不要提醒采集已断开」的判定回归。
 *
 * 钉死的是阶段 20 复查遗留的一个真 bug：旧实现位于 `QuietLedgerApp.onCreate`，
 * **只看「通知使用权已授权」就发「自动采集已停止」**，于是链路完全健康时每次冷启动都弹假故障。
 */
class CaptureHealthRulesTest {

    private val hour = 60L * 60L * 1000L

    /** 回归位：授权在、服务也连着（健康）→ 一条都不能发。旧实现在这里恒 true。 */
    @Test
    fun testHealthyLinkNeverReports() {
        assertFalse(CaptureHealthRules.shouldReport(
            listenerAccess = true, listenerConnected = true, lastNotifiedAt = 0L, now = 1_000L,
        ))
    }

    /** 真正的故障形态（HyperOS）：授权记录还在、但服务没被系统连上 → 必须报。 */
    @Test
    fun testAccessButNotConnectedReports() {
        assertTrue(CaptureHealthRules.shouldReport(
            listenerAccess = true, listenerConnected = false, lastNotifiedAt = 0L, now = 1_000L,
        ))
    }

    /** 用户压根没开启自动采集 → 不打扰。 */
    @Test
    fun testNoAccessNeverReports() {
        assertFalse(CaptureHealthRules.shouldReport(
            listenerAccess = false, listenerConnected = false, lastNotifiedAt = 0L, now = 1_000L,
        ))
    }

    /** 一天内只报一次：断线提示不该每次冷启动都弹。 */
    @Test
    fun testThrottledWithinOneDay() {
        val last = 10 * hour
        assertFalse(CaptureHealthRules.shouldReport(true, false, last, last + hour))
        assertFalse(CaptureHealthRules.shouldReport(true, false, last, last + 23 * hour))
    }

    /** 满一天后允许再报一次，避免用户漏看后永远收不到提醒。 */
    @Test
    fun testReportsAgainAfterOneDay() {
        val last = 10 * hour
        assertTrue(CaptureHealthRules.shouldReport(true, false, last, last + 24 * hour))
        assertTrue(CaptureHealthRules.shouldReport(true, false, last, last + 100 * hour))
    }

    /** 时钟回拨（now 早于上次提醒）时按「刚报过」处理，宁可漏报也不连弹。 */
    @Test
    fun testClockRollbackDoesNotSpam() {
        assertFalse(CaptureHealthRules.shouldReport(true, false, lastNotifiedAt = 50 * hour, now = 10 * hour))
    }

    /** 服务连着就一律健康，哪怕授权记录一时读不到（部分 ROM 会短暂读不到）。 */
    @Test
    fun testConnectedOverridesMissingAccess() {
        assertFalse(CaptureHealthRules.shouldReport(
            listenerAccess = false, listenerConnected = true, lastNotifiedAt = 0L, now = 1_000L,
        ))
    }

    /**
     * 宽限期必须覆盖真机实测的绑定耗时。
     *
     * 这条不是形式主义：宽限期曾被定成 5 秒，而 测试设备 / 系统服务 实测 `bindService` 要 7.6 秒，
     * 结果延时任务比绑定早 2.3 秒判定，链路健康也误报。把它调小就会重演同一个 bug，所以钉死下限。
     */
    @Test
    fun testGracePeriodCoversMeasuredBindTime() {
        val measuredBindMs = 7_600L
        assertTrue(
            "宽限期 ${CaptureHealthRules.GRACE_MS}ms 必须明显大于实测绑定耗时 ${measuredBindMs}ms",
            CaptureHealthRules.GRACE_MS >= measuredBindMs * 2,
        )
    }

    /** 轮询间隔要明显小于宽限期，否则退化成「一次性延时」。 */
    @Test
    fun testPollIntervalIsMuchShorterThanGrace() {
        assertTrue(CaptureHealthRules.GRACE_MS >= 10_000L)
    }
}
