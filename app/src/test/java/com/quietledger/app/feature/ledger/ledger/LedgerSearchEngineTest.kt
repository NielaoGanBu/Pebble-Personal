package com.quietledger.app.feature.ledger.ledger

import androidx.compose.ui.graphics.Color
import com.quietledger.app.core.model.AaStatus
import com.quietledger.app.core.model.ClassifyTier
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.Transaction
import com.quietledger.app.core.model.TxType
import java.time.LocalDateTime
import java.time.YearMonth
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LedgerSearchEngineTest {

    private val zone = ZoneId.of("Asia/Shanghai")
    private val nowMillis = ts(2026, 12, 20, 12, 0)

    private val categories = listOf(
        LedgerSearchCategoryOption("dining", "餐饮", 1),
        LedgerSearchCategoryOption("shopping", "网购", 2),
        LedgerSearchCategoryOption("transport", "交通", 3),
        LedgerSearchCategoryOption("medical", "医疗", 4),
        LedgerSearchCategoryOption("uncategorized", "待分类", 10),
    )

    private val accounts = listOf(
        LedgerSearchAccountOption(1L, "微信零钱", "WECHAT_BALANCE"),
        LedgerSearchAccountOption(2L, "招商银行", "BANK_CARD"),
        LedgerSearchAccountOption(3L, "支付宝", "ALIPAY_BALANCE"),
    )

    private val sampleTxs = listOf(
        tx(
            id = 1L,
            type = TxType.EXPENSE,
            amount = 3500L,
            effective = 3500L,
            accountId = 1L,
            merchant = "Starbucks Coffee",
            title = "拿铁",
            categoryId = "dining",
            occurredAt = ts(2026, 12, 18, 9, 30),
        ),
        tx(
            id = 2L,
            type = TxType.EXPENSE,
            amount = 12800L,
            effective = 8800L, // 部分退款/AA 净支出 88.00
            accountId = 2L,
            merchant = "山姆会员店",
            title = "零食饮料",
            categoryId = "shopping",
            occurredAt = ts(2026, 11, 15, 16, 0),
        ),
        tx(
            id = 3L,
            type = TxType.EXPENSE,
            amount = 600L,
            effective = 600L,
            accountId = 3L,
            merchant = "地铁出行",
            title = "",
            categoryId = "transport",
            occurredAt = ts(2026, 10, 5, 8, 10),
        ),
        tx(
            id = 4L,
            type = TxType.EXPENSE,
            amount = 20000L,
            effective = 20000L,
            accountId = 2L,
            merchant = "协和医院",
            title = "年度体检",
            categoryId = "medical",
            occurredAt = ts(2026, 8, 2, 10, 0),
        ),
        tx(
            id = 5L,
            type = TxType.INCOME,
            amount = 50000L,
            effective = 50000L,
            accountId = 2L,
            merchant = "工资发放",
            title = "12月补贴",
            categoryId = "uncategorized",
            occurredAt = ts(2026, 12, 10, 12, 0),
        ),
        tx(
            id = 6L,
            type = TxType.EXPENSE,
            amount = 9999L,
            effective = 9999L,
            accountId = 1L,
            merchant = "已忽略商户",
            title = "ignored",
            categoryId = "dining",
            status = ReviewStatus.IGNORED,
            occurredAt = ts(2026, 12, 19, 14, 0),
        ),
        tx(
            id = 7L,
            type = TxType.EXPENSE,
            amount = 4200L,
            effective = 4200L,
            accountId = 1L,
            merchant = "麦当劳",
            title = "非本月支出测试",
            categoryId = "dining",
            excludeFromStats = true,
            occurredAt = ts(2026, 12, 12, 12, 30),
        ),
        tx(
            id = 8L,
            type = TxType.TRANSFER,
            amount = 30000L,
            effective = 30000L,
            accountId = 2L,
            targetAccountId = 1L,
            merchant = "微信零钱充值",
            title = "",
            categoryId = "uncategorized",
            occurredAt = ts(2026, 12, 11, 18, 0),
        ),
    )

    @Test
    fun defaultTimeRangeIsThisMonthAndExcludesIgnored() {
        val filter = LedgerSearchFilter()
        assertEquals(SearchTimeRange.THIS_MONTH, filter.timeRange)
        assertNull(filter.customMonth)
        assertEquals("本月", filter.activeTimeLabel)

        val result = LedgerSearchEngine.search(sampleTxs, categories, accounts, filter, nowMillis, zone)
        assertTrue(result.groups.isEmpty())
        val dining = result.categorySummaries.first { it.categoryId == "dining" }
        // IGNORED 商户 #6 不计入，#1(35元计净支出) + #7(42元excludeFromStats) = 2 笔
        assertEquals(2, dining.txCount)
        assertEquals(3500L, dining.expenseCents)
    }

    @Test
    fun lastMonthFiltersExactPreviousCalendarMonth() {
        val filter = LedgerSearchFilter(timeRange = SearchTimeRange.LAST_MONTH, categoryId = "shopping")
        val result = LedgerSearchEngine.search(sampleTxs, categories, accounts, filter, nowMillis, zone)
        assertEquals(listOf(2L), result.groups.flatMap { g -> g.items.map { it.txId } })
        assertEquals(1, result.summary.count)
        assertEquals(8800L, result.summary.netExpenseCents)
        assertEquals(listOf("2026年11月"), result.groups.map { it.monthLabel })
    }

    @Test
    fun customMonthLinksSmartlyWithSliderRanges() {
        val base = LedgerSearchFilter(timeRange = SearchTimeRange.ALL)

        // 选当前月(2026-12) → 自动清除 customMonth 并回到 THIS_MONTH
        val pickedCurrent = base.resolveMonthPick(YearMonth.of(2026, 12), nowMillis, zone)
        assertNull(pickedCurrent.customMonth)
        assertEquals(SearchTimeRange.THIS_MONTH, pickedCurrent.timeRange)

        // 选上个月(2026-11) → 自动清除 customMonth 并回到 LAST_MONTH
        val pickedLast = base.resolveMonthPick(YearMonth.of(2026, 11), nowMillis, zone)
        assertNull(pickedLast.customMonth)
        assertEquals(SearchTimeRange.LAST_MONTH, pickedLast.timeRange)

        // 选未来月(2027-01) → 忽略，保持原状态
        val pickedFuture = pickedLast.resolveMonthPick(YearMonth.of(2027, 1), nowMillis, zone)
        assertEquals(pickedLast, pickedFuture)

        // 选更早月(2026-10) → 进入自定义单月筛选，可叠加单选商户类型
        val pickedOct = base.resolveMonthPick(YearMonth.of(2026, 10), nowMillis, zone)
            .copy(categoryId = "transport")
        assertEquals(YearMonth.of(2026, 10), pickedOct.customMonth)
        assertEquals("2026年10月", pickedOct.activeTimeLabel)
        assertEquals("26年10月", pickedOct.compactMonthLabel)

        val octResult = LedgerSearchEngine.search(sampleTxs, categories, accounts, pickedOct, nowMillis, zone)
        assertEquals(listOf(3L), octResult.groups.flatMap { g -> g.items.map { it.txId } })
        assertEquals(600L, octResult.summary.netExpenseCents)
    }

    @Test
    fun singleCategoryFilterWorksWithoutKeyword() {
        val filter = LedgerSearchFilter(categoryId = "dining", timeRange = SearchTimeRange.ALL)
        assertTrue(filter.isResultMode)
        val result = LedgerSearchEngine.search(sampleTxs, categories, accounts, filter, nowMillis, zone)
        assertEquals(listOf(1L, 7L), result.groups.flatMap { g -> g.items.map { it.txId } })
        assertEquals(2, result.summary.count)
        assertEquals(3500L, result.summary.netExpenseCents)
        assertEquals(0L, result.summary.netIncomeCents)
    }

    @Test
    fun keywordMatchesMerchantCategoryAccountAndAmountCaseInsensitive() {
        val byMerchant = LedgerSearchEngine.search(
            sampleTxs, categories, accounts,
            LedgerSearchFilter(query = "starbucks", timeRange = SearchTimeRange.ALL),
            nowMillis, zone,
        )
        assertEquals(listOf(1L), byMerchant.groups.flatMap { g -> g.items.map { it.txId } })

        val byCategory = LedgerSearchEngine.search(
            sampleTxs, categories, accounts,
            LedgerSearchFilter(query = "交通", timeRange = SearchTimeRange.ALL),
            nowMillis, zone,
        )
        assertEquals(listOf(3L), byCategory.groups.flatMap { g -> g.items.map { it.txId } })

        val byAmountDecimal = LedgerSearchEngine.search(
            sampleTxs, categories, accounts,
            LedgerSearchFilter(query = "88.00", timeRange = SearchTimeRange.ALL),
            nowMillis, zone,
        )
        assertEquals(listOf(2L), byAmountDecimal.groups.flatMap { g -> g.items.map { it.txId } })

        val byAmountRaw = LedgerSearchEngine.search(
            sampleTxs, categories, accounts,
            LedgerSearchFilter(query = "128", timeRange = SearchTimeRange.ALL),
            nowMillis, zone,
        )
        assertEquals(listOf(2L), byAmountRaw.groups.flatMap { g -> g.items.map { it.txId } })

        val byAccount = LedgerSearchEngine.search(
            sampleTxs, categories, accounts,
            LedgerSearchFilter(query = "支付宝", timeRange = SearchTimeRange.ALL),
            nowMillis, zone,
        )
        assertEquals(listOf(3L), byAccount.groups.flatMap { g -> g.items.map { it.txId } })
    }

    @Test
    fun allRangeAndAccountCombinationFiltersCorrectly() {
        val allBank = LedgerSearchEngine.search(
            sampleTxs, categories, accounts,
            LedgerSearchFilter(timeRange = SearchTimeRange.ALL, accountId = 2L),
            nowMillis, zone,
        )
        val ids = allBank.groups.flatMap { g -> g.items.map { it.txId } }
        assertEquals(listOf(8L, 5L, 2L, 4L), ids)
        assertEquals(4, allBank.summary.count)
        assertEquals(28800L, allBank.summary.netExpenseCents)
        assertEquals(50000L, allBank.summary.netIncomeCents)
        assertEquals(listOf("2026年12月", "2026年11月", "2026年8月"), allBank.groups.map { it.monthLabel })
    }

    @Test
    fun accountFilterMatchesTransferTargetAccount() {
        val wechatAll = LedgerSearchEngine.search(
            sampleTxs, categories, accounts,
            LedgerSearchFilter(timeRange = SearchTimeRange.THIS_MONTH, accountId = 1L),
            nowMillis, zone,
        )
        val ids = wechatAll.groups.flatMap { g -> g.items.map { it.txId } }
        assertTrue(8L in ids)
        assertFalse(6L in ids)
    }

    @Test
    fun highlightTextMarksAllCaseInsensitiveOccurrences() {
        val annotated = buildHighlightedText(
            text = "Coffee & coffee",
            query = "COFFEE",
            highlightBg = Color.Green,
            highlightFg = Color.Black,
        )
        assertEquals("Coffee & coffee", annotated.text)
        assertEquals(2, annotated.spanStyles.size)
        assertEquals(0, annotated.spanStyles[0].start)
        assertEquals(6, annotated.spanStyles[0].end)
        assertEquals(9, annotated.spanStyles[1].start)
        assertEquals(15, annotated.spanStyles[1].end)
    }

    @Test
    fun searchResultItemsMatchMainLedgerRowBadges() {
        val txs = listOf(
            tx(
                id = 101L, type = TxType.EXPENSE, amount = 10000L, effective = 5000L,
                accountId = 1L, merchant = "AA聚餐", title = "", categoryId = "dining",
                occurredAt = ts(2026, 12, 18, 19, 0),
            ).copy(aaReceivableId = 10L),
            tx(
                id = 102L, type = TxType.EXPENSE, amount = 8000L, effective = 4000L,
                accountId = 1L, merchant = "AA咖啡", title = "", categoryId = "dining",
                occurredAt = ts(2026, 12, 17, 14, 0),
            ).copy(aaReceivableId = 11L, excludeFromBudget = true, excludeFromStats = true),
            tx(
                id = 103L, type = TxType.EXPENSE, amount = 6000L, effective = 0L,
                accountId = 2L, merchant = "已退款商品", title = "", categoryId = "shopping",
                occurredAt = ts(2026, 12, 16, 10, 0),
            ),
            tx(
                id = 104L, type = TxType.INCOME, amount = 6000L, effective = 6000L,
                accountId = 2L, merchant = "退款到账", title = "", categoryId = "shopping",
                occurredAt = ts(2026, 12, 16, 12, 0),
            ).copy(refundOfTxId = 103L),
            tx(
                id = 105L, type = TxType.EXPENSE, amount = 12000L, effective = 12000L,
                accountId = 2L, merchant = "年付订阅", title = "", categoryId = "utilities",
                occurredAt = ts(2026, 12, 15, 9, 0),
            ).copy(monthlySpread = true),
        )
        val aaStatus = mapOf(10L to AaStatus.SETTLED, 11L to AaStatus.OPEN)
        val result = LedgerSearchEngine.search(
            transactions = txs,
            categories = categories + LedgerSearchCategoryOption("utilities", "水电/通讯", 5),
            accounts = accounts,
            filter = LedgerSearchFilter(query = " ", timeRange = SearchTimeRange.THIS_MONTH, accountId = 1L),
            nowMillis = nowMillis,
            zone = zone,
            aaStatusById = aaStatus,
        )
        val itemsById = result.groups.flatMap { it.items }.associateBy { it.txId }
        assertEquals("AA制 · 已结清", itemsById.getValue(101L).aaBadgeText)
        assertTrue(itemsById.getValue(101L).aaSettled)
        assertEquals("AA制 · 未结清", itemsById.getValue(102L).aaBadgeText)
        assertFalse(itemsById.getValue(102L).aaSettled)
        assertTrue(itemsById.getValue(102L).excludeFromBudget)
        assertTrue(itemsById.getValue(102L).excludeFromStats)

        val allItems = LedgerSearchEngine.search(
            transactions = txs,
            categories = categories + LedgerSearchCategoryOption("utilities", "水电/通讯", 5),
            accounts = accounts,
            filter = LedgerSearchFilter(timeRange = SearchTimeRange.THIS_MONTH, accountId = 2L),
            nowMillis = nowMillis,
            zone = zone,
            aaStatusById = aaStatus,
        ).groups.flatMap { it.items }.associateBy { it.txId }
        assertTrue(allItems.getValue(103L).fullyRefunded)
        assertTrue(allItems.getValue(105L).monthlySpread)
        // 已关联退款行 #104 在原支出 #103 同屏时须折叠隐藏，避免列表与笔数重复。
        assertTrue(104L !in allItems.keys)
    }

    @Test
    fun refundRowFoldsIntoOriginInSearchResultsAndCategorySummary() {
        val origin = tx(
            id = 201L, type = TxType.EXPENSE, amount = 56840L, effective = 0L,
            accountId = 2L, merchant = "消费", title = "", categoryId = "shopping",
            occurredAt = ts(2026, 12, 3, 9, 40),
        )
        val refund = tx(
            id = 202L, type = TxType.INCOME, amount = 56840L, effective = 0L,
            accountId = 2L, merchant = "消费", title = "", categoryId = "shopping",
            occurredAt = ts(2026, 12, 19, 15, 6),
        ).copy(refundOfTxId = 201L)
        val guide = LedgerSearchEngine.search(
            transactions = listOf(origin, refund),
            categories = categories,
            accounts = accounts,
            filter = LedgerSearchFilter(timeRange = SearchTimeRange.THIS_MONTH),
            nowMillis = nowMillis,
            zone = zone,
        )
        assertEquals(1, guide.categorySummaries.first { it.categoryId == "shopping" }.txCount)
        val filtered = LedgerSearchEngine.search(
            transactions = listOf(origin, refund),
            categories = categories,
            accounts = accounts,
            filter = LedgerSearchFilter(timeRange = SearchTimeRange.THIS_MONTH, categoryId = "shopping"),
            nowMillis = nowMillis,
            zone = zone,
        )
        assertEquals(listOf(201L), filtered.groups.flatMap { g -> g.items.map { it.txId } })
        assertEquals(1, filtered.summary.count)
        assertTrue(filtered.groups.single().items.single().fullyRefunded)
        assertEquals(0L, filtered.summary.netExpenseCents)
        assertEquals(0L, filtered.summary.netIncomeCents)
    }

    private fun ts(y: Int, m: Int, d: Int, h: Int, min: Int): Long =
        LocalDateTime.of(y, m, d, h, min).atZone(zone).toInstant().toEpochMilli()

    private fun tx(
        id: Long,
        type: TxType,
        amount: Long,
        effective: Long,
        accountId: Long,
        targetAccountId: Long? = null,
        merchant: String,
        title: String,
        categoryId: String,
        status: ReviewStatus = ReviewStatus.USER_CONFIRMED,
        excludeFromStats: Boolean = false,
        occurredAt: Long,
    ): Transaction = Transaction(
        id = id,
        type = type,
        amountCents = amount,
        effectiveAmountCents = effective,
        accountId = accountId,
        targetAccountId = targetAccountId,
        merchantRaw = merchant,
        merchantNormalized = merchant.lowercase(),
        itemTitle = title,
        categoryId = categoryId,
        classifyTier = ClassifyTier.UNCLASSIFIED,
        reviewStatus = status,
        excludeFromStats = excludeFromStats,
        dedupHash = "h_$id",
        occurredAt = occurredAt,
        createdAt = occurredAt,
    )
}
