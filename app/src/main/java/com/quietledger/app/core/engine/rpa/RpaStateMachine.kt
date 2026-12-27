package com.quietledger.app.core.engine.rpa

import com.quietledger.app.core.engine.campus.CampusBillParser
import com.quietledger.app.core.engine.campus.CampusBillRecord
import com.quietledger.app.core.model.RpaState

/** 一次事件处理的结果：新状态 + 宿主需执行的原子动作 + 可选原因码。 */
data class RpaStep(val state: RpaState, val actions: List<RpaAction>, val reason: RpaReason? = null)

/**
 * SPEC §3.2 的一键巡检状态机，`(state, event) -> (state, actions)` 纯 Kotlin：不依赖 Android、不读时钟、不发手势，
 * 全部判据可单测。流转 `IDLE → LAUNCHING → NAVIGATING_TO_ENTRY → NAVIGATING_TO_BILLS → WAITING_STABLE → SCRAPING
 * → RETURNING → COMPLETED/ABORTED`；终态只由 [RpaEvent.Reset] 复位，[RpaEvent.Timeout] 无条件强制回 `IDLE`。
 */
class RpaStateMachine {
    var state: RpaState = RpaState.IDLE
        private set

    /** 最近一次中止/收尾原因；中途早停原因在 `RETURNING` 时即可读到。 */
    var reason: RpaReason? = null
        private set

    /** 本轮已抓取的新记录条数（宿主落库后自行累加账本）。 */
    var collectedRecords: Int = 0
        private set

    private var waitAttempt = 0
    private var screenIndex = 0
    private var watermarkRun = 0
    private var totalTimeoutMs = RpaConfig.TOTAL_TIMEOUT_MS

    fun setTotalTimeoutMs(timeoutMs: Long) {
        totalTimeoutMs = timeoutMs.coerceAtLeast(1_000L)
    }

    /** 正在占用控制权（尚未交还）。 */
    val isRunning: Boolean
        get() = state != RpaState.IDLE && state != RpaState.COMPLETED && state != RpaState.ABORTED

    fun onEvent(event: RpaEvent): RpaStep {
        // 20 秒总超时优先于一切：任何状态都强制回 IDLE 并释放控制权（SPEC §3.2 护栏 1）。
        if (event == RpaEvent.Timeout) return timeout()
        if (state == RpaState.IDLE && event != RpaEvent.Start) return stay()
        // 护栏 2/3：用户切出、命中登录关键词，立即中止，不再执行任何点击。
        if (event == RpaEvent.UserLeft) return abort(RpaReason.USER_LEFT)
        if (event == RpaEvent.LoginRequired) return abort(RpaReason.LOGIN_REQUIRED)
        return when (state) {
            RpaState.IDLE -> begin()
            RpaState.LAUNCHING -> if (event == RpaEvent.Appeared) go(RpaState.NAVIGATING_TO_ENTRY, RpaAction.ClickEntry) else stay()
            RpaState.NAVIGATING_TO_ENTRY -> if (event == RpaEvent.Appeared) go(RpaState.NAVIGATING_TO_BILLS, RpaAction.ClickBills) else stay()
            RpaState.NAVIGATING_TO_BILLS -> if (event == RpaEvent.Appeared) awaitStable() else stay()
            RpaState.WAITING_STABLE -> if (event is RpaEvent.PageStable) sample(event) else stay()
            RpaState.SCRAPING -> if (event is RpaEvent.ScrapeDone) afterScrape(event) else stay()
            RpaState.RETURNING -> if (event == RpaEvent.Appeared) complete() else stay()
            RpaState.COMPLETED, RpaState.ABORTED -> if (event == RpaEvent.Reset) reset() else stay()
        }
    }

    private fun begin(): RpaStep {
        waitAttempt = 0; screenIndex = 0; watermarkRun = 0; collectedRecords = 0; reason = null
        return apply(RpaState.LAUNCHING, listOf(RpaAction.LaunchTarget, RpaAction.ScheduleTimeout(totalTimeoutMs)))
    }

    /** 进入流水页后立刻发起第 1 次采样；剩余 5 次由 [RpaAction.SampleStability] 驱动。 */
    private fun awaitStable(): RpaStep {
        waitAttempt = 1
        return apply(RpaState.WAITING_STABLE, listOf(RpaAction.SampleStability(1, RpaConfig.POLL_INTERVAL_MS)))
    }

    /** 防空壳：`textNodeCount >= 20` 且金额命中 ≥ 1 才进入 SCRAPING；6 次仍空壳即中止。 */
    private fun sample(page: RpaEvent.PageStable): RpaStep {
        if (page.textNodeCount >= RpaConfig.MIN_TEXT_NODES && page.amountHits >= RpaConfig.MIN_AMOUNT_HITS) {
            screenIndex = 0; watermarkRun = 0
            return apply(RpaState.SCRAPING, listOf(RpaAction.ScrapeScreen(0)))
        }
        waitAttempt++
        if (waitAttempt > RpaConfig.MAX_STABLE_ATTEMPTS) return abort(RpaReason.EMPTY_SHELL)
        return apply(RpaState.WAITING_STABLE, listOf(RpaAction.SampleStability(waitAttempt, RpaConfig.POLL_INTERVAL_MS)))
    }

    /** 每屏抓完：先算水位线，再算 3 屏上限，都不命中才继续 0.7 屏滚动。 */
    private fun afterScrape(done: RpaEvent.ScrapeDone): RpaStep {
        collectedRecords += done.newRecords
        // 本屏出现新记录即打断水位线；整屏都是旧记录才把「连续已入库」延续累计。
        watermarkRun = if (done.newRecords == 0) watermarkRun + done.consecutiveKnown else 0
        screenIndex++
        return when {
            watermarkRun >= RpaConfig.WATERMARK_CONSECUTIVE -> leaveControl(RpaReason.WATERMARK_REACHED)
            screenIndex >= RpaConfig.MAX_SCREENS -> leaveControl(RpaReason.SCREEN_LIMIT)
            else -> apply(RpaState.SCRAPING, listOf(RpaAction.ScrollDown(RpaConfig.SCROLL_FRACTION), RpaAction.ScrapeScreen(screenIndex)))
        }
    }

    private fun leaveControl(why: RpaReason): RpaStep = apply(RpaState.RETURNING, listOf(RpaAction.ReturnToEntry), why)

    private fun complete(): RpaStep =
        apply(RpaState.COMPLETED, listOf(RpaAction.ReleaseControl, RpaAction.NotifyUser(RpaReason.COMPLETED.message)), RpaReason.COMPLETED)

    private fun abort(why: RpaReason): RpaStep =
        apply(RpaState.ABORTED, listOf(RpaAction.ReleaseControl, RpaAction.NotifyUser(why.message)), why)

    private fun timeout(): RpaStep = if (state == RpaState.IDLE) stay() else apply(
        RpaState.IDLE, listOf(RpaAction.ReleaseControl, RpaAction.NotifyUser(RpaReason.TOTAL_TIMEOUT.message)), RpaReason.TOTAL_TIMEOUT
    )

    private fun reset(): RpaStep {
        waitAttempt = 0; screenIndex = 0; watermarkRun = 0; collectedRecords = 0; reason = null
        return apply(RpaState.IDLE, emptyList())
    }

    private fun go(next: RpaState, action: RpaAction): RpaStep = apply(next, listOf(action))

    private fun apply(next: RpaState, actions: List<RpaAction>, why: RpaReason? = reason): RpaStep {
        state = next; reason = why
        return RpaStep(next, actions, why)
    }

    private fun stay(): RpaStep = RpaStep(state, emptyList(), reason)
}

/** 一屏文本流的抓取结果统计：新条数 + 最长「连续已入库」条数（水位线判据）。 */
object RpaScreenScraper {
    data class Screen(val records: List<CampusBillRecord>, val newRecords: Int, val consecutiveKnown: Int)

    fun analyze(texts: List<String>, knownHashes: Set<String>): Screen {
        val records = CampusBillParser.parseNodes(texts)
        var run = 0; var longest = 0
        for (record in records) {
            if (record.dedupHash in knownHashes) { run++; if (run > longest) longest = run } else run = 0
        }
        return Screen(records, records.count { it.dedupHash !in knownHashes }, longest)
    }
}
