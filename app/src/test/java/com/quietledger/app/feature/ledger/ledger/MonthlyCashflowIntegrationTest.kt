package com.quietledger.app.feature.ledger.ledger

import android.app.Application
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.entity.TransactionEntity
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.TxType
import com.quietledger.app.core.ui.ComposeFrames
import com.quietledger.app.core.ui.theme.QuietLedgerTheme
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.YearMonth
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w320dp-h720dp-xxhdpi")
class MonthlyCashflowIntegrationTest {
    @get:Rule val frames = ComposeFrames()
    private val zone = ZoneId.of("Asia/Shanghai")

    @Test fun roomFlowKeepsRangeTransactionsAndLimitsCategorySharesToSelectedMonth() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java)
            .allowMainThreadQueries().addCallback(AppDatabase.SEED_CALLBACK).build()
        val current = YearMonth.now(zone)
        val vm = LedgerViewModel(db, zone)
        try {
            runBlocking {
                val account = db.accountDao().findByAccountKey("WECHAT_BALANCE")!!.id
                val target = db.accountDao().findByAccountKey("ALIPAY_BALANCE")!!.id
                var seq = 0
                suspend fun row(
                    monthsAgo: Long, type: TxType, amount: Long, effective: Long = amount,
                    refund: Long? = null, category: String = "dining",
                ): Long {
                    val time = current.minusMonths(monthsAgo).atDay(1).atStartOfDay(zone).toInstant().toEpochMilli()
                    return db.transactionDao().insert(TransactionEntity(
                        accountId = account, type = type, amountCents = amount, effectiveAmountCents = effective,
                        occurredAt = time, createdAt = time, categoryId = category, dedupHash = "chart-${++seq}",
                        reviewStatus = ReviewStatus.USER_CONFIRMED, refundOfTxId = refund,
                        targetAccountId = if (type == TxType.TRANSFER) target else null,
                    ))
                }
                val historic = row(12, TxType.EXPENSE, 6000)
                row(2, TxType.INCOME, 1000, 0, refund = historic)
                row(2, TxType.INCOME, 4000)
                row(2, TxType.EXPENSE, 2500)
                row(2, TxType.TRANSFER, 90000, 0)
                val expense = row(0, TxType.EXPENSE, 4000, 3000)
                row(0, TxType.INCOME, 1000, 0, refund = expense)
                row(0, TxType.EXPENSE, 1000, category = "uncategorized")
                row(0, TxType.TRANSFER, 70000, 0)
            }
            vm.setExpenseChartRange(MonthRange(current.minusMonths(2), current))
            vm.viewModelScope.launch { vm.state.collect() }
            val deadline = System.nanoTime() + 10_000_000_000L
            while (vm.state.value.loading && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }
            val state = vm.state.value
            assertEquals(current.toString(), state.monthKey)
            assertEquals(listOf(5000L, 0L, 0L), state.monthlyCashflow.map { it.incomeCents })
            assertEquals(listOf(2500L, 0L, 4000L), state.monthlyCashflow.map { it.expenseCents })
            assertEquals(listOf(2500L, 0L, -4000L), state.monthlyCashflow.map { it.netCents })
            assertEquals(state.sixMonthBars.map { it.netExpenseCents }, state.monthlyCashflow.map { it.expenseCents })
            assertEquals(listOf(75f, 25f), state.categoryBreakdown.map { it.percent })
            assertEquals(4000L, state.summary.netExpenseCents)
            assertEquals(0L, state.summary.netIncomeCents)
            assertTrue(state.groups.all { it.dateKey.startsWith(current.toString()) })
        } finally {
            vm.viewModelScope.cancel()
            db.close()
        }
    }

    @Test fun narrowScreenLargeFontKeepsAllMonthsSelectableAndShowsNetAndRangeTotals() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val activity = controller.get()
            val range = MonthRangeSpec.defaultSixMonths(YearMonth.of(2026, 2))
            val bars = range.months().mapIndexed { index, ym ->
                MonthlyCashflowModel(ym.toString(), ym.toString(), 300000000L, index * 100L, 300000000L - index * 100L, false)
            }
            activity.setContent {
                QuietLedgerTheme(darkTheme = true) {
                    CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale = 1.6f)) {
                        MonthlyCashflowCard(bars, bars.last().monthKey, range, false, {}, {})
                    }
                }
            }
            val root = activity.window.decorView
            val buttons = frames.nodes(root).filter {
                it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { label -> label.contains("净收入") }
            }
            assertEquals(6, buttons.size)
            assertTrue(buttons.all { it.boundsInRoot.width > 0f && it.boundsInRoot.right <= root.width })
            assertTrue(buttons.first().config.getOrNull(SemanticsActions.OnClick)?.action?.invoke() == true)
            val summary = frames.nodes(root).filter {
                it.config.getOrNull(SemanticsProperties.Text).orEmpty().any { text ->
                    text.text.startsWith("2025-09 ") || text.text.startsWith("区间合计") || text.text.startsWith("净收入 ¥")
                }
            }
            assertEquals(3, summary.size)
            assertTrue(summary.all { it.boundsInRoot.height > 0f && it.boundsInRoot.right <= root.width })
        } finally {
            controller.pause().stop().destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }
}
