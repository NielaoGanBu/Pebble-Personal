package com.quietledger.app.core.engine.cmb

import com.quietledger.app.core.engine.cmb.CmbQueryParser.Evidence
import com.quietledger.app.core.engine.cmb.CmbQueryParser.Row
import com.quietledger.app.core.model.DedupHash
import com.quietledger.app.core.model.LedgerZone
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.math.abs

/** 已核实的银行卡流水。bankTime 保留实际扣款时间，授权消费的统计时间可以早于它。 */
data class CmbBillRow(
    val merchantRaw: String,
    val amountCents: Long,
    val isCredit: Boolean,
    val cardLast4: String?,
    val occurredAt: Long,
    val excludeFromBudget: Boolean,
    val needsManualReview: Boolean,
    val dedupHash: String,
    val dateUncertain: Boolean = false,
    val bankTime: Long = occurredAt,
    val fromQuery: Boolean = false,
    val channel: CmbQueryParser.Channel = CmbQueryParser.Channel.UNKNOWN,
)

internal object CmbQueryMatcher {
    data class Verified(val row: Row, val evidence: Evidence, val fromDetail: Boolean = true) {
        fun posted() = row.key.date.atTime(evidence.time)

        fun validAuthorization(time: LocalDateTime?) = time?.takeIf {
            row.overseasPurchase && it <= posted() && it >= posted().minusDays(60)
        }
    }

    private fun Evidence.minuteKey() = key to time.withSecond(0).withNano(0)

    // 交易和通知两侧都必须唯一。即使同一分钟有两笔同额，其中一笔已有授权，也不能猜另一笔的时间。
    fun missingAuthorizations(rows: List<Verified>): List<Verified> {
        val counts = rows.groupingBy { it.evidence.minuteKey() }.eachCount()
        return rows.filter { it.row.overseasPurchase && it.validAuthorization(it.evidence.authorized) == null &&
            counts[it.evidence.minuteKey()] == 1 }
    }

    fun supplementAuthorizations(rows: List<Verified>, notices: List<Evidence>): List<Verified> {
        val pending = missingAuthorizations(rows).toSet()
        val events = notices.groupBy { it.minuteKey() }
        return rows.map { item ->
            if (item !in pending) return@map item
            val notice = events[item.evidence.minuteKey()]?.singleOrNull()
            val auth = item.validAuthorization(notice?.authorized) ?: return@map item
            item.copy(evidence = item.evidence.copy(authorized = auth))
        }
    }

    private fun Verified.counterparty() = evidence.peer.ifBlank { evidence.merchant.removePrefix("转账").trim(' ', '-', ':', '：') }
    private fun partner(item: Verified, all: List<Verified>): Verified? {
        if (!item.row.transfer || item.counterparty().isBlank()) return null
        return all.singleOrNull { other ->
            other.row.transfer && item.row.key.card != other.row.key.card &&
                other.row.key.signed == -item.row.key.signed && item.counterparty() == other.counterparty() &&
                item.posted().withSecond(0) == other.posted().withSecond(0)
        }
    }

    fun bills(all: List<Verified>, zone: ZoneId = LedgerZone.current): List<CmbBillRow> {
        val counts = mutableMapOf<String, Int>()
        fun millis(time: LocalDateTime) = time.atZone(zone).toInstant().toEpochMilli()
        // 同一分钟的多笔同额付款按从旧到新编号，新增一笔不改变旧指纹。商户补全和秒数精度不参与指纹。
        return all.asReversed().sortedBy { it.posted() }.map { item ->
            val (row, evidence) = item
            val key = row.key
            val credit = key.signed > 0
            val bankTime = millis(item.posted())
            val auth = item.validAuthorization(evidence.authorized)
            val at = auth?.let(::millis) ?: bankTime
            val partner = partner(item, all)?.takeIf { partner(it, all) == item }
            val name = when {
                partner != null -> "转账-" + item.counterparty() + "(" + partner.row.key.card + ")"
                evidence.refund && credit -> evidence.merchant.ifBlank { row.kind }.let { if ("退款" in it) it else "$it-退款" }
                row.transfer -> evidence.merchant.ifBlank { evidence.peer.ifBlank { row.kind } }
                evidence.merchant.isNotBlank() -> evidence.merchant
                row.kind.contains("结息") || row.overseas -> row.kind
                else -> if (credit) "银行卡入账" else "银行卡消费"
            }
            val base = "cmbq:" + DedupHash.sha256Hex("cmb-query-v1", key.card, key.signed.toString(), (bankTime / 60_000L).toString(), row.kind)
            val seq = counts.getOrDefault(base, 0)
            counts[base] = seq + 1
            CmbBillRow(name, abs(key.signed), credit, key.card, at, excludeFromBudget = false,
                needsManualReview = name == "银行卡入账" || name == "银行卡消费" || (row.transfer && partner == null),
                dedupHash = if (seq == 0) base else "$base#$seq", bankTime = bankTime, fromQuery = true,
                channel = evidence.channel)
        }
    }
}
