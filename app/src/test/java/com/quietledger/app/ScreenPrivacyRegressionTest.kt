package com.quietledger.app

import android.Manifest
import android.app.Activity
import android.app.Application
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.core.ui.ComposeFrames
import com.quietledger.app.core.work.EveningReviewReminderWorker
import com.quietledger.app.feature.capture.CaptureHealthNotifier
import com.quietledger.app.feature.settings.ScreenPrivacyStore
import com.quietledger.app.feature.widget.CompactWidgetProvider
import com.quietledger.app.feature.widget.HeroWidgetProvider
import com.quietledger.app.feature.widget.WidgetSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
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
class ScreenPrivacyRegressionTest {
    @get:Rule val frames = ComposeFrames()
    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private val privacy get() = ScreenPrivacyStore(app)
    private val keyguard get() = shadowOf(requireNotNull(app.getSystemService(KeyguardManager::class.java)))

    private fun widget(route: String) = Intent(app, MainActivity::class.java)
        .putExtra(MainActivity.EXTRA_WIDGET_ROUTE, route)

    private fun View.locked() = frames.nodes(this, ticks = 10).any { node ->
        node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "Pebble 已锁定" }
    }

    private fun enableCredentialLock() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(app).denyPermissions(Manifest.permission.USE_BIOMETRIC)
        keyguard.setIsKeyguardSecure(true)
        keyguard.setIsDeviceSecure(true)
        privacy.setAppLock(true)
        assertTrue(privacy.appLockEnabled)
    }

    @Test fun screenIsSecureByDefaultAndChangesWithoutRecreatingTheActivity() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val window = controller.get().window
            fun isSecure() = window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0
            assertTrue(isSecure())
            assertFalse(privacy.appLockEnabled)
            privacy.protectScreen = false
            assertFalse(isSecure())
            privacy.protectScreen = true
            assertTrue(isSecure())
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun missingCredentialDoesNotEnableLockOrSilentlyTurnOffAnExistingLock() {
        keyguard.setIsDeviceSecure(false)
        privacy.setAppLock(true)
        assertFalse(privacy.appLockEnabled)
        enableCredentialLock()
        keyguard.setIsDeviceSecure(false)
        val controller = Robolectric.buildActivity(MainActivity::class.java, widget(MainActivity.ROUTE_MANUAL)).setup()
        try {
            assertTrue(controller.get().window.decorView.locked())
            assertTrue(privacy.appLockEnabled)
            assertFalse(ShadowDialog.getLatestDialog()?.isShowing == true)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun credentialCancellationDoesNotLoopAndSuccessfulReturnDoesNotRelock() {
        enableCredentialLock()
        val controller = Robolectric.buildActivity(MainActivity::class.java, widget(MainActivity.ROUTE_MANUAL)).setup()
        try {
            val activity = controller.get()
            val root = activity.window.decorView
            val shadow = shadowOf(activity)
            assertTrue(root.locked())
            assertFalse(ShadowDialog.getLatestDialog()?.isShowing == true)
            val first = requireNotNull(shadow.nextStartedActivityForResult)
            assertEquals("android.app.action.CONFIRM_DEVICE_CREDENTIAL", first.intent.action)
            controller.pause().stop().restart().start()
            shadow.callOnActivityResult(first.requestCode, Activity.RESULT_CANCELED, null)
            controller.resume()
            assertTrue(root.locked())
            assertNull(shadow.nextStartedActivityForResult)

            val retry = frames.nodes(root).first { node ->
                node.config.contains(SemanticsActions.OnClick) &&
                    node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "解锁" }
            }
            assertTrue(retry.config[SemanticsActions.OnClick].action?.invoke() == true)
            val second = requireNotNull(shadow.nextStartedActivityForResult)
            assertNotEquals(first.requestCode, second.requestCode)
            controller.pause().stop().restart().start()
            shadow.callOnActivityResult(second.requestCode, Activity.RESULT_OK, null)
            controller.resume()
            assertFalse(root.locked())
            assertNull(shadow.nextStartedActivityForResult)
            frames.advance(root, ticks = 20)
            assertTrue(ShadowDialog.getLatestDialog()?.isShowing == true)

            controller.pause().stop().restart().start().resume()
            assertTrue(root.locked())
            assertFalse(ShadowDialog.getLatestDialog()?.isShowing == true)
            val background = requireNotNull(shadow.nextStartedActivityForResult)
            controller.newIntent(widget(MainActivity.ROUTE_INBOX))
            shadow.callOnActivityResult(background.requestCode, Activity.RESULT_OK, null)
            assertTrue(root.locked())
            val current = requireNotNull(shadow.nextStartedActivityForResult)
            shadow.callOnActivityResult(current.requestCode, Activity.RESULT_OK, null)
            assertFalse(root.locked())
            controller.newIntent(widget(MainActivity.ROUTE_HOME))
            assertTrue(root.locked())
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun bothWidgetSizesRedactAmountsOverspendProgressAndCountIndependentlyOnReuse() {
        val snapshot = WidgetSnapshot(true, 12345, 456, 83, 5, 123456, 37)
        val parent = FrameLayout(app)
        fun heroViews() = HeroWidgetProvider.buildHeroViews(app, snapshot)
        fun compactViews() = CompactWidgetProvider.buildCompactViews(app, snapshot)
        val hero = heroViews().apply(app, parent)
        val compact = compactViews().apply(app, parent)
        fun View.text(id: Int) = findViewById<TextView>(id).text.toString()
        fun verify(amounts: Boolean, count: Boolean) {
            heroViews().reapply(app, hero)
            compactViews().reapply(app, compact)
            val quota = if (amounts) "¥123.45" else "••••"
            val worth = if (amounts) "净资产 ¥1,234.56" else "净资产 ••••"
            assertEquals(quota, hero.text(R.id.widget_hero_quota))
            assertEquals(quota, compact.text(R.id.widget_compact_quota))
            assertEquals(worth, hero.text(R.id.widget_hero_net_worth))
            assertEquals(worth, compact.text(R.id.widget_compact_net_worth))
            assertEquals(if (amounts) "超支 ¥4.56" else "预算已隐藏", hero.text(R.id.widget_hero_badge))
            assertEquals(if (count) "待核对 37 笔 →" else "待核对 →", hero.text(R.id.widget_hero_pending_btn))
            assertEquals(if (count) "37 待核对" else "待核对", compact.text(R.id.widget_compact_pending))
            for (bar in listOf(hero.findViewById<ProgressBar>(R.id.widget_hero_progress),
                compact.findViewById<ProgressBar>(R.id.widget_compact_progress))) {
                assertEquals(if (amounts) View.VISIBLE else View.INVISIBLE, bar.visibility)
                assertEquals(if (amounts) 83 else 0, bar.progress)
            }
        }
        verify(amounts = false, count = false)
        privacy.showWidgetCount = true
        verify(amounts = false, count = true)
        privacy.showWidgetAmounts = true
        verify(amounts = true, count = true)
        privacy.showWidgetCount = false
        verify(amounts = true, count = false)
        privacy.showWidgetAmounts = false
        verify(amounts = false, count = false)
    }

    @Test fun localRemindersAreSecretAndDoNotPublishCounts() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        EveningReviewReminderWorker.sendNotification(app)
        CaptureHealthNotifier.notifyListenerStopped(app)
        val manager = requireNotNull(app.getSystemService(NotificationManager::class.java))
        val reminders = manager.activeNotifications.map { it.notification }
            .filter { it.channelId == "evening_review_reminder" || it.channelId == "capture_health" }
        assertEquals(2, reminders.size)
        for (notification in reminders) {
            assertEquals(Notification.VISIBILITY_SECRET, notification.visibility)
            assertEquals(0, notification.number)
            for (field in listOf(Notification.EXTRA_TITLE, Notification.EXTRA_TEXT, Notification.EXTRA_BIG_TEXT)) {
                val value = notification.extras.getCharSequence(field)?.toString().orEmpty()
                assertFalse(value.any(Char::isDigit))
                assertFalse("笔" in value)
            }
        }
        val open = reminders.single { it.channelId == "evening_review_reminder" }.contentIntent
        assertEquals(MainActivity.ROUTE_INBOX, shadowOf(open).savedIntent.getStringExtra(MainActivity.EXTRA_WIDGET_ROUTE))
    }
}
