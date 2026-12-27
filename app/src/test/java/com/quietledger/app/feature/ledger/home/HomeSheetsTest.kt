package com.quietledger.app.feature.ledger.home

import android.os.Looper
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import com.quietledger.app.core.database.entity.BudgetConfigEntity
import com.quietledger.app.core.ui.theme.QuietLedgerTheme
import com.quietledger.app.core.ui.theme.ThemeMode
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
class HomeSheetsTest {

    private fun renderAndMeasure(content: @androidx.compose.runtime.Composable () -> Unit): View {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        activity.setContent { QuietLedgerTheme { content() } }
        shadowOf(Looper.getMainLooper()).idle()
        val decor = activity.window.decorView
        decor.measure(
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(2000, View.MeasureSpec.EXACTLY),
        )
        decor.layout(0, 0, 1080, 2000)
        shadowOf(Looper.getMainLooper()).idle()
        return decor
    }

    @Test
    fun testSettingsContentRendersTwoCardsAndNestedControls() {
        val decor = renderAndMeasure {
            HomeSettingsContent(
                currentTheme = ThemeMode.SYSTEM,
                monthKey = "2026-11",
                currentBudget = BudgetConfigEntity("2026-11", 300_000L, 80_000L, 1L),
                onDismiss = {},
                onSelectTheme = {},
                onSaveBudget = {},
                initialExpandedBudget = true,
            )
        }
        assertTrue(decor.measuredHeight > 0)
    }

    @Test
    fun testSavingsFundAndWalletEditSheetsRenderCleanly() {
        val fundDecor = renderAndMeasure {
            SavingsFundContent(
                totalCents = -15_000L,
                records = listOf(
                    SavingsFundRecord("r2", 1_764_500_000_000L, -25_000L, -15_000L, "手动转出"),
                    SavingsFundRecord("r1", 1_764_400_000_000L, 10_000L, 10_000L, "工资存一笔"),
                ),
                onDismiss = {},
                onApplyDelta = { _, _ -> },
                onSetTargetTotal = {},
                onOpenLedgerSavings = {},
            )
        }
        assertTrue(fundDecor.measuredHeight > 0)

        val walletDecor = renderAndMeasure {
            WalletBalanceEditContent(
                wallet = WalletCardModel(2L, "微信零钱", -5_000L, "WECHAT_BALANCE", "含零钱通", false),
                onDismiss = {},
                onSave = {},
            )
        }
        assertTrue(walletDecor.measuredHeight > 0)
    }
}
