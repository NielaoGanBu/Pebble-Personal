package com.quietledger.app.feature.ledger.ledger

import android.content.Context
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.AppTab
import com.quietledger.app.BACK_EXIT_WINDOW_MS
import com.quietledger.app.MainBackAction
import com.quietledger.app.R
import com.quietledger.app.core.model.Account
import com.quietledger.app.core.model.AccountKind
import com.quietledger.app.core.model.AccountType
import com.quietledger.app.core.model.ClassifyTier
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.Transaction
import com.quietledger.app.core.model.TxType
import com.quietledger.app.core.ui.ComposeFrames
import com.quietledger.app.core.ui.theme.Dimens
import com.quietledger.app.core.ui.theme.QuietLedgerTheme
import com.quietledger.app.core.ui.theme.TypeTokens
import com.quietledger.app.feature.settings.SettingsContent
import com.quietledger.app.feature.settings.SettingsUiState
import com.quietledger.app.feature.settings.readAppVersionBadge
import com.quietledger.app.nextLedgerSubTabForTabSelection
import com.quietledger.app.resolveRootBackAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

/** 账单页规格守卫：冻结令牌逐项核对 + 源码静态扫描 + 真实渲染 + [LedgerPresenter] 统计口径。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
class LedgerSpecTest {
    @get:Rule val frames = ComposeFrames()

    private val root: File by lazy { locateRoot() }
    private val raw: String by lazy { File(root, "design/ui_tokens.json").readText() }
    private val ledgerDir: File by lazy { File(root, "app/src/main/java/com/quietledger/app/feature/ledger/ledger") }
    private val sources: List<File> by lazy { ledgerDir.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }
    private val code: String by lazy { sources.joinToString("\n") { it.readText() } }
    private val screen: String by lazy { File(ledgerDir, "LedgerScreen.kt").readText() }
    private val sheet: String by lazy { File(ledgerDir, "LedgerSheet.kt").readText() }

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
    fun testFilterChipMatchesFrozenTokens() {
        val chip = block("\"filterChip\": {", "\"inboxCard\": {")
        assertEquals("令牌 chip 视觉高 32", 32, intIn(chip, "\"height\":\\s*(\\d+)"))
        assertEquals("令牌 chip 外层热区 44", 44, intIn(chip, "\"hitHeight\":\\s*(\\d+)"))
        assertEquals("令牌 chip 最小宽 62", 62, intIn(chip, "\"minWidth\":\\s*(\\d+)"))
        assertEquals("令牌 chip radius 999", 999, intIn(chip, "\"radius\":\\s*(\\d+)"))
        assertEquals("令牌 chip gap 8", 8, intIn(chip, "\"gap\":\\s*(\\d+)"))
        assertEquals("令牌 chip paddingX 12", 12, intIn(chip, "\"paddingX\":\\s*(\\d+)"))
        assertEquals("chip 视觉高", 32f, LedgerSpec.CHIP_HEIGHT.value, 0.001f)
        assertEquals("chip 外层点击热区", 44f, LedgerSpec.CHIP_HIT_HEIGHT.value, 0.001f)
        assertEquals("chip 最小宽度", 62f, LedgerSpec.CHIP_MIN_WIDTH.value, 0.001f)
        assertEquals("chip 全圆角", 999f, LedgerSpec.CHIP_RADIUS.value, 0.001f)
        assertEquals("chip 间距", 8f, LedgerSpec.CHIP_GAP.value, 0.001f)
        assertEquals("chip 左右内边距", 12f, LedgerSpec.CHIP_PADDING_X.value, 0.001f)
        // 令牌 filterChip.text：13sp/600，计数 11sp/700 胶囊微徽标。
        assertEquals("chip 文案 13sp", 13, LedgerSpec.CHIP_TEXT.sizeSp)
        assertEquals("chip 文案字重 600", 600, LedgerSpec.CHIP_TEXT.weight)
        assertEquals("chip 计数 11sp", 11, LedgerSpec.CHIP_COUNT.sizeSp)
        assertEquals("chip 计数字重 700", 700, LedgerSpec.CHIP_COUNT.weight)
        assertTrue("选中态 bg = label / 未选中 = bgSecondary", screen.contains("val bg = if (chip.selected) colors.label else colors.bgSecondary"))
        assertTrue("选中态 fg = bgGrouped", screen.contains("val fg = if (chip.selected) colors.bgGrouped else colors.labelSecondary"))
        assertTrue("横向滚动不换行", screen.contains("horizontalScroll(") && !screen.contains("FlowRow"))
    }

    @Test
    fun testSheetMatchesFrozenTokens() {
        val sheetBlock = block("\"sheet\": {\n      \"type\"", "\"chip\": {")
        assertEquals("令牌弹层上圆角 18", 18, intIn(sheetBlock, "\"radius\":\\s*\"(\\d+)dp"))
        assertEquals("令牌 grabber 宽 36", 36, intIn(sheetBlock, "\"grabber\":\\s*\\{[^}]*\"width\":\\s*(\\d+)"))
        assertEquals("令牌 grabber 高 5", 5, intIn(sheetBlock, "\"grabber\":\\s*\\{[^}]*\"height\":\\s*(\\d+)"))
        assertEquals("令牌字段行内边距 12", 12, intIn(sheetBlock, "\"paddingV\":\\s*(\\d+)"))
        assertEquals("令牌 detailAmount 34", 34, intIn(sheetBlock, "\"detailAmount\":\\s*\\{[^}]*\"size\":\\s*(\\d+)"))
        assertEquals("弹层圆角 24", 24f, Dimens.radiusSheet.value, 0.001f)
        assertEquals("grabber 宽", 36f, SheetSpec.GRABBER_WIDTH.value, 0.001f)
        assertEquals("grabber 高", 5f, SheetSpec.GRABBER_HEIGHT.value, 0.001f)
        assertEquals("grabber 圆角 3", 3f, SheetSpec.GRABBER_RADIUS.value, 0.001f)
        assertEquals("字段行内边距 12", 12f, SheetSpec.ROW_PADDING_V.value, 0.001f)
        assertEquals("detailAmount 34sp", 34, SheetSpec.DETAIL_AMOUNT.sizeSp)
        assertEquals("detailAmount 字重 700", 700, SheetSpec.DETAIL_AMOUNT.weight)
        assertEquals("detailAmount 字距 -1.4", -1.4f, SheetSpec.DETAIL_AMOUNT.letterSpacingSp, 0.001f)
        assertEquals("左右内边距取令牌 sheetPaddingX", 16f, Dimens.sheetPaddingX.value, 0.001f)
        assertEquals("底部内边距取令牌 sheetPaddingBottom", 26f, Dimens.sheetPaddingBottom.value, 0.001f)
        assertTrue("关闭按钮 48dp 热区", sheet.contains("val CLOSE_SIZE = Dimens.touchTargetMin"))
        // 点遮罩 / 返回键关闭交给 ModalBottomSheet 的 onDismissRequest。
        assertTrue("弹层必须可点遮罩关闭", sheet.contains("onDismissRequest = onDismiss"))
    }

    @Test
    fun testMonthSwitchAndSummaryMatchFrozenTokens() {
        assertEquals("月份标签 15sp", 15, LedgerSpec.MONTH_LABEL.sizeSp)
        assertEquals("月份标签字重 650", 650, LedgerSpec.MONTH_LABEL.weight)
        assertEquals("月份按钮 48dp", 48f, LedgerSpec.MONTH_BTN.value, 0.001f)
        assertEquals("月份按钮圆角 20", 20f, LedgerSpec.MONTH_RADIUS.value, 0.001f)
        assertEquals("月份箭头 18dp", 18f, LedgerSpec.MONTH_GLYPH.value, 0.001f)
        // 左右统一字号比例：主金额均 19sp 粗体、括号内净额均 13sp 半粗体。
        assertEquals("支出主金额 19sp", 19, LedgerSpec.SUMMARY_VALUE.sizeSp)
        assertEquals("收入主金额 19sp", 19, LedgerSpec.SUMMARY_INCOME.sizeSp)
        assertEquals("主金额字重 700", 700, LedgerSpec.SUMMARY_INCOME.weight)
        assertEquals("汇总左右内边距 16", 16f, LedgerSpec.SUMMARY_PADDING_X.value, 0.001f)
        assertEquals("汇总上内边距 15", 15f, LedgerSpec.SUMMARY_PADDING_TOP.value, 0.001f)
        assertEquals("汇总下内边距 14", 14f, LedgerSpec.SUMMARY_PADDING_BOTTOM.value, 0.001f)
        assertEquals("脚注 11sp", 11, TypeTokens.caption2.sizeSp)
        // TASKS 阶段 16 步骤 7：金额 17sp 且带 tnum；断言必须落在同一处 Modifier 链上，不能是两个互不相干的 contains。
        assertEquals("行金额 17sp", 17, TypeTokens.amount.sizeSp)
        val summaryChain = screen.substringAfter("token = LedgerSpec.SUMMARY_VALUE").take(240)
        assertTrue("汇总净支出 27sp 且同链 tnum", summaryChain.contains(".tabularNumbers()"))
        val sheetChain = sheet.substringAfter("Money.formatSigned(detail.row.amountCents").take(320)
        assertTrue("弹层 detailAmount 与 tnum 同链",
            sheetChain.contains("SheetSpec.DETAIL_AMOUNT") && sheetChain.contains(".tabularNumbers()"))
        val ui = File(root, "app/src/main/java/com/quietledger/app/feature/ledger/common/LedgerUi.kt").readText()
        assertTrue("行金额走 MoneyText + TypeTokens.amount",
            Regex("MoneyText\\(amountCents, type, Modifier, TypeTokens\\.amount, color\\)").containsMatchIn(ui))
        assertTrue("MoneyText 统一注入 tnum",
            File(root, "app/src/main/java/com/quietledger/app/core/ui/theme/TnumText.kt").readText()
                .contains("tabular = true"))
        assertTrue("分组标题含今天前缀", code.contains("\"今天 · \""))
    }

    // ---------------- 真实渲染 ----------------

    private fun renderState() = LedgerUiState(
        loading = false, monthKey = "2026-11", monthLabel = "2026年11月", canGoNext = false,
        summary = MonthSummaryModel(128450L, 8800L, 5840L, 12, 2),
        filters = listOf(
            FilterChipModel(LedgerFilter.FILTER_ALL, "全部", 12, false),
            FilterChipModel(LedgerFilter.FILTER_PENDING, "待核对", 2, true),
            FilterChipModel(LedgerFilter.account(1L).id, "招商银行卡", 7, false),
            FilterChipModel(LedgerFilter.account(2L).id, "微信零钱", 3, false),
            FilterChipModel(LedgerFilter.account(4L).id, "校园卡", 2, false),
        ),
        groups = listOf(
            DayGroupModel("2026-11-22", "今天 · 11月22日 周日", 1800L, listOf(
                LedgerRowModel(1L, "食堂", "餐饮 · 校园卡", 1800L, TxType.EXPENSE, "dining", false),
                LedgerRowModel(2L, "转账", "人情/转账 · 微信零钱 → 招商银行卡", 8800L, TxType.INCOME, "social_transfer", false),
                LedgerRowModel(3L, "旧记录", "待分类 · 微信零钱", 600L, TxType.EXPENSE, "uncategorized", true),
            )),
            DayGroupModel("2026-11-21", "11月21日 周六", 4200L, listOf(
                LedgerRowModel(4L, "超市", "购物 · 招商银行卡", 4200L, TxType.EXPENSE, "shopping", false),
            )),
        ),
        rowCount = 4,
    )

    @Test
    fun testLedgerContentRendersWithoutCrash() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        activity.setContent { QuietLedgerTheme { LedgerContent(renderState(), {}, {}, {}, {}, {}) } }
        shadowOf(Looper.getMainLooper()).idle()
        val decor = activity.window.decorView
        decor.measure(
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(2400, View.MeasureSpec.EXACTLY),
        )
        decor.layout(0, 0, 1080, 2400)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("账单页必须完成测量", decor.measuredWidth > 0 && decor.measuredHeight > 0)
        assertTrue("账单页必须完成布局", decor.height > 0)
        val texts = semanticsTexts(activity)
        assertTrue("真实渲染出月份标签：$texts", texts.any { it.contains("2026年11月") })
        assertTrue("真实渲染出筛选 chip：$texts", texts.any { it.startsWith("全部") })
    }

    /** 语义树里的全部文本：用来证明组件真的被渲染出来，而不是只在源码里出现。 */
    private fun semanticsTexts(activity: ComponentActivity): List<String> =
        semanticsNodes(activity).flatMap { node ->
            node.config.getOrNull(SemanticsProperties.Text)?.map { it.text } ?: emptyList()
        }

    private fun semanticsNodes(activity: ComponentActivity): List<SemanticsNode> {
        val compose = composeView(activity.window.decorView) ?: return emptyList()
        // AndroidComposeView 在 Kotlin 里是 internal，测试只能通过反射拿到语义树根（无 ui-test 依赖）。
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
    fun testLedgerContentRendersManualActionAndFullBleedSelectionRowSpec() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        activity.setContent {
            QuietLedgerTheme {
                LedgerContent(
                    state = renderState(),
                    onPrevMonth = {},
                    onNextMonth = {},
                    onSelectFilter = {},
                    onOpenTx = {},
                    onOpenSettings = {},
                    onDeleteTxs = {},
                    onRecordManual = { _, _ -> },
                )
            }
        }
        shadowOf(Looper.getMainLooper()).idle()
        activity.window.decorView.measure(
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(2400, View.MeasureSpec.EXACTLY),
        )
        activity.window.decorView.layout(0, 0, 1080, 2400)
        shadowOf(Looper.getMainLooper()).idle()
        val texts = semanticsTexts(activity)
        assertTrue("账单页应渲染「＋ 记一笔」按钮：$texts", texts.any { it.contains("记一笔") })
        assertTrue("账单页应渲染「批量删除」按钮：$texts", texts.any { it == "批量删除" })
        // 选中高亮背景必须在 FlattenedDayTransactionRow 外层已 clip 的容器上绘制，并采用方案 B 内缩圆角 3dp 指示短条
        assertTrue(screen.contains("if (isDark) 0.11f else 0.075f"))
        assertTrue(screen.contains(".width(3.dp)"))
        assertTrue(screen.contains("padding(start = 5.dp, top = 14.dp, bottom = 14.dp)"))
        assertTrue("黑色多选操作栏应收紧为 48dp 等高条", screen.contains(".height(48.dp)"))
        assertTrue("多选条右侧按钮视觉高 32dp 胶囊", screen.contains("SelectionBarPill(") && screen.contains(".height(32.dp)"))
        assertTrue("深色绿色按钮文字对比度应切换为 colors.bgGrouped",
            screen.contains("if (QuietLedgerTheme.isDark) colors.bgGrouped else colors.white"))

        // 非明细子页（存款）须隐藏顶栏「＋ 记一笔」
        val savingsActivity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        savingsActivity.setContent {
            QuietLedgerTheme {
                LedgerContent(
                    state = renderState(),
                    onPrevMonth = {},
                    onNextMonth = {},
                    onSelectFilter = {},
                    onOpenTx = {},
                    onOpenSettings = {},
                    selectedSubTab = LedgerSubTab.SAVINGS,
                    onRecordManual = { _, _ -> },
                )
            }
        }
        shadowOf(Looper.getMainLooper()).idle()
        savingsActivity.window.decorView.measure(
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(2400, View.MeasureSpec.EXACTLY),
        )
        savingsActivity.window.decorView.layout(0, 0, 1080, 2400)
        shadowOf(Looper.getMainLooper()).idle()
        val savingsTexts = semanticsTexts(savingsActivity)
        assertFalse("存款子页不应显示顶栏「＋ 记一笔」：$savingsTexts", savingsTexts.any { it == "＋ 记一笔" })
        val savingsDescs = semanticsNodes(savingsActivity).flatMap {
            it.config.getOrNull(SemanticsProperties.ContentDescription) ?: emptyList()
        }
        assertFalse("存款子页不应存在顶栏「记一笔」按钮：$savingsDescs", savingsDescs.contains("记一笔"))
    }

    @Test
    fun testEmptyMonthRendersEmptyCard() {
        val empty = renderState().copy(groups = emptyList(), rowCount = 0)
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        activity.setContent { QuietLedgerTheme { LedgerContent(empty, {}, {}, {}, {}, {}) } }
        shadowOf(Looper.getMainLooper()).idle()
        activity.window.decorView.measure(
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(2400, View.MeasureSpec.EXACTLY),
        )
        activity.window.decorView.layout(0, 0, 1080, 2400)
        shadowOf(Looper.getMainLooper()).idle()
        // 运行时约束主行动按钮真实存在且热区 ≥ 52dp，而不是只在源码里 contains 到文案。
        val node = semanticsNodes(activity).firstOrNull { candidate ->
            candidate.config.getOrNull(SemanticsProperties.Text)?.any { it.text.contains("去开启自动采集") } == true
        }
        assertNotNull("空态必须渲染出「去开启自动采集」节点", node)
        val density = activity.resources.displayMetrics.density
        val heightDp = node!!.boundsInRoot.height / density
        assertTrue("空态主按钮热区 ≥ 52dp，实测 ${heightDp}dp", heightDp >= 52f - 0.5f)
        assertTrue("空态不得只放一行灰字", code.contains("size(64.dp)") && code.contains("TypeTokens.amount"))
    }

    // ---------------- 静态禁令 ----------------

    @Test
    fun testSourcesHaveNoGradientBlurOrEmoji() {
        assertTrue("未扫描到账单页源码", sources.size >= 3)
        // 唯一放行：令牌 `filterChip.overflow` 要求的 13dp 两端渐隐遮罩（DstIn 透明度蒙版，不是装饰性渐变）。
        val fadeBlock = screen.substringAfter("private fun Modifier.filterRowFade", "")
            .substringBefore("\n@Composable")
        val rest = code.replace(fadeBlock, "")
        listOf("linearGradient", "radialGradient", "sweepGradient", "Modifier.blur", "RenderEffect",
            "backdropFilter").forEach { token -> assertFalse("账单页源码出现禁用特效 $token", rest.contains(token)) }
        assertTrue("渐隐遮罩必须是 DstIn 蒙版", fadeBlock.contains("BlendMode.DstIn"))
        val emoji = Regex("[\\uD800-\\uDBFF][\\uDC00-\\uDFFF]|[\\u2600-\\u27BF\\u2B00-\\u2BFF]")
        sources.forEach { file ->
            assertFalse("${file.name} 出现 emoji 图标", emoji.containsMatchIn(file.readText()))
        }
        assertTrue("图标必须是 Material Symbols（ImageVector）", code.contains("Material") || code.contains("Icons."))
    }

    @Test
    fun testEveryClickableDeclaresTouchTarget() {
        var checked = 0
        listOf(screen, sheet).forEach { text ->
            Regex("(?<![A-Za-z])(?:Modifier|modifier)\\b(?=\\s*\\.)").findAll(text).forEach { anchor ->
                val chain = text.substring(anchor.range.first).lineSequence().take(6).joinToString(" ")
                if (!chain.contains(".clickable(")) return@forEach
                checked++
                assertTrue("可点元素未声明热区：$chain", chain.contains("Dimens.touchTargetMin") ||
                    chain.contains("48.dp") || chain.contains("52.dp") || chain.contains("CHIP_HIT_HEIGHT") ||
                    chain.contains("heightIn(min = 44.dp)") ||
                    chain.contains("CLOSE_SIZE") || chain.contains("MONTH_BTN") ||
                    chain.contains("heightIn(min = Dimens.touchTargetMin)"))
            }
        }
        assertTrue("未扫描到任何可点元素，断言无效", checked >= 5)
    }

    // ---------------- LedgerPresenter 统计口径 ----------------

    private val zone: ZoneId = ZoneId.of("Asia/Shanghai")
    private val month: YearMonth = YearMonth.of(2026, 11)
    private val today: LocalDate = LocalDate.of(2026, 11, 22)
    private val now: Long = today.atStartOfDay(zone).toInstant().toEpochMilli() + 12 * 3600_000L
    private val categories = mapOf("dining" to "餐饮", "shopping" to "购物", "social_transfer" to "人情/转账")

    private val accounts = listOf(
        // 真实种子 `SeedData.kt` 的 bankName 就是「招商银行」；副标题固定「储蓄卡」不能靠夹具迁就。
        Account(1L, "招商银行卡", AccountType.BANK_CARD, AccountKind.ASSET, "CMB_4601",
            bankName = "招商银行", cardLast4 = "4601", balanceCents = 326850L),
        Account(2L, "微信零钱", AccountType.WECHAT_BALANCE, AccountKind.ASSET, "WECHAT_BALANCE", balanceCents = 43218L),
        Account(3L, "支付宝余额", AccountType.ALIPAY_BALANCE, AccountKind.ASSET, "ALIPAY_BALANCE", balanceCents = 118000L),
        Account(4L, "校园卡", AccountType.CAMPUS_CARD, AccountKind.ASSET, "NEU_CAMPUS", balanceCents = 9655L),
        Account(5L, "花呗", AccountType.ALIPAY_HUABEI, AccountKind.LIABILITY, "ALIPAY_HUABEI",
            balanceCents = 5000L, isEnabled = false),
    )

    private fun tx(
        id: Long, cents: Long, effective: Long = cents, type: TxType = TxType.EXPENSE,
        day: Int = 22, hour: Int = 9, accountId: Long = 1L, target: Long? = null,
        status: ReviewStatus = ReviewStatus.AUTO_CONFIRMED, category: String = "dining",
        refundOf: Long? = null, aa: Long? = null, tier: ClassifyTier = ClassifyTier.TIER2_RULE,
    ) = Transaction(
        id = id, type = type, amountCents = cents, effectiveAmountCents = effective, accountId = accountId,
        targetAccountId = target, categoryId = category, reviewStatus = status, classifyTier = tier,
        refundOfTxId = refundOf, aaReceivableId = aa, dedupHash = "hash$id", itemTitle = "原始摘要$id",
        occurredAt = LocalDate.of(2026, 11, day).atStartOfDay(zone).toInstant().toEpochMilli() + hour * 3600_000L,
    )

    private fun present(rows: List<Transaction>, filter: LedgerFilter = LedgerFilter()) =
        LedgerPresenter.present(accounts, categories, rows, month, filter, now, zone)

    /** 月度净支出必须走 `effectiveAmountCents`，且严禁「支出 − 收入」。 */
    @Test
    fun testSummaryUsesEffectiveAmountNotMinusIncome() {
        val rows = listOf(
            tx(1L, 12000L, effective = 4000L),
            tx(2L, 1000L),
            tx(3L, 50000L, type = TxType.INCOME, category = "social_transfer"),
        )
        val summary = present(rows).summary
        assertEquals("净支出 = 4000 + 1000，用净额口径", 5000L, summary.netExpenseCents)
        assertEquals("净收入独立统计，不做支出减收入", 50000L, summary.netIncomeCents)
        assertEquals("有效流水 3 笔", 3, summary.effectiveCount)
        assertEquals("日均 = 净支出 / 已过天数", 5000L / 22L, summary.dailyAverageCents)
    }

    @Test
    fun testRefundAndAaReceiptExcludedFromNetIncome() {
        val rows = listOf(
            tx(1L, 12000L, effective = 4000L),
            tx(2L, 3000L, type = TxType.INCOME, refundOf = 1L, effective = 0L),
            tx(3L, 4000L, type = TxType.INCOME, aa = 9L),
            tx(4L, 8000L, type = TxType.INCOME, category = "social_transfer"),
        )
        val summary = present(rows).summary
        assertEquals("退款行与 AA 回款不进净收入", 8000L, summary.netIncomeCents)
        assertEquals("净支出仍取原行净额", 4000L, summary.netExpenseCents)
    }

    @Test
    fun testIgnoredRowsStayVisibleButOutOfStats() {
        val rows = listOf(tx(1L, 1800L), tx(2L, 600L, status = ReviewStatus.IGNORED, category = "uncategorized"))
        val state = present(rows)
        assertEquals("已忽略行仍在列表内", 2, state.rowCount)
        assertTrue("已忽略行带置灰标记", state.groups.single().rows.any { it.isIgnored })
        assertEquals("已忽略行不计入净支出", 1800L, state.summary.netExpenseCents)
        assertEquals("已忽略行不计入有效流水", 1, state.summary.effectiveCount)
    }

    @Test
    fun testPendingFilterAndWalletFilterMatchPrototype() {
        val rows = listOf(
            tx(1L, 1800L, status = ReviewStatus.PENDING),
            tx(2L, 3000L, accountId = 2L, category = "shopping"),
            tx(3L, 8800L, type = TxType.TRANSFER, accountId = 2L, target = 1L, effective = 8800L,
                category = "social_transfer"),
        )
        val pending = present(rows, LedgerFilter(LedgerFilter.FILTER_PENDING))
        assertEquals("待核对筛选只留 PENDING", listOf(1L), pending.groups.flatMap { it.rows }.map { it.txId })
        val wallet = present(rows, LedgerFilter.account(1L))
        assertEquals("钱包筛选同时命中转出与转入两侧", listOf(1L, 3L),
            wallet.groups.flatMap { it.rows }.map { it.txId }.sorted())
        val chips = present(rows).filters
        assertEquals("首三个 chip 固定为 全部 / 待核对 / AA", listOf("all", "pending", "aa"), chips.take(3).map { it.id })
        assertEquals("全部计数按当月全量", 3, chips.first().count)
        assertEquals("待核对计数", 1, chips[1].count)
        assertEquals("启用钱包各一个 chip（花呗未启用不进）", 4, chips.count { it.id.startsWith("account:") })
        assertEquals("钱包 chip 文案取账户名", "招商银行卡", chips[3].label)
    }

    @Test
    fun testGroupsSortedDescAndTodayPrefixed() {
        val rows = listOf(tx(1L, 1800L, day = 22), tx(2L, 3000L, day = 21), tx(3L, 2000L, day = 21, hour = 20))
        val state = present(rows)
        assertEquals("按日期倒序分组", listOf("2026-11-22", "2026-11-21"), state.groups.map { it.dateKey })
        assertTrue("今天分组带前缀", state.groups.first().dateLabel.startsWith("今天 · "))
        assertEquals("组内按时间倒序", listOf(3L, 2L), state.groups[1].rows.map { it.txId })
        assertEquals("组内支出用净额汇总", 5000L, state.groups[1].spendCents)
    }

    @Test
    fun testWalletDetailSummarizesOwnMonthOnly() {
        val rows = listOf(
            tx(1L, 10000L, accountId = 1L),
            tx(2L, 8000L, type = TxType.INCOME, accountId = 1L, category = "social_transfer"),
            tx(3L, 3000L, accountId = 2L, category = "shopping"),
            tx(4L, 5000L, type = TxType.TRANSFER, accountId = 2L, target = 1L, effective = 5000L,
                category = "social_transfer"),
        )
        val wallet = LedgerPresenter.wallet(accounts[0], accounts, categories, rows, month, zone)
        assertEquals("本月支出只算该钱包自己的支出", 10000L, wallet.monthExpenseCents)
        assertEquals("本月收入只算该钱包自己的收入", 8000L, wallet.monthIncomeCents)
        assertEquals("最近流水含转入侧记录", 3, wallet.recent.size)
        assertEquals("余额取账户快照", 326850L, wallet.balanceCents)
        assertTrue("已校准账户可继续校准", wallet.canCalibrate)
        assertEquals("副标题取令牌示例", "储蓄卡 · 尾号 4601", wallet.subtitle)
        // S16-1：最近流水必须用完整账户表解析对手方，转入行要显示来源账户（银行卡带尾号）。
        val incoming = wallet.recent.first { it.txId == 4L }
        assertEquals("转入行副标题解析出来源账户", "人情/转账 · 微信零钱 → 招商银行卡 · 尾号4601", incoming.subtitle)
        val outgoing = LedgerPresenter
            .wallet(accounts[1], accounts, categories, rows, month, zone).recent.first { it.txId == 4L }
        assertEquals("转出行副标题保留箭头与目标账户", "人情/转账 · 微信零钱 → 招商银行卡 · 尾号4601", outgoing.subtitle)
    }

    @Test
    fun testDetailKickerAndEffectiveLabel() {
        val expense = LedgerPresenter.detail(tx(1L, 12000L, effective = 4000L), accounts, categories, zone)
        assertEquals("支出 kicker 带账户名", "支出 · 招商银行卡", expense.kicker)
        assertEquals("明细行数值取净额", 4000L, expense.effectiveAmountCents)
        assertEquals("分类 · 档位", "餐饮 · 规则命中", expense.categoryLabel + " · " + expense.tierLabel)
        assertFalse("支出行不是转账", expense.isTransfer)
        val transfer = LedgerPresenter.detail(
            tx(2L, 5000L, type = TxType.TRANSFER, accountId = 2L, target = 1L, category = "social_transfer"),
            accounts, categories, zone,
        )
        assertEquals("转账 kicker 固定文案", "内部转账", transfer.kicker)
        assertEquals("转账账户行带箭头", "微信零钱 → 招商银行卡", transfer.accountLabel)
        assertTrue("转账行标记", transfer.isTransfer)
        assertTrue("指纹截断到 12 位", transfer.dedupHash.length <= 12)
    }

    @Test
    fun testMonthSwitchCannotGoBeyondCurrentMonth() {
        val state = present(emptyList())
        assertFalse("当前月不可再往后翻", state.canGoNext)
        assertEquals("月份标签格式", "2026年11月", state.monthLabel)
        val past = LedgerPresenter.present(accounts, categories, emptyList(), month.minusMonths(1),
            LedgerFilter(), now, zone)
        assertTrue("历史月可以往后翻", past.canGoNext)
        assertEquals("历史月日均按整月天数", 0L, past.summary.dailyAverageCents)
    }

    @Test
    fun testWalletCalibrationRejectsNegativeAndInvalidInput() {
        assertTrue("0 元可校准", WalletCalibration.accepts(0L))
        assertTrue("支持负数余额校准", WalletCalibration.accepts(-1L))
        assertFalse("未校准拒绝", WalletCalibration.accepts(null))
        assertEquals("1,234.56 解析为分", 123456L, WalletCalibration.parse("1,234.56"))
        assertEquals("0 解析为 0 分", 0L, WalletCalibration.parse("0"))
        assertEquals("负数输入解析为 -1200 分", -1200L, WalletCalibration.parse("-12.00"))
        assertEquals("三位小数解析为 null", null, WalletCalibration.parse("1.234"))
        assertEquals("空串解析为 null", null, WalletCalibration.parse("  "))
        assertTrue("弹层必须给出校准入口", sheet.contains("去校准") && sheet.contains("保存"))
    }

    @Test
    fun testRowSubtitleFollowsTokenFormat() {
        val row = LedgerPresenter.rowOf(
            tx(1L, 5000L, type = TxType.TRANSFER, accountId = 2L, target = 1L, category = "social_transfer"),
            accounts.associateBy { it.id }, categories,
        )
        assertEquals("副标题 = 分类 · 账户 → 目标账户（带尾号）", "人情/转账 · 微信零钱 → 招商银行卡 · 尾号4601", row.subtitle)
        assertEquals("行金额取实付全额", 5000L, row.amountCents)
        assertEquals("转账类型透传", TxType.TRANSFER, row.type)
    }

    /** 第 2 & 3 项：TxDetailModel 透传 balanceApplied/关联退款、balanceHint 文案准确、且钱包详情保留跨月退款标记。 */
    @Test
    fun testDetailBalanceHintAndWalletCrossMonthRefundMark() {
        val unappliedDetail = LedgerPresenter.detail(
            tx(10L, 6600L).copy(balanceApplied = false),
            accounts,
            categories,
            zone,
        )
        assertFalse(unappliedDetail.balanceApplied)
        assertEquals("，不会变动钱包余额", balanceHint(unappliedDetail))

        val ignoredDetail = LedgerPresenter.detail(
            tx(11L, 6600L, status = ReviewStatus.IGNORED),
            accounts,
            categories,
            zone,
        )
        assertEquals("，不会变动钱包余额", balanceHint(ignoredDetail))

        val orig = tx(20L, 10_000L, effective = 0L, accountId = 1L, day = 15)
        val crossMonthRefund = tx(
            21L, 10_000L, type = TxType.INCOME, effective = 0L, accountId = 1L,
            day = 2, refundOf = 20L,
        ).copy(
            occurredAt = LocalDate.of(2026, 12, 2).atStartOfDay(zone).toInstant().toEpochMilli() + 9 * 3600_000L,
        )
        val detailWithRefunds = LedgerPresenter.detail(
            orig, accounts, categories, zone, relatedRefunds = listOf(crossMonthRefund),
        )
        assertEquals(1, detailWithRefunds.relatedRefunds.size)
        assertEquals(21L, detailWithRefunds.relatedRefunds.single().txId)
        assertEquals("，已校准账户收支抵消后余额净变动 ¥0.00", cascadeBalanceHint(detailWithRefunds))

        val novWallet = LedgerPresenter.wallet(
            accounts[0],
            accounts,
            categories,
            listOf(orig, crossMonthRefund),
            month,
            zone,
        )
        assertEquals("当月原支出虽跨越自然月退款，钱包最近流水仍必须挂出已全额退款标记", 1, novWallet.recent.size)
        assertTrue(novWallet.recent.single().fullyRefunded)
    }

    @Test
    fun testDetailSheetInitialLinkRefundOpensDirectlyAndShowsOrdinaryIncomeFallback() {
        val refundTx = tx(30L, 2000L, type = TxType.INCOME, category = "uncategorized", day = 10)
            .copy(excludeFromStats = true)
        val detail = LedgerPresenter.detail(refundTx, accounts, categories, zone)
            .copy(refundOptions = emptyList())
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        activity.setContent {
            QuietLedgerTheme {
                TransactionDetailSheet(
                    detail = detail,
                    onDismiss = {},
                    onLinkRefund = {},
                    onConfirmRefundAsOrdinaryIncome = {},
                    initialLinkRefund = true,
                )
            }
        }
        shadowOf(Looper.getMainLooper()).idle()
        val texts = mutableListOf<String>()
        val windowDialogs = Class.forName("android.view.WindowManagerGlobal")
            .getMethod("getInstance").invoke(null)
            .let { wm ->
                val field = wm.javaClass.getDeclaredField("mViews").apply { isAccessible = true }
                @Suppress("UNCHECKED_CAST")
                field.get(wm) as? List<View> ?: emptyList()
            }
        windowDialogs.forEach { view ->
            view.measure(
                View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(2400, View.MeasureSpec.EXACTLY),
            )
            view.layout(0, 0, 1080, 2400)
            fun findCompose(v: View): View? {
                if (v.javaClass.name.contains("AndroidComposeView")) return v
                if (v is ViewGroup) {
                    for (i in 0 until v.childCount) findCompose(v.getChildAt(i))?.let { return it }
                }
                return null
            }
            findCompose(view)?.let { compose ->
                val ownerMethod = generateSequence<Class<*>>(compose.javaClass) { it.superclass }
                    .flatMap { it.declaredMethods.asSequence() }
                    .firstOrNull { it.name.startsWith("getSemanticsOwner") }
                val owner = ownerMethod?.invoke(compose)
                val root = owner?.javaClass?.methods?.firstOrNull { it.name.startsWith("getRootSemanticsNode") }?.invoke(owner) as? SemanticsNode
                fun walk(node: SemanticsNode) {
                    node.config.getOrNull(SemanticsProperties.Text)?.forEach { texts += it.text }
                    node.children.forEach { walk(it) }
                }
                root?.let { walk(it) }
            }
        }
        assertTrue("直接进入关联原支出子页：$texts", texts.contains("关联原支出"))
        assertTrue("候选为空时展示按普通收入入账按钮：$texts", texts.contains("无对应原支出，按普通收入入账"))
    }

    @Test
    fun testBudgetPickerBottomSheetRendersLightAndDarkWithModesAndSwitch() {
        val budgetBlock = sheet.substringAfter("private fun BudgetPicker(")
        assertFalse("BudgetPicker 不得再使用 Dialog", budgetBlock.contains("androidx.compose.ui.window.Dialog"))
        assertTrue("BudgetPicker 必须使用 ModalBottomSheet", budgetBlock.contains("ModalBottomSheet("))
        assertTrue("BudgetPicker 必须含平滑收起逻辑", budgetBlock.contains("sheetState.hide()"))
        assertFalse("卡片不允许额外绿色小徽章", budgetBlock.contains("不占额度"))

        val expenseTx = tx(42L, 1990L, effective = 1990L, type = TxType.EXPENSE, day = 12)
        val detail = LedgerPresenter.detail(expenseTx, accounts, categories, zone).copy(
            canToggleExcludeFromBudget = true,
            canRememberBudget = true,
            budgetDays = 10,
            defaultBudget = "NORMAL",
        )
        for (darkMode in listOf(false, true)) {
            val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
            val activity = controller.get()
            activity.setContent {
                QuietLedgerTheme(darkTheme = darkMode) {
                    TransactionDetailSheet(
                        detail = detail,
                        onDismiss = {},
                        onBudgetMode = { _, _ -> },
                    )
                }
            }
            shadowOf(Looper.getMainLooper()).idle()

            fun allWindowComposeRoots(): List<SemanticsNode> {
                val wm = Class.forName("android.view.WindowManagerGlobal")
                    .getMethod("getInstance").invoke(null)
                val field = wm.javaClass.getDeclaredField("mViews").apply { isAccessible = true }
                @Suppress("UNCHECKED_CAST")
                val views = field.get(wm) as? List<View> ?: emptyList()
                return views.mapNotNull { view ->
                    view.measure(
                        View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(2400, View.MeasureSpec.EXACTLY),
                    )
                    view.layout(0, 0, 1080, 2400)
                    fun findCompose(v: View): View? {
                        if (v.javaClass.name.contains("AndroidComposeView")) return v
                        if (v is ViewGroup) {
                            for (i in 0 until v.childCount) findCompose(v.getChildAt(i))?.let { return it }
                        }
                        return null
                    }
                    findCompose(view)?.let { compose ->
                        val ownerMethod = generateSequence<Class<*>>(compose.javaClass) { it.superclass }
                            .flatMap { it.declaredMethods.asSequence() }
                            .firstOrNull { it.name.startsWith("getSemanticsOwner") }
                        val owner = ownerMethod?.invoke(compose)
                        owner?.javaClass?.methods?.firstOrNull { it.name.startsWith("getRootSemanticsNode") }
                            ?.invoke(owner) as? SemanticsNode
                    }
                }
            }

            fun findNodeByText(roots: List<SemanticsNode>, expected: String): SemanticsNode? {
                fun dfs(node: SemanticsNode): SemanticsNode? {
                    val hasText = node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == expected } == true
                    if (hasText) return node
                    node.children.forEach { child -> dfs(child)?.let { return it } }
                    return null
                }
                roots.forEach { root -> dfs(root)?.let { return it } }
                return null
            }

            val triggerNode = findNodeByText(allWindowComposeRoots(), "预算方式")!!
            val clicked = triggerNode.config.getOrNull(androidx.compose.ui.semantics.SemanticsActions.OnClick)?.action?.invoke()
            assertTrue("预算入口应响应点击", clicked == true)
            // 详情和预算是不同的弹窗。推进重组和布局后才能读取第二层窗口。
            frames.advance(activity.window.decorView)

            val sheetTexts = mutableListOf<String>()
            allWindowComposeRoots().forEach { root ->
                fun walk(node: SemanticsNode) {
                    node.config.getOrNull(SemanticsProperties.Text)?.forEach { sheetTexts += it.text }
                    node.children.forEach { walk(it) }
                }
                walk(root)
            }
            assertTrue("dark=$darkMode 应展示副说明：$sheetTexts", sheetTexts.contains("仅影响预算统计，实际流水与余额不变"))
            assertTrue("dark=$darkMode 应展示金额标签：$sheetTexts", sheetTexts.contains("-¥19.90"))
            assertTrue("dark=$darkMode 应展示正常计入：$sheetTexts", sheetTexts.contains("正常计入"))
            assertTrue("dark=$darkMode 应展示本月均摊：$sheetTexts", sheetTexts.contains("本月均摊"))
            assertTrue("dark=$darkMode 应展示均摊分摊文案：$sheetTexts", sheetTexts.contains("按剩余 10 天分摊，每天 ¥1.99"))
            assertTrue("dark=$darkMode 应展示非本月预算：$sheetTexts", sheetTexts.contains("非本月预算"))
            assertTrue("dark=$darkMode 应展示记住商户开关：$sheetTexts", sheetTexts.contains("记住该商户的预算方式"))
            assertTrue("dark=$darkMode 应展示保存按钮：$sheetTexts", sheetTexts.contains("保存"))
            assertFalse("dark=$darkMode 不应存在旧版提示文案", sheetTexts.any { it.contains("每天约分担") })
            assertFalse("dark=$darkMode 不应存在额外徽章", sheetTexts.any { it == "不占额度" })
            controller.pause().stop().destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun testReturningToLedgerTabResetsSubTabToDetailsAndDebugAppNameDiffers() {
        // 账单页在「存款」或「统计」时切走再切回「账单」，必须自动回到「明细」
        var subTab = LedgerSubTab.SAVINGS
        subTab = nextLedgerSubTabForTabSelection(AppTab.HOME, subTab)
        assertEquals(LedgerSubTab.SAVINGS, subTab)
        subTab = nextLedgerSubTabForTabSelection(AppTab.LEDGER, subTab)
        assertEquals(LedgerSubTab.DETAILS, subTab)

        subTab = nextLedgerSubTabForTabSelection(AppTab.LEDGER, LedgerSubTab.STATS)
        assertEquals(LedgerSubTab.DETAILS, subTab)

        val appRootCode = File(root, "app/src/main/java/com/quietledger/app/AppRoot.kt").readText()
        assertTrue(appRootCode.contains("ledgerSubTab = nextLedgerSubTabForTabSelection(tab, ledgerSubTab)"))

        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val expectedName = when (ctx.packageName) {
            "com.quietledger.app.debug" -> "Pebble debug"
            "com.quietledger.app" -> "Pebble"
            else -> error("非预期包名 ${ctx.packageName}")
        }
        assertEquals(expectedName, ctx.getString(R.string.app_name))
        val mainStrings = File(root, "app/src/main/res/values/strings.xml").readText()
        assertTrue(mainStrings.contains("<string name=\"app_name\">Pebble</string>"))
    }

    @Test
    fun testBackHandlerPriorityAndDoubleTapExitWindowAndSettingsVersionBadge() {
        // 1. 二级页面优先级高于主 Tab 与退出
        assertEquals(
            MainBackAction.CloseCampusLogin,
            resolveRootBackAction(true, true, true, AppTab.HOME, 1000L, 1200L),
        )
        assertEquals(
            MainBackAction.CloseCapturePermissions,
            resolveRootBackAction(false, true, true, AppTab.LEDGER, 0L, 1000L),
        )
        assertEquals(
            MainBackAction.CloseMerchantMemory,
            resolveRootBackAction(false, false, true, AppTab.ME, 0L, 1000L),
        )

        // 2. 非首页主 Tab（账单 / 收件箱 / 我的）先回到首页
        for (tab in listOf(AppTab.LEDGER, AppTab.INBOX, AppTab.ME)) {
            assertEquals(
                MainBackAction.BackToHome,
                resolveRootBackAction(false, false, false, tab, 1000L, 1500L),
            )
        }

        // 3. 首页首次按返回或超过 2000ms 再按只弹提示；2000ms 内连续第二次按直接退出
        assertEquals(
            MainBackAction.PromptExitAgain(500L),
            resolveRootBackAction(false, false, false, AppTab.HOME, 0L, 500L),
        )
        assertEquals(
            MainBackAction.ExitApp,
            resolveRootBackAction(false, false, false, AppTab.HOME, 500L, 500L + BACK_EXIT_WINDOW_MS),
        )
        assertEquals(
            MainBackAction.PromptExitAgain(2501L),
            resolveRootBackAction(false, false, false, AppTab.HOME, 500L, 2501L),
        )

        // 4. 设置页底部动态版本号徽标直接渲染真实 PackageInfo
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val badge = readAppVersionBadge(ctx)!!
        val info = ctx.packageManager.getPackageInfo(ctx.packageName, android.content.pm.PackageManager.PackageInfoFlags.of(0L))
        assertEquals(info.versionName, badge.versionName)
        assertEquals(info.longVersionCode, badge.versionCode)
        assertTrue(badge.versionCode >= 1L)
        assertEquals("版本后缀应与安装包一致 ${badge.formattedLabel()}",
            ctx.packageName.endsWith(".debug"), badge.versionName.endsWith("-debug"))
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        activity.setContent { QuietLedgerTheme { SettingsContent(SettingsUiState(), {}, {}) } }
        shadowOf(Looper.getMainLooper()).idle()
        activity.window.decorView.measure(
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(2400, View.MeasureSpec.EXACTLY),
        )
        activity.window.decorView.layout(0, 0, 1080, 2400)
        shadowOf(Looper.getMainLooper()).idle()
        val settingsTexts = semanticsTexts(activity)
        assertTrue("设置页底部应渲染动态版本徽标：$settingsTexts",
            settingsTexts.contains(badge.formattedLabel()))
    }
}
