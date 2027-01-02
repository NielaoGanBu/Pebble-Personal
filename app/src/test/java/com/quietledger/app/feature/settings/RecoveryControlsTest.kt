package com.quietledger.app.feature.settings

import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.quietledger.app.core.ui.ComposeFrames
import com.quietledger.app.core.ui.theme.QuietLedgerTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w320dp-h640dp-xxhdpi")
class RecoveryControlsTest {
    @get:Rule val frames = ComposeFrames()
    @Test fun userCanIndependentlyUndoSettingsAndRepairWithoutAssumingSuccess() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        val app = activity.application
        val listener = com.quietledger.app.feature.capture.ListenerRecovery.get(app)
        val manager = shadowOf(app.getSystemService(android.app.NotificationManager::class.java))
        val task = org.robolectric.shadows.ShadowAppTask.newInstance()
        shadowOf(task).setTaskInfo(android.app.ActivityManager.RecentTaskInfo().apply { taskId = activity.taskId })
        shadowOf(activity.getSystemService(android.app.ActivityManager::class.java)).setAppTasks(listOf(task))
        shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        manager.setNotificationsEnabled(true)
        manager.setNotificationListenerAccessGranted(CapturePermissions.component(app), true)
        try {
            activity.setContent { QuietLedgerTheme { CapturePermissionsContent(onBack = {}) } }
            val root = activity.window.decorView
            val all = nodes(root)
            assertTrue(all.none { it.matches("账单读取与自动翻页") })
            all.click("手动重连")
            assertTrue(nodes(root).any { it.matches("已授权 · 未连接") })
            for (label in listOf("开机恢复", "断线自动重连", "常驻状态通知", "隐藏最近任务卡片")) {
                nodes(root).click(label)
                val opt = RecoveryOptions.read(activity)
                assertEquals(label, 1, listOf(opt.boot, opt.reconnect, opt.status, opt.hidden).count { it })
                nodes(root).click(label)
                assertEquals(label, RecoveryOptions(false, false, false, true, false), RecoveryOptions.read(activity))
            }
            listener.connected()
            assertTrue(frames.nodes(root, 110).none { it.matches("手动重连") })
            manager.setNotificationListenerAccessGranted(CapturePermissions.component(app), false)
            assertTrue(frames.nodes(root, 110).any { it.matches("未授权") })
        } finally {
            listener.disconnected()
            controller.pause().stop().destroy()
        }
    }

    private fun nodes(root: View) = frames.nodes(root)

    private fun SemanticsNode.matches(label: String) =
        config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } ||
            label in config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()

    private fun List<SemanticsNode>.click(label: String) {
        val item = first { it.matches(label) && it.config.contains(SemanticsActions.OnClick) }
        assertTrue(label, item.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke() == true)
    }
}
