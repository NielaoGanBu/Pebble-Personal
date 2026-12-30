package com.quietledger.app.core.backup
import org.json.JSONArray; import org.json.JSONObject
import org.json.JSONTokener
/** 单表数据：`rows` 的键就是真实列名，值只允许 String / Long / null。 */
data class BackupTable(val name: String, val rows: List<Map<String, Any?>>)
/** 完整备份包含版本、导出时间和各表全量行。 */
data class BackupPayload(val version: Int, val exportedAt: Long, val tables: Map<String, BackupTable>) {
    fun rows(name: String) = tables[name]?.rows.orEmpty()
    fun rowCount() = tables.values.sumOf { it.rows.size }
    companion object {
        /** 按 [BackupCodec.TABLE_ORDER] 归一化，缺失表按空表补齐（空表也能导出/恢复）。 */
        fun of(exportedAt: Long, tables: Map<String, List<Map<String, Any?>>>) = BackupPayload(
            BackupCodec.VERSION, exportedAt,
            BackupCodec.TABLE_ORDER.associateWith { BackupTable(it, tables[it].orEmpty()) })
    }
}
sealed interface DecodeResult {
    data class Valid(val payload: BackupPayload) : DecodeResult
    data class Invalid(val reason: String) : DecodeResult
}
/**
 * 全量备份编解码：用系统自带 `org.json`（不引第三方库）。严格校验 `version` 与全部必填列，
 * 非法输入返回 [DecodeResult.Invalid] 并带可展示原因，绝不抛未捕获异常。列名即 SPEC §6 真实列名。
 */
object BackupCodec {
    const val VERSION = 1
    val TABLE_ORDER = listOf("categories", "accounts", "transactions", "pending_signals",
        "raw_capture_events", "merchant_memory", "aa_receivables", "budget_configs",
        "merchant_budgets", "sync_reviews")
    /** 各表必填列；缺任一列即判非法，不做「缺列按默认值补齐」的静默降级。 */
    val REQUIRED_COLUMNS: Map<String, List<String>> = mapOf(
        "merchant_budgets" to listOf("account_id", "merchant_normalized", "mode"),
        "sync_reviews" to listOf("dedup_hash", "account_id", "amount_cents", "occurred_at", "merchant_raw",
            "is_credit", "exclude_from_budget", "origin_tx_id", "resolved"),
        "categories" to listOf("id", "name", "icon", "sort_order", "is_built_in"),
        "accounts" to listOf("id", "name", "type", "kind", "account_key", "bank_name", "card_last4",
            "balance_cents", "is_included_in_net_worth", "is_enabled", "updated_at"),
        "transactions" to listOf("id", "type", "amount_cents", "effective_amount_cents", "account_id",
            "target_account_id", "order_id", "merchant_raw", "merchant_normalized", "item_title",
            "category_id", "classify_tier", "is_first_seen", "review_status", "enrichment_state",
            "refund_of_tx_id", "aa_receivable_id", "dedup_hash", "occurred_at", "created_at"),
        "pending_signals" to listOf("id", "source", "merchant_hint", "package_name", "captured_at",
            "expires_at", "consumed"),
        "raw_capture_events" to listOf("id", "event_kind", "source", "package_name",
            "raw_text_sanitized", "parsed_amount_cents", "linked_transaction_id", "captured_at"),
        "merchant_memory" to listOf("merchant_normalized", "category_id", "hit_count", "last_used_at"),
        "aa_receivables" to listOf("id", "origin_tx_id", "total_paid_cents", "self_share_cents",
            "remaining_cents", "note", "status", "created_at"),
        "budget_configs" to listOf("month_key", "monthly_limit_cents", "fixed_reserve_cents", "updated_at"))

    /** 可选列：导出时一并写出；读取旧版（v1/v2）备份缺该列时回落默认值以保持向后兼容。 */
    val OPTIONAL_COLUMNS: Map<String, List<String>> = mapOf(
        "transactions" to listOf("merged_roles_mask", "exclude_from_budget", "exclude_from_stats", "balance_applied",
            "monthly_spread", "budget_locked", "sync_kind", "sync_previous", "alipay_bill_key",
            "payment_channel", "wechat_bill_key", "cmb_bill_key"),
        "sync_reviews" to listOf("funding_hint"),
        "merchant_memory" to listOf("display_alias", "raw_sample", "account_id", "tx_type"),
        "aa_receivables" to listOf("headcount"),
    )

    fun optionalDefault(table: String, column: String, row: Map<String, Any?> = emptyMap()): Any? = when {
        table == "transactions" && column in listOf("alipay_bill_key", "wechat_bill_key", "cmb_bill_key") -> null
        table == "transactions" && column == "payment_channel" -> ""
        table == "sync_reviews" && column == "funding_hint" -> ""
        table == "transactions" && (column == "sync_kind" || column == "sync_previous") -> ""
        table == "merchant_memory" && (column == "display_alias" || column == "raw_sample" || column == "tx_type") -> ""
        table == "aa_receivables" && column == "headcount" -> 2L
        // 与 7→8 升级一致，老校园卡余额推算流水没有实际扣款。新备份的显式标记始终优先。
        table == "transactions" && column == "balance_applied" ->
            if ((row["order_id"] as? String)?.startsWith("ecard_bal_") == true) 0L else 1L
        else -> 0L
    }

    fun allColumns(name: String): List<String> =
        REQUIRED_COLUMNS.getValue(name) + OPTIONAL_COLUMNS[name].orEmpty()

    fun encode(payload: BackupPayload): String {
        val tables = JSONObject()
        TABLE_ORDER.forEach { name ->
            val rows = JSONArray()
            val cols = allColumns(name)
            payload.rows(name).forEach { row ->
                rows.put(JSONObject().also { obj ->
                    cols.forEach { column ->
                        val v = if (column in OPTIONAL_COLUMNS[name].orEmpty()) {
                            row[column] ?: optionalDefault(name, column, row)
                        } else {
                            row[column] ?: JSONObject.NULL
                        }
                        obj.put(column, v ?: JSONObject.NULL)
                    }
                })
            }
            tables.put(name, JSONObject().put("rows", rows))
        }
        return JSONObject().put("version", VERSION).put("exportedAt", payload.exportedAt)
            .put("tables", tables).toString()
    }

    fun decode(text: String): DecodeResult {
        if (text.isBlank()) return DecodeResult.Invalid("备份内容为空")
        val root = try {
            val parser = JSONTokener(text)
            val doc = parser.nextValue() as? JSONObject ?: return DecodeResult.Invalid("备份格式非法")
            // 旧账本没有外层 format。拒绝带有加密封装的混合文件和拼接内容。
            if (doc.has("format") || parser.nextClean() != '\u0000') return DecodeResult.Invalid("备份格式非法")
            doc
        } catch (_: Exception) {
            // Android 的 JSON 异常消息可能包含整份账本。
            return DecodeResult.Invalid("JSON 解析失败，请检查备份文件")
        }
        val version = root.optInt("version", -1)
        if (version != VERSION) return DecodeResult.Invalid("不支持的备份版本 $version（当前 $VERSION）")
        val exportedAt = root.optLong("exportedAt", 0L)
        if (exportedAt <= 0L) return DecodeResult.Invalid("缺少数值字段 exportedAt")
        val tables = root.optJSONObject("tables") ?: return DecodeResult.Invalid("缺少对象字段 tables")
        val parsed = LinkedHashMap<String, BackupTable>()
        val legacy = !tables.has("merchant_budgets") && !tables.has("sync_reviews")
        for (name in TABLE_ORDER) {
            if (legacy && (name == "merchant_budgets" || name == "sync_reviews")) {
                parsed[name] = BackupTable(name, emptyList())
                continue
            }
            val node = tables.optJSONObject(name) ?: return DecodeResult.Invalid("缺少数据表 $name")
            val rows = node.optJSONArray("rows") ?: return DecodeResult.Invalid("数据表 $name 缺少数组字段 rows")
            val out = ArrayList<Map<String, Any?>>(rows.length())
            for (i in 0 until rows.length()) {
                val row = rows.optJSONObject(i) ?: return DecodeResult.Invalid("$name[$i] 必须是对象")
                out += rowOf(name, i, row) ?: return DecodeResult.Invalid(errorOf(name, i, row))
            }
            parsed[name] = BackupTable(name, out)
        }
        return DecodeResult.Valid(BackupPayload(version, exportedAt, parsed))
    }

    /** 逐列取值：必填缺列直接失败，可选列缺失回落 0L；`Long`/`Int` 归一为 Long，字符串与 null 原样保留，其它类型拒绝。 */
    private fun rowOf(name: String, index: Int, row: JSONObject): Map<String, Any?>? {
        val out = LinkedHashMap<String, Any?>()
        for (column in REQUIRED_COLUMNS.getValue(name)) {
            if (!row.has(column)) return null
            out[column] = when (val value = row.opt(column)) {
                null, JSONObject.NULL -> null
                is Int -> value.toLong(); is Long -> value; is String -> value
                else -> return null
            }
        }
        for (column in OPTIONAL_COLUMNS[name].orEmpty()) {
            val fallback = optionalDefault(name, column, out)
            out[column] = if (!row.has(column)) {
                fallback
            } else {
                when (val value = row.opt(column)) {
                    null, JSONObject.NULL -> fallback
                    is String -> if (fallback is String || fallback == null) value else return null
                    is Int -> if (fallback is Long) value.toLong() else return null
                    is Long -> if (fallback is Long) value else return null
                    else -> return null
                }
            }
        }
        return out
    }

    /** 失败原因按「第一个不合法列」精确定位，便于用户/测试看清哪一列坏了。 */
    private fun errorOf(name: String, index: Int, row: JSONObject): String {
        val column = REQUIRED_COLUMNS.getValue(name).firstOrNull { !row.has(it) }
            ?: REQUIRED_COLUMNS.getValue(name).firstOrNull {
                val v = row.opt(it)
                v != null && v != JSONObject.NULL && v !is Int && v !is Long && v !is String
            }
        return if (column == null) "$name[$index] 结构非法" else "$name[$index] 字段 $column 缺失或类型非法"
    }
}
