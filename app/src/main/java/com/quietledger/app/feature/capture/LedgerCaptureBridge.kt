package com.quietledger.app.feature.capture

import android.util.Log
import androidx.room.withTransaction
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.dao.PendingSignalDao
import com.quietledger.app.core.database.entity.MerchantMemoryEntity
import com.quietledger.app.core.database.entity.RawCaptureEventEntity
import com.quietledger.app.core.engine.classify.CategoryRules
import com.quietledger.app.core.engine.classify.CategoryRulesSource
import com.quietledger.app.core.engine.classify.Classification
import com.quietledger.app.core.engine.classify.Classifier
import com.quietledger.app.core.engine.classify.MerchantNormalizer
import com.quietledger.app.core.engine.notify.NotificationPayloadReader
import com.quietledger.app.core.engine.notify.NotifyEvent
import com.quietledger.app.core.engine.payment.PaymentIntent
import com.quietledger.app.core.engine.payment.PaymentSignal
import com.quietledger.app.core.model.CaptureSource
import com.quietledger.app.core.model.Money
import com.quietledger.app.core.model.TxType
import com.quietledger.app.core.privacy.SensitiveText

/** 按「归一化商户 + 付款账户 + 交易类型」索引内存中的商户记忆，优先精确命中再回退遗留通用行 `(0L, "")`。 */
internal class ScopedMerchantMemories(allMemories: List<MerchantMemoryEntity>) {
    private val exact = HashMap<Triple<String, Long, String>, MerchantMemoryEntity>()
    private val legacy = HashMap<String, MerchantMemoryEntity>()

    init {
        for (m in allMemories) {
            if (m.accountId == 0L && m.txType.isBlank()) {
                val prev = legacy[m.merchantNormalized]
                if (prev == null || m.lastUsedAt > prev.lastUsedAt) {
                    legacy[m.merchantNormalized] = m
                }
            } else {
                exact[Triple(m.merchantNormalized, m.accountId, m.txType)] = m
            }
        }
    }

    fun find(merchantNormalized: String, accountId: Long, txType: TxType): MerchantMemoryEntity? {
        if (merchantNormalized.isBlank() || txType == TxType.TRANSFER) return null
        if (accountId > 0L) {
            exact[Triple(merchantNormalized, accountId, txType.name)]?.let { return it }
        }
        return legacy[merchantNormalized]
    }

    fun hasExact(merchantNormalized: String, accountId: Long, txType: TxType): Boolean =
        merchantNormalized.isNotBlank() && Triple(merchantNormalized, accountId, txType.name) in exact

    fun markExactRecorded(entity: MerchantMemoryEntity) {
        if (entity.merchantNormalized.isBlank()) return
        if (entity.accountId == 0L && entity.txType.isBlank()) {
            legacy[entity.merchantNormalized] = entity
        } else {
            exact[Triple(entity.merchantNormalized, entity.accountId, entity.txType)] = entity
        }
    }
}

/**
 * 采集层与持久层的窄接口：`Service` 只依赖这里，不直接散落 Room 调用。
 * 数据库由 [LedgerNotificationListener.onCreate] 注入；未注入时写入静默跳过，绝不崩溃。
 */
object LedgerCaptureBridge {

    private const val TAG = "LedgerCaptureBridge"

    @Volatile
    private var database: AppDatabase? = null

    /**
     * 分类规则 JSON 的进程内缓存：`LedgerCaptureBridge` 是 object、拿不到 assets，
     * 由 `LedgerNotificationListener.onCreate` / `QuietLedgerApp` 读一次注入，供分类使用。
     */
    @Volatile
    var rulesJson: String = ""
        private set

    fun install(db: AppDatabase) { database = db }

    /** 与 [install] 一起由采集入口注入；解析失败时保留上次成功缓存或内置 9 类兜底，并记录 Warn。 */
    fun installRules(json: String) {
        rulesJson = json
        runCatching { CategoryRulesSource.install(json) }
            .onFailure { Log.w(TAG, "安装分类规则失败，将使用缓存/内置分类兜底: ${it.javaClass.simpleName}") }
    }

    /** 严格解析入口（校验 JSON 语法）。 */
    fun parseRules(json: String): CategoryRules = CategoryRulesSource.install(json)

    /** 容错读取分类规则：解析失败时打 Warn 并返回上次成功缓存或内置 9 个基础分类，绝不退化成空表。 */
    fun resolveRules(json: String = rulesJson): CategoryRules =
        CategoryRulesSource.resolve(json) { Log.w(TAG, "使用备用分类规则") }

    /** 统一四级分类入口：优先按 `(merchantNormalized, accountId, txType)` 精确匹配商户记忆，仅无精确行时回退通用行（转账忽略记忆）。 */
    suspend fun classify(
        db: AppDatabase,
        rulesJson: String,
        merchantRaw: String,
        amountCents: Long,
        occurredAt: Long,
        accountId: Long = 0L,
        txType: TxType = TxType.EXPENSE,
    ): Classification {
        val norm = MerchantNormalizer.normalize(merchantRaw)
        val mem = if (norm.isBlank() || txType == TxType.TRANSFER) null else runCatching {
            db.ledgerExtrasDao().findMerchantMemoryForScope(norm, accountId, txType.name)
        }.getOrNull()
        val memories = if (mem != null) mapOf(norm to mem.categoryId) else emptyMap()
        val rules = resolveRules(rulesJson)
        return Classifier(rules, memories).classify(merchantRaw, amountCents, occurredAt)
    }

    /** 查询商户记忆的展示别名：按 `(merchantNormalized, accountId, txType)` 精确命中优先，回退通用行（转账忽略记忆）。 */
    suspend fun resolveAliasTitle(
        db: AppDatabase,
        merchantNormalized: String,
        fallbackTitle: String,
        accountId: Long = 0L,
        txType: TxType = TxType.EXPENSE,
    ): String {
        if (merchantNormalized.isBlank() || txType == TxType.TRANSFER) return fallbackTitle
        val mem = runCatching {
            db.ledgerExtrasDao().findMerchantMemoryForScope(merchantNormalized, accountId, txType.name)
        }.getOrNull()
        val alias = mem?.displayAlias?.trim().orEmpty()
        return if (alias.isNotEmpty() && !SensitiveText.isSensitive(alias)) alias else fallbackTitle
    }

    /** 按 `(normalizedKey, accountId, txType)` 写入或更新精确维度 `merchant_memory`（转账与无别名社交转账一律不记录）。 */
    suspend fun upsertMemoryWithAlias(
        db: AppDatabase,
        rawMerchant: String,
        categoryId: String,
        nowMillis: Long,
        displayAlias: String? = null,
        normalizedKey: String = MerchantNormalizer.normalize(rawMerchant),
        accountId: Long = 0L,
        txType: String = "",
    ) {
        val cleanAlias = displayAlias?.trim()?.takeUnless(SensitiveText::isSensitive)
        if (normalizedKey.isBlank() || txType == TxType.TRANSFER.name) return
        if (SensitiveText.isSensitive(rawMerchant) || SensitiveText.isSensitive(normalizedKey)) return
        if (categoryId == "social_transfer" && cleanAlias.isNullOrEmpty()) return
        val existing = runCatching {
            db.ledgerExtrasDao().findExactMerchantMemory(normalizedKey, accountId, txType)
        }.getOrNull()
        val nextAlias = cleanAlias ?: existing?.displayAlias?.takeUnless(SensitiveText::isSensitive).orEmpty()
        val nextHits = (existing?.hitCount ?: 0) + 1
        val nextCategory = categoryId.ifBlank { existing?.categoryId ?: "uncategorized" }
        db.ledgerExtrasDao().upsertMerchantMemory(
            MerchantMemoryEntity(
                merchantNormalized = normalizedKey,
                categoryId = nextCategory,
                hitCount = nextHits,
                lastUsedAt = nowMillis,
                displayAlias = nextAlias,
                accountId = accountId,
                txType = txType,
            ),
        )
    }

    fun isInstalled(): Boolean = database != null

    /** 只有当前注入的就是这个实例时才解绑，避免把别人装的库顶掉。 */
    fun uninstall(db: AppDatabase) { if (database === db) database = null }

    fun signalDao(): PendingSignalDao? = database?.pendingSignalDao()

    /** 只读暴露给 `CleanupWorker`：已有连接时复用，避免同进程并存两个 Room 实例。 */
    fun databaseOrNull(): AppDatabase? = database

    /**
     * 招行扣款 → `raw_capture_events`（脱敏，只留尾号与金额）；电商信号 → `pending_signals`。
     * 单源直录事务属阶段 10，本阶段不生成 `transactions` 行。
     */
    suspend fun persist(event: NotifyEvent): Long? {
        val db = database ?: return null
        return persistInto(db, event)
    }

    suspend fun persistInto(db: AppDatabase, event: NotifyEvent): Long? {
        return when (event) {
            is NotifyEvent.BankMovement -> null // BankNotificationLedger 在入账事务内写入脱敏结果。
            is NotifyEvent.CmbDebit -> db.rawCaptureEventDao().insert(
                RawCaptureEventEntity(
                    eventKind = EVENT_CMB_DEBIT, source = CaptureSource.CMB_APP_NOTIF,
                    packageName = event.packageName,
                    rawTextSanitized = "尾号${event.cardLast4} 扣款 ${Money.format(event.amountCents)} 元",
                    parsedAmountCents = event.amountCents, capturedAt = event.occurredAt
                )
            )
            is NotifyEvent.CmbCredit -> db.rawCaptureEventDao().insert(
                RawCaptureEventEntity(
                    eventKind = EVENT_CMB_CREDIT, source = CaptureSource.CMB_APP_NOTIF,
                    packageName = event.packageName,
                    rawTextSanitized = "尾号${event.cardLast4} 入账 ${Money.format(event.amountCents)} 元",
                    parsedAmountCents = event.amountCents, capturedAt = event.occurredAt
                )
            )
            is NotifyEvent.CmbRefund -> db.rawCaptureEventDao().insert(
                RawCaptureEventEntity(
                    eventKind = EVENT_CMB_REFUND, source = CaptureSource.CMB_APP_NOTIF,
                    packageName = event.packageName,
                    rawTextSanitized = "尾号${event.cardLast4} 退款 ${Money.format(event.amountCents)} 元",
                    parsedAmountCents = event.amountCents, capturedAt = event.occurredAt
                )
            )
            is NotifyEvent.JdFinanceRefund -> db.rawCaptureEventDao().insert(
                RawCaptureEventEntity(
                    eventKind = EVENT_JD_FINANCE_REFUND, source = CaptureSource.JD_NOTIF,
                    packageName = event.packageName,
                    // 脱敏：只写渠道类别与尾号，不写订单原文。
                    rawTextSanitized = "京东金融 ${if (event.cardLast4 != null) "尾号${event.cardLast4}" else "微信"} 退款 " +
                        "${Money.format(event.amountCents)} 元",
                    parsedAmountCents = event.amountCents, capturedAt = event.occurredAt
                )
            )
            is NotifyEvent.EcommerceSignal -> {
                val id = db.pendingSignalDao().insert(NotificationPayloadReader.toEntity(event))
                // 阶段 20 修复：信号可能比招行扣款**晚到**（微信/招行推送存在秒级乱序），
                // 这时扣款已入库且商户名为空，需要反向回填，否则收件箱一直显示「未知商户」。
                SignalBackfill.applyToExisting(db, event.signal.copy(id = id), rulesJson)
                null
            }
        }
    }

    /**
     * 阶段 10：微信/支付宝支付通知先按单源直录成账，再留一条**脱敏**原始事件。
     * **查账户 → 插交易 → 扣余额 → 写原始事件 全在一个 `withTransaction` 内**：任何一步失败都整体回滚，
     * 不会出现「流水已存在、余额没扣、重推又被 dedup 拦掉」的永久不一致；重复推送返回原行 id，绝不重复扣。
     */
    suspend fun persistPayment(intent: PaymentIntent, identity: String? = null): Long {
        val db = database ?: return 0L; return persistPaymentInto(db, intent, identity)
    }

    suspend fun persistPaymentInto(db: AppDatabase, intent: PaymentIntent, identity: String? = null): Long =
        UnifiedLedgerWriter.withIngestLock(db) {
            val token = WalletNotificationGuard.fingerprint(db, intent, identity)
            val tx = SingleSourceLedger.recordInTx(db, intent, notificationToken = token) ?: run {
                // 幂等命中：指纹已存在，直接返回原行 id，不再写第二条原始事件（退款行指纹含方向盐）。
                return@withIngestLock db.transactionDao().findByDedupHash(token)?.id ?: 0L
            }
            db.rawCaptureEventDao().insert(
                RawCaptureEventEntity(
                    eventKind = EVENT_PAYMENT, source = intent.captureSource, packageName = intent.packageName,
                    rawTextSanitized = PaymentSignal.sanitizedText(intent) +
                        (if (intent.captureSource == CaptureSource.WECHAT_NOTIF && WeChatOutgoing.isSocial(intent.kind))
                            " wxKind=" + intent.kind.name else "") +
                        if (identity != null) " notice=$token" else "",
                    parsedAmountCents = intent.amountCents,
                    linkedTransactionId = tx.id, capturedAt = intent.capturedAt )
            )
            tx.id
        }

    const val EVENT_CMB_DEBIT: String = "CMB_DEBIT"
    const val EVENT_CMB_CREDIT: String = "CMB_CREDIT"
    const val EVENT_CMB_REFUND: String = "CMB_REFUND"
    const val EVENT_JD_FINANCE_REFUND: String = "JD_FINANCE_REFUND"
    const val EVENT_PAYMENT: String = "PAYMENT"
}
