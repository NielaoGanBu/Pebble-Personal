package com.quietledger.app.feature.capture.accessibility

import com.quietledger.app.feature.capture.IngestFailures

import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.BankCardLookup
import com.quietledger.app.core.database.entity.TransactionEntity
import com.quietledger.app.core.engine.campus.CampusBillRecord
import com.quietledger.app.core.engine.campus.CampusTransferRules
import com.quietledger.app.core.engine.classify.MerchantNormalizer
import com.quietledger.app.core.engine.fusion.CaptureRole
import com.quietledger.app.core.engine.notify.PackageWhitelist
import com.quietledger.app.core.model.CaptureSource
import com.quietledger.app.core.model.EnrichmentState
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.TxType
import com.quietledger.app.feature.capture.CaptureSignal
import com.quietledger.app.feature.capture.UnifiedLedgerWriter

/**
 * RPA 抓取结果落库：
 * - 消费（`-`）：`accountId = 校园卡`，扣减校园卡余额；
 * - 充值（`+` 且命中充值关键词 → TRANSFER）：在 ±5 分钟内查找 `CMB_4601` / `ALIPAY_BALANCE` 的唯一出账流水：
 *   - 若原出账流水已配对（`TRANSFER -> campus.id`），写去重留痕后直接跳过，绝不再加第二次余额；
 *   - 若原出账流水为 `EXPENSE`（已扣过原出账账户），在单事务内原地升级为 `TRANSFER(targetAccountId = campus.id)`，
 *     仅给校园卡余额加一次 `+X`（绝不重复扣减原出账账户，也绝不新建第二笔交易），并写入去重留痕。
 * - 其余入账（`+` 非充值）：记 `INCOME` 并在校园卡侧加钱。
 */
object CampusLedgerWriter {

    const val EVENT_CAMPUS_RECHARGE_LINKED: String = "CAMPUS_RECHARGE_LINKED"

    data class Outcome(
        val inserted: Int = 0,
        val rechargePending: Int = 0,
        val skipped: Int = 0,
        val failed: Int = 0,
    ) {
        val summary: String
            get() = buildString {
                append("入库 $inserted 笔")
                if (rechargePending > 0) append("，充值待人工确认 $rechargePending 笔")
                if (skipped > 0) append("，跳过 $skipped 笔")
                if (failed > 0) append("，失败 $failed 笔，详见我的")
            }
    }

    /** 已入库指纹：喂给 `startPatrol(knownHashes)` 做水位线早停，避免每屏都从头重抓。 */
    suspend fun knownHashes(db: AppDatabase): Set<String> {
        val campus = db.accountDao().findByAccountKey(CAMPUS_KEY) ?: return emptySet()
        val from = System.currentTimeMillis() - LOOKBACK_MS
        return db.transactionDao().findBetween(from, System.currentTimeMillis() + DAY_MS)
            .filter { it.accountId == campus.id || it.targetAccountId == campus.id }
            .map { it.dedupHash }.toSet()
    }

    /** 把一屏（或一次巡检累计）的记录转为 [CaptureSignal]，交由 [UnifiedLedgerWriter] 统一串行落库。 */
    suspend fun write(
        db: AppDatabase,
        records: List<CampusBillRecord>,
        rulesJson: String,
        nowMillis: Long = System.currentTimeMillis(),
    ): Outcome = IngestFailures.batch(
        records, { IngestFailures.Item("校园卡", it.occurredAt, it.amountCents) },
        Outcome(failed = 1),
        { a, b -> Outcome(a.inserted + b.inserted, a.rechargePending + b.rechargePending,
            a.skipped + b.skipped, a.failed + b.failed) },
    ) { writeAtomic(db, it, rulesJson, nowMillis) }

    private suspend fun writeAtomic(
        db: AppDatabase, records: List<CampusBillRecord>, rulesJson: String, nowMillis: Long,
    ): Outcome {
        val campus = db.accountDao().findByAccountKey(CAMPUS_KEY) ?: return Outcome(skipped = records.size)
        val cmbIds = BankCardLookup.allCmbIds(db.accountDao().getEnabled())
        val alipayId = db.accountDao().findByAccountKey(ALIPAY_KEY)?.id
        val sourceAccountIds = cmbIds + listOfNotNull(alipayId)

        var inserted = 0
        var pending = 0
        var skipped = 0
        UnifiedLedgerWriter.ingestBatch(db, rulesJson) {
            records.forEach { record ->
                if (db.transactionDao().findByDedupHash(record.dedupHash) != null ||
                    db.rawCaptureEventDao().existsTrace(
                        EVENT_CAMPUS_RECHARGE_LINKED,
                        record.amountCents,
                        record.occurredAt,
                        record.dedupHash,
                    ) > 0
                ) {
                    skipped++
                    return@forEach
                }

                if (record.type == TxType.TRANSFER) {
                    val debitTx = findUniqueCounterpart(db, campus.id, sourceAccountIds, record)
                    if (debitTx == null) {
                        pending++
                        return@forEach
                    }
                    val traced = traceIfAbsent(
                        eventKind = EVENT_CAMPUS_RECHARGE_LINKED,
                        source = CaptureSource.NEU_CAMPUS_A11Y,
                        packageName = PackageWhitelist.NEU_CAMPUS,
                        amountCents = record.amountCents,
                        occurredAt = record.occurredAt,
                        sanitized = record.dedupHash,
                        txId = null,
                    )
                    if (!traced) {
                        skipped++
                        return@forEach
                    }
                    if (debitTx.type == TxType.TRANSFER && debitTx.targetAccountId == campus.id) {
                        // 此前已配对并给校园卡加过钱：留痕后直接跳过，绝不二次加钱
                        skipped++
                        return@forEach
                    }
                    // 原地升级为 TRANSFER(出账账户 -> campus.id)，仅给校园卡加一次 +X
                    val mergedMerchant = debitTx.merchantRaw.ifBlank { record.merchant }
                    db.transactionDao().updateCrossSourceMerge(
                        id = debitTx.id,
                        type = TxType.TRANSFER,
                        effectiveAmountCents = 0L,
                        accountId = debitTx.accountId,
                        targetAccountId = campus.id,
                        merchantRaw = mergedMerchant,
                        merchantNormalized = MerchantNormalizer.normalize(mergedMerchant),
                        itemTitle = debitTx.itemTitle.ifBlank { record.merchant },
                        orderId = debitTx.orderId,
                        enrichmentState = EnrichmentState.ENRICHED,
                        mergedRolesMask = debitTx.mergedRolesMask or CaptureRole.PAYMENT_NOTIFY.bit,
                    )
                    db.transactionDao().updateClassification(
                        id = debitTx.id,
                        categoryId = "social_transfer",
                        tier = debitTx.classifyTier,
                        status = debitTx.reviewStatus,
                        isFirstSeen = debitTx.isFirstSeen,
                    )
                    db.accountDao().applyBalanceDelta(campus.id, record.amountCents, nowMillis)
                    inserted++
                    return@forEach
                }

                val signal = CaptureSignal(
                    source = CaptureSource.NEU_CAMPUS_A11Y,
                    packageName = PackageWhitelist.NEU_CAMPUS,
                    type = record.type,
                    amountCents = record.amountCents,
                    accountId = campus.id,
                    targetAccountId = null,
                    merchantRaw = record.merchant,
                    dedupHash = record.dedupHash,
                    occurredAt = record.occurredAt,
                    createdAt = record.occurredAt.coerceAtMost(nowMillis),
                    enrichmentState = EnrichmentState.RAW,
                    applyBalanceDelta = true,
                )
                when (ingest(signal)) {
                    is UnifiedLedgerWriter.ItemOutcome.Inserted -> inserted++
                    else -> skipped++
                }
            }
            if (records.isNotEmpty()) db.accountDao().touchUpdatedAt(campus.id, nowMillis)
        }
        return Outcome(inserted, pending, skipped)
    }

    /** 同金额、±5 分钟、来自招行/支付宝的**唯一**出账方；多候选/无候选返回 null（不猜）。 */
    private suspend fun findUniqueCounterpart(
        db: AppDatabase,
        campusId: Long,
        sourceAccountIds: Set<Long>,
        record: CampusBillRecord,
    ): TransactionEntity? {
        if (sourceAccountIds.isEmpty()) return null
        val window = CampusTransferRules.RECHARGE_WINDOW_MS
        val stored = db.transactionDao()
            .findByAmountWithin(record.amountCents, record.occurredAt - window, record.occurredAt + window)
            .filter {
                it.accountId in sourceAccountIds &&
                    it.refundOfTxId == null &&
                    it.reviewStatus != ReviewStatus.IGNORED &&
                    (it.type == TxType.EXPENSE || (it.type == TxType.TRANSFER && it.targetAccountId == campusId))
            }
        val byId = stored.associateBy { it.id }
        val match = CampusTransferRules.matchRechargeCounterparts(
            SELF_ID,
            record.occurredAt,
            record.amountCents,
            byId.values.map { CampusTransferRules.DebitCandidate(it.id, it.occurredAt, it.amountCents) },
            windowMs = window,
        ).singleOrNull() ?: return null
        return byId[match.debitTxId]
    }

    private const val CAMPUS_KEY = "NEU_CAMPUS"
    private const val ALIPAY_KEY = "ALIPAY_BALANCE"
    private const val SELF_ID = -1L
    private const val DAY_MS = 24L * 60L * 60L * 1000L
    private const val LOOKBACK_MS = 60L * DAY_MS
}
