package com.quietledger.app.feature.ledger.ledger

import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.IndicationNodeFactory
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import com.quietledger.app.core.model.Money
import com.quietledger.app.core.model.TxType
import com.quietledger.app.core.ui.ComposeFrames
import com.quietledger.app.core.ui.theme.QuietLedgerTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w370dp-h820dp-xxhdpi")
class LedgerNavigationTest {
    @get:Rule val frames = ComposeFrames()

    private fun mount(content: @Composable () -> Unit, test: (View) -> Unit) {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val activity = controller.get()
            activity.setContent { QuietLedgerTheme { content() } }
            test(activity.window.decorView)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    private fun List<SemanticsNode>.button(label: String) = firstOrNull { node ->
        node.config.contains(SemanticsActions.OnClick) &&
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label }
    } ?: throw AssertionError("找不到按钮 " + label)

    @Test fun allFourTabsKeepTheDetailsPositionIncludingWhileMerchantsLoad() {
        val state = LedgerUiState(loading = false, monthKey = "2026-12", monthLabel = "2026年12月",
            groups = listOf(DayGroupModel("2026-12-01", "12月1日", 1800L, listOf(
                LedgerRowModel(1L, "咖啡店", "餐饮", 1800L, TxType.EXPENSE, "dining", false),
            ))), savingsBalanceCents = 429712L)
        mount({
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale = 0.76f)) {
                LedgerContent(state, {}, {}, {}, {}, {}, onDeleteTxs = {}, onRecordManual = { _, _ -> }, onOpenSearch = {})
            }
        }) { root ->
            val start = frames.nodes(root).button("明细").boundsInRoot
            for (label in listOf("存款", "统计", "商家", "明细")) {
                val tab = frames.nodes(root).button(label)
                assertTrue(tab.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke() == true)
                val after = frames.nodes(root)
                assertEquals("切换到" + label + "时，切换栏不能移动", start, after.button("明细").boundsInRoot)
            }
        }
    }

    @Test fun rapidPeriodTapsUseOneSelectionAndNoExtraPressLayer() {
        val pressed = mutableListOf<Int>()
        var layers = 0
        val probe = object : IndicationNodeFactory {
            override fun create(interactionSource: InteractionSource): Modifier.Node {
                layers++
                return object : Modifier.Node(), DrawModifierNode {
                    override fun ContentDrawScope.draw() = drawContent()
                }
            }
            override fun equals(other: Any?) = this === other
            override fun hashCode() = System.identityHashCode(this)
        }
        val labels = ShopPeriod.entries.map { it.label }
        mount({
            var active by remember { mutableIntStateOf(0) }
            CompositionLocalProvider(LocalIndication provides probe) {
                Column { ShopTabs(labels, active, Modifier.fillMaxWidth()) { active = it; pressed.add(it) } }
            }
        }) { root ->
            val order = listOf(1, 2, 0, 4, 1)
            val positions = frames.nodes(root)
            for (index in order) {
                val point = positions.button(labels[index]).boundsInWindow.center
                val time = SystemClock.uptimeMillis()
                for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                    val event = MotionEvent.obtain(time, time, action, point.x, point.y, 0)
                    try { root.dispatchTouchEvent(event) } finally { event.recycle() }
                }
                frames.nodes(root, ticks = 1)
            }
            assertEquals(order, pressed)
            val result = frames.nodes(root)
            assertEquals(listOf(labels[1]), labels.filter {
                result.button(it).config.getOrNull(SemanticsProperties.Selected) == true
            })
            assertEquals("滑块之外不应添加独立的按压底色", 0, layers)
        }
    }

    @Test
    @Config(qualifiers = "w320dp-h640dp-xxhdpi")
    fun narrowSavingsCardKeepsLargeBalanceAndTransferActionSeparate() {
        val cents = 123456789L
        val state = LedgerUiState(loading = false, savingsBalanceCents = cents)
        mount({
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale = 1.3f)) {
                LedgerContent(state, {}, {}, {}, {}, {}, selectedSubTab = LedgerSubTab.SAVINGS)
            }
        }) { root ->
            val nodes = frames.nodes(root)
            val balance = nodes.first { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == Money.formatYuan(cents) }
            }.boundsInRoot
            val button = nodes.button("转入 / 转出").boundsInRoot
            assertTrue(balance.width > 0 && balance.right < button.left)
            assertTrue(button.width > 0 && button.right <= root.width && button.bottom <= root.height)
        }
    }
}
