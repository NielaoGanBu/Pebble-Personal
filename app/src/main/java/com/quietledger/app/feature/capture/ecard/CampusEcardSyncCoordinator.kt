package com.quietledger.app.feature.capture.ecard

import com.quietledger.app.feature.capture.IngestFailures

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.quietledger.app.MainActivity
import com.quietledger.app.QuietLedgerApp
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.engine.campus.CampusEcardApiClient
import com.quietledger.app.core.engine.campus.CampusEcardApiClient.EcardConsumeRecord
import com.quietledger.app.core.engine.campus.CampusEcardApiClient.FetchResult
import com.quietledger.app.core.engine.campus.CampusEcardApiClient.ReloginResult
import com.quietledger.app.core.engine.campus.CampusEcardCaptchaOcr
import com.quietledger.app.core.engine.ocr.RapidOcrOnnxEngine
import com.quietledger.app.core.engine.notify.PackageWhitelist
import com.quietledger.app.core.model.CaptureSource
import com.quietledger.app.core.model.DedupHash
import com.quietledger.app.core.model.EnrichmentState
import com.quietledger.app.core.model.LedgerZone
import com.quietledger.app.core.model.Money
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.TxType
import com.quietledger.app.feature.capture.CaptureSignal
import com.quietledger.app.feature.capture.LedgerCaptureBridge
import com.quietledger.app.feature.capture.UnifiedLedgerWriter
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * 东北大学校园卡 WebVPN 同步协调器：
 * 1. 首次绑定拉取最近 30 天，常规同步拉取最近 3 天；
 * 2. 通过 [UnifiedLedgerWriter] 写入 `NEU_CAMPUS`：
 *    - `dedupHash = DedupHash.txHash(occurredAt, amountCents, "$terminal#$balanceAfterCents")`；
 *    - 校验 `NEU_CAMPUS` 账户 ±60s 内同金额 `EXPENSE`（兼容旧无障碍 RPA 流水，绝不双记）；
 *    - 商户名取 `terminal`（兜底 `subject`），科目含 `餐费` 时默认分类为 `dining`；
 * 3. 入库后直接用最新一笔记录的 `balanceAfterCents` 校准 `NEU_CAMPUS` 余额；
 * 4. 每新入库一笔当日消费，发出本地消费通知（点击跳转流水 Tab）。
 */
object CampusEcardSyncCoordinator {

    const val CHANNEL_CAMPUS_CONSUME = "campus_consume_alert"
    private const val CAMPUS_ACCOUNT_KEY = "NEU_CAMPUS"
    private const val ORDER_ID_PREFIX = "ecard_bal_"
    private const val RPA_NEAR_DUP_WINDOW_MS = 60_000L
    private const val INITIAL_LOOKBACK_DAYS = 30L
    private const val REGULAR_LOOKBACK_DAYS = 3L
    private const val INITIAL_MAX_PAGES = 10
    private const val REGULAR_MAX_PAGES = 5
    private const val NOTIFICATION_ID_CONSUME_BASE = 9400
    private const val NOTIFICATION_ID_AUTH_EXPIRED = 9301

    private val syncMutex = Mutex()

    /**
     * 整轮「读 Cookie → 拉取 → 必要时自动重登 → 回写/清除 Cookie」的串行锁。
     * Worker、回前台、首页按钮、钱包同步、无障碍服务可能同时触发同步；若在锁外读 Cookie，
     * 后到者会拿着已被前者重登替换掉的旧 Cookie 再重登一次，失败时 `markAuthExpired` 还会把前者刚存的有效 Cookie 删掉。
     * 与 [syncMutex] 的加锁顺序固定为 先本锁、后 [syncMutex]，不会死锁。
     */
    private val sessionMutex = Mutex()

    @Volatile
    private var sharedOcrEngine: RapidOcrOnnxEngine? = null

    private fun ocrEngineOf(context: Context): RapidOcrOnnxEngine =
        sharedOcrEngine ?: synchronized(this) {
            sharedOcrEngine ?: RapidOcrOnnxEngine(context.applicationContext).also { sharedOcrEngine = it }
        }

    fun interface ConsumeNotifier {
        fun onTodayExpenseInserted(record: EcardConsumeRecord, merchant: String)
    }

    sealed interface SyncOutcome {
        data class Success(
            val fetched: Int,
            val inserted: Int,
            val skipped: Int,
            val latestBalanceAfterCents: Long?,
            val updatedCookie: String? = null,
            val failed: Int = 0,
            val sessionSaveFailed: Boolean = false,
        ) : SyncOutcome

        data object Disabled : SyncOutcome
        data object NoCookie : SyncOutcome
        data object AuthExpired : SyncOutcome
        data class InvalidCredentials(val reason: String) : SyncOutcome
        data class NetworkError(val reason: String) : SyncOutcome
    }

    suspend fun syncWithContext(
        context: Context,
        db: AppDatabase,
        nowMillis: Long = System.currentTimeMillis(),
        zone: ZoneId = LedgerZone.current,
    ): SyncOutcome = syncWithContextInternal(
        context = context,
        db = db,
        nowMillis = nowMillis,
        zone = zone,
        recordsFetcher = { ck, start, end, maxPages, z ->
            withContext(Dispatchers.IO) {
                CampusEcardApiClient.fetchConsumeRecords(
                    cookie = ck,
                    startDate = start,
                    endDate = end,
                    maxPages = maxPages,
                    zone = z,
                )
            }
        },
        selfSearchReloginer = { ck, studentId, queryPassword ->
            withContext(Dispatchers.IO) {
                val ocrEngine = ocrEngineOf(context)
                CampusEcardApiClient.reloginSelfSearch(
                    cookie = ck,
                    studentId = studentId,
                    queryPassword = queryPassword,
                    recognizeCaptcha = { bytes ->
                        runBlocking { CampusEcardCaptchaOcr.recognize(ocrEngine, bytes) }
                    },
                )
            }
        },
    )

    internal suspend fun syncWithContextInternal(
        context: Context,
        db: AppDatabase,
        nowMillis: Long = System.currentTimeMillis(),
        zone: ZoneId = LedgerZone.current,
        recordsFetcher: suspend (cookie: String, startDate: LocalDate, endDate: LocalDate, maxPages: Int, zone: ZoneId) -> FetchResult,
        selfSearchReloginer: suspend (cookie: String, studentId: String, queryPassword: String) -> ReloginResult,
    ): SyncOutcome = sessionMutex.withLock {
        if (db.accountDao().findByAccountKey(CAMPUS_ACCOUNT_KEY)?.isEnabled != true) return@withLock SyncOutcome.Disabled
        // 必须在锁内读取：前一轮可能刚自动重登并换了新 Cookie。
        val cookie = CampusEcardCookieStore.getCookie(context) ?: return@withLock SyncOutcome.NoCookie
        val isInitialSync = !CampusEcardCookieStore.hasSyncedOnce(context)
        var credentialErrorReason: String? = null

        val rawOutcome = syncWithFetcher(
            db = db,
            cookie = cookie,
            isInitialSync = isInitialSync,
            rulesJson = LedgerCaptureBridge.rulesJson,
            nowMillis = nowMillis,
            zone = zone,
            notifier = ConsumeNotifier { record, merchant ->
                postConsumeNotification(context, record, merchant)
            },
            fetcher = { startDate, endDate ->
                val maxPages = if (isInitialSync) INITIAL_MAX_PAGES else REGULAR_MAX_PAGES
                val first = recordsFetcher(cookie, startDate, endDate, maxPages, zone)
                if (first !is FetchResult.AuthExpired) {
                    first
                } else {
                    val creds = CampusEcardCookieStore.getAutoReloginCredentials(context)
                    if (creds == null) {
                        first
                    } else {
                        when (val relogin = selfSearchReloginer(cookie, creds.first, creds.second)) {
                            is ReloginResult.Success -> {
                                val retried = recordsFetcher(relogin.updatedCookie, startDate, endDate, maxPages, zone)
                                if (retried is FetchResult.Success && retried.updatedCookie.isNullOrBlank()) {
                                    retried.copy(updatedCookie = relogin.updatedCookie)
                                } else {
                                    retried
                                }
                            }
                            is ReloginResult.InvalidCredentials -> {
                                credentialErrorReason = relogin.reason
                                FetchResult.AuthExpired
                            }
                            ReloginResult.WebVpnExpired, is ReloginResult.Failed -> FetchResult.AuthExpired
                        }
                    }
                }
            },
        )
        val credentialError = credentialErrorReason
        val finalOutcome = if (rawOutcome is SyncOutcome.AuthExpired && credentialError != null) {
            SyncOutcome.InvalidCredentials(credentialError)
        } else {
            rawOutcome
        }
        when (finalOutcome) {
            is SyncOutcome.Success -> {
                val refreshed = finalOutcome.updatedCookie?.takeIf { it.isNotBlank() && it != cookie }
                if (refreshed != null && !CampusEcardCookieStore.saveCookie(context, refreshed)) {
                    return@withLock finalOutcome.copy(sessionSaveFailed = true)
                }
                if (finalOutcome.failed == 0) CampusEcardCookieStore.markSyncedOnce(context, nowMillis)
            }
            SyncOutcome.AuthExpired -> {
                CampusEcardCookieStore.markAuthExpired(context)
            }
            is SyncOutcome.InvalidCredentials -> {
                CampusEcardCookieStore.markAuthExpired(context)
            }
            SyncOutcome.Disabled, SyncOutcome.NoCookie, is SyncOutcome.NetworkError -> Unit
        }
        finalOutcome
    }

    /**
     * 带节流与登录态门控的静默同步入口：
     * - 未绑定 Cookie、已知登录态过期、或距上次成功同步未满 [minIntervalMs] 时直接返回 `null`（不发网络请求）；
     * - 若本次同步返回 [SyncOutcome.AuthExpired]，按每日 1 次频控弹出重新登录轻提醒。
     */
    suspend fun syncIfStale(
        context: Context,
        db: AppDatabase,
        minIntervalMs: Long,
        nowMillis: Long = System.currentTimeMillis(),
        zone: ZoneId = LedgerZone.current,
    ): SyncOutcome? = syncIfStaleWithRunner(
        context = context,
        minIntervalMs = minIntervalMs,
        nowMillis = nowMillis,
        zone = zone,
    ) {
        syncWithContext(context, db, nowMillis, zone)
    }

    internal suspend fun syncIfStaleWithRunner(
        context: Context,
        minIntervalMs: Long,
        nowMillis: Long = System.currentTimeMillis(),
        zone: ZoneId = LedgerZone.current,
        runner: suspend () -> SyncOutcome,
    ): SyncOutcome? {
        if (CampusEcardCookieStore.getCookie(context) == null) return null
        if (CampusEcardCookieStore.isAuthExpired(context)) return null
        if (nowMillis - CampusEcardCookieStore.lastSyncAt(context) < minIntervalMs) return null

        val outcome = runner()
        when (outcome) {
            SyncOutcome.AuthExpired -> {
                CampusEcardCookieStore.markAuthExpired(context)
                postAuthExpiredNotificationIfAllowed(context, LedgerZone.localDateOf(nowMillis, zone))
            }
            is SyncOutcome.InvalidCredentials -> {
                CampusEcardCookieStore.markAuthExpired(context)
                postAuthExpiredNotificationIfAllowed(
                    context = context,
                    today = LedgerZone.localDateOf(nowMillis, zone),
                    title = "校园卡查询密码有误",
                    body = outcome.reason,
                )
            }
            else -> Unit
        }
        return outcome
    }

    suspend fun syncWithFetcher(
        db: AppDatabase,
        cookie: String,
        isInitialSync: Boolean = false,
        rulesJson: String = LedgerCaptureBridge.rulesJson,
        nowMillis: Long = System.currentTimeMillis(),
        zone: ZoneId = LedgerZone.current,
        notifier: ConsumeNotifier? = null,
        fetcher: suspend (startDate: LocalDate, endDate: LocalDate) -> FetchResult,
    ): SyncOutcome = syncMutex.withLock {
        if (cookie.isBlank()) return@withLock SyncOutcome.NoCookie
        val today = LedgerZone.localDateOf(nowMillis, zone)
        val startDate = today.minusDays(if (isInitialSync) INITIAL_LOOKBACK_DAYS else REGULAR_LOOKBACK_DAYS)

        val campus = db.accountDao().findByAccountKey(CAMPUS_ACCOUNT_KEY)
            ?: return@withLock SyncOutcome.NetworkError("未找到 NEU_CAMPUS 校园卡账户")
        if (!campus.isEnabled) return@withLock SyncOutcome.Disabled
        val fetchResult = fetcher(startDate, today)
        if (db.accountDao().findById(campus.id)?.isEnabled != true) return@withLock SyncOutcome.Disabled
        when (fetchResult) {
            FetchResult.AuthExpired -> return@withLock SyncOutcome.AuthExpired
            is FetchResult.NetworkError -> return@withLock SyncOutcome.NetworkError(fetchResult.reason)
            is FetchResult.Success -> Unit
        }

        val records = fetchResult.records

        // 保持同一秒多笔时 API 原始逆序优先，按 occurredAt 降序排列，第 0 条即最新一笔。
        val orderedNewestFirst = records.withIndex()
            .sortedWith(compareByDescending<IndexedValue<EcardConsumeRecord>> { it.value.occurredAt }.thenBy { it.index })
            .map { it.value }
        val latestBalanceAfterCents = orderedNewestFirst.firstOrNull()?.balanceAfterCents

        // 入库时按时间正序处理，便于流水与通知顺序自然。
        val chronological = orderedNewestFirst.asReversed()
        data class Written(
            val count: Int = 0, val skipped: Int = 0, val failed: Int = 0,
            val alerts: List<Pair<EcardConsumeRecord, String>> = emptyList(),
        )
        suspend fun writeRows(batch: List<EcardConsumeRecord>): Written {
            val insertedTodayExpenses = ArrayList<Pair<EcardConsumeRecord, String>>()
            var insertedCount = 0
            var skippedCount = 0

            UnifiedLedgerWriter.ingestBatch(db, rulesJson) {
                // 网络请求期间用户可能停用校园卡，在写入事务内再次确认。
                if (db.accountDao().findById(campus.id)?.isEnabled != true) return@ingestBatch
                batch.forEach { rec ->
                    val merchant = rec.terminal.ifBlank { rec.subject }.ifBlank { "校园卡消费" }
                    val dedupHash = DedupHash.txHash(
                        rec.occurredAt,
                        rec.amountCents,
                        "${rec.terminal}#${rec.balanceAfterCents}",
                    )
                    val txType = if (rec.isCredit) TxType.INCOME else TxType.EXPENSE
                    val rowOrderTag = "$ORDER_ID_PREFIX${rec.balanceAfterCents}"
                    val isDiningSubject = !rec.isCredit && rec.subject.contains("餐费")

                    val signal = CaptureSignal(
                        source = CaptureSource.NEU_CAMPUS_A11Y,
                        packageName = PackageWhitelist.NEU_CAMPUS,
                        type = txType,
                        amountCents = rec.amountCents,
                        accountId = campus.id,
                        targetAccountId = null,
                        merchantRaw = merchant,
                        itemTitle = merchant,
                        orderId = rowOrderTag,
                        dedupHash = dedupHash,
                        occurredAt = rec.occurredAt,
                        createdAt = rec.occurredAt.coerceAtMost(nowMillis),
                        enrichmentState = EnrichmentState.ENRICHED,
                        fallbackCategoryId = if (isDiningSubject) "dining" else null,
                        fixedReviewStatus = if (isDiningSubject) ReviewStatus.AUTO_CONFIRMED else null,
                        // 余额在批末统一按最新一笔 balanceAfterCents 权威校准。
                        applyBalanceDelta = false,
                    )

                    val outcome = ingest(signal) { database ->
                        if (txType != TxType.EXPENSE) return@ingest false
                        hasLegacyCampusNearDuplicate(database, campus.id, rec, rowOrderTag)
                    }

                    when (outcome) {
                        is UnifiedLedgerWriter.ItemOutcome.Inserted -> {
                            insertedCount++
                            val recDate = LedgerZone.localDateOf(rec.occurredAt, zone)
                            if (txType == TxType.EXPENSE && recDate == today) {
                                insertedTodayExpenses += rec to merchant
                            }
                        }
                        else -> skippedCount++
                    }
                }

                val latestConsume = orderedNewestFirst.firstOrNull()?.takeIf { it === batch.lastOrNull() }
                if (latestConsume != null && latestBalanceAfterCents != null) {
                    val latestConsumeAt = latestConsume.occurredAt
                    val subsequentInflowCents = db.transactionDao()
                        .findBetween(latestConsumeAt + 1L, Long.MAX_VALUE)
                        .filter { tx ->
                            tx.reviewStatus != ReviewStatus.IGNORED &&
                                tx.refundOfTxId == null &&
                                (
                                    (tx.type == TxType.TRANSFER && tx.targetAccountId == campus.id) ||
                                        (tx.type == TxType.INCOME && tx.accountId == campus.id)
                                    )
                        }
                        .sumOf { it.amountCents }
                    db.accountDao().updateBalance(campus.id, latestBalanceAfterCents + subsequentInflowCents, nowMillis)
                } else if (chronological.isNotEmpty()) {
                    db.accountDao().touchUpdatedAt(campus.id, nowMillis)
                }
            }
            return Written(insertedCount, skippedCount, alerts = insertedTodayExpenses)
        }
        val saved = IngestFailures.batch(
            chronological, { IngestFailures.Item("校园卡同步", it.occurredAt, it.amountCents) },
            Written(failed = 1),
            { a, b -> Written(a.count + b.count, a.skipped + b.skipped, a.failed + b.failed, a.alerts + b.alerts) },
            ::writeRows,
        )
        if (db.accountDao().findById(campus.id)?.isEnabled != true) return@withLock SyncOutcome.Disabled
        if (saved.count > 0 || latestBalanceAfterCents != null) {
            QuietLedgerApp.notifyLedgerChanged()
        }
        saved.alerts.forEach { (rec, merchant) ->
            notifier?.onTodayExpenseInserted(rec, merchant)
        }

        SyncOutcome.Success(
            fetched = records.size,
            inserted = saved.count,
            skipped = saved.skipped,
            failed = saved.failed,
            latestBalanceAfterCents = latestBalanceAfterCents,
            updatedCookie = fetchResult.updatedCookie,
        )
    }

    /**
     * 兼容旧无障碍 RPA 流水去重：
     * 查找 `NEU_CAMPUS` 账户 ±60s 内同金额且未忽略的 `EXPENSE`；
     * 若已有记录不是 WebVPN 带 `ecard_bal_` 标记的行（即旧 RPA/手工行），或携带相同余额标记，
     * 直接判重跳过，避免双记；同一分钟内不同余额的连续两笔 WebVPN 消费互不拦截。
     */
    private suspend fun hasLegacyCampusNearDuplicate(
        db: AppDatabase,
        campusAccountId: Long,
        rec: EcardConsumeRecord,
        rowOrderTag: String,
    ): Boolean {
        val candidates = db.transactionDao().findByAmountWithin(
            amountCents = rec.amountCents,
            fromMillis = rec.occurredAt - RPA_NEAR_DUP_WINDOW_MS,
            toMillis = rec.occurredAt + RPA_NEAR_DUP_WINDOW_MS,
        )
        return candidates.any { existing ->
            existing.accountId == campusAccountId &&
                existing.type == TxType.EXPENSE &&
                existing.refundOfTxId == null &&
                existing.reviewStatus != ReviewStatus.IGNORED &&
                (existing.orderId?.startsWith(ORDER_ID_PREFIX) != true || existing.orderId == rowOrderTag)
        }
    }

    fun postConsumeNotification(
        context: Context,
        record: EcardConsumeRecord,
        merchant: String,
    ) {
        if (!canPostNotifications(context)) return
        val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        ensureConsumeChannel(mgr)

        val amountText = Money.format(record.amountCents)
        val balanceText = Money.formatYuan(record.balanceAfterCents)
        val title = "校园卡消费 -¥$amountText"
        val body = "$merchant · 余额 $balanceText"

        val intent = Intent(context, MainActivity::class.java).apply {
            putExtra(MainActivity.EXTRA_WIDGET_ROUTE, MainActivity.ROUTE_LEDGER)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val requestCode = NOTIFICATION_ID_CONSUME_BASE + ((record.occurredAt / 1000L) % 10_000L).toInt()
        val pi = PendingIntent.getActivity(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val notification = Notification.Builder(context, CHANNEL_CAMPUS_CONSUME)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title)
            .setContentText(body)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .setWhen(record.occurredAt)
            .setShowWhen(true)
            .build()
        mgr.notify(requestCode, notification)
    }

    fun postAuthExpiredNotificationIfAllowed(
        context: Context,
        today: LocalDate = LedgerZone.localDateOf(System.currentTimeMillis()),
        title: String = "校园卡登录态已过期",
        body: String = "校园卡登录态已过期，点击重新登录",
    ) {
        if (!canPostNotifications(context)) return
        if (!CampusEcardCookieStore.shouldSendAuthExpiredAlert(context, today)) return
        val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        ensureConsumeChannel(mgr)

        val intent = Intent(context, MainActivity::class.java).apply {
            putExtra(MainActivity.EXTRA_WIDGET_ROUTE, MainActivity.ROUTE_CAMPUS_LOGIN)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val pi = PendingIntent.getActivity(
            context,
            NOTIFICATION_ID_AUTH_EXPIRED,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val notification = Notification.Builder(context, CHANNEL_CAMPUS_CONSUME)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title)
            .setContentText(body)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        mgr.notify(NOTIFICATION_ID_AUTH_EXPIRED, notification)
        CampusEcardCookieStore.markAuthExpiredAlertSent(context, today)
    }

    private fun ensureConsumeChannel(mgr: NotificationManager) {
        if (mgr.getNotificationChannel(CHANNEL_CAMPUS_CONSUME) != null) return
        val channel = NotificationChannel(
            CHANNEL_CAMPUS_CONSUME,
            "校园卡消费提醒",
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = "东北大学校园卡 WebVPN 自动同步的新增消费提醒与登录态提示"
        }
        mgr.createNotificationChannel(channel)
    }

    private fun canPostNotifications(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
    }
}
