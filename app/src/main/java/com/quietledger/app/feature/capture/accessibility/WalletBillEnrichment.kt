package com.quietledger.app.feature.capture.accessibility

import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.entity.TransactionEntity
import com.quietledger.app.core.engine.classify.Classifier
import com.quietledger.app.core.engine.classify.MerchantNormalizer
import com.quietledger.app.core.model.*
import com.quietledger.app.feature.capture.LedgerCaptureBridge

/** 已匹配的账单只补信息。支付页和账单页可以有两个不同的商户记忆键。 */
internal suspend fun enrichWalletBill(
    db: AppDatabase, old: TransactionEntity, incoming: String, rules: String,
    placeholder: Boolean, classify: Boolean, audit: SyncTrace, markUpdate: Boolean = true,
) {
    val dao = db.transactionDao()
    if (old.reviewStatus == ReviewStatus.IGNORED) return
    val locked = old.reviewStatus == ReviewStatus.USER_CONFIRMED
    val norm = MerchantNormalizer.normalize(incoming)
    suspend fun memory(key: String) = if (key.isBlank() || old.type == TxType.TRANSFER) null
        else db.ledgerExtrasDao().findMerchantMemoryForScope(key, old.accountId, old.type.name)

    val match = memory(norm)
    val previous = if (match == null && norm != old.merchantNormalized) memory(old.merchantNormalized) else null
    val previousTitle = old.itemTitle.ifBlank { old.merchantRaw }
    val keepTitle = (locked && (!placeholder || previousTitle != old.merchantRaw)) ||
        (old.classifyTier == ClassifyTier.TIER1_MEMORY && previousTitle.isNotBlank() && previousTitle != old.merchantRaw)
    val title = when {
        keepTitle -> previousTitle
        else -> match?.displayAlias?.trim()?.takeIf { it.isNotEmpty() }
            ?: previous?.displayAlias?.trim()?.takeIf { it.isNotEmpty() } ?: incoming
    }
    val keepRaw = locked && !placeholder
    dao.updateMerchantAndEnrichment(old.id, if (keepRaw) old.merchantRaw else incoming,
        if (keepRaw) old.merchantNormalized else norm, title, old.orderId, EnrichmentState.ENRICHED)

    val learned = match ?: previous
    audit.event("enrich", "tx" to old.id, "account" to old.accountId, "type" to old.type.name,
        "status" to old.reviewStatus.name, "oldTier" to old.classifyTier.name,
        "memory" to when { match != null -> "incoming"; previous != null -> "original"; else -> "none" },
        "memoryAccount" to learned?.accountId, "aliasChanged" to (title != previousTitle),
        "locked" to locked, "oldCategory" to old.categoryId)
    if (classify && !locked && old.type != TxType.TRANSFER) {
        val memoryMap = learned?.let { mapOf(norm to it.categoryId) }.orEmpty()
        val verdict = Classifier(LedgerCaptureBridge.resolveRules(rules), memoryMap)
            .classify(incoming, old.amountCents, old.occurredAt)
        // 新名称匹配不上或只命中低优先级规则时，保留原有有效分类。
        val downgrade = old.categoryId != Classifier.UNCATEGORIZED &&
            (verdict.tier == ClassifyTier.UNCLASSIFIED || verdict.tier > old.classifyTier)
        audit.event("classify", "tx" to old.id, "tier" to verdict.tier.name, "protected" to downgrade,
            "category" to if (downgrade) old.categoryId else verdict.categoryId,
            "status" to if (downgrade) old.reviewStatus.name else verdict.reviewStatus.name)
        if (!downgrade) {
            dao.updateClassification(old.id, verdict.categoryId, verdict.tier, verdict.reviewStatus, verdict.isFirstSeen)
        }
    }
    if (markUpdate && !locked && title != previousTitle && old.syncKind.isEmpty()) {
        dao.markSync(old.id, "MERCHANT", previousTitle)
    }
}

/**
 * 同账户同资金方向匹配（允许与用户手工转换或跨源升级后的 TRANSFER 互通，严禁 INCOME 与 EXPENSE 反向互认）：
 * - EXPENSE（出账）：[TransactionEntity.accountId] == [accountId]，类型可为 EXPENSE 或 TRANSFER；
 * - INCOME（入账）：[TransactionEntity.accountId] == [accountId] 的 INCOME，或 [TransactionEntity.targetAccountId] == [accountId] 的 TRANSFER。
 */
internal fun matchesDirectionalWalletTx(
    existing: TransactionEntity,
    accountId: Long,
    expectedType: TxType,
): Boolean = when (expectedType) {
    TxType.EXPENSE -> existing.accountId == accountId &&
        (existing.type == TxType.EXPENSE || existing.type == TxType.TRANSFER)
    TxType.INCOME -> (existing.accountId == accountId && existing.type == TxType.INCOME) ||
        (existing.type == TxType.TRANSFER && existing.targetAccountId == accountId)
    TxType.TRANSFER -> existing.type == TxType.TRANSFER && existing.accountId == accountId
}
