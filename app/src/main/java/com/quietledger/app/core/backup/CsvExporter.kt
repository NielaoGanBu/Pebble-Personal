package com.quietledger.app.core.backup
import com.quietledger.app.core.model.Money
import java.time.Instant; import java.time.ZoneOffset; import java.time.format.DateTimeFormatter
/**
 * 流水 CSV 导出（RFC 4180）：表头固定，金额按「元」两位小数，字段含 `,`/`"`/换行时整段加引号并把 `"` 双写。
 * 行数据来自备份快照的 `transactions` 原始行，不依赖 Room，可在 JVM 单测里直接验证。
 */
object CsvExporter {
    const val HEADER = "occurredAt,type,amountCents,effectiveAmountCents,account,category,merchant,reviewStatus"
    /** 账本统一按北京时间解释，不用系统默认时区。 */
    val EXPORT_ZONE: ZoneOffset = ZoneOffset.ofHours(8)
    private val TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
    private const val CRLF = "\r\n"
    /** 时间按北京时间输出到秒。两列金额均为元，保留历史列名。行尾 CRLF。 */
    fun export(
        transactions: List<Map<String, Any?>>, accountNames: Map<Long, String> = emptyMap(),
        categoryNames: Map<String, String> = emptyMap(),
    ): String = buildString {
        append(HEADER).append(CRLF)
        // 跨月退款可能不改变原单净额。八列无法记录关联，给两端加标记，防止回导为普通收支。
        val refunded = transactions.mapNotNullTo(hashSetOf()) { it["refund_of_tx_id"] as? Long }
        transactions.sortedByDescending { (it["occurred_at"] as? Long) ?: 0L }.forEach { row ->
            val categoryId = (row["category_id"] as? String).orEmpty()
            append(timeOf(row["occurred_at"])).append(',')
            append((row["type"] as? String).orEmpty()).append(',')
            append(yuan((row["amount_cents"] as? Long) ?: 0L)).append(',')
            append(yuan((row["effective_amount_cents"] as? Long) ?: 0L)).append(',')
            append(escape(accountNames[(row["account_id"] as? Long) ?: 0L].orEmpty())).append(',')
            append(escape(categoryNames[categoryId] ?: categoryId)).append(',')
            append(escape(merchantOf(row))).append(',')
            append((row["review_status"] as? String).orEmpty())
            when {
                row["refund_of_tx_id"] != null || row["id"] in refunded -> append(":REFUND")
                row["aa_receivable_id"] != null -> append(":AA")
                row["exclude_from_budget"] == 1L || row["exclude_from_stats"] == 1L ||
                    row["monthly_spread"] == 1L || row["budget_locked"] == 1L -> append(":CUSTOM")
            }
            append(CRLF)
        }
    }
    /**
     * 分 → 元两位小数，纯字符串运算（`-1100` → `-11.00`）。
     * **必须去掉 `Money.format` 的千分位逗号**：CSV 逗号是列分隔符，`1,234.56` 会把金额列切成两列（RFC 4180 只在显式加引号时才允许字段含逗号，而数值列不该被引号包裹）。
     */
    fun yuan(cents: Long): String = Money.format(cents).replace(",", "")
    /** RFC 4180 §2.6/2.7 + 防表格公式注入：前导 `=`/`+`/`-`/`@` 加 `'` 前缀；含分隔符/引号/换行加引号并双写 `"`。 */
    fun escape(value: String): String {
        val safe = protectFormula(value)
        return if (safe.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) {
            "\"" + safe.replace("\"", "\"\"") + "\""
        } else {
            safe
        }
    }
    private val FORMULA_PREFIXES = charArrayOf('=', '+', '-', '@')
    internal fun protectFormula(value: String): String =
        if (value.isNotEmpty() && value[0] in FORMULA_PREFIXES) "'$value" else value

    internal fun unprotectFormula(value: String): String =
        if (value.length > 1 && value[0] == '\'' && value[1] in FORMULA_PREFIXES) value.drop(1) else value
    private fun timeOf(value: Any?): String {
        val millis = value as? Long ?: return ""
        return if (millis <= 0L) "" else TIME.format(Instant.ofEpochMilli(millis).atZone(EXPORT_ZONE))
    }
    /** 商户列优先展示归一化名，空则回退原始文案（与 UI 的 rowOf 同口径）。 */
    private fun merchantOf(row: Map<String, Any?>): String =
        (row["merchant_normalized"] as? String).orEmpty().ifBlank { (row["merchant_raw"] as? String).orEmpty() }
}
