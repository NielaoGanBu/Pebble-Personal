package com.quietledger.app.feature.ledger.ledger

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.quietledger.app.core.model.TxType
import com.quietledger.app.core.ui.theme.QuietLedgerTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.LocalDate

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LedgerDayJumpTest {

    private fun sampleGroups(): List<DayGroupModel> = listOf(
        DayGroupModel(
            dateKey = "2026-11-28",
            dateLabel = "11月28日 周六",
            spendCents = 4_200L,
            rows = listOf(
                LedgerRowModel(1L, "午餐", "餐饮 · 招行", 2_000L, TxType.EXPENSE, "dining", false),
                LedgerRowModel(2L, "咖啡", "餐饮 · 微信", 2_200L, TxType.EXPENSE, "dining", false),
            ),
        ),
        DayGroupModel(
            dateKey = "2026-11-18",
            dateLabel = "11月18日 周三",
            spendCents = 5_000L,
            rows = listOf(
                LedgerRowModel(3L, "超市", "购物 · 招行", 5_000L, TxType.EXPENSE, "shopping", false),
            ),
        ),
        DayGroupModel(
            dateKey = "2026-11-05",
            dateLabel = "11月5日 周四",
            spendCents = 1_500L,
            rows = listOf(
                LedgerRowModel(4L, "地铁", "交通 · 校园卡", 1_500L, TxType.EXPENSE, "transport", false),
            ),
        ),
    )

    @Test
    fun resolveExactHitAndNearestFallbackAndLazyIndices() {
        val groups = sampleGroups()

        // 1. 精确命中 18 日
        val exact = LedgerDayJumpPlanner.resolve("18", "2026-11", groups)
        assertTrue(exact is DayJumpResolution.Exact)
        exact as DayJumpResolution.Exact
        assertEquals(1, exact.groupIndex)
        assertEquals(LocalDate.of(2026, 11, 18), exact.targetDate)
        assertEquals("已跳转至 11月18日", exact.message)

        // 扁平 LazyColumn 索引：head(0) -> day0_hdr(1), row1(2), row2(3) -> day1_hdr(4)
        assertEquals(4, LedgerDayJumpPlanner.lazyItemIndexForDayGroup(groups, exact.groupIndex, hasSelectionBar = false))
        assertEquals(5, LedgerDayJumpPlanner.lazyItemIndexForDayGroup(groups, exact.groupIndex, hasSelectionBar = true))

        // 2. 16 日无账单，最近已有账单日为 18 日（距离 2 天 < 到 5 日的 11 天）
        val nearest = LedgerDayJumpPlanner.resolve("16", "2026-11", groups)
        assertTrue(nearest is DayJumpResolution.Nearest)
        nearest as DayJumpResolution.Nearest
        assertEquals(1, nearest.groupIndex)
        assertEquals(LocalDate.of(2026, 11, 18), nearest.nearestDate)
        assertEquals("11月16日暂无账单，已定位至最近的 11月18日", nearest.message)

        // 3. 2 日无账单，最近已有账单日为 5 日
        val nearestEarly = LedgerDayJumpPlanner.resolve("2", "2026-11", groups)
        assertTrue(nearestEarly is DayJumpResolution.Nearest)
        assertEquals(2, (nearestEarly as DayJumpResolution.Nearest).groupIndex)
        assertEquals(6, LedgerDayJumpPlanner.lazyItemIndexForDayGroup(groups, nearestEarly.groupIndex, hasSelectionBar = false))
    }

    @Test
    fun resolveValidatesOutOfRangeDaysAndEmptyMonth() {
        val groups = sampleGroups()

        assertTrue(LedgerDayJumpPlanner.resolve("", "2026-11", groups) is DayJumpResolution.Invalid)
        assertTrue(LedgerDayJumpPlanner.resolve("0", "2026-11", groups) is DayJumpResolution.Invalid)
        assertTrue(LedgerDayJumpPlanner.resolve("32", "2026-11", groups) is DayJumpResolution.Invalid)
        assertTrue(LedgerDayJumpPlanner.resolve("abc", "2026-11", groups) is DayJumpResolution.Invalid)

        val nov31 = LedgerDayJumpPlanner.resolve("31", "2026-11", groups)
        assertTrue(nov31 is DayJumpResolution.Invalid)
        assertEquals("该月仅有 30 天", (nov31 as DayJumpResolution.Invalid).message)

        val feb29NonLeap = LedgerDayJumpPlanner.resolve("29", "2026-02", emptyList())
        assertTrue(feb29NonLeap is DayJumpResolution.Invalid)
        assertEquals("该月仅有 28 天", (feb29NonLeap as DayJumpResolution.Invalid).message)

        val empty = LedgerDayJumpPlanner.resolve("15", "2026-11", emptyList())
        assertTrue(empty is DayJumpResolution.EmptyMonth)
        assertEquals("本月暂无账单", (empty as DayJumpResolution.EmptyMonth).message)
    }

    @Test
    fun ledgerDetailsRendersSingleDayJumpControlOnlyOnFirstGroupHeader() {
        val groups = sampleGroups()
        val state = LedgerUiState(
            loading = false,
            monthKey = "2026-11",
            monthLabel = "2026年 11月",
            canGoNext = false,
            summary = MonthSummaryModel(netExpenseCents = 10_700L),
            filters = emptyList(),
            groups = groups,
            rowCount = 4,
        )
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
                    selectedSubTab = LedgerSubTab.DETAILS,
                )
            }
        }
        val descriptions = semanticsContentDescriptions(activity)
        assertEquals(1, descriptions.count { it == "按日跳转" })
    }

    private fun semanticsContentDescriptions(activity: ComponentActivity): List<String> {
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
            node.config.getOrNull(SemanticsProperties.ContentDescription)?.let { out.addAll(it) }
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
