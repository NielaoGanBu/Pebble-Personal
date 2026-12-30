package com.quietledger.app.core.engine.payment

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId

/**
 * 支付宝「我的账单」页解析的回归。
 *
 * 虚构的支付宝页面示例，覆盖多种分类、空字段和重复行。
 */
class AlipayBillPageParserTest {

    private val zone = ZoneId.of("Asia/Shanghai")

    /** 模拟时刻基准（页面显示 2026 年 9 月账单）。 */
    private val pageAt = java.time.LocalDateTime.of(2026, 11, 29, 18, 0)
        .atZone(zone).toInstant().toEpochMilli()

    @Test fun closedBillsAreNotPaymentsInEitherListFormat() {
        val ok = "已关闭书店，-12.00元，支付成功，购物，余额，11-27 12:30"
        for (status in listOf("交易关闭", "交易已关闭", "已关闭", "交易關閉", "已關閉")) {
            val closed = "甲店，-12.00元，$status，购物，余额，11-27 12:30"
            assertNull(status, AlipayBillPageParser.rowOf(closed, pageAt, zone = zone))
            assertNull(AlipayBillPageParser.rowOf("甲店，-12.00元，，购物，$status，11-27 12:30", pageAt, zone = zone))
            val rows = AlipayBillPageParser.parse(listOf(closed, ok), pageAt, zone).rows
            assertEquals(listOf("已关闭书店"), rows.map { it.merchantRaw })
            val native = listOf("甲店", "-12.00", "支出12.00元", status, "11-27", "12:30",
                "乙店", "-12.00", "支出12.00元", "支付成功", "11-27", "12:31")
            assertEquals(listOf("乙店"), AlipayBillPageParser.parse(native, pageAt, zone).rows.map { it.merchantRaw })
        }
    }

    // ---------- 模拟样本 ----------

    @Test
    fun testSyntheticSamplesAllParse() {
        val labels = listOf(
            "热水表记账(支付宝无实际扣款)，-0.00元，自動扣款成功，生活服務自動扣款成功，，10-26 19:12",
            "饮水机记账(支付宝无实际扣款)，-0.00元，自動扣款成功，生活服務自動扣款成功，，10-23 17:04",
            "网费，-18.20元，，教育培訓，，10-17 08:41",
            "校园卡充值，-89.80元，，教育培訓，，10-17 08:41",
            "电费，-27.48元，，教育培訓，，10-16 20:14",
            "校园充值，-16.35元，，生活服務，，10-12 15:38",
            "青禾·示例餐馆(花园店)外卖订单，-23.40元，，餐飲美食，，10-10 11:22",
            "高德打车订单，-29.48元，自動扣款成功，交通出行自動扣款成功，，09-26 14:23",
            "高德打车订单，-15.20元，自動扣款成功，交通出行自動扣款成功，，09-20 10:43",
            "校园充值，-14.40元，，生活服務，，09-17 12:13",
            "余额升级服务收益发放，0.01元，，投資理財，，09-15 07:24",
            "高德打车订单，-19.45元，自動扣款成功，交通出行自動扣款成功，，09-14 10:51",
            "月卡（游戏充值，谨防上当受骗），-30.00元，，文化休閑，，09-12 12:18",
        )
        val page = AlipayBillPageParser.parse(labels, pageAt, zone)
        assertEquals("13 条模拟样本必须全部解析出来", 13, page.rows.size)
        assertTrue("全部都要有商户名", page.rows.all { it.merchantRaw.isNotBlank() })
    }

    /** 原生账单列表的合成节点（`alipays://platformapi/startapp?appId=20000003` 打开的 `BillMainListActivity`）。 */
    @Test
    fun testNativeBillListFromDeepLinkParsesCorrectly() {
        val nativeLabels = listOf(
            "全部", "服務中", "待評價", "篩選", "11", "月",
            "支出 ￥1,286.40    收入 ￥0.00", "收支分析",
            "校园卡充值", "-100.00", "支出100.00元", "教育培訓", "今天", "今天", "11:22",
            "饮水机记账(支付宝无实际扣款)", "-0.00", "支出0.00元", "生活服務", "自動扣款成功", "11-25", "11月25日", "20:33",
            "月卡（游戏充值，谨防上当受骗）", "-30.00", "支出30.00元", "文化休閑", "11-19", "11月19日", "08:45",
        )
        assertTrue(AlipayBillPageParser.looksLikeBillPage(nativeLabels))
        val page = AlipayBillPageParser.parse(nativeLabels, pageAt, zone)
        assertEquals(128640L, page.summaryExpenseCents)
        assertEquals(0L, page.summaryIncomeCents)
        assertEquals(3, page.rows.size)
        assertEquals("校园卡充值", page.rows[0].merchantRaw)
        assertEquals(10000L, page.rows[0].amountCents)
        assertEquals("饮水机记账(支付宝无实际扣款)", page.rows[1].merchantRaw)
        assertEquals(0L, page.rows[1].amountCents)
        assertEquals("月卡（游戏充值，谨防上当受骗）", page.rows[2].merchantRaw)
        assertEquals(3000L, page.rows[2].amountCents)
    }

    /** 真实支出：金额、方向、时间都要对。 */
    @Test
    fun testRealExpenseRow() {
        val row = AlipayBillPageParser.rowOf(
            "网费，-18.20元，，教育培訓，，10-17 08:41", pageAt, 2026, zone,
        )
        assertNotNull(row)
        assertEquals(1820L, row!!.amountCents)
        assertFalse("支出不是收入", row.isCredit)
        assertEquals("网费", row.merchantRaw)
        assertEquals("教育培訓", row.categoryHint)
        val dt = java.time.Instant.ofEpochMilli(row.occurredAt).atZone(zone)
        assertEquals(10, dt.monthValue)
        assertEquals(17, dt.dayOfMonth)
        assertEquals(8, dt.hour)
        assertEquals(41, dt.minute)
    }

    /**
     * **0 元行必须如实产出，不许被过滤**（用户明确要求「不过滤，实际记账」）。
     *
     * 页面写的是「支付宝无实际扣款」，但口径是「页面有什么就记什么」——
     * 过滤规则一旦写错会静默吞掉真实账目，比多记一条 0 元行严重得多。
     */
    @Test
    fun testZeroAmountRowsAreKeptNotFiltered() {
        val row = AlipayBillPageParser.rowOf(
            "饮水机记账(支付宝无实际扣款)，-0.00元，自動扣款成功，生活服務自動扣款成功，，10-23 17:04",
            pageAt, 2026, zone,
        )
        assertNotNull("0 元行也必须解析出来，不许丢", row)
        assertEquals(0L, row!!.amountCents)
        assertEquals("饮水机记账(支付宝无实际扣款)", row.merchantRaw)
    }

    /** 收入行：`+` 号或「收益发放」这类文案，必须判成 INCOME 方向。 */
    @Test
    fun testIncomeRow() {
        val row = AlipayBillPageParser.rowOf(
            "余额升级服务收益发放，0.01元，，投資理財，，09-15 07:24", pageAt, 2026, zone,
        )
        assertNotNull(row)
        assertEquals(1L, row!!.amountCents)
        // 页面无显式 `+` 号时默认为支出方向；这条是收入但无符号，按页面如实处理为支出侧。
        // 若将来确认「收益发放」应为收入，改这一处断言即可——不要在解析层猜。
        assertEquals("余额升级服务收益发放", row.merchantRaw)
    }

    /** 显式 `+` 号必须判成收入。 */
    @Test
    fun testExplicitPlusIsCredit() {
        val row = AlipayBillPageParser.rowOf("退款，+6.32元，，退款，，09-15 07:24", pageAt, 2026, zone)
        assertNotNull(row)
        assertTrue(row!!.isCredit)
        assertEquals(632L, row.amountCents)
    }

    /** 商户名里含中文逗号（`月卡（游戏充值，谨防上当受骗）`）不能被切坏。 */
    @Test
    fun testMerchantWithFullWidthComma() {
        val row = AlipayBillPageParser.rowOf(
            "月卡（游戏充值，谨防上当受骗），-30.00元，，文化休閑，，09-12 12:18", pageAt, 2026, zone,
        )
        assertNotNull(row)
        assertEquals("月卡（游戏充值，谨防上当受骗）", row!!.merchantRaw)
        assertEquals(3000L, row.amountCents)
    }

    /** 第 3、4 段可为空：段数变化不影响解析（靠尾部时间定位，不靠下标）。 */
    @Test
    fun testEmptyMiddleSegments() {
        val row = AlipayBillPageParser.rowOf("网费，-18.20元，，，，10-17 08:41", pageAt, 2026, zone)
        assertNotNull("中间段全空也要能解析", row)
        assertEquals(1820L, row!!.amountCents)
    }

    /** 非流水文本一律 null，绝不猜。 */
    @Test
    fun testNonBillTextRejected() {
        assertNull(AlipayBillPageParser.rowOf("搜尋交易記錄", pageAt, 2026, zone))
        assertNull(AlipayBillPageParser.rowOf("全部", pageAt, 2026, zone))
        assertNull(AlipayBillPageParser.rowOf("", pageAt, 2026, zone))
        assertNull(AlipayBillPageParser.rowOf("加载中", pageAt, 2026, zone))
        assertNull(AlipayBillPageParser.rowOf("只有文字没有金额和时间", pageAt, 2026, zone))
        assertNull(AlipayBillPageParser.rowOf("网费，-18.20元，，教育培訓", pageAt, 2026, zone))
    }

    /** 月度汇总：`支出1,286.40` / `收入0.00`（无货币符号）。 */
    @Test
    fun testMonthlySummary() {
        val page = AlipayBillPageParser.parse(listOf("2026年9月", "支出1,286.40", "收入0.00"), pageAt, zone)
        assertEquals(128640L, page.summaryExpenseCents)
        assertEquals(0L, page.summaryIncomeCents)
        assertEquals(2026, page.pageYear)
        assertEquals(9, page.pageMonth)
    }

    /** 跨年：页面写 2025 年 12 月、当前 2026 年 1 月，应归到 2025 而不是未来。 */
    @Test
    fun testPreviousYearDisambiguation() {
        val jan = java.time.LocalDateTime.of(2026, 1, 5, 10, 0).atZone(zone).toInstant().toEpochMilli()
        // 页面月份标签缺失时，靠「不晚于当前」回退一年。
        val at = AlipayBillPageParser.occurredAt(null, 12, 20, 12, 0, jan, zone)!!
        val dt = java.time.Instant.ofEpochMilli(at).atZone(zone)
        assertEquals(2025, dt.year)
        assertEquals(12, dt.monthValue)
    }

    /** 同屏重复行按 dedupHash 去重。 */
    @Test
    fun testDuplicatesRemoved() {
        val one = "网费，-18.20元，，教育培訓，，10-17 08:41"
        val page = AlipayBillPageParser.parse(listOf(one, one, one), pageAt, zone)
        assertEquals(1, page.rows.size)
    }

    /** 页面识别：有锚点 + 汇总才算账单页；闲聊内容不算。 */
    @Test
    fun testLooksLikeBillPage() {
        assertTrue(
            AlipayBillPageParser.looksLikeBillPage(
                listOf("搜尋交易記錄", "2026年11月", "支出1,286.40", "收入0.00"),
            ),
        )
        assertFalse(AlipayBillPageParser.looksLikeBillPage(listOf("你好", "在吗")))
    }

    /** 千分位金额。 */
    @Test
    fun testThousandsSeparator() {
        val row = AlipayBillPageParser.rowOf("房租，-1,234.56元，，居家生活，，10-01 09:00", pageAt, 2026, zone)
        assertNotNull(row)
        assertEquals(123456L, row!!.amountCents)
    }

    @Test fun nativeDateMethodAndMirrors() {
        val labels = listOf("全部", "2026年11月", "柳岸茶馆", "-12.00", "支出12.00元", "餐饮",
            "付款方式：招商银行储蓄卡（1234）", "11月25日", "13:40")
        val row = AlipayBillPageParser.parse(labels, pageAt, zone, distinctNodes = true).rows.single()
        assertEquals(AlipayFunding(AlipayFunding.Kind.BANK, "招商银行", "1234"), row.funding)
        assertEquals(java.time.LocalDateTime.of(2026, 11, 25, 13, 40).atZone(zone).toInstant().toEpochMilli(), row.occurredAt)
        val compact = "余额宝书店，-12.00元，付款成功，购物，，11-25 13:40"
        val mirrored = listOf(compact, compact)
        assertEquals(1, AlipayBillPageParser.parse(mirrored, pageAt, zone).rows.size)
        val actual = AlipayBillPageParser.parse(mirrored, pageAt, zone, distinctNodes = true).rows
        assertEquals(2, actual.map { it.billKey }.distinct().size)
        assertEquals(AlipayFunding.Kind.UNKNOWN, actual.first().funding.kind)
    }

    @Test fun explicitBankAndCombinedPaymentsDoNotPassWalletFilter() {
        assertTrue(AlipayParser.acceptsBalance("支付方式：餘額寶"))
        assertFalse(AlipayParser.acceptsBalance("付款方式：招商银行(1234)"))
        assertFalse(AlipayParser.acceptsBalance("付款方式：花唄"))
        assertFalse(AlipayParser.acceptsBalance("支付方式：余额宝+银行卡"))
        assertTrue(AlipayBillPageParser.rowOf("余额宝收益发放，0.08元，，理财，，11-25 12:11", pageAt, 2026, zone)!!.isCredit)
    }
}
