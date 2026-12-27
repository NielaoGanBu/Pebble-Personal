package com.quietledger.app.feature.capture.accessibility

import android.util.Log
import com.quietledger.app.core.engine.campus.CampusAmountParser
import com.quietledger.app.core.engine.campus.CampusBillParser
import com.quietledger.app.core.engine.campus.CampusBillRecord
import com.quietledger.app.core.engine.rpa.RpaAction
import com.quietledger.app.core.engine.rpa.RpaConfig
import com.quietledger.app.core.engine.rpa.RpaEvent
import com.quietledger.app.core.engine.rpa.RpaReason
import com.quietledger.app.core.engine.rpa.RpaScreenScraper
import com.quietledger.app.core.engine.rpa.RpaStateMachine
import com.quietledger.app.core.engine.rpa.RpaStep
import com.quietledger.app.core.model.RpaState

/**
 * 智慧东大 RPA 状态流转与抓屏协调器（纯 Kotlin，不继承 Android Service）。
 *
 * 把状态机驱动、懒加载轮询、跨屏指纹累积与护栏 2 判定从 [CampusAccessibilityService] 剥离出来，
 * 使 Service 本身只保留事件转发与手势派发，协调器可在 JVM 单测中直接用假 [Host] 完整跑通。
 */
class CampusRpaCoordinator(private val host: Host) {

    interface Host {
        fun nowElapsedMs(): Long
        fun schedule(delayMs: Long, block: () -> Unit)
        fun cancelScheduled()
        fun launchTarget(): Boolean
        fun readActiveRootPackage(): String?
        fun readActiveTexts(): List<String>
        fun tryClick(texts: List<String>): Boolean
        fun scrollDown(fraction: Float)
        fun performBack()
        fun notifyUser(message: String)
        fun flushRecords(records: List<CampusBillRecord>, reasonCode: String, onDone: (PatrolResult) -> Unit)
    }

    data class PatrolResult(
        val reason: String,
        val inserted: Int,
        val rechargePending: Int,
        val scraped: Int,
    )

    private val machine = RpaStateMachine()
    private var startedAt = 0L
    private var activeTimeoutMs = RpaConfig.TOTAL_TIMEOUT_MS
    private var seenTarget = false
    private var knownHashes: Set<String> = emptySet()
    private val collected = mutableListOf<CampusBillRecord>()
    private var lastScreenHashes: Set<String> = emptySet()
    private var noAmountStreak = 0
    private var reclickCount = 0

    var onPatrolFinished: ((PatrolResult) -> Unit)? = null

    val currentState: RpaState get() = machine.state
    val isRunning: Boolean get() = machine.isRunning

    fun startPatrol(
        knownHashes: Set<String> = emptySet(),
        timeoutMs: Long = RpaConfig.TOTAL_TIMEOUT_MS,
    ): Boolean {
        if (machine.isRunning) return false
        feed(RpaEvent.Reset)
        this.knownHashes = knownHashes
        this.activeTimeoutMs = timeoutMs.coerceAtLeast(1_000L)
        machine.setTotalTimeoutMs(this.activeTimeoutMs)
        collected.clear()
        lastScreenHashes = emptySet()
        noAmountStreak = 0
        reclickCount = 0
        startedAt = host.nowElapsedMs()
        seenTarget = false
        val started = feed(RpaEvent.Start)
        if (started) tick()
        return started
    }

    fun onUserLeftTarget(): Boolean = feed(RpaEvent.UserLeft)

    fun onAccessibilityEvent(
        packageName: String?,
        isWindowStateChanged: Boolean,
        rootPackage: String?,
        texts: List<String>,
    ) {
        if (packageName != RpaConfig.TARGET_PACKAGE) {
            if (machine.isRunning && seenTarget && packageName != null &&
                !isSystemOverlay(packageName) && isWindowStateChanged
            ) {
                feed(RpaEvent.UserLeft)
            }
            return
        }
        if (!machine.isRunning) return
        if (!RpaConfig.isTargetRoot(rootPackage)) return
        seenTarget = true
        if (RpaConfig.isLoginScreen(texts)) {
            feed(RpaEvent.LoginRequired)
            return
        }
        if (machine.state == RpaState.LAUNCHING && (isWindowStateChanged || texts.isNotEmpty())) {
            feed(RpaEvent.Appeared)
        }
    }

    fun onBackKeyPressed() {
        if (machine.isRunning) feed(RpaEvent.UserLeft)
    }

    private fun tick() {
        if (!machine.isRunning) return
        if (host.nowElapsedMs() - startedAt > activeTimeoutMs) {
            feed(RpaEvent.Timeout)
            return
        }
        val pkg = host.readActiveRootPackage()
        if (machine.state != RpaState.LAUNCHING && pkg != null &&
            pkg != RpaConfig.TARGET_PACKAGE && !isSystemOverlay(pkg)
        ) {
            feed(RpaEvent.UserLeft)
            return
        }
        when (machine.state) {
            RpaState.LAUNCHING -> if (pkg == RpaConfig.TARGET_PACKAGE) {
                seenTarget = true
                feed(RpaEvent.Appeared)
            }
            RpaState.NAVIGATING_TO_ENTRY -> {
                if (host.tryClick(RpaConfig.ENTRY_TEXTS)) {
                    feed(RpaEvent.Appeared)
                } else {
                    val texts = host.readActiveTexts()
                    val alreadyHasBills = texts.any(CampusAmountParser::isAmountNode) &&
                        CampusBillParser.parseNodes(texts).isNotEmpty()
                    val onServicePage = texts.any { t -> RpaConfig.BILL_TEXTS.any(t::contains) }
                    if (alreadyHasBills || onServicePage) {
                        Log.i(TAG, "tick NAVIGATING_TO_ENTRY skip: bills=$alreadyHasBills service=$onServicePage")
                        feed(RpaEvent.Appeared)
                    }
                }
            }
            RpaState.NAVIGATING_TO_BILLS -> {
                val texts = host.readActiveTexts()
                if (texts.any(CampusAmountParser::isAmountNode) && CampusBillParser.parseNodes(texts).isNotEmpty()) {
                    feed(RpaEvent.Appeared)
                } else if (host.tryClick(RpaConfig.BILL_TEXTS)) {
                    feed(RpaEvent.Appeared)
                }
            }
            else -> Unit
        }
        if (machine.isRunning) host.schedule(RpaConfig.POLL_INTERVAL_MS) { tick() }
    }

    private fun feed(event: RpaEvent): Boolean {
        val before = machine.state
        val step = machine.onEvent(event)
        Log.i(TAG, "feed ${event.javaClass.simpleName} : $before -> ${step.state}")
        execute(step)
        return step.actions.isNotEmpty()
    }

    private fun execute(step: RpaStep) {
        for (action in step.actions) when (action) {
            is RpaAction.LaunchTarget -> if (!host.launchTarget()) feed(RpaEvent.UserLeft)
            is RpaAction.ClickEntry -> if (host.tryClick(RpaConfig.ENTRY_TEXTS)) feed(RpaEvent.Appeared)
            is RpaAction.ClickBills -> {
                val texts = host.readActiveTexts()
                val alreadyRendered = texts.any(CampusAmountParser::isAmountNode) &&
                    CampusBillParser.parseNodes(texts).isNotEmpty()
                if (alreadyRendered || host.tryClick(RpaConfig.BILL_TEXTS)) {
                    feed(RpaEvent.Appeared)
                }
            }
            is RpaAction.ScheduleTimeout -> host.schedule(action.afterMs) {
                if (machine.isRunning) feed(RpaEvent.Timeout)
            }
            is RpaAction.SampleStability -> host.schedule(action.intervalMs) { sampleStability() }
            is RpaAction.ScrollDown -> host.scrollDown(action.fraction)
            is RpaAction.ScrapeScreen -> scrapeAfterSettle(action.screenIndex)
            is RpaAction.ReturnToEntry -> {
                host.performBack()
                host.schedule(SETTLE_MS) {
                    if (machine.state == RpaState.RETURNING) feed(RpaEvent.Appeared)
                }
            }
            is RpaAction.ReleaseControl -> {
                startedAt = 0L
                val batch = collected.toList()
                collected.clear()
                val reason = machine.reason?.code ?: RpaReason.COMPLETED.code
                host.flushRecords(batch, reason) { result -> onPatrolFinished?.invoke(result) }
            }
            is RpaAction.NotifyUser -> host.notifyUser(action.message)
        }
        if (!machine.isRunning) host.cancelScheduled()
    }

    private fun sampleStability() {
        if (machine.state != RpaState.WAITING_STABLE) return
        if (host.nowElapsedMs() - startedAt > activeTimeoutMs) {
            feed(RpaEvent.Timeout)
            return
        }
        val texts = host.readActiveTexts()
        if (RpaConfig.isLoginScreen(texts)) {
            feed(RpaEvent.LoginRequired)
            return
        }
        val amountHits = texts.count(CampusAmountParser::isAmountNode)
        val stillLoading = texts.any { t -> LOADING_WORDS.any(t::contains) }
        if (stillLoading && amountHits < RpaConfig.MIN_AMOUNT_HITS) {
            host.schedule(RpaConfig.POLL_INTERVAL_MS) { sampleStability() }
            return
        }
        if (amountHits == 0) {
            noAmountStreak++
            if (noAmountStreak >= RECLICK_STREAK && reclickCount < MAX_RECLICK_COUNT &&
                texts.any { t -> RpaConfig.BILL_TEXTS.any(t::contains) }
            ) {
                reclickCount++
                noAmountStreak = 0
                host.tryClick(RpaConfig.BILL_TEXTS)
            }
        } else {
            noAmountStreak = 0
        }
        // 月初少笔交易时整页可能不足 20 个文本节点（例如仅 1 笔消费共 8 个节点）；只要已完整解析出有效流水即视为渲染完成
        val parsedCount = CampusBillParser.parseNodes(texts).size
        val effectiveTextCount = if (amountHits >= RpaConfig.MIN_AMOUNT_HITS && parsedCount > 0) {
            maxOf(texts.size, RpaConfig.MIN_TEXT_NODES)
        } else {
            texts.size
        }
        Log.i(TAG, "sampleStability: texts=${texts.size} amountHits=$amountHits parsed=$parsedCount stillLoading=$stillLoading")
        feed(RpaEvent.PageStable(effectiveTextCount, amountHits))
    }

    private fun scrapeAfterSettle(screenIndex: Int) {
        val initialDelay = if (screenIndex == 0) SETTLE_MS else SCROLL_SETTLE_MS
        pollScrollAndScrape(screenIndex, attempt = 0, delayMs = initialDelay)
    }

    private fun pollScrollAndScrape(screenIndex: Int, attempt: Int, delayMs: Long) {
        host.schedule(delayMs) {
            if (machine.state != RpaState.SCRAPING) return@schedule
            val texts = host.readActiveTexts()
            val screen = RpaScreenScraper.analyze(texts, knownHashes)
            val currentHashes = screen.records.mapTo(mutableSetOf()) { it.dedupHash }
            val stillLoading = texts.any { t -> LOADING_WORDS.any(t::contains) }
            val reachedEnd = texts.any { t -> END_OF_LIST_WORDS.any(t::contains) }
            val hasNewComparedToPrev = screenIndex == 0 || currentHashes.any { it !in lastScreenHashes }

            if (screenIndex > 0 && !reachedEnd && (stillLoading || !hasNewComparedToPrev) && attempt < MAX_LOAD_POLLS) {
                pollScrollAndScrape(screenIndex, attempt + 1, LOAD_POLL_MS)
                return@schedule
            }
            lastScreenHashes = currentHashes
            val existingInBatch = collected.mapTo(mutableSetOf()) { it.dedupHash }
            collected += screen.records.filter { it.dedupHash !in existingInBatch }
            feed(RpaEvent.ScrapeDone(screen.newRecords, screen.consecutiveKnown))
        }
    }

    fun isSystemOverlay(pkg: String): Boolean =
        SYSTEM_OVERLAY_PACKAGES.any { pkg == it || pkg.startsWith("$it/") }

    companion object {
        private const val TAG = "CampusRpa"
        private const val SETTLE_MS = 350L
        private const val SCROLL_SETTLE_MS = 650L
        private const val LOAD_POLL_MS = 400L
        private const val MAX_LOAD_POLLS = 6
        private const val RECLICK_STREAK = 4
        private const val MAX_RECLICK_COUNT = 2
        private val LOADING_WORDS = listOf("加载中", "正在加载", "刷新中")
        private val END_OF_LIST_WORDS = listOf("没有更多", "已加载全部", "到底了", "暂无更多")
        private val SYSTEM_OVERLAY_PACKAGES = listOf(
            "com.miui.securitycenter",
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            "com.android.systemui",
            "com.miui.home",
            "com.oplus.securitypermission",
            "com.coloros.safecenter",
            "com.vivo.permissionmanager",
            // 指纹/生物识别弹窗：用户正在按指纹，不代表切出了目标 App
            "com.android.biometrics",
            "com.miui.biometrics",
        )
    }
}
