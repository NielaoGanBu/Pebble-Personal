package com.quietledger.app.core.engine.classify

/**
 * 分类规则单一加载与容错缓存源（解决静默降级为「空规则集」的问题）。
 *
 * 行为契约：
 * 1. 解析成功后缓存 `(rawJson, CategoryRules)` 并清除异常状态；
 * 2. 后续加载或解析失败时，优先沿用「上一次成功缓存」；
 * 3. 从未成功过时，使用与 `SeedData` 对齐的 9 个内置基础分类兜底，绝不返回空分类表；
 * 4. 保留最近一次失败原因 [lastFailureMessage]，供上层打日志并在「采集与权限」页明确提示用户。
 */
object CategoryRulesSource {

    private val lock = Any()

    @Volatile
    private var cachedJson: String? = null

    @Volatile
    private var lastGood: CategoryRules? = null

    @Volatile
    var lastFailureMessage: String? = null
        private set

    fun install(json: String): CategoryRules = synchronized(lock) {
        if (cachedJson == json) {
            lastGood?.let { cached ->
                lastFailureMessage = null
                return cached
            }
        }
        try {
            val parsed = RuleLoader.parse(json)
            cachedJson = json
            lastGood = parsed
            lastFailureMessage = null
            parsed
        } catch (t: Throwable) {
            lastFailureMessage = t.message ?: t.javaClass.simpleName
            throw t
        }
    }

    fun resolve(
        json: String,
        onFallback: ((String) -> Unit)? = null,
    ): CategoryRules {
        val currentJson = cachedJson
        val currentRules = lastGood
        if (currentJson != null && currentRules != null && currentJson == json) {
            return currentRules
        }
        return synchronized(lock) {
            val recheckedJson = cachedJson
            val recheckedRules = lastGood
            if (recheckedJson != null && recheckedRules != null && recheckedJson == json) {
                return@synchronized recheckedRules
            }
            if (json.isBlank()) {
                val msg = "规则文件为空，使用${if (recheckedRules != null) "上次成功缓存" else "内置基础分类"}"
                if (recheckedRules == null) lastFailureMessage = msg
                onFallback?.invoke(msg)
                return@synchronized recheckedRules ?: builtInFallbackRules()
            }
            runCatching {
                RuleLoader.parse(json).also { parsed ->
                    cachedJson = json
                    lastGood = parsed
                    lastFailureMessage = null
                }
            }.getOrElse { err ->
                val reason = err.message ?: err.javaClass.simpleName
                val msg = "分类规则解析失败（$reason），已降级"
                lastFailureMessage = reason
                onFallback?.invoke(msg)
                recheckedRules ?: builtInFallbackRules()
            }
        }
    }

    fun markFailure(reason: String) {
        synchronized(lock) {
            lastFailureMessage = reason.ifBlank { "分类规则加载失败" }
        }
    }

    fun resetForTest() {
        synchronized(lock) {
            cachedJson = null
            lastGood = null
            lastFailureMessage = null
        }
    }

    /** 与 `SeedData.categories()` 9 个内置分类一一对应（避免外部 rules JSON 损坏时全盘沦为待分类）。 */
    fun builtInFallbackRules(): CategoryRules = CategoryRules(
        version = 1,
        categories = listOf(
            CategoryRule("dining", "餐饮", 1, listOf("美团", "饿了么", "麦当劳", "肯德基", "瑞幸", "星巴克", "食堂", "餐厅"), emptyList()),
            CategoryRule("shopping", "网购", 2, listOf("淘宝", "天猫", "京东", "拼多多", "抖音", "闲鱼"), emptyList()),
            CategoryRule("social_transfer", "转账", 3, listOf("转账", "红包", "提现", "零钱通"), emptyList()),
            CategoryRule("transport", "交通", 4, listOf("滴滴", "高德", "地铁", "公交", "高铁", "12306", "中石化"), emptyList()),
            CategoryRule("daily", "日用", 5, listOf("超市", "便利店", "罗森", "7-Eleven", "名创优品", "屈臣氏"), emptyList()),
            CategoryRule("utilities", "水电/通讯", 6, listOf("电费", "水费", "燃气", "话费", "中国移动", "中国联通", "中国电信", "校园网"), emptyList()),
            CategoryRule("entertainment", "娱乐", 7, listOf("网易云", "腾讯视频", "爱奇艺", "B站", "电影", "Steam"), emptyList()),
            CategoryRule("medical", "医疗", 8, listOf("医院", "药房", "大药房", "诊所", "体检"), emptyList()),
            CategoryRule("education", "学习", 9, listOf("图书", "书店", "复印", "打印", "教育", "培训"), emptyList()),
            CategoryRule("uncategorized", "待分类", 99, emptyList(), emptyList()),
        ),
    )
}
