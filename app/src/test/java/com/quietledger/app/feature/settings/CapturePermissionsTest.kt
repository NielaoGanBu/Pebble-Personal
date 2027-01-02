package com.quietledger.app.feature.settings

import android.app.ActivityManager
import android.app.Application
import android.app.NotificationManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.feature.capture.CaptureHealthNotifier
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAppTask

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CapturePermissionsTest {
    private val app get() = ApplicationProvider.getApplicationContext<Application>()

    @Test @Config(sdk = [26]) fun legacyGrantMatchesExactComponentOnly() {
        val name = CapturePermissions.component(app).flattenToString()
        fun set(value: String) {
            Settings.Secure.putString(app.contentResolver, "enabled_notification_listeners", value)
        }
        set(name + "Other")
        assertFalse(CapturePermissions.listenerGranted(app))
        set("bad: $name :other/wallet")
        assertTrue(CapturePermissions.listenerGranted(app))
        set("")
        assertFalse(CapturePermissions.listenerGranted(app))
    }

    @Test fun noPromptForManualOnlyAndNoFalseHealthyState() {
        val manager = shadowOf(app.getSystemService(NotificationManager::class.java))
        val component = CapturePermissions.component(app)
        assertNull(CapturePermissions.warningText(app, false))
        manager.setNotificationListenerAccessGranted(component, true)
        assertFalse(CapturePermissions.hasAnyEffective(app))
        assertEquals(1L, CapturePermissions.coldStartRemainingMs(20_000L, 1L))
        assertEquals(0L, CapturePermissions.coldStartRemainingMs(20_001L, 1L))
        assertNull(CapturePermissions.warningText(app, true))
        assertNotNull(CapturePermissions.warningText(app, false))
        CaptureHealthNotifier.setListenerConnected(true)
        try {
            assertTrue(CapturePermissions.hasAnyEffective(app))
            assertNull(CapturePermissions.warningText(app, false))
            manager.setNotificationListenerAccessGranted(component, false)
            assertFalse(CapturePermissions.hasAnyEffective(app))
            assertNull(CapturePermissions.warningText(app, false))
            manager.setNotificationListenerAccessGranted(component, true)
            assertEquals(CapturePermissions.State.ENABLED_BUT_NOT_RUNNING, CapturePermissions.state(app))
        } finally {
            CaptureHealthNotifier.setListenerConnected(false)
        }
    }

    @Test fun onlyTheCurrentTaskIsHiddenAndTheChoiceCanBeUndone() {
        val host = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        fun task(id: Int) = ShadowAppTask.newInstance().also {
            shadowOf(it).setTaskInfo(ActivityManager.RecentTaskInfo().apply { taskId = id })
        }
        val own = task(host.taskId)
        val other = task(host.taskId + 1)
        val manager = shadowOf(host.getSystemService(ActivityManager::class.java))
        manager.setAppTasks(listOf(other))
        assertFalse(RecentTaskVisibility.apply(host, true))
        assertFalse(RecentTaskVisibility.hidden(host))
        manager.setAppTasks(listOf(other, own))
        assertTrue(RecentTaskVisibility.apply(host, true))
        assertTrue(RecentTaskVisibility.hidden(app))
        assertTrue(shadowOf(own).isExcludedFromRecents)
        assertFalse(shadowOf(other).isExcludedFromRecents)
        assertTrue(RecentTaskVisibility.apply(host, false))
        assertFalse(shadowOf(own).isExcludedFromRecents)
        assertFalse(RecentTaskVisibility.hidden(app))
    }
}
