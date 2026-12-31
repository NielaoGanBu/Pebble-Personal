package com.quietledger.app.feature.settings

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.ComponentName
import android.content.pm.PackageInfo
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.UserManager
import android.provider.Settings
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.BuildConfig
import com.quietledger.app.core.ui.ComposeFrames
import com.quietledger.app.core.ui.theme.QuietLedgerTheme
import com.quietledger.app.feature.capture.BankSms
import com.quietledger.app.feature.capture.CaptureHealthNotifier
import com.quietledger.app.feature.capture.LedgerNotificationListener
import kotlinx.coroutines.awaitCancellation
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
import org.robolectric.shadows.ShadowDialog
import rikka.shizuku.ShizukuProvider

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ShizukuGrantTest {
    @get:Rule val frames = ComposeFrames()
    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private val component get() = ComponentName(app, LedgerNotificationListener::class.java)

    @Test fun missingOrStoppedManagerStillAllowsManualSettings() = runBlocking {
        suspend fun attempt() = grantSelected(setOf(GrantItem.SMS), 34, { false }, ShizukuGrantSession(app))
        assertEquals(GrantResult.MISSING, attempt()[GrantItem.SMS])
        shadowOf(app.packageManager).installPackage(PackageInfo().apply {
            packageName = ShizukuProvider.MANAGER_APPLICATION_ID
        })
        assertEquals(GrantResult.STOPPED, attempt()[GrantItem.SMS])
        openGrantSettings(app, GrantItem.SMS)
        val details = shadowOf(app).nextStartedActivity
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, details.action)
        assertEquals("package:" + app.packageName, details.dataString)
        val post = grantSettings(app, GrantItem.POST).single()
        assertEquals(Settings.ACTION_APP_NOTIFICATION_SETTINGS, post.action)
        assertEquals(app.packageName, post.getStringExtra(Settings.EXTRA_APP_PACKAGE))
        val targets = grantSettings(app, GrantItem.LISTENER)
        assertEquals(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS, targets.first().action)
        assertEquals(component.flattenToString(),
            targets.first().getStringExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME))
        assertEquals(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS, targets.last().action)
    }

    @Test @Config(sdk = [26]) fun androidEightUsesManualListAndExactComponent() {
        assertFalse(GrantItem.LISTENER.allowedByPolicy(app))
        assertEquals(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS,
            grantSettings(app, GrantItem.LISTENER).single().action)
        Settings.Secure.putString(app.contentResolver, "enabled_notification_listeners",
            component.flattenToString() + "Other")
        assertFalse(GrantItem.LISTENER.granted(app))
        Settings.Secure.putString(app.contentResolver, "enabled_notification_listeners", component.flattenToString())
        assertTrue(GrantItem.LISTENER.granted(app))
        assertFalse(GrantItem.POST.granted(app))
    }

    @Test fun actualPermissionServiceConnectionAndNotificationSwitchAreIndependent() {
        val manager = shadowOf(requireNotNull(app.getSystemService(NotificationManager::class.java)))
        manager.setNotificationListenerAccessGranted(component, true)
        manager.setNotificationsEnabled(false)
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val snap = GrantSnapshot.read(app)
        assertTrue(GrantItem.POST in snap.granted)
        assertTrue(GrantItem.LISTENER in snap.granted)
        assertFalse(snap.notificationsEnabled)
        fun state() = CapturePermissions.pageSnapshot(app).entries.single {
            it.item == CapturePermissions.Item.NOTIFICATION
        }.state
        CaptureHealthNotifier.setListenerConnected(false)
        assertEquals(CapturePermissions.State.ENABLED_BUT_NOT_RUNNING, state())
        try {
            CaptureHealthNotifier.setListenerConnected(true)
            assertEquals(CapturePermissions.State.ENABLED, state())
            manager.setNotificationListenerAccessGranted(component, false)
            assertEquals(CapturePermissions.State.DISABLED, state())
        } finally { CaptureHealthNotifier.setListenerConnected(false) }
    }

    @Test @Config(sdk = [30]) fun androidElevenAllowsListenerOnlyOutsideWorkProfiles() {
        val users = shadowOf(requireNotNull(app.getSystemService(UserManager::class.java)))
        assertTrue(GrantItem.LISTENER.allowedByPolicy(app))
        users.setManagedProfile(true)
        assertFalse(GrantItem.LISTENER.allowedByPolicy(app))
        assertTrue(GrantItem.LISTENER in GrantSnapshot.read(app).restricted)
    }

    @Test fun userRestrictionsAndWorkProfilesExcludePrivilegedOperations() {
        val users = shadowOf(requireNotNull(app.getSystemService(UserManager::class.java)))
        users.setUserRestriction(Process.myUserHandle(), UserManager.DISALLOW_SMS, true)
        assertEquals(setOf(GrantItem.SMS), GrantSnapshot.read(app).restricted)
        users.setManagedProfile(true)
        assertFalse(GrantItem.LISTENER.allowedByPolicy(app))
        users.setUserRestriction(Process.myUserHandle(), UserManager.DISALLOW_APPS_CONTROL, true)
        assertFalse(GrantItem.POST.allowedByPolicy(app))
    }

    @Test fun explicitChoiceOnlyAndNoChangesToCaptureSwitch() {
        BankSms.setEnabled(app, false)
        shadowOf(app).denyPermissions(Manifest.permission.RECEIVE_SMS, Manifest.permission.POST_NOTIFICATIONS)
        val sent = mutableListOf<GrantItem>()
        var opened = 0
        var closed = 0
        render(object : GrantSession {
            override suspend fun connect(): GrantResult? { opened++; return null }
            override suspend fun grant(item: GrantItem): GrantResult {
                sent += item
                shadowOf(app).grantPermissions(Manifest.permission.RECEIVE_SMS)
                return GrantResult.GRANTED
            }
            override fun close() { closed++ }
        }) { root ->
            root.click("选择本次授权")
            val dialog = dialog(root)
            assertTrue(dialog.node("确认授权（0）").config.contains(SemanticsProperties.Disabled))
            assertFalse(frames.nodes(dialog).any { it.has("通知使用权\n") })
            dialog.click("接收短信\n")
            dialog.click("取消")
            frames.advance(root)
            assertEquals(0, opened)
            root.click("选择本次授权")
            val next = dialog(root)
            assertTrue(next.node("确认授权（0）").config.contains(SemanticsProperties.Disabled))
            next.click("发送通知\n")
            next.click("接收短信\n")
            next.click("发送通知\n")
            next.click("确认授权（1）")
            frames.advance(root)
            assertTrue(frames.nodes(root).any { it.has("上次操作 · 已核实授权") })
            assertEquals(listOf(GrantItem.SMS), sent)
            assertEquals(1, opened)
            assertEquals(1, closed)
            assertTrue(BankSms.status(app).granted)
            assertFalse(BankSms.status(app).receiverEnabled)
        }
    }

    @Test fun cancellingOrLeavingThePageWhileWaitingReleasesSession() {
        var closed = 0
        for (clickCancel in listOf(true, false)) {
            render(object : GrantSession {
                override suspend fun connect(): GrantResult? = awaitCancellation()
                override suspend fun grant(item: GrantItem): GrantResult = error("no selection may run")
                override fun close() { closed++ }
            }) { root ->
                root.click("选择本次授权")
                val dialog = dialog(root)
                dialog.click("接收短信\n")
                dialog.click("确认授权（1）")
                frames.advance(root)
                if (clickCancel) {
                    root.click("取消本次操作")
                    frames.advance(root)
                    assertEquals(1, closed)
                }
            }
        }
        assertEquals(2, closed)
    }

    @Test fun powerReadbackIsForThisPackageAndForegroundSystemUserOnly() {
        val power = shadowOf(requireNotNull(app.getSystemService(PowerManager::class.java)))
        val users = shadowOf(requireNotNull(app.getSystemService(UserManager::class.java)))
        users.setIsSystemUser(true)
        users.setUserForeground(true)
        power.setIgnoringBatteryOptimizations("another.app", true)
        assertEquals(false, BackgroundSnapshot.read(app).exempt)
        assertTrue(BackgroundSnapshot.canRequest(app))
        power.setIgnoringBatteryOptimizations(BuildConfig.APPLICATION_ID, true)
        assertEquals(true, BackgroundSnapshot.read(app).exempt)
        users.setUserForeground(false)
        assertFalse(BackgroundSnapshot.canRequest(app))
        users.setUserForeground(true)
        users.setIsSystemUser(false)
        assertFalse(BackgroundSnapshot.canRequest(app))
        users.setIsSystemUser(true)
        users.setManagedProfile(true)
        assertFalse(BackgroundSnapshot.canRequest(app))
        users.setManagedProfile(false)
        users.setUserRestriction(Process.myUserHandle(), UserManager.DISALLOW_APPS_CONTROL, true)
        assertFalse(BackgroundSnapshot.canRequest(app))
    }

    @Test @Config(sdk = [30]) fun oldSystemCanReadPowerStateButCannotRequestAssistance() {
        shadowOf(requireNotNull(app.getSystemService(PowerManager::class.java)))
            .setIgnoringBatteryOptimizations(BuildConfig.APPLICATION_ID, true)
        assertEquals(true, BackgroundSnapshot.read(app).exempt)
        assertFalse(BackgroundSnapshot.canRequest(app))
    }

    @Test fun batteryChangesRequireConfirmationAndNeverControlSmsOrAnExistingExemption() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val changes = mutableListOf<BatteryAction>()
        val state = mutableStateOf(BackgroundSnapshot(false, true, true))
        var opens = 0
        var closes = 0
        BankSms.setEnabled(app, false)
        val session = object : BackgroundSession {
            override suspend fun connect(): GrantResult? { opens++; return null }
            override suspend fun change(action: BatteryAction): GrantResult {
                changes += action
                state.value = state.value.copy(exempt = action.target)
                return GrantResult.GRANTED
            }
            override fun close() { closes++ }
        }
        try {
            val activity = controller.get()
            activity.setContent {
                QuietLedgerTheme(darkTheme = false) {
                    BackgroundProtectionSection(state.value, {}, { session }, { state.value })
                }
            }
            val root = activity.window.decorView
            fun hasUndo() = frames.nodes(root).any { it.has("撤销本次豁免") }
            root.click("用 Shizuku 申请豁免")
            dialog(root).click("取消")
            frames.advance(root)
            assertEquals(0, opens)
            state.value = state.value.copy(exempt = true)
            assertFalse(hasUndo())
            root.click("系统电池优化设置")
            assertEquals(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS, shadowOf(app).nextStartedActivity.action)
            state.value = state.value.copy(exempt = false)
            root.click("用 Shizuku 申请豁免")
            dialog(root).click("确认申请")
            assertTrue(hasUndo())
            root.click("撤销本次豁免")
            dialog(root).click("确认撤销")
            assertFalse(hasUndo())
            assertEquals(listOf(BatteryAction.ENABLE, BatteryAction.UNDO), changes)
            root.click("用 Shizuku 申请豁免")
            dialog(root).click("确认申请")
            assertTrue(hasUndo())
            controller.pause().resume()
            assertFalse(hasUndo())
            assertTrue(state.value.exempt == true)
            assertFalse(BankSms.status(app).receiverEnabled)
            assertEquals(3, opens)
            assertEquals(opens, closes)
        } finally {
            controller.pause().stop().destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    private fun render(session: GrantSession, verify: (View) -> Unit) {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val activity = controller.get()
            activity.setContent {
                QuietLedgerTheme(darkTheme = false) {
                    ShizukuGrantSection(GrantSnapshot(emptySet(), true), onRefresh = {}, newSession = { session })
                }
            }
            verify(activity.window.decorView)
        } finally {
            controller.pause().stop().destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    private fun dialog(root: View): View {
        frames.advance(root)
        return requireNotNull(ShadowDialog.getLatestDialog().window).decorView
    }
    private fun SemanticsNode.has(label: String) =
        config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text.startsWith(label) }
    private fun View.node(label: String) = frames.nodes(this).single {
        it.has(label) && it.config.contains(SemanticsActions.OnClick)
    }
    private fun View.click(label: String) {
        assertTrue(label, node(label).config.getOrNull(SemanticsActions.OnClick)?.action?.invoke() == true)
    }
}
