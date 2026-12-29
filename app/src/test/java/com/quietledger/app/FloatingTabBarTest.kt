package com.quietledger.app

import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.width
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.LayoutDirection
import com.quietledger.app.core.ui.ComposeFrames
import com.quietledger.app.core.ui.theme.QuietLedgerTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h780dp-xxhdpi")
class FloatingTabBarTest {
    @get:Rule val frames = ComposeFrames()

    private fun mount(content: @Composable () -> Unit, test: (View) -> Unit) {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val activity = controller.get()
            activity.setContent(content = content)
            test(activity.window.decorView)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Composable
    private fun Navigation(visits: MutableList<AppTab>, rtl: Boolean = false) {
        var current by remember { mutableStateOf(AppTab.HOME) }
        QuietLedgerTheme(darkTheme = rtl) {
            CompositionLocalProvider(LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                    QuietLedgerTabBar(current, pendingCount = 128) {
                        current = it
                        visits.add(it)
                    }
                }
            }
        }
    }

    private fun View.tabs(): List<SemanticsNode> = frames.nodes(this)
        .filter { it.config.getOrNull(SemanticsProperties.Role) == Role.Tab }
        .sortedBy { it.boundsInWindow.left }
        .also { assertEquals(4, it.size) }

    private fun View.touch(start: Long, action: Int, at: Offset) {
        val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, at.x, at.y, 0)
        try { dispatchTouchEvent(event) } finally { event.recycle() }
    }

    @Test fun dragPreviewsWithoutSwitchingThenCommitsOnlyOnce() {
        val visits = mutableListOf<AppTab>()
        mount({ Navigation(visits) }) { root ->
            val tabs = root.tabs()
            val start = SystemClock.uptimeMillis()
            root.touch(start, MotionEvent.ACTION_DOWN, tabs[0].boundsInWindow.center)
            root.touch(start, MotionEvent.ACTION_MOVE, tabs[1].boundsInWindow.center)
            root.touch(start, MotionEvent.ACTION_MOVE, tabs[2].boundsInWindow.center)
            assertTrue(root.tabs()[0].config.getOrNull(SemanticsProperties.Selected) == true)
            assertTrue(visits.isEmpty())
            root.touch(start, MotionEvent.ACTION_UP, tabs[2].boundsInWindow.center)
            val after = root.tabs()
            assertEquals(listOf(AppTab.INBOX), visits)
            assertEquals(listOf(false, false, true, false), after.map { it.config.getOrNull(SemanticsProperties.Selected) })
            assertEquals("128 条待处理", after[2].config.getOrNull(SemanticsProperties.StateDescription))
            assertTrue(after[3].config.getOrNull(SemanticsActions.OnClick)?.action?.invoke() == true)
            assertEquals(listOf(AppTab.INBOX, AppTab.ME), visits)
        }
    }

    @Test fun cancelVerticalDragAndSwipeStartingInContentDoNotSelect() {
        val visits = mutableListOf<AppTab>()
        mount({ Navigation(visits) }) { root ->
            val tabs = root.tabs()
            val start = tabs[1].boundsInWindow.center
            val end = tabs[3].boundsInWindow.center
            val above = Offset(0f, tabs[0].boundsInWindow.height * 2)
            fun drag(from: Offset, to: Offset, up: Int = MotionEvent.ACTION_UP) {
                val time = SystemClock.uptimeMillis()
                root.touch(time, MotionEvent.ACTION_DOWN, from)
                root.touch(time, MotionEvent.ACTION_MOVE, to)
                root.touch(time, up, to)
                frames.advance(root)
            }
            drag(start, end, MotionEvent.ACTION_CANCEL)
            drag(start, start - above)
            drag(start - above, end)
            assertTrue(visits.isEmpty())
            val time = SystemClock.uptimeMillis()
            root.touch(time, MotionEvent.ACTION_DOWN, start)
            root.touch(time, MotionEvent.ACTION_UP, start)
            assertEquals(listOf(AppTab.LEDGER), visits)
        }
    }

    @Test fun darkRtlDragUsesTheMirroredSlots() {
        val visits = mutableListOf<AppTab>()
        mount({ Navigation(visits, rtl = true) }) { root ->
            val tabs = root.tabs()
            val time = SystemClock.uptimeMillis()
            root.touch(time, MotionEvent.ACTION_DOWN, tabs.last().boundsInWindow.center)
            root.touch(time, MotionEvent.ACTION_MOVE, tabs[0].boundsInWindow.center)
            root.touch(time, MotionEvent.ACTION_UP, tabs[0].boundsInWindow.center)
            assertEquals(listOf(AppTab.ME), visits)
        }
    }

    @Test fun tabStateSurvivesOtherTabsAndSecondaryScreens() {
        var tab by mutableStateOf<AppTab?>(AppTab.HOME)
        var nextId = 0
        mount({
            TabPage(PaddingValues(), tab) {
                val id = rememberSaveable { ++nextId }
                BasicText("page-$id")
            }
        }) { root ->
            fun assertPage(expected: Int) {
                assertTrue(frames.nodes(root).any { node ->
                    node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "page-$expected" }
                })
            }
            assertPage(1)
            tab = AppTab.ME
            assertPage(2)
            tab = null
            assertPage(3)
            tab = AppTab.ME
            assertPage(2)
            tab = AppTab.HOME
            assertPage(1)
        }
    }

    @Test fun swipeAcrossMainPagesAndBackWithoutWrapping() {
        var current by mutableStateOf<AppTab?>(AppTab.HOME)
        var enabled by mutableStateOf(true)
        val visits = mutableListOf<AppTab>()
        mount({
            TabPage(PaddingValues(), current, enabled, { current = it; visits.add(it) }) { page ->
                Box(Modifier.fillMaxSize()) { BasicText(page?.name ?: "secondary") }
            }
        }) { root ->
            frames.advance(root)
            fun drag(x: Float, y: Float = 0f) {
                val start = SystemClock.uptimeMillis()
                val origin = Offset(root.width * (if (x > 0) 0.15f else 0.85f), root.height * 0.5f)
                val delta = Offset(x * root.width, y * root.height)
                root.touch(start, MotionEvent.ACTION_DOWN, origin)
                for (i in 1..8) {
                    root.touch(start, MotionEvent.ACTION_MOVE, origin + delta * (i / 8f))
                    frames.advance(root, 1)
                }
                root.touch(start, MotionEvent.ACTION_UP, origin + delta)
                frames.advance(root, 45)
            }
            drag(0.7f)
            drag(-0.02f, 0.35f)
            assertTrue(visits.isEmpty())
            drag(-0.7f)
            assertEquals(AppTab.LEDGER, current)
            drag(-0.7f)
            drag(-0.7f)
            drag(-0.7f)
            assertEquals(AppTab.ME, current)
            drag(0.7f)
            assertEquals(listOf(AppTab.LEDGER, AppTab.INBOX, AppTab.ME, AppTab.INBOX), visits)
            current = AppTab.HOME
            enabled = false
            frames.advance(root)
            drag(-0.7f)
            current = null
            frames.advance(root)
            drag(-0.7f)
            assertEquals(4, visits.size)
        }
    }

    @Test fun nestedHorizontalListConsumesItsOwnDrag() {
        var selected by mutableStateOf(AppTab.HOME)
        lateinit var list: androidx.compose.foundation.ScrollState
        mount({
            TabPage(PaddingValues(), selected, onSelect = { selected = it }) {
                list = rememberScrollState()
                Box(Modifier.fillMaxSize().horizontalScroll(list)) {
                    Box(Modifier.width(1000.dp).fillMaxSize())
                }
            }
        }) { root ->
            frames.advance(root)
            val start = SystemClock.uptimeMillis()
            fun point(x: Float) = Offset(root.width * x, root.height * 0.4f)
            root.touch(start, MotionEvent.ACTION_DOWN, point(0.85f))
            repeat(7) {
                root.touch(start, MotionEvent.ACTION_MOVE, point(0.75f - 0.1f * it))
                frames.advance(root, 1)
            }
            root.touch(start, MotionEvent.ACTION_UP, point(0.15f))
            frames.advance(root, 45)
            assertTrue(list.value > 0)
            assertEquals(AppTab.HOME, selected)
        }
    }
}
