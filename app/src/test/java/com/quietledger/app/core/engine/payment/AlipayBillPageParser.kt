package com.quietledger.app.core.engine.payment

import com.quietledger.app.core.model.DedupHash
import com.quietledger.app.core.model.LedgerZone
import com.quietledger.app.core.model.Money
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * 支付宝「我的账单」页（`我的 → 我的账单`，`XRiverActivity` 小程序）纯 Kotlin 解析器。
 *
 * 解析无障碍服务收到的支付宝页面标签。以下示例均为虚构。
 *
 * 每条流水被压进**一个 `content-desc`**，逗号分段、字段位置固定：
 *
 * ```
 * 网费，-18.20元，，教育培訓，，10-17 08:41
 * 高德打车订单，-29.48元，自動扣款成功，交通出行自動扣款成功，，09-26 14:23
 * 余额升级服务收益发放，0.01元，，投資理財，，09-15 07:24
 * 校园卡充值，-89.80元，，教育培訓，，10-17 08:41
 * ```
 *
 * 结构：`商户，±金额元，[支付状态]，[分类+状态]，[空]，MM-DD HH:MM`
 * ——注意第 3、4 段**可能为空**（手动付款无「自動扣款成功」，也无分类后缀），
 * 因此必须**按段数取尾部时间**，不能写死下标。
 *
 * ## 关于 `-0.00 元` 的记录
 *
 * 页面里大量出现 `饮水机记账(支付宝无实际扣款)，-0.00元，自動扣款成功，生活服務自動扣款成功，，11-25 20:33`。
 * 这些是校园饮水机/热水表的记账通知，**支付宝里确实没有实际扣款**（文案已写明）。
 *
 * **产品口径（用户明确要求）**：不过滤，页面有什么就记什么，实际记账。
 * 因此本解析器**如实产出 0 元行**，由上层按 `CampusAmountParser` 同款口径处理
 * （`amountCents > 0` 的模型约束导致 0 元无法成行，这一点在 [AlipayBillRow] 的构造里显式处理，
 * 见下方 `refundable` 注释），并在留痕表里记录，绝不静默丢弃。
 */
object AlipayBillPageParser {
    private val closedStatuses = setOf("交易关闭", "交易已关闭", "已关闭", "交易關閉", "交易已關閉", "已關閉")

    /** 月度汇总行：`支出1,286.40` / `收入0.00` 或原生 `支出 ￥1,286.40    收入 ￥0.00`。 */
    internal val WALLET_INTEREST = setOf("余额升级服务收益发放", "余额宝收益发放", "餘額升級服務收益發放", "餘額寶收益發放")
    private val SUMMARY = Regex("^(支出|收入)([0-9][0-9,]*(?:\\.[0-9]{1,2})?)$")
    private val NATIVE_SUMMARY = Regex("^支出\\s*[¥￥]([0-9][0-9,]*(?:\\.[0-9]{1,2})?)\\s+收入\\s*[¥￥]([0-9][0-9,]*(?:\\.[0-9]{1,2})?)$")

    /** 页面月份：`2026年11月`。 */
    private val PAGE_MONTH = Regex("^(\\d{4})年(\\d{1,2})月$")

    /** 尾部时间：`MM-DD HH:MM`（出现在最后一个逗号段）。 */
    private val TAIL_TIME = Regex("^(\\d{1,2})-(\\d{1,2})\\s+(\\d{1,2}):(\\d{2})$")

    /** 金额段：`-18.20元` / `0.01元`（单位「元」必要）。 */
    private val AMOUNT_SEG = Regex("^([+-]?)\\s*([0-9][0-9,]*(?:\\.[0-9]{1,2})?)元$")

    /** 原生账单列表页（`BillMainListActivity`, `appId=20000003`）金额节点。 */
    private val NATIVE_AMOUNT_TEXT = Regex("^([+-])?([0-9][0-9,]*(?:\\.[0-9]{1,2})?)$")
    private val NATIVE_AMOUNT_DESC = Regex("^(支出|收入)([0-9][0-9,]*(?:\\.[0-9]{1,2})?)元$")
    private val NATIVE_MONTH_DAY = Regex("^(\\d{1,2})-(\\d{1,2})$")
    private val NATIVE_MONTH_DAY_CN = Regex("^(\\d{1,2})月(\\d{1,2})日$")
    private val NATIVE_HHMM = Regex("^(\\d{1,2}):(\\d{2})$")

    /** 筛选 chip 与页面框架文本，绝不是流水。 */
    private val EXCLUDED = setOf(
        "搜尋交易記錄", "贴纸", "全部", "支出", "轉賬", "退款", "訂單", "線下消費",
        "充值繳費", "網購", "二維碼收款", "篩選", "加載中", "fmt", "列表", "original",
        "分析", "返回", "更多", "搜尋", "搜索", "服務中", "服务中", "待評價", "待评价",
        "收支分析", "月",
    )

    /** 页面识别锚点：有月份汇总或搜索框即认为在账单页。 */
    private val PAGE_ANCHORS = listOf("搜尋交易記錄", "搜尋交易记录", "全部", "篩選", "筛选", "收支分析")

    data class Row(
        val merchantRaw: String,
        val amountCents: Long,
        val isCredit: Boolean,
        val payStatus: String,
        val categoryHint: String,
        val occurredAt: Long,
        val dedupHash: String,
        val methodHint: String = "",
        val payment: AlipayPayment? = null,
    ) {
        // 旧 txHash 不含方向，不能直接当作跨账户、跨收支方向的唯一键。
        val listKey: String get() = (if (isCredit) "ali-bill:in:" else "ali-bill:out:") + dedupHash
        val billKey: String get() = payment?.let { "ali-bill:out:order:" + it.orderHash } ?: listKey
        val funding: AlipayFunding get() = payment?.funding ?: AlipayFunding.detect("$payStatus $categoryHint $methodHint")
    }

    data class Page(
        val rows: List<Row>,
        val pageYear: Int?,
        val pageMonth: Int?,
        val summaryExpenseCents: Long?,
        val summaryIncomeCents: Long?,
    )

    fun isRowLabel(label: String): Boolean =
        NATIVE_AMOUNT_DESC.matches(label.trim()) ||
            ('，' in label && TAIL_TIME.matches(label.substringAfterLast('，').trim()))

    /** 免押、解冻等行也占据列表高度。只拿它们判断两屏衔接，不推断收支。 */
    internal fun pageMarkers(labels: List<String>, rows: List<Row>): Set<String> = buildSet {
        rows.mapTo(this) { it.billKey }
        val parts = labels.map(String::trim).filter(String::isNotEmpty)
        for ((index, time) in parts.withIndex()) {
            if (!NATIVE_HHMM.matches(time)) continue
            val day = parts.getOrNull(index - 1) ?: continue
            if (!NATIVE_MONTH_DAY.matches(day) && !NATIVE_MONTH_DAY_CN.matches(day) &&
                day != "今天" && day != "昨天") continue
            val amountAt = (index - 2 downTo maxOf(1, index - 7)).firstOrNull {
                NATIVE_AMOUNT_TEXT.matches(parts[it])
            } ?: continue
            add(DedupHash.sha256Hex(parts[amountAt - 1], parts[amountAt], day, time))
        }
    }

    fun looksLikeBillPage(texts: List<String>): Boolean {
        val cleaned = texts.map(String::trim).filter(String::isNotEmpty)
        if (cleaned.isEmpty()) return false
        val hasAnchor = PAGE_ANCHORS.any { a -> cleaned.any { it == a } }
        val hasSummary = cleaned.any { SUMMARY.matches(it) || NATIVE_SUMMARY.matches(it) }
        val hasMonth = cleaned.any { PAGE_MONTH.matches(it) }
        val hasNativeAmount = cleaned.any { NATIVE_AMOUNT_DESC.matches(it) }
        return hasAnchor && (hasSummary || hasMonth || hasNativeAmount)
    }

    fun parse(
        labels: List<String>,
        pageAt: Long,
        zone: ZoneId = LedgerZone.current,
        distinctNodes: Boolean = false,
    ): Page {
        if (pageAt <= 0L || labels.isEmpty()) {
            return Page(emptyList(), null, null, null, null)
        }
        var year: Int? = null
        var month: Int? = null
        var expense: Long? = null
        var income: Long? = null

        // 第一遍：抓页面月份与月度汇总（兼容小程序汇总与原生汇总行）。
        for (raw in labels) {
            val t = raw.trim()
            if (t.isEmpty()) continue
            PAGE_MONTH.matchEntire(t)?.let { m ->
                year = m.groupValues[1].toIntOrNull()
                month = m.groupValues[2].toIntOrNull()
            }
            SUMMARY.matchEntire(t)?.let { m ->
                val cents = Money.fromYuan(m.groupValues[2])
                if (cents != null && cents >= 0L) {
                    if (m.groupValues[1] == "支出") expense = cents else income = cents
                }
            }
            NATIVE_SUMMARY.matchEntire(t)?.let { m ->
                Money.fromYuan(m.groupValues[1])?.takeIf { it >= 0L }?.let { expense = it }
                Money.fromYuan(m.groupValues[2])?.takeIf { it >= 0L }?.let { income = it }
            }
        }

        // 第二遍：优先解析 XRiverActivity 逗号压缩行，若无命中则解析原生 BillMainListActivity 扁平节点流。
        val rows = mutableListOf<Row>()
        val lines = labels.map(String::trim).filter(String::isNotEmpty)
        // 真机已在节点层按位置去掉镜像。同字不同位置的两笔不能再按文字去重。
        for (line in if (distinctNodes) lines else lines.distinct()) {
            rowOf(line, pageAt, year, zone)?.let(rows::add)
        }
        if (rows.isEmpty()) {
            rows += parseNativeList(labels, pageAt, year, zone)
        }
        val counts = mutableMapOf<Triple<Long, Long, String>, Int>()
        val sequencedRows = rows.map { row ->
            val key = Triple(row.occurredAt, if (row.isCredit) -row.amountCents else row.amountCents, row.merchantRaw)
            val seq = counts.getOrDefault(key, 0)
            counts[key] = seq + 1
            row.copy(dedupHash = DedupHash.txHashWithSeq(row.occurredAt, row.amountCents, row.merchantRaw, seq))
        }
        return Page(
            rows = sequencedRows,
            pageYear = year,
            pageMonth = month,
            summaryExpenseCents = expense,
            summaryIncomeCents = income,
        )
    }

    /** 解析支付宝原生账单列表页（`BillMainListActivity`, `appId=20000003`）：以 `支出X元`/`收入X元` 为金额锚点。 */
    private fun parseNativeList(
        labels: List<String>,
        pageAt: Long,
        pageYear: Int?,
        zone: ZoneId,
    ): List<Row> {
        val cleaned = labels.map(String::trim).filter(String::isNotEmpty)
        val today = Instant.ofEpochMilli(pageAt).atZone(zone).toLocalDate()
        val out = mutableListOf<Row>()
        var i = 0
        while (i < cleaned.size) {
            val descMatch = NATIVE_AMOUNT_DESC.matchEntire(cleaned[i])
            if (descMatch == null) {
                i++
                continue
            }
            val isCredit = descMatch.groupValues[1] == "收入"
            val amountCents = Money.fromYuan(descMatch.groupValues[2])
            if (amountCents == null) {
                i++
                continue
            }
            // 商户在金额锚点之前：AccessibilityNodes 会依次吐出商户、"-100.00"、"支出100.00元"。
            var mIdx = i - 1
            if (mIdx >= 0 && NATIVE_AMOUNT_TEXT.matches(cleaned[mIdx])) mIdx--
            val merchant = cleaned.getOrNull(mIdx)
                ?.takeIf { it !in EXCLUDED && !NATIVE_SUMMARY.matches(it) && !it.startsWith("\\u") }
            if (merchant.isNullOrBlank()) {
                i++
                continue
            }
            // 向后找日期与时间（最多看 6 个节点，遇下一笔金额则中止）。
            var dateMd: Pair<Int, Int>? = null
            var timeHm: Pair<Int, Int>? = null
            var categoryHint = ""
            var payStatus = ""
            val metadata = mutableListOf<String>()
            var j = i + 1
            val limit = (i + 7).coerceAtMost(cleaned.size)
            while (j < limit) {
                val cur = cleaned[j]
                if (NATIVE_AMOUNT_DESC.matches(cur)) break
                metadata += cur
                when {
                    cur == "今天" -> if (dateMd == null) dateMd = today.monthValue to today.dayOfMonth
                    cur == "昨天" -> if (dateMd == null) {
                        val y = today.minusDays(1)
                        dateMd = y.monthValue to y.dayOfMonth
                    }
                    NATIVE_MONTH_DAY.matches(cur) -> {
                        val dm = NATIVE_MONTH_DAY.matchEntire(cur)!!
                        dateMd = dm.groupValues[1].toInt() to dm.groupValues[2].toInt()
                    }
                    NATIVE_MONTH_DAY_CN.matches(cur) -> if (dateMd == null) {
                        val dm = NATIVE_MONTH_DAY_CN.matchEntire(cur)!!
                        dateMd = dm.groupValues[1].toInt() to dm.groupValues[2].toInt()
                    }
                    NATIVE_HHMM.matches(cur) -> {
                        val hm = NATIVE_HHMM.matchEntire(cur)!!
                        timeHm = hm.groupValues[1].toInt() to hm.groupValues[2].toInt()
                        break
                    }
                    cur.contains("扣款") || cur.contains("成功") || cur.contains("退款") -> payStatus = cur
                    categoryHint.isEmpty() -> categoryHint = cur
                }
                j++
            }
            val dm = dateMd
            val hm = timeHm
            if (dm != null && hm != null && metadata.none(closedStatuses::contains)) {
                occurredAt(pageYear, dm.first, dm.second, hm.first, hm.second, pageAt, zone)?.let { ts ->
                    out += Row(
                        merchantRaw = merchant,
                        amountCents = amountCents,
                        isCredit = isCredit,
                        payStatus = payStatus,
                        methodHint = metadata.joinToString(" "),
                        categoryHint = categoryHint,
                        occurredAt = ts,
                        dedupHash = DedupHash.txHash(ts, amountCents, merchant),
                    )
                }
            }
            i = if (j < cleaned.size && NATIVE_AMOUNT_DESC.matches(cleaned[j])) j else j + 1
        }
        return out
    }

    /**
     * 单条 `content-desc` → 流水行；不是流水返回 null。
     *
     * **金额段要「从右往左找第一个金额」定位，不能按固定下标或「倒数第二段」取。**
     * 真机实测段结构是 `商户，金额元，[状态]，[分类]，[空]，MM-DD HH:MM`，
     * 但**商户名本身可能含中文逗号**（`月卡（游戏充值，谨防上当受骗）`），
     * 一旦被切开，金额就会落到第 3 段而不是第 2 段。从右往左找金额可以同时兼容两种情况：
     * 找到后「它前面所有段」用「，」拼回就是完整商户名。
     */
    fun rowOf(
        raw: String,
        pageAt: Long,
        pageYear: Int? = null,
        zone: ZoneId = LedgerZone.current,
    ): Row? {
        val line = raw.trim()
        if (line.isEmpty() || line in EXCLUDED) return null
        val segs = line.split("，").map(String::trim)
        if (segs.size < 3) return null

        // 末尾必须是 `MM-DD HH:MM`。
        val tail = segs.lastOrNull()?.let { TAIL_TIME.matchEntire(it) } ?: return null
        val month = tail.groupValues[1].toIntOrNull() ?: return null
        val day = tail.groupValues[2].toIntOrNull() ?: return null
        val hour = tail.groupValues[3].toIntOrNull() ?: return null
        val minute = tail.groupValues[4].toIntOrNull() ?: return null

        // 从右往左找第一个「±N元」段（跳过末尾的时间段）。
        var amountIdx = -1
        for (i in segs.size - 2 downTo 0) {
            if (AMOUNT_SEG.matches(segs[i])) { amountIdx = i; break }
        }
        if (amountIdx < 1) return null
        val amountMatch = AMOUNT_SEG.matchEntire(segs[amountIdx]) ?: return null
        val amountCents = Money.fromYuan(amountMatch.groupValues[2]) ?: return null
        val sign = amountMatch.groupValues[1]

        // 金额段之前的**全部**段用「，」拼回：这样商户名里含逗号也不会被切断。
        val merchantFull = segs.subList(0, amountIdx).joinToString("，").trim()
        if (merchantFull.isEmpty()) return null

        val metadata = segs.subList(amountIdx + 1, segs.lastIndex)
        if (metadata.any(closedStatuses::contains)) return null
        val payStatus = metadata.getOrNull(0).orEmpty()
        val categoryHint = metadata.getOrNull(1).orEmpty()
        val isCredit = sign == "+" || (sign.isEmpty() && merchantFull in WALLET_INTEREST)

        val occurredAt = occurredAt(pageYear, month, day, hour, minute, pageAt, zone) ?: return null
        return Row(
            merchantRaw = merchantFull,
            amountCents = amountCents,
            isCredit = isCredit,
            payStatus = payStatus,
            categoryHint = categoryHint,
            occurredAt = occurredAt,
            dedupHash = DedupHash.txHash(occurredAt, amountCents, merchantFull),
            methodHint = metadata.drop(2).joinToString(" "),
        )
    }

    /**
     * 补全年份：优先用页面顶部 `YYYY年M月` 的年份；算出的时刻若晚于读取时刻，
     * 说明是上一年的同一月日（跨年翻旧账），自动回退一年，保证流水不落在未来。
     */
    fun occurredAt(
        pageYear: Int?,
        month: Int,
        day: Int,
        hour: Int,
        minute: Int,
        pageAt: Long,
        zone: ZoneId = LedgerZone.current,
    ): Long? {
        if (month !in 1..12 || day !in 1..31 || hour !in 0..23 || minute !in 0..59) return null
        val base = Instant.ofEpochMilli(pageAt).atZone(zone)
        val year = pageYear ?: base.year
        var candidate = runCatching {
            LocalDateTime.of(year, month, day, hour, minute).atZone(zone).toInstant().toEpochMilli()
        }.getOrNull() ?: return null
        if (candidate > pageAt) {
            candidate = runCatching {
                LocalDateTime.of(year - 1, month, day, hour, minute).atZone(zone).toInstant().toEpochMilli()
            }.getOrNull() ?: return null
        }
        return candidate
    }
}
