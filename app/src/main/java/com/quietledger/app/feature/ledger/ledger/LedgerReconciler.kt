package com.quietledger.app.feature.ledger.ledger

import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.engine.ledger.AaRules
import com.quietledger.app.core.engine.ledger.AccountRefundRules
import com.quietledger.app.core.engine.payment.PaymentIntent
import com.quietledger.app.core.model.AaReceivable
import com.quietledger.app.core.model.AaStatus
import com.quietledger.app.core.model.LedgerZone
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.TimeWindows
import com.quietledger.app.core.model.TxType

/**
 * 账本衍生字段单一事实来源重算器（必须在 Room `withTransaction` 内调用）：
 * 禁止增量加减，一律从当前未删除子行全量重算父记录状态。
 */
object LedgerReconciler {

    /** 先收到转账、后拆 AA 时，补做入账时错过的预选。只送回收件箱，不改余额、不直接核销。 */
    suspend fun revisitAaTransfersInTx(
        db: AppDatabase, pool: AaReceivable, paidAt: Long, splitAt: Long,
    ) {
        if (pool.status != AaStatus.OPEN || splitAt < paidAt) return
        val latest = minOf(splitAt, paidAt + TimeWindows.refundWindowMs())
        val dao = db.transactionDao()
        for (tx in dao.findBetween(paidAt, latest)) {
            if (tx.type != TxType.INCOME || tx.reviewStatus != ReviewStatus.AUTO_CONFIRMED) continue
            if (tx.refundOfTxId != null || tx.aaReceivableId != null || tx.excludeFromStats) continue
            if (AccountRefundRules.isExplicitRefund(tx.merchantRaw)) continue
            if (tx.categoryId != PaymentIntent.SOCIAL_TRANSFER && !tx.merchantRaw.startsWith("转账-来自")) continue
            if (AaRules.matchesRepaymentRange(tx.amountCents, pool)) {
                dao.updateReviewStatus(tx.id, ReviewStatus.PENDING)
            }
        }
    }

    /**
     * 重算原支出净额：
     * 仅累加与原支出**同月**（按 [LedgerZone] 判定）的未删除退款；
     * 跨月退款冻结历史原支出净额，不扣减 `effective_amount_cents`。
     */
    suspend fun recalculateOriginEffectiveInTx(db: AppDatabase, originTxId: Long) {
        val origin = db.transactionDao().findById(originTxId) ?: return
        val originMonth = LedgerZone.yearMonthOf(origin.occurredAt)
        val sumSameMonthRefunds = db.transactionDao().findRefundsOf(originTxId)
            .filter { it.syncKind != "AA_REFUND" && LedgerZone.yearMonthOf(it.occurredAt) == originMonth }
            .sumOf { it.amountCents }
        val aaOthersShare = origin.aaReceivableId?.let { aaId ->
            db.ledgerExtrasDao().findAaReceivable(aaId)?.let { pool ->
                (pool.totalPaidCents - pool.selfShareCents).coerceAtLeast(0L)
            }
        } ?: 0L
        val newEffective = (origin.amountCents - sumSameMonthRefunds - aaOthersShare).coerceAtLeast(0L)
        db.transactionDao().updateEffectiveAmount(originTxId, newEffective)
    }

    /**
     * 从剩余未删除回款流水全量重算 AA 池待收与结清状态；
     * 删除已结清池的回款行后，`remaining > 0` 会自动重新打开为 [AaStatus.OPEN]。
     * 若实收超出预估待收（如不能整除产生的小额溢出），结清时按实收重定最终自付额并同步重算原支出净额。
     */
    suspend fun recalculateAaPoolInTx(db: AppDatabase, aaId: Long) {
        val pool = db.ledgerExtrasDao().findAaReceivable(aaId) ?: return
        val repaid = db.transactionDao().sumAaRepaid(aaId)
        val receivableTotal = (pool.totalPaidCents - pool.selfShareCents).coerceAtLeast(0L)
        val remaining = (receivableTotal - repaid).coerceAtLeast(0L)
        val status = if (remaining == 0L) AaStatus.SETTLED else AaStatus.OPEN
        if (status == AaStatus.SETTLED && repaid > receivableTotal) {
            val finalSelfShare = (pool.totalPaidCents - repaid).coerceAtLeast(0L)
            db.ledgerExtrasDao().settleAaPool(aaId, finalSelfShare, 0L, AaStatus.SETTLED)
            recalculateOriginEffectiveInTx(db, pool.originTxId)
        } else {
            db.ledgerExtrasDao().updateAaSettlement(aaId, remaining, status)
        }
    }
}
