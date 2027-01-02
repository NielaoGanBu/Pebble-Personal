package com.quietledger.app.feature.capture

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LedgerNotificationListenerTest {
    @Test
    fun connectedOnlyBetweenSystemCallbacks() {
        val controller = Robolectric.buildService(LedgerNotificationListener::class.java).create()
        val service = controller.get()
        try {
            assertFalse(CaptureHealthNotifier.listenerConnected)
            service.onListenerConnected()
            assertTrue(CaptureHealthNotifier.listenerConnected)
            service.onListenerDisconnected()
            assertFalse(CaptureHealthNotifier.listenerConnected)
            service.onListenerConnected()
            assertTrue(CaptureHealthNotifier.listenerConnected)
        } finally {
            controller.destroy()
        }
        assertFalse(CaptureHealthNotifier.listenerConnected)
    }
}

internal fun LedgerNotificationListener.connectForTest() {
    val manager = getSystemService(android.app.NotificationManager::class.java)
    org.robolectric.Shadows.shadowOf(manager).setNotificationListenerAccessGranted(
        android.content.ComponentName(this, LedgerNotificationListener::class.java), true)
    onListenerConnected()
}
