package com.quietledger.app.feature.inbox

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.quietledger.app.core.model.AaReceivable
import com.quietledger.app.core.model.AaStatus
import com.quietledger.app.core.model.Account
import com.quietledger.app.core.model.AccountKind
import com.quietledger.app.core.model.AccountType
import com.quietledger.app.core.model.Category
import com.quietledger.app.core.model.ClassifyTier
import com.quietledger.app.core.model.EnrichmentState
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.Transaction
import com.quietledger.app.core.model.TxType
import com.quietledger.app.core.ui.theme.Dimens
import com.quietledger.app.core.ui.theme.QuietLedgerTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.time.LocalDate
import java.time.ZoneId

/** 收件箱规格守卫：冻结令牌逐项核对 + 源码静态扫描 + 真实渲染 + [InboxPresenter] / [AaSplit] 口径。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
class InboxSpecTest {

    private val root: File by lazy { locateRoot() }
    private val raw: String by lazy { File(root, "design/ui_tokens.json").readText() }
    private val inboxDir: File by lazy { File(root, "app/src/main/java/com/quietledger/app/feature/inbox") }
    private val sources: List<File> by lazy { inboxDir.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }
    private val code: String by lazy { sources.joinToString("\n") { it.readText() } }
    private val screen: String by lazy { File(inboxDir, "InboxScreen.kt").readText() }
    private val sheet: String by lazy { File(inboxDir, "AaSheet.kt").readText() }
    private val prototype: String by lazy { File(root, "design/prototype.html").readText() }

    private fun locateRoot(): File {
        var dir: File? = File("").absoluteFile
        repeat(6) {
            if (dir != null && File(dir, "design/ui_tokens.json").isFile) return dir
            dir = dir?.parentFile
        }
        throw AssertionError("未找到 design/ui_tokens.json：${File("").absolutePath}")
    }

    private fun block(from: String, to: String): String {
        val start = raw.indexOf(from)
        val end = if (start < 0) -1 else raw.indexOf(to, start)
        assertTrue("无法定界 $from", start >= 0 && end > start)
        return raw.substring(start, end)
    }

    private fun intIn(text: String, pattern: String): Int {
        val m = Regex(pattern).find(text)
        assertNotNull("令牌缺 $pattern", m)
        return m!!.groupValues[1].toInt()
    }

    // ---------------- 冻结令牌 ↔ 组件常量 ----------------

    @Test
    fun testInboxCardAndChipMatchFrozenTokens() {
        val card = block("\"inboxCard\": {", "\"buttons\": {")
        assertEquals("令牌卡片内边距 14", 14, intIn(card, "\"padding\":\\s*(\\d+)"))
        assertEquals("令牌卡片圆角 12", 12, intIn(card, "\"radius\":\\s*(\\d+)"))
        assertEquals("令牌卡片间距 12", 12, intIn(card, "\"gap\":\\s*(\\d+)"))
        assertEquals("令牌操作区 gap 6", 6, intIn(card, "\"actions\":\\s*\\{[^}]*\"gap\":\\s*(\\d+)"))
        assertEquals("令牌操作按钮高 48", 48, intIn(card, "\"actions\":\\s*\\{[^}]*\"height\":\\s*(\\d+)"))
        assertEquals("令牌 alert 圆角 9", 9, intIn(card, "\"alert\":\\s*\\{[^}]*\"radius\":\\s*(\\d+)"))
        assertEquals("卡片内边距", 14f, InboxSpec.CARD_PADDING_X.value, 0.001f)
        assertEquals("卡片圆角取令牌 20", 20f, Dimens.radiusCard.value, 0.001f)
        assertEquals("卡片间距取令牌 12", 12f, InboxSpec.CARD_GAP.value, 0.001f)
        assertEquals("操作区 gap 6", 6f, InboxSpec.ACTION_GAP.value, 0.001f)
        assertEquals("操作按钮高 48", 48f, InboxSpec.ACTION_HEIGHT.value, 0.001f)
        assertEquals("alert 圆角 9", 9f, InboxSpec.ALERT_RADIUS.value, 0.001f)
        assertEquals("标题 17sp", 17, InboxSpec.MERCHANT.sizeSp)
        assertEquals("标题字重 650", 650, InboxSpec.MERCHANT.weight)
        assertEquals("金额 19sp", 19, InboxSpec.AMOUNT.sizeSp)
        assertEquals("金额字重 700", 700, InboxSpec.AMOUNT.weight)
        assertEquals("时间账户 13sp", 13, InboxSpec.META.sizeSp)
        val chip = block("\"chip\": {", "\"countBadge\": {")
        assertEquals("chip 高 18", 18, intIn(chip, "\"height\":\\s*(\\d+)"))
        assertEquals("chip 圆角 5", 5, intIn(chip, "\"radius\":\\s*(\\d+)"))
        assertEquals("chip 左右 6", 6, intIn(chip, "\"paddingX\":\\s*(\\d+)"))
        assertEquals("chip 高", 18f, InboxSpec.CHIP_HEIGHT.value, 0.001f)
        assertEquals("chip 圆角", 5f, InboxSpec.CHIP_RADIUS.value, 0.001f)
        assertEquals("chip 内边距", 6f, InboxSpec.CHIP_PADDING_X.value, 0.001f)
        assertEquals("chip 文案 11sp", 11, InboxSpec.CHIP_TEXT.sizeSp)
        assertTrue("三个 chip：待分类 / 建议分类 / 来源",
            screen.contains("InboxChip(card.pendingLabel") && screen.contains("\"建议 \" + card.categoryName") &&
                screen.contains("InboxChip(card.sourceLabel"))
        assertTrue("原型 chip 变体一致", prototype.contains(".chip-pending{background:var(--tint-orange)") &&
            prototype.contains(".chip-outline{background:transparent"))
    }

    @Test
    fun testFourActionButtonsAndCountBadge() {
        val badge = block("\"countBadge\": {", "\"emptyState\": {")
        assertEquals("徽标高 44", 44, intIn(badge, "\"height\":\\s*(\\d+)"))
        assertEquals("徽标圆角 14", 14, intIn(badge, "\"radius\":\\s*(\\d+)"))
        assertEquals("徽标文案 20sp", 20, intIn(badge, "\"fontSize\":\\s*(\\d+)"))
        assertEquals("徽标尺寸", 44f, InboxSpec.BADGE_SIZE.value, 0.001f)
        assertEquals("徽标圆角", 14f, InboxSpec.BADGE_RADIUS.value, 0.001f)
        assertEquals("徽标字号", 20, InboxSpec.BADGE_TEXT.sizeSp)
        // 收件箱三按钮：主按钮动态取 card.primaryLabel（「确认」/「核销回款」），次按钮「分类」「删除」；按钮高 48dp。
        listOf("card.primaryLabel", "\"分类\"", "\"删除\"").forEach { label ->
            assertTrue("缺按钮文案 $label", screen.contains(label))
        }
        assertEquals("按钮高 48dp", 48f, InboxSpec.ACTION_HEIGHT.value, 0.001f)
        assertEquals("按钮高取热区下限", Dimens.touchTargetMin.value, InboxSpec.ACTION_HEIGHT.value, 0.001f)
    }

    @Test
    fun testCategorySheetKeepsHintLineAndPrototypeSpacing() {
        // 原型 `openCat`：`.cat-grid{margin:14px 0 4px}` + `.hint-line`（12sp/9·10/8）+ `.sheet-actions{margin-top:16px}`。
        val grid = screen.indexOf("padding(top = 14.dp, bottom = 4.dp)")
        val hint = screen.indexOf("分类优先级：商户记忆 → 规则 JSON → 时段先验")
        val actions = screen.indexOf("padding(top = 16.dp).heightIn(min = Dimens.touchTargetMin)")
        assertTrue("改分类弹层缺 hint-line 灰底色块", hint > 0)
        assertTrue("hint-line 必须夹在网格与「取消」之间（$grid/$hint/$actions）",
            grid in 0 until hint && hint < actions)
        listOf("AaSpec.HINT_TOP_GAP", "AaSpec.HINT_RADIUS", "AaSpec.HINT_PADDING_X", "AaSpec.HINT_PADDING_Y",
            "TypeTokens.labelSmall", "colors.fill").forEach {
            assertTrue("hint-line 样式未复用 $it", screen.substring(hint).contains(it))
        }
        assertTrue("原型 .hint-line 原文", prototype.contains(".hint-line{font-size:12px") &&
            prototype.contains("margin:14px 0 4px"))
        assertEquals("hint-line 圆角 8", 8f, AaSpec.HINT_RADIUS.value, 0.001f)
        assertEquals("hint-line 内边距 9/10", 9f, AaSpec.HINT_PADDING_Y.value, 0.001f)
    }

    @Test
    fun testEdgeMarginKeepsGestureSafeArea() {
        // TASKS 阶段 17 步骤 6 / 令牌 layout.safeArea：操作区左右各留 ≥ 24dp 返回热区。
        assertEquals("页边 16 + 卡片内 14 = 30dp", 30f, InboxSpec.ACTION_EDGE_MARGIN.value, 0.001f)
        assertTrue("边缘留白必须 ≥ 24dp", InboxSpec.ACTION_EDGE_MARGIN.value >= InboxSpec.MIN_EDGE_MARGIN_DP)
        assertEquals("令牌 safeArea 声明 24dp 返回热区", 24, InboxSpec.MIN_EDGE_MARGIN_DP)
        assertTrue("页面左右使用 screenPaddingX",
            screen.contains("start = Dimens.screenPaddingX") && screen.contains("end = Dimens.screenPaddingX"))
        assertFalse("卡片不得整卡左右滑动", code.contains("draggable(") || code.contains("swipeable(") ||
            code.contains("detectHorizontalDragGestures"))
        assertTrue("令牌 safeArea 原文", raw.contains("24dp 为返回热区"))
        // 实测：操作区左右留白必须真的 ≥ 24dp（不是只靠派生常量自证）。
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        activity.setContent { QuietLedgerTheme { InboxContent(renderState(), {}, { _, _ -> }, { _, _ -> }, {}) } }
        shadowOf(Looper.getMainLooper()).idle()
        val decor = activity.window.decorView
        decor.measure(
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(2400, View.MeasureSpec.EXACTLY),
        )
        decor.layout(0, 0, 1080, 2400)
        shadowOf(Looper.getMainLooper()).idle()
        val actionArea = semanticsNodes(activity).firstOrNull {
            it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("收件箱操作区") == true
        }
        assertNotNull("必须渲染出「收件箱操作区」节点", actionArea)
        val density = activity.resources.displayMetrics.density
        val minMargin = InboxSpec.MIN_EDGE_MARGIN_DP * density
        val bounds = actionArea!!.boundsInRoot
        assertTrue("操作区左留白 ${bounds.left / density}dp < 24dp", bounds.left >= minMargin)
        assertTrue("操作区右留白 ${(decor.measuredWidth - bounds.right) / density}dp < 24dp",
            decor.measuredWidth - bounds.right >= minMargin)
    }

    @Test
    fun testSourcesHaveNoGradientBlurOrEmoji() {
        assertTrue("未扫描到收件箱源码", sources.size >= 3)
        listOf("linearGradient", "radialGradient", "sweepGradient", "Brush.", "Modifier.blur", "RenderEffect",
            "backdropFilter").forEach { token -> assertFalse("收件箱源码出现禁用特效 $token", code.contains(token)) }
        val emoji = Regex("[\\uD800-\\uDBFF][\\uDC00-\\uDFFF]|[\\u2600-\\u27BF\\u2B00-\\u2BFF]")
        sources.forEach { file -> assertFalse("${file.name} 出现 emoji 图标", emoji.containsMatchIn(file.readText())) }
        assertTrue("图标必须是 Material Symbols（ImageVector）", code.contains("Icons."))
        assertTrue("金额一律 tnum", code.contains("Modifier.tabularNumbers()"))
    }

    /** 源码里的尺寸引用 → dp；用于把 `heightIn(min = …)` / `size(…)` 真值算出来，而不是字符串包含。 */
    private val dpConstants = mapOf(
        "Dimens.touchTargetMin" to 48f, "InboxSpec.ACTION_HEIGHT" to 48f, "AaSpec.BUTTON_HEIGHT" to 48f,
    )

    private fun dpValue(expr: String): Float {
        val token = expr.trim()
        dpConstants[token]?.let { return it }
        val literal = Regex("^(\\d+(?:\\.\\d+)?)\\.dp$").find(token)
        assertNotNull("无法解析的尺寸表达式：$token", literal)
        return literal!!.groupValues[1].toFloat()
    }

    /**
     * 解析自 [start] 起的 `Modifier.xxx(...)` 链，返回链结束下标。
     * 尾随 `{ … }` lambda（如 `.semantics { … }`）按花括号配对整体跳过，链继续往后延伸；
     * 遇到其它非链式记号才终止，避免 `.semantics { … }.clickable(...)` 被提前截断。
     */
    private fun chainEnd(text: String, start: Int): Int {
        var i = start
        while (i < text.length && (text[i].isLetterOrDigit() || text[i] == '_')) i++
        while (i < text.length) {
            val beforeLink = i
            while (i < text.length && text[i].isWhitespace()) i++
            if (i < text.length && text[i] == '{') {
                var depth = 0
                while (i < text.length) {
                    if (text[i] == '{') depth++
                    else if (text[i] == '}') {
                        depth--
                        if (depth == 0) { i++; break }
                    }
                    i++
                }
                continue
            }
            if (i >= text.length || text[i] != '.') return beforeLink
            i++
            while (i < text.length && (text[i].isLetterOrDigit() || text[i] == '_')) i++
            var open = i
            while (open < text.length && text[open].isWhitespace()) open++
            if (open < text.length && text[open] == '(') {
                var depth = 0
                i = open
                while (i < text.length) {
                    if (text[i] == '(') depth++
                    else if (text[i] == ')') {
                        depth--
                        i++
                        if (depth == 0) break
                        continue
                    }
                    i++
                }
            }
        }
        return i
    }

    /** 取每处 `.clickable` 所属的完整 Modifier 链（从最近的 `Modifier`/`modifier` 起算），不允许静默丢弃。 */
    private fun clickableChains(text: String): List<String> {
        val starts = Regex("(?<![A-Za-z])(?:Modifier|modifier)\\b").findAll(text).map { it.range.first }.toList()
        return Regex("\\.clickable\\s*\\(").findAll(text).map { hit ->
            val chain = starts.filter { it < hit.range.first }.lastOrNull { chainEnd(text, it) > hit.range.first }
                ?.let { text.substring(it, chainEnd(text, it)) }
            assertNotNull("clickable 链未解析：" + text.substring(hit.range.first,
                minOf(text.length, hit.range.first + 80)), chain)
            chain!!
        }.toList()
    }

    /** 链上必须显式声明 ≥48dp 的高度：`heightIn(min = X)` 或 `size(w, h)` 的高度分量。 */
    private fun declaresTouchHeight(chain: String): Boolean {
        Regex("heightIn\\(\\s*min\\s*=\\s*([^,)]+)").findAll(chain).forEach {
            if (dpValue(it.groupValues[1]) >= 48f) return true
        }
        Regex("\\bsize\\(([^)]*)\\)").findAll(chain).forEach { match ->
            val args = match.groupValues[1].split(',').map { it.trim() }.filter { it.isNotEmpty() }
            if (args.isNotEmpty() && dpValue(args.last()) >= 48f) return true
        }
        return false
    }

    @Test
    fun testEveryClickableDeclaresTouchTarget() {
        var checked = 0
        listOf(screen, sheet).forEach { text ->
            clickableChains(text).forEach { chain ->
                checked++
                assertTrue("可点元素未显式声明 ≥48dp 热区：$chain", declaresTouchHeight(chain))
            }
        }
        assertTrue("未扫描到任何可点元素，断言无效", checked >= 5)
    }

    // ---------------- 真实渲染 ----------------

    private fun renderState() = InboxUiState(
        loading = false, pendingCount = 3,
        cards = listOf(
            InboxCardModel(1L, "海底捞", "10月28日 19:20 · 微信零钱", 10000L, TxType.EXPENSE, "dining", "餐饮",
                categorySuggested = false, pendingLabel = "待分类", sourceLabel = "通知原文"),
            InboxCardModel(2L, "拼多多", "10月28日 20:02 · 招商银行卡", 4000L, TxType.EXPENSE, "uncategorized", "待分类",
                categorySuggested = true, pendingLabel = "待分类", sourceLabel = "信号补全"),
            InboxCardModel(3L, "海底捞 AA 回款", "10月28日 21:10 · 微信零钱", 4000L, TxType.INCOME, "social_transfer", "人情/转账",
                categorySuggested = false, pendingLabel = "AA 回款", sourceLabel = "账单补全",
                aaAlert = "与 10月28日「海底捞」垫付的待收 ¥40.00 完全一致，已预选「这是 AA 回款」。", aaReceivableId = 9L),
        ),
        categories = listOf(InboxCategory("dining", "餐饮"), InboxCategory("shopping", "网购"),
            InboxCategory("social_transfer", "人情/转账"), InboxCategory("uncategorized", "待分类")),
    )

    @Test
    fun testInboxContentRendersWithoutCrash() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        activity.setContent { QuietLedgerTheme { InboxContent(renderState(), {}, { _, _ -> }, { _, _ -> }, {}) } }
        shadowOf(Looper.getMainLooper()).idle()
        val decor = activity.window.decorView
        decor.measure(
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(2400, View.MeasureSpec.EXACTLY),
        )
        decor.layout(0, 0, 1080, 2400)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("收件箱必须完成测量", decor.measuredWidth > 0 && decor.measuredHeight > 0)
        val texts = semanticsTexts(activity)
        assertTrue("渲染出大标题：$texts", texts.any { it == "收件箱" })
        assertTrue("渲染出三操作按钮：$texts",
            texts.containsAll(listOf("确认", "分类", "删除")))
        assertTrue("AA 预选提示条已渲染：$texts", texts.any { it.contains("这是 AA 回款") })
        // 实测按钮热区：按钮高度必须 ≥ 48dp。
        val density = activity.resources.displayMetrics.density
        val button = semanticsNodes(activity).firstOrNull { candidate ->
            candidate.config.getOrNull(SemanticsProperties.Text)?.any { it.text == "分类" } == true
        }
        assertNotNull("必须渲染出「分类」节点", button)
        assertTrue("按钮热区 ≥ 48dp，实测 ${button!!.boundsInRoot.height / density}dp",
            button.boundsInRoot.height / density >= 47.5f)
    }

    private fun semanticsTexts(activity: ComponentActivity): List<String> =
        semanticsNodes(activity).flatMap { node ->
            node.config.getOrNull(SemanticsProperties.Text)?.map { it.text } ?: emptyList()
        }

    private fun semanticsNodes(activity: ComponentActivity): List<SemanticsNode> {
        val compose = composeView(activity.window.decorView) ?: return emptyList()
        val owner = callByName(compose, "getSemanticsOwner") ?: return emptyList()
        val root = callByName(owner, "getRootSemanticsNode") as? SemanticsNode ?: return emptyList()
        val out = mutableListOf<SemanticsNode>()
        fun walk(node: SemanticsNode) { out.add(node); node.children.forEach { walk(it) } }
        walk(root)
        return out
    }

    private fun callByName(target: Any, prefix: String): Any? =
        generateSequence<Class<*>>(target.javaClass) { it.superclass }
            .flatMap { it.declaredMethods.asSequence() }
            .firstOrNull { it.name.startsWith(prefix) && it.parameterCount == 0 }
            ?.also { it.isAccessible = true }
            ?.invoke(target)

    private fun composeView(view: View): View? {
        if (view.javaClass.name.startsWith("androidx.compose.ui.platform.AndroidComposeView")) return view
        if (view is ViewGroup) {
            return (0 until view.childCount).firstNotNullOfOrNull { composeView(view.getChildAt(it)) }
        }
        return null
    }

    @Test
    fun testEmptyInboxRendersClearedState() {
        val empty = renderState().copy(pendingCount = 0, cards = emptyList())
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        activity.setContent { QuietLedgerTheme { InboxContent(empty, {}, { _, _ -> }, { _, _ -> }, {}) } }
        shadowOf(Looper.getMainLooper()).idle()
        activity.window.decorView.measure(
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(2400, View.MeasureSpec.EXACTLY),
        )
        activity.window.decorView.layout(0, 0, 1080, 2400)
        shadowOf(Looper.getMainLooper()).idle()
        val texts = semanticsTexts(activity)
        assertTrue("空态文案：$texts", texts.contains("都核对完了"))
        assertTrue("空态不展示零计数", texts.none { it == "0" || it == "全部 0" })
        assertTrue("空态说明记录入口", texts.contains("需核对的账单会出现在这里"))
        assertTrue("空态不是一行灰字", screen.contains("size(64.dp)") && screen.contains("TypeTokens.amount"))
    }

    // ---------------- AA 步进与预选 ----------------

    @Test
    fun testAaStepIsFiveHundredCents() {
        val stepper = block("\"stepper\": {", "\"toast\": {")
        assertEquals("令牌 step 500", 500, intIn(stepper, "\"step\":\\s*(\\d+)"))
        assertEquals("AA 步进 500 分", 500L, AaSplit.STEP_CENTS)
        assertEquals("令牌按钮高 48", 48, intIn(stepper, "\"rowHeight\":\\s*(\\d+)"))
        assertEquals("步进按钮 44×48", 44, intIn(stepper, "\"button\":\\s*\\{[^}]*\"size\":\\s*\"(\\d+)"))
        assertEquals("按钮宽 44", 44f, AaSpec.BUTTON_WIDTH.value, 0.001f)
        assertEquals("按钮高 48", 48f, AaSpec.BUTTON_HEIGHT.value, 0.001f)
        assertEquals("数值区最小宽 96", 96f, AaSpec.VALUE_MIN_WIDTH.value, 0.001f)
        assertEquals("数值 17sp/650", 17, AaSpec.VALUE.sizeSp)
        assertEquals("数值字重 650", 650, AaSpec.VALUE.weight)
        assertEquals("加一档 500", 5500L, AaSplit.step(5000L, AaSplit.STEP_CENTS, 10000L))
        assertEquals("减一档 500", 4500L, AaSplit.step(5000L, -AaSplit.STEP_CENTS, 10000L))
    }

    @Test
    fun testAaSelfShareClampedToBounds() {
        assertEquals("默认自付取 40% 就近 500", 4000L, AaSplit.initial(10000L))
        assertEquals("小额至少一档", 500L, AaSplit.initial(600L))
        assertEquals("不足一档时取全额", 300L, AaSplit.initial(300L))
        assertEquals("零金额", 0L, AaSplit.initial(0L))
        assertEquals("下界钳到 0", 0L, AaSplit.step(0L, -500L, 10000L))
        assertEquals("下界不可再减", false, AaSplit.canDecrease(0L))
        assertEquals("上界钳到全额", 10000L, AaSplit.step(10000L, 500L, 10000L))
        assertEquals("上界不可再加", false, AaSplit.canIncrease(10000L, 10000L))
        assertEquals("中间可加", true, AaSplit.canIncrease(5000L, 10000L))
        assertEquals("负数入参钳到 0", 0L, AaSplit.clamp(-800L, 10000L))
        assertEquals("超出全额钳到全额", 10000L, AaSplit.clamp(99999L, 10000L))
        assertEquals("待收回 = 全额 − 自付", 6000L, AaSplit.remaining(10000L, 4000L))
        assertEquals("自付超全额时待收不为负", 0L, AaSplit.remaining(1000L, 4000L))
        assertTrue("弹层实时展示自付与待收", sheet.contains("我自付") && sheet.contains("待收回"))
        assertTrue("边界按钮置灰", sheet.contains("AaSpec.DISABLED_ALPHA"))
    }

    // ---------------- InboxPresenter 预选与动作 ----------------

    private val zone: ZoneId = ZoneId.of("Asia/Shanghai")
    private val now: Long = LocalDate.of(2026, 11, 22).atStartOfDay(zone).toInstant().toEpochMilli() + 21 * 3600_000L
    private val accounts = listOf(
        Account(1L, "招商银行卡", AccountType.BANK_CARD, AccountKind.ASSET, "CMB_4601", cardLast4 = "4601",
            balanceCents = 326850L),
        Account(2L, "微信零钱", AccountType.WECHAT_BALANCE, AccountKind.ASSET, "WECHAT_BALANCE", balanceCents = 43218L),
    )
    private val categories = listOf(
        Category("dining", "餐饮", sortOrder = 1), Category("shopping", "网购", sortOrder = 2),
        Category("social_transfer", "人情/转账", sortOrder = 3), Category("uncategorized", "待分类", sortOrder = 99),
    )

    private fun tx(
        id: Long, cents: Long, type: TxType = TxType.EXPENSE, day: Int = 22, hour: Int = 19,
        status: ReviewStatus = ReviewStatus.PENDING, category: String = "dining",
        tier: ClassifyTier = ClassifyTier.UNCLASSIFIED, name: String = "海底捞", accountId: Long = 2L,
        enrichment: EnrichmentState = EnrichmentState.RAW, aa: Long? = null,
    ) = Transaction(
        id = id, type = type, amountCents = cents, effectiveAmountCents = if (type == TxType.INCOME && aa != null) 0L else cents,
        accountId = accountId, categoryId = category, reviewStatus = status, classifyTier = tier,
        merchantRaw = name, merchantNormalized = name, enrichmentState = enrichment, aaReceivableId = aa,
        dedupHash = "hash$id", occurredAt = LocalDate.of(2026, 11, day).atStartOfDay(zone).toInstant().toEpochMilli() +
            hour * 3600_000L,
    )

    private fun present(rows: List<Transaction>, receivableList: List<AaReceivable> = emptyList()) =
        InboxPresenter.present(accounts, categories, rows, receivableList, origins = emptyMap(), zone = zone)

    @Test
    fun testAaReceiptPreselectedOnlyWhenAmountMatches() {
        val origin = tx(1L, 10000L, status = ReviewStatus.USER_CONFIRMED)
        val receivable = AaReceivable(9L, 1L, 10000L, 6000L, 4000L, createdAt = origin.occurredAt)
        val receipt = tx(2L, 4000L, type = TxType.INCOME, category = "social_transfer", name = "海底捞转账", hour = 21)
        val hit = present(listOf(origin, receipt), listOf(receivable)).cards.first { it.txId == 2L }
        assertEquals("金额完全相等才预选", 9L, hit.aaReceivableId)
        assertEquals("预选时主按钮改为核销回款", "核销回款", hit.primaryLabel)
        assertEquals("待分类 chip 换 AA 回款", "AA 回款", hit.pendingLabel)
        assertNotNull("必须给出 purple 提示条", hit.aaAlert)
        assertTrue("提示条引导点分类核销", hit.aaAlert!!.contains("AA回款"))
        // 金额不等 → 不预选（不猜、不强绑定）。
        val mismatch = tx(3L, 4001L, type = TxType.INCOME, category = "social_transfer", name = "别的转账", hour = 21)
        val miss = present(listOf(origin, mismatch), listOf(receivable)).cards.first { it.txId == 3L }
        assertNull("金额不等绝不预选", miss.aaReceivableId)
        assertNull("未命中无提示条", miss.aaAlert)
    }

    @Test
    fun testAaPreselectRejectsSettledAndOutOfWindow() {
        val origin = tx(1L, 10000L, status = ReviewStatus.USER_CONFIRMED)
        val receipt = tx(2L, 4000L, type = TxType.INCOME, category = "social_transfer", name = "海底捞转账", hour = 21)
        val settled = AaReceivable(9L, 1L, 10000L, 6000L, 4000L, status = AaStatus.SETTLED)
        assertNull("已结清不再预选", present(listOf(origin, receipt), listOf(settled)).cards.first { it.txId == 2L }.aaReceivableId)
        // 默认 2 人 AA（5000 分），4000 分既不在 7 天内也不命中 5000 分区间 → 不预选。
        val old = tx(3L, 10000L, day = 12, status = ReviewStatus.USER_CONFIRMED)
        val open = AaReceivable(10L, 3L, 10000L, 6000L, 4000L)
        val outOfWindow = present(listOf(old, receipt), listOf(open)).cards.first { it.txId == 2L }
        assertEquals(10L, outOfWindow.aaReceivableId)
        // 多候选：只提示人工选择，不绑定任何一条。
        val other = tx(4L, 10000L, status = ReviewStatus.USER_CONFIRMED, name = "另一笔")
        val multi = present(listOf(origin, other, receipt), listOf(
            AaReceivable(11L, 1L, 10000L, 6000L, 4000L), AaReceivable(12L, 4L, 10000L, 6000L, 4000L),
        )).cards.first { it.txId == 2L }
        assertNull("多候选不自动绑定", multi.aaReceivableId)
        assertTrue("多候选提示人工选择", multi.aaAlert!!.contains("AA回款"))
    }

    @Test
    fun testIgnoredRowsHiddenFromInboxAndCardsCarryChips() {
        val rows = listOf(
            tx(1L, 10000L, category = "uncategorized"),
            tx(2L, 4000L, status = ReviewStatus.IGNORED, name = "旧记录", hour = 12),
            tx(3L, 2000L, status = ReviewStatus.USER_CONFIRMED, name = "已完成", hour = 11),
        )
        val state = present(rows)
        assertEquals("待核对计数只数 PENDING", 1, state.pendingCount)
        assertEquals("收件箱不再展示已忽略记录", listOf(1L), state.cards.map { it.txId })
        assertTrue("未分类卡片提示建议分类", state.cards[0].categorySuggested)
        assertEquals("分类名取分类表", "待分类", state.cards[0].categoryName)
        val enriched = present(listOf(tx(4L, 500L, enrichment = EnrichmentState.ENRICHED))).cards.first()
        assertEquals("来源 chip 按补全状态取名", "账单补全", enriched.sourceLabel)
        assertEquals("卡片元信息含账户名", true, enriched.meta.contains("微信零钱"))
    }

    @Test
    fun testReviewRefundCardHidesCategoryButton() {
        val state = InboxUiState(
            loading = false,
            pendingCount = 1,
            cards = listOf(
                InboxCardModel(
                    txId = 99L,
                    title = "本地商场退款",
                    meta = "12月10日 13:13 · 招商银行",
                    amountCents = 2000L,
                    type = TxType.INCOME,
                    categoryId = "uncategorized",
                    categoryName = "待分类",
                    categorySuggested = true,
                    pendingLabel = "待关联退款",
                    sourceLabel = "账单补全",
                    reviewRefund = true,
                ),
            ),
        )
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        activity.setContent { QuietLedgerTheme { InboxContent(state, {}, { _, _ -> }, { _, _ -> }, {}) } }
        shadowOf(Looper.getMainLooper()).idle()
        val decor = activity.window.decorView
        decor.measure(
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(2400, View.MeasureSpec.EXACTLY),
        )
        decor.layout(0, 0, 1080, 2400)
        shadowOf(Looper.getMainLooper()).idle()
        val texts = semanticsTexts(activity)
        assertTrue("待关联退款卡片应显示核对退款与删除：$texts", texts.containsAll(listOf("核对退款", "删除")))
        assertTrue("待关联退款卡片应隐藏分类按钮：$texts", !texts.contains("分类"))
    }
}
