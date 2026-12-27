package com.quietledger.app.core.engine.classify

/** `assets/rules/categories_v1.json` 的加载与校验入口（SPEC §5）：坏 JSON 一律抛 [RuleParseException]，不返回空规则集静默降级。 */
object RuleLoader {

    fun parse(json: String): CategoryRules {
        if (json.isBlank()) throw RuleParseException("规则文件为空")
        val root = MiniJson.parse(json) as? Map<*, *> ?: throw RuleParseException("根节点必须是对象")
        val raw = root["categories"] as? List<*> ?: throw RuleParseException("缺少数组字段 categories")
        if (raw.isEmpty()) throw RuleParseException("categories 不可为空")
        val version = (root["version"] as? Number)?.toInt() ?: throw RuleParseException("缺少数值字段 version")
        val cats = raw.mapIndexed { i, node -> category(node, i) }.sortedWith(compareBy({ it.sortOrder }, { it.id }))
        val dup = cats.groupBy { it.id }.entries.firstOrNull { it.value.size > 1 }
        if (dup != null) throw RuleParseException("分类 id 重复：${dup.key}")
        return CategoryRules(version, cats)
    }

    private fun category(raw: Any?, i: Int): CategoryRule {
        val n = raw as? Map<*, *> ?: throw RuleParseException("categories[$i] 必须是对象")
        fun text(f: String) = n[f] as? String ?: throw RuleParseException("categories[$i].$f 缺失或非字符串")
        fun list(f: String): List<String> {
            val items = n[f] as? List<*> ?: throw RuleParseException("categories[$i].$f 必须是数组")
            return items.map { it as? String ?: throw RuleParseException("categories[$i].$f 含非字符串项") }
        }
        val order = (n["sortOrder"] as? Number)?.toInt() ?: throw RuleParseException("categories[$i].sortOrder 缺失或非数值")
        val regexes = list("regexes").map { p ->
            try {
                Regex(p)
            } catch (e: Exception) {
                throw RuleParseException("categories[$i].regexes 非法正则 '$p'：${e.message}")
            }
        }
        val id = text("id")
        if (id.isBlank()) throw RuleParseException("categories[$i].id 不可为空")
        return CategoryRule(id, text("name"), order, list("keywords"), regexes)
    }
}
