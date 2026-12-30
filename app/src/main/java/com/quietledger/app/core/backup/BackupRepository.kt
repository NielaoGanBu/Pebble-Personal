package com.quietledger.app.core.backup
import android.content.ContentResolver; import android.database.Cursor; import android.net.Uri
import androidx.room.withTransaction
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.Converters
import com.quietledger.app.core.model.AaReceivable
import com.quietledger.app.core.model.Account
import com.quietledger.app.core.model.BudgetConfig
import com.quietledger.app.core.model.Category
import kotlinx.coroutines.CancellationException
import com.quietledger.app.core.model.AccountKind; import com.quietledger.app.core.model.ReviewStatus; import com.quietledger.app.core.model.TxType
import com.quietledger.app.feature.capture.UnifiedLedgerWriter
import com.quietledger.app.feature.capture.BankNotificationLedger
import com.quietledger.app.feature.ledger.ledger.MerchantGroups
/** 恢复结果：成功带恢复行数，失败带可展示原因；调用方据此给 toast，不吞异常。 */
sealed interface RestoreResult {
    data class Restored(val rowCount: Int) : RestoreResult
    data class Failed(val reason: String) : RestoreResult
}
/**
 * 仅 CSV 直接写入 SAF。账本 JSON 是内存中间结果，文件写入前由备份调用方加密。
 * 恢复走「单事务清空 + 重插」，任一环节异常整体回滚（`withTransaction` 抛错即 ROLLBACK），绝不留下半套账本。
 */
class BackupRepository(
    private val db: AppDatabase,
    private val resolver: ContentResolver,
    private val merchantGroups: MerchantGroups = MerchantGroups(null),
) {
    /** 内存版导出（单测与预览共用）：返回编码后的 JSON 文本。 */
    suspend fun exportText(nowMillis: Long = System.currentTimeMillis()) = BackupCodec.encode(snapshot(nowMillis))

    /** 内存版 CSV 导出：与写文件走同一 [CsvExporter]，测试可直接断言转义结果。 */
    suspend fun exportCsvText(): String = snapshot(System.currentTimeMillis()).toCsv()

    suspend fun exportCsvTo(uri: Uri): RestoreResult {
        val data = snapshot(System.currentTimeMillis())
        return write(uri, "\uFEFF" + data.toCsv(), data.rows("transactions").size, "CSV 导出失败")
    }

    /** 从已读入内存的 JSON 恢复：解码失败直接返回原因，解码成功才进事务（单测可绕过 URI 验事务语义）。 */
    suspend fun restoreText(text: String): RestoreResult = when (val decoded = BackupCodec.decode(text.removePrefix("\uFEFF"))) {
        is DecodeResult.Invalid -> RestoreResult.Failed("无法识别备份格式，请检查文件。")
        is DecodeResult.Valid -> try {
            val payload = BackupPrivacy.minimize(decoded.payload)
            merchantGroups.withLedgerChange { _, replace ->
                UnifiedLedgerWriter.withIngestLock(db) {
                    validateRestore(payload)
                    clearAll()
                    insertAll(payload)
                    ensureBuiltInCategories()
                    BalanceRecalculator.apply(db, payload)
                    replace(emptyMap())
                }
            }
            RestoreResult.Restored(payload.rowCount())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            RestoreResult.Failed("恢复失败，已保留原账本。请检查备份文件。")
        }
    }

    /** 一致快照：不读取临时信号，离开数据库事务后再筛选导出字段。 */
    suspend fun snapshot(nowMillis: Long): BackupPayload {
        val tables = db.withTransaction {
            BackupCodec.TABLE_ORDER.filterNot { it == "pending_signals" }.associateWith(::readTable)
        }
        return BackupPrivacy.minimize(BackupPayload.of(nowMillis, tables))
    }

    // SQLite 会隐式转换列类型，必须在清库前拒绝 Room 无法还原的数据和会丢失的延迟外键。
    private fun validateRestore(payload: BackupPayload) {
        val accounts = payload.rows("accounts")
        require(accounts.isNotEmpty()) { "备份缺少账户记录" }
        for (table in BackupCodec.TABLE_ORDER) {
            db.openHelper.readableDatabase.query("PRAGMA table_info($table)").use { cursor ->
                while (cursor.moveToNext()) {
                    val column = cursor.getString(cursor.getColumnIndexOrThrow("name"))
                    val integer = cursor.getString(cursor.getColumnIndexOrThrow("type")) == "INTEGER"
                    val nullable = cursor.getInt(cursor.getColumnIndexOrThrow("notnull")) == 0
                    for (row in payload.rows(table)) {
                        val value = row[column]
                        require(when {
                            value == null -> nullable
                            integer -> value is Long
                            else -> value is String
                        }) { "$table.$column 类型错误" }
                    }
                }
            }
        }
        val converters = Converters()
        val accountIds = accounts.map { it["id"] }.toSet()
        for (rule in payload.rows("merchant_budgets")) {
            require(rule["account_id"] in accountIds && rule["mode"] in listOf("NORMAL", "SPREAD", "EXCLUDED")) {
                "商户预算设置无效"
            }
        }
        for (row in payload.rows("sync_reviews")) {
            // 多卡通知无法自动选卡时，核对记录暂以 0 表示待用户选择。
            val hash = row["dedup_hash"] as String
            val unassigned = row["account_id"] == 0L && BankNotificationLedger.owns(hash)
            require((unassigned || row["account_id"] in accountIds) && (row["amount_cents"] as Long) > 0L &&
                (row["occurred_at"] as Long) > 0L && hash.isNotBlank()) { "同步核对记录无效" }
        }
        // 旧备份可能列类型合法，却在首页构造领域对象时才失败。替换前复用相同的构造约束。
        for (row in accounts) {
            Account(
                name = row["name"] as String, accountKey = row["account_key"] as String,
                type = converters.toAccountType(row["type"] as String),
                kind = converters.toAccountKind(row["kind"] as String),
                cardLast4 = row["card_last4"] as String?,
            )
        }
        for (row in payload.rows("categories")) {
            Category(id = row["id"] as String, name = row["name"] as String)
        }
        for (row in payload.rows("budget_configs")) {
            BudgetConfig(monthKey = row["month_key"] as String, monthlyLimitCents = row["monthly_limit_cents"] as Long)
        }
        for (row in payload.rows("transactions")) {
            val type = converters.toTxType(row["type"] as String)
            converters.toClassifyTier(row["classify_tier"] as String)
            converters.toReviewStatus(row["review_status"] as String)
            converters.toEnrichmentState(row["enrichment_state"] as String)
            val amount = row["amount_cents"] as Long
            require(amount > 0 && row["effective_amount_cents"] as Long in 0L..amount) { "交易金额错误" }
            val target = row["target_account_id"]
            require((type == TxType.TRANSFER) == (target != null) &&
                (target == null || target in accountIds && target != row["account_id"])) { "转账账户错误" }
            require(row["refund_of_tx_id"] != row["id"]) { "退款不可关联自身" }
        }
        for (row in payload.rows("pending_signals")) converters.toSignalSource(row["source"] as String)
        for (row in payload.rows("raw_capture_events")) converters.toCaptureSource(row["source"] as String)
        for (row in payload.rows("aa_receivables")) {
            val headcount = row["headcount"] as Long
            require(headcount in 2L..Int.MAX_VALUE.toLong()) { "AA 人数错误" }
            val pool = AaReceivable(
                originTxId = row["origin_tx_id"] as Long,
                totalPaidCents = row["total_paid_cents"] as Long,
                selfShareCents = row["self_share_cents"] as Long,
                remainingCents = row["remaining_cents"] as Long,
                status = converters.toAaStatus(row["status"] as String),
                headcount = headcount.toInt(),
            )
            // 用减法再核对一次，避免两个非负 Long 相加溢出后绕过上限。
            require(pool.remainingCents <= pool.totalPaidCents - pool.selfShareCents)
        }
    }

    /** 按完整列（必填 + 可选）SELECT，并按游标真实类型取值：NULL / 文本 / 整数三态不互相污染。 */
    private fun readTable(name: String): List<Map<String, Any?>> {
        val columns = BackupCodec.allColumns(name)
        return db.openHelper.readableDatabase.query("SELECT ${columns.joinToString(",")} FROM $name").use { c ->
            buildList {
                while (c.moveToNext()) {
                    add(columns.mapIndexed { i, column ->
                        column to when (c.getType(i)) {
                            Cursor.FIELD_TYPE_NULL -> null
                            Cursor.FIELD_TYPE_STRING -> c.getString(i)
                            else -> c.getLong(i)
                        }
                    }.toMap(LinkedHashMap()))
                }
            }
        }
    }

    /**
     * 子 → 父清空（`aa_receivables` 必须先于 `transactions`，origin_tx_id 为 RESTRICT）；
     * 父 → 子插入，`transactions` 的 `refund_of_tx_id` / `aa_receivable_id` 先落 NULL 再统一回填。
     *
     * **首行必须整体解引用**：`refund_of_tx_id` 是 `ON DELETE RESTRICT` 自引用外键，账本里只要有一笔
     * 退款行（SPEC §4.2 支持多笔部分退款），直接 `DELETE FROM transactions` 第一步就抛
     * `FOREIGN KEY constraint failed` 并整事务回滚，导致「恢复账本」在真实数据上不可用。
     */
    private fun clearAll() {
        db.openHelper.writableDatabase.execSQL(UNLINK_SQL)
        CLEAR_ORDER.forEach { db.openHelper.writableDatabase.execSQL("DELETE FROM $it") }
    }

    private fun insertAll(payload: BackupPayload) {
        for (name in INSERT_ORDER) {
            val columns = BackupCodec.allColumns(name)
            val optional = BackupCodec.OPTIONAL_COLUMNS[name].orEmpty().toSet()
            val sql = "INSERT INTO $name (${columns.joinToString(",")}) VALUES (${columns.joinToString(",") { "?" }})"
            for (row in payload.rows(name)) {
                val values = columns.map { col ->
                    when {
                        name == "transactions" && col in DEFERRED -> null
                        col in optional -> row[col] ?: BackupCodec.optionalDefault(name, col, row)
                        else -> row[col]
                    }
                }
                db.openHelper.writableDatabase.execSQL(sql, values.toTypedArray())
            }
        }
        DEFERRED.forEach { column -> payload.rows("transactions").forEach { row ->
            val id = row["id"] as? Long ?: return@forEach
            val linked = row[column] as? Long ?: return@forEach
            db.openHelper.writableDatabase.execSQL(
                "UPDATE transactions SET $column = ? WHERE id = ?", arrayOf(linked, id))
        } }
    }

    /** 兼容恢复早期版本（如 4 分类）备份：同一事务内补齐新增内置分类，避免同进程内后续入账触发外键约束。 */
    private fun ensureBuiltInCategories() {
        for (c in com.quietledger.app.core.database.SeedData.categories()) {
            db.openHelper.writableDatabase.execSQL(
                "INSERT OR IGNORE INTO categories (id, name, icon, sort_order, is_built_in) VALUES (?, ?, ?, ?, ?)",
                arrayOf<Any?>(c.id, c.name, c.icon, c.sortOrder, 1),
            )
        }
    }

    private fun BackupPayload.toCsv() = CsvExporter.export(
        rows("transactions"),
        rows("accounts").associate { it["id"] as Long to it["name"] as String },
        rows("categories").associate { it["id"] as String to it["name"] as String },
    )

    private fun write(uri: Uri, text: String, rows: Int, failure: String): RestoreResult = try {
        val stream = resolver.openOutputStream(uri, "wt")
        if (stream == null) RestoreResult.Failed("无法写入所选位置") else {
            stream.use { it.write(text.toByteArray(Charsets.UTF_8)); it.flush() }
            RestoreResult.Restored(rows)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        RestoreResult.Failed(failure)
    }

    companion object {
        /** 恢复时需要延迟回填的自引用/跨表外键列。 */
        val DEFERRED = listOf("refund_of_tx_id", "aa_receivable_id")
        /** 清空前必须先解引用：`refund_of_tx_id`（RESTRICT 自引用）与 `aa_receivable_id` 都指向将被删除的行。 */
        const val UNLINK_SQL: String = "UPDATE transactions SET refund_of_tx_id = NULL, aa_receivable_id = NULL"
        val CLEAR_ORDER = listOf("sync_reviews", "merchant_budgets", "aa_receivables", "transactions", "raw_capture_events", "pending_signals",
            "merchant_memory", "accounts", "budget_configs", "categories")
        val INSERT_ORDER = listOf("categories", "accounts", "budget_configs", "merchant_memory",
            "pending_signals", "raw_capture_events", "transactions", "aa_receivables", "merchant_budgets", "sync_reviews")
    }
}
/**
 * 恢复后余额口径（SPEC §4.3）：
 * 1. **备份里的 `balance_cents` 是权威值**——非空即照原样保留，不再用流水推算（重复推算会与用户手工校准值打架）。
 * 2. 仅当 `balance_cents` 为 NULL 时才按流水净额推断并钳到非负；负债账户永不推断（待还由账单决定）。
 * 3. 净额按 `TxType` 定方向，且 **`TRANSFER` 必须双向计入**：转出行 `account_id` 侧 `-amount`、
 *    `target_account_id` 侧 `+amount`（只记一侧会算错含转账账户的余额，SPEC §4.2）。
 * 4. 退款行（`refund_of_tx_id != null`）不计净收入，原支出的 `effective_amount_cents` 已扣减。
 */
object BalanceRecalculator {
    suspend fun apply(db: AppDatabase, payload: BackupPayload) {
        val netByAccount = LinkedHashMap<Long, Long>()
        payload.rows("transactions").forEach { row ->
            if (row["review_status"] == ReviewStatus.IGNORED.name) return@forEach
            // v8：入库时没动过余额的行（CSV 未同步余额 / 云闪付账单页 / WebVPN 校园卡）不参与余额重算。
            if (row["balance_applied"] == 0L) return@forEach
            val cents = (row["amount_cents"] as? Long) ?: 0L
            when (row["type"]) {
                TxType.EXPENSE.name -> addNet(netByAccount, row["account_id"], -cents)
                TxType.INCOME.name -> addNet(netByAccount, row["account_id"], cents)
                TxType.TRANSFER.name -> {
                    addNet(netByAccount, row["account_id"], -cents)
                    addNet(netByAccount, row["target_account_id"], cents)
                }
            }
        }
        for (row in payload.rows("accounts")) {
            val id = row["id"] as? Long ?: continue
            if (row["kind"] == AccountKind.LIABILITY.name || row["balance_cents"] != null) continue
            val net = netByAccount[id] ?: continue
            db.openHelper.writableDatabase.execSQL("UPDATE accounts SET balance_cents = ?, updated_at = ? WHERE id = ?",
                arrayOf(net, row["updated_at"], id))
        }
    }
    /**
     * 单行净额，**仅用于单行展示，不参与余额重算**：不含 `TRANSFER`（转账两侧由 [apply] 双向计入，
     * 单行无从判断账户侧，恒返回 0）且退款收入行记 0（原支出 `effective_amount_cents` 已扣减）。
     */
    @Deprecated("仅供单行展示；余额口径请用 BalanceRecalculator.apply（含 TRANSFER 双向与退款排除）")
    fun netOf(row: Map<String, Any?>): Long {
        val cents = (row["effective_amount_cents"] as? Long) ?: 0L
        return when (row["type"]) {
            TxType.EXPENSE.name -> -cents
            TxType.INCOME.name -> if (row["refund_of_tx_id"] == null) cents else 0L
            else -> 0L
        }
    }
    private fun addNet(acc: MutableMap<Long, Long>, accountId: Any?, delta: Long) {
        val id = accountId as? Long ?: return
        acc[id] = (acc[id] ?: 0L) + delta
    }
}
