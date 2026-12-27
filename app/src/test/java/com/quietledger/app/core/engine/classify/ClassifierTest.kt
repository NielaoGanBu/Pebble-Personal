package com.quietledger.app.core.engine.classify

import com.quietledger.app.core.model.ClassifyTier
import com.quietledger.app.core.model.ReviewStatus
import java.io.File
import java.time.Instant
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** SPEC §5：四级分类、`isFirstSeen` 只首见一次、记忆反哺、坏 JSON 报错、Locale 无关。 */
class ClassifierTest {
    private val rules = RuleLoader.parse(readRuleJson())

    /** 北京时间某点 → UTC 毫秒。 */
    private fun at(hour: Int): Long = Instant.parse("2026-01-05T00:00:00Z").toEpochMilli() + (hour - 8) * 3_600_000L

    private fun assertOut(r: Classification, tier: ClassifyTier, category: String, status: ReviewStatus) {
        assertEquals(tier, r.tier); assertEquals(category, r.categoryId); assertEquals(status, r.reviewStatus)
    }

    @Test
    fun testTier1MemoryWins() {
        val memories = mapOf(MerchantNormalizer.normalize("瑞幸咖啡(花园店)") to "shopping")
        val r = Classifier(rules, memories).classify("瑞幸咖啡(花园店)", 1_800L, at(12))
        assertOut(r, ClassifyTier.TIER1_MEMORY, "shopping", ReviewStatus.AUTO_CONFIRMED)
        assertFalse("记忆命中不算首见", r.isFirstSeen)
    }

    @Test
    fun testTier2RuleIsAutoConfirmedAndFirstSeenOnlyOnce() {
        val first = Classifier(rules).classify("拼多多平台商户-某某旗舰店", 2_990L, at(12))
        assertOut(first, ClassifyTier.TIER2_RULE, "shopping", ReviewStatus.AUTO_CONFIRMED)
        assertTrue("规则首见标 isFirstSeen", first.isFirstSeen)
        val seen = setOf(MerchantNormalizer.normalize("瑞幸咖啡"))
        val second = Classifier(rules, seenRuleMerchants = seen).classify("瑞幸咖啡", 1_500L, at(12))
        assertOut(second, ClassifyTier.TIER2_RULE, "dining", ReviewStatus.AUTO_CONFIRMED)
        assertFalse("同商户第二次不再是首见", second.isFirstSeen)
        assertTrue(Classifier(rules).classify("瑞幸咖啡", 1_500L, at(12)).isFirstSeen)
    }

    @Test
    fun testHeuristicAndUnclassifiedAlwaysPending() {
        assertOut(Classifier(rules).classify("招行信用卡扣款", 1_500L, at(12)),
            ClassifyTier.TIER3_HEURISTIC, "dining", ReviewStatus.PENDING)
        assertOut(Classifier(rules).classify("招行信用卡扣款", 1_500L, at(3)),
            ClassifyTier.UNCLASSIFIED, Classifier.UNCATEGORIZED, ReviewStatus.PENDING)
        assertOut(Classifier(rules).classify("某不知名小店", 8_800L, at(3)),
            ClassifyTier.UNCLASSIFIED, "uncategorized", ReviewStatus.PENDING)
        assertOut(Classifier(rules).classify("招行信用卡扣款", 99_00L, at(12)),
            ClassifyTier.UNCLASSIFIED, Classifier.UNCATEGORIZED, ReviewStatus.PENDING)
    }

    @Test
    fun testUserCorrectionFeedsMemoryBackToTier1() {
        val update = MemoryWriter.recordCorrection("  瑞幸咖啡（花园店） ", "social_transfer", 1_767_225_600_000L)
        assertEquals("瑞幸咖啡 花园店", update.merchantNormalized); assertEquals(1, update.hitCount)
        val again = MemoryWriter.recordCorrection("瑞幸咖啡（花园店）", "social_transfer", 1_767_229_200_000L, 1)
        assertEquals(2, again.hitCount)
        val merged = MemoryWriter.merge(MemoryWriter.merge(emptyList(), update), again)
        assertEquals("同键只保留一条记忆", 1, merged.size); assertEquals(2, merged.single().hitCount)
        val r = Classifier(rules, MemoryWriter.asClassifierMemory(merged)).classify("瑞幸咖啡(花园店)", 1_500L, at(12))
        assertOut(r, ClassifyTier.TIER1_MEMORY, "social_transfer", ReviewStatus.AUTO_CONFIRMED)
        assertFalse("反哺后不再进收件箱", r.isFirstSeen)
    }

    @Test
    fun testMalformedJsonAndBlankMerchantThrow() {
        val broken = listOf(
            "{ \"version\": 1, \"categories\": [ ", "{ \"categories\": [] }", "{ \"version\": 1 }",
            "{ \"version\": 1, \"categories\": [ { \"id\": \"x\" } ] }",
            "{ \"version\": 1, \"categories\": [ { \"id\": \"x\", \"name\": \"X\", \"sortOrder\": 1, \"keywords\": [], \"regexes\": [\"[bad\"] } ] }",
            ""
        )
        broken.forEach { json ->
            var msg: String? = null
            try { RuleLoader.parse(json) } catch (e: RuleParseException) { msg = e.message }
            assertNotNull("坏 JSON 必须抛 RuleParseException：$json", msg)
            assertTrue("异常消息应指明解析失败：$msg", msg!!.contains("categories_v1.json"))
        }
        var thrown = false
        try { MemoryWriter.recordCorrection("   ", "dining", 1L) } catch (e: IllegalArgumentException) { thrown = true }
        assertTrue("空商户名不可写记忆", thrown)
        assertEquals("瑞幸咖啡", MemoryWriter.recordCorrection("瑞幸咖啡", "dining", 1L).merchantNormalized)
    }

    @Test
    fun testChineseKeywordsIgnoreDefaultLocale() {
        val original = Locale.getDefault()
        try {
            val outcomes = listOf(Locale.TRADITIONAL_CHINESE, Locale.SIMPLIFIED_CHINESE).map { locale ->
                Locale.setDefault(locale)
                val c = Classifier(rules)
                listOf(c.classify("东大风味食堂", 1_200L, at(12)), c.classify("微信红包-张三", 5_000L, at(20)),
                    c.classify("瑞幸咖啡", 1_500L, at(12))) to MerchantNormalizer.normalize("微信支付-瑞幸咖啡（花园店）")
            }
            assertEquals("zh-TW 与 zh-CN 结果必须一致", outcomes[0], outcomes[1])
            assertTrue(outcomes[0].second.contains("瑞幸咖啡"))
            assertFalse(outcomes[0].second.contains("（"))
        } finally {
            Locale.setDefault(original)
        }
    }

    /** Gradle 单测工作目录是模块目录 `app/`，向上最多 5 层找 `app/src/main/assets/rules`。 */
    private fun readRuleJson(): String {
        var dir = File("").absoluteFile
        repeat(6) {
            val f = File(dir, "app/src/main/assets/rules/categories_v1.json")
            if (f.isFile) return f.readText()
            dir = dir.parentFile ?: return@repeat
        }
        throw AssertionError("未找到 app/src/main/assets/rules/categories_v1.json")
    }
}
