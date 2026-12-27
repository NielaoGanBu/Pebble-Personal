package com.quietledger.app.core.ui.theme

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * 外观弹层的真实渲染 + 交互：证明「打开弹层 → 看到三档 → 选中 → 回调带出正确档位」这条链真的通。
 *
 * 弹层内容 [ThemeModeList] 独立成 Composable，因此不依赖 Dialog 窗口就能被直接测量与点击，
 * 与 `HuabeiTest` 里测 `AccountManageList` 的做法一致（Compose 的语义不在 View 树上，
 * 必须从 `ViewRootForTest.semanticsOwner` 取）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
class ThemeModeSheetTest {

    private fun measure(decor: View, activity: ComponentActivity, heightPx: Int = 2400) {
        decor.measure(
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY),
        )
        decor.layout(0, 0, 1080, heightPx)
        shadowOf(Looper.getMainLooper()).idle()
    }

    /** 递归收集 Compose 语义树里的全部节点（与 `HuabeiTest.semanticsNodes` 同一写法）。 */
    private fun semanticsNodes(root: View): List<SemanticsNode> {
        val out = ArrayList<SemanticsNode>()
        fun walkView(view: View) {
            if (view is ViewRootForTest) {
                fun walkNode(node: SemanticsNode) {
                    out += node
                    node.children.forEach(::walkNode)
                }
                walkNode(view.semanticsOwner.rootSemanticsNode)
            }
            if (view is ViewGroup) for (i in 0 until view.childCount) walkView(view.getChildAt(i))
        }
        walkView(root)
        return out
    }

    private fun descriptions(root: View): List<String> = semanticsNodes(root).mapNotNull {
        it.config.getOrNull(SemanticsProperties.ContentDescription)?.firstOrNull()
    }

    /** 三档都必须被渲染出来，不能只画一个「深色」开关。 */
    @Test
    fun testSheetRendersAllThreeModesWithoutCrash() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        var dismissed = false
        activity.setContent {
            QuietLedgerTheme {
                ThemeModeList(ThemeMode.SYSTEM, onDismiss = { dismissed = true }, onSelect = {})
            }
        }
        shadowOf(Looper.getMainLooper()).idle()
        val decor = activity.window.decorView
        measure(decor, activity)
        assertTrue("弹层必须完成测量", decor.measuredWidth > 0 && decor.measuredHeight > 0)
        assertTrue("默认不应被当成已关闭", !dismissed)
        // 三行都在：无障碍文案带「外观 」前缀。
        val labels = descriptions(decor)
        ThemePreference.all.forEach { mode ->
            val want = "外观 ${ThemePreference.label(mode)}"
            assertTrue("缺少档位行：$want（实得 $labels）", labels.any { it.startsWith(want) })
        }
    }

    /** 当前档要额外带「已选」，让读屏用户知道现在停在哪档；其余档不得带。 */
    @Test
    fun testCurrentModeIsMarkedSelected() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        activity.setContent { QuietLedgerTheme { ThemeModeList(ThemeMode.DARK, onDismiss = {}, onSelect = {}) } }
        shadowOf(Looper.getMainLooper()).idle()
        val decor = activity.window.decorView
        measure(decor, activity, 1600)
        val labels = descriptions(decor)
        assertTrue("当前档必须标注已选（实得 $labels）", labels.any { it == "外观 深色，已选" })
        assertEquals("只有当前档能标已选", 1, labels.count { it.contains("，已选") })
    }

    /** 点某一档，回调必须带回该档位本身（而不是布尔或下标）。 */
    @Test
    fun testSelectingModeCarriesThatModeToCallback() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        val picked = mutableListOf<ThemeMode>()
        activity.setContent {
            QuietLedgerTheme { ThemeModeList(ThemeMode.SYSTEM, onDismiss = {}, onSelect = { picked += it }) }
        }
        shadowOf(Looper.getMainLooper()).idle()
        val decor = activity.window.decorView
        measure(decor, activity, 1600)
        val nodes = semanticsNodes(decor)
        val darkRow = nodes.firstOrNull {
            it.config.getOrNull(SemanticsProperties.ContentDescription)?.firstOrNull()?.startsWith("外观 深色") == true
        }
        assertNotNull("未找到「深色」选项行", darkRow)
        assertEquals("档位行须是单选角色", Role.RadioButton, darkRow!!.config.getOrNull(SemanticsProperties.Role))
        val density = activity.resources.displayMetrics.density
        assertTrue("整行热区 ≥48dp（实测 ${darkRow.size.height}px）",
            darkRow.size.height >= (48 * density).toInt())
        assertTrue("未点击前不回调", picked.isEmpty())
        darkRow.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
        assertEquals("点击后必须回调深色档", listOf(ThemeMode.DARK), picked)
    }

    /** 「完成」按钮只关弹层、不改档位。 */
    @Test
    fun testDoneClosesWithoutChangingMode() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        var dismissed = false
        val picked = mutableListOf<ThemeMode>()
        activity.setContent {
            QuietLedgerTheme { ThemeModeList(ThemeMode.LIGHT, onDismiss = { dismissed = true }, onSelect = { picked += it }) }
        }
        shadowOf(Looper.getMainLooper()).idle()
        val decor = activity.window.decorView
        measure(decor, activity, 1600)
        val nodes = semanticsNodes(decor)
        val texts = { n: SemanticsNode -> n.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } }
        val done = nodes.firstOrNull { texts(it).any { t -> t == "完成" } && it.config.contains(SemanticsActions.OnClick) }
        assertNotNull("未找到「完成」按钮", done)
        done!!.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
        assertTrue("点完成应关闭弹层", dismissed)
        assertTrue("点完成不应改变档位", picked.isEmpty())
    }
}
