package com.quietledger.app.feature.capture

import android.Manifest
import android.app.Application
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.QuietLedgerApp
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.entity.AccountEntity
import com.quietledger.app.core.engine.classify.CategoryRulesSource
import com.quietledger.app.core.model.AccountKind
import com.quietledger.app.core.model.AccountType
import com.quietledger.app.core.ui.ComposeFrames
import com.quietledger.app.core.ui.theme.QuietLedgerTheme
import com.quietledger.app.feature.settings.CapturePermissions
import com.quietledger.app.feature.settings.CapturePermissionsContent
import kotlinx.coroutines.runBlocking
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
@Config(sdk = [34], application = Application::class)
class BankSmsSafetyTest {
    @get:Rule val frames = ComposeFrames()

    @Test fun unsafeMessagesLeaveNoLedgerReviewOrCaptureData() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java)
            .allowMainThreadQueries().addCallback(AppDatabase.SEED_CALLBACK).build()
        try {
            LedgerCaptureBridge.installRules(app.assets.open(QuietLedgerApp.RULES_ASSET).bufferedReader().use { it.readText() })
            val card = db.accountDao().upsertAccount(AccountEntity(name = "工商银行1234",
                type = AccountType.BANK_CARD, kind = AccountKind.ASSET, accountKey = "sms-test",
                bankName = "工商银行", cardLast4 = "1234", balanceCents = 10_000L, isEnabled = true))
            val at = 1_797_600_000_000L
            val debit = "尾号1234快捷支付12元，商户：青竹书店"
            listOf(
                "尾号1234拟快捷支付12元，商户：青竹书店\n短信码：123456，5分钟内有效",
                "$debit\r\n短信码：123456", "$debit，余额88元，验证码123456", "$debit，短\u200b信码：123456",
                "尾号1234拟于明日扣款12元，请确保余额充足", "您的尾号1234卡消费12元未通过",
                "您尾号1234的储蓄卡转入12元未通过审核", "尾号1234单笔消费超过12元将发送短信",
                "您已向尾号1234的账户转出12元", "您尾号5678向尾号1234转出12元",
            ).forEach { BankSms.handle(db, "95588", it, at) }
            assertEquals(0, db.transactionDao().count())
            assertTrue(db.transactionDao().reviews().isEmpty())
            assertEquals(0, db.rawCaptureEventDao().count())
            assertEquals(10_000L, db.accountDao().findById(card)!!.balanceCents)

            BankSms.handle(db, "+8695588", "您1234账户消费12元\n商户：青竹书店\n交易时间：11:10", at)
            BankSms.handle(db, "95588", "您尾号1234账户转入人民币1.2万元，余额2万元", at + 1_000)
            val rows = db.transactionDao().findBetween(at, at + 2_000)
            assertEquals(listOf(1_200L, 1_200_000L), rows.map { it.amountCents }.sorted())
            assertEquals("青竹书店", rows.single { it.amountCents == 1_200L }.merchantRaw)
            assertEquals(1_208_800L, db.accountDao().findById(card)!!.balanceCents)
        } finally {
            db.close()
            CategoryRulesSource.resetForTest()
        }
    }

    @Test fun settingsGrantClearsDenialWithoutSilentlyEnablingSms() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        val app = activity.application
        val permission = Manifest.permission.RECEIVE_SMS
        val root = activity.window.decorView
        fun node(label: String) = frames.nodes(root).firstOrNull { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text.startsWith(label) }
        }
        fun click(label: String) {
            assertTrue(requireNotNull(node(label)).config[SemanticsActions.OnClick].action?.invoke() == true)
        }
        fun checked() = requireNotNull(node("银行短信记账")).config[SemanticsProperties.ToggleableState] == ToggleableState.On
        try {
            shadowOf(app).denyPermissions(permission)
            BankSms.setEnabled(app, false)
            activity.setContent { QuietLedgerTheme { CapturePermissionsContent(onBack = {}) } }
            click("银行短信记账")
            val request = requireNotNull(shadowOf(activity).lastRequestedPermission)
            assertEquals(permission, request.requestedPermissions.single())
            assertTrue(activity.activityResultRegistry.dispatchResult(request.requestCode, false))
            assertTrue(node("未获得接收短信权限") != null)
            assertFalse(checked())

            controller.pause()
            shadowOf(app).grantPermissions(permission)
            controller.resume()
            assertTrue(node("未获得接收短信权限") == null)
            assertTrue(node("已获得接收短信权限") != null)
            assertFalse(checked())
            assertFalse(BankSms.enabled(app))
            click("银行短信记账")
            assertTrue(checked())
            assertTrue(BankSms.enabled(app))
            assertTrue(CapturePermissions.hasAnyEffective(app))
            assertTrue(CapturePermissions.warningText(app) == null)

            shadowOf(app).denyPermissions(permission)
            click("重新检测")
            assertFalse(checked())
            assertTrue(node("未获得接收短信权限") != null)
            assertFalse(BankSms.enabled(app))
        } finally {
            BankSms.setEnabled(app, false)
            controller.pause().stop().destroy()
        }
    }
}
