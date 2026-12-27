package com.quietledger.app.core.engine.rpa

import com.quietledger.app.core.model.RpaState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** SPEC §3.2：8 态流转无死角，空壳 / 3 屏 / 水位线 / 20 秒 / 登录 / 切出六条护栏全部可测。 */
class RpaStateMachineTest {
    private fun running(): RpaStateMachine = RpaStateMachine().also { assertTrue(it.onEvent(RpaEvent.Start).actions.isNotEmpty()) }
    private fun atBills(): RpaStateMachine = running().also { m ->
        repeat(3) { m.onEvent(RpaEvent.Appeared) }
        assertEquals(RpaState.WAITING_STABLE, m.state)
    }
    private fun atScraping(): RpaStateMachine = atBills().also { it.onEvent(RpaEvent.PageStable(24, 2)) }

    @Test fun testFullHappyPathWalksEveryStateAndReturnsToIdle() {
        val m = RpaStateMachine()
        assertEquals(RpaState.IDLE, m.state)
        val start = m.onEvent(RpaEvent.Start)
        assertEquals(RpaState.LAUNCHING, start.state)
        assertEquals(listOf(RpaAction.LaunchTarget, RpaAction.ScheduleTimeout(RpaConfig.TOTAL_TIMEOUT_MS)), start.actions)
        assertEquals(RpaState.NAVIGATING_TO_ENTRY, m.onEvent(RpaEvent.Appeared).state)
        assertEquals(RpaState.NAVIGATING_TO_BILLS, m.onEvent(RpaEvent.Appeared).state)
        val wait = m.onEvent(RpaEvent.Appeared)
        assertEquals(RpaState.WAITING_STABLE, wait.state)
        assertEquals(listOf(RpaAction.SampleStability(1, 500L)), wait.actions)
        assertEquals(RpaState.SCRAPING, m.onEvent(RpaEvent.PageStable(20, 1)).state)
        val first = m.onEvent(RpaEvent.ScrapeDone(newRecords = 5, consecutiveKnown = 0))
        assertEquals(RpaState.SCRAPING, first.state)
        assertEquals(listOf(RpaAction.ScrollDown(0.7f), RpaAction.ScrapeScreen(1)), first.actions)
        assertEquals(RpaState.SCRAPING, m.onEvent(RpaEvent.ScrapeDone(2, 0)).state)
        val third = m.onEvent(RpaEvent.ScrapeDone(1, 0))
        assertEquals(RpaState.RETURNING, third.state)
        assertEquals(RpaReason.SCREEN_LIMIT, third.reason)
        val done = m.onEvent(RpaEvent.Appeared)
        assertEquals(RpaState.COMPLETED, done.state)
        assertEquals(RpaReason.COMPLETED, done.reason)
        assertTrue(done.actions.contains(RpaAction.ReleaseControl))
        assertFalse(m.isRunning)
        assertEquals("5 + 2 + 1 三屏累计", 8, m.collectedRecords)
        assertEquals(RpaState.IDLE, m.onEvent(RpaEvent.Reset).state)
        assertNull(m.reason)
        assertEquals("RESET 必须清零本轮统计", 0, m.collectedRecords)
    }

    /** 防空壳：文本不足 20 或金额命中 0 都算不稳定，500ms × 6 次后中止并给出 EMPTY_SHELL。 */
    @Test fun testEmptyShellRetriesSixTimesThenAborts() {
        val m = atBills()
        var step = m.onEvent(RpaEvent.PageStable(textNodeCount = 19, amountHits = 3))
        for (attempt in 2..RpaConfig.MAX_STABLE_ATTEMPTS) {
            assertEquals("第 ${attempt - 1} 次轮询后仍在等待稳定", RpaState.WAITING_STABLE, step.state)
            assertEquals(listOf(RpaAction.SampleStability(attempt, RpaConfig.POLL_INTERVAL_MS)), step.actions)
            step = m.onEvent(RpaEvent.PageStable(textNodeCount = 40, amountHits = 0))
        }
        assertEquals(RpaState.ABORTED, step.state)
        assertEquals(RpaReason.EMPTY_SHELL, step.reason)
        assertTrue(step.actions.contains(RpaAction.ReleaseControl))
        assertTrue(step.actions.any { it is RpaAction.NotifyUser && it.message.contains("空壳") })
        assertEquals("30 × 500ms = 15 秒轮询预算", 15_000L, RpaConfig.STABLE_BUDGET_MS)
        assertEquals("单次不达标不得直接中止", RpaState.WAITING_STABLE, atBills().onEvent(RpaEvent.PageStable(19, 3)).state)
    }

    /** 稳定阈值边界含等号：20 个文本节点 + 1 条金额即进入 SCRAPING。 */
    @Test fun testStableAtThresholdEntersScraping() {
        val step = atBills().onEvent(RpaEvent.PageStable(RpaConfig.MIN_TEXT_NODES, RpaConfig.MIN_AMOUNT_HITS))
        assertEquals(RpaState.SCRAPING, step.state); assertEquals(listOf(RpaAction.ScrapeScreen(0)), step.actions)
        assertEquals("滚动步长必须是 0.7 屏高，严禁固定像素", 0.7f, RpaConfig.SCROLL_FRACTION)
        assertEquals(20, RpaConfig.MIN_TEXT_NODES)
    }

    /** 最多 3 屏：第 3 次抓完即回 RETURNING，绝不出现第 4 次滚动。 */
    @Test fun testThreeScreenLimitStopsScrolling() {
        val m = atScraping()
        assertEquals(RpaState.SCRAPING, m.onEvent(RpaEvent.ScrapeDone(4, 0)).state)
        assertEquals(RpaState.SCRAPING, m.onEvent(RpaEvent.ScrapeDone(3, 0)).state)
        val third = m.onEvent(RpaEvent.ScrapeDone(2, 0))
        assertEquals(RpaState.RETURNING, third.state); assertEquals(RpaReason.SCREEN_LIMIT, third.reason)
        assertFalse("满 3 屏后不得再下发滚动动作", third.actions.any { it is RpaAction.ScrollDown })
        assertEquals(9, m.collectedRecords); assertEquals(3, RpaConfig.MAX_SCREENS)
    }

    /** 水位线：整屏都是已入库记录时累计，达到连续 3 条即早停（优先于继续滚动）。 */
    @Test fun testWatermarkThreeConsecutiveKnownStopsEarly() {
        val stop = atScraping().onEvent(RpaEvent.ScrapeDone(newRecords = 0, consecutiveKnown = 3))
        assertEquals(RpaState.RETURNING, stop.state); assertEquals(RpaReason.WATERMARK_REACHED, stop.reason)
        assertTrue(stop.actions.any { it is RpaAction.ReturnToEntry })
        val m = atScraping()
        assertEquals("第 1 屏只有 2 条旧记录不得早停", RpaState.SCRAPING, m.onEvent(RpaEvent.ScrapeDone(0, 2)).state)
        assertEquals("第 2 屏累计 3 条旧记录才早停", RpaReason.WATERMARK_REACHED, m.onEvent(RpaEvent.ScrapeDone(0, 1)).reason)
        val fresh = atScraping().onEvent(RpaEvent.ScrapeDone(newRecords = 4, consecutiveKnown = 3))
        assertEquals("出现新记录说明水位线被打断", RpaState.SCRAPING, fresh.state)
        assertEquals(3, RpaConfig.WATERMARK_CONSECUTIVE)
    }

    /** 20 秒护栏：任意进行中状态收到 TIMEOUT 都强制回 IDLE 并释放控制权。 */
    @Test fun testTotalTimeoutForcesIdleFromEveryRunningState() {
        val machines = linkedMapOf(
            RpaState.LAUNCHING to running(),
            RpaState.NAVIGATING_TO_BILLS to running().also { it.onEvent(RpaEvent.Appeared); it.onEvent(RpaEvent.Appeared) },
            RpaState.WAITING_STABLE to atBills(),
            RpaState.SCRAPING to atScraping()
        )
        for ((expected, m) in machines) {
            assertEquals(expected, m.state)
            val step = m.onEvent(RpaEvent.Timeout)
            assertEquals("$expected 超时必须回 IDLE", RpaState.IDLE, step.state)
            assertEquals(RpaReason.TOTAL_TIMEOUT, step.reason)
            assertTrue(step.actions.contains(RpaAction.ReleaseControl)); assertFalse(m.isRunning)
        }
        assertEquals("IDLE 上超时是空操作", emptyList<RpaAction>(), RpaStateMachine().onEvent(RpaEvent.Timeout).actions)
        assertEquals(20_000L, RpaConfig.TOTAL_TIMEOUT_MS)
    }

    /** 登录 / 密码 / 人脸 / 验证码关键词命中立刻安全中止，并提示手动登录。 */
    @Test fun testLoginKeywordsAbortSafely() {
        assertEquals(listOf("登录", "密码", "人脸", "验证码"), RpaConfig.LOGIN_KEYWORDS)
        for (m in listOf(running(), atBills(), atScraping())) {
            val step = m.onEvent(RpaEvent.LoginRequired)
            assertEquals(RpaState.ABORTED, step.state); assertEquals(RpaReason.LOGIN_REQUIRED, step.reason)
            assertTrue(step.actions.any { it is RpaAction.NotifyUser && it.message.contains("手动登录") })
            assertTrue(step.actions.contains(RpaAction.ReleaseControl))
        }
    }

    /** 用户切出目标 App / 按返回键：立即 ABORTED 并释放控制权，且不残留任何滚动动作。 */
    @Test fun testUserLeftReleasesControlImmediately() {
        val m = atScraping()
        val step = m.onEvent(RpaEvent.UserLeft)
        assertEquals(RpaState.ABORTED, step.state); assertEquals(RpaReason.USER_LEFT, step.reason)
        assertEquals(listOf(RpaAction.ReleaseControl, RpaAction.NotifyUser(RpaReason.USER_LEFT.message)), step.actions)
        assertFalse(m.isRunning)
        assertEquals("中止后 RESET 才回 IDLE", RpaState.IDLE, m.onEvent(RpaEvent.Reset).state)
        assertEquals("IDLE 收到切出不改变状态", RpaState.IDLE, RpaStateMachine().onEvent(RpaEvent.UserLeft).state)
        assertEquals("IDLE 收到 APPEARED 不启动巡检", RpaState.IDLE, RpaStateMachine().onEvent(RpaEvent.Appeared).state)
    }

    /** 抓屏统计：按 dedupHash 判新旧，整屏旧记录才把连续命中累计给水位线。 */
    @Test fun testScreenScraperCountsConsecutiveKnown() {
        val texts = listOf(
            "食堂一楼", "创建时间: 2025-12-01 12:00:00\n支付时间: 2025-12-01 12:00:30", "-12.00元",
            "教育超市", "创建时间: 2025-12-01 11:00:00\n支付时间: 2025-12-01 11:00:20", "-8.50元"
        )
        val first = RpaScreenScraper.analyze(texts, emptySet())
        assertEquals(2, first.records.size); assertEquals(2, first.newRecords); assertEquals(0, first.consecutiveKnown)
        val known = first.records.map { it.dedupHash }.toSet()
        val again = RpaScreenScraper.analyze(texts, known)
        assertEquals(0, again.newRecords); assertEquals(2, again.consecutiveKnown)
        val partial = RpaScreenScraper.analyze(texts, setOf(first.records.first().dedupHash))
        assertEquals(1, partial.newRecords); assertEquals(1, partial.consecutiveKnown)
        assertTrue(RpaScreenScraper.analyze(emptyList(), emptySet()).records.isEmpty())
    }
}
