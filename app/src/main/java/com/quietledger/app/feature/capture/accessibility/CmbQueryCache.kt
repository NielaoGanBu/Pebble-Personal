package com.quietledger.app.feature.capture.accessibility

import com.quietledger.app.core.engine.cmb.CmbQueryMatcher.Verified
import com.quietledger.app.core.engine.cmb.CmbQueryParser.Channel
import com.quietledger.app.core.engine.cmb.CmbQueryParser.Evidence
import com.quietledger.app.core.engine.cmb.CmbQueryParser.Row
import com.quietledger.app.core.model.DedupHash
import com.quietledger.app.core.model.LedgerZone
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime

/**
 * 仅保存最近一周已核实的补充字段。卡号、金额、类型、余额只参与比对指纹。
 * 缓存不生成流水，必须先在本次银行查询中找到整组，才能按银行顺序复用。
 */
internal class CmbQueryCache(dir: File, accounts: Map<String, Long>) {
    private val file = File(dir, "cmb-query-v1")
    private val scope = DedupHash.sha256Hex("cmb-query-v1", LedgerZone.current.id, accounts.toSortedMap().toString())

    data class Hint(
        val time: LocalTime, val merchant: String, val authorized: LocalDateTime?,
        val refund: Boolean, val peer: String, val fromDetail: Boolean, val channel: Channel,
    )

    class Snapshot(val fullDate: LocalDate, private val groups: Map<String, List<Hint>>) {
        fun match(rows: List<Row>): Map<Row, Verified> = buildMap {
            for (group in rows.filterNot { it.fund }.groupBy { it.key }.values) {
                val hints = groups[signature(group)] ?: continue
                if (hints.size != group.size) continue
                val matched = group.zip(hints) { row, hint ->
                    Verified(row, Evidence(row.key, hint.time, hint.merchant, hint.authorized, hint.refund, hint.peer, hint.channel),
                        hint.fromDetail)
                }
                // 原版本仅靠通知匹配的记录需重读详情，已确认的授权时间可按实际扣款分钟再次核实。
                matched.forEach { put(it.row, it) }
            }
        }
    }

    fun read(today: LocalDate, trace: SyncTrace): Snapshot? {
        try {
            if (file.length() !in 1L..MAX_BYTES) return null
            val text = file.readText()
            val body = text.substringAfter('\n')
            require(text.substringBefore('\n') == DedupHash.sha256Hex(scope, body))
            val json = JSONObject(body)
            val fullDate = LocalDate.parse(json.getString("fullDate"))
            // 增量成功不顺延全量日期，避免长期复用未更新的通知信息。
            if (fullDate !in today.minusDays(6)..today) return null
            val groups = json.getJSONObject("groups")
            return Snapshot(fullDate, groups.keys().asSequence().associateWith { id ->
                val group = groups.getJSONArray(id)
                List(group.length()) { i ->
                    val item = group.getJSONObject(i)
                    Hint(LocalTime.parse(item.getString("time")), item.getString("merchant"),
                        item.optString("auth").takeIf { it.isNotEmpty() }?.let(LocalDateTime::parse),
                        item.getBoolean("refund"), item.getString("peer"), item.getBoolean("detail"),
                        // 旧缓存没有渠道，按缓存未命中重读；绝不改变原账单指纹。
                        Channel.valueOf(item.getString("channel")))
                }
            })
        } catch (e: Exception) {
            trace.event("cache_miss", "exception" to e.javaClass.simpleName)
            return null
        }
    }

    fun publish(today: LocalDate, fullDate: LocalDate, rows: List<Verified>, trace: SyncTrace) {
        try {
            val groups = JSONObject()
            val recent = rows.filter { it.row.key.date in today.minusDays(6)..today }
            for (group in recent.groupBy { it.row.key }.values) {
                val hints = JSONArray()
                for (item in group) {
                    val e = item.evidence
                    hints.put(JSONObject().put("time", e.time.toString()).put("merchant", e.merchant)
                        .put("auth", e.authorized?.toString().orEmpty()).put("refund", e.refund)
                        .put("peer", e.peer).put("detail", item.fromDetail).put("channel", e.channel.name))
                }
                groups.put(signature(group.map { it.row }), hints)
            }
            val body = JSONObject().put("fullDate", fullDate.toString()).put("groups", groups).toString()
            val bytes = (DedupHash.sha256Hex(scope, body) + "\n" + body).toByteArray()
            require(bytes.size <= MAX_BYTES)
            // 同目录原子替换。替换失败必须能捕获，不能把旧文件当成本轮的新进度。
            val target = file.toPath()
            val temp = Files.createTempFile(target.parent, "cmb-query-", ".tmp")
            try {
                Files.write(temp, bytes)
                Files.move(temp, target, ATOMIC_MOVE, REPLACE_EXISTING)
            } finally {
                Files.deleteIfExists(temp)
            }
            trace.event("cache_saved", "rows" to recent.size)
        } catch (e: Exception) {
            // 账本事务已成功。缓存不可用只影响下次速度。
            trace.event("cache_write_failed", "exception" to e.javaClass.simpleName)
        }
    }

    private companion object {
        const val MAX_BYTES = 1_048_576L

        fun signature(group: List<Row>): String {
            val key = group.first().key
            // 节点下标随新增流水移动，不参与指纹。每笔的类型和余额都参与，包括完全相同的重复行。
            return DedupHash.sha256Hex(key.card, key.date.toString(), key.signed.toString(), group.size.toString(),
                *group.map { it.balance.toString() + ":" + it.kind }.toTypedArray())
        }
    }
}
