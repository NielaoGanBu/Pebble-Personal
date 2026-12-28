package com.quietledger.app.core.engine.campus

import com.quietledger.app.core.model.DedupHash

/** 文本流 → 结构化流水：一笔按 `[商户名, 双时间字段, "+12.00元"]` 以时间节点为锚点前后取商户与金额，**不看下标**，任一环缺失或不严格即整条丢弃。 */
object CampusBillParser {

    /** 锚点前后最多跨过的噪声节点数；跨太多说明结构错位。 */
    const val LOOKAROUND = 3

    data class Triple(val merchant: String, val timeText: String, val amountText: String)

    /** 解析扁平文本节点序列；返回按 occurredAt 倒序（新→旧）、已按 dedupHash 去重的流水。 */
    fun parseNodes(texts: List<String>): List<CampusBillRecord> = parseTriples(
        texts.indices.mapNotNull { index ->
            if (!CampusTimeParser.isTimeNode(texts[index])) return@mapNotNull null
            val merchant = findMerchant(texts, index) ?: return@mapNotNull null
            val amount = findAmount(texts, index) ?: return@mapNotNull null
            Triple(merchant, texts[index], amount)
        }
    )

    /** 按 dedupHash 去重（保留首次出现的滚动旧副本），再按发生时间新→旧排序。 */
    fun parseTriples(triples: List<Triple>): List<CampusBillRecord> = triples.mapNotNull { toRecord(it) }
        .distinctBy { it.dedupHash }.sortedWith(compareByDescending<CampusBillRecord> { it.occurredAt }.thenBy { it.dedupHash })

    private fun toRecord(triple: Triple): CampusBillRecord? {
        val merchant = triple.merchant.trim()
        if (!CampusNoiseFilter.isMerchantCandidate(merchant)) return null
        val occurredAt = CampusTimeParser.parseOccurredAt(triple.timeText) ?: return null
        val amount = CampusAmountParser.parse(triple.amountText) ?: return null
        return CampusBillRecord(
            merchant, occurredAt, amount.cents, amount.isCredit,
            LegacyCampusTransfers.classifyType(merchant, amount.isCredit),
            DedupHash.txHash(occurredAt, amount.cents, merchant),
            CampusTimeParser.parseCreatedAt(triple.timeText)
        )
    }

    /** 往前找最近的商户候选；遇另一个时间/金额节点说明越界，宁可丢一条也不猜。 */
    private fun findMerchant(texts: List<String>, anchor: Int): String? =
        scan(texts, anchor - 1 downTo (anchor - LOOKAROUND - 1).coerceAtLeast(0), wantAmount = false)

    /** 往后找最近的金额节点；遇另一个时间节点或非金额文本说明结构错位。 */
    private fun findAmount(texts: List<String>, anchor: Int): String? =
        scan(texts, anchor + 1 until (anchor + LOOKAROUND + 1).coerceAtMost(texts.size), wantAmount = true)

    /** 逐个候选判断：噪声跳过，另一时间节点即越界；wantAmount 时只接受严格金额节点。 */
    private fun scan(texts: List<String>, indices: IntProgression, wantAmount: Boolean): String? {
        for (index in indices) {
            val candidate = texts[index].trim()
            if (candidate.isEmpty() || CampusNoiseFilter.isNoise(candidate)) continue
            if (CampusTimeParser.isTimeNode(candidate)) return null
            return if (wantAmount == CampusAmountParser.isAmountNode(candidate)) candidate else null
        }
        return null
    }
}
