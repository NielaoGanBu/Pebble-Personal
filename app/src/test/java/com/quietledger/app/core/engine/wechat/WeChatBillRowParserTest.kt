package com.quietledger.app.core.engine.wechat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId

/**
 * 微信账单页「兼容入口」整行解析的回归。
 *
 * 通过虚构的交易和汇总行覆盖账单解析、重复行及全额退款。
 */
class WeChatBillRowParserTest {

    private val zone = ZoneId.of("Asia/Shanghai")

    /** 解析合成账单所用的参考时刻。 */
    private val pageAt = java.time.LocalDateTime.of(2026, 11, 29, 10, 0)
        .atZone(zone).toInstant().toEpochMilli()

    private fun line(merchant: String, time: String, dir: String, amount: String) =
        "$merchant,$time,${dir}${amount}元,按钮。点按两次并按住可长按"

    // ---------- 模拟样本：20 条 go-through ----------

    @Test
    fun testSyntheticSamplesAllParse() {
        val labels = listOf(
            line("转账-转给DemoPal", "11月25日1点55分", "支出", "0.01"),
            line("京东", "11月25日13点58分", "支出", "18.40"),
            line("示例零食店", "11月24日14点50分", "支出", "15.20"),
            line("美团", "11月24日14点5分", "支出", "21.30"),
            line("示例云杉网络服务有限公司", "11月23日23点36分", "支出", "3.60"),
            line("转账-来自示例蓝莓", "11月23日14点41分", "收入", "10.40"),
            line("转账-转给示例雨滴", "11月21日23点41分", "支出", "4.60"),
            line("青禾早餐铺", "11月21日13点1分", "支出", "11.80"),
            line("雨滴面点铺", "11月20日14点31分", "支出", "8.40"),
            line("转账-来自示例青叶", "11月20日13点22分", "收入", "13.20"),
            line("转账-来自示例雨滴", "11月19日23点48分", "收入", "13.20"),
            line("转账-来自示例蓝莓", "11月19日22点4分", "收入", "13.20"),
            line("转账-来自示例小柚", "11月19日22点54分", "收入", "13.20"),
            line("东北大学", "11月19日22点53分", "支出", "35.00"),
            line("转账-转给示例松果", "11月19日14点4分", "支出", "16.30"),
            line("扫二维码付款-给示例杏仁", "11月17日13点6分", "支出", "18.40"),
            line("星空复印社", "11月16日18点38分", "支出", "2.80"),
            line("转账-转给示例小柚", "11月16日14点39分", "支出", "13.40"),
            line("转账-转给示例蓝莓", "11月16日14点39分", "支出", "15.90"),
            line("转账-来自示例松果", "11月14日14点0分", "收入", "27.40"),
        )
        val page = WeChatBillRowParser.parse(labels, pageAt, zone)
        assertEquals("20 条虚构流水必须全部解析出来", 20, page.rows.size)
        assertTrue(page.rows.all { it.amountCents > 0L })
        assertTrue(page.rows.all { it.title.isNotBlank() })
    }

    /** 分钟不补零：`11点2分` 与 `12点1分` 都要能读，这是需要覆盖的格式差异。 */
    @Test
    fun testMinuteWithoutLeadingZero() {
        val row = WeChatBillRowParser.rowOf(line("美团", "11月24日14点5分", "支出", "21.30"), pageAt, zone)
        assertNotNull("分钟为个位数时必须能解析", row)
        assertEquals(2130L, row!!.amountCents)
    }

    @Test
    fun testAmountsAndDirections() {
        val out = WeChatBillRowParser.rowOf(line("京东", "11月25日13点58分", "支出", "18.40"), pageAt, zone)!!
        assertEquals(1840L, out.amountCents)
        assertEquals(com.quietledger.app.core.model.TxType.EXPENSE, out.kind.type)

        val income = WeChatBillRowParser.rowOf(line("转账-来自示例蓝莓", "11月23日14点41分", "收入", "10.40"), pageAt, zone)!!
        assertEquals(1040L, income.amountCents)
        assertEquals(com.quietledger.app.core.model.TxType.INCOME, income.kind.type)
    }

    /** 方向由页面明示，不靠标题猜：同样是「转账」，支出与收入必须落到相反方向。 */
    @Test
    fun testDirectionComesFromPageNotTitle() {
        val paid = WeChatBillRowParser.kindOf("转账-转给张三", isCredit = false)
        val got = WeChatBillRowParser.kindOf("转账-来自张三", isCredit = true)
        assertEquals(com.quietledger.app.core.engine.payment.PaymentKind.TRANSFER_OUT, paid)
        assertEquals(com.quietledger.app.core.engine.payment.PaymentKind.TRANSFER_IN, got)
    }

    /** 汇总行：模拟格式 `支出￥312.45` / `收入￥154.80`。 */
    @Test
    fun testSummaryParsed() {
        val page = WeChatBillRowParser.parse(listOf("支出￥312.45", "收入￥154.80"), pageAt, zone)
        assertEquals(31245L, page.summaryExpenseCents)
        assertEquals(15480L, page.summaryIncomeCents)
        assertEquals("只有汇总、没有流水时必须解析出 0 条", 0, page.rows.size)
    }

    /** 商户名含逗号也要能切对：非贪婪 + 时间锚点定位。 */
    @Test
    fun testMerchantContainingComma() {
        val row = WeChatBillRowParser.rowOf(line("食堂,二楼窗口", "11月18日14点8分", "支出", "9.90"), pageAt, zone)
        assertNotNull(row)
        assertEquals("食堂,二楼窗口", row!!.title)
        assertEquals(990L, row.amountCents)
    }

    /** 尾部无障碍提示缺失时仍要能解析（微信不同版本可能不带）。 */
    @Test
    fun testMissingAccessibilitySuffix() {
        val row = WeChatBillRowParser.rowOf("京东,11月25日13点58分,支出18.40元", pageAt, zone)
        assertNotNull(row)
        assertEquals(1840L, row!!.amountCents)
    }

    /** 非流水行一律返回 null，绝不猜：聊天文本、商品价格、空串。 */
    @Test
    fun testNonBillLinesRejected() {
        assertNull(WeChatBillRowParser.rowOf("你好，在吗", pageAt, zone))
        assertNull(WeChatBillRowParser.rowOf("", pageAt, zone))
        assertNull(WeChatBillRowParser.rowOf("京东,11月25日13点58分,支出0元", pageAt, zone))
        assertNull(WeChatBillRowParser.rowOf("京东,13月27日11点51分,支出18.40元", pageAt, zone))
        assertNull(WeChatBillRowParser.rowOf("京东,11月32日11点51分,支出18.40元", pageAt, zone))
    }

    /** 跨年：1 月看到「12月31日」的流水，应归到上一年而不是今年未来。 */
    @Test
    fun testPreviousYearDisambiguation() {
        val jan5 = java.time.LocalDateTime.of(2027, 1, 5, 10, 0)
            .atZone(zone).toInstant().toEpochMilli()
        val at = WeChatBillRowParser.occurredAt(12, 31, 20, 0, jan5, zone)!!
        val dt = java.time.Instant.ofEpochMilli(at).atZone(zone)
        assertEquals(2026, dt.year)
        assertEquals(12, dt.monthValue)
        assertEquals(31, dt.dayOfMonth)
    }

    /** 同屏滚动会保留旧节点，重复行必须按 dedupHash 去重。 */
    @Test
    fun testDuplicatesRemoved() {
        val one = line("京东", "11月25日13点58分", "支出", "18.40")
        val page = WeChatBillRowParser.parse(listOf(one, one, one), pageAt, zone)
        assertEquals(1, page.rows.size)
    }

    /** 账单页识别：聊天窗口（无汇总、无流水）不能判成账单页。 */
    @Test
    fun testLooksLikeBillPage() {
        assertTrue(WeChatBillRowParser.looksLikeBillPage(listOf("支出￥312.45"), pageAt, zone))
        assertTrue(
            WeChatBillRowParser.looksLikeBillPage(
                listOf(
                    line("京东", "11月25日13点58分", "支出", "18.40"),
                    line("美团", "11月24日14点5分", "支出", "21.30"),
                ),
                pageAt, zone,
            ),
        )
        assertTrue("聊天内容不能当成账单页", !WeChatBillRowParser.looksLikeBillPage(listOf("你好", "在吗"), pageAt, zone))
    }

    /** 千分位金额（超过 1000 元时微信可能带逗号）。 */
    @Test
    fun testThousandsSeparator() {
        val row = WeChatBillRowParser.rowOf(line("房租", "11月1日11点3分", "支出", "1,234.56"), pageAt, zone)
        assertNotNull(row)
        assertEquals(123456L, row!!.amountCents)
    }

    // ---------- 「已全額退款」标记（重复退款回归）----------

    /**
     * 模拟格式：微信把退款状态**并进原支出那一行**，多一段 `,已全額退款`。
     *
     * 如果忽略全额退款标记，重复转账会被误计为支出，
     * 因此需要同时覆盖简体和繁体的标记。
     */
    @Test
    fun testMarkedFullyRefundedRowIsDetected() {
        val raw = "转账-转给DemoPal,11月7日20点0分,支出0.01元,已全額退款,按钮。点按两次并按住可长按"
        val row = WeChatBillRowParser.rowOf(raw, pageAt, zone)
        assertNotNull(row)
        assertTrue("带「已全額退款」标记的行必须标记为已退款", row!!.refunded)
        assertEquals(1L, row.amountCents)
        assertEquals("DemoPal 转账是社交转账", com.quietledger.app.core.engine.payment.PaymentKind.TRANSFER_OUT, row.kind)
    }

    /** 简体写法与其它变体也要认（不同微信版本用字可能不同）。 */
    @Test
    fun testRefundMarkVariants() {
        for (mark in listOf("已全額退款", "已全额退款", "已退款", "已全額退還")) {
            val raw = "转账-转给DemoPal,11月7日20点0分,支出0.01元,$mark,按钮。"
            val row = WeChatBillRowParser.rowOf(raw, pageAt, zone)
            assertNotNull("变体「$mark」应能解析", row)
            assertTrue("变体「$mark」应标记为已退款", row!!.refunded)
        }
    }

    /** 没有标记的行不能被误判成已退款，否则正常支出会被凭空抹掉。 */
    @Test
    fun testNormalRowIsNotMarkedRefunded() {
        val row = WeChatBillRowParser.rowOf(line("京东", "11月25日13点58分", "支出", "18.40"), pageAt, zone)
        assertNotNull(row)
        assertTrue("普通支出不得标记为已退款", !row!!.refunded)
    }

    /** 收入行即使带「退款」字样也不按「已退款支出」处理：钱已在手里，没有可冲销的对象。 */
    @Test
    fun testIncomeRowNeverMarkedRefunded() {
        val raw = "转账-退款,11月8日20点0分,收入0.01元,按钮。"
        val row = WeChatBillRowParser.rowOf(raw, pageAt, zone)
        assertNotNull(row)
        assertTrue("收入行不应带支出侧退款标记", !row!!.refunded)
        assertEquals(com.quietledger.app.core.model.TxType.INCOME, row.kind.type)
    }

    /** 独立的退款收入行（`转账-退款 … 收入0.01元`）必须解析成 INCOME + REFUND，走冲销而非普通入账。 */
    @Test
    fun testStandaloneRefundIncomeRow() {
        val row = WeChatBillRowParser.rowOf("转账-退款,11月8日20点0分,收入0.01元,按钮。", pageAt, zone)
        assertNotNull(row)
        assertEquals(
            "标题含「退款」必须判为 REFUND",
            com.quietledger.app.core.engine.payment.PaymentKind.REFUND, row!!.kind,
        )
    }

    /**
     * 虚构的 8 条 DemoPal 记录全部带标记：一条都不能漏。
     *
     * 注意模拟的重复行里 `11月7日17点43分,支出0.01元` **出现了两次**（页面确实重复渲染了同一行），
     * 因此 `parse` 按 `dedupHash` 去重后应得 7 条——这是正确行为，不是丢数据。
     * 断言写死 7 而不是 8，避免以后有人「修」成不去重。
     */
    @Test
    fun testAllSyntheticRefundRowsMarked() {
        val raws = listOf(
            "转账-转给DemoPal,11月7日20点0分,支出0.01元,已全額退款,按钮。点按两次并按住可长按",
            "转账-转给DemoPal,11月7日17点43分,支出0.01元,已全額退款,按钮。点按两次并按住可长按",
            "转账-转给DemoPal,11月7日17点43分,支出0.01元,已全額退款,按钮。点按两次并按住可长按",
            "转账-转给DemoPal,11月7日17点37分,支出0.01元,已全額退款,按钮。点按两次并按住可长按",
            "转账-转给DemoPal,11月7日17点30分,支出0.04元,已全額退款,按钮。点按两次并按住可长按",
            "转账-转给DemoPal,11月7日16点58分,支出0.03元,已全額退款,按钮。点按两次并按住可长按",
            "转账-转给DemoPal,11月7日16点20分,支出0.01元,已全額退款,按钮。点按两次并按住可长按",
            "转账-转给DemoPal,11月7日16点5分,支出0.01元,已全額退款,按钮。点按两次并按住可长按",
        )
        val page = WeChatBillRowParser.parse(raws, pageAt, zone)
        assertEquals("8 条原始数据按 dedupHash 去重后应得 7 条", 7, page.rows.size)
        assertEquals("去重后每一条都必须标记为已退款", 7, page.rows.count { it.refunded })
    }
}
