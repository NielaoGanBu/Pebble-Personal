package com.quietledger.app.feature.ledger

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.QuietLedgerApp
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.engine.ledger.StatsRules
import com.quietledger.app.core.engine.notify.CmbParser
import com.quietledger.app.core.engine.notify.NotificationPayload
import com.quietledger.app.core.engine.notify.PackageWhitelist
import com.quietledger.app.core.engine.wechat.WeChatBillParser
import com.quietledger.app.core.model.Account
import com.quietledger.app.core.model.AccountKind
import com.quietledger.app.core.model.AccountType
import com.quietledger.app.core.model.BudgetConfig
import com.quietledger.app.core.model.LedgerZone
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.Transaction
import com.quietledger.app.core.model.TxType
import com.quietledger.app.core.work.EveningReviewReminderPolicy
import com.quietledger.app.feature.capture.LedgerCaptureBridge
import com.quietledger.app.feature.capture.accessibility.WeChatAccessibilityHandler
import com.quietledger.app.feature.capture.accessibility.WeChatNavNavigator
import com.quietledger.app.feature.ledger.ledger.LedgerPresenter
import com.quietledger.app.feature.widget.LedgerWidgetSnapshot
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDateTime
import java.time.YearMonth

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Iteration5FeatureAndGuardTest {

    private lateinit var db: AppDatabase
    private val zone = LedgerZone.current

    private fun ts(year: Int, month: Int, day: Int, hour: Int, minute: Int): Long =
        LocalDateTime.of(year, month, day, hour, minute).atZone(zone).toInstant().toEpochMilli()

    @Before
    fun setUp() {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(ctx, AppDatabase::class.java)
            .allowMainThreadQueries()
            .addCallback(AppDatabase.SEED_CALLBACK)
            .build()
        val rulesJson = ctx.assets.open(QuietLedgerApp.RULES_ASSET).bufferedReader().use { it.readText() }
        LedgerCaptureBridge.installRules(rulesJson)
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun weixinPayFullChatPageIsCompletelyBlocked() = runBlocking {
        val now = ts(2026, 11, 29, 18, 5)
        val weixinPayChatTexts = listOf(
            "Weixin Pay",
            "记账日报",
            "11月已支出¥312.45",
            "18:03",
            "闻枫",
            "使用餘額支付",
            "¥6.00",
            "支付成功，對方已收款",
            "我的帳單",
            "付款服務",
        )
        assertFalse(WeChatBillParser.looksLikeBillPage(weixinPayChatTexts))
        assertFalse(WeChatNavNavigator.isBillPage(weixinPayChatTexts, now))
        assertEquals(
            0,
            WeChatAccessibilityHandler().handleScreen(db, weixinPayChatTexts, now, now - 1_000L, isScrolled = false),
        )
        assertEquals(0, db.transactionDao().count())
    }

    @Test
    fun cmbParserMatchesConnectorAndCurrencyVariants() {
        val now = ts(2026, 11, 29, 12, 0)
        val variant1 = CmbParser.parse(
            NotificationPayload(
                packageName = PackageWhitelist.CMB,
                title = "交易提醒",
                text = "您尾号为4601的储蓄卡发生消费扣款RMB 88.50元，商户：美团外卖",
                postTime = now,
            ),
        )
        assertEquals(1, variant1.size)
        assertEquals("4601", variant1[0].cardLast4)
        assertEquals(8_850L, variant1[0].amountCents)

        val variant2 = CmbParser.parse(
            NotificationPayload(
                packageName = PackageWhitelist.CMB,
                title = "动账提醒",
                text = "您账户尾号4601于11月29日在【京东商城】发生快捷支付扣款，CNY 120.00",
                postTime = now + 1_000L,
            ),
        )
        assertEquals(1, variant2.size)
        assertEquals("4601", variant2[0].cardLast4)
        assertEquals(12_000L, variant2[0].amountCents)
        assertEquals("京东商城", variant2[0].merchantRaw)
    }

    @Test
    fun ledgerStatsPureFunctionsMatchStatsRulesAndAggregateSixMonths() {
        val m11 = YearMonth.of(2026, 11)
        val txs = listOf(
            Transaction(
                id = 1L, type = TxType.EXPENSE, amountCents = 10_000L, effectiveAmountCents = 6_000L,
                accountId = 1L, merchantNormalized = "海底捞", categoryId = "dining",
                reviewStatus = ReviewStatus.USER_CONFIRMED, aaReceivableId = 1L, occurredAt = ts(2026, 11, 5, 19, 0),
            ),
            Transaction(
                id = 2L, type = TxType.EXPENSE, amountCents = 5_000L, effectiveAmountCents = 5_000L,
                accountId = 1L, merchantNormalized = "海底捞", categoryId = "dining",
                reviewStatus = ReviewStatus.AUTO_CONFIRMED, occurredAt = ts(2026, 11, 6, 12, 0),
            ),
            Transaction(
                id = 3L, type = TxType.EXPENSE, amountCents = 4_000L, effectiveAmountCents = 4_000L,
                accountId = 1L, merchantNormalized = "地铁", categoryId = "transport",
                reviewStatus = ReviewStatus.AUTO_CONFIRMED, occurredAt = ts(2026, 11, 7, 8, 0),
            ),
            Transaction(
                id = 4L, type = TxType.TRANSFER, amountCents = 20_000L, effectiveAmountCents = 0L,
                accountId = 1L, targetAccountId = 2L, categoryId = "social_transfer",
                reviewStatus = ReviewStatus.AUTO_CONFIRMED, occurredAt = ts(2026, 11, 8, 9, 0),
            ),
            Transaction(
                id = 5L, type = TxType.INCOME, amountCents = 4_000L, effectiveAmountCents = 0L,
                accountId = 1L, refundOfTxId = 1L, categoryId = "dining",
                reviewStatus = ReviewStatus.AUTO_CONFIRMED, occurredAt = ts(2026, 11, 9, 10, 0),
            ),
        )
        val categories = mapOf("dining" to "餐饮", "transport" to "交通", "social_transfer" to "转账")
        val breakdown = LedgerPresenter.categoryBreakdown(txs, categories)
        assertEquals(2, breakdown.size)
        assertEquals(StatsRules.netExpenseCents(txs), breakdown.sumOf { it.amountCents })
        assertEquals("dining", breakdown[0].categoryId)
        assertEquals(11_000L, breakdown[0].amountCents)
        assertEquals("海底捞", breakdown[0].topMerchant)
        assertEquals(2, breakdown[0].txCount)

        val sixBars = LedgerPresenter.sixMonthBars(
            m11,
            mapOf("2026-09" to 10_000L, "2026-10" to 20_000L, "2026-11" to 15_000L),
        )
        assertEquals(6, sixBars.size)
        assertTrue(sixBars.last().isCurrent)
        assertEquals(-25f, sixBars.last().momChangePercent!!, 0.1f)
    }

    @Test
    fun eveningReminderDelayAndWidgetSnapshotComputeCorrectly() {
        // 21:29 -> 1 分钟后（60_000ms）
        val beforeReminder = ts(2026, 11, 29, 21, 29)
        assertEquals(60_000L, EveningReviewReminderPolicy.nextTriggerDelayMillis(beforeReminder, zone))

        // 21:31 -> 次日 21:30（23小时59分钟）
        val afterReminder = ts(2026, 11, 29, 21, 31)
        assertEquals((23 * 60L + 59) * 60_000L, EveningReviewReminderPolicy.nextTriggerDelayMillis(afterReminder, zone))

        val now = ts(2026, 11, 29, 14, 0)
        val accounts = listOf(
            Account(1L, "招行", AccountType.BANK_CARD, AccountKind.ASSET, "CMB_4601", balanceCents = 100_000L),
            Account(2L, "微信", AccountType.WECHAT_BALANCE, AccountKind.ASSET, "WECHAT_BALANCE", balanceCents = 50_000L),
        )
        val budgets = listOf(BudgetConfig("2026-11", monthlyLimitCents = 300_000L, fixedReserveCents = 100_000L, updatedAt = now))
        val monthTxs = listOf(
            Transaction(
                id = 1L, type = TxType.EXPENSE, amountCents = 40_000L, effectiveAmountCents = 40_000L,
                accountId = 1L, categoryId = "dining", reviewStatus = ReviewStatus.PENDING,
                occurredAt = ts(2026, 11, 28, 12, 0),
            ),
        )
        val snap = LedgerWidgetSnapshot.compute(accounts, budgets, monthTxs, pendingCount = 1, nowMillis = now, zone = zone)
        assertTrue(snap.hasBudget)
        assertEquals(150_000L, snap.netWorthCents)
        assertEquals(1, snap.pendingCount)
        assertEquals(20, snap.usedPercent)
        assertTrue(snap.quotaDisplayCents > 0L)
    }
}
