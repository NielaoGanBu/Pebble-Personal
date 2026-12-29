package com.quietledger.app.core.backup

import com.quietledger.app.core.engine.classify.MerchantNormalizer
import com.quietledger.app.core.privacy.SensitiveText

private typealias BackupRow = Map<String, Any?>

/** 新快照和旧文件恢复共用同一策略。只改备份副本，不修改源账本。 */
internal object BackupPrivacy {
    fun minimize(payload: BackupPayload, keepMergedReviewNames: Boolean = false): BackupPayload {
        val transactions = payload.rows("transactions")
        val ids = transactions.mapNotNullTo(hashSetOf()) { it["id"] as? Long }
        val reviews = payload.rows("sync_reviews")
        val pending = reviews.filter { it["resolved"] == 0L }.mapNotNullTo(hashSetOf()) {
            (it["dedup_hash"] as? String)?.substringAfterLast(':')
        }
        // 归一化会去掉邮箱里的 @ 和点，不能只检查归一化后的文本。
        val sensitiveNames = hashSetOf<String>()
        fun collectName(row: BackupRow, column: String) {
            val raw = row[column] as? String ?: return
            if (SensitiveText.isSensitive(raw)) {
                MerchantNormalizer.normalize(raw).takeIf { it.isNotBlank() }?.let(sensitiveNames::add)
            }
        }
        transactions.forEach { collectName(it, "merchant_raw") }
        reviews.forEach { collectName(it, "merchant_raw") }
        payload.rows("merchant_memory").forEach { collectName(it, "raw_sample") }
        // 旧版会用归一化名称回填标题，随后还可能把旧标题复制到同步记录里。
        fun BackupRow.cleanMerchantFields(vararg columns: String): BackupRow {
            var result = this
            for (column in columns) {
                if (get(column) in sensitiveNames || sensitive(column)) result = result + (column to "")
            }
            return result
        }
        fun unsafeName(row: BackupRow) =
            row["merchant_normalized"] in sensitiveNames || row.sensitive("merchant_normalized")

        return payload.copy(tables = payload.tables.mapValues { (name, table) ->
            val rows = when (name) {
                "pending_signals" -> emptyList()
                "raw_capture_events" -> table.rows.mapNotNull { receipt(it, ids, pending) }
                "merchant_memory" -> table.rows.filterNot(::unsafeName).map {
                    it.cleanMerchantFields("display_alias") + ("raw_sample" to "")
                }
                "merchant_budgets" -> table.rows.filterNot(::unsafeName)
                "transactions" -> transactions.map { row ->
                    val cleaned = row.cleanMerchantFields("item_title", "sync_previous")
                    if (unsafeName(row) || row["merchant_raw"] in sensitiveNames || row.sensitive("merchant_raw")) {
                        cleaned + mapOf("merchant_raw" to "", "merchant_normalized" to "")
                    } else cleaned
                }
                "sync_reviews" -> reviews.map { row ->
                    // 本机合并记录在删除原流水后可能重开，只保留重新匹配所需的正常商户。
                    val merged = keepMergedReviewNames && (row["origin_tx_id"] as? Long ?: 0L) > 0L
                    val cleaned = row.cleanMerchantFields("funding_hint", "merchant_raw")
                    if (row["resolved"] == 1L && !merged) cleaned + ("merchant_raw" to "") else cleaned
                }
                // 领域模型要求账户名和分类名非空，替换展示名时不能带出任意文本主键。
                "accounts" -> table.rows.mapIndexed { index, row ->
                    row.clean("bank_name").safeName("账户", index)
                }
                "categories" -> table.rows.mapIndexed { index, row -> row.safeName("分类", index) }
                "aa_receivables" -> table.rows.map { it.clean("note") }
                else -> table.rows
            }
            table.copy(rows = rows)
        })
    }

    private fun BackupRow.sensitive(column: String) = (get(column) as? String)?.let(SensitiveText::isSensitive) == true

    private fun BackupRow.safeName(label: String, index: Int): BackupRow {
        if (!sensitive("name")) return this
        val number = this["_rid"] as? Long ?: this["id"] as? Long ?: (index + 1).toLong()
        return this + ("name" to "$label $number")
    }

    private fun BackupRow.clean(vararg columns: String): BackupRow {
        var result = this
        for (column in columns) if (sensitive(column)) result = result + (column to "")
        return result
    }

    // 只重建匹配器真正读取的字段。普通摘要即使未被敏感词规则命中也不导出。
    private val scanKinds = setOf("CSV_IMPORT", "CMB_A11Y_BILL", "CMB_OCR_BILL", "CMB_A11Y_QUERY")
    private val bankKinds = setOf("BANK_DEBIT", "BANK_CREDIT", "CMB_DEBIT", "CMB_CREDIT")
    private val token = Regex("""notice=(?:sms-|wxp-(?:TRANSFER_OUT|RED_PACKET_OUT)-)?[a-f0-9]{64}""")
    private val marker = Regex(
        """sms=[a-f0-9]{64}|channel=(?:-|WECHAT|TENPAY|ALIPAY|OTHER|UNKNOWN)|""" +
            """decision=(?:insert|merge|held|held-replay|replay|confirmed)|confirmed=(?:merge|new)|""" +
            """wxKind=(?:TRANSFER_OUT|RED_PACKET_OUT)""",
    )
    private val cardSuffix = Regex("""尾号[0-9]{4}""")

    private fun receipt(row: BackupRow, ids: Set<Long>, pending: Set<String>): BackupRow? {
        val kind = row["event_kind"] as? String ?: return null
        val linked = row["linked_transaction_id"] in ids
        if (row.sensitive("package_name")) return null
        if (kind in scanKinds) return if (linked) row + ("raw_text_sanitized" to "") else null
        if (kind !in bankKinds && kind != "PAYMENT" && kind != "WALLET_NOTICE_HELD" && kind != "WECHAT_PAGE_HELD") return null
        val text = row["raw_text_sanitized"] as? String ?: return null
        val parts = text.splitToSequence(' ').filter {
            token.matches(it) || marker.matches(it) || kind == "CMB_DEBIT" && cardSuffix.matches(it)
        }.distinct().toList()
        if (!linked && parts.none { token.matches(it) && it.substringAfter('=') in pending }) return null
        if (kind == "PAYMENT" && parts.none { it.startsWith("wxKind=") }) return null
        // 现有匹配器依赖 notice= 的行首、wxKind= 的前导空格和 channel= 后的分隔符。
        val prefix = if (kind == "PAYMENT") " " else ""
        val summary = parts.joinToString(" ", prefix = prefix, postfix = " ")
        return row + ("raw_text_sanitized" to summary)
    }
}
