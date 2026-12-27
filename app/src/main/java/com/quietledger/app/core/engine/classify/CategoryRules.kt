package com.quietledger.app.core.engine.classify

/** SPEC §5 一条可配置分类：关键词子串命中 + 正则全匹配，规则与代码分离。 */
data class CategoryRule(
    val id: String,
    val name: String,
    val sortOrder: Int,
    val keywords: List<String>,
    val regexes: List<Regex>
) {
    /** 关键词两侧都归一化并去空白后做子串包含（标点/空白不影响）。 */
    fun keywordHit(compact: String): Boolean = keywords.any { kw ->
        val k = MerchantNormalizer.normalize(kw).replace(" ", "")
        k.isNotEmpty() && compact.contains(k)
    }
    /** 正则全匹配：跑在去空白的归一化文本上，`.*拼多多平台商户.*` 才能命中。 */
    fun regexHit(compact: String): Boolean = regexes.any { it.matches(compact) }
}

/** `categories_v1.json` 的解析结果；匹配时按语义特异性优先级（具体行业优先于通用电商兜底 `shopping`）。 */
data class CategoryRules(val version: Int, val categories: List<CategoryRule>) {
    fun match(merchantRaw: String): CategoryRule? {
        val compact = MerchantNormalizer.normalize(merchantRaw).replace(" ", "")
        if (compact.isEmpty()) return null
        return categories
            .sortedBy { MATCH_PRIORITY[it.id] ?: it.sortOrder }
            .firstOrNull { it.keywordHit(compact) || it.regexHit(compact) }
    }

    companion object {
        private val MATCH_PRIORITY: Map<String, Int> = mapOf(
            "dining" to 1,
            "education" to 2,
            "medical" to 3,
            "transport" to 4,
            "utilities" to 5,
            "entertainment" to 6,
            "daily" to 7,
            "social_transfer" to 8,
            "shopping" to 9,
            "uncategorized" to 99,
        )
    }
}
