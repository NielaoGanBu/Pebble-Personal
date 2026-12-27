package com.quietledger.app.core.engine.classify

import com.quietledger.app.core.model.ClassifyTier
import com.quietledger.app.core.model.ReviewStatus
import java.time.Instant
import java.time.ZoneOffset

/** SPEC §5 分类裁决；`reviewStatus` 直接落库，`isFirstSeen` 只在规则首见时为 true。 */
data class Classification(
    val categoryId: String,
    val tier: ClassifyTier,
    val isFirstSeen: Boolean,
    val reviewStatus: ReviewStatus
)

/**
 * 四级离线分类器（SPEC §5）：记忆 → JSON 规则 → 时段启发 → 未分类。
 * 纯 Kotlin 纯函数：不读数据库、不碰系统时钟、不读 `Locale.getDefault()`；记忆与「已见过的规则商户」由调用方传入。
 * 时段启发只兜「商户名缺失或只是裸扣款文案」的招行/校园 POS 行：三餐窗口内的小额支出猜 `dining` 并置 PENDING；
 * 有明确商户名却没命中规则的一律不猜，直接进收件箱。
 */
class Classifier(
    private val rules: CategoryRules,
    /** 归一化商户名 → 分类 id（`merchant_memory` 的快照）。 */
    private val memories: Map<String, String> = emptyMap(),
    /** 已被规则命中过的归一化商户名，把 `isFirstSeen` 收窄到真正的第一次。 */
    private val seenRuleMerchants: Set<String> = emptySet()
) {

    fun classify(merchantRaw: String, amountCents: Long, occurredAtMillis: Long): Classification {
        val normalized = MerchantNormalizer.normalize(merchantRaw)
        memories[normalized]?.let {
            return Classification(it, ClassifyTier.TIER1_MEMORY, false, ReviewStatus.AUTO_CONFIRMED)
        }
        rules.match(merchantRaw)?.let { rule ->
            val first = normalized.isNotEmpty() && normalized !in seenRuleMerchants
            return Classification(rule.id, ClassifyTier.TIER2_RULE, first, ReviewStatus.AUTO_CONFIRMED)
        }
        if (amountCents > 0L && occurredAtMillis > 0L && isBareDebit(normalized)) {
            val hour = Instant.ofEpochMilli(occurredAtMillis).atZone(CAMPUS_ZONE).hour
            if (MEAL_WINDOWS.any { hour in it } && amountCents <= CAMPUS_MEAL_MAX_CENTS) {
                return Classification(CATEGORY_DINING, ClassifyTier.TIER3_HEURISTIC, false, ReviewStatus.PENDING)
            }
        }
        return Classification(UNCATEGORIZED, ClassifyTier.UNCLASSIFIED, false, ReviewStatus.PENDING)
    }

    private fun isBareDebit(normalized: String): Boolean =
        normalized.isEmpty() || BARE_DEBIT_MARKERS.any { normalized.contains(it) }

    companion object {
        /** SPEC §5 兜底分类 id，与 `categories_v1.json` 及数据库种子一致。 */
        const val UNCATEGORIZED = "uncategorized"
        const val CATEGORY_DINING = "dining"

        /** 校园卡三餐窗口（北京时间，左闭右开），与阶段 3 `CampusTimeParser.PAGE_ZONE` 同口径。 */
        val CAMPUS_ZONE: ZoneOffset = ZoneOffset.ofHours(8)
        val MEAL_WINDOWS: List<IntRange> = listOf(6..9, 11..13, 17..19)

        /** 食堂一顿的上限（¥50），超过就不猜餐饮。 */
        const val CAMPUS_MEAL_MAX_CENTS = 50_00L
        private val BARE_DEBIT_MARKERS = listOf("扣款", "消费", "pos", "快捷支付", "商户")
    }
}
