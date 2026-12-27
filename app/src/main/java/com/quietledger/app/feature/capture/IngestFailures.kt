package com.quietledger.app.feature.capture

import android.content.Context
import android.content.SharedPreferences
import android.database.SQLException
import android.database.sqlite.SQLiteConstraintException
import android.database.sqlite.SQLiteFullException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.util.UUID

/** 与 Room 分开保存，数据库自身写入失败时也能核对。禁止保存原通知、卡号和 SQL。 */
object IngestFailures {
    const val MAX_HISTORY = 50

    data class Item(
        val source: String, val at: Long, val cents: Long,
        val reason: String = "", val id: String = UUID.randomUUID().toString(),
        val sequence: Long = 0L,
    )

    private var prefs: SharedPreferences? = null
    private val items = MutableStateFlow<List<Item>>(emptyList())
    val history = items.asStateFlow()

    @Synchronized
    fun attach(context: Context) {
        val store = context.getSharedPreferences("ledger_write_failures", Context.MODE_PRIVATE)
        prefs = store
        val loaded = store.all.mapNotNull { (key, value) ->
            if (value !is String) return@mapNotNull null
            try {
                val obj = JSONObject(value)
                Item(obj.getString("source"), obj.getLong("at"), obj.getLong("cents"), obj.getString("reason"),
                    key, obj.optLong("sequence", 0L))
            } catch (_: org.json.JSONException) {
                Item("异常记录", 0, 0, "无法读取这条失败记录", key)
            }
        }.sortedWith(compareByDescending<Item> { it.sequence }.thenByDescending { it.at })
        val kept = loaded.take(MAX_HISTORY)
        val dropped = loaded.drop(MAX_HISTORY)
        if (dropped.isNotEmpty()) {
            val editor = store.edit()
            dropped.forEach { editor.remove(it.id) }
            editor.apply()
        }
        items.value = kept
    }

    @Synchronized
    fun dismiss(id: String) {
        prefs?.edit()?.remove(id)?.apply()
        items.value = items.value.filterNot { it.id == id }
    }

    @Synchronized
    fun record(item: Item, error: SQLException) {
        val reason = when (error) {
            is SQLiteFullException -> "存储空间不足"
            is SQLiteConstraintException -> "账本数据约束冲突"
            else -> "数据库写入失败"
        }
        // at 是交易时间，补录旧账时也要保留最近发生的失败。
        val entry = item.copy(reason = reason, sequence = (items.value.firstOrNull()?.sequence ?: 0L) + 1L)
        val combined = listOf(entry) + items.value.filterNot { it.id == entry.id }
        val kept = combined.take(MAX_HISTORY)
        val dropped = combined.drop(MAX_HISTORY)
        prefs?.edit()?.let { editor ->
            val data = JSONObject().put("source", item.source).put("at", item.at)
                .put("cents", item.cents).put("reason", reason).put("sequence", entry.sequence)
            editor.putString(entry.id, data.toString())
            dropped.forEach { editor.remove(it.id) }
            editor.apply()
        }
        items.value = kept
    }

    // 逐笔重试仍是一页账单。只继承已提交事务的匹配记录，回滚过的 ID 可能被数据库复用。
    suspend fun <T, R> batchWithMatches(
        rows: List<T>,
        describe: (T) -> Item,
        failed: R,
        combine: (R, R) -> R,
        write: suspend (List<T>, MutableSet<Long>) -> R,
    ): R {
        var committed = emptySet<Long>()
        return batch(rows, describe, failed, combine) { part ->
            val attempt = committed.toMutableSet()
            write(part, attempt).also { committed = attempt }
        }
    }

    // 正常路径保留跨行匹配与整批事务。SQL 异常先让 Room 回滚，再用独立事务隔离每一笔。
    // 只有事务成功返回的结果参与汇总，取消和非数据库异常继续向上传递。
    suspend fun <T, R> batch(
        rows: List<T>,
        describe: (T) -> Item,
        failed: R,
        combine: (R, R) -> R,
        write: suspend (List<T>) -> R,
    ): R {
        try {
            return write(rows)
        } catch (error: SQLException) {
            if (rows.isEmpty()) throw error
            if (rows.size == 1) {
                record(describe(rows.single()), error)
                return failed
            }
        }
        return rows.map { row ->
            try {
                write(listOf(row))
            } catch (error: SQLException) {
                record(describe(row), error)
                failed
            }
        }.reduce(combine)
    }
}
