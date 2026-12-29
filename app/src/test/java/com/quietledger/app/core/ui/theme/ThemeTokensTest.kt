package com.quietledger.app.core.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 主题令牌守卫：解析冻结的 design/ui_tokens.json 逐项比对，并静态扫描禁用特效。 */
class ThemeTokensTest {
    private val root: File by lazy { locateRoot() }
    private val raw: String by lazy { File(root, "design/ui_tokens.json").readText() }
    private val sources: List<File> by lazy {
        File(root, "app/src/main/java/com/quietledger/app/core/ui/theme").walkTopDown()
            .filter { it.isFile && it.extension == "kt" }.toList()
    }
    private val tintBlock: String by lazy { block("\"accountTints\": {", "\"chipTints\": {") }

    private fun locateRoot(): File {
        var dir: File? = File("").absoluteFile
        repeat(6) {
            if (dir != null && File(dir, "design/ui_tokens.json").isFile) return dir
            dir = dir?.parentFile
        }
        throw AssertionError("未找到 design/ui_tokens.json：${File("").absolutePath}")
    }
    private fun hex(v: String) = v.removePrefix("0x").toLong(16)
    private fun block(from: String, to: String): String {
        val start = raw.indexOf(from)
        val end = if (start < 0) -1 else raw.indexOf(to, start)
        assertTrue("无法定界 $from", start >= 0 && end > start)
        return raw.substring(start, end)
    }
    private fun hexes(text: String) = Regex("\"(\\w+)\"\\s*:\\s*\"(0x[0-9A-Fa-f]{8})\"")
        .findAll(text).associate { it.groupValues[1] to hex(it.groupValues[2]) }
    private fun intToken(text: String, key: String): Int {
        val m = Regex("\"$key\":\\s*(\\d+)").find(text)
        assertNotNull("ui_tokens.json 缺 $key", m)
        return m!!.groupValues[1].toInt()
    }
    private fun argb(color: Color): Long = color.toArgb().toLong() and 0xFFFFFFFFL
    private fun tints(mode: String) = Regex("\"([A-Z_]+)\":\\s*\\{([^{}]*)\\}").findAll(tintBlock)
        .mapNotNull { e ->
            Regex("\"$mode\":\\s*\"(0x[0-9A-Fa-f]{8})\"").find(e.groupValues[2])
                ?.let { e.groupValues[1] to hex(it.groupValues[1]) }
        }.toMap()
    private data class Scale(
        val token: String, val size: Int, val weight: Int, val lineHeight: Int, val letterSpacing: Float,
    )
    private fun scale() = Regex(
        "\"token\":\\s*\"(\\w+)\",\\s*\"size\":\\s*(\\d+),\\s*\"weight\":\\s*(\\d+),\\s*" +
            "\"lineHeight\":\\s*(\\d+),\\s*\"letterSpacing\":\\s*(-?\\d+(?:\\.\\d+)?)"
    ).findAll(block("\"scale\": [", "\"rules\": [")).map {
        Scale(it.groupValues[1], it.groupValues[2].toInt(), it.groupValues[3].toInt(),
            it.groupValues[4].toInt(), it.groupValues[5].toFloat())
    }.toList()

    @Test
    fun testColorsMatchFrozenTokens() {
        val expectedLight = mapOf(
            "bgGrouped" to 0xFFF2F2F7L, "bgSecondary" to 0xFFFFFFFFL, "label" to 0xFF1C1C1EL,
            "labelSecondary" to 0xFF545458L, "labelTertiary" to 0xFF6A6A6EL,
            "green" to 0xFF1F7A36L, "red" to 0xFFD70015L, "orange" to 0xFFA84B00L,
            "purple" to 0xFF8944ABL, "blue" to 0xFF0066D6L,
        )
        val expectedDark = mapOf(
            "bgGrouped" to 0xFF000000L, "bgSecondary" to 0xFF1C1C1EL, "label" to 0xFFFFFFFFL,
            "labelSecondary" to 0xFFAEAEB2L, "labelTertiary" to 0xFF98989DL,
            "green" to 0xFF30D158L, "red" to 0xFFFF6961L, "orange" to 0xFFFFB340L,
            "purple" to 0xFFDA8FFFL, "blue" to 0xFF409CFFL,
        )
        assertEquals("light 语义色数量", 17, ColorTokens.light.size)
        assertEquals("dark 语义色数量", 17, ColorTokens.dark.size)
        expectedLight.forEach { (k, v) -> assertEquals("light.$k", v, ColorTokens.light[k]) }
        expectedDark.forEach { (k, v) -> assertEquals("dark.$k", v, ColorTokens.dark[k]) }
        QuietLedgerLightColors.asMap.forEach { (n, c) -> assertEquals("light.$n 解析值", ColorTokens.light[n], argb(c)) }
        QuietLedgerDarkColors.asMap.forEach { (n, c) -> assertEquals("dark.$n 解析值", ColorTokens.dark[n], argb(c)) }
    }

    @Test
    fun testAccountTintsMatchFrozenTokens() {
        assertEquals("账户底色应覆盖 5 个账户", 5, ColorTokens.accountTintsLight.size)
        assertEquals(ColorTokens.accountTintsLight.keys, ColorTokens.accountTintsDark.keys)
        assertEquals("accountTints 必须包含花呗", AccountTints.all.keys, ColorTokens.accountTintsLight.keys)
        assertEquals("花呗前景色应为 red", QuietLedgerLightColors.red, AccountTints.ALIPAY_HUABEI.foreground)
        AccountTints.all.values.forEach { tint ->
            assertEquals("${tint.key} 前景色", ColorTokens.light[tint.foregroundKey], argb(tint.foreground))
            assertEquals("${tint.key} 深色前景色", ColorTokens.dark[tint.foregroundKey], argb(tint.foregroundIn(true)))
        }
        assertEquals("账户图标底色应随模式", ColorTokens.accountTintsDark.getValue("CAMPUS_CARD"),
            argb(AccountTints.CAMPUS_CARD.backgroundIn(true)))
    }

    @Test
    fun testTypographyScaleMatchesFrozenTokens() {
        val entries = scale()
        assertEquals("typography.scale 应含 15 项", 15, entries.size)
        assertEquals("主字号阶梯应为 14 项", 14, entries.count { it.token != "mono" })
        entries.forEach { e ->
            val k = TypeTokens.byToken(e.token)
            assertNotNull("TypeTokens 缺字号 ${e.token}", k)
            assertEquals("${e.token}.size", e.size, k!!.sizeSp)
            assertEquals("${e.token}.weight", e.weight, k.weight)
            assertEquals("${e.token}.lineHeight", e.lineHeight, k.lineHeightSp)
            assertEquals("${e.token}.letterSpacing", e.letterSpacing, k.letterSpacingSp, 0.001f)
        }
        assertEquals("不应多出令牌外字号", entries.map { it.token }.toSet(), TypeTokens.scale.keys)
    }

    @Test
    fun testTypographyHardRules() {
        assertEquals("minFontSize", 11, intToken(raw, "minFontSize"))
        assertEquals("TypeTokens.MIN_FONT_SIZE_SP", 11, TypeTokens.MIN_FONT_SIZE_SP)
        TypeTokens.scale.values.forEach { t ->
            assertTrue("${t.token} 不得小于 11sp", t.sizeSp >= TypeTokens.MIN_FONT_SIZE_SP)
            assertTrue("${t.token} 使用了禁用字重 ${t.weight}", t.weight in TypeTokens.ALLOWED_WEIGHTS)
        }
        assertEquals("正文 400", 400, TypeTokens.body.weight)
        assertEquals("今日可花 700", 700, TypeTokens.overviewValue.weight)
    }

    @Test
    fun testSpacingRadiiAndAccessibilityTokens() {
        val spacing = block("\"semantic\": {", "\"radii\": {")
        val radii = block("\"radii\": {", "\"shadows\": {")
        listOf(
            "cardGap" to 12 to Dimens.cardGap, "touchTargetMin" to 48 to Dimens.touchTargetMin,
            "screenPaddingX" to 16 to Dimens.screenPaddingX,
            "walletCardPaddingX" to 15 to Dimens.walletCardPaddingX,
            "tabBarHeight" to 84 to Dimens.tabBarHeight,
        ).forEach { (s, d) ->
            assertEquals(s.first, s.second, intToken(spacing, s.first))
            assertEquals("Dimens.${s.first}", s.second, d.value.toInt())
        }
        assertEquals("minTouchTarget", 48, intToken(raw, "minTouchTarget"))
        listOf(
            "heroCard" to 26 to Dimens.radiusHeroCard,
            "card" to 20 to Dimens.radiusCard,
            "walletCard" to 22 to Dimens.radiusWalletCard,
            "tabCapsule" to 24 to Dimens.radiusTabCapsule,
            "md" to 10 to Dimens.radiusIcon,
            "sheet" to 24 to Dimens.radiusSheet,
            "pill" to 999 to Dimens.radiusPill,
        ).forEach { (s, d) ->
            assertEquals("Dimens.radius${s.first}", s.second, d.value.toInt())
        }
        assertEquals("Dimens.tabBarTopLine", 0.5f, Dimens.tabBarTopLine.value, 0.0001f)
        assertEquals("Dimens.cardElevationLight", 0, Dimens.cardElevationLight.value.toInt())
        assertEquals("Dimens.cardBorderWidth", 1f, Dimens.cardBorderWidth.value, 0.0001f)
        assertEquals("深色卡片描边透明度", 0.08f, ColorTokens.CARD_BORDER_ALPHA_DARK, 0.0001f)
    }

    @Test
    fun testTabularNumbersFeatureIsEnabled() {
        assertEquals("tnum", TABULAR_NUMBERS_FEATURE)
        assertEquals("金额样式必须带 tnum", "tnum", TypeTokens.amount.style.tabularNumbers().fontFeatureSettings)
        assertEquals("金额 17sp", 17, TypeTokens.amount.sizeSp)
        assertEquals("钱包余额 27sp", 27, TypeTokens.walletBalance.sizeSp)
        assertEquals("今日可花 30sp", 30, TypeTokens.overviewValue.sizeSp)
        assertEquals("总净资产 19sp", 19, TypeTokens.netWorth.sizeSp)
    }

    @Test
    fun testThemeSourcesHaveNoGradientOrBlur() {
        assertTrue("未扫描到主题源码", sources.size >= 5)
        val forbidden = listOf("linearGradient", "radialGradient", "sweepGradient", "Modifier.blur", "RenderEffect")
        sources.forEach { file ->
            val text = file.readText()
            forbidden.forEach { token -> assertTrue("${file.name} 出现禁用特效 $token", !text.contains(token)) }
        }
    }

    @Test
    fun testNoDuplicateDeclarationsInThemePackage() {
        // 剥掉扩展接收者前缀（`fun AccountTint.tint` → `tint`），避免误判重复声明。
        val names = sources.flatMap { file ->
            Regex("^(?:val|object|fun|data class|class)\\s+([\\w.]+)", RegexOption.MULTILINE)
                .findAll(file.readText()).map { file.name to it.groupValues[1].substringAfterLast('.') }.toList()
        }
        assertTrue("主题包声明数量异常", names.size >= 10)
        val dup = names.groupBy { it.second }.filterValues { g -> g.map { it.first }.distinct().size > 1 }
        assertTrue("主题包内存在跨文件同名声明：$dup", dup.isEmpty())
    }
}
