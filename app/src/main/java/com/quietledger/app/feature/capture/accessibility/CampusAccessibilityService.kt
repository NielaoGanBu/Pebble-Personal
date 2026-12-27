package com.quietledger.app.feature.capture.accessibility

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast
import com.quietledger.app.QuietLedgerApp
import com.quietledger.app.core.engine.campus.CampusBillRecord
import com.quietledger.app.core.engine.rpa.RpaConfig
import com.quietledger.app.feature.capture.LedgerCaptureBridge
import com.quietledger.app.feature.capture.ecard.CampusEcardSyncCoordinator
import com.quietledger.app.feature.ledger.common.QuietToastController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 服务 B（主动 RPA）：智慧东大无障碍宿主。
 *
 * 节点解析与 RPA 状态流转已剥离至纯 Kotlin 协调器 [CampusRpaCoordinator]；
 * 本类仅保留 Android 事件转发、节点树读取、手势派发与协程落库胶水。
 */
class CampusAccessibilityService : AccessibilityService(), CampusRpaCoordinator.Host {

    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val coordinator = CampusRpaCoordinator(this)
    private var lastForegroundPkg: String? = null
    private var exitSyncJob: Job? = null

    /** 手势出口：生产为 [RpaGesture.ServiceDispatcher]，测试可注入假实现。 */
    var gestures: GestureDispatcher? = null

    /** 一次巡检的最终结果，供 UI 侧提示（成功/中止原因 + 入库条数）。 */
    data class PatrolResult(
        val reason: String,
        val inserted: Int,
        val rechargePending: Int,
        val scraped: Int,
    )

    /** 巡检结束回执：宿主只回调结果条数，不把整批记录塞进 UI 层。 */
    var onPatrolFinished: ((PatrolResult) -> Unit)? = null

    init {
        coordinator.onPatrolFinished = { res ->
            val aborted = com.quietledger.app.core.engine.rpa.RpaReason.entries
                .firstOrNull { it.code == res.reason }
                ?.takeIf {
                    it != com.quietledger.app.core.engine.rpa.RpaReason.COMPLETED &&
                        it != com.quietledger.app.core.engine.rpa.RpaReason.WATERMARK_REACHED &&
                        it != com.quietledger.app.core.engine.rpa.RpaReason.SCREEN_LIMIT
                }
            val summary = if (aborted != null && res.inserted == 0 && res.rechargePending == 0) {
                "智慧东大：${aborted.message}"
            } else {
                "智慧东大：同步完成，${CampusLedgerWriter.Outcome(res.inserted, res.rechargePending).summary}"
            }
            if (!WalletSyncCoordinator.isBatchSyncing) {
                val fgPkg = runCatching { activeRoot()?.packageName?.toString() }.getOrNull()
                if (fgPkg != packageName) {
                    WalletSyncCoordinator.bringAppToForeground(this)
                }
                handler.post { QuietToastController.show(summary) }
            }
            onPatrolFinished?.invoke(
                PatrolResult(res.reason, res.inserted, res.rechargePending, res.scraped),
            )
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        if (gestures == null) gestures = RpaGesture.ServiceDispatcher(this)
        current = this
    }

    fun startPatrol(
        knownHashes: Set<String> = emptySet(),
        timeoutMs: Long = RpaConfig.TOTAL_TIMEOUT_MS,
    ): Boolean = coordinator.startPatrol(knownHashes, timeoutMs)

    fun onUserLeftTarget(): Boolean = coordinator.onUserLeftTarget()

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString()
        val isWindowStateChanged = event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        if (isWindowStateChanged && !pkg.isNullOrBlank() && !coordinator.isRunning) {
            handleForegroundExitTransition(pkg)
        }
        val root = if (pkg == RpaConfig.TARGET_PACKAGE && coordinator.isRunning) activeRoot() else null
        val texts = if (root != null && RpaConfig.isTargetRoot(root.packageName?.toString())) {
            labels(root)
        } else {
            emptyList()
        }
        coordinator.onAccessibilityEvent(
            packageName = pkg,
            isWindowStateChanged = isWindowStateChanged,
            rootPackage = root?.packageName?.toString(),
            texts = texts,
        )
    }

    internal fun handleForegroundExitTransition(
        pkg: String,
        targetScope: CoroutineScope = scope,
        delayMs: Long = EXIT_SYNC_DELAY_MS,
        onSync: suspend () -> Unit = {
            val db = LedgerCaptureBridge.databaseOrNull()
                ?: QuietLedgerApp.sharedDatabase(applicationContext)
            CampusEcardSyncCoordinator.syncIfStale(
                context = applicationContext,
                db = db,
                minIntervalMs = EXIT_SYNC_DEBOUNCE_MS,
            )
        },
    ) {
        when (CampusExitTransitionPolicy.evaluate(lastForegroundPkg, pkg, coordinator.isRunning)) {
            CampusExitTransitionPolicy.Decision.IGNORE_TRANSIENT -> return
            CampusExitTransitionPolicy.Decision.CANCEL_PENDING -> {
                exitSyncJob?.cancel()
                exitSyncJob = null
                lastForegroundPkg = pkg
            }
            CampusExitTransitionPolicy.Decision.SCHEDULE_EXIT_SYNC -> {
                exitSyncJob?.cancel()
                exitSyncJob = targetScope.launch {
                    delay(delayMs)
                    onSync()
                }
                lastForegroundPkg = pkg
            }
            CampusExitTransitionPolicy.Decision.UPDATE_ONLY -> {
                lastForegroundPkg = pkg
            }
        }
    }

    internal fun hasPendingExitSyncForTest(): Boolean = exitSyncJob?.isActive == true

    override fun onInterrupt() {
        coordinator.onUserLeftTarget()
    }

    override fun onKeyEvent(event: KeyEvent?): Boolean {
        if (event?.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_DOWN) {
            coordinator.onBackKeyPressed()
        }
        return false
    }

    override fun nowElapsedMs(): Long = SystemClock.elapsedRealtime()

    override fun schedule(delayMs: Long, block: () -> Unit) {
        handler.postDelayed(block, delayMs)
    }

    override fun cancelScheduled() {
        handler.removeCallbacksAndMessages(null)
    }

    override fun launchTarget(): Boolean {
        val intent = packageManager.getLaunchIntentForPackage(RpaConfig.TARGET_PACKAGE)
        if (intent == null) {
            notifyUser("未安装智慧东大（${RpaConfig.TARGET_PACKAGE}），请安装后再同步")
            return false
        }
        return runCatching {
            startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        }.onFailure {
            notifyUser("无法启动智慧东大，请手动打开后再同步")
        }.getOrDefault(false)
    }

    override fun readActiveRootPackage(): String? = activeRoot()?.packageName?.toString()

    override fun readActiveTexts(): List<String> {
        val root = activeRoot()?.takeIf { RpaConfig.isTargetRoot(it.packageName?.toString()) }
        val primary = AccessibilityNodes.collectLabelsWithWindowFallback(
            this, root, MAX_TREE_DEPTH, MAX_TREE_NODES, RpaConfig.TARGET_PACKAGE,
        )
        val extra = webViewRoots(excludeWindowId = root?.windowId)
            .flatMap { runCatching { labels(it) }.getOrDefault(emptyList()) }
        return if (extra.isEmpty()) primary else (primary + extra).distinct()
    }

    override fun tryClick(texts: List<String>): Boolean {
        val root = activeRoot()
        val targetRoot = root?.takeIf { RpaConfig.isTargetRoot(it.packageName?.toString()) }
        val candidates = listOfNotNull(targetRoot) + webViewRoots(excludeWindowId = targetRoot?.windowId)
        if (candidates.isEmpty()) return false
        var hit: AccessibilityNodeInfo? = null
        for (r in candidates) {
            hit = findLabeled(r, texts) ?: continue
            break
        }
        if (hit == null || !hit.isVisibleToUser) return false
        val rect = android.graphics.Rect()
        hit.getBoundsInScreen(rect)
        if (rect.width() <= 0 || rect.height() <= 0) return false
        if (hit.isClickable && hit.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
        val m = resources.displayMetrics
        val target = RpaGesture.targetOf(hit, m.widthPixels, m.heightPixels, CENTER_RATIO, CENTER_RATIO)
        return gestures?.dispatch(RpaGesture.tap(target, m.widthPixels, m.heightPixels)) == true
    }

    override fun scrollDown(fraction: Float) {
        val m = resources.displayMetrics
        gestures?.dispatch(RpaGesture.scrollDown(m.widthPixels, m.heightPixels, fraction))
    }

    override fun performBack() {
        performGlobalAction(GLOBAL_ACTION_BACK)
    }

    override fun notifyUser(message: String) {
        val inForeground = runCatching { activeRoot()?.packageName?.toString() == packageName }.getOrDefault(false)
        if (inForeground) {
            handler.post { QuietToastController.show(message) }
        } else {
            runCatching { Toast.makeText(this, message, Toast.LENGTH_SHORT).show() }
        }
    }

    override fun flushRecords(
        records: List<CampusBillRecord>,
        reasonCode: String,
        onDone: (CampusRpaCoordinator.PatrolResult) -> Unit,
    ) {
        if (records.isEmpty()) {
            handler.post { onDone(CampusRpaCoordinator.PatrolResult(reasonCode, 0, 0, 0)) }
            return
        }
        scope.launch {
            val db = LedgerCaptureBridge.databaseOrNull()
                ?: QuietLedgerApp.sharedDatabase(this@CampusAccessibilityService)
            val rules = runCatching { assets.open(RULES_ASSET).bufferedReader().use { it.readText() } }
                .getOrDefault("")
            val outcome = runCatching { CampusLedgerWriter.write(db, records, rules) }
                .getOrElse { return@launch }
            handler.post {
                onDone(
                    CampusRpaCoordinator.PatrolResult(
                        reason = reasonCode,
                        inserted = outcome.inserted,
                        rechargePending = outcome.rechargePending,
                        scraped = records.size,
                    ),
                )
            }
        }
    }

    private fun activeRoot(): AccessibilityNodeInfo? = runCatching { rootInActiveWindow }.getOrNull()

    private fun findLabeled(node: AccessibilityNodeInfo, texts: List<String>, depth: Int = 0): AccessibilityNodeInfo? {
        if (depth > MAX_TREE_DEPTH) return null
        val label = AccessibilityNodes.safeText(node) ?: AccessibilityNodes.safeDesc(node)
        if (label != null && texts.any { label.contains(it) }) return node
        val count = AccessibilityNodes.safeChildCount(node)
        for (i in 0 until count) {
            val child = AccessibilityNodes.safeChild(node, i) ?: continue
            findLabeled(child, texts, depth + 1)?.let { return it }
        }
        return null
    }

    private fun labels(root: AccessibilityNodeInfo): List<String> =
        AccessibilityNodes.collectLabels(root, MAX_TREE_DEPTH, MAX_TREE_NODES)

    private fun webViewRoots(excludeWindowId: Int? = null): List<AccessibilityNodeInfo> = runCatching {
        windows.orEmpty()
            .filter { excludeWindowId == null || it?.id != excludeWindowId }
            .mapNotNull { it?.root }
            .filter { node -> RpaConfig.isTargetRoot(node.packageName?.toString()) && hasWebView(node) }
    }.getOrDefault(emptyList())

    private fun hasWebView(node: AccessibilityNodeInfo): Boolean {
        val cls = node.className?.toString().orEmpty()
        if (cls.contains("WebView", ignoreCase = true)) return true
        for (i in 0 until node.childCount) {
            hasWebView(runCatching { node.getChild(i) }.getOrNull() ?: continue).let { if (it) return true }
        }
        return false
    }

    override fun onUnbind(intent: Intent?): Boolean {
        cancelScheduled()
        if (current === this) current = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        exitSyncJob?.cancel()
        exitSyncJob = null
        cancelScheduled()
        scope.cancel()
        if (current === this) current = null
        super.onDestroy()
    }

    companion object {
        private const val TAG = "CampusA11y"
        private const val CENTER_RATIO = 0.5f
        private const val MAX_TREE_DEPTH = 40
        private const val MAX_TREE_NODES = 600
        private const val RULES_ASSET = "rules/categories_v1.json"
        private const val EXIT_SYNC_DELAY_MS = 10_000L
        private const val EXIT_SYNC_DEBOUNCE_MS = 60_000L

        @Volatile
        var current: CampusAccessibilityService? = null
            private set
    }
}

internal object CampusExitTransitionPolicy {
    enum class Decision {
        IGNORE_TRANSIENT,
        SCHEDULE_EXIT_SYNC,
        CANCEL_PENDING,
        UPDATE_ONLY,
    }

    private val TRANSIENT_OVERLAY_PACKAGES = setOf(
        "com.android.systemui",
        "android",
        "com.miui.securitycenter",
        "com.lbe.security.miui",
    )

    fun isTransientOverlayPackage(pkg: String): Boolean {
        val lower = pkg.lowercase()
        return pkg in TRANSIENT_OVERLAY_PACKAGES ||
            lower.contains("inputmethod") ||
            lower.endsWith(".ime") ||
            lower.contains(".ime.")
    }

    fun evaluate(lastForegroundPkg: String?, newPkg: String?, isRpaRunning: Boolean): Decision {
        if (isRpaRunning || newPkg.isNullOrBlank()) return Decision.IGNORE_TRANSIENT
        if (isTransientOverlayPackage(newPkg)) return Decision.IGNORE_TRANSIENT
        if (newPkg == RpaConfig.TARGET_PACKAGE) return Decision.CANCEL_PENDING
        if (lastForegroundPkg == RpaConfig.TARGET_PACKAGE) return Decision.SCHEDULE_EXIT_SYNC
        return Decision.UPDATE_ONLY
    }
}
