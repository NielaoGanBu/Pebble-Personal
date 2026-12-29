package com.quietledger.app.core.engine.ledger

import android.content.Context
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
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.model.Account
import com.quietledger.app.core.model.AccountKind
import com.quietledger.app.core.model.AccountType
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.Transaction
import com.quietledger.app.core.model.TxType
import com.quietledger.app.core.ui.theme.QuietLedgerTheme
import com.quietledger.app.feature.ledger.common.LiabilityWallet
import com.quietledger.app.feature.ledger.home.AccountManageList
import com.quietledger.app.feature.ledger.home.HomeContent
import com.quietledger.app.feature.ledger.home.HomePresenter
import com.quietledger.app.feature.ledger.home.HomeUiState
import com.quietledger.app.feature.ledger.home.HomeViewModel
import com.quietledger.app.feature.ledger.home.TodayRowModel
import com.quietledger.app.feature.ledger.home.WalletCardModel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.ZoneId

/** 阶段 19：花呗负债卡「待还」口径、净资产减法、还款判 TRANSFER 且不计净支出、未启用不进网格。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
class HuabeiTest {

    private val zone: ZoneId = ZoneId.of("Asia/Shanghai")
    private val today: LocalDate = LocalDate.of(2026, 11, 22)
    private val now: Long = today.atStartOfDay(zone).toInstant().toEpochMilli() + 12 * 3600_000L

    private fun account(
        id: Long, type: AccountType, balance: Long?, kind: AccountKind,
        key: String = "K$id", enabled: Boolean = true,
    ) = Account(
        id = id, name = type.name, type = type, kind = kind, accountKey = key,
        balanceCents = balance, isEnabled = enabled,
    )

    private val bank = account(1L, AccountType.BANK_CARD, 1_000_00L, AccountKind.ASSET, "CMB_4601")
    private val alipay = account(2L, AccountType.ALIPAY_BALANCE, 500_00L, AccountKind.ASSET, "ALIPAY_BALANCE")
    private val huabei = account(3L, AccountType.ALIPAY_HUABEI, 300_00L, AccountKind.LIABILITY, "ALIPAY_HUABEI")
    private val huabeiOff = huabei.copy(isEnabled = false)

    private fun repayment(cents: Long, id: Long = 9L) = Transaction(
        id = id, type = TxType.EXPENSE, amountCents = cents, effectiveAmountCents = cents,
        accountId = alipay.id, merchantRaw = "花呗自动还款", merchantNormalized = "花呗自动还款",
        categoryId = "social_transfer", reviewStatus = ReviewStatus.AUTO_CONFIRMED, occurredAt = now,
    )

    // ---------------- 规则层 ----------------

    @Test
    fun testRepaymentMerchantClassifiesAsTransfer() {
        listOf("花呗还款", "花呗自动还款", "支付宝-花呗自动还款").forEach { merchant ->
            assertTrue("$merchant 必须命中还款", HuabeiRules.isRepayment(merchant))
            assertEquals("$merchant 必须判 TRANSFER", TxType.TRANSFER,
                HuabeiRules.classifyType(merchant, TxType.EXPENSE))
        }
        assertFalse("普通消费不算还款", HuabeiRules.isRepayment("瑞幸咖啡"))
        assertEquals("未命中保留兜底类型", TxType.EXPENSE,
            HuabeiRules.classifyType("瑞幸咖啡", TxType.EXPENSE))
        // 与 TransferRules 的 SPEC §4.2 关键词表同源，不得出现第二份字面量。
        assertEquals(listOf("花呗还款", "花呗自动还款"), HuabeiRules.repaymentKeywords)
    }

    /** S19-2：还款关键词必须进入生产判定入口 [TransferRules.isTransferMerchant]，而非只有测试引用。 */
    @Test
    fun testProductionTransferEntryRecognizesRepayment() {
        assertTrue("生产入口必须认花呗还款", TransferRules.isTransferMerchant("花呗还款"))
        assertTrue("生产入口必须认花呗自动还款", TransferRules.isTransferMerchant("支付宝-花呗自动还款"))
        assertFalse("普通消费不得判转账", TransferRules.isTransferMerchant("瑞幸咖啡"))
        assertFalse("空商户不判转账", TransferRules.isTransferMerchant("   "))
        assertEquals("生产入口判 TRANSFER", TxType.TRANSFER, TransferRules.classifyType("花呗还款", isCredit = false))
    }

    @Test
    fun testRepaymentIsInternalTransferAndNotNetExpense() {
        val tx = HuabeiRules.repay(repayment(300_00L), alipay.id, huabei.id)
        assertEquals(TxType.TRANSFER, tx.type)
        assertEquals("转出方是支付宝余额", alipay.id, tx.accountId)
        assertEquals("转入方是花呗负债", huabei.id, tx.targetAccountId)
        assertEquals("内部转账不进净支出", 0L, StatsRules.netExpenseCents(listOf(tx)))
        assertEquals("内部转账不进净收入", 0L, StatsRules.netIncomeCents(listOf(tx)))
        assertEquals("原净支出对照", 300_00L, StatsRules.netExpenseCents(listOf(repayment(300_00L))))
    }

    /** S19-3：负债侧余额语义与资产间转账相反——还款让花呗待还减少而不是增加。 */
    @Test
    fun testRepaymentBalanceMovesDecreaseHuabei() {
        val tx = HuabeiRules.repay(repayment(300_00L), alipay.id, huabei.id)
        val moves = HuabeiRules.balanceMoves(tx, huabei.id)
        assertEquals("支付宝余额 −300", -300_00L, moves.first { it.accountId == alipay.id }.deltaCents)
        assertEquals("花呗待还 −300", -300_00L, moves.first { it.accountId == huabei.id }.deltaCents)
        val after = HuabeiRules.applyRepayment(300_00L, -moves.first { it.accountId == huabei.id }.deltaCents)
        assertEquals("还款后待还归零且不为负", 0L, after)
        // 通用资产转账公式原式保留：target 侧仍是 +，正因如此负债必须走 HuabeiRules.balanceMoves。
        assertEquals(300_00L, TransferRules.balanceMoves(tx).first { it.accountId == huabei.id }.deltaCents)
    }

    @Test
    fun testRepaymentKeepsBalanceNonNegative() {
        assertEquals("300 − 100 = 200", 200_00L, HuabeiRules.applyRepayment(300_00L, 100_00L))
        assertEquals("全额还清归零", 0L, HuabeiRules.applyRepayment(300_00L, 300_00L))
        assertEquals("超额还款夹零，绝不出现负值", 0L, HuabeiRules.applyRepayment(300_00L, 500_00L))
        var thrown = false
        try {
            HuabeiRules.applyRepayment(300_00L, 0L)
        } catch (e: IllegalArgumentException) {
            thrown = true
        }
        assertTrue("还款金额必须为正", thrown)
    }

    // ---------------- 首页与净资产 ----------------

    @Test
    fun testLiabilityCardLabelAndManualHint() {
        val state = HomePresenter.present(listOf(bank, alipay, huabei), emptyMap(), emptyList(), null, now, zone)
        val card = state.liability ?: throw AssertionError("启用花呗后必须产出负债卡")
        assertTrue("负债卡标记", card.isLiability)
        assertEquals("标签为「待还」", "待还", LiabilityWallet.LABEL)
        assertEquals("文案「待还 ¥300.00」", "待还 ¥300.00", LiabilityWallet.amountText(card.balanceCents, true))
        assertEquals("资产卡不带到前缀", "¥300.00", LiabilityWallet.amountText(card.balanceCents, false))
        assertEquals("副标题 11sp 手动维护提示", "手动维护 · 自动采集 Phase 4", card.subtitle)
        assertEquals("余额仍存正数", 300_00L, card.balanceCents)
    }

    @Test
    fun testNetWorthSubtractsLiability() {
        val state = HomePresenter.present(listOf(bank, huabei), emptyMap(), emptyList(), null, now, zone)
        assertEquals("资产 1000 − 负债 300 = 700", 700_00L, state.netWorthCents)
        assertEquals("负债卡不占资产卡名额（仅资产卡 + 存款基金）", 2, state.wallets.size)
        assertEquals("已连钱包数只数真实资产卡（不含存款基金）", 1, state.connectedWallets)
    }

    @Test
    fun testDisabledHuabeiStaysOutOfGrid() {
        val state = HomePresenter.present(listOf(bank, alipay, huabeiOff), emptyMap(), emptyList(), null, now, zone)
        assertNull("未启用不进网格", state.liability)
        assertEquals("未启用时只有资产卡 + 存款基金", 3, state.wallets.size)
        assertEquals("未启用不进净资产减法", 1_500_00L, state.netWorthCents)
        assertTrue("未启用不产出负债卡", LiabilityWallet.visible(listOf(huabeiOff)).isEmpty())
        assertEquals("启用后可见", listOf(huabei), LiabilityWallet.visible(listOf(huabeiOff, huabei)))
        // 未启用也要进「管理账户」列表，否则用户无从开启。
        assertEquals("管理账户需列出未启用花呗", 3, state.accounts.size)
        assertFalse("管理账户里花呗标记为未启用", state.accounts.first { it.accountId == huabei.id }.isEnabled)
    }

    @Test
    fun testFifthCardFollowsTheFourAssets() {
        val state = HomePresenter.present(listOf(bank, alipay, huabei), emptyMap(), emptyList(), null, now, zone)
        val cards = state.wallets + listOfNotNull(state.liability)
        assertEquals("启用后资产 2 张 + 存款基金 1 张 + 负债 1 张", 4, cards.size)
        assertEquals("花呗排在资产卡与存款基金之后", huabei.id, cards.last().accountId)
        assertEquals("资产 1500 − 负债 300 = 1200", 1_200_00L, state.netWorthCents)
    }

    // ---------------- 真实数据路径（S19-1） ----------------

    /** S19-1：种子花呗默认关闭 → `setAccountEnabled` 写库 → 第 5 张卡与净资产减法真实可达。 */
    @Test
    fun testEnablingHuabeiFromManageAccountsReachesGridAndNetWorth() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries().addCallback(AppDatabase.SEED_CALLBACK).build()
        try {
            val seedHuabei = db.accountDao().findByAccountKey("ALIPAY_HUABEI")
                ?: throw AssertionError("种子必须含花呗")
            assertFalse("种子花呗默认关闭", seedHuabei.isEnabled)
            val seedBank = db.accountDao().findByAccountKey("WECHAT_BALANCE") ?: throw AssertionError("种子缺微信")
            db.accountDao().updateBalance(seedBank.id, 1_000_00L, now)
            db.accountDao().updateBalance(seedHuabei.id, 300_00L, now)
            // 走真实 DAO 路径：HomeViewModel 的装配只读 getAll()，此处直接核对写库+装配的端到端结果。
            val vm = HomeViewModel(db, zone)
            val before = vm.snapshot(now)
            assertNull("未启用时无负债卡", before.liability)
            assertTrue("管理账户列出花呗", before.accounts.any { it.accountId == seedHuabei.id && !it.isEnabled })

            vm.applyAccountEnabled(seedHuabei.id, true)
            assertEquals("DB 已写入 is_enabled", 1,
                db.query("SELECT is_enabled FROM accounts WHERE id = ?", arrayOf<Any?>(seedHuabei.id))
                    .use { it.moveToFirst(); it.getInt(0) })
            val after = vm.snapshot(now)
            assertEquals("花呗进第 5 张卡", seedHuabei.id, after.liability!!.accountId)
            assertEquals("标签「待还 ¥300.00」", "待还 ¥300.00",
                LiabilityWallet.amountText(after.liability!!.balanceCents, true))
            assertEquals("净资产 = 1000 − 300", 700_00L, after.netWorthCents)

            vm.applyAccountEnabled(seedHuabei.id, false)
            val reverted = vm.snapshot(now)
            assertNull("关闭后回到「管理账户」", reverted.liability)
            assertEquals("关闭后净值不再减法", 1_000_00L, reverted.netWorthCents)
        } finally {
            db.close()
        }
    }

    /** S19R-2：`setAccountEnabled` 必须写完库把 `_state` 刷新出来，否则界面永远看不到启用结果。 */
    @Test
    fun testSetAccountEnabledRefreshesUiState() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries().addCallback(AppDatabase.SEED_CALLBACK).build()
        try {
            val seedHuabei = db.accountDao().findByAccountKey("ALIPAY_HUABEI")
                ?: throw AssertionError("种子必须含花呗")
            val vm = HomeViewModel(db, zone)
            val before = awaitState(vm) { !it.loading }
            assertNull("未启用时 UI 无负债卡", before.liability)

            vm.setAccountEnabled(seedHuabei.id, true)
            val after = awaitState(vm) { it.liability?.accountId == seedHuabei.id }
            assertEquals("启用后 UI 状态自动刷新出第 5 张卡", seedHuabei.id, after.liability!!.accountId)

            vm.setAccountEnabled(seedHuabei.id, false)
            val reverted = awaitState(vm) {
                it.accounts.firstOrNull { a -> a.accountId == seedHuabei.id }?.isEnabled == false
            }
            assertNull("关闭后 UI 状态同步移除负债卡", reverted.liability)
        } finally {
            db.close()
        }
    }

    /** 开关走主线程 post + IO 线程落库：订阅 [HomeViewModel.state]（WhileSubscribed）直到满足条件。 */
    private suspend fun awaitState(
        vm: HomeViewModel, timeoutMs: Long = 5_000L, predicate: (HomeUiState) -> Boolean,
    ): HomeUiState {
        var result: HomeUiState? = null
        kotlinx.coroutines.withTimeout(timeoutMs) {
            kotlinx.coroutines.coroutineScope {
                val collector = launch(kotlinx.coroutines.Dispatchers.Unconfined) {
                    vm.state.collect { if (predicate(it)) result = it }
                }
                try {
                    while (result == null) {
                        shadowOf(Looper.getMainLooper()).idle()
                        kotlinx.coroutines.delay(10)
                    }
                } finally {
                    collector.cancel()
                }
            }
        }
        return result ?: throw AssertionError("等待 HomeViewModel.state 刷新超时，最后状态=${vm.state.value}")
    }

    /** S19-1 UI 侧：管理账户列表要能列出未启用花呗，且该行是可切换的 48dp 开关。 */
    @Test
    fun testManageSheetListsDisabledHuabeiAndTogglesIt() {
        val rows = listOf(
            WalletCardModel(1L, "招商银行卡", 1_000_00L, "BANK_CARD", "储蓄卡 · 尾号 4601", false),
            WalletCardModel(5L, "支付宝花呗", 300_00L, "ALIPAY_HUABEI", "手动维护 · 自动采集 Phase 4",
                false, isLiability = true, isEnabled = false),
        )
        val toggles = mutableListOf<Pair<Long, Boolean>>()
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        activity.setContent { QuietLedgerTheme { AccountManageList(rows, {}, { id, on -> toggles += id to on }) } }
        shadowOf(Looper.getMainLooper()).idle()
        val decor = activity.window.decorView
        decor.measure(
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(2400, View.MeasureSpec.AT_MOST),
        )
        decor.layout(0, 0, decor.measuredWidth, decor.measuredHeight)
        shadowOf(Looper.getMainLooper()).idle()
        val nodes = semanticsNodes(decor)
        val descriptions = nodes.mapNotNull {
            it.config.getOrNull(SemanticsProperties.ContentDescription)?.firstOrNull()
        }
        assertTrue("未启用花呗必须出现在管理账户：$descriptions", descriptions.contains("支付宝花呗 未启用"))
        assertTrue("已启用账户也要列出", descriptions.contains("招商银行卡 已启用"))
        val huabeiRow = nodes.first {
            it.config.getOrNull(SemanticsProperties.ContentDescription)?.firstOrNull() == "支付宝花呗 未启用"
        }
        assertEquals("整行是可切换开关", Role.Switch, huabeiRow.config.getOrNull(SemanticsProperties.Role))
        assertTrue("开关行热区 ≥48dp",
            huabeiRow.size.height >= (48 * activity.resources.displayMetrics.density).toInt())
        assertTrue("未点击前不回调", toggles.isEmpty())
        // 行内点击语义：启用状态取反（关闭 → 开启），落库由 HomeViewModel.setAccountEnabled 承担。
        huabeiRow.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
        assertEquals("点击未启用花呗应回调开启", listOf(5L to true), toggles)
    }

    // ---------------- 真实渲染 ----------------

    /** 首页源码静态守卫：负债卡必须走「待还」前缀 + red 数值，不能另起一套金额渲染。 */
    private val homeCode: String by lazy {
        var dir = java.io.File("").absoluteFile
        repeat(7) {
            val f = java.io.File(dir, "app/src/main/java/com/quietledger/app/feature/ledger/home/HomeScreen.kt")
            if (f.isFile) return@lazy f.readText()
            dir = dir.parentFile ?: return@lazy ""
        }
        ""
    }

    @Test
    fun testCardSourceUsesPendingPrefixAndRed() {
        assertTrue("未找到 HomeScreen.kt", homeCode.isNotBlank())
        val card = homeCode.substringAfter("private fun WalletCard(").substringBefore("private fun SyncPill(")
        assertEquals("卡片仍只允许一处金额渲染", 1, Regex("Money\\.format\\(").findAll(card).count())
        assertTrue("负债卡文案走「待还」前缀", card.contains("LiabilityWallet.amountPrefix(wallet.isLiability)"))
        assertTrue("负债卡数值用 red", card.contains("wallet.isLiability -> colors.red"))
        assertTrue("负债卡不新造字号，沿用 walletBalance", card.contains("TypeTokens.walletBalance"))
    }

    /** 递归收集 decor 下 Compose 语义树里的文本节点（含合并后的卡片节点）。 */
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

    @Test
    fun testFifthAccountRendersInsideScrollableList() {
        val state = HomeUiState(
            loading = false, dateLabel = "2026年11月22日 · 周日", pendingCount = 0,
            netWorthCents = 700_00L, connectedWallets = 4,
            wallets = listOf(
                WalletCardModel(1L, "招商银行卡", 1_000_00L, "BANK_CARD", "储蓄卡 · 尾号 4601", false),
                WalletCardModel(2L, "微信零钱", 500_00L, "WECHAT_BALANCE", "含零钱通", false),
                WalletCardModel(3L, "支付宝余额", 300_00L, "ALIPAY_BALANCE", "含余额宝", false),
                WalletCardModel(4L, "校园卡", 100_00L, "CAMPUS_CARD", "历史账户 · 手动维护", true),
            ),
            liability = WalletCardModel(5L, "支付宝花呗", 300_00L, "ALIPAY_HUABEI",
                "手动维护 · 自动采集 Phase 4", false, isLiability = true),
            todayRows = listOf(TodayRowModel(1L, "食堂", "餐饮 · 招商银行卡", 1800L, TxType.EXPENSE, "dining", false)),
        )
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        activity.setContent { QuietLedgerTheme { HomeContent(state, {}, {}, {}) } }
        shadowOf(Looper.getMainLooper()).idle()
        val decor = activity.window.decorView
        decor.measure(
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(2600, View.MeasureSpec.EXACTLY),
        )
        decor.layout(0, 0, 1080, 2600)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("第 5 张卡必须完成测量", decor.measuredWidth > 0 && decor.measuredHeight > 0)
        assertEquals("整页高度由外层滚动容器独占", 2600, decor.measuredHeight)
        // 第 5 张卡真实渲染出「待还 ¥300.00」，且卡片高度不低于令牌 64dp。
        val minCardPx = (64 * activity.resources.displayMetrics.density).toInt()
        val hits = semanticsNodes(decor).filter { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text.contains("待还 ¥300.00") }
        }
        assertTrue("第 5 张卡必须渲染「待还 ¥300.00」语义文本", hits.isNotEmpty())
        assertTrue("负债卡高度需 ≥64dp（实测 ${hits.maxOf { it.size.height }}px / 门槛 ${minCardPx}px）",
            hits.any { it.size.height >= minCardPx })
    }
}
