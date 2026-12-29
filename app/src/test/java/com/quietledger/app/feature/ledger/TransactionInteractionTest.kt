package com.quietledger.app.feature.ledger

import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import com.quietledger.app.core.engine.manual.ManualEntry
import com.quietledger.app.core.model.TxType
import com.quietledger.app.core.ui.ComposeFrames
import com.quietledger.app.core.ui.theme.QuietLedgerTheme
import com.quietledger.app.feature.capture.AccountRefundLedger
import com.quietledger.app.feature.inbox.InboxCardModel
import com.quietledger.app.feature.inbox.InboxContent
import com.quietledger.app.feature.inbox.InboxUiState
import com.quietledger.app.feature.ledger.common.QuietToastController
import com.quietledger.app.feature.ledger.common.ToastTone
import com.quietledger.app.feature.ledger.home.ManualEntryContent
import com.quietledger.app.feature.ledger.home.ManualLedger
import com.quietledger.app.feature.ledger.home.WalletCardModel
import com.quietledger.app.feature.ledger.ledger.LedgerContent
import com.quietledger.app.feature.ledger.ledger.LedgerUiState
import java.time.LocalDateTime
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
class TransactionInteractionTest {
    @get:Rule val frames = ComposeFrames()
    private val wallets = listOf(
        WalletCardModel(1L, "零钱", 5000L, "微信", "", false),
        WalletCardModel(2L, "储蓄卡", 6000L, "银行卡", "", false),
    )
    private val categories = listOf("dining" to "餐饮", "shopping" to "网购")

    @Test fun inboxDeleteWaitsForConfirmationAndTargetsTheChosenRefund() {
        val deleted = mutableListOf<Long>()
        val expense = InboxCardModel(7L, "午餐", "12月1日 12:00 · 零钱", 1800L, TxType.EXPENSE,
            "dining", "餐饮", false, "待分类", "通知原文")
        val refund = expense.copy(txId = 8L, title = "午餐退款", type = TxType.INCOME, amountCents = 500L,
            aaRefund = AccountRefundLedger.AaRefundPlan(8L, 7L, 3L, 1800L, 500L, 0L, 0L))
        val cards = mutableStateOf(listOf(expense, refund))
        render({
            InboxContent(InboxUiState(false, cards.value.size, cards.value), {}, { _, _ -> }, { _, _ -> },
                onDelete = { deleted.add(it) })
        }) { root ->
            root.click("删除")
            val first = dialog(root)
            assertTrue(deleted.isEmpty())
            first.click("取消")
            frames.advance(root)
            assertTrue(deleted.isEmpty())

            root.click("删除")
            dialog(root)
            cards.value = listOf(refund)
            frames.advance(root)
            assertFalse(ShadowDialog.getLatestDialog()?.isShowing == true)
            assertTrue(deleted.isEmpty())

            root.click("删除这条退款")
            val confirm = dialog(root)
            assertTrue(deleted.isEmpty())
            assertTrue(frames.nodes(confirm).any { it.hasText("+¥5.00") })
            confirm.click("确认删除")
            frames.advance(root)
            assertEquals(listOf(8L), deleted)
        }
    }

    @Test fun duplicateAndRejectionKeepTheDraftUntilAnInsertSucceeds() {
        val drafts = mutableListOf<ManualEntry.Draft>()
        lateinit var complete: (ManualLedger.Result) -> Unit
        val accounts = mutableStateOf(wallets)
        render({
            LedgerContent(LedgerUiState(loading = false, monthKey = "2026-12", monthLabel = "2026年12月"),
                {}, {}, {}, {}, {}, manualAccounts = accounts.value, manualCategories = categories,
                openManualTrigger = 1, onRecordManual = { draft, done -> drafts.add(draft); complete = done })
        }) { root ->
            val sheet = dialog(root)
            sheet.enter("金额", "18.50")
            sheet.enter("商户或说明", "书店")
            sheet.click("收入")
            sheet.click("储蓄卡")
            sheet.click("网购")
            sheet.enter("分", "03")
            val save = "记下 +¥18.50"
            sheet.click(save)
            assertTrue(frames.nodes(sheet).any { it.hasText("正在记账…") })
            assertEquals(2L, drafts.single().accountId)
            assertEquals("shopping", drafts.single().categoryId)
            assertEquals("书店", drafts.single().merchant)

            accounts.value = wallets.reversed()
            complete(ManualLedger.Result.Duplicated(9L))
            assertEquals(ToastTone.WARNING, QuietToastController.current.value?.tone)
            assertTrue(QuietToastController.current.value!!.message.contains("未重复记账"))
            sheet.click(save)
            assertEquals(drafts.first(), drafts[1])

            complete(ManualLedger.Result.Rejected(ManualEntry.Rejection.TIME_INVALID))
            assertEquals(ToastTone.ERROR, QuietToastController.current.value?.tone)
            assertTrue(QuietToastController.current.value!!.message.contains("时间不能是未来"))
            sheet.enter("分", "02")
            sheet.click(save)
            assertEquals(drafts.first().copy(occurredAt = drafts.first().occurredAt - 60_000L), drafts[2])

            complete(ManualLedger.Result.Inserted(10L))
            frames.advance(root)
            assertFalse(ShadowDialog.getLatestDialog()?.isShowing == true)
            assertEquals(ToastTone.SUCCESS, QuietToastController.current.value?.tone)
        }
    }

    @Test fun shortcutsReadTheClockAtEachTapAcrossMidnight() {
        val zone = ZoneId.of("Asia/Shanghai")
        fun at(value: String) = LocalDateTime.parse(value).atZone(zone).toInstant().toEpochMilli()
        var now = at("2026-12-31T23:58")
        val times = mutableListOf<Long>()
        render({
            ManualEntryContent(wallets, categories, {}, { times.add(it.occurredAt) }, nowMillis = { now }, zone = zone)
        }) { root ->
            root.enter("金额", "8")
            root.enter("时", "09")
            root.enter("分", "17")
            now = at("2027-01-01T00:01")
            root.click("今天")
            root.click("记下 -¥8.00")
            now = at("2027-01-01T00:05")
            root.click("现在")
            root.click("记下 -¥8.00")
            assertEquals(listOf(at("2027-01-01T09:17"), now), times)
        }
    }

    private fun render(content: @Composable () -> Unit, verify: (View) -> Unit) {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            controller.get().setContent { QuietLedgerTheme(content = content) }
            verify(controller.get().window.decorView)
        } finally {
            QuietToastController.dismiss()
            controller.pause().stop().destroy()
        }
    }

    private fun dialog(root: View): View {
        frames.advance(root)
        val dialog = requireNotNull(ShadowDialog.getLatestDialog())
        assertTrue(dialog.isShowing)
        return requireNotNull(dialog.window).decorView
    }

    private fun SemanticsNode.hasText(label: String) =
        config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label }

    private fun View.click(label: String) {
        val node = frames.nodes(this).first { it.hasText(label) && it.config.contains(SemanticsActions.OnClick) }
        assertTrue(label, node.config[SemanticsActions.OnClick].action?.invoke() == true)
    }

    private fun View.enter(label: String, value: String) {
        val node = frames.nodes(this).first {
            label in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() &&
                it.config.contains(SemanticsActions.SetText)
        }
        assertTrue(label, node.config[SemanticsActions.SetText].action?.invoke(AnnotatedString(value)) == true)
    }
}
