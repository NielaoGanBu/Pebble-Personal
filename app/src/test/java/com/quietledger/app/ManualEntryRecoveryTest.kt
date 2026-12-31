package com.quietledger.app

import android.Manifest
import android.app.Application
import android.content.Intent
import android.os.Bundle
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.core.model.TxType
import com.quietledger.app.core.ui.ComposeFrames
import com.quietledger.app.core.ui.theme.QuietLedgerTheme
import com.quietledger.app.feature.ledger.common.QuietToastController
import com.quietledger.app.feature.ledger.home.ManualEntryEditor
import com.quietledger.app.feature.ledger.home.ManualEntryForm
import com.quietledger.app.feature.ledger.home.ManualEntrySheet
import com.quietledger.app.feature.ledger.home.ManualLedger
import com.quietledger.app.feature.ledger.home.WalletCardModel
import com.quietledger.app.feature.ledger.ledger.LedgerContent
import com.quietledger.app.feature.ledger.ledger.LedgerUiState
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
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
class ManualEntryRecoveryTest {
    @get:Rule val frames = ComposeFrames()

    @Test fun balanceHintTracksDirectionAndSelectedWalletCalibration() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            controller.get().setContent {
                QuietLedgerTheme {
                    ManualEntrySheet(
                        listOf(WalletCardModel(1L, "零钱", 0L, "微信", "", false),
                            WalletCardModel(2L, "银行卡", null, "银行", "", false)),
                        listOf("dining" to "餐饮"), {}, {},
                    )
                }
            }
            val sheet = dialog(controller.get().window.decorView)
            fun hint() = frames.nodes(sheet).flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }
                .single { "已确认" in it.text }.text
            assertTrue(hint().contains("扣减余额"))
            sheet.click("收入")
            assertTrue(hint().contains("增加余额"))
            sheet.click("银行卡")
            assertTrue(hint().contains("未校准") && hint().contains("不变"))
            sheet.click("支出")
            assertTrue(hint().contains("未校准") && hint().contains("不变"))
            sheet.click("零钱")
            assertTrue(hint().contains("扣减余额"))
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun snapshotKeepsPartialFieldsNullableAccountAndTimeShortcut() {
        val partial = ManualEntryForm.State(
            amountDraft = "12.", type = TxType.INCOME, categoryId = "shopping", merchant = "书店",
            timeDraft = ManualEntryForm.TimeDraft("2026", "12", "", "09", "0"),
        )
        for (form in listOf(partial, partial.copy(accountId = 42L))) {
            for (shortcut in listOf(null, ManualEntryForm.TimeShortcut.TODAY, ManualEntryForm.TimeShortcut.NOW)) {
                val restored = ManualEntryEditor.restore(ManualEntryEditor(form, shortcut).snapshot())
                assertEquals(form, restored.form.value)
                assertEquals(shortcut, restored.timeShortcut.value)
                assertFalse(restored.saving)
            }
        }
    }

    @Test fun widgetSwitchPreservesSeparateDraftsAndConsumedManualRouteDoesNotReopen() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        fun widget(route: String) = Intent(app, MainActivity::class.java)
            .putExtra(MainActivity.EXTRA_WIDGET_ROUTE, route)
        val controller = Robolectric.buildActivity(MainActivity::class.java, widget(MainActivity.ROUTE_HOME)).setup()
        try {
            val root = controller.get().window.decorView
            // 先从真实首页按钮打开草稿，避免在前一个窗口退场时查询底层按钮。
            root.click("记一笔")
            dialog(root).enter("商户或说明", "首页草稿")
            controller.newIntent(widget(MainActivity.ROUTE_MANUAL))
            dialog(root).enter("金额", "18.50")
            controller.newIntent(widget(MainActivity.ROUTE_HOME))
            assertEquals("首页草稿", dialog(root).field("商户或说明"))
            controller.newIntent(widget(MainActivity.ROUTE_LEDGER))
            assertEquals("18.50", dialog(root).field("金额"))
            controller.newIntent(widget(MainActivity.ROUTE_MANUAL))
            dialog(root).click("关闭")
            frames.advance(root)
            controller.recreate()
            val recreated = controller.get().window.decorView
            frames.advance(recreated)
            assertFalse(ShadowDialog.getLatestDialog()?.isShowing == true)
            controller.newIntent(widget(MainActivity.ROUTE_MANUAL))
            assertEquals("", dialog(recreated).field("金额"))
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun coldWidgetDraftSurvivesHomeEntry() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        fun widget(route: String) = Intent(app, MainActivity::class.java)
            .putExtra(MainActivity.EXTRA_WIDGET_ROUTE, route)
        val controller = Robolectric.buildActivity(MainActivity::class.java, widget(MainActivity.ROUTE_MANUAL)).setup()
        try {
            val root = controller.get().window.decorView
            dialog(root).enter("金额", "18.50")
            controller.newIntent(widget(MainActivity.ROUTE_HOME))
            // Dialog 退场后模拟宿主窗口重新获得焦点，触发首页 LazyColumn 的布局。
            frames.advance(root, 10)
            controller.windowFocusChanged(true)
            val exact = View.MeasureSpec.EXACTLY
            root.measure(View.MeasureSpec.makeMeasureSpec(root.width, exact),
                View.MeasureSpec.makeMeasureSpec(root.height - 1, exact))
            root.layout(0, 0, root.width, root.height - 1)
            root.click("记一笔")
            dialog(root).enter("商户或说明", "首页草稿")
            controller.newIntent(widget(MainActivity.ROUTE_LEDGER))
            assertEquals("18.50", dialog(root).field("金额"))
            controller.newIntent(widget(MainActivity.ROUTE_HOME))
            assertEquals("首页草稿", dialog(root).field("商户或说明"))
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun instanceStateRestoresDraftWithoutRetainingTheActivityViewModels() {
        val state = Bundle()
        val first = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            first.get().mountLedger()
            val sheet = dialog(first.get().window.decorView)
            sheet.enter("金额", "12.")
            sheet.enter("商户或说明", "午饭")
            sheet.enter("分", "")
            first.pause().saveInstanceState(state)
        } finally {
            first.stop().destroy()
        }
        val second = Robolectric.buildActivity(ComponentActivity::class.java).setup(state)
        try {
            second.get().mountLedger(open = false)
            val sheet = dialog(second.get().window.decorView)
            assertEquals("12.", sheet.field("金额"))
            assertEquals("午饭", sheet.field("商户或说明"))
            assertEquals("", sheet.field("分"))
        } finally {
            second.pause().stop().destroy()
        }
    }

    @Test fun completionAfterSwitchClearsTheDraftAndNeverResubmits() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val callbacks = mutableListOf<(ManualLedger.Result) -> Unit>()
        val tab = mutableStateOf(AppTab.LEDGER)
        try {
            controller.get().mountLedger(tab = { tab.value }, onSave = { callbacks.add(it) })
            val root = controller.get().window.decorView
            val sheet = dialog(root)
            sheet.enter("金额", "8")
            sheet.click("记下 -¥8.00")
            tab.value = AppTab.INBOX
            frames.advance(root)
            tab.value = AppTab.LEDGER
            val pending = dialog(root)
            assertTrue(frames.nodes(pending).any { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "正在记账…" }
            })
            tab.value = AppTab.INBOX
            frames.advance(root)
            callbacks.single()(ManualLedger.Result.Inserted(10L))
            tab.value = AppTab.LEDGER
            frames.advance(root)
            assertFalse(ShadowDialog.getLatestDialog()?.isShowing == true)
            assertEquals(1, callbacks.size)
        } finally {
            QuietToastController.dismiss()
            controller.pause().stop().destroy()
        }
    }

    private fun ComponentActivity.mountLedger(
        open: Boolean = true,
        tab: () -> AppTab = { AppTab.LEDGER },
        onSave: ((ManualLedger.Result) -> Unit) -> Unit = { error("Unexpected submit") },
    ) {
        val trigger = mutableStateOf(if (open) 1 else 0)
        setContent {
            QuietLedgerTheme {
                TabPage(PaddingValues(), tab()) {
                    if (tab() == AppTab.LEDGER) {
                        LedgerContent(
                            LedgerUiState(loading = false, monthKey = "2026-12", monthLabel = "2026年12月"),
                            {}, {}, {}, {}, {},
                            manualAccounts = listOf(WalletCardModel(1L, "零钱", 5000L, "微信", "", false)),
                            manualCategories = listOf("dining" to "餐饮"),
                            openManualTrigger = trigger.value, onConsumedManualTrigger = { trigger.value = 0 },
                            onRecordManual = { _, done -> onSave(done) },
                        )
                    }
                }
            }
        }
    }

    private fun dialog(root: View): View {
        frames.advance(root, ticks = 20)
        val dialog = requireNotNull(ShadowDialog.getLatestDialog())
        assertTrue(dialog.isShowing)
        return requireNotNull(dialog.window).decorView
    }

    private fun View.click(label: String) {
        val nodes = frames.nodes(this, ticks = 20)
        val node = nodes.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                (label in node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() ||
                    node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label })
        } ?: error("找不到按钮 $label，当前语义节点为 ${nodes.map { it.config }}")
        assertTrue(label, node.config[SemanticsActions.OnClick].action?.invoke() == true)
    }

    private fun View.input(label: String) = frames.nodes(this).first {
        label in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() &&
            it.config.contains(SemanticsActions.SetText)
    }

    private fun View.field(label: String) = input(label).config[SemanticsProperties.EditableText].text

    private fun View.enter(label: String, value: String) {
        assertTrue(input(label).config[SemanticsActions.SetText].action?.invoke(AnnotatedString(value)) == true)
    }
}
