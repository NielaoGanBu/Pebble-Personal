package com.quietledger.app.core.privacy

import com.quietledger.app.core.backup.BackupPayload
import com.quietledger.app.core.backup.BackupPrivacy
import com.quietledger.app.core.database.dao.TransactionDao
import com.quietledger.app.core.database.entity.TransactionEntity
import com.quietledger.app.core.engine.classify.MerchantNormalizer
import com.quietledger.app.core.model.ReviewStatus

/** 归一化可能已去掉邮箱中的 @ 和点，删掉原文前先检查能否从它派生出该键。 */
internal fun sensitiveKey(name: String, raw: String): Boolean =
    SensitiveText.isSensitive(name) ||
        (SensitiveText.isSensitive(raw) && name == MerchantNormalizer.normalize(raw))

/** 只能在删除事务内、流水删除成功后调用。旧记忆无法判定来源时保留分类。 */
internal suspend fun TransactionDao.removeTransactionTraces(row: TransactionEntity) {
    // 重新扫描已合并后删除的账单会重新挂起核对，原本正常的商户名仍用于匹配和分类。
    for (review in resolvedReviewsForRemoval(row.id)) {
        val clean = review.copy(
            merchantRaw = review.merchantRaw.takeUnless { sensitiveKey(it, row.merchantRaw) }.orEmpty(),
            fundingHint = review.fundingHint.takeUnless(SensitiveText::isSensitive).orEmpty(),
        )
        if (clean != review) sanitizeReview(clean)
    }
    val receipts = linkedReceipts(row.id)
    if (receipts.isNotEmpty()) {
        // 招行待核对通知有时只把该流水当作候选。沿用备份的白名单，去掉候选关联和自由文本。
        val pending = if (receipts.any { "notice=" in it.rawTextSanitized }) reviews() else emptyList()
        val retained = if (pending.isEmpty()) emptyMap() else {
            val input = BackupPayload.of(0L, mapOf(
                "sync_reviews" to pending.map { mapOf("resolved" to 0L, "dedup_hash" to it.dedupHash) },
                "raw_capture_events" to receipts.map {
                    mapOf("id" to it.id, "event_kind" to it.eventKind, "package_name" to it.packageName,
                        "raw_text_sanitized" to it.rawTextSanitized)
                },
            ))
            BackupPrivacy.minimize(input).rows("raw_capture_events")
                .associate { it["id"] as Long to it["raw_text_sanitized"] as String }
        }
        for (receipt in receipts) {
            val summary = retained[receipt.id]
            if (summary == null) removeReceipt(receipt.id) else detachReceipt(receipt.id, summary)
        }
    }

    val name = row.merchantNormalized.ifBlank { MerchantNormalizer.normalize(row.merchantRaw) }
    if (name.isBlank()) return
    val unsafe = sensitiveKey(name, row.merchantRaw)
    if (unsafe) clearMerchantBudget(row.accountId, name)
    for (memory in memoriesForRemoval(name, row.accountId, row.type.name)) {
        if (unsafe || sensitiveKey(name, memory.rawSample)) {
            forgetMemory(memory)
            continue
        }
        // 旧版自动收录会把首次采集的名称和时间原样复制，手动确认、通用行及有别名的行除外。
        val legacyAuto = memory.hitCount == 1 && memory.rawSample.isNotBlank() &&
            memory.rawSample == row.merchantRaw && memory.lastUsedAt == row.occurredAt &&
            memory.categoryId == row.categoryId && row.reviewStatus != ReviewStatus.USER_CONFIRMED
        val automatic = memory.accountId != 0L && memory.displayAlias.isBlank() &&
            (memory.hitCount == 0 || legacyAuto)
        val lastUse = if (automatic) lastMerchantUse(name, row.accountId, row.type.name) else memory.lastUsedAt
        if (lastUse == null) {
            forgetMemory(memory)
        } else {
            val clean = memory.copy(
                rawSample = "",
                displayAlias = memory.displayAlias.takeUnless(SensitiveText::isSensitive).orEmpty(),
                hitCount = if (automatic) 0 else memory.hitCount,
                lastUsedAt = lastUse,
            )
            if (clean != memory) sanitizeMemory(clean)
        }
    }
}
