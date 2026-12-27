package com.quietledger.app.feature.ledger.ledger

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.quietledger.app.core.database.SeedData
import com.quietledger.app.core.engine.ledger.StatsRules
import com.quietledger.app.core.model.Account
import com.quietledger.app.core.model.AccountKind
import com.quietledger.app.core.model.AccountType
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.Transaction
import com.quietledger.app.core.model.TxType
import com.quietledger.app.core.ui.ComposeFrames
import com.quietledger.app.core.ui.theme.QuietLedgerTheme
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
class CategoryBreakdownModeTest {
    @get:Rule val frames = ComposeFrames()

    private val zone = ZoneId.of("Asia/Shanghai")

    private fun ts(y: Int, m: Int, d: Int, h: Int = 12, min: Int = 0): Long =
        LocalDate.of(y, m, d).atTime(h, min).atZone(zone).toInstant().toEpochMilli()

    @Test
    fun showsAllTenCategoriesAndSeparatesNetFromTotalWhileKeepingBudgetExcludedInNet() {
        val categories = SeedData.categories().associate { it.id to it.name }
        val accounts = listOf(Account(id = 1L, name = "微信零钱", type = AccountType.WECHAT_BALANCE, kind = AccountKind.ASSET, accountKey = "WECHAT_BALANCE"))
        val catIds = SeedData.categories().map { it.id }
        assertEquals(10, catIds.size)

        val txs = catIds.mapIndexed { idx, catId ->
            Transaction(
                id = idx + 1L,
                type = TxType.EXPENSE,
                amountCents = (idx + 1) * 1_000L,
                effectiveAmountCents = if (catId == "dining") 500L else (idx + 1) * 1_000L,
                accountId = 1L,
                merchantRaw = "商户-$catId",
                categoryId = catId,
                reviewStatus = ReviewStatus.AUTO_CONFIRMED,
                occurredAt = ts(2026, 12, 5 + idx),
                // 医疗标记「非本月预算」：全年医保不占本月预算，但属于本月支出，仍须计入净支出
                excludeFromBudget = catId == "medical",
                // 学习标记「非本月支出」：净支出排除，总支出保留
                excludeFromStats = catId == "education",
            )
        }

        val state = LedgerPresenter.present(
            accounts = accounts,
            categories = categories,
            transactions = txs,
            month = YearMonth.of(2026, 12),
            filter = LedgerFilter(),
            nowMillis = ts(2026, 12, 19),
            zone = zone,
        )

        // 净支出：去掉「非本月支出」(education)，保留「非本月预算」(medical)，且 dining 用退款后净额 500
        assertEquals(9, state.categoryBreakdown.size)
        assertEquals(StatsRules.netExpenseCents(txs), state.categoryBreakdown.sumOf { it.amountCents })
        assertTrue(state.categoryBreakdown.any { it.categoryId == "medical" && it.amountCents == 8_000L })
        assertFalse(state.categoryBreakdown.any { it.categoryId == "education" })
        assertEquals(500L, state.categoryBreakdown.first { it.categoryId == "dining" }.amountCents)

        // 总支出：10 个分类全部展示（不再截断 Top 6），含 education 与 dining 退款前原额
        assertEquals(10, state.totalCategoryBreakdown.size)
        assertEquals(StatsRules.totalExpenseCents(txs), state.totalCategoryBreakdown.sumOf { it.amountCents })
        assertTrue(state.totalCategoryBreakdown.any { it.categoryId == "education" && it.amountCents == 9_000L })
        assertEquals(1_000L, state.totalCategoryBreakdown.first { it.categoryId == "dining" }.amountCents)
        assertEquals(StatsRules.totalExpenseCents(txs), state.dailyTotalTrendPoints.sumOf { it.second })
    }

    @Test
    fun statsToggleSwitchesBetweenNetAndTotalAndHidesNonCurrentBudgetLine() {
        val categories = SeedData.categories().associate { it.id to it.name }
        val accounts = listOf(Account(id = 1L, name = "微信零钱", type = AccountType.WECHAT_BALANCE, kind = AccountKind.ASSET, accountKey = "WECHAT_BALANCE"))
        val txs = listOf(
            Transaction(
                id = 1L, type = TxType.EXPENSE, amountCents = 10_000L, effectiveAmountCents = 10_000L,
                accountId = 1L, merchantRaw = "医保年缴", categoryId = "medical",
                reviewStatus = ReviewStatus.AUTO_CONFIRMED, occurredAt = ts(2026, 12, 10),
                excludeFromBudget = true,
            ),
            Transaction(
                id = 2L, type = TxType.EXPENSE, amountCents = 25_000L, effectiveAmountCents = 25_000L,
                accountId = 1L, merchantRaw = "上月垫付", categoryId = "shopping",
                reviewStatus = ReviewStatus.AUTO_CONFIRMED, occurredAt = ts(2026, 12, 12),
                excludeFromStats = true,
            ),
        )
        val state = LedgerPresenter.present(
            accounts = accounts, categories = categories, transactions = txs,
            month = YearMonth.of(2026, 12), filter = LedgerFilter(),
            nowMillis = ts(2026, 12, 19), zone = zone,
        )

        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val activity = controller.get()
            activity.setContent {
                QuietLedgerTheme(darkTheme = false) {
                    LedgerContent(
                        state = state,
                        onPrevMonth = {}, onNextMonth = {}, onSelectFilter = {},
                        onOpenTx = {}, onOpenSettings = {},
                        selectedSubTab = LedgerSubTab.STATS,
                    )
                }
            }
            shadowOf(Looper.getMainLooper()).idle()
            activity.window.decorView.measure(
                View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(2400, View.MeasureSpec.EXACTLY),
            )
            activity.window.decorView.layout(0, 0, 1080, 2400)
            shadowOf(Looper.getMainLooper()).idle()

            val initialNodes = collectSemanticsNodes(activity)
            val initialTexts = initialNodes.flatMap { it.config.getOrNull(SemanticsProperties.Text)?.map { s -> s.text } ?: emptyList() }
            assertTrue("应显示本月分类净支出：$initialTexts", initialTexts.contains("本月分类净支出"))
            assertTrue("应显示净支出累计：$initialTexts", initialTexts.any { it.contains("净支出累计 ¥100.00") })
            assertFalse("不应再显示含非本月预算提示：$initialTexts", initialTexts.any { it.contains("含非本月预算") })

            val totalToggle = initialNodes.first { node ->
                node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == "总支出" } == true
            }
            assertTrue("总支出切换应响应点击", totalToggle.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke() == true)
            frames.advance(activity.window.decorView)

            val toggledTexts = collectSemanticsNodes(activity)
                .flatMap { it.config.getOrNull(SemanticsProperties.Text)?.map { s -> s.text } ?: emptyList() }
            assertTrue("切换后应显示本月分类总支出：$toggledTexts", toggledTexts.contains("本月分类总支出"))
            assertTrue("切换后应显示总支出累计：$toggledTexts", toggledTexts.any { it.contains("总支出累计 ¥350.00") })
        } finally {
            controller.pause().stop().destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    private fun collectSemanticsNodes(activity: ComponentActivity): List<SemanticsNode> {
        fun findCompose(v: View): View? {
            if (v.javaClass.name.contains("AndroidComposeView")) return v
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) findCompose(v.getChildAt(i))?.let { return it }
            }
            return null
        }
        val compose = findCompose(activity.window.decorView) ?: return emptyList()
        val ownerMethod = generateSequence<Class<*>>(compose.javaClass) { it.superclass }
            .flatMap { it.declaredMethods.asSequence() }
            .firstOrNull { it.name.startsWith("getSemanticsOwner") } ?: return emptyList()
        val owner = ownerMethod.invoke(compose) ?: return emptyList()
        val root = owner.javaClass.methods.firstOrNull { it.name.startsWith("getRootSemanticsNode") }
            ?.invoke(owner) as? SemanticsNode ?: return emptyList()
        val out = mutableListOf<SemanticsNode>()
        fun walk(n: SemanticsNode) { out.add(n); n.children.forEach { walk(it) } }
        walk(root)
        return out
    }
}
