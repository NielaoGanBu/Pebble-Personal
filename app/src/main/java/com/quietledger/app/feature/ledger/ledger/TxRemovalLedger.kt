package com.quietledger.app.feature.ledger.ledger

import androidx.room.withTransaction
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.feature.capture.accessibility.SyncTrace
import com.quietledger.app.feature.capture.accessibility.AlipayBillReview
import com.quietledger.app.core.database.entity.TransactionEntity
import com.quietledger.app.core.engine.ledger.TxRemoval
import com.quietledger.app.core.model.AccountKind
import com.quietledger.app.core.model.DedupHash
import com.quietledger.app.core.model.ReviewStatus

/**
 * 删除一笔流水的落库入口。
 *
 * 三件事在同一事务里同生共死：
 * 1. 解除引用（退款行改成指向 NULL / 级联删除、AA 池解绑）；
 * 2. 删掉流水行；
 * 3. **回滚余额**（仅当 `balanceApplied == true && reviewStatus != IGNORED` 且账户已校准时才动——与扣减逻辑严格镜像）。
 */
object TxRemovalLedger {

    /** 流水删除后「钱包余额未变动」的具体原因，供 UI 给出准确提示。 */
    enum class NoBalanceReason {
        /** 钱包尚未校准余额（`balance_cents IS NULL`）。 */
        WALLET_UNCALIBRATED,

        /** 该笔（或该组）流水入账时本就未计入余额（`balanceApplied == false` 或 `IGNORED`）。 */
        NOT_APPLIED,
    }

    sealed interface Result {
        data class Removed(val reason: NoBalanceReason = NoBalanceReason.WALLET_UNCALIBRATED) : Result

        /** 余额已在已校准账户上执行回滚（含原支出与退款抵消后净变动为 0 的情况）。 */
        data class RemovedWithBalance(val rolledBack: Map<Long, Long>) : Result

        data class Rejected(val reason: TxRemoval.Rejection) : Result
    }

    /**
     * 删除一笔。
     *
     * @param nowMillis 回滚余额时写 `accounts.updated_at`，测试可注入。
     */
    suspend fun remove(
        db: AppDatabase,
        txId: Long,
        nowMillis: Long = System.currentTimeMillis(),
    ): Result {
        return db.withTransaction {
            val row = db.transactionDao().findById(txId)
                ?: return@withTransaction Result.Rejected(TxRemoval.Rejection.NOT_FOUND)
            removeInsideTx(db, row, nowMillis, db.transactionDao().findRefundIds(txId))
        }.also {
            SyncTrace("manual").event("delete", "tx" to txId, "result" to it.javaClass.simpleName)
            if (it !is Result.Rejected) com.quietledger.app.QuietLedgerApp.notifyLedgerChanged()
        }
    }

    /**
     * 连同关联退款一并删除原支出：
     * 事务内先按每笔退款各自的 `balanceApplied` 与 `reviewStatus` 删除退款并回滚余额，
     * 再按原支出的 `balanceApplied` 删除原支出并回滚余额；若原支出仍有关联未结清 AA 池则整笔拒绝。
     */
    suspend fun removeWithRefunds(
        db: AppDatabase,
        originTxId: Long,
        nowMillis: Long = System.currentTimeMillis(),
    ): Result {
        return db.withTransaction {
            val origin = db.transactionDao().findById(originTxId)
                ?: return@withTransaction Result.Rejected(TxRemoval.Rejection.NOT_FOUND)
            val refundIds = db.transactionDao().findRefundIds(originTxId)
            if (refundIds.isEmpty()) {
                return@withTransaction removeInsideTx(db, origin, nowMillis)
            }

            val isAaOrigin = isAaOriginTx(db, origin)
            if (openAaStatusIfOrigin(db, origin, isAaOrigin) == true) {
                return@withTransaction Result.Rejected(TxRemoval.Rejection.REFERENCED_BY_AA)
            }

            val deltasList = ArrayList<Map<Long, Long>>(refundIds.size + 1)
            val refundRows = db.transactionDao().findByIds(refundIds)
            for (refund in refundRows) {
                val refundSnap = toSnapshot(refund, isTargetLiability(db, refund))
                val refundOutcome = TxRemoval.plan(refundSnap, refundIds = emptyList(), aaOpen = null)
                if (refundOutcome is TxRemoval.Outcome.Rejected) {
                    return@withTransaction Result.Rejected(refundOutcome.reason)
                }
                val refundPlan = (refundOutcome as TxRemoval.Outcome.Accepted).plan
                db.transactionDao().deleteById(refund.id)
                deltasList += rollback(db, refund, refundPlan.deltas)
            }

            // 所有关联退款均已删除后，按无退款阻塞路径规划并删除原支出
            val originSnap = toSnapshot(origin, isTargetLiability(db, origin))
            val aaOpen = openAaStatusIfOrigin(db, origin, isAaOrigin)
            val originOutcome = TxRemoval.plan(originSnap, refundIds = emptyList(), aaOpen = aaOpen)
            if (originOutcome is TxRemoval.Outcome.Rejected) {
                return@withTransaction Result.Rejected(originOutcome.reason)
            }
            val originPlan = (originOutcome as TxRemoval.Outcome.Accepted).plan
            originPlan.detachAaId?.let { db.ledgerExtrasDao().deleteAaReceivable(it) }
            db.transactionDao().deleteById(originTxId)
            if (!isAaOrigin) {
                origin.aaReceivableId?.let { aaId ->
                    LedgerReconciler.recalculateAaPoolInTx(db, aaId)
                }
            }
            deltasList += rollback(db, origin, originPlan.deltas)

            applyDeltasToResult(db, deltasList, nowMillis)
        }.also {
            SyncTrace("manual").event("delete_with_refunds", "tx" to originTxId, "result" to it.javaClass.simpleName)
            if (it !is Result.Rejected) com.quietledger.app.QuietLedgerApp.notifyLedgerChanged()
        }
    }

    private suspend fun removeInsideTx(
        db: AppDatabase,
        row: TransactionEntity,
        nowMillis: Long,
        refundIds: List<Long> = emptyList(),
    ): Result {
        val isAaOrigin = isAaOriginTx(db, row)
        val aaOpen = openAaStatusIfOrigin(db, row, isAaOrigin)
        val snapshot = toSnapshot(row, isTargetLiability(db, row))
        val outcome = TxRemoval.plan(snapshot, refundIds = refundIds, aaOpen = aaOpen)
        if (outcome is TxRemoval.Outcome.Rejected) return Result.Rejected(outcome.reason)
        val plan = (outcome as TxRemoval.Outcome.Accepted).plan
        // 先释放 AA 池对原单的外键，回款行保留，由 SET NULL 解关联。
        plan.detachAaId?.let { db.ledgerExtrasDao().deleteAaReceivable(it) }
        db.transactionDao().deleteById(row.id)
        row.refundOfTxId?.let { originId -> LedgerReconciler.recalculateOriginEffectiveInTx(db, originId) }
        if (!isAaOrigin) {
            row.aaReceivableId?.let { aaId -> LedgerReconciler.recalculateAaPoolInTx(db, aaId) }
        }
        return applyDeltasToResult(db, listOf(rollback(db, row, plan.deltas)), nowMillis)
    }

    private suspend fun rollback(db: AppDatabase, row: TransactionEntity, deltas: Map<Long, Long>): Map<Long, Long> {
        if ((AlipayBillReview.owns(row.dedupHash) || DedupHash.isCsvV2(row.dedupHash)) &&
            db.accountDao().findById(row.accountId)?.kind == AccountKind.LIABILITY) {
            return deltas.mapValues { (id, delta) -> if (id == row.accountId) -delta else delta }
        }
        return deltas
    }

    private suspend fun isAaOriginTx(db: AppDatabase, row: TransactionEntity): Boolean =
        row.aaReceivableId?.let { aaId ->
            db.ledgerExtrasDao().findAaReceivable(aaId)?.originTxId == row.id
        } ?: false

    private suspend fun openAaStatusIfOrigin(
        db: AppDatabase,
        row: TransactionEntity,
        isAaOrigin: Boolean,
    ): Boolean? {
        if (!isAaOrigin) return null
        val aaId = row.aaReceivableId ?: return null
        val remaining = db.ledgerExtrasDao().findAaReceivable(aaId)?.remainingCents ?: return null
        return remaining > 0L
    }

    private suspend fun isTargetLiability(db: AppDatabase, row: TransactionEntity): Boolean =
        row.targetAccountId?.let { db.accountDao().findById(it)?.kind == AccountKind.LIABILITY } ?: false

    private fun toSnapshot(row: TransactionEntity, targetIsLiability: Boolean): TxRemoval.Snapshot =
        TxRemoval.Snapshot(
            id = row.id,
            type = row.type,
            amountCents = row.amountCents,
            accountId = row.accountId,
            targetAccountId = row.targetAccountId,
            reviewStatus = row.reviewStatus,
            enrichmentState = row.enrichmentState,
            refundOfTxId = row.refundOfTxId,
            aaReceivableId = row.aaReceivableId,
            targetIsLiability = targetIsLiability,
            balanceApplied = row.balanceApplied,
        )

    private suspend fun applyDeltasToResult(
        db: AppDatabase,
        deltasList: List<Map<Long, Long>>,
        nowMillis: Long,
    ): Result {
        val applied = linkedMapOf<Long, Long>()
        var hadAnyPlannedDelta = false
        var hadCalibratedHit = false
        for (deltas in deltasList) {
            for ((accountId, delta) in deltas) {
                hadAnyPlannedDelta = true
                val changed = db.accountDao().applyBalanceDelta(accountId, delta, nowMillis)
                if (changed > 0) {
                    hadCalibratedHit = true
                    applied[accountId] = (applied[accountId] ?: 0L) + delta
                }
            }
        }
        return when {
            hadCalibratedHit -> Result.RemovedWithBalance(applied)
            hadAnyPlannedDelta -> Result.Removed(NoBalanceReason.WALLET_UNCALIBRATED)
            else -> Result.Removed(NoBalanceReason.NOT_APPLIED)
        }
    }
}
