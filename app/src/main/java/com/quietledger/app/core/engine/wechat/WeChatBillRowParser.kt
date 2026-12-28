package com.quietledger.app.core.engine.wechat

import com.quietledger.app.core.engine.payment.PaymentKind
import com.quietledger.app.core.model.DedupHash
import com.quietledger.app.core.model.LedgerZone
import com.quietledger.app.core.model.Money
import java.time.Instant
import java.time.LocalDateTime
import java.time.YearMonth
import java.time.ZoneId

/**
 * 微信账单页「兼容入口」的整行解析器（与 [WeChatBillParser] 视角完全不同）。
 *
 * **为什么需要第二套解析器**：普通无障碍入口读到的页面是**扁平文本流**（标题/时间/金额各占一个节点），
 * 所以 [WeChatBillParser] 要用「金额行为锚、向两侧找标题与时间」的策略。
 * 而在兼容入口下，微信把**整条流水压缩进一个 `content-desc` 字符串**，四要素齐全且顺序固定：
 *
 * ```
 * 京东,11月25日13点58分,支出18.40元,按钮。点按两次并按住可长按
 * 转账-来自示例蓝莓,11月23日14点41分,收入10.40元,按钮。点按两次并按住可长按
 * ```
 *
 * 页面可能同时提供可见和屏幕外节点，重复行需按来源去重。
 *
 * **两条与常识相反的实测细节，改代码前务必读完**：
 * 1. 分钟**不保证补零**：`11点51分` 与 `11点2分` 同时存在，正则必须接受 `\d{1,2}`。
 * 2. 页面年份缺失：`11月25日` 不含年份，必须由调用方传入参考时刻按「不超过未来」向上取整年。
 *
 * 部分版本仅提供扁平节点。页面读取的已知限制见使用说明。
 */
object WeChatBillRowParser {

    /**
     * 整行格式：`商户,时间,方向金额[,已全額退款],按钮.`
     *
     * - 商户用**非贪婪**匹配：商户名本身可能含逗号（如「食堂,二楼」），交给后面的时间锚点定位。
     * - 尾部 `,按钮。…` 是可选的：微信不同版本/不同节点可能不带无障碍操作提示。
     * - 金额允许千分位与 1~2 位小数（`18.40` / `1,234.5`），由 [Money.fromYuan] 统一折算整数分。
     * - **`已全額退款` 标记单独捕获**：例如原支出行可以写成
     *   `转账-转给DemoPal,11月7日20点0分,支出0.01元,已全額退款,按钮。…`，
     *   它是「这笔钱已退回」的唯一证据，绝不能当成普通支出记全额（详见 [WeChatBillRow.refunded]）。
     */
    private val ROW = Regex(
        "^(?<merchant>.+?),(?<month>\\d{1,2})月(?<day>\\d{1,2})日" +
            "(?<hour>\\d{1,2})[点點](?<minute>\\d{1,2})分" +
            ",(?<dir>支出|收入)(?<amount>[0-9][0-9,]*(?:\\.[0-9]{1,2})?)元" +
            "(?:,(?<status>[^,]*))?" +
            "(?:,.*)?$",
    )

    private val fullRefund = Regex("已退款|已全[额額](?:退款|退[还還])")
    private val transferReturned = Regex("[对對]方已退[还還]")

    /** 只认完整的已完成状态。好友昵称、操作提示、部分退还或退款中都不能冲销全额。 */
    internal fun isRefundStatus(text: String, kind: PaymentKind): Boolean =
        fullRefund.matches(text) || (kind == PaymentKind.TRANSFER_OUT && transferReturned.matches(text))

    /** 页面顶部汇总：`支出￥312.45` / `收入￥154.80`，用于校验月度合计。 */
    private val SUMMARY = Regex("^(支出|收入)[¥￥]([0-9][0-9,]*(?:\\.[0-9]{1,2})?)$")

    /** 一次解析的结果：流水行 + 页面顶部汇总（可能为 null）。 */
    data class Page(
        val rows: List<WeChatBillRow>,
        val summaryExpenseCents: Long?,
        val summaryIncomeCents: Long?,
    )

    /**
     * 从 `content-desc` 文本集合解析整页。
     *
     * @param labels 页面所有非空 `text` 与 `content-desc`；**必须整页传进来**，不要逐条传
     *   （逐条传会让商户名与时间分家，一条也解析不出来——这个坑在项目里踩过）。
     * @param pageAt 页面读取时刻，用于补全缺失的年份。
     * @param zone 时间解释时区；账单页显示的是本机本地时间，默认取系统时区。
     */
    fun parse(
        labels: List<String>,
        pageAt: Long,
        zone: ZoneId = LedgerZone.current,
    ): Page = parseNodeRows(labels.map(String::trim).distinct(), pageAt, zone)

    internal fun isRowLabel(text: String) = text.contains("月") && ROW.matches(text.trim())

    /** 真正的账单节点已按同一屏内的位置去重。不同位置的同名同分同行仍各占一个序号。 */
    internal fun parseNodeRows(
        labels: List<String>, pageAt: Long, zone: ZoneId = LedgerZone.current,
    ): Page {
        if (pageAt <= 0L) return Page(emptyList(), null, null)
        var expense: Long? = null
        var income: Long? = null
        val rows = mutableListOf<WeChatBillRow>()
        val counts = mutableMapOf<Triple<Long, Long, String>, Int>()
        for (line in labels.map(String::trim).filter(String::isNotEmpty)) {
            SUMMARY.matchEntire(line)?.let { m ->
                val cents = Money.fromYuan(m.groupValues[2])
                if (cents != null && cents >= 0L) {
                    if (m.groupValues[1] == "支出") expense = cents else income = cents
                }
                return@let
            }
            rowOf(line, pageAt, zone)?.let { row ->
                val key = Triple(row.occurredAt, row.amountCents, row.title)
                val seq = counts.getOrDefault(key, 0)
                counts[key] = seq + 1
                rows += row.copy(dedupHash = DedupHash.txHashWithSeq(row.occurredAt, row.amountCents, row.title, seq))
            }
        }
        return Page(rows, expense, income)
    }

    /** 单行 → 流水行；格式不符返回 null（宁可丢一条，也不猜）。 */
    fun rowOf(line: String, pageAt: Long, zone: ZoneId = LedgerZone.current): WeChatBillRow? {
        val m = ROW.matchEntire(line.trim()) ?: return null
        // 命名组在 Kotlin `Regex` 里不改变 groupValues 的顺序，这里显式取命名组，
        // 避免「按下标取错一列」这类静默错误（曾把方向当成金额，导致整页 0 条解析成功）。
        val merchant = m.groups["merchant"]?.value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val month = m.groups["month"]?.value?.toIntOrNull() ?: return null
        val day = m.groups["day"]?.value?.toIntOrNull() ?: return null
        val hour = m.groups["hour"]?.value?.toIntOrNull() ?: return null
        val minute = m.groups["minute"]?.value?.toIntOrNull() ?: return null
        val cents = m.groups["amount"]?.value?.let(Money::fromYuan)?.takeIf { it > 0L } ?: return null
        val occurredAt = occurredAt(month, day, hour, minute, pageAt, zone) ?: return null
        val isCredit = m.groups["dir"]?.value == "收入"
        // 方向由页面「支出/收入」直接给出，不再靠标题关键词推测：
        // 转账/红包的收付方向在标题上无差别（「转账-转给X」与「转账-来自X」才是差别），
        // 而页面已经明确写了「支出」或「收入」，比猜关键词可靠得多。
        val kind = kindOf(merchant, isCredit)
        val status = m.groups["status"]?.value.orEmpty().trim()
        val refunded = !isCredit && isRefundStatus(status, kind)
        return WeChatBillRow(merchant, kind, cents, occurredAt, refunded)
    }

    /**
     * 标题 + 方向 → 支付类型。
     *
     * 与 [WeChatBillParser.kindOf] 的区别：这里方向来自页面明示，**只让标题决定「是不是转账/红包」**，
     * 不再用标题关键词反推收付方向。
     */
    fun kindOf(title: String, isCredit: Boolean): PaymentKind {
        val normalized = WeChatTextNormalizer.toSimplified(title)
        if (REFUND.any(normalized::contains)) return PaymentKind.REFUND
        val packet = normalized.contains("红包")
        if (!packet && !normalized.contains("转账")) return if (isCredit) PaymentKind.RECEIPT_IN else PaymentKind.PAYMENT
        return when {
            isCredit && packet -> PaymentKind.RED_PACKET_IN
            isCredit -> PaymentKind.TRANSFER_IN
            packet -> PaymentKind.RED_PACKET_OUT
            else -> PaymentKind.TRANSFER_OUT
        }
    }

    /**
     * 补全年份：页面只给「月日时分」。
     *
     * 规则：以 [pageAt] 所在年为基准；若算出的时刻**晚于** pageAt（说明是去年的同一月日），
     * 则回退一年。这样跨年时点（1 月在翻去年 12 月的账单）也能算对。
     */
    fun occurredAt(month: Int, day: Int, hour: Int, minute: Int, pageAt: Long, zone: ZoneId): Long? {
        if (month !in 1..12 || day !in 1..31 || hour !in 0..23 || minute !in 0..59) return null
        val base = Instant.ofEpochMilli(pageAt).atZone(zone)
        var candidate = runCatching {
            LocalDateTime.of(base.year, month, day, hour, minute).atZone(zone).toInstant().toEpochMilli()
        }.getOrNull() ?: return null
        // 晚于「现在」一点点（含同刻）视为上一年：微信不会展示未来的流水。
        if (candidate > pageAt) {
            candidate = runCatching {
                LocalDateTime.of(base.year - 1, month, day, hour, minute).atZone(zone).toInstant().toEpochMilli()
            }.getOrNull() ?: return null
        }
        return candidate
    }

    /** 该页面是否是微信账单页：必须同时具备月度汇总或至少两条齐备流水，避免把聊天窗口误判成账单。 */
    fun looksLikeBillPage(labels: List<String>, pageAt: Long, zone: ZoneId = LedgerZone.current): Boolean {
        val p = parseNodeRows(labels, pageAt, zone)
        return p.summaryExpenseCents != null || p.summaryIncomeCents != null || p.rows.size >= 2
    }

    /** 供上层判断「这次抓到的比上次新」：按 occurredAt 取最大时刻。 */
    fun newestAt(rows: List<WeChatBillRow>): Long = rows.maxOfOrNull { it.occurredAt } ?: 0L

    /** 当前月的 `YYYY-MM`，用于判断页面汇总属于哪个月。 */
    fun monthKeyOf(pageAt: Long, zone: ZoneId = LedgerZone.current): String =
        YearMonth.from(Instant.ofEpochMilli(pageAt).atZone(zone)).toString()

    private val REFUND = listOf("退款", "过期退还", "已退回", "原路退回")
}
