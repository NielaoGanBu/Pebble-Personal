package com.quietledger.app.feature.ledger.home

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** 存款基金单条手动流水记录（金额全程 Long 分）。 */
data class SavingsFundRecord(
    val id: String,
    val occurredAt: Long,
    val deltaCents: Long,
    val balanceAfterCents: Long,
    val note: String,
)

/**
 * 「存款基金」纯手动流水持久化（SharedPreferences + JSON，不改 Room 表结构）：
 * - 彻底脱离历史月预算结余，仅由手动转入/转出及直接余额校准驱动；
 * - 首次读写时自动迁移旧版非零 `manual_adjustment_cents` 为期初记录，防止升级丢余额；
 * - 支持删除单条记录并按剩余记录顺次重算余额，确保账实一致。
 */
object SavingsFundStore {
    private const val PREFS = "quietledger_savings_fund"
    private const val KEY_MANUAL_ADJUSTMENT_CENTS = "manual_adjustment_cents"
    private const val KEY_BALANCE_CENTS = "balance_cents"
    private const val KEY_RECORDS_JSON = "records_json"

    private val _revision = MutableStateFlow(0L)
    val revision: StateFlow<Long> = _revision.asStateFlow()

    data class Snapshot(
        val balanceCents: Long,
        val records: List<SavingsFundRecord>,
        val problem: String? = null,
    )

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Synchronized
    fun snapshot(context: Context, nowMillis: Long = System.currentTimeMillis()): Snapshot {
        val p = prefs(context)
        val chronological = ensureMigrated(p, nowMillis) ?: return locked()
        val balance = recomputeBalance(chronological)
        return Snapshot(
            balanceCents = balance,
            records = chronological.asReversed(),
        )
    }

    fun balanceCents(context: Context): Long = snapshot(context).balanceCents

    fun manualAdjustmentCents(context: Context): Long = balanceCents(context)

    fun records(context: Context): List<SavingsFundRecord> = snapshot(context).records

    @Synchronized
    fun applyTransfer(
        context: Context,
        deltaCents: Long,
        note: String = "",
        nowMillis: Long = System.currentTimeMillis(),
    ): Snapshot {
        val p = prefs(context)
        val chronological = ensureMigrated(p, nowMillis)?.toMutableList() ?: return locked()
        if (deltaCents == 0L) {
            return Snapshot(recomputeBalance(chronological), chronological.asReversed())
        }
        val currentBalance = recomputeBalance(chronological)
        val nextBalance = try { Math.addExact(currentBalance, deltaCents) } catch (_: ArithmeticException) { return overflow() }
        val finalNote = note.trim().ifBlank {
            if (deltaCents > 0L) "手动转入" else "手动转出"
        }
        chronological += SavingsFundRecord(
            id = UUID.randomUUID().toString(),
            occurredAt = nowMillis,
            deltaCents = deltaCents,
            balanceAfterCents = nextBalance,
            note = finalNote,
        )
        return persist(p, chronological)
    }

    fun applyDelta(context: Context, deltaCents: Long) {
        applyTransfer(context, deltaCents)
    }

    @Synchronized
    fun calibrateBalance(
        context: Context,
        targetBalanceCents: Long,
        note: String = "",
        nowMillis: Long = System.currentTimeMillis(),
    ): Snapshot {
        val p = prefs(context)
        val chronological = ensureMigrated(p, nowMillis)?.toMutableList() ?: return locked()
        val currentBalance = recomputeBalance(chronological)
        val delta = try { Math.subtractExact(targetBalanceCents, currentBalance) } catch (_: ArithmeticException) { return overflow() }
        if (delta == 0L) {
            return Snapshot(currentBalance, chronological.asReversed())
        }
        val finalNote = note.trim().ifBlank { "余额校准" }
        chronological += SavingsFundRecord(
            id = UUID.randomUUID().toString(),
            occurredAt = nowMillis,
            deltaCents = delta,
            balanceAfterCents = targetBalanceCents,
            note = finalNote,
        )
        return persist(p, chronological)
    }

    fun setTargetTotal(
        context: Context,
        @Suppress("UNUSED_PARAMETER") settledSurplusCents: Long,
        targetTotalCents: Long,
    ) {
        calibrateBalance(context, targetTotalCents)
    }

    @Synchronized
    fun deleteRecord(context: Context, recordId: String): Snapshot {
        val p = prefs(context)
        val chronological = (ensureMigrated(p, System.currentTimeMillis()) ?: return locked())
            .filterNot { it.id == recordId }
        return persist(p, chronological)
    }

    private fun locked() = Snapshot(0L, emptyList(), "存款记录异常，已暂停写入。请在账单的存款页导入备份恢复。")
    private fun overflow() = Snapshot(0L, emptyList(), "金额超出范围，未写入存款记录")

    private fun ensureMigrated(p: SharedPreferences, nowMillis: Long): List<SavingsFundRecord>? {
        val values = p.all
        if (KEY_RECORDS_JSON in values) {
            val records = decodeRecords(values[KEY_RECORDS_JSON] as? String ?: return null) ?: return null
            val balance = records.lastOrNull()?.balanceAfterCents ?: 0L
            if (KEY_BALANCE_CENTS in values && values[KEY_BALANCE_CENTS] != balance) return null
            if (KEY_MANUAL_ADJUSTMENT_CENTS in values && values[KEY_MANUAL_ADJUSTMENT_CENTS] != balance) return null
            return records
        }
        if (KEY_BALANCE_CENTS in values) return null
        val legacyCents = if (KEY_MANUAL_ADJUSTMENT_CENTS in values) {
            values[KEY_MANUAL_ADJUSTMENT_CENTS] as? Long ?: return null
        } else 0L
        val initial = if (legacyCents != 0L) {
            listOf(
                SavingsFundRecord(
                    id = "legacy-${UUID.randomUUID()}",
                    occurredAt = nowMillis,
                    deltaCents = legacyCents,
                    balanceAfterCents = legacyCents,
                    note = "历史余额结转",
                ),
            )
        } else {
            emptyList()
        }
        persist(p, initial)
        return initial
    }

    private fun persist(p: SharedPreferences, rawChronological: List<SavingsFundRecord>, recovering: Boolean = false): Snapshot {
        var running = 0L
        val normalized = rawChronological.map { rec ->
            running = try { Math.addExact(running, rec.deltaCents) } catch (_: ArithmeticException) { return overflow() }
            rec.copy(balanceAfterCents = running)
        }
        val editor = p.edit()
        if (recovering) {
            // 将损坏的原文与恢复后的流水一次性提交，供后续人工找回缺失记录。
            editor.putString("damaged_" + UUID.randomUUID(), JSONObject(p.all.filterKeys {
                it == KEY_RECORDS_JSON || it == KEY_BALANCE_CENTS || it == KEY_MANUAL_ADJUSTMENT_CENTS
            }).toString())
        }
        val saved = editor
            .putString(KEY_RECORDS_JSON, encodeRecords(normalized))
            .putLong(KEY_BALANCE_CENTS, running)
            .putLong(KEY_MANUAL_ADJUSTMENT_CENTS, running)
            .commit()
        _revision.value += 1L
        if (!saved) return Snapshot(running, normalized.asReversed(), "存款未能保存到磁盘，请检查剩余空间")
        return Snapshot(
            balanceCents = running,
            records = normalized.asReversed(),
        )
    }

    private fun recomputeBalance(chronological: List<SavingsFundRecord>): Long =
        chronological.sumOf { it.deltaCents }

    private fun encodeRecords(records: List<SavingsFundRecord>): String {
        val arr = JSONArray()
        for (rec in records) {
            val obj = JSONObject()
            obj.put("id", rec.id)
            obj.put("occurredAt", rec.occurredAt)
            obj.put("deltaCents", rec.deltaCents)
            obj.put("balanceAfterCents", rec.balanceAfterCents)
            obj.put("note", rec.note)
            arr.put(obj)
        }
        return arr.toString()
    }

    private fun decodeRecords(json: String): List<SavingsFundRecord>? {
        try {
            val parser = org.json.JSONTokener(json)
            val arr = parser.nextValue() as? JSONArray ?: return null
            if (parser.nextClean() != '\u0000') return null
            val ids = HashSet<String>()
            var balance = 0L
            return List(arr.length()) { i ->
                val obj = arr.getJSONObject(i)
                val id = obj.opt("id") as? String ?: return null
                if (id.isBlank() || !ids.add(id)) return null
                val time = obj.integer("occurredAt") ?: return null
                val delta = obj.integer("deltaCents") ?: return null
                balance = Math.addExact(balance, delta)
                if (time < 0 || balance != obj.integer("balanceAfterCents")) return null
                SavingsFundRecord(id, time, delta, balance, obj.opt("note") as? String ?: return null)
            }
        } catch (_: org.json.JSONException) {
            return null
        } catch (_: ArithmeticException) {
            return null
        }
    }

    private fun JSONObject.integer(key: String): Long? = when (val v = opt(key)) {
        is Long -> v
        is Int -> v.toLong()
        else -> null
    }

    private const val FORMAT = "quietledger.savings"
    private fun checksum(records: List<SavingsFundRecord>): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(encodeRecords(records).toByteArray())
            .joinToString("") { "%02x".format(it) }

    @Synchronized
    fun exportText(context: Context): String {
        val data = snapshot(context)
        require(data.problem == null) { data.problem.orEmpty() }
        val records = data.records.asReversed()
        return JSONObject().put("format", FORMAT).put("version", 1)
            .put("exportedAt", System.currentTimeMillis()).put("count", records.size)
            .put("balanceCents", data.balanceCents).put("records", JSONArray(encodeRecords(records)))
            .put("sha256", checksum(records)).toString(2)
    }

    class Preview internal constructor(
        internal val revision: Long, internal val merged: List<SavingsFundRecord>,
        val recovering: Boolean, val count: Int, val added: Int, val fileBalance: Long, val balance: Long,
    )

    @Synchronized
    fun preview(context: Context, text: String): Preview {
        val parser = org.json.JSONTokener(text.removePrefix("\uFEFF"))
        val doc = parser.nextValue() as? JSONObject ?: error("请选择存款基金文件")
        require(parser.nextClean() == '\u0000' && doc.opt("format") == FORMAT && doc.integer("version") == 1L) {
            "请选择支持的存款基金备份文件"
        }
        val rows = decodeRecords(doc.getJSONArray("records").toString()) ?: error("文件记录损坏")
        val total = rows.lastOrNull()?.balanceAfterCents ?: 0L
        require(rows.size.toLong() == doc.integer("count") && total == doc.integer("balanceCents") &&
            checksum(rows) == doc.opt("sha256")) { "存款文件校验失败，原记录未变" }
        val local = snapshot(context)
        val recovering = local.problem != null
        require(!recovering || rows.isNotEmpty()) { "不可使用空文件恢复损坏的存款记录" }
        val existing = local.records.associateBy { it.id }
        val additions = rows.filter { row ->
            val match = existing[row.id] ?: return@filter true
            // 本机删除过其他流水后，每笔的余额会变，比较时只取原始字段。
            require(match.copy(balanceAfterCents = row.balanceAfterCents) == row) { "同一笔存款内容冲突，未导入" }
            false
        }
        val merged = when {
            recovering || existing.isEmpty() -> rows
            additions.isEmpty() -> local.records.asReversed()
            else -> (local.records.asReversed() + additions).sortedBy { it.occurredAt }
        }
        val balance = merged.fold(0L) { sum, row -> Math.addExact(sum, row.deltaCents) }
        return Preview(_revision.value, merged, recovering, rows.size, additions.size, total, balance)
    }

    @Synchronized
    fun confirm(context: Context, preview: Preview): Snapshot {
        check(_revision.value == preview.revision) { "本机记录已变化，请重新选择文件核对" }
        if (preview.added == 0) return snapshot(context)
        return persist(prefs(context), preview.merged, preview.recovering)
    }
}
