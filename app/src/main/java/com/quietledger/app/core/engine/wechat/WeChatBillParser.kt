package com.quietledger.app.core.engine.wechat

import com.quietledger.app.core.engine.payment.PaymentKind
import com.quietledger.app.core.model.DedupHash
import com.quietledger.app.core.model.Money

/**
 * SPEC §3.3 第 3 层：账单明细页增量扫表。页面是扁平文本流（标题 / 时间 / 金额各占节点，滚动保留旧节点），
 * 故**以金额行为锚**向两侧取标题与时间，严禁依赖节点下标；凑不齐标题即丢弃。
 */
object WeChatBillParser {
    // 至少携带正负号、货币符或「元」单位之一，严禁把排行榜名次「1~10」或纯数字当成金额。
    private val AMOUNT = Regex(
        "^(?:([+-])\\s*[¥￥]?\\s*([0-9][0-9,]*(?:\\.[0-9]{1,2})?)\\s*元?|" +
            "[¥￥]\\s*([0-9][0-9,]*(?:\\.[0-9]{1,2})?)\\s*元?|" +
            "([0-9][0-9,]*(?:\\.[0-9]{1,2})?)\\s*元)$",
    )
    private val AMOUNT_INLINE = Regex("[+-]?\\s*[¥￥]?\\s*[0-9][0-9,]*(?:\\.[0-9]{1,2})?\\s*元?")
    private val TIME = Regex("(?:(今天|昨天|(\\d{1,2})月(\\d{1,2})日)\\s*)?(\\d{1,2}):(\\d{2})")
    private val TIME_OFFSETS = intArrayOf(0, -1, -2, -3, 1, 2)
    private val NOISE = listOf("账单", "筛选", "全部交易", "收支明细", "统计", "汇总", "月账单", "点击查看", "微信支付")
    private val CREDIT = listOf("已收款", "收款成功", "已存入零钱", "收到", "退款", "过期退还", "已退回")
    private val REFUND = listOf("退款", "过期退还", "已退回", "原路退回")
    /** 强页头锚点：避免把普通微信聊天窗口、小程序或统计页误认成微信账单流水页。 */
    private val PAGE_ANCHORS = listOf("收支明细", "收支明細", "全部交易")
    private val SELF_APP_NOISE = listOf("总净资产", "余额本地维护", "收件箱")
    /** 年度/月度统计与消费报告黑名单（繁简归一后匹配）：严禁把统计总额或排行榜序号抓成流水。 */
    private val STRICT_REPORT_MARKERS = listOf(
        "年账单", "年度账单", "每月支出对比", "支出排行榜",
        "当月支出排行榜", "年度支出", "消费构成", "共支出", "共收入", "笔，合计", "笔,合计",
    )
    /** 聊天/公众号黑名单：任意节点命中即严禁判为账单页，彻底封死 Weixin Pay 聊天卡片误抓。 */
    val NON_BILL_PAGE_MARKERS = listOf(
        "Weixin Pay", "付款服务", "付款服務", "我的账单", "我的帳單",
        "记账日报", "記賬日報", "查看交易详情", "查看交易詳情",
        "日报设置", "日報設置", "可给对方留言", "可給對方留言",
    )

    private fun hasBillAnchor(raw: String): Boolean {
        val line = WeChatTextNormalizer.toSimplified(raw)
        return PAGE_ANCHORS.any(raw::contains) || PAGE_ANCHORS.any(line::contains)
    }

    private fun isStrictReportMarker(line: String, texts: List<String>): Boolean {
        if (STRICT_REPORT_MARKERS.any(line::contains)) return true
        if (!line.contains("收支统计")) return false
        // 简体微信把「收支统计」入口放在账单列表上。只有读到流水时才放行，月报和纯汇总仍拦截。
        if (texts.any { WeChatTextNormalizer.toSimplified(it).contains("月账单") }) return true
        if (texts.any(WeChatBillRowParser::isRowLabel)) return false
        // 扁平节点要有明细页头和金额附近的独立时间，不能把「更新于 12:00」当作交易时间。
        if (texts.none(::hasBillAnchor)) return true
        return texts.indices.none { i ->
            AMOUNT.matches(texts[i].trim()) && TIME_OFFSETS.any { offset ->
                texts.getOrNull(i + offset)?.trim()?.matches(TIME) == true
            }
        }
    }

    fun isReportOrStatsPage(texts: List<String>): Boolean = texts.any { raw ->
        val line = WeChatTextNormalizer.toSimplified(raw)
        isStrictReportMarker(line, texts) || line.contains("月账单")
    }

    fun hasStrictReportMarker(texts: List<String>): Boolean = texts.any { raw ->
        val line = WeChatTextNormalizer.toSimplified(raw)
        isStrictReportMarker(line, texts)
    }

    fun hasNonBillMarker(texts: List<String>): Boolean = texts.any { raw ->
        val line = WeChatTextNormalizer.toSimplified(raw)
        SELF_APP_NOISE.any(raw::contains) || NON_BILL_PAGE_MARKERS.any(raw::contains) ||
            SELF_APP_NOISE.any(line::contains) || NON_BILL_PAGE_MARKERS.any(line::contains) ||
            isStrictReportMarker(line, texts)
    }

    fun looksLikeBillPage(texts: List<String>): Boolean {
        if (hasNonBillMarker(texts) || isReportOrStatsPage(texts)) return false
        return texts.any(::hasBillAnchor)
    }

    fun parseNodes(texts: List<String>, pageAt: Long): List<WeChatBillRow> {
        if (pageAt <= 0L) return emptyList()
        val lines = texts.map(String::trim).filter(String::isNotEmpty)
        if (!looksLikeBillPage(lines)) return emptyList()
        val counts = mutableMapOf<Triple<Long, Long, String>, Int>()
        return lines.indices.mapNotNull { i ->
            val (sign, cents) = parseAmount(lines[i]) ?: return@mapNotNull null
            val title = titleBefore(lines, i) ?: return@mapNotNull null
            val kind = kindOf(title, sign)
            // 账单列表每笔必须有临近时间节点；找不到时间的统计汇总/排行榜数字直接丢弃，绝不回退 pageAt 伪造发生时间。
            val (timeIndex, occurredAt) = timeNear(lines, i, pageAt) ?: return@mapNotNull null
            val key = Triple(occurredAt, cents, title)
            val seq = counts.getOrDefault(key, 0)
            counts[key] = seq + 1
            WeChatBillRow(
                title = title,
                kind = kind,
                amountCents = cents,
                occurredAt = occurredAt,
                refunded = sign == "-" && kind == PaymentKind.TRANSFER_OUT && hasReturnMark(lines, i, timeIndex, title),
                dedupHash = DedupHash.txHashWithSeq(occurredAt, cents, title, seq),
            )
        }.sortedByDescending { it.occurredAt }
    }

    private fun parseAmount(line: String): Pair<String, Long>? {
        val hit = AMOUNT.matchEntire(line) ?: return null
        val sign = hit.groupValues[1]
        val rawAmount = hit.groupValues[2].ifEmpty { hit.groupValues[3] }.ifEmpty { hit.groupValues[4] }
        val cents = Money.fromYuan(rawAmount)?.takeIf { it > 0L } ?: return null
        return sign to cents
    }
    fun kindOf(title: String, sign: String): PaymentKind {
        val sim = WeChatTextNormalizer.toSimplified(title)
        if (REFUND.any(sim::contains)) return PaymentKind.REFUND
        val credit = sign == "+" || (sign.isEmpty() && CREDIT.any(sim::contains))
        val packet = sim.contains("红包")
        if (!packet && !sim.contains("转账")) return if (credit) PaymentKind.RECEIPT_IN else PaymentKind.PAYMENT
        return when {
            credit && packet -> PaymentKind.RED_PACKET_IN
            credit -> PaymentKind.TRANSFER_IN
            packet -> PaymentKind.RED_PACKET_OUT
            else -> PaymentKind.TRANSFER_OUT
        }
    }
    private fun titleBefore(lines: List<String>, index: Int): String? =
        (index - 1 downTo 0).firstNotNullOfOrNull { cleanTitle(lines[it]) }
            ?: cleanTitle(lines[index].replace(AMOUNT_INLINE, " "))

    private fun isReturnMark(line: String) = WeChatBillRowParser.isRefundStatus(line, PaymentKind.TRANSFER_OUT)

    // 扁平节点的状态可以排在金额前或后。只在这一笔连续的标题、时间和金额旁找，不能跨行借用。
    private fun hasReturnMark(lines: List<String>, amount: Int, timeIndex: Int, title: String): Boolean {
        var i = amount - 1
        var marked = false
        while (i >= 0 && i >= amount - 2) {
            if (isReturnMark(lines[i])) marked = true
            else if (i != timeIndex || !TIME.matches(lines[i])) break
            i--
        }
        if (i < 0 || cleanTitle(lines[i]) != title) return false
        // 只有本笔采用的时间才能越过，下一笔的时间就是边界。
        val after = if (timeIndex == amount + 1 && TIME.matches(lines[timeIndex])) amount + 2 else amount + 1
        return marked || lines.getOrNull(after)?.let(::isReturnMark) == true
    }

    private fun cleanTitle(line: String): String? = line.replace(TIME, " ").trim().let {
        if (isReturnMark(it)) return null
        val sim = WeChatTextNormalizer.toSimplified(it)
        it.takeIf { s -> s.isNotBlank() && !AMOUNT.matches(s) && NOISE.none(sim::contains) && s.any { c -> c.isLetter() || c.isDigit() } }
            ?.takeIf { s -> s.length <= TITLE_MAX }
    }
    private fun timeNear(lines: List<String>, index: Int, pageAt: Long): Pair<Int, Long>? {
        for (offset in TIME_OFFSETS) {
            val i = index + offset
            val m = if (i in lines.indices) TIME.find(lines[i]) else null
            if (m == null) continue
            val g = m.groupValues
            val hint = if (g[1].isNotBlank()) g[1] else if (g[2].isNotBlank()) "${g[2]}月${g[3]}日" else "今天"
            val dayStart = WeChatPageParser.dayStart(hint, pageAt) ?: continue
            return i to (dayStart + (g[4].toInt() * 60L + g[5].toInt()) * 60_000L)
        }
        return null
    }
    private const val TITLE_MAX = 60
}
