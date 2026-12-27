package com.quietledger.app.core.engine.classify

import com.quietledger.app.core.model.MerchantMemory

/**
 * SPEC §5 记忆反哺：用户改一次分类就 upsert `merchant_memory`，下次同商户直接 `TIER1_MEMORY`。
 * 纯函数，只产出待写入的快照；落库交给阶段 4 的 `LedgerExtrasDao.upsertMerchantMemory`。
 */
object MemoryWriter {

    /** 一条待 upsert 的商户记忆；`hitCount` 已累加、`lastUsedAt` 已刷新。 */
    data class MemoryUpdate(
        val merchantNormalized: String,
        val categoryId: String,
        val hitCount: Int,
        val lastUsedAt: Long
    ) {
        fun toMemory(): MerchantMemory = MerchantMemory(merchantNormalized, categoryId, hitCount, lastUsedAt)
    }

    /** 命中一次即写、`hitCount` 累加、`lastUsedAt` 刷新；`previousHits` 为已有记忆命中次数。 */
    fun recordCorrection(merchantRaw: String, categoryId: String, now: Long, previousHits: Int = 0): MemoryUpdate {
        require(categoryId.isNotBlank()) { "分类 id 不可为空，改分类必须落到具体分类" }
        require(previousHits >= 0) { "历史命中次数不可为负" }
        val normalized = MerchantNormalizer.normalize(merchantRaw)
        require(normalized.isNotEmpty()) { "商户名归一化后为空，无法写入商户记忆" }
        return MemoryUpdate(normalized, categoryId, previousHits + 1, now)
    }

    /** 把一条修正合并进已有记忆（同键覆盖、其余保持原序），返回新列表。 */
    fun merge(existing: List<MerchantMemory>, update: MemoryUpdate): List<MerchantMemory> {
        val next = update.toMemory()
        val idx = existing.indexOfFirst { it.merchantNormalized == next.merchantNormalized }
        return if (idx < 0) existing + next else existing.toMutableList().also { it[idx] = next }
    }

    /** 供 [Classifier] 直接消费的记忆快照：归一化商户名 → 分类 id。 */
    fun asClassifierMemory(memories: Iterable<MerchantMemory>): Map<String, String> =
        memories.associate { it.merchantNormalized to it.categoryId }
}
