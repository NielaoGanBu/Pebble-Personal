package com.quietledger.app.feature.capture.accessibility

import com.quietledger.app.feature.capture.IngestFailures

import androidx.room.withTransaction
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.entity.TransactionEntity
import com.quietledger.app.core.engine.classify.CategoryRules
import com.quietledger.app.core.engine.classify.Classifier
import com.quietledger.app.core.engine.classify.MerchantNormalizer
import com.quietledger.app.core.engine.reconcile.BillReconciler
import com.quietledger.app.core.model.ClassifyTier
import com.quietledger.app.core.model.EnrichmentState
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.TxType
import com.quietledger.app.feature.capture.LedgerCaptureBridge
import com.quietledger.app.feature.capture.UnifiedLedgerWriter

/**
 * 手机端账单核对落库协调器：
 * 把 [BillReconciler.plan] 产出的「对齐 / 补商户 / 补漏账」在单事务内原子写回 Room，
 * 补录的漏账进入收件箱（`PENDING`），补全商户后按规则重跑分类（绝不覆盖 `USER_CONFIRMED`）。
 */
object BillPatrolReconciler {

    data class Report(
        val scanned: Int,
        val matched: Int,
        val merchantEnriched: Int,
        val backfilled: Int,
        val failed: Int = 0,
    )

    suspend fun reconcileAndApply(
        db: AppDatabase,
        scraped: List<BillReconciler.ScrapedBillRow>,
        rulesJson: String = LedgerCaptureBridge.rulesJson,
    ): Report = IngestFailures.batch(
        scraped, { IngestFailures.Item("账单补录", it.occurredAt, it.amountCents) },
        Report(1, 0, 0, 0, failed = 1),
        { a, b -> Report(a.scanned + b.scanned, a.matched + b.matched, a.merchantEnriched + b.merchantEnriched,
            a.backfilled + b.backfilled, a.failed + b.failed) },
    ) { writeAtomic(db, it, rulesJson) }

    private suspend fun writeAtomic(
        db: AppDatabase, scraped: List<BillReconciler.ScrapedBillRow>, rulesJson: String,
    ): Report {
        if (scraped.isEmpty()) return Report(0, 0, 0, 0)
        val minAt = scraped.minOf { it.occurredAt } - BillReconciler.DRIFT_WINDOW_MS
        val maxAt = scraped.maxOf { it.occurredAt } + BillReconciler.DRIFT_WINDOW_MS

        return UnifiedLedgerWriter.withIngestLock(db) {
            val localRows = db.transactionDao().findBetween(minAt, maxAt)
                .filter { it.refundOfTxId == null && (it.type == TxType.EXPENSE || it.type == TxType.INCOME) }
                .map { BillReconciler.LocalTxRow(it.id, it.type, it.amountCents, it.occurredAt, it.merchantRaw) }

            val plan = BillReconciler.plan(scraped, localRows)
            val accountsByKey = db.accountDao().getAll().associateBy { it.accountKey }
            val memoryIndex = com.quietledger.app.feature.capture.ScopedMerchantMemories(
                db.ledgerExtrasDao().getAllMerchantMemories(),
            )
            val rules = runCatching { LedgerCaptureBridge.parseRules(rulesJson) }.getOrElse { CategoryRules(1, emptyList()) }

            var enriched = 0
            var backfilled = 0

            for (action in plan.actions) {
                when (action) {
                    is BillReconciler.Action.Matched -> Unit
                    is BillReconciler.Action.EnrichMerchant -> {
                        val row = db.transactionDao().findById(action.localTxId) ?: continue
                        val norm = MerchantNormalizer.normalize(action.newMerchant)
                        val resolvedTitle = com.quietledger.app.feature.capture.LedgerCaptureBridge.resolveAliasTitle(
                            db,
                            norm,
                            row.itemTitle.ifBlank { action.newMerchant },
                            accountId = row.accountId,
                            txType = row.type,
                        )
                        db.transactionDao().updateMerchantAndEnrichment(
                            id = row.id,
                            merchantRaw = action.newMerchant,
                            merchantNormalized = norm,
                            itemTitle = resolvedTitle,
                            orderId = null,
                            enrichmentState = EnrichmentState.ENRICHED,
                        )
                        if (row.reviewStatus != ReviewStatus.USER_CONFIRMED) {
                            val scopedMem = memoryIndex.find(norm, row.accountId, row.type)
                                ?.let { mapOf(norm to it.categoryId) }.orEmpty()
                            val verdict = Classifier(rules, scopedMem).classify(action.newMerchant, row.amountCents, row.occurredAt)
                            db.transactionDao().updateClassification(
                                id = row.id,
                                categoryId = verdict.categoryId,
                                tier = verdict.tier,
                                status = verdict.reviewStatus,
                                isFirstSeen = verdict.isFirstSeen,
                            )
                        }
                        enriched++
                    }
                    is BillReconciler.Action.BackfillMissing -> {
                        val r = action.row
                        val account = accountsByKey[r.accountKey]?.takeIf { it.isEnabled } ?: continue
                        if (db.transactionDao().findByDedupHash(r.dedupHash) != null) continue
                        val normBackfill = MerchantNormalizer.normalize(r.merchantRaw)
                        val scopedMem = memoryIndex.find(normBackfill, account.id, r.type)
                            ?.let { mapOf(normBackfill to it.categoryId) }.orEmpty()
                        val verdict = Classifier(rules, scopedMem).classify(r.merchantRaw, r.amountCents, r.occurredAt)
                        val categoryId = if (verdict.tier == ClassifyTier.UNCLASSIFIED && r.categoryId.isNotBlank()) {
                            r.categoryId
                        } else {
                            verdict.categoryId
                        }
                        val resolvedBackfillTitle = com.quietledger.app.feature.capture.LedgerCaptureBridge.resolveAliasTitle(
                            db,
                            normBackfill,
                            r.merchantRaw.ifBlank { "账单补录" },
                            accountId = account.id,
                            txType = r.type,
                        )
                        val entity = TransactionEntity(
                            type = r.type,
                            amountCents = r.amountCents,
                            effectiveAmountCents = r.amountCents,
                            accountId = account.id,
                            merchantRaw = r.merchantRaw,
                            merchantNormalized = normBackfill,
                            itemTitle = resolvedBackfillTitle,
                            categoryId = categoryId,
                            classifyTier = verdict.tier,
                            isFirstSeen = verdict.isFirstSeen,
                            reviewStatus = ReviewStatus.PENDING,
                            enrichmentState = EnrichmentState.ENRICHED,
                            dedupHash = r.dedupHash,
                            occurredAt = r.occurredAt,
                            createdAt = r.occurredAt,
                        )
                        val id = db.transactionDao().insert(entity)
                        if (id > 0L) {
                            val delta = if (r.type == TxType.EXPENSE) -r.amountCents else r.amountCents
                            db.accountDao().applyBalanceDelta(account.id, delta, r.occurredAt)
                            backfilled++
                        }
                    }
                }
            }
            Report(
                scanned = scraped.size,
                matched = plan.matchedCount,
                merchantEnriched = enriched,
                backfilled = backfilled,
            )
        }
    }

}
