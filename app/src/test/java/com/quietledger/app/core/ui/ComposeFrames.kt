package com.quietledger.app.core.ui

import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.platform.WindowRecomposerFactory
import androidx.compose.ui.platform.WindowRecomposerPolicy
import androidx.compose.ui.platform.createLifecycleAwareWindowRecomposer
import androidx.compose.ui.semantics.SemanticsNode
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.android.asCoroutineDispatcher
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runners.model.Statement
import org.robolectric.Shadows.shadowOf

/** 给每个用例的 Activity 和弹层独立的帧时钟，避免复用前一个 Robolectric 窗口的回调。 */
@OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
class ComposeFrames : TestRule {
    private val frames = BroadcastFrameClock()
    private var millis = 0L

    override fun apply(base: Statement, description: Description): Statement = object : Statement() {
        override fun evaluate() {
            val dispatcher = Handler(Looper.getMainLooper()).asCoroutineDispatcher().immediate
            val factory = WindowRecomposerFactory { view ->
                view.createLifecycleAwareWindowRecomposer(dispatcher + frames)
            }
            WindowRecomposerPolicy.withFactory(factory) { base.evaluate() }
        }
    }

    fun advance(root: View, ticks: Int = 5) {
        val main = shadowOf(Looper.getMainLooper())
        repeat(ticks) {
            Snapshot.sendApplyNotifications()
            main.idle()
            millis += 20
            frames.sendFrame(millis * 1_000_000)
            main.idleFor(20, TimeUnit.MILLISECONDS)
            val metrics = root.resources.displayMetrics
            root.measure(View.MeasureSpec.makeMeasureSpec(metrics.widthPixels, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(metrics.heightPixels, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, metrics.widthPixels, metrics.heightPixels)
        }
    }

    fun nodes(root: View, ticks: Int = 5): List<SemanticsNode> {
        advance(root, ticks)
        val result = mutableListOf<SemanticsNode>()
        fun walk(node: SemanticsNode) {
            result.add(node)
            node.children.forEach(::walk)
        }
        fun visit(view: View) {
            if (view is ViewRootForTest) walk(view.semanticsOwner.rootSemanticsNode)
            if (view is ViewGroup) repeat(view.childCount) { visit(view.getChildAt(it)) }
        }
        visit(root)
        return result
    }
}
