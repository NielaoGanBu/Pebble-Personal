package com.quietledger.app.core.privacy

import android.database.Cursor
import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import com.quietledger.app.core.backup.BackupPayload
import com.quietledger.app.core.backup.BackupPrivacy
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.feature.ledger.ledger.MerchantGroupMap
import com.quietledger.app.feature.ledger.ledger.MerchantGroups
import com.quietledger.app.feature.ledger.ledger.merchantKey
import java.security.MessageDigest

private typealias CleanupRow = Map<String, Any?>

/** 只把计数和校验值带出事务，预览界面不持有商户、消息或账单原文。 */
internal object PrivacyCleanup {
    data class Preview(
        val transactions: Int,
        val memories: Int,
        val forgotten: Int,
        val budgets: Int,
        val reviews: Int,
        val signals: Int,
        val receipts: Int,
        val otherNamesAndNotes: Int,
        val merchantGroups: Int,
        private val revision: List<Byte>,
    ) {
        val total get() = transactions + memories + forgotten + budgets + reviews + signals + receipts +
            otherNamesAndNotes + merchantGroups
    }

    suspend fun preview(
        db: AppDatabase, now: Long = System.currentTimeMillis(), groups: MerchantGroups = MerchantGroups(null),
    ): Preview {
        val snapshot = groups.read()
        return db.withTransaction { plan(db.openHelper.readableDatabase, now, snapshot).preview }
    }

    /** 同一事务重新计算，连命中数量相同但对象已替换的情况也需要再次预览。 */
    suspend fun confirm(
        db: AppDatabase, expected: Preview, now: Long = System.currentTimeMillis(),
        groups: MerchantGroups = MerchantGroups(null),
    ): Boolean = groups.withLedgerChange { snapshot, replace ->
        db.withTransaction {
            val sql = db.openHelper.writableDatabase
            val current = plan(sql, now, snapshot)
            if (expected != current.preview) return@withTransaction false
            current.changes.forEach { it.applyTo(sql) }
            replace(current.groups)
            true
        }
    }

    // 只读取筛选和定位所需的列。允许写入的列另行列举，避免导出策略变化影响金额或去重键。
    private val columns = mapOf(
        "transactions" to "id,account_id,type,merchant_raw,merchant_normalized,item_title,sync_previous",
        "merchant_memory" to "merchant_normalized,account_id,tx_type,category_id,hit_count,display_alias,raw_sample",
        "merchant_budgets" to "account_id,merchant_normalized",
        "sync_reviews" to "dedup_hash,resolved,origin_tx_id,merchant_raw,funding_hint",
        "raw_capture_events" to "event_kind,package_name,linked_transaction_id,raw_text_sanitized",
        "pending_signals" to "merchant_hint,package_name,expires_at,consumed",
        "accounts" to "name,bank_name",
        "categories" to "id,name",
        "aa_receivables" to "note",
    )
    private val editable = mapOf(
        "transactions" to listOf("merchant_raw", "merchant_normalized", "item_title", "sync_previous"),
        "merchant_memory" to listOf("display_alias", "raw_sample"),
        "sync_reviews" to listOf("merchant_raw", "funding_hint"),
        "raw_capture_events" to listOf("raw_text_sanitized"),
        "accounts" to listOf("name", "bank_name"),
        "categories" to listOf("name"),
        "aa_receivables" to listOf("note"),
    )
    private val deletable = setOf("merchant_memory", "merchant_budgets", "raw_capture_events", "pending_signals")

    private class Change(val table: String, val rowId: Long, val fields: Map<String, Any?>?) {
        fun applyTo(db: SupportSQLiteDatabase) {
            if (fields == null) {
                check(table in deletable)
                db.execSQL("DELETE FROM $table WHERE rowid=?", arrayOf(rowId))
            } else {
                val assignments = fields.keys.joinToString(",") { "$it=?" }
                db.execSQL("UPDATE $table SET $assignments WHERE rowid=?", (fields.values + rowId).toTypedArray())
            }
        }
    }

    private class Plan(val preview: Preview, val changes: List<Change>, val groups: MerchantGroupMap)

    /** 归并成员保存的是去过空格、标点的键，邮箱等需用清理前的名称反查。 */
    private fun cleanGroups(
        rows: Map<String, List<CleanupRow>>, groups: MerchantGroupMap, digest: MessageDigest,
    ): MerchantGroupMap {
        if (groups.isEmpty()) return groups
        val unsafe = hashSetOf<String>()
        fun collect(text: String) {
            if (SensitiveText.isSensitive(text)) merchantKey(text).takeIf { it.isNotBlank() }?.let(unsafe::add)
        }
        groups.keys.forEach(::collect)
        val names = mapOf(
            "transactions" to listOf("merchant_raw", "item_title"),
            "merchant_memory" to listOf("display_alias", "raw_sample"),
            "sync_reviews" to listOf("merchant_raw"),
        )
        for ((table, fields) in names) {
            for (row in rows.getValue(table)) {
                for (field in fields) {
                    (row[field] as? String)?.let(::collect)
                }
            }
        }
        fun sensitive(name: String) = SensitiveText.isSensitive(name) || merchantKey(name) in unsafe
        val cleaned = groups.toMutableMap()
        for ((label, members) in groups.toSortedMap()) {
            val remove = sensitive(label)
            val kept = if (remove) emptySet() else members.filterNotTo(mutableSetOf(), ::sensitive)
            if (!remove && kept == members) continue
            if (kept.size < 2) cleaned.remove(label) else cleaned[label] = kept
            // 同数量的改名、换成员和清理范围变化都必须重新预览。
            fun add(value: String) = digest.update("${value.length}:$value".toByteArray())
            add("merchant_groups")
            add(label)
            add(members.size.toString())
            members.sorted().forEach(::add)
            add(kept.size.toString())
            kept.sorted().forEach(::add)
        }
        return cleaned
    }

    private fun plan(db: SupportSQLiteDatabase, now: Long, groups: MerchantGroupMap): Plan {
        val rows = columns.mapValues { (table, projection) ->
            db.query("SELECT rowid AS _rid,$projection FROM $table ORDER BY rowid").use { cursor ->
                val names = cursor.columnNames
                buildList<CleanupRow> {
                    while (cursor.moveToNext()) {
                        val row = LinkedHashMap<String, Any?>(names.size)
                        names.forEachIndexed { i, name ->
                            row[name] = when (cursor.getType(i)) {
                                Cursor.FIELD_TYPE_NULL -> null
                                Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(i)
                                else -> cursor.getString(i)
                            }
                        }
                        add(row)
                    }
                }
            }
        }
        val minimized = BackupPrivacy.minimize(BackupPayload.of(now, rows), keepMergedReviewNames = true)
        val scopes = minimized.rows("transactions").mapTo(hashSetOf()) {
            Triple(it["merchant_normalized"], it["account_id"], it["type"])
        }
        val changes = mutableListOf<Change>()
        val digest = MessageDigest.getInstance("SHA-256")
        for ((table, originals) in rows) {
            val cleaned = minimized.rows(table).associateBy { it["_rid"] }
            for (before in originals) {
                val id = before["_rid"] as Long
                var after = cleaned[id]
                when (table) {
                    // 临时信号不进备份；本机仍需保留有效、未消费且无敏感内容的候选。
                    "pending_signals" -> if (before["consumed"] == 0L && (before["expires_at"] as Long) >= now &&
                        !SensitiveText.isSensitive(before["merchant_hint"] as String) &&
                        !SensitiveText.isSensitive(before["package_name"] as String)
                    ) continue
                    "merchant_memory" -> {
                        val scope = Triple(before["merchant_normalized"], before["account_id"], before["tx_type"])
                        val automatic = before["hit_count"] == 0L ||
                            (before["hit_count"] == 1L && before["category_id"] == "uncategorized")
                        if (automatic && before["account_id"] != 0L && before["display_alias"] == "" &&
                            scope !in scopes) after = null
                    }
                }
                if (after == before) continue
                val fields = after?.let { clean ->
                    editable.getValue(table).filter { clean[it] != before[it] }.associateWith { clean[it] }
                }
                if (fields != null && fields.isEmpty()) continue
                changes += Change(table, id, fields)
                digest.update(table.toByteArray())
                for (value in before.values) {
                    val text = value?.toString()
                    digest.update("${text?.length ?: -1}:".toByteArray())
                    if (text != null) digest.update(text.toByteArray())
                }
                digest.update((fields?.keys?.joinToString() ?: "delete").toByteArray())
            }
        }
        fun count(table: String) = changes.count { it.table == table }
        val forgotten = changes.count { it.table == "merchant_memory" && it.fields == null }
        val cleanedGroups = cleanGroups(rows, groups, digest)
        val preview = Preview(
            transactions = count("transactions"), memories = count("merchant_memory") - forgotten,
            forgotten = forgotten, budgets = count("merchant_budgets"), reviews = count("sync_reviews"),
            signals = count("pending_signals"), receipts = count("raw_capture_events"),
            otherNamesAndNotes = count("accounts") + count("categories") + count("aa_receivables"),
            merchantGroups = groups.count { (name, members) -> cleanedGroups[name] != members },
            revision = digest.digest().toList(),
        )
        return Plan(preview, changes, cleanedGroups)
    }
}
