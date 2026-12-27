package com.quietledger.app.feature.capture.accessibility

import android.content.Context
import android.content.Intent
import androidx.core.net.toUri
import com.google.android.accessibility.selecttospeak.SelectToSpeakService
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.engine.notify.PackageWhitelist
import com.quietledger.app.core.database.BankCardLookup
import com.quietledger.app.core.database.entity.AccountEntity
import com.quietledger.app.core.model.AccountType
import com.quietledger.app.feature.capture.ecard.CampusEcardSyncCoordinator
import com.quietledger.app.feature.capture.ecard.CampusEcardSyncCoordinator.SyncOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/** 首页四个钱包对应的自动巡检入口。 */
enum class WalletSyncTarget(val label: String) {
    BANK_CARD("招商银行"),
    WECHAT("微信"),
    ALIPAY("支付宝"),
    CAMPUS("校园卡"),
}

/** 校园卡在后台执行，需手动验证的招行放最后。 */
object WalletSyncCoordinator {

    const val SINGLE_STEP_TIMEOUT_MS = 22_000L
    const val ONE_TAP_STEP_TIMEOUT_MS = 32_000L
    const val CMB_QUERY_TIMEOUT_MS = 120_000L
    private const val CMB_DEEP_TIMEOUT_MS = 240_000L
    private const val BETWEEN_STEPS_MS = 600L
    private const val ALIPAY_BILL_URI = "alipays://platformapi/startapp?appId=20000003"

    const val NO_TARGETS = "当前没有开启可同步的钱包"
    val ONE_TAP_TARGETS = listOf(
        WalletSyncTarget.CAMPUS, WalletSyncTarget.WECHAT, WalletSyncTarget.ALIPAY, WalletSyncTarget.BANK_CARD,
    )

    fun enabledTargets(accounts: List<AccountEntity>): List<WalletSyncTarget> =
        ONE_TAP_TARGETS.filter { target ->
            accounts.any { account ->
                account.isEnabled && when (target) {
                    WalletSyncTarget.BANK_CARD -> BankCardLookup.isCmbBankCard(account)
                    WalletSyncTarget.CAMPUS -> account.type == AccountType.CAMPUS_CARD
                    WalletSyncTarget.WECHAT -> account.type == AccountType.WECHAT_BALANCE
                    WalletSyncTarget.ALIPAY -> account.type == AccountType.ALIPAY_BALANCE
                }
            }
        }

    fun batchTimeout(target: WalletSyncTarget): Long =
        if (target == WalletSyncTarget.BANK_CARD) CMB_QUERY_TIMEOUT_MS else ONE_TAP_STEP_TIMEOUT_MS

    @Volatile
    var isBatchSyncing: Boolean = false
        private set

    data class StepResult(
        val target: WalletSyncTarget,
        val started: Boolean,
        val inserted: Int = 0,
        val summary: String,
        val abortedByUserLeave: Boolean = false,
        val observedBalanceCents: Long? = null,
        val needsCampusLogin: Boolean = false,
    )

    suspend fun syncAllSequential(
        targets: List<WalletSyncTarget> = ONE_TAP_TARGETS,
        onStepStart: (WalletSyncTarget, Int, Int) -> Unit = { _, _, _ -> },
        pauseBetweenStepsMs: Long = BETWEEN_STEPS_MS,
        runner: suspend (WalletSyncTarget) -> StepResult,
    ): List<StepResult> {
        val results = mutableListOf<StepResult>()
        isBatchSyncing = true
        try {
            targets.forEachIndexed { index, target ->
                onStepStart(target, index + 1, targets.size)
                val result = runCatching { runner(target) }.getOrElse { err ->
                    if (err is CancellationException) throw err
                    StepResult(target, started = false, summary = "${target.label}：异常（${err.javaClass.simpleName}）")
                }
                results += result
                if (pauseBetweenStepsMs > 0L && index < targets.lastIndex) delay(pauseBetweenStepsMs)
            }
        } finally {
            isBatchSyncing = false
        }
        return results
    }

    fun summarizeAll(results: List<StepResult>): String {
        if (results.isEmpty()) return NO_TARGETS
        val totalInserted = results.sumOf { it.inserted }
        val detail = results.joinToString("；") { it.summary }
        return "一键同步完成（新增 $totalInserted 笔）：$detail"
    }

    suspend fun syncSingle(
        context: Context,
        db: AppDatabase,
        target: WalletSyncTarget,
        timeoutMs: Long = SINGLE_STEP_TIMEOUT_MS,
        deepSync: Boolean = false,
    ): StepResult {
        val trace = SyncTrace("sync")
        trace.event("start", "target" to target.name, "timeoutMs" to timeoutMs, "deep" to deepSync)
        try {
            val result = when (target) {
                WalletSyncTarget.CAMPUS -> campusResult(CampusEcardSyncCoordinator.syncWithContext(context, db))
                WalletSyncTarget.WECHAT -> runWeChat(context, timeoutMs, deepSync)
                WalletSyncTarget.ALIPAY -> if (db.accountDao().getEnabled().any { it.type == AccountType.ALIPAY_BALANCE }) {
                    runAlipay(context, timeoutMs, deepSync)
                } else StepResult(target, false, summary = "未开启支付宝余额")
                WalletSyncTarget.BANK_CARD -> if (db.accountDao().getEnabled().any(BankCardLookup::isCmbBankCard)) {
                    runCmb(context, db, timeoutMs, deepSync)
                } else StepResult(target, false, summary = "未开启招商银行卡")
            }
            trace.event("end", "started" to result.started, "inserted" to result.inserted,
                "userLeft" to result.abortedByUserLeave, "loginRequired" to result.needsCampusLogin)
            return result
        } catch (error: Throwable) {
            trace.event("failure", "exception" to error.javaClass.name)
            throw error
        }
    }

    internal fun campusResult(outcome: SyncOutcome): StepResult {
        val target = WalletSyncTarget.CAMPUS
        return when (outcome) {
            is SyncOutcome.Success -> StepResult(target, true, inserted = outcome.inserted,
                summary = "校园卡：新增 ${outcome.inserted} 笔" +
                    (if (outcome.failed > 0) "，${outcome.failed} 笔入账失败" else "") +
                    (if (outcome.sessionSaveFailed) "，新会话未能安全保存，请重新绑定" else ""))
            SyncOutcome.Disabled -> StepResult(target, false, summary = "校园卡已停用，已跳过同步")
            SyncOutcome.NoCookie -> StepResult(target, false, summary = "校园卡：尚未绑定，请登录 WebVPN", needsCampusLogin = true)
            SyncOutcome.AuthExpired -> StepResult(target, false, summary = "校园卡：登录已过期，请重新登录 WebVPN", needsCampusLogin = true)
            is SyncOutcome.InvalidCredentials -> StepResult(target, false,
                summary = "校园卡：登录失败，请检查账号和密码", needsCampusLogin = true)
            is SyncOutcome.NetworkError -> StepResult(target, false, summary = "校园卡：网络请求失败，请检查网络后重试")
        }
    }

    private suspend fun runWeChat(
        context: Context,
        timeoutMs: Long = SINGLE_STEP_TIMEOUT_MS,
        deepSync: Boolean = false,
    ): StepResult {
        val service = SelectToSpeakService.billCurrent
            ?: return StepResult(WalletSyncTarget.WECHAT, started = false, summary = "微信：未开账单读取无障碍")
        val launched = launchPackage(context, PackageWhitelist.WECHAT)
        if (!launched) return StepResult(WalletSyncTarget.WECHAT, started = false, summary = "微信：未安装")
        val effectiveTimeout = if (deepSync) maxOf(timeoutMs, 35_000L) else timeoutMs
        val maxScrolls = if (deepSync) 6 else 2
        val patrol = withTimeoutOrNull(effectiveTimeout) {
            suspendCancellableCoroutine<SelectToSpeakService.PatrolSummary> { cont ->
                service.preparePatrol(
                    timeoutMs = effectiveTimeout - 1_000L,
                    autoNavigatePackage = PackageWhitelist.WECHAT,
                    expectedForegroundPackage = PackageWhitelist.WECHAT,
                    maxBillScrolls = maxScrolls,
                    deepSync = deepSync,
                    onSummaryDone = { res ->
                        if (cont.isActive) cont.resume(res)
                    },
                )
            }
        }
        return when {
            patrol == null -> StepResult(
                target = WalletSyncTarget.WECHAT,
                started = true,
                summary = "微信账单：超时未进入账单页",
            )
            patrol.abortedByUserLeave -> StepResult(
                target = WalletSyncTarget.WECHAT,
                started = true,
                inserted = patrol.inserted,
                summary = patrol.abortMessage ?: "已切出微信，已停止同步",
                abortedByUserLeave = true,
                observedBalanceCents = patrol.observedBalanceCents,
            )
            else -> StepResult(
                target = WalletSyncTarget.WECHAT,
                started = true,
                inserted = patrol.inserted,
                summary = "微信账单：新增 ${patrol.inserted} 笔",
                observedBalanceCents = patrol.observedBalanceCents,
            )
        }
    }

    private suspend fun runAlipay(context: Context, timeoutMs: Long, deepSync: Boolean): StepResult {
        val target = WalletSyncTarget.ALIPAY
        val service = SelectToSpeakService.billCurrent
            ?: return StepResult(target, false, summary = "支付宝：未开只读采集无障碍")
        // 首次走详情需逐笔打开、核对并返回；命中增量标记时立即结束，不固定等待。
        val budget = maxOf(timeoutMs, if (deepSync) 180_000L else 120_000L)
        var launched = false
        val patrol = withTimeoutOrNull(budget) {
            withContext(Dispatchers.Main.immediate) {
                suspendCancellableCoroutine<SelectToSpeakService.PatrolSummary?> { cont ->
                    val done: (SelectToSpeakService.PatrolSummary) -> Unit = { if (cont.isActive) cont.resume(it) }
                    // 先登记本轮回调，再打开页面，避免已驻留的账单页首屏早于监听。
                    service.preparePatrol(
                        timeoutMs = (budget - 1_000L).coerceAtLeast(1L),
                        expectedForegroundPackage = PackageWhitelist.ALIPAY,
                        maxBillScrolls = if (deepSync) 60 else 32,
                        deepSync = deepSync,
                        onSummaryDone = done,
                    )
                    cont.invokeOnCancellation { service.cancelAlipay(done) }
                    if (!cont.isActive) return@suspendCancellableCoroutine
                    launched = launchUri(context, ALIPAY_BILL_URI, PackageWhitelist.ALIPAY) ||
                        launchPackage(context, PackageWhitelist.ALIPAY)
                    if (!launched) {
                        service.cancelAlipay(done)
                        if (cont.isActive) cont.resume(null)
                    }
                }
            }
        }
        if (!launched) return StepResult(target, false, summary = "支付宝：无法打开，请检查是否已安装")
        val report = patrol?.alipay ?: AlipaySyncReport(reason = "等待超时")
        SyncTrace("alipay_screen").event("finish", "read" to report.read, "inserted" to report.inserted,
            "held" to report.held, "linked" to report.linked, "failed" to report.failed, "partial" to report.partial,
            "reason" to report.reason, "left" to (patrol?.abortedByUserLeave == true))
        return if (patrol?.abortedByUserLeave == true) {
            StepResult(target, true, report.inserted, summary = patrol.abortMessage ?: "已切出支付宝，已停止同步",
                abortedByUserLeave = true)
        } else StepResult(target, true, report.inserted, summary = report.summary())
    }

    private suspend fun runCmb(
        context: Context, db: AppDatabase, timeoutMs: Long, deepSync: Boolean,
    ): StepResult {
        val target = WalletSyncTarget.BANK_CARD
        val service = SelectToSpeakService.billCurrent
            ?: return StepResult(target, false, summary = "招商银行：未开只读采集无障碍")
        val cards = db.accountDao().getEnabled().filter(BankCardLookup::isCmbBankCard)
        val tails = cards.map { it.cardLast4.orEmpty() }
        if (tails.isEmpty() || tails.distinct().size != tails.size || tails.any { !it.matches(Regex("""\d{4}""")) })
            return StepResult(target, false, summary = "招商银行：请检查已启用的卡尾号是否完整且唯一")
        val now = System.currentTimeMillis()
        val driver = CmbNodeDriver(service)
        if (!service.beginCmbQuery(driver)) return StepResult(target, false, summary = "招商银行：已有同步正在进行")
        try {
            if (!launchPackage(context, PackageWhitelist.CMB)) return StepResult(target, false, summary = "招商银行：未安装")
            val cache = CmbQueryCache(context.cacheDir, cards.associate { it.cardLast4.orEmpty() to it.id })
            val patrol = CmbAccessibilityPatrol(driver, tails, deepSync, now, cache = cache)
            val timeout = maxOf(timeoutMs, if (deepSync) CMB_DEEP_TIMEOUT_MS else CMB_QUERY_TIMEOUT_MS)
            val result = patrol.run(timeout) { CmbBillWriter.writeBankRows(db, it) }
            return StepResult(target, true, result.inserted, result.message, abortedByUserLeave = result.stayOnScreen)
        } finally {
            service.endCmbQuery(driver)
        }
    }

    fun bringAppToForeground(context: Context): Boolean {
        val intent = context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return false
        intent.addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_REORDER_TO_FRONT,
        )
        return runCatching {
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    fun launchSelf(context: Context) {
        bringAppToForeground(context)
    }

    private fun launchPackage(context: Context, pkg: String): Boolean {
        val intent = context.packageManager.getLaunchIntentForPackage(pkg) ?: return false
        return runCatching {
            context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        }.getOrDefault(false)
    }

    private fun launchUri(context: Context, uri: String, pkg: String): Boolean {
        val intent = Intent(Intent.ACTION_VIEW, uri.toUri()).apply {
            setPackage(pkg)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }
}
