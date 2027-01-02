package com.quietledger.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.quietledger.app.core.ui.ComposeFrames
import com.quietledger.app.core.ui.theme.QuietLedgerLightColors
import com.quietledger.app.core.ui.theme.QuietLedgerTheme
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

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

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun pagerAndDockMoveTogetherThroughReversalAndSettle() = checkPaging(rtl = false)

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun rtlPagerAndDockMoveTogetherThroughReversalAndSettle() = checkPaging(rtl = true)

    private fun checkPaging(rtl: Boolean) {
        var current by mutableStateOf(AppTab.HOME)
        lateinit var pager: PagerState
        val visits = mutableListOf<AppTab>()
        val early = mutableListOf<AppTab>()
        val select: (AppTab) -> Unit = {
            if (pager.isScrollInProgress || pager.currentPageOffsetFraction != 0f) early.add(it)
            current = it
            visits.add(it)
        }
        var compositions = 0
        mount({
            QuietLedgerTheme(darkTheme = false) {
                pager = rememberPagerState { AppTab.entries.size }
                CompositionLocalProvider(LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr) {
                    Scaffold(bottomBar = { QuietLedgerTabBar(current, 0, pager, select) }) { padding ->
                        TabPage(padding, current, onSelect = select, pager = pager) { page ->
                            if (page == AppTab.HOME) SideEffect { compositions++ }
                            Box(Modifier.fillMaxSize()) { BasicText(page!!.name) }
                        }
                    }
                }
            }
        }) { root ->
            val tabs = root.tabs().map { it.boundsInWindow }
            val left = tabs.first().left
            val slot = (tabs.last().right - left) / tabs.size
            val rowHeight = tabs.first().height.toInt()
            val bitmap = Bitmap.createBitmap(root.width, rowHeight, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap).apply { translate(0f, -tabs.first().top) }
            val blue = QuietLedgerLightColors.blue
            val highlight = blue.copy(alpha = 0.10f).compositeOver(Color.White).toArgb()
            val row = IntArray(root.width * rowHeight)
            fun logical(x: Float): Float {
                val slotIndex = (x - left) / slot - 0.5f
                return if (rtl) tabs.lastIndex - slotIndex else slotIndex
            }
            // 从实际绘制的浅蓝色胶囊读取中心点，不在生产代码里加测试状态。
            fun drawnPosition(): Float {
                root.draw(canvas)
                bitmap.getPixels(row, 0, root.width, 0, 0, root.width, rowHeight)
                val scan = rowHeight / 2 * root.width
                val line = row.copyOfRange(scan, scan + root.width)
                val start = line.indexOf(highlight)
                assertTrue("No highlight", start >= 0)
                return logical((start + line.lastIndexOf(highlight) + 1) / 2f)
            }
            fun checkFrame(): Float {
                frames.advance(root, 1)
                val page = pager.currentPage + pager.currentPageOffsetFraction
                val measured = drawnPosition()
                assertEquals("Dock position, current=$current, rtl=$rtl", page, measured, 0.01f)
                if (pager.isScrollInProgress) {
                    val x = row.indexOf(blue.toArgb()) % root.width
                    assertTrue("Missing blue icon", x >= 0)
                    assertEquals("blue icon at $page", page.roundToInt(), logical(x.toFloat()).roundToInt())
                }
                return page
            }
            fun drag(vararg xs: Float, cancel: Boolean = false, back: Boolean = false): List<Float> {
                val before = visits.toList()
                val start = SystemClock.uptimeMillis()
                fun point(x: Float) = Offset(root.width * (if (rtl != back) 1f - x else x), root.height * 0.5f)
                root.touch(start, MotionEvent.ACTION_DOWN, point(0.9f))
                val path = xs.map { x ->
                    root.touch(start, MotionEvent.ACTION_MOVE, point(x))
                    checkFrame().also { assertEquals(before, visits) }
                }
                root.touch(start, if (cancel) MotionEvent.ACTION_CANCEL else MotionEvent.ACTION_UP, point(xs.last()))
                // 每 20 ms 取样，覆盖松手后的惯性与落稳后的若干帧。
                repeat(35) { checkFrame() }
                assertTrue(!pager.isScrollInProgress)
                assertTrue("must commit only at rest, early=$early", early.isEmpty())
                return path
            }
            checkFrame()
            drag(0.8f, 0.65f, 0.55f, cancel = true)
            assertTrue(visits.isEmpty())
            val before = compositions
            val path = drag(0.8f, 0.7f, 0.6f, 0.5f, 0.3f, 0.15f, 0.6f, 0.35f, 0.15f)
            assertTrue(path[3] in 0.3f..0.45f && path[5] > 0.6f && path[6] < 0.4f)
            assertTrue(compositions - before < path.size)
            assertEquals(listOf(AppTab.LEDGER), visits)
            // 按同一手势继续送出窗口外坐标，验证跨过收件箱时不会提交中间页。
            drag(0.8f, 0.4f, 0.1f, -0.2f, -0.5f, -0.8f, -1f)
            assertEquals(listOf(AppTab.LEDGER, AppTab.ME), visits)
            drag(0.8f, 0.6f, 0.4f, 0.2f, back = true)
            assertEquals(AppTab.INBOX, current)
            // 点击底栏要保留弹性。弹簧未结束就反向拖页面，旧动画不能继续追赶。
            val tap = SystemClock.uptimeMillis()
            val home = (if (rtl) tabs.last() else tabs.first()).center
            root.touch(tap, MotionEvent.ACTION_DOWN, home)
            root.touch(tap, MotionEvent.ACTION_UP, home)
            frames.advance(root, 3)
            assertEquals(AppTab.HOME, current)
            val spring = drawnPosition()
            assertTrue("click should animate, position=$spring", spring in 0.05f..1.95f)
            drag(0.78f, 0.35f, 0.15f)
            assertEquals(listOf(AppTab.LEDGER, AppTab.ME, AppTab.INBOX, AppTab.HOME, AppTab.LEDGER), visits)
            bitmap.recycle()
        }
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
