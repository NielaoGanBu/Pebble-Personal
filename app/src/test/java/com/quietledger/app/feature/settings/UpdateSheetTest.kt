package com.quietledger.app.feature.settings

import android.os.Looper
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateOf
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
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w320dp-h640dp-xxhdpi")
class UpdateSheetTest {
    @get:Rule val frames = ComposeFrames()

    @Test fun settingsOpensManualCheckAndAllowsOptIn() {
        var checks = 0
        var enabled = false
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val activity = controller.get()
            activity.setContent {
                QuietLedgerTheme(darkTheme = false) {
                    SettingsContent(SettingsUiState(), {}, {},
                        onCheckForUpdate = { checks++ },
                        onToggleUpdateStartupCheck = { enabled = it },
                    )
                }
            }
            val root = activity.window.decorView
            click(root, "检查更新")
            click(root, "启动时检查更新")
            assertEquals(1, checks)
            assertTrue(enabled)
        } finally {
            controller.pause().stop().destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test fun authorizationAndConfirmationRemainSeparateUserActions() {
        var authorizations = 0
        var installs = 0
        val state = mutableStateOf(UpdateUiState(status = UpdateStatus.READY_TO_INSTALL, unknownSourcesRequired = true))
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val activity = controller.get()
            activity.setContent {
                QuietLedgerTheme(darkTheme = true) {
                    UpdateSheet(state.value, {}, {}, {}, { installs++ }, { authorizations++ })
                }
            }
            frames.advance(activity.window.decorView)
            val sheet = requireNotNull(ShadowDialog.getLatestDialog().window).decorView
            click(sheet, "前往系统授权")
            assertEquals(1, authorizations)
            state.value = state.value.copy(unknownSourcesRequired = false)
            click(sheet, "安装更新")
            assertEquals(0, installs)
            frames.advance(sheet)
            val confirmation = requireNotNull(ShadowDialog.getLatestDialog().window).decorView
            click(confirmation, "确认安装")
            assertEquals(1, installs)
        } finally {
            controller.pause().stop().destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    private fun click(root: View, label: String) {
        fun SemanticsNode.matches() =
            config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } ||
                config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it.startsWith(label) }
        val node = frames.nodes(root).first { it.matches() && it.config.contains(SemanticsActions.OnClick) }
        assertTrue(label, node.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke() == true)
    }
}
