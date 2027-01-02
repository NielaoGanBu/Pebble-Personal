package com.quietledger.app.feature.capture

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Intent
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.MainActivity
import com.quietledger.app.feature.settings.CapturePermissions
import java.time.Duration
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNotificationListenerService

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ListenerRecoveryTest {
    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private val recovery get() = ListenerRecovery.get(app)
    private val manager get() = shadowOf(app.getSystemService(NotificationManager::class.java))
    private val requests get() = ShadowNotificationListenerService.getRebindRequestCount()
    private fun grant(value: Boolean) = manager.setNotificationListenerAccessGranted(CapturePermissions.component(app), value)
    private fun advance(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    private fun boot() = ListenerBootReceiver().onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))
    private fun status() = manager.getNotification(CaptureStatus.ID)

    @After fun clear() {
        recovery.showStatus = false
        recovery.setBoot(false)
        recovery.reconnect = false
        CaptureHealthNotifier.setListenerConnected(false)
    }

    @Test fun defaultsDoNothingAndBootRequiresBothOptInAndLiveAccess() {
        val start = requests
        assertFalse(recovery.boot || recovery.reconnect || recovery.showStatus)
        boot()
        assertFalse(recovery.repair())
        grant(true)
        recovery.connected()
        recovery.disconnected()
        advance(30_000)
        boot()
        assertEquals(start, requests)
        assertTrue(recovery.setBoot(true))
        assertTrue(ListenerRecovery(app).boot)
        ListenerBootReceiver().onReceive(app, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
        assertEquals(start, requests)
        boot()
        assertEquals(start + 1, requests)
        assertEquals(CapturePermissions.State.ENABLED_BUT_NOT_RUNNING, CapturePermissions.state(app))
        assertTrue(recovery.repair())
        assertEquals(start + 2, requests)
        recovery.connected()
        boot()
        assertFalse(recovery.repair())
        recovery.disconnected()
        grant(false)
        boot()
        assertFalse(recovery.repair())
        assertEquals(start + 2, requests)
        assertTrue(recovery.setBoot(false))
        assertFalse(ListenerRecovery(app).boot)
        assertNull(status())
    }

    @Test fun disconnectAndDestroyCoalesceAndBackOffThenStopUntilNextConnection() {
        val start = requests
        recovery.reconnect = true
        val controller = Robolectric.buildService(LedgerNotificationListener::class.java).create()
        controller.get().connectForTest()
        controller.get().onListenerDisconnected()
        controller.destroy()
        assertFalse(CaptureHealthNotifier.listenerConnected)
        advance(1_999)
        assertEquals(start, requests)
        advance(1)
        assertEquals(start + 1, requests)
        advance(5_000)
        assertEquals(start + 2, requests)
        advance(15_000)
        assertEquals(start + 3, requests)
        recovery.disconnected()
        advance(100_000)
        assertEquals(start + 3, requests)
        recovery.connected()
        recovery.disconnected()
        advance(2_000)
        assertEquals(start + 4, requests)
        recovery.connected()
        advance(30_000)
        assertEquals(start + 4, requests)
    }

    @Test fun pendingAttemptsRespectRevocationAndTurningOff() {
        val start = requests
        grant(true)
        recovery.reconnect = true
        recovery.connected()
        recovery.disconnected()
        advance(2_000)
        grant(false)
        advance(10_000)
        grant(true)
        advance(30_000)
        assertEquals(start + 1, requests)
        recovery.connected()
        recovery.disconnected()
        recovery.reconnect = false
        advance(30_000)
        assertEquals(start + 1, requests)
    }

    @Test fun statusIsPrivateStopCancelsRecoveryWithoutChangingAccessOrSms() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS, Manifest.permission.RECEIVE_SMS)
        manager.setNotificationsEnabled(true)
        BankSms.setEnabled(app, true)
        val start = requests
        grant(true)
        recovery.reconnect = true
        assertTrue(recovery.setBoot(true))
        recovery.showStatus = true
        assertTrue(status().extras.getString(Notification.EXTRA_TEXT)!!.contains("未连接"))
        recovery.connected()
        val notification = status()
        assertTrue(notification.extras.getString(Notification.EXTRA_TEXT)!!.contains("已连接"))
        assertEquals(Notification.VISIBILITY_SECRET, notification.visibility)
        assertTrue(notification.flags and Notification.FLAG_ONGOING_EVENT != 0)
        assertEquals(0, notification.flags and Notification.FLAG_FOREGROUND_SERVICE)
        assertEquals(ComponentName(app, MainActivity::class.java), shadowOf(notification.contentIntent).savedIntent.component)
        assertEquals(notification.contentIntent, notification.actions.first().actionIntent)
        recovery.disconnected()
        val stop = shadowOf(status().actions.last().actionIntent).savedIntent
        assertEquals(ComponentName(app, StopCaptureStatusReceiver::class.java), stop.component)
        StopCaptureStatusReceiver().onReceive(app, stop)
        advance(30_000)
        assertEquals(start, requests)
        assertFalse(recovery.boot || recovery.reconnect || recovery.showStatus)
        assertTrue(CapturePermissions.listenerGranted(app))
        assertTrue(BankSms.enabled(app))
        assertNull(status())
    }

    @Test fun statusRespectsPostPermissionDismissalAndRecreation() {
        manager.setNotificationsEnabled(true)
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        recovery.showStatus = true
        assertNull(status())
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        recovery.reconnect = true
        recovery.setBoot(true)
        recovery.refresh()
        assertNotNull(status())
        app.getSystemService(NotificationManager::class.java).cancelAll()
        boot()
        assertNotNull(status())
        val dismiss = shadowOf(status().deleteIntent).savedIntent
        StopCaptureStatusReceiver().onReceive(app, dismiss)
        boot()
        assertNull(status())
        assertTrue(recovery.boot && recovery.reconnect && !recovery.showStatus)
        manager.setNotificationsEnabled(false)
        assertFalse(CaptureStatus.allowed(app))
    }
}
