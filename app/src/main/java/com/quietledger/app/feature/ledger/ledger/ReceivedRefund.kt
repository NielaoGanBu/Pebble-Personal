package com.quietledger.app.feature.ledger.ledger

import androidx.room.withTransaction
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.entity.TransactionEntity
import com.quietledger.app.core.engine.ledger.AccountRefundRules
import com.quietledger.app.core.engine.ledger.RefundRules
import com.quietledger.app.core.model.LedgerZone
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.TimeWindows
import com.quietledger.app.core.model.TxType
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.Locale

data class RefundOption(
    val originId: Long, val date: String, val merchant: String, val paidCents: Long,
    val offsetCents: Long, val incomeCents: Long, val crossMonth: Boolean,
    val refunded: Long = 0, val available: Long = paidCents, val reason: String = "",
    val withinMonth: Boolean = true, val day: String = "", val search: String = merchant,
    val timestamp: Long = 0L,
)

/** 处理已经入账的银行退款。选择和确认共用候选规则，确认时重新校验，避免把旧预览套到已变更的账单上。 */
object ReceivedRefund {
    private val dateFormat = DateTimeFormatter.ofPattern("M月d日 HH:mm", Locale.SIMPLIFIED_CHINESE)

    fun eligible(row: TransactionEntity): Boolean =
        canLinkManually(row) && AccountRefundRules.isExplicitRefund(row.merchantRaw)

    /** 任意未忽略、未关联的收入行都允许在详情页按同账户手动查找原支出（不改变收件箱「待关联退款」判定）。 */
    fun canLinkManually(row: TransactionEntity): Boolean =
        row.type == TxType.INCOME && row.reviewStatus != ReviewStatus.IGNORED &&
            row.refundOfTxId == null && row.aaReceivableId == null

    suspend fun options(
        db: AppDatabase,
        refund: TransactionEntity,
        allowWithoutRefundWord: Boolean = false,
        manualSearch: Boolean = false,
        groups: Map<String, Set<String>> = emptyMap(),
    ): List<RefundOption> {
        val isExplicit = eligible(refund)
        if (!isExplicit && !(allowWithoutRefundWord && canLinkManually(refund))) return emptyList()
        val dao = db.transactionDao()
        val recent = refund.occurredAt - TimeWindows.refundWindowMs()
        val from = if (manualSearch) refund.occurredAt - 90L * 86_400_000 else recent
        val to = refund.occurredAt + RefundRules.DIRECTION_TOLERANCE_MS
        val alreadyById = dao.refundsForWindow(refund.accountId, from, to).groupBy { it.refundOfTxId }
        val names = MerchantNames(db.ledgerExtrasDao().getAllMerchantMemories(), groups)
        val hint = AccountRefundRules.stripRefundWords(refund.merchantRaw)
        val payer = names.of(refund, hint)
        val overseas = refund.merchantRaw.contains("跨境")
        return dao.findBetween(from, to).mapNotNull { origin ->
            if (origin.accountId != refund.accountId || origin.type != TxType.EXPENSE ||
                origin.reviewStatus == ReviewStatus.IGNORED || origin.aaReceivableId != null ||
                origin.effectiveAmountCents <= 0L
            ) return@mapNotNull null
            val shop = names.of(origin)
            val already = alreadyById[origin.id].orEmpty().sumOf { it.amountCents }
            val matches = isExplicit && AccountRefundRules.matchesBillMerchant(origin.merchantRaw, refund.merchantRaw)
            if (overseas && !matches) return@mapNotNull null
            val available = minOf(origin.effectiveAmountCents, origin.amountCents - already)
            if (available <= 0L) return@mapNotNull null
            val exact = refund.amountCents == available
            val named = shop.key.isNotBlank() && payer.key.isNotBlank()
            val reason = when {
                named && shop.key == payer.key -> if (merchantKey(shop.raw) == payer.key) "同一商家" else "商家别名"
                named && shop.group != null && (shop.group == payer.group || merchantKey(shop.group) == payer.key) -> "已归并商家"
                named && (shop.title == hint || origin.itemTitle == hint || payer.title == shop.raw) -> "商家别名"
                named && (matches || (!overseas && AccountRefundRules.matchesBillMerchant(shop.title, hint))) -> "商家名相似"
                exact -> "可退金额相同"
                else -> ""
            }
            if (!manualSearch && (!isExplicit && !exact || reason.isEmpty() && !matches)) return@mapNotNull null
            // 仅手工确认的跨境整笔退款允许正差额，普通退款仍受可退余额约束。
            if (refund.amountCents > available && (!matches || !refund.merchantRaw.contains("跨境") ||
                    available != origin.amountCents)
            ) return@mapNotNull null
            val cross = LedgerZone.yearMonthOf(refund.occurredAt) > LedgerZone.yearMonthOf(origin.occurredAt)
            val offset = if (cross) 0L else minOf(refund.amountCents, available)
            RefundOption(
                origin.id, dateFormat.format(Instant.ofEpochMilli(origin.occurredAt).atZone(LedgerZone.current)),
                shop.title, origin.amountCents,
                offset, refund.amountCents - offset, cross, already, available, reason,
                origin.occurredAt >= recent, LedgerZone.localDateOf(origin.occurredAt).toString(),
                listOf(shop.raw, shop.title, shop.label, origin.itemTitle).joinToString("|"), origin.occurredAt,
            )
        }.sortedByDescending { it.timestamp }
    }

    fun recommended(options: List<RefundOption>): List<RefundOption> =
        options.filter { it.withinMonth && it.reason.isNotBlank() }.sortedWith(
            compareBy<RefundOption> {
                when (it.reason) {
                    "同一商家" -> if (it.available == it.offsetCents + it.incomeCents) 0 else 1
                    "商家别名", "已归并商家" -> 2
                    "商家名相似" -> 3
                    else -> 4
                }
            }.thenByDescending { it.available == it.offsetCents + it.incomeCents }.thenByDescending { it.timestamp }
        ).take(3)

    suspend fun link(
        db: AppDatabase, refundId: Long, selected: RefundOption, groups: Map<String, Set<String>> = emptyMap(),
    ): Boolean = db.withTransaction {
        val dao = db.transactionDao()
        val refund = dao.findById(refundId) ?: return@withTransaction false
        if (selected !in options(db, refund, allowWithoutRefundWord = true, manualSearch = true, groups = groups)) return@withTransaction false
        val origin = dao.findById(selected.originId) ?: return@withTransaction false
        val difference = if (selected.crossMonth) 0L else selected.incomeCents
        if (dao.linkReceivedRefund(refundId, origin.id, difference, origin.categoryId) != 1) return@withTransaction false
        LedgerReconciler.recalculateOriginEffectiveInTx(db, origin.id)
        true
    }

    /** 无匹配原支出时将待关联退款按普通收入入账：仅更新审核状态与净收入统计标记，不改金额、余额及记忆库。 */
    suspend fun confirmAsOrdinaryIncome(db: AppDatabase, refundId: Long): Boolean = db.withTransaction {
        val dao = db.transactionDao()
        val row = dao.findById(refundId) ?: return@withTransaction false
        if (!eligible(row)) return@withTransaction false
        dao.confirmRefundAsOrdinaryIncome(refundId) == 1
    }
}
