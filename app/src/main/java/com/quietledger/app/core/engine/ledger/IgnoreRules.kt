package com.quietledger.app.core.engine.ledger

import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.Transaction

/**
 * SPEC §4.2 「忽略防重复抓」：不物理删除，只置 `IGNORED` 并**保留** `dedupHash`，
 * 后续扫表/重推靠唯一索引与去重指纹继续挡下，保证重复导入后仍只有 1 条。
 */
object IgnoreRules {

    sealed interface IgnoreOutcome {
        data class Ignored(val tx: Transaction) : IgnoreOutcome
        data class Rejected(val reason: String) : IgnoreOutcome
    }

    fun ignore(tx: Transaction): IgnoreOutcome {
        if (tx.id <= 0L) return IgnoreOutcome.Rejected("忽略必须针对已入库交易")
        if (tx.reviewStatus == ReviewStatus.IGNORED) return IgnoreOutcome.Ignored(tx)
        if (tx.resolvedDedupHash().isBlank()) return IgnoreOutcome.Rejected("缺少去重指纹，忽略后无法防重抓")
        // 只改状态：amountCents / effectiveAmountCents / dedupHash / refundOfTxId 原样保留。
        return IgnoreOutcome.Ignored(tx.copy(reviewStatus = ReviewStatus.IGNORED))
    }

    /** 再次导入时按指纹判重；已忽略的行**仍参与**判重，绝不因为被忽略而放行。 */
    fun findDuplicate(incoming: Transaction, existing: Iterable<Transaction>): Transaction? {
        val hash = incoming.resolvedDedupHash()
        if (hash.isBlank()) return null
        return existing.firstOrNull { it.resolvedDedupHash() == hash }
    }

    /** 去重后的导入结果：重复即幂等丢弃，返回「未新增」判定。 */
    data class ImportDecision(val inserted: List<Transaction>, val duplicates: List<Transaction>)

    fun dedupeOnImport(incoming: Iterable<Transaction>, existing: Iterable<Transaction>): ImportDecision {
        val seen = existing.map { it.resolvedDedupHash() }.toMutableSet()
        val inserted = mutableListOf<Transaction>()
        val duplicates = mutableListOf<Transaction>()
        incoming.forEach { tx ->
            val hash = tx.resolvedDedupHash()
            if (!seen.add(hash)) duplicates += tx else inserted += tx
        }
        return ImportDecision(inserted, duplicates)
    }
}
