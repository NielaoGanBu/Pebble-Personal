package com.quietledger.app.feature.capture

import androidx.room.withTransaction
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.SeedData
import com.quietledger.app.core.database.entity.RawCaptureEventEntity
import com.quietledger.app.core.database.entity.TransactionEntity
import com.quietledger.app.core.engine.classify.Classifier
import com.quietledger.app.core.engine.classify.MerchantNormalizer
import com.quietledger.app.core.engine.fusion.FusionTx
import com.quietledger.app.core.engine.fusion.role
import com.quietledger.app.core.engine.ledger.AaRules
import com.quietledger.app.core.model.AaReceivable
import com.quietledger.app.core.model.AaStatus
import com.quietledger.app.core.model.AccountKind
import com.quietledger.app.core.model.CaptureSource
import com.quietledger.app.core.model.ClassifyTier
import com.quietledger.app.core.model.DedupHash
import com.quietledger.app.core.model.EnrichmentState
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.TxType
import com.quietledger.app.core.privacy.SensitiveText
import com.quietledger.app.feature.capture.review.AlipayBillReview
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 统一采集信号（绞杀者模式中间层）：
 * 所有通知和短信渠道先把原始解析结果映射为 [CaptureSignal]，
 * 再统一交由 [UnifiedLedgerWriter] 执行「查重 → 跨源融合 → 分类 → 落库 → 余额/留痕」。
 */
data class CaptureSignal(
    val source: CaptureSource,
    val packageName: String,
    val type: TxType,
    val amountCents: Long,
    val effectiveAmountCents: Long = amountCents,
    val accountId: Long,
    val targetAccountId: Long? = null,
    val merchantRaw: String,
    val merchantNormalized: String = MerchantNormalizer.normalize(merchantRaw),
    val itemTitle: String = merchantRaw,
    val dedupHash: String,
    val occurredAt: Long,
    val createdAt: Long = occurredAt,
    val enrichmentState: EnrichmentState = EnrichmentState.RAW,
    val orderId: String? = null,
    val refundOfTxId: Long? = null,
    /** 非空时跳过离线分类器，直接使用指定分类（如内部转账 social_transfer）。 */
    val fixedCategoryId: String? = null,
    /** 分类器返回 UNCLASSIFIED 时的兜底分类（如社交转账保留 social_transfer）。 */
    val fallbackCategoryId: String? = null,
    val fixedClassifyTier: ClassifyTier? = null,
    val fixedReviewStatus: ReviewStatus? = null,
    /** 入库前是否尝试与 ±60s 互补银行卡行跨源合并（SPEC §4.1 规则 A）。 */
    val allowCrossSourceMerge: Boolean = false,
    /** 入库后是否按交易方向更新相关账户余额；同时写入 `balance_applied`，删除时只回滚真正改过的余额。 */
    val applyBalanceDelta: Boolean = false,
    /** 仅对普通 EXPENSE 生效：不计入本月预算/今日可花。 */
    val excludeFromBudget: Boolean = false,
    /** 可选脱敏留痕事件名；非空时在落库后写入 raw_capture_events（0 元行仅写留痕）。 */
    val traceEventKind: String? = null,
    val zeroTraceEventKind: String? = null,
    val traceSanitizedText: String? = null,
)

/**
 * 全项目唯一统一入账管线：
 * 1. 使用协程 [Mutex] 串行化所有渠道写入，防止通知和短信同秒上报导致竞态双记；
 * 2. 在 Room `withTransaction` 内统一完成「查重 → 跨源融合 → 四级分类 → 落库 → 余额更新 → 脱敏留痕」。
 */
object UnifiedLedgerWriter {

    private val ingestMutex = Mutex()

    sealed interface ItemOutcome {
        data class Inserted(val entity: TransactionEntity) : ItemOutcome
        data class Merged(val targetId: Long) : ItemOutcome
        data object ZeroTraced : ItemOutcome
        data object Skipped : ItemOutcome
    }

    /**
     * 串行事务内批量入账：允许调用方在事务内执行自定义前/后置逻辑（如动态建卡、更新账户活跃时间），
     * 同时保证所有渠道共享同一把 [ingestMutex] 与事务边界。
     */
    suspend fun ingestBatch(
        db: AppDatabase,
        rulesJson: String = LedgerCaptureBridge.rulesJson,
        block: suspend IngestSession.() -> Unit,
    ) {
        withIngestLock(db) {
            val session = createSession(db, rulesJson)
            session.block()
        }
    }

    /** 在统一互斥锁与 Room 事务内执行任意入账逻辑（供需要自定义返回值的协调器使用）。 */
    suspend fun <T> withIngestLock(
        db: AppDatabase,
        block: suspend () -> T,
    ): T = ingestMutex.withLock {
        db.withTransaction { block() }
    }

    /** 事务内单条入账入口：调用方须已持有 [withIngestLock] 或处于外层 `db.withTransaction` 中。 */
    suspend fun ingestInTx(
        db: AppDatabase,
        signal: CaptureSignal,
        rulesJson: String = LedgerCaptureBridge.rulesJson,
        nearDuplicateCheck: (suspend (AppDatabase) -> Boolean)? = null,
    ): ItemOutcome = createSession(db, rulesJson).ingest(signal, nearDuplicateCheck)

    private suspend fun createSession(db: AppDatabase, rulesJson: String): IngestSession {
        val allMemories = db.ledgerExtrasDao().getAllMerchantMemories()
        val memoryIndex = ScopedMerchantMemories(allMemories)
        val rules = LedgerCaptureBridge.resolveRules(rulesJson)
        return IngestSession(db, rules, memoryIndex, rulesJson)
    }

    /** 在已有 `ingestMutex` + `withTransaction` 上下文中执行单条信号入库。 */
    class IngestSession internal constructor(
        val db: AppDatabase,
        private val rules: com.quietledger.app.core.engine.classify.CategoryRules,
        private val memoryIndex: ScopedMerchantMemories,
        private val rulesJson: String,
    ) {
        suspend fun ingest(
            signal: CaptureSignal,
            nearDuplicateCheck: (suspend (AppDatabase) -> Boolean)? = null,
        ): ItemOutcome {
            // 所有采集渠道在融合、分类和记忆学习前共用最后一道检查。保留金额、时间及原去重键。
            val unsafeMerchant = SensitiveText.isSensitive(signal.merchantRaw) ||
                SensitiveText.isSensitive(signal.merchantNormalized)
            val unsafeTitle = SensitiveText.isSensitive(signal.itemTitle) ||
                (unsafeMerchant && signal.itemTitle == signal.merchantNormalized)
            val clean = if (!unsafeMerchant && !unsafeTitle) signal else signal.copy(
                merchantRaw = if (unsafeMerchant) "" else signal.merchantRaw,
                merchantNormalized = if (unsafeMerchant) "" else signal.merchantNormalized,
                itemTitle = if (unsafeTitle) "" else signal.itemTitle,
            )
            return ingestChecked(clean, nearDuplicateCheck)
        }

        private suspend fun ingestChecked(
            signal: CaptureSignal,
            nearDuplicateCheck: (suspend (AppDatabase) -> Boolean)?,
        ): ItemOutcome {
            if (db.transactionDao().findByDedupHash(signal.dedupHash) != null) {
                return ItemOutcome.Skipped
            }
            if (signal.amountCents <= 0L) {
                val kind = signal.zeroTraceEventKind ?: signal.traceEventKind
                val text = signal.traceSanitizedText
                if (kind != null && text != null &&
                    traceIfAbsent(db, kind, signal.source, signal.packageName, signal.amountCents, signal.occurredAt, text, null)
                ) {
                    return ItemOutcome.ZeroTraced
                }
                return ItemOutcome.Skipped
            }
            if (nearDuplicateCheck != null && nearDuplicateCheck(db)) {
                return ItemOutcome.Skipped
            }
            if (signal.allowCrossSourceMerge && signal.type == TxType.EXPENSE) {
                val incoming = FusionTx(
                    id = 0L,
                    amountCents = signal.amountCents,
                    occurredAt = signal.occurredAt,
                    source = signal.source,
                    merchantRaw = signal.merchantRaw,
                    mergedRolesMask = signal.source.role().bit,
                )
                CrossSourceMerger.tryMergeInTx(
                    db = db,
                    incoming = incoming,
                    rulesJson = rulesJson,
                    incomingAccountId = signal.accountId,
                    incomingType = signal.type,
                    incomingTargetAccountId = signal.targetAccountId,
                )?.let { return ItemOutcome.Merged(it.targetId) }
            }

            val scopedMemory = if (signal.type == TxType.TRANSFER) {
                null
            } else {
                memoryIndex.find(signal.merchantNormalized, signal.accountId, signal.type)
            }
            val verdict = if (signal.fixedCategoryId == null) {
                val scopedMap = if (scopedMemory != null) {
                    mapOf(signal.merchantNormalized to scopedMemory.categoryId)
                } else {
                    emptyMap()
                }
                Classifier(rules, scopedMap).classify(signal.merchantRaw, signal.amountCents, signal.occurredAt)
            } else {
                null
            }
            val categoryId = when {
                signal.fixedCategoryId != null -> signal.fixedCategoryId
                verdict != null && verdict.tier == ClassifyTier.UNCLASSIFIED && signal.fallbackCategoryId != null ->
                    signal.fallbackCategoryId
                verdict != null -> verdict.categoryId.ifBlank { SeedData.CATEGORY_UNCATEGORIZED }
                else -> SeedData.CATEGORY_UNCATEGORIZED
            }
            val aaHit = signal.fixedReviewStatus != ReviewStatus.IGNORED &&
                signal.type == TxType.INCOME && signal.refundOfTxId == null &&
                db.ledgerExtrasDao().findAaByStatus(AaStatus.OPEN).any { pool ->
                    AaRules.matchesRepaymentRange(
                        signal.amountCents,
                        AaReceivable(
                            id = pool.id,
                            originTxId = pool.originTxId,
                            totalPaidCents = pool.totalPaidCents,
                            selfShareCents = pool.selfShareCents,
                            remainingCents = pool.remainingCents,
                            headcount = pool.headcount,
                            note = pool.note,
                            status = pool.status,
                            createdAt = pool.createdAt,
                        ),
                    )
                }
            val finalReviewStatus = when {
                signal.fixedReviewStatus == ReviewStatus.IGNORED -> ReviewStatus.IGNORED
                aaHit -> ReviewStatus.PENDING
                else -> signal.fixedReviewStatus ?: verdict?.reviewStatus ?: ReviewStatus.PENDING
            }
            val resolvedItemTitle = scopedMemory?.displayAlias?.trim()
                ?.takeIf { it.isNotEmpty() && !SensitiveText.isSensitive(it) }
                ?: signal.itemTitle
            val entity = TransactionEntity(
                type = signal.type,
                amountCents = signal.amountCents,
                effectiveAmountCents = signal.effectiveAmountCents,
                accountId = signal.accountId,
                targetAccountId = signal.targetAccountId,
                orderId = signal.orderId,
                merchantRaw = signal.merchantRaw,
                merchantNormalized = signal.merchantNormalized,
                itemTitle = resolvedItemTitle,
                categoryId = categoryId,
                classifyTier = signal.fixedClassifyTier ?: verdict?.tier ?: ClassifyTier.UNCLASSIFIED,
                isFirstSeen = verdict?.isFirstSeen ?: false,
                reviewStatus = finalReviewStatus,
                enrichmentState = signal.enrichmentState,
                refundOfTxId = signal.refundOfTxId,
                dedupHash = signal.dedupHash,
                occurredAt = signal.occurredAt,
                createdAt = signal.createdAt,
                mergedRolesMask = signal.source.role().bit,
                excludeFromBudget = signal.excludeFromBudget &&
                    (signal.type == TxType.EXPENSE || finalReviewStatus == ReviewStatus.IGNORED),
                // 记下这一笔是否真的动了余额，删除时据此决定要不要回滚。
                balanceApplied = signal.applyBalanceDelta,
            )
            val id = db.transactionDao().insert(entity)

            autoRecordRealMerchantMemory(entity)

            if (signal.applyBalanceDelta) {
                applyMoves(db, signal)
            }
            if (signal.traceEventKind != null && signal.traceSanitizedText != null) {
                traceIfAbsent(
                    db = db,
                    eventKind = signal.traceEventKind,
                    source = signal.source,
                    packageName = signal.packageName,
                    amountCents = signal.amountCents,
                    occurredAt = signal.occurredAt,
                    sanitized = signal.traceSanitizedText,
                    txId = id,
                )
            }
            return ItemOutcome.Inserted(entity.copy(id = id))
        }

        suspend fun traceIfAbsent(
            eventKind: String,
            source: CaptureSource,
            packageName: String,
            amountCents: Long,
            occurredAt: Long,
            sanitized: String,
            txId: Long? = null,
        ): Boolean = traceIfAbsent(db, eventKind, source, packageName, amountCents, occurredAt, sanitized, txId)

        private suspend fun autoRecordRealMerchantMemory(entity: TransactionEntity) {
            if (
                entity.type == TxType.TRANSFER ||
                entity.categoryId == "social_transfer" ||
                entity.reviewStatus == ReviewStatus.IGNORED ||
                entity.merchantNormalized.isBlank()
            ) return
            if (isPlaceholderForMemory(entity.merchantRaw)) return
            if (memoryIndex.hasExact(entity.merchantNormalized, entity.accountId, entity.type)) return
            if (db.ledgerExtrasDao().findExactMerchantMemory(entity.merchantNormalized, entity.accountId, entity.type.name) != null) {
                return
            }
            val mem = com.quietledger.app.core.database.entity.MerchantMemoryEntity(
                merchantNormalized = entity.merchantNormalized,
                categoryId = entity.categoryId,
                // 自动收录尚无用户确认。手动记账、修改分类或别名后计数转正。
                hitCount = 0,
                lastUsedAt = entity.occurredAt,
                displayAlias = "",
                accountId = entity.accountId,
                txType = entity.type.name,
            )
            db.ledgerExtrasDao().upsertMerchantMemory(mem)
            memoryIndex.markExactRecorded(mem)
        }

        private fun isPlaceholderForMemory(raw: String): Boolean {
            val trimmed = raw.trim()
            return AlipayCmbCrossMerger.isPlaceholderMerchant(trimmed) ||
                trimmed == "餐费支出" || trimmed == "微信红包" || trimmed == "微信转账"
        }

        private suspend fun applyMoves(db: AppDatabase, signal: CaptureSignal) {
            val cents = signal.amountCents
            // 与 TxRemovalLedger.rollback 按同一去重键判断，支付宝通知和历史账单核对都用正数表示待还。
            val debt = (AlipayBillReview.owns(signal.dedupHash) || DedupHash.isCsvV2(signal.dedupHash)) &&
                db.accountDao().findById(signal.accountId)?.kind == AccountKind.LIABILITY
            val debit = if (debt) cents else -cents
            val moves = if (signal.type == TxType.TRANSFER) {
                val target = signal.targetAccountId ?: return
                // 待还额按正数保存，转入负债账户时减少欠款，与删除时的回滚方向相反。
                val liability = db.accountDao().findById(target)?.kind == AccountKind.LIABILITY
                listOf(signal.accountId to debit, target to if (liability) -cents else cents)
            } else {
                listOf(signal.accountId to if (signal.type == TxType.EXPENSE) debit else -debit)
            }
            moves.forEach { (accountId, delta) ->
                db.accountDao().applyBalanceDelta(accountId, delta, signal.occurredAt)
            }
        }

        private suspend fun traceIfAbsent(
            db: AppDatabase,
            eventKind: String,
            source: CaptureSource,
            packageName: String,
            amountCents: Long,
            occurredAt: Long,
            sanitized: String,
            txId: Long?,
        ): Boolean {
            val dao = db.rawCaptureEventDao()
            if (SensitiveText.isSensitive(sanitized)) return false
            if (txId == null && dao.existsTrace(eventKind, amountCents, occurredAt, sanitized) > 0) {
                return false
            }
            dao.insert(
                RawCaptureEventEntity(
                    eventKind = eventKind,
                    source = source,
                    packageName = packageName,
                    rawTextSanitized = sanitized,
                    parsedAmountCents = amountCents,
                    linkedTransactionId = txId,
                    capturedAt = occurredAt,
                ),
            )
            return true
        }
    }
}
