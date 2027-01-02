package com.quietledger.app.core.update

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UpdatePreferencesTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()

    @Before fun clearPreferences() {
        context.getSharedPreferences(UpdatePreferences.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test fun startupChecksAreOptInAndRateLimited() {
        val preferences = UpdatePreferences(context)
        assertFalse(preferences.shouldCheckOnLaunch(1_000L))
        preferences.startupCheckEnabled = true
        assertTrue(preferences.shouldCheckOnLaunch(1_000L))
        preferences.markStartupCheck(1_000L)
        assertFalse(preferences.shouldCheckOnLaunch(1_000L + 10_000L))
        assertTrue(preferences.shouldCheckOnLaunch(999L))
        assertTrue(preferences.shouldCheckOnLaunch(1_000L + UpdatePreferences.STARTUP_CHECK_INTERVAL_MS))
    }

    @Test fun sameReleaseIsPromptedOnlyOnce() {
        val preferences = UpdatePreferences(context)
        assertTrue(preferences.shouldPromptFor(29L))
        preferences.markPrompted(29L)
        assertFalse(preferences.shouldPromptFor(29L))
        assertFalse(preferences.shouldPromptFor(28L))
        assertTrue(preferences.shouldPromptFor(30L))
    }
}
