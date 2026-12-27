package com.quietledger.app.feature.ledger.ledger

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.quietledger.app.core.ui.theme.QuietLedgerTheme
import com.quietledger.app.feature.ledger.home.SavingsFundRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.LocalDateTime
import java.time.YearMonth
import java.time.ZoneOffset

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SavingsChartAndRangeTest {

    private val shanghai = java.time.ZoneId.of("Asia/Shanghai")

    @Test
    fun monthRangeSpecValidatesAutoSwapCrossYearFutureAndMaxSixMonths() {
        val maxMonth = YearMonth.of(2026, 12)

        val def = MonthRangeSpec.defaultSixMonths(maxMonth)
        assertEquals(MonthRange(YearMonth.of(2026, 7), YearMonth.of(2026, 12)), def)
        assertEquals(6, def.months().size)
        assertEquals("2026.07–2026.12", def.formatShort())

        // 单月合法
        val single = MonthRangeSpec.normalizeAndValidate(
            rawStart = YearMonth.of(2026, 10),
            rawEnd = YearMonth.of(2026, 10),
            maxAllowedMonth = maxMonth,
        )
        assertTrue(single is MonthRangeValidation.Valid)
        assertEquals(1, (single as MonthRangeValidation.Valid).months.size)

        // 跨年且起止倒序 -> 自动对换后合法（4 个月）
        val crossSwapped = MonthRangeSpec.normalizeAndValidate(
            rawStart = YearMonth.of(2026, 2),
            rawEnd = YearMonth.of(2025, 11),
            maxAllowedMonth = maxMonth,
        )
        assertTrue(crossSwapped is MonthRangeValidation.Valid)
        crossSwapped as MonthRangeValidation.Valid
        assertEquals(YearMonth.of(2025, 11), crossSwapped.range.start)
        assertEquals(YearMonth.of(2026, 2), crossSwapped.range.end)
        assertEquals(4, crossSwapped.months.size)

        // 超过 6 个月 -> TooLong
        val tooLong = MonthRangeSpec.normalizeAndValidate(
            rawStart = YearMonth.of(2026, 1),
            rawEnd = YearMonth.of(2026, 7),
            maxAllowedMonth = maxMonth,
        )
        assertTrue(tooLong is MonthRangeValidation.TooLong)
        tooLong as MonthRangeValidation.TooLong
        assertEquals(7, tooLong.monthCount)
        assertEquals("最多只能选择连续 6 个月", tooLong.error)

        // 未来月份 -> Invalid
        val future = MonthRangeSpec.normalizeAndValidate(
            rawStart = YearMonth.of(2026, 11),
            rawEnd = YearMonth.of(2027, 1),
            maxAllowedMonth = maxMonth,
        )
        assertTrue(future is MonthRangeValidation.Invalid)
    }

    @Test
    fun savingsMonthBarsAggregatesPositiveNegativeEmptyAndTimezoneBoundary() {
        val range = MonthRange(YearMonth.of(2026, 9), YearMonth.of(2026, 12))
        // 2026-11-30 23:30 UTC == 2026-12-01 07:30 Asia/Shanghai
        val utcBoundaryMillis = LocalDateTime.of(2026, 11, 30, 23, 30)
            .toInstant(ZoneOffset.UTC)
            .toEpochMilli()
        val sepMillis = LocalDateTime.of(2026, 9, 15, 10, 0).atZone(shanghai).toInstant().toEpochMilli()
        val octMillis1 = LocalDateTime.of(2026, 10, 5, 10, 0).atZone(shanghai).toInstant().toEpochMilli()
        val octMillis2 = LocalDateTime.of(2026, 10, 20, 12, 0).atZone(shanghai).toInstant().toEpochMilli()

        val records = listOf(
            SavingsFundRecord(id = "r1", occurredAt = sepMillis, deltaCents = 50_000L, balanceAfterCents = 50_000L, note = "发薪转入"),
            SavingsFundRecord(id = "r2", occurredAt = octMillis1, deltaCents = 20_000L, balanceAfterCents = 70_000L, note = "补存"),
            SavingsFundRecord(id = "r3", occurredAt = octMillis2, deltaCents = -65_000L, balanceAfterCents = 5_000L, note = "大额取出"),
            SavingsFundRecord(id = "r4", occurredAt = utcBoundaryMillis, deltaCents = 12_345L, balanceAfterCents = 17_345L, note = "跨零点存入"),
        )

        val bars = LedgerPresenter.savingsMonthBars(
            range = range,
            records = records,
            currentMonth = YearMonth.of(2026, 12),
            zone = shanghai,
        )

        assertEquals(4, bars.size)
        // 2026-09: +50_000
        assertEquals("2026-09", bars[0].monthKey)
        assertEquals("9月", bars[0].label)
        assertEquals(50_000L, bars[0].netDeltaCents)
        // 2026-10: +20_000 - 65_000 = -45_000
        assertEquals("2026-10", bars[1].monthKey)
        assertEquals(-45_000L, bars[1].netDeltaCents)
        // 2026-11: empty -> 0L (跨零点UTC边界应划归 2026-12)
        assertEquals("2026-11", bars[2].monthKey)
        assertEquals(0L, bars[2].netDeltaCents)
        // 2026-12: +12_345 & isCurrent = true
        assertEquals("2026-12", bars[3].monthKey)
        assertEquals(12_345L, bars[3].netDeltaCents)
        assertTrue(bars[3].isCurrent)
    }

    @Test
    fun expenseMonthBarsUsesCrossYearLabelsAndMomChange() {
        val range = MonthRange(YearMonth.of(2025, 11), YearMonth.of(2026, 2))
        val bars = LedgerPresenter.expenseMonthBars(
            range = range,
            netExpenseByKey = mapOf(
                "2025-11" to 100_000L,
                "2025-12" to 150_000L,
                "2026-01" to 75_000L,
                "2026-02" to 0L,
            ),
            highlightMonth = YearMonth.of(2026, 1),
        )
        assertEquals(4, bars.size)
        assertEquals("25/11月", bars[0].label)
        assertEquals("26/1月", bars[2].label)
        assertTrue(bars[2].isCurrent)
        assertEquals(50.0f, bars[1].momChangePercent ?: -999f, 0.01f)
        assertEquals(-50.0f, bars[2].momChangePercent ?: -999f, 0.01f)
    }

    @Test
    fun ledgerContentRendersSavingsTabWithoutCrash() {
        val state = sampleChartState()
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        activity.setContent {
            QuietLedgerTheme {
                LedgerContent(
                    state = state,
                    onPrevMonth = {},
                    onNextMonth = {},
                    onSelectFilter = {},
                    onOpenTx = {},
                    onOpenSettings = {},
                    selectedSubTab = LedgerSubTab.SAVINGS,
                    onSelectSubTab = {},
                )
            }
        }
        val texts = semanticsTexts(activity).joinToString(" | ")
        assertTrue("未渲染当前存款基金：$texts", texts.contains("当前存款基金"))
        assertTrue("未渲染转入/转出按钮：$texts", texts.contains("转入 / 转出"))
        assertTrue("未渲染存款流水：$texts", texts.contains("年终奖存入"))
    }

    @Test
    fun ledgerContentRendersStatsTabWithoutCrash() {
        val state = sampleChartState()
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        activity.setContent {
            QuietLedgerTheme {
                LedgerContent(
                    state = state,
                    onPrevMonth = {},
                    onNextMonth = {},
                    onSelectFilter = {},
                    onOpenTx = {},
                    onOpenSettings = {},
                    selectedSubTab = LedgerSubTab.STATS,
                    onSelectSubTab = {},
                    onSelectExpenseRange = {},
                    onResetExpenseRange = {},
                    onSelectSavingsRange = {},
                    onResetSavingsRange = {},
                )
            }
        }
        val texts = semanticsTexts(activity).joinToString(" | ")
        assertTrue("未渲染月度存款统计：$texts", texts.contains("月度存款统计"))
        assertTrue("未渲染区间胶囊：$texts", texts.contains("2026.09–2026.12"))
    }

    private fun sampleChartState(): LedgerUiState {
        val sampleRange = MonthRange(YearMonth.of(2026, 9), YearMonth.of(2026, 12))
        return LedgerUiState(
            loading = false,
            monthKey = "2026-12",
            monthLabel = "2026年 12月",
            canGoNext = false,
            summary = MonthSummaryModel(netExpenseCents = 100_000L),
            filters = emptyList(),
            groups = emptyList(),
            rowCount = 0,
            sixMonthBars = listOf(
                MonthlyExpenseBarModel("2026-09", "9月", 80_000L, null, false),
                MonthlyExpenseBarModel("2026-10", "10月", 120_000L, 50f, false),
                MonthlyExpenseBarModel("2026-11", "11月", 90_000L, -25f, false),
                MonthlyExpenseBarModel("2026-12", "12月", 100_000L, 11.1f, true),
            ),
            expenseChartRange = sampleRange,
            isDefaultExpenseChartRange = false,
            savingsBars = listOf(
                MonthlySavingsBarModel("2026-09", "9月", 50_000L, false),
                MonthlySavingsBarModel("2026-10", "10月", -30_000L, false),
                MonthlySavingsBarModel("2026-11", "11月", 0L, false),
                MonthlySavingsBarModel("2026-12", "12月", 20_000L, true),
            ),
            savingsChartRange = sampleRange,
            isDefaultSavingsChartRange = false,
            savingsBalanceCents = 140_000L,
            savingsRecords = listOf(
                SavingsFundRecord(id = "id1", occurredAt = 1_700_000_000_000L, deltaCents = 50_000L, balanceAfterCents = 140_000L, note = "年终奖存入"),
                SavingsFundRecord(id = "id2", occurredAt = 1_699_000_000_000L, deltaCents = -30_000L, balanceAfterCents = 90_000L, note = "旅行备用金"),
            ),
        )
    }

    private fun semanticsTexts(activity: ComponentActivity): List<String> {
        shadowOf(Looper.getMainLooper()).idle()
        activity.window.decorView.measure(
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(2400, View.MeasureSpec.EXACTLY),
        )
        activity.window.decorView.layout(0, 0, 1080, 2400)
        shadowOf(Looper.getMainLooper()).idle()
        val compose = composeView(activity.window.decorView) ?: return emptyList()
        val owner = callByName(compose, "getSemanticsOwner") ?: return emptyList()
        val root = callByName(owner, "getRootSemanticsNode") as? SemanticsNode ?: return emptyList()
        val out = mutableListOf<String>()
        fun walk(node: SemanticsNode) {
            node.config.getOrNull(SemanticsProperties.Text)?.forEach { out.add(it.text) }
            node.config.getOrNull(SemanticsProperties.ContentDescription)?.forEach { out.add(it) }
            node.children.forEach { walk(it) }
        }
        walk(root)
        return out
    }

    private fun callByName(target: Any, prefix: String): Any? =
        generateSequence<Class<*>>(target.javaClass) { it.superclass }
            .flatMap { it.declaredMethods.asSequence() }
            .firstOrNull { it.name.startsWith(prefix) && it.parameterCount == 0 }
            ?.also { it.isAccessible = true }
            ?.invoke(target)

    private fun composeView(view: View): View? {
        if (view.javaClass.name.startsWith("androidx.compose.ui.platform.AndroidComposeView")) return view
        if (view is ViewGroup) {
            return (0 until view.childCount).firstNotNullOfOrNull { composeView(view.getChildAt(it)) }
        }
        return null
    }
}
