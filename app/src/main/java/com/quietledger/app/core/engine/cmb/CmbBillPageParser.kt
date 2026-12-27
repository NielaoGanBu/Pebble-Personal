package com.quietledger.app.core.engine.cmb

import com.quietledger.app.core.model.DedupHash
import com.quietledger.app.core.model.LedgerZone
import com.quietledger.app.core.model.Money
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * 招商银行「收支明细」页（`cmb.pb`）纯 Kotlin 只读解析器。
 *
 * 严格约束：
 * - 仅当命中强页头锚点（[PAGE_ANCHORS]）且非首页/转账/理财页时才解析；
 * - 提取每行的发生时间、商户/摘要、方向与金额；跳过余额行（含「余额」）与 0 元行。
 */
object CmbBillPageParser {

    private val PAGE_ANCHORS = listOf("收支明细", "全部交易", "月支出", "账单明细")
    private val NON_BILL_ANCHORS = listOf("快速转账", "银行卡转账", "基金持仓", "我的资产", "热门活动", "转账汇款")

    private val FULL_DATE_TIME = Regex("^(\\d{4})[-/](\\d{1,2})[-/](\\d{1,2})\\s+(\\d{1,2}):(\\d{2})(?::(\\d{2}))?$")
    private val MD_TIME = Regex("^(\\d{1,2})[-/月](\\d{1,2})日?\\s+(\\d{1,2}):(\\d{2})(?::(\\d{2}))?$")
    private val DATE_HEAD_YMD = Regex("^(\\d{4})[-/年](\\d{1,2})[-/月](\\d{1,2})日?$")
    private val DATE_HEAD_MD = Regex("^(\\d{1,2})[-/月](\\d{1,2})日?(?:\\s+周[一二三四五六日天])?$")
    private val TIME_ONLY = Regex("^(\\d{1,2}):(\\d{2})(?::(\\d{2}))?$")
    private val AMOUNT_SIGNED = Regex("^([+-])\\s*[¥￥]?\\s*([0-9][0-9,]*(?:\\.[0-9]{1,2})?)(?:\\s*元)?$")

    private val BALANCE_WORDS = listOf("余额", "可用余额", "账户余额", "活期余额")
    private val UI_NOISE = setOf(
        "收支明细", "全部交易", "账单明细", "全部", "支出", "收入", "筛选", "搜索", "更多",
        "返回", "一卡通", "借记卡", "储蓄卡", "暂无交易", "没有更多了",
    )

    data class Row(
        val merchantRaw: String,
        val amountCents: Long,
        val isCredit: Boolean,
        val occurredAt: Long,
        val dedupHash: String,
    )

    data class Page(
        val rows: List<Row>,
        val hasAnchor: Boolean,
    )

    fun looksLikeBillPage(texts: List<String>): Boolean {
        val clean = texts.map { it.trim() }.filter { it.isNotEmpty() }
        if (clean.isEmpty()) return false
        if (clean.any { node -> NON_BILL_ANCHORS.any(node::contains) }) return false
        val hasAnchor = clean.any { node -> PAGE_ANCHORS.any(node::contains) }
        if (!hasAnchor) return false
        val hasRowSignal = clean.any {
            AMOUNT_SIGNED.matches(it) || FULL_DATE_TIME.matches(it) || MD_TIME.matches(it) || it.contains("暂无交易")
        }
        return hasRowSignal
    }

    fun parse(
        texts: List<String>,
        pageAt: Long,
        zone: ZoneId = LedgerZone.current,
    ): Page {
        if (!looksLikeBillPage(texts) || pageAt <= 0L) return Page(emptyList(), hasAnchor = false)
        val clean = texts.map { it.trim() }.filter { it.isNotEmpty() }
        val baseDate = Instant.ofEpochMilli(pageAt).atZone(zone).toLocalDate()
        var activeDate: LocalDate = baseDate
        var pendingMerchant: String? = null
        var pendingTime: Pair<Int, Int>? = null
        var pendingAmount: Pair<Boolean, Long>? = null
        val rows = mutableListOf<Row>()
        val seqCounter = mutableMapOf<String, Int>()

        fun flushIfReady() {
            val amt = pendingAmount ?: return
            val merchant = pendingMerchant?.takeIf { it.isNotBlank() } ?: return
            val (hour, minute) = pendingTime ?: (12 to 0)
            val occurredAt = LocalDateTime.of(
                activeDate.year,
                activeDate.monthValue,
                activeDate.dayOfMonth,
                hour,
                minute,
            ).atZone(zone).toInstant().toEpochMilli()
            val minuteKey = "${occurredAt / 60_000L}|${amt.second}|$merchant|${amt.first}"
            val seq = seqCounter.getOrDefault(minuteKey, 0)
            seqCounter[minuteKey] = seq + 1
            val salt = if (amt.first) "$merchant#CMB_IN" else merchant
            val hash = DedupHash.txHashWithSeq(occurredAt, amt.second, salt, seq)
            rows += Row(
                merchantRaw = merchant,
                amountCents = amt.second,
                isCredit = amt.first,
                occurredAt = occurredAt,
                dedupHash = hash,
            )
            pendingMerchant = null
            pendingTime = null
            pendingAmount = null
        }

        for (line in clean) {
            if (line in UI_NOISE || PAGE_ANCHORS.any { line == it }) continue
            if (BALANCE_WORDS.any(line::contains) && !AMOUNT_SIGNED.matches(line)) {
                // 跳过余额说明节点，防止把余额当商户名
                continue
            }
            if (line.startsWith("余额") || line.contains("账户余额")) {
                pendingMerchant = null
                pendingAmount = null
                continue
            }

            FULL_DATE_TIME.matchEntire(line)?.let { m ->
                val y = m.groupValues[1].toInt()
                val mo = m.groupValues[2].toInt()
                val d = m.groupValues[3].toInt()
                val h = m.groupValues[4].toInt()
                val mi = m.groupValues[5].toInt()
                runCatching { activeDate = LocalDate.of(y, mo, d) }
                pendingTime = h.coerceIn(0, 23) to mi.coerceIn(0, 59)
                flushIfReady()
                continue
            }
            MD_TIME.matchEntire(line)?.let { m ->
                val mo = m.groupValues[1].toInt()
                val d = m.groupValues[2].toInt()
                val h = m.groupValues[3].toInt()
                val mi = m.groupValues[4].toInt()
                runCatching { activeDate = LocalDate.of(baseDate.year, mo, d) }
                pendingTime = h.coerceIn(0, 23) to mi.coerceIn(0, 59)
                flushIfReady()
                continue
            }
            DATE_HEAD_YMD.matchEntire(line)?.let { m ->
                flushIfReady()
                val y = m.groupValues[1].toInt()
                val mo = m.groupValues[2].toInt()
                val d = m.groupValues[3].toInt()
                runCatching { activeDate = LocalDate.of(y, mo, d) }
                continue
            }
            DATE_HEAD_MD.matchEntire(line)?.let { m ->
                flushIfReady()
                val mo = m.groupValues[1].toInt()
                val d = m.groupValues[2].toInt()
                runCatching { activeDate = LocalDate.of(baseDate.year, mo, d) }
                continue
            }
            if (line == "今天") {
                flushIfReady()
                activeDate = baseDate
                continue
            }
            if (line == "昨天") {
                flushIfReady()
                activeDate = baseDate.minusDays(1)
                continue
            }
            TIME_ONLY.matchEntire(line)?.let { m ->
                val h = m.groupValues[1].toInt()
                val mi = m.groupValues[2].toInt()
                pendingTime = h.coerceIn(0, 23) to mi.coerceIn(0, 59)
                flushIfReady()
                continue
            }
            AMOUNT_SIGNED.matchEntire(line)?.let { m ->
                val isCredit = m.groupValues[1] == "+"
                val cents = Money.fromYuan(m.groupValues[2]) ?: 0L
                if (cents <= 0L) {
                    // 跳过 0 元行
                    pendingMerchant = null
                    pendingAmount = null
                    pendingTime = null
                } else {
                    if (pendingAmount != null) flushIfReady()
                    pendingAmount = isCredit to cents
                    if (pendingMerchant != null && pendingTime != null) flushIfReady()
                }
                continue
            }
            // 跳过月度汇总行，如「支出 ¥1,234.56」「收入 ¥500.00」
            if (line.startsWith("支出") || line.startsWith("收入")) continue

            if (pendingMerchant != null && pendingAmount != null) {
                flushIfReady()
            }
            if (pendingMerchant == null) {
                pendingMerchant = line
            }
        }
        flushIfReady()
        return Page(rows = rows, hasAnchor = true)
    }
}
