package com.quietledger.app.feature.capture

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.entity.TransactionEntity
import com.quietledger.app.core.engine.ledger.AccountRefundRules
import com.quietledger.app.core.engine.ledger.StatsRules
import com.quietledger.app.feature.ledger.ledger.ReceivedRefund
import com.quietledger.app.feature.ledger.ledger.TxRemovalLedger
import com.quietledger.app.feature.inbox.InboxPresenter
import com.quietledger.app.core.engine.notify.CmbParser
import com.quietledger.app.core.engine.notify.JdFinanceParser
import com.quietledger.app.core.engine.notify.NotificationPayload
import com.quietledger.app.core.engine.notify.NotificationRouter
import com.quietledger.app.core.engine.notify.NotifyEvent
import com.quietledger.app.core.engine.notify.PackageWhitelist
import com.quietledger.app.core.engine.payment.PayChannel
import com.quietledger.app.core.engine.payment.PaymentIntent
import com.quietledger.app.core.engine.payment.PaymentKind
import com.quietledger.app.core.engine.wechat.WeChatBillRow
import com.quietledger.app.core.model.Account
import com.quietledger.app.core.model.CaptureSource
import com.quietledger.app.core.model.LedgerZone
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.Transaction
import com.quietledger.app.core.model.TxType
import com.quietledger.app.core.engine.cmb.CmbBillRow
import com.quietledger.app.core.model.DedupHash
import com.quietledger.app.feature.capture.review.CmbBillWriter
import com.quietledger.app.feature.capture.accessibility.WeChatAccessibilityCoordinator
import com.quietledger.app.feature.ledger.common.RefundFolding
import com.quietledger.app.feature.ledger.ledger.LedgerFilter
import com.quietledger.app.feature.ledger.ledger.LedgerPresenter
import java.time.LocalDateTime
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 退款识别：招行退款通知、京东金融退款通知、微信账单页退款行 / 「已全额退款」标记。
 * 样本为按通知格式编写的虚构案例；断言落在退款行、原支出净额与账户余额上，并验证三个来源报同一笔退款只冲一次。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AccountRefundTest {

    private lateinit var db: AppDatabase
    private lateinit var rulesJson: String
    private val zone = LedgerZone.DEFAULT

    @Before
    fun setUp() {
        val context: Context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .addCallback(AppDatabase.SEED_CALLBACK)
            .build()
        rulesJson = context.assets.open("rules/categories_v1.json").bufferedReader().use { it.readText() }
        runBlocking {
            db.accountDao().upsertAccount(
                com.quietledger.app.core.database.entity.AccountEntity(
                    name = "招商银行卡",
                    type = com.quietledger.app.core.model.AccountType.BANK_CARD,
                    kind = com.quietledger.app.core.model.AccountKind.ASSET,
                    accountKey = "CMB_4601",
                    bankName = "招商银行",
                    cardLast4 = "4601",
                ),
            )
            listOf("ALIPAY_BALANCE", "NEU_CAMPUS").forEach { key ->
                db.accountDao().findByAccountKey(key)?.let { db.accountDao().setEnabled(it.id, true) }
            }
        }
        db.openHelper.writableDatabase.execSQL("UPDATE accounts SET balance_cents = 100000 WHERE account_key = 'CMB_4601'")
        db.openHelper.writableDatabase.execSQL("UPDATE accounts SET balance_cents = 10000 WHERE account_key = 'WECHAT_BALANCE'")
    }

    @After
    fun tearDown() = db.close()

    private fun ts(day: Int, hour: Int, min: Int, sec: Int = 0): Long =
        LocalDateTime.of(2026, 12, day, hour, min, sec).atZone(zone).toInstant().toEpochMilli()

    private suspend fun balance(key: String): Long? = db.accountDao().findByAccountKey(key)?.balanceCents
    private suspend fun all(): List<TransactionEntity> = db.transactionDao().findBetween(0L, Long.MAX_VALUE)
    private suspend fun refunds(): List<TransactionEntity> = all().filter { it.type == TxType.INCOME && it.refundOfTxId != null }

    private fun cmb(text: String, at: Long) = NotificationPayload(packageName = PackageWhitelist.CMB, title = "招商银行", text = text, postTime = at)
    private fun jd(title: String, text: String, at: Long) =
        NotificationPayload(packageName = PackageWhitelist.JD_FINANCE, title = title, text = text, postTime = at)

    private suspend fun cmbDebit(cents: Long, at: Long): Long {
        val out = CmbCaptureCoordinator.record(db, NotifyEvent.CmbDebit("4601", cents, "", at, PackageWhitelist.CMB), rulesJson)
        return out.transactionId!!
    }

    private suspend fun wechatPay(cents: Long, title: String, at: Long): Long = LedgerCaptureBridge.persistPaymentInto(
        db, PaymentIntent(PayChannel.WECHAT, PaymentKind.PAYMENT, cents, title, "", at, PackageWhitelist.WECHAT, CaptureSource.WECHAT_A11Y),
    )

    // ---------- 解析 ----------

    @Test
    fun cmbRefundSample_isParsedAsRefund_notDebitNorCredit() {
        val p = cmb("您账户4601于12月09日18:23在网银在线退款18.52元", ts(9, 18, 23))
        val refunds = CmbParser.parseRefunds(p)
        assertEquals(1, refunds.size)
        assertEquals("4601", refunds[0].cardLast4)
        assertEquals(1852L, refunds[0].amountCents)
        assertEquals("网银在线", refunds[0].merchantRaw)
        assertTrue(CmbParser.parse(p).isEmpty())
        assertTrue(CmbParser.parseCredits(p).isEmpty())
        // 同组扣款样本仍按扣款解析，不被退款分支吞掉。
        val debit = cmb("您账户4601于12月09日18:23在网银在线快捷支付18.52元", ts(9, 18, 23))
        assertEquals(1852L, CmbParser.parse(debit).single().amountCents)
        assertTrue(CmbParser.parseRefunds(debit).isEmpty())
        assertTrue(CmbParser.parseRefunds(cmb("您账户4601退款申请已受理，退款18.52元", ts(9, 18, 23))).isEmpty())
    }

    @Test
    fun jdFinanceSamples_refundCarriesChannel_paymentOnlyGivesSignal() {
        val wx = JdFinanceParser.parse(jd("退款成功通知", "您使用【微信】支付的订单于2026年12月09日退款23.60元，查看详情", ts(9, 18, 35)))
            as NotifyEvent.JdFinanceRefund
        assertEquals("微信", wx.channel)
        assertNull(wx.cardLast4)
        assertEquals(2360L, wx.amountCents)
        val card = JdFinanceParser.parse(
            jd("退款成功通知", "您使用【招商银行储蓄卡(4601)】支付的订单于2026年12月09日退款18.52元，查看详情", ts(9, 18, 23)),
        ) as NotifyEvent.JdFinanceRefund
        assertEquals("4601", card.cardLast4)
        val pay = JdFinanceParser.parse(jd("你有支付信息待确认", "2026年12月09日通过【微信】支付23.60元", ts(9, 18, 35)))
        assertTrue(pay is NotifyEvent.EcommerceSignal)
        assertNull(JdFinanceParser.parse(jd("新消息", "你有一条新消息", ts(9, 18, 35))))
        assertTrue(PackageWhitelist.isAllowed(PackageWhitelist.JD_FINANCE))
        assertTrue(NotificationRouter.routeAll(jd("退款成功通知", "您使用【微信】支付的订单于2026年12月09日退款23.60元", ts(9, 18, 35)))
            .single() is NotifyEvent.JdFinanceRefund)
    }

    @Test
    fun merchantsRelated_stripsRefundWords() {
        assertTrue(AccountRefundRules.merchantsRelated("京东", "京东商城平台商户-退款"))
        assertTrue(!AccountRefundRules.merchantsRelated("美团", "京东商城平台商户-退款"))
        assertTrue(!AccountRefundRules.merchantsRelated("", "京东"))
    }

    @Test
    fun pick_withoutMerchantEvidence_requiresExactAmount() {
        val at = ts(9, 18, 30)
        val big = Transaction(id = 1, type = TxType.EXPENSE, amountCents = 5000, effectiveAmountCents = 5000, accountId = 1,
            reviewStatus = ReviewStatus.AUTO_CONFIRMED, occurredAt = ts(9, 12, 0))
        // 部分退款且无商户佐证：不猜。
        assertTrue(AccountRefundRules.pick(1, 1000, at, "", listOf(big), emptyMap(), 7 * 86_400_000L) is AccountRefundRules.Pick.None)
        // 有商户佐证时允许部分退款。
        val jdBig = big.copy(merchantRaw = "京东")
        assertTrue(AccountRefundRules.pick(1, 1000, at, "京东", listOf(jdBig), emptyMap(), 7 * 86_400_000L) is AccountRefundRules.Pick.Linked)
        // 两笔同额原支出：不猜。
        val other = big.copy(id = 2, amountCents = 1000, effectiveAmountCents = 1000)
        val third = big.copy(id = 3, amountCents = 1000, effectiveAmountCents = 1000)
        assertTrue(AccountRefundRules.pick(1, 1000, at, "", listOf(other, third), emptyMap(), 7 * 86_400_000L) is AccountRefundRules.Pick.Ambiguous)
        // 退款不能配到之后发生的支出。
        val later = big.copy(id = 4, amountCents = 1000, effectiveAmountCents = 1000, occurredAt = ts(9, 20, 0))
        assertTrue(AccountRefundRules.pick(1, 1000, at, "", listOf(later), emptyMap(), 7 * 86_400_000L) is AccountRefundRules.Pick.None)
    }

    // ---------- 落库 ----------

    @Test
    fun cmbRefund_offsetsCardDebit_andJdFinanceDuplicateIsIgnored() = runBlocking {
        val originId = cmbDebit(1852, ts(9, 18, 23, 5))
        assertEquals(100000L - 1852L, balance("CMB_4601"))

        val refund = CmbParser.parseRefunds(cmb("您账户4601于12月09日18:23在网银在线退款18.52元", ts(9, 18, 23, 40))).single()
        val r1 = CmbCaptureCoordinator.recordRefund(db, refund)
        assertTrue(r1 is AccountRefundLedger.Result.Linked)
        assertEquals(0L, db.transactionDao().findById(originId)!!.effectiveAmountCents)
        assertEquals(100000L, balance("CMB_4601"))
        val row = refunds().single()
        assertEquals(originId, row.refundOfTxId)
        assertTrue(row.balanceApplied)

        // 京东金融对同一笔退款的通知：识别为重复，不再冲、不再加余额。
        val jdRefund = JdFinanceParser.parse(
            jd("退款成功通知", "您使用【招商银行储蓄卡(4601)】支付的订单于2026年12月09日退款18.52元，查看详情", ts(9, 18, 23, 50)),
        ) as NotifyEvent.JdFinanceRefund
        assertTrue(JdFinanceRefundCoordinator.record(db, jdRefund) is AccountRefundLedger.Result.Duplicate)
        assertEquals(1, refunds().size)
        assertEquals(100000L, balance("CMB_4601"))

        // 同一条通知重推：同样不重复。
        assertTrue(CmbCaptureCoordinator.recordRefund(db, refund) is AccountRefundLedger.Result.Duplicate)
        assertEquals(1, refunds().size)
    }

    @Test
    fun jdRefundUsesNamedBankAndSkipsAmbiguousSuffix() = runBlocking {
        val home = com.quietledger.app.feature.ledger.home.HomeViewModel(db, zone)
        val other = home.addManualBankCardInTx("工资卡", "平安银行", "4601").accountId!!
        cmbDebit(1852, ts(9, 18, 23, 5))
        val refund = NotifyEvent.JdFinanceRefund("储蓄卡(4601)", "4601", 1852, ts(9, 18, 23, 40), PackageWhitelist.JD_FINANCE)
        assertTrue(JdFinanceRefundCoordinator.record(db, refund) is AccountRefundLedger.Result.Unmatched)
        assertEquals(98148L, balance("CMB_4601"))
        val named = refund.copy(channel = "招商银行储蓄卡(4601)")
        assertTrue(JdFinanceRefundCoordinator.record(db, named) is AccountRefundLedger.Result.Linked)
        assertEquals(100000L, balance("CMB_4601"))
        assertEquals(0L, db.accountDao().findById(other)!!.balanceCents)
    }

    @Test
    fun cmbRefund_withoutOrigin_leavesBalanceAlone() = runBlocking {
        val refund = NotifyEvent.CmbRefund("4601", 2000, "网银在线", ts(9, 18, 0), PackageWhitelist.CMB)
        assertTrue(CmbCaptureCoordinator.recordRefund(db, refund) is AccountRefundLedger.Result.Unmatched)
        assertTrue(refunds().isEmpty())
        assertEquals(100000L, balance("CMB_4601"))
    }

    @Test
    fun cmbRefund_sixteenDaysAfterExpense_linksOriginWithinMonthWindow() = runBlocking {
        val originId = cmbDebit(56840, ts(3, 9, 40, 0))
        val refund = CmbParser.parseRefunds(
            cmb("您账户4601于12月19日15:06在支付宝退款568.40元", ts(19, 15, 6, 0)),
        ).single()
        assertEquals("支付宝", refund.merchantRaw)
        assertEquals(56840L, refund.amountCents)
        val result = CmbCaptureCoordinator.recordRefund(db, refund)
        assertTrue("16天前原支出应在30天窗口内自动关联：$result", result is AccountRefundLedger.Result.Linked)
        assertEquals(originId, (result as AccountRefundLedger.Result.Linked).originId)
        assertEquals(0L, db.transactionDao().findById(originId)!!.effectiveAmountCents)
        assertEquals(100000L, balance("CMB_4601"))
    }

    @Test
    fun incomeWithoutRefundWord_canManuallyLinkExactAmountExpenseWithin30Days() = runBlocking {
        val originId = cmbDebit(56840, ts(3, 9, 40, 0))
        val differentAmountOrigin = cmbDebit(50000, ts(4, 9, 40, 0))
        val cmbId = db.accountDao().findByAccountKey("CMB_4601")!!.id
        val incomeId = db.transactionDao().insert(
            TransactionEntity(
                type = TxType.INCOME,
                amountCents = 56840L,
                effectiveAmountCents = 56840L,
                accountId = cmbId,
                merchantRaw = "消费",
                merchantNormalized = "消费",
                categoryId = "uncategorized",
                reviewStatus = ReviewStatus.PENDING,
                dedupHash = "manual_link_56840",
                occurredAt = ts(19, 15, 6, 0),
                createdAt = ts(19, 15, 6, 0),
            ),
        )
        val income = db.transactionDao().findById(incomeId)!!
        assertTrue(!ReceivedRefund.eligible(income))
        assertTrue(ReceivedRefund.canLinkManually(income))
        // 默认调用仍只给显式退款行返回候选；显式允许无退款字样时严格按同额匹配（不误配 500 元的「消费」）。
        assertTrue(ReceivedRefund.options(db, income).isEmpty())
        val manualOptions = ReceivedRefund.options(db, income, allowWithoutRefundWord = true)
        assertEquals(listOf(originId), manualOptions.map { it.originId })
        assertTrue(manualOptions.none { it.originId == differentAmountOrigin })
        assertTrue(ReceivedRefund.link(db, incomeId, manualOptions.single()))
        assertEquals(originId, db.transactionDao().findById(incomeId)!!.refundOfTxId)
        assertEquals(0L, db.transactionDao().findById(originId)!!.effectiveAmountCents)
    }

    @Test
    fun jdFinanceWechatRefund_offsetsWechatPayment_thenBillPageDoesNotDoubleCount() = runBlocking {
        val originId = wechatPay(2360, "京东", ts(9, 18, 35, 10))
        assertEquals(10000L - 2360L, balance("WECHAT_BALANCE"))

        val jdRefund = JdFinanceParser.parse(
            jd("退款成功通知", "您使用【微信】支付的订单于2026年12月09日退款23.60元，查看详情", ts(9, 18, 35, 36)),
        ) as NotifyEvent.JdFinanceRefund
        assertTrue(JdFinanceRefundCoordinator.record(db, jdRefund) is AccountRefundLedger.Result.Linked)
        assertEquals(0L, db.transactionDao().findById(originId)!!.effectiveAmountCents)
        assertEquals(10000L, balance("WECHAT_BALANCE"))

        // 用户随后打开微信账单页：退款行 + 原支出「已全額退款」标记都不应再冲一次。
        WeChatAccessibilityCoordinator.handleBillRows(
            db,
            listOf(
                WeChatBillRow("京东商城平台商户-退款", PaymentKind.REFUND, 2360, ts(9, 18, 35)),
                WeChatBillRow("京东", PaymentKind.PAYMENT, 2360, ts(9, 18, 35), refunded = true),
            ),
            ts(9, 19, 0),
        )
        assertEquals(1, refunds().size)
        assertEquals(10000L, balance("WECHAT_BALANCE"))
    }

    @Test
    fun billPageRefundRow_withLongerMerchantName_offsetsOrigin() = runBlocking {
        // 模拟退款跨过整分，平台显示的两条记录仅有一条应更新净支出。
        val originId = wechatPay(1827, "京东", ts(6, 11, 32, 54))
        WeChatAccessibilityCoordinator.handleBillRows(
            db,
            listOf(
                WeChatBillRow("京东商城平台商户-退款", PaymentKind.REFUND, 1827, ts(6, 11, 33)),
                WeChatBillRow("京东", PaymentKind.PAYMENT, 1827, ts(6, 11, 32), refunded = true),
            ),
            ts(7, 10, 41),
        )
        assertEquals(0L, db.transactionDao().findById(originId)!!.effectiveAmountCents)
        assertEquals(originId, refunds().single().refundOfTxId)
        assertEquals(10000L, balance("WECHAT_BALANCE"))
    }

    @Test
    fun billPageRefundedMarkAlone_offsetsExistingOriginOnce() = runBlocking {
        val originId = wechatPay(1827, "京东", ts(6, 11, 32, 54))
        val rows = listOf(WeChatBillRow("京东", PaymentKind.PAYMENT, 1827, ts(6, 11, 32), refunded = true))
        WeChatAccessibilityCoordinator.handleBillRows(db, rows, ts(7, 10, 41))
        WeChatAccessibilityCoordinator.handleBillRows(db, rows, ts(9, 18, 30))
        assertEquals(0L, db.transactionDao().findById(originId)!!.effectiveAmountCents)
        assertEquals(1, refunds().size)
        assertEquals(10000L, balance("WECHAT_BALANCE"))
    }

    // ---------- 列表展示 ----------

    @Test
    fun ledgerList_foldsRefundRowIntoStruckOrigin_andStatsIgnoreBoth() = runBlocking {
        val refundedId = wechatPay(1827, "京东", ts(6, 11, 32, 54))
        val partialId = wechatPay(3000, "美团外卖", ts(8, 12, 0))
        val keptId = wechatPay(1570, "转账-转给示例小柚", ts(9, 11, 36))
        WeChatAccessibilityCoordinator.handleBillRows(
            db, listOf(WeChatBillRow("京东商城平台商户-退款", PaymentKind.REFUND, 1827, ts(6, 11, 33))), ts(7, 10, 41),
        )
        WeChatAccessibilityCoordinator.handleBillRows(
            db, listOf(WeChatBillRow("美团外卖-退款", PaymentKind.REFUND, 500, ts(8, 13, 0))), ts(9, 18, 25),
        )
        val accounts = db.accountDao().getAll().map {
            Account(id = it.id, name = it.name, type = it.type, kind = it.kind, accountKey = it.accountKey,
                bankName = it.bankName, cardLast4 = it.cardLast4, balanceCents = it.balanceCents, isEnabled = it.isEnabled)
        }
        val categories = db.accountDao().getCategories().associate { it.id to it.name }
        val txs = all().map(SingleSourceLedger::toDomain)
        val state = LedgerPresenter.present(accounts, categories, txs, java.time.YearMonth.of(2026, 12), LedgerFilter(),
            ts(9, 20, 0), zone)
        val rows = state.groups.flatMap { it.rows }
        // 两条退款行不单独成行，列表只剩三笔支出。
        assertEquals(setOf(refundedId, partialId, keptId), rows.map { it.txId }.toSet())
        assertEquals(3, state.filters.first { it.id == LedgerFilter.FILTER_ALL }.count)
        val struck = rows.single { it.txId == refundedId }
        assertTrue(struck.fullyRefunded)
        assertNull(struck.partialRefundText)
        assertEquals("已退 ¥5.00", rows.single { it.txId == partialId }.partialRefundText)
        assertTrue(!rows.single { it.txId == keptId }.fullyRefunded)
        // 全额退款那笔支出与它的退款都不计：净支出 = 30 - 5 + 15.70，净收入 0。
        assertEquals(2500L + 1570L, state.summary.netExpenseCents)
        assertEquals(0L, state.summary.netIncomeCents)
        // 微信余额：三笔支出扣掉、两笔退款加回。
        assertEquals(10000L - 1827L - 3000L - 1570L + 1827L + 500L, balance("WECHAT_BALANCE"))
    }

    @Test
    fun refundFolding_keepsRefundRowWhenOriginIsOutsideTheList() {
        val origin = Transaction(id = 1, type = TxType.EXPENSE, amountCents = 1000, effectiveAmountCents = 1000, accountId = 2,
            occurredAt = ts(1, 12, 0))
        val refund = Transaction(id = 2, type = TxType.INCOME, amountCents = 1000, effectiveAmountCents = 0, accountId = 2,
            refundOfTxId = 1, occurredAt = ts(3, 12, 0))
        assertEquals(listOf(refund), RefundFolding.visible(listOf(refund)))
        assertEquals(listOf(origin), RefundFolding.visible(listOf(origin, refund)))
        assertTrue(RefundFolding.markOf(origin, RefundFolding.refundedByOrigin(listOf(origin, refund)))!!.fullyRefunded)
    }

    // ---------- 招行收支页（银行卡同步） ----------

    private fun query(merchant: String, cents: Long, credit: Boolean, at: Long) = CmbBillRow(
        merchantRaw = merchant, amountCents = cents, isCredit = credit, cardLast4 = "4601", occurredAt = at,
        excludeFromBudget = false, needsManualReview = false,
        dedupHash = DedupHash.txHash(at, cents, (if (credit) "+" else "-") + merchant),
    )

    @Test
    fun crossBorderRefundWithDifference_requiresSelection_andCountsOnlySurplus() = runBlocking {
        val pay = "万事达卡跨境线上支付，DEMOCO*C…"
        val credit = query("万事达卡跨境线上支付退款，DE…", 12456, true, ts(12, 18, 43))
        val rows = listOf(credit, query(pay, 12436, false, ts(9, 16, 42)), query(pay, 12436, false, ts(8, 16, 42)))
        val scan = CmbBillWriter.writeBankRows(db, rows, rulesJson)
        val dao = db.transactionDao()
        // 本用例模拟两笔真实支出，先明确区分相邻日同一时分的订单，再核对退款归属。
        assertEquals(1, scan.conflicts)
        assertEquals(100000L - 12436L + 12456L, balance("CMB_4601"))
        assertEquals(rows[1].dedupHash, dao.reviews().single().dedupHash)
        assertTrue(CmbBillWriter.resolveDuplicate(db, rows[1].dedupHash, null, rulesJson))
        val before = balance("CMB_4601")
        assertEquals(100000L - 12436L * 2 + 12456L, before)
        val income = all().single { it.type == TxType.INCOME }
        val day8 = all().single { it.occurredAt == ts(8, 16, 42) }
        val day9 = all().single { it.occurredAt == ts(9, 16, 42) }
        dao.updateExcludeFromBudget(day9.id, true)
        dao.updateExcludeFromStats(day9.id, true)
        assertEquals(ReviewStatus.PENDING, income.reviewStatus)
        assertTrue(income.excludeFromStats)
        assertNull(income.refundOfTxId)
        val pending = all().map(SingleSourceLedger::toDomain)
        assertEquals(0L, StatsRules.netIncomeCents(pending))
        val card = InboxPresenter.present(emptyList(), emptyList(), pending, emptyList()).cards.single { it.txId == income.id }
        assertEquals("核对退款", card.primaryLabel)
        val options = ReceivedRefund.options(db, income)
        assertEquals(listOf(day9.id, day8.id), options.map { it.originId })
        val option = options.first()
        assertEquals(12436L, option.offsetCents)
        assertEquals(20L, option.incomeCents)
        assertTrue(!ReceivedRefund.link(db, income.id, option.copy(offsetCents = 1L)))
        assertTrue(ReceivedRefund.link(db, income.id, option))
        assertTrue(!ReceivedRefund.link(db, income.id, options.last()))
        CmbBillWriter.writeBankRows(db, rows, rulesJson)
        val refund = refunds().single()
        assertEquals(day9.id, refund.refundOfTxId)
        assertEquals(income.id, refund.id)
        assertEquals(12456L, refund.amountCents)
        assertEquals(20L, refund.effectiveAmountCents)
        assertEquals(day8, dao.findById(day8.id))
        val paid = dao.findById(day9.id)!!
        assertTrue(paid.excludeFromBudget && paid.excludeFromStats)
        assertEquals(0L, paid.effectiveAmountCents)
        val txs = all().map(SingleSourceLedger::toDomain)
        assertEquals(3, txs.size)
        assertEquals(0L, StatsRules.totalIncomeCents(txs))
        assertEquals(20L, StatsRules.netIncomeCents(txs))
        assertEquals(12436L, StatsRules.netExpenseCents(txs))
        assertEquals(before, balance("CMB_4601"))
        TxRemovalLedger.remove(db, refund.id)
        assertEquals(12436L, dao.findById(day9.id)!!.effectiveAmountCents)
        assertEquals(0L, StatsRules.netIncomeCents(all().map(SingleSourceLedger::toDomain)))
        assertEquals(before!! - 12456L, balance("CMB_4601"))
    }

    @Test
    fun bankRefundWrongMerchantOrExcessCannotSilentlyOffsetExpense() = runBlocking {
        val at = ts(9, 16, 42)
        val rows = listOf(
            query("万事达卡跨境线上支付，OTHER", 12456, false, at),
            query("万事达卡跨境线上支付退款，DE…", 12456, true, ts(12, 18, 43)),
            query("本地商场", 2000, false, ts(10, 11, 11)),
            query("本地商场退款", 2050, true, ts(10, 13, 13)),
        )
        CmbBillWriter.writeBankRows(db, rows, rulesJson)
        val credits = all().filter { it.type == TxType.INCOME }
        assertEquals(2, credits.size)
        for (tx in credits) {
            assertNull(tx.refundOfTxId)
            assertEquals(ReviewStatus.PENDING, tx.reviewStatus)
            assertTrue(ReceivedRefund.options(db, tx).isEmpty())
        }
        assertEquals(0L, StatsRules.netIncomeCents(all().map(SingleSourceLedger::toDomain)))
    }

    @Test
    fun explicitExactRefundStillLinksAutomatically() = runBlocking {
        CmbBillWriter.writeBankRows(db, listOf(
            query("本地商场", 2000, false, ts(9, 11, 12)),
            query("本地商场退款", 2000, true, ts(10, 13, 14)),
        ), rulesJson)
        assertEquals(1, refunds().size)
        assertEquals(0L, StatsRules.netIncomeCents(all().map(SingleSourceLedger::toDomain)))
        assertEquals(100000L, balance("CMB_4601"))
    }

    @Test
    fun cmbBillSync_refundRowOffsetsPayment_evenWhenListedBeforeIt() = runBlocking {
        // 模拟收支页（倒序）：先「退 京东商城一示例云杉文具商行( +18.52」，后「示例云杉文具商行(个人独资) -18.52」。
        CmbBillWriter.writeBankRows(
            db,
            listOf(
                query("京东商城一示例云杉文具商行(", 1852, true, ts(9, 18, 23)),
                query("示例云杉文具商行(个人独资)", 1852, false, ts(9, 18, 23)),
            ),
            rulesJson, ts(9, 19, 41),
        )
        val txs = all()
        val origin = txs.single { it.type == TxType.EXPENSE }
        assertEquals(0L, origin.effectiveAmountCents)
        assertEquals(origin.id, refunds().single().refundOfTxId)
        assertTrue(txs.none { it.type == TxType.INCOME && it.refundOfTxId == null })
        assertEquals(100000L, balance("CMB_4601"))
    }

    @Test
    fun cmbBillSync_afterNotificationRefund_doesNotAddIncome() = runBlocking {
        cmbDebit(1852, ts(9, 18, 23, 27))
        CmbCaptureCoordinator.recordRefund(db, NotifyEvent.CmbRefund("4601", 1852, "网银在线", ts(9, 18, 23, 40), PackageWhitelist.CMB))
        assertEquals(100000L, balance("CMB_4601"))
        CmbBillWriter.writeBankRows(
            db,
            listOf(
                query("京东商城一示例云杉文具商行(", 1852, true, ts(9, 18, 23)),
                query("示例云杉文具商行(个人独资)", 1852, false, ts(9, 18, 23)),
            ),
            rulesJson, ts(9, 19, 41),
        )
        assertEquals(1, refunds().size)
        assertTrue(all().none { it.type == TxType.INCOME && it.refundOfTxId == null })
        assertEquals(100000L, balance("CMB_4601"))
    }

    @Test
    fun cmbBillSync_unrelatedSameAmountIncome_staysIncome() = runBlocking {
        CmbBillWriter.writeBankRows(
            db,
            listOf(
                query("美团外卖", 1852, false, ts(9, 12, 0)),
                query("转账-张三", 1852, true, ts(9, 13, 0)),
            ),
            rulesJson, ts(9, 19, 41),
        )
        assertTrue(refunds().isEmpty())
        assertEquals(1852L, all().single { it.type == TxType.EXPENSE }.effectiveAmountCents)
    }

    @Test
    fun sharesMerchantCore_needsFourCharacterOverlap() {
        assertTrue(AccountRefundRules.sharesMerchantCore("京东商城一示例云杉文具商行(", "示例云杉文具商行(个人独资)"))
        assertTrue(!AccountRefundRules.sharesMerchantCore("美团外卖", "转账-张三"))
        assertTrue(!AccountRefundRules.sharesMerchantCore("京东", "京东商城"))
    }

    @Test
    fun receivedRefund_confirmAsOrdinaryIncome_restoresNetIncomeWithoutBalanceOrMemoryMutation() = runBlocking {
        val credit = query("本地商场退款", 2000, true, ts(10, 13, 13))
        CmbBillWriter.writeBankRows(db, listOf(credit), rulesJson)
        val beforeBal = balance("CMB_4601")
        assertEquals(102000L, beforeBal)

        val tx = all().single { it.type == TxType.INCOME }
        assertEquals(ReviewStatus.PENDING, tx.reviewStatus)
        assertTrue(tx.excludeFromStats)
        assertTrue(ReceivedRefund.options(db, tx).isEmpty())
        assertEquals(0L, StatsRules.netIncomeCents(all().map(SingleSourceLedger::toDomain)))
        val memBefore = db.ledgerExtrasDao().findMerchantMemory("本地商场退款")

        // 确认按普通收入入账：置 USER_CONFIRMED、excludeFromStats = false，不动余额与金额，不写记忆
        assertTrue(ReceivedRefund.confirmAsOrdinaryIncome(db, tx.id))
        val updated = db.transactionDao().findById(tx.id)!!
        assertEquals(ReviewStatus.USER_CONFIRMED, updated.reviewStatus)
        assertTrue(!updated.excludeFromStats)
        assertNull(updated.refundOfTxId)
        assertEquals(2000L, updated.amountCents)
        assertEquals(tx.balanceApplied, updated.balanceApplied)
        assertEquals(beforeBal, balance("CMB_4601"))
        assertEquals(memBefore, db.ledgerExtrasDao().findMerchantMemory("本地商场退款"))
        assertEquals(2000L, StatsRules.netIncomeCents(all().map(SingleSourceLedger::toDomain)))

        // 非合格记录拒绝执行
        assertTrue(!ReceivedRefund.confirmAsOrdinaryIncome(db, 999999L))
        val expenseId = cmbDebit(500, ts(10, 14, 0))
        assertTrue(!ReceivedRefund.confirmAsOrdinaryIncome(db, expenseId))
    }

    @Test
    fun inboxSetCategory_onEligibleRefundClearsExcludeFromStatsAndSkipsMemory() = runBlocking {
        val cmb = db.accountDao().findByAccountKey("CMB_4601")!!
        val refundId = db.transactionDao().insert(
            TransactionEntity(
                type = TxType.INCOME, amountCents = 3500L, effectiveAmountCents = 3500L,
                accountId = cmb.id, merchantRaw = "某餐厅退款", merchantNormalized = "某餐厅退款",
                itemTitle = "某餐厅退款", categoryId = "uncategorized", reviewStatus = ReviewStatus.PENDING,
                excludeFromStats = true, dedupHash = "inbox_refund_cat", occurredAt = ts(10, 15, 0), createdAt = ts(10, 15, 0),
            ),
        )
        val tx = db.transactionDao().findById(refundId)!!
        assertTrue(ReceivedRefund.eligible(tx))
        assertTrue(tx.excludeFromStats)

        val inboxVm = com.quietledger.app.feature.inbox.InboxViewModel(db, zone)
        inboxVm.setCategoryInTx(tx.id, "daily", ts(10, 15, 5))

        val after = db.transactionDao().findById(tx.id)!!
        assertEquals(ReviewStatus.USER_CONFIRMED, after.reviewStatus)
        assertEquals("daily", after.categoryId)
        assertTrue(!after.excludeFromStats)
        assertNull(db.ledgerExtrasDao().findMerchantMemory("某餐厅退款"))
        assertEquals(3500L, StatsRules.netIncomeCents(all().map(SingleSourceLedger::toDomain)))
    }

    @Test
    fun receivedRefund_optionsHonorsDirectionToleranceWindow() = runBlocking {
        val cmb = db.accountDao().findByAccountKey("CMB_4601")!!
        val refundAt = ts(10, 12, 0, 0)
        // 秒退/时钟偏差场景：原支出晚于退款 50 秒（在 DIRECTION_TOLERANCE_MS 300s 容差内）
        val nearExpenseId = db.transactionDao().insert(
            TransactionEntity(
                type = TxType.EXPENSE, amountCents = 2500L, effectiveAmountCents = 2500L,
                accountId = cmb.id, merchantRaw = "瑞幸咖啡", merchantNormalized = "瑞幸咖啡",
                itemTitle = "瑞幸咖啡", categoryId = "dining", reviewStatus = ReviewStatus.USER_CONFIRMED,
                dedupHash = "tol_near", occurredAt = refundAt + 50_000L, createdAt = refundAt + 50_000L,
            ),
        )
        // 超出容差的原支出（晚于退款 10 分钟），不得纳入候选
        db.transactionDao().insert(
            TransactionEntity(
                type = TxType.EXPENSE, amountCents = 2500L, effectiveAmountCents = 2500L,
                accountId = cmb.id, merchantRaw = "瑞幸咖啡", merchantNormalized = "瑞幸咖啡",
                itemTitle = "瑞幸咖啡", categoryId = "dining", reviewStatus = ReviewStatus.USER_CONFIRMED,
                dedupHash = "tol_far", occurredAt = refundAt + 600_000L, createdAt = refundAt + 600_000L,
            ),
        )
        val refundId = db.transactionDao().insert(
            TransactionEntity(
                type = TxType.INCOME, amountCents = 2500L, effectiveAmountCents = 2500L,
                accountId = cmb.id, merchantRaw = "瑞幸咖啡退款", merchantNormalized = "瑞幸咖啡退款",
                itemTitle = "瑞幸咖啡退款", categoryId = "dining", reviewStatus = ReviewStatus.PENDING,
                excludeFromStats = true, dedupHash = "tol_refund", occurredAt = refundAt, createdAt = refundAt,
            ),
        )
        val refund = db.transactionDao().findById(refundId)!!
        val options = ReceivedRefund.options(db, refund)
        assertEquals(listOf(nearExpenseId), options.map { it.originId })
        assertTrue(ReceivedRefund.link(db, refundId, options.single()))
    }

    @Test
    fun ledgerVm_openTxSupportsDirectLinkRefundSubPageAndOrdinaryIncomeFallback() = runBlocking {
        val credit = query("电商退款", 1800, true, ts(10, 16, 0))
        CmbBillWriter.writeBankRows(db, listOf(credit), rulesJson)
        val tx = all().single { it.type == TxType.INCOME }

        val ledgerVm = com.quietledger.app.feature.ledger.ledger.LedgerViewModel(db, zone)
        ledgerVm.openTx(tx.id, startInLinkRefund = true)
        kotlinx.coroutines.withTimeout(3_000L) {
            while (ledgerVm.detail.value == null) {
                kotlinx.coroutines.delay(20)
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            }
        }
        val opened = ledgerVm.detail.value as com.quietledger.app.feature.ledger.ledger.LedgerDetail.Tx
        assertTrue(opened.startInLinkRefund)
        assertTrue(opened.model.refundOptions != null)

        var doneMsg: String? = null
        ledgerVm.confirmRefundAsOrdinaryIncome(tx.id) { doneMsg = it }
        kotlinx.coroutines.withTimeout(3_000L) {
            while (doneMsg == null ||
                (ledgerVm.detail.value as? com.quietledger.app.feature.ledger.ledger.LedgerDetail.Tx)?.startInLinkRefund != false
            ) {
                kotlinx.coroutines.delay(20)
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            }
        }
        assertEquals("已按普通收入入账", doneMsg)
        val refreshed = ledgerVm.detail.value as com.quietledger.app.feature.ledger.ledger.LedgerDetail.Tx
        assertTrue(!refreshed.startInLinkRefund)
        assertTrue(!refreshed.model.row.excludeFromStats)
    }

    @Test fun regressionFoldedCmbAddsOnlyFreshLine() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val previous = LedgerCaptureBridge.databaseOrNull()
        LedgerCaptureBridge.install(db)
        val service = org.robolectric.Robolectric.buildService(LedgerNotificationListener::class.java).create()
        service.get().connectForTest()
        try {
            val pkg = PackageWhitelist.CMB
            fun post(at: Long, vararg lines: String) {
                val style = android.app.Notification.InboxStyle()
                lines.forEach { style.addLine(it) }
                val note = android.app.Notification.Builder(ctx, "capture").setWhen(at)
                    .setContentTitle("招商银行").setContentText(lines.last()).setStyle(style).build()
                service.get().onNotificationPosted(android.service.notification.StatusBarNotification(
                    pkg, pkg, 1, pkg, 1, 1, 1, note, android.os.Process.myUserHandle(), at))
            }
            val first = "您尾号4601的账户扣款人民币10.00元"
            val second = "您尾号4601的账户扣款人民币20.00元"
            post(ts(9, 12, 0), first)
            kotlinx.coroutines.withTimeout(5000) { while (all().isEmpty()) kotlinx.coroutines.delay(15) }
            post(ts(9, 12, 3), first, second)
            kotlinx.coroutines.withTimeout(5000) { while (all().none { it.amountCents == 2000L }) kotlinx.coroutines.delay(15) }
            assertEquals(97000L, balance("CMB_4601"))
            assertEquals(2, all().size)
            assertTrue(db.transactionDao().reviews().isEmpty())
        } finally {
            service.destroy()
            LedgerCaptureBridge.uninstall(db)
            previous?.let { LedgerCaptureBridge.install(it) }
        }
    }

    @Test fun regressionTwoIndependentEqualRefunds() = runBlocking {
        val names = listOf("美团", "京东")
        val ids = names.mapIndexed { n, name ->
            CmbCaptureCoordinator.record(db, NotifyEvent.CmbDebit("4601", 1500, name, ts(9, 9 + n, 0), PackageWhitelist.CMB), rulesJson).transactionId!!
        }
        names.forEachIndexed { n, name ->
            CmbCaptureCoordinator.recordRefund(db, NotifyEvent.CmbRefund("4601", 1500, name, ts(9, 12, n * 12), PackageWhitelist.CMB))
        }
        assertEquals(ids.toSet(), refunds().map { it.refundOfTxId }.toSet())
        assertEquals(100000L, balance("CMB_4601"))
    }

    @Test fun regressionWechatRefundBesideTransfer() = runBlocking {
        val id = wechatPay(2000, "京东", ts(9, 8, 0))
        val receipt = WeChatBillRow("转账-来自朋友", PaymentKind.TRANSFER_IN, 2000, ts(9, 11, 0))
        val refund = WeChatBillRow("京东-退款", PaymentKind.REFUND, 2000, ts(9, 11, 1))
        WeChatAccessibilityCoordinator.handleBillRows(db, listOf(receipt), ts(9, 11, 0))
        repeat(2) { WeChatAccessibilityCoordinator.handleBillRows(db, listOf(refund), ts(9, 11, 5)) }
        assertEquals(id, refunds().singleOrNull()?.refundOfTxId)
        assertEquals(receipt.title, db.transactionDao().findByDedupHash(receipt.dedupHash)?.merchantRaw)
        assertEquals(12000L, balance("WECHAT_BALANCE"))
    }

    @Test fun regressionAaFullRefundConfirmation() = runBlocking {
        val id = cmbDebit(10000, ts(9, 9, 0))
        val ledger = com.quietledger.app.feature.ledger.ledger.LedgerViewModel(db, zone)
        assertTrue(ledger.splitAaByHeadcountInTx(id, 2, ts(9, 9, 5)))
        CmbCaptureCoordinator.recordRefund(db, NotifyEvent.CmbRefund("4601", 10000, "", ts(9, 12, 0), PackageWhitelist.CMB))
        val refund = refunds().single()
        assertEquals(90000L, balance("CMB_4601"))
        val inbox = com.quietledger.app.feature.inbox.InboxViewModel(db, zone)
        repeat(2) { inbox.confirmInTx(refund.id) }
        assertEquals(100000L, balance("CMB_4601"))
        assertNull(db.transactionDao().findById(id)!!.aaReceivableId)
        assertEquals(0L, db.transactionDao().findById(id)!!.effectiveAmountCents)
        assertTrue(db.transactionDao().findById(refund.id)!!.balanceApplied)
    }

    @Test fun regressionOrphanRefundCannotNameNextDebit() = runBlocking {
        val event = NotifyEvent.CmbRefund("4601", 2000, "京东", ts(9, 12, 0), PackageWhitelist.CMB)
        CmbCaptureCoordinator.recordRefund(db, event)
        val id = cmbDebit(300, ts(9, 12, 0, 6))
        CmbCaptureCoordinator.recordRefund(db, event)
        assertEquals("", db.transactionDao().findById(id)!!.merchantRaw)
        assertEquals(1, db.transactionDao().reviews().size)
        assertEquals(99700L, balance("CMB_4601"))
    }

    @Test fun regressionDifferentMidnightDates() = runBlocking {
        val csv = "时间,类型,金额,账户,商户,分类,备注\n" +
            listOf("01", "08", "15").joinToString("\n") { "2026-12-$it 00:00,支出,10.00,招商银行4601,浴室充值,日用," }
        val importer = com.quietledger.app.core.backup.CsvBillImporter
        val preview = importer.preview(db, csv)
        val outcome = importer.import(db, csv, rulesJson = rulesJson)
        assertEquals(3, preview.newCount)
        assertEquals(3, outcome.insertedCount)
        assertEquals(0, importer.import(db, csv, rulesJson = rulesJson).insertedCount)
    }

    @Test fun regressionRestoredBankCountsInAssets() = runBlocking {
        val home = com.quietledger.app.feature.ledger.home.HomeViewModel(db, zone)
        val card = db.accountDao().findByAccountKey("CMB_4601")!!
        cmbDebit(1000, ts(9, 9, 0))
        val before = home.snapshot().netWorthCents
        assertTrue(home.deleteBankCardInTx(card.id).removed)
        assertEquals(before - 99000L, home.snapshot().netWorthCents)
        home.applyAccountEnabled(card.id, true)
        assertEquals(before, home.snapshot().netWorthCents)
    }

    @Test fun partialAaRefundCanKeepReceivableAndDoesNotAffectTotalsBeforeConfirmation() = runBlocking {
        val id = CmbCaptureCoordinator.record(db,
            NotifyEvent.CmbDebit("4601", 10000, "京东", ts(9, 9, 0), PackageWhitelist.CMB), rulesJson).transactionId!!
        val ledger = com.quietledger.app.feature.ledger.ledger.LedgerViewModel(db, zone)
        assertTrue(ledger.splitAaByHeadcountInTx(id, 2, ts(9, 9, 5)))
        CmbCaptureCoordinator.recordRefund(db, NotifyEvent.CmbRefund("4601", 2000, "京东", ts(9, 12, 0), PackageWhitelist.CMB))
        val plan = AccountRefundLedger.aaPlan(db, refunds().single())!!
        val pending = all().map(SingleSourceLedger::toDomain)
        assertEquals(10000L, StatsRules.totalExpenseCents(pending))
        assertTrue(RefundFolding.refundedByOrigin(pending).isEmpty())
        assertTrue(plan.canKeep)
        assertTrue(AccountRefundLedger.confirmAaInTx(db, plan, true))
        assertTrue(!AccountRefundLedger.confirmAaInTx(db, plan, true))
        assertEquals(5000L, db.ledgerExtrasDao().findAaReceivable(plan.aaId!!)!!.remainingCents)
        assertEquals(3000L, db.transactionDao().findById(id)!!.effectiveAmountCents)
        assertEquals(92000L, balance("CMB_4601"))
        assertEquals(8000L, StatsRules.totalExpenseCents(all().map(SingleSourceLedger::toDomain)))
    }

    @Test fun aaPaymentReceivedDuringReviewRequiresNewPreviewAndSurvivesFullRefund() = runBlocking {
        val id = cmbDebit(10000, ts(9, 9, 0))
        val ledger = com.quietledger.app.feature.ledger.ledger.LedgerViewModel(db, zone)
        assertTrue(ledger.splitAaByHeadcountInTx(id, 2, ts(9, 9, 5)))
        CmbCaptureCoordinator.recordRefund(db, NotifyEvent.CmbRefund("4601", 10000, "", ts(9, 12, 0), PackageWhitelist.CMB))
        val before = AccountRefundLedger.aaPlan(db, refunds().single())!!
        val payment = WeChatBillRow("转账-来自朋友", PaymentKind.TRANSFER_IN, 5000, ts(9, 10, 0))
        WeChatAccessibilityCoordinator.handleBillRows(db, listOf(payment), ts(9, 10, 1))
        val receipt = db.transactionDao().findByDedupHash(payment.dedupHash)!!
        val pool = before.aaId!!
        if (receipt.aaReceivableId != pool) assertTrue(ledger.linkAaRepaymentInTx(receipt.id, pool))
        assertTrue(!AccountRefundLedger.confirmAaInTx(db, before, false))
        val updated = AccountRefundLedger.aaPlan(db, refunds().single())!!
        assertEquals(5000L, updated.outstandingReturn)
        assertTrue(AccountRefundLedger.confirmAaInTx(db, updated, false))
        assertEquals(5000L, db.transactionDao().sumAaRepaid(pool))
        assertEquals(0L, db.ledgerExtrasDao().findAaReceivable(pool)!!.remainingCents)
        assertEquals(100000L, balance("CMB_4601"))
        assertEquals(15000L, balance("WECHAT_BALANCE"))
    }

    @Test fun lateOriginalExpenseCanResolveHeldRefundExactlyOnce() = runBlocking {
        val event = NotifyEvent.CmbRefund("4601", 2000, "京东", ts(9, 12, 0), PackageWhitelist.CMB)
        CmbCaptureCoordinator.recordRefund(db, event)
        val review = db.transactionDao().reviews().single()
        assertTrue(all().isEmpty())
        val id = cmbDebit(2000, ts(9, 9, 0))
        assertEquals(id, AccountRefundLedger.reviewOptions(db, review).single().originId)
        assertTrue(AccountRefundLedger.resolveReview(db, review.dedupHash, id))
        assertTrue(!AccountRefundLedger.resolveReview(db, review.dedupHash, id))
        assertEquals(id, refunds().single().refundOfTxId)
        assertEquals(0L, db.transactionDao().findById(id)!!.effectiveAmountCents)
        assertEquals(100000L, balance("CMB_4601"))
        assertTrue(db.transactionDao().reviews().isEmpty())
    }

    @Test fun ignoreOrRecordHeldRefundWithoutChangingNetIncome() = runBlocking {
        val event = NotifyEvent.CmbRefund("4601", 2000, "京东", ts(9, 12, 0), PackageWhitelist.CMB)
        CmbCaptureCoordinator.recordRefund(db, event)
        val first = db.transactionDao().reviews().single()
        assertTrue(AccountRefundLedger.dismissReview(db, first.dedupHash))
        CmbCaptureCoordinator.recordRefund(db, event)
        assertTrue(db.transactionDao().reviews().isEmpty())
        assertEquals(100000L, balance("CMB_4601"))
        CmbCaptureCoordinator.recordRefund(db, event.copy(occurredAt = ts(9, 16, 0)))
        val second = db.transactionDao().reviews().single()
        assertTrue(AccountRefundLedger.resolveReview(db, second.dedupHash, null))
        assertEquals(102000L, balance("CMB_4601"))
        assertEquals(0L, StatsRules.netIncomeCents(all().map(SingleSourceLedger::toDomain)))
        assertTrue(ReceivedRefund.eligible(all().single()))
    }

    @Test fun wechatNewPaymentAndRefundOnSameScreenUseOriginalRowOrderInResults() = runBlocking {
        val payment = WeChatBillRow("京东", PaymentKind.PAYMENT, 2000, ts(9, 9, 0))
        val refund = WeChatBillRow("京东-退款", PaymentKind.REFUND, 2000, ts(9, 10, 0))
        val results = WeChatAccessibilityCoordinator.handleBillRows(db, listOf(refund, payment), ts(9, 11, 0))
        assertEquals(results.last().txId, results.first().refundedOriginId)
        assertEquals(1, refunds().size)
        assertEquals(10000L, balance("WECHAT_BALANCE"))
    }

    @Test fun wechatFullyRefundedAaMarkUsesEntireAmount() = runBlocking {
        val id = wechatPay(2000, "京东", ts(9, 9, 0))
        val ledger = com.quietledger.app.feature.ledger.ledger.LedgerViewModel(db, zone)
        assertTrue(ledger.splitAaByHeadcountInTx(id, 2, ts(9, 9, 5)))
        val row = WeChatBillRow("京东", PaymentKind.PAYMENT, 2000, ts(9, 9, 0), refunded = true)
        repeat(2) { WeChatAccessibilityCoordinator.handleBillRows(db, listOf(row), ts(9, 11, 0)) }
        val plan = AccountRefundLedger.aaPlan(db, refunds().single())!!
        assertTrue(plan.cancel)
        assertEquals(2000L, plan.refunded)
        assertEquals(8000L, balance("WECHAT_BALANCE"))
    }

    @Test fun sameAmountDifferentRefundWithoutSecondPaymentNeedsReview() = runBlocking {
        CmbCaptureCoordinator.record(db, NotifyEvent.CmbDebit("4601", 1500, "美团",
            ts(9, 9, 0), PackageWhitelist.CMB), rulesJson)
        val first = NotifyEvent.CmbRefund("4601", 1500, "美团", ts(9, 12, 0), PackageWhitelist.CMB)
        CmbCaptureCoordinator.recordRefund(db, first)
        CmbCaptureCoordinator.recordRefund(db, first.copy(merchantRaw = "京东", occurredAt = ts(9, 12, 12)))
        assertEquals(1, db.transactionDao().reviews().size)
        assertEquals(1, refunds().size)
        assertEquals(100000L, balance("CMB_4601"))
    }

    @Test fun similarRefundWithAnotherOpenExpenseWaitsForReview() = runBlocking {
        val first = NotifyEvent.CmbDebit("4601", 1500, "美团", ts(9, 9, 0), PackageWhitelist.CMB)
        CmbCaptureCoordinator.record(db, first, rulesJson)
        val refund = NotifyEvent.CmbRefund("4601", 1500, "美团", ts(9, 12, 0), PackageWhitelist.CMB)
        CmbCaptureCoordinator.recordRefund(db, refund)
        CmbCaptureCoordinator.record(db, first.copy(occurredAt = ts(9, 12, 5)), rulesJson)
        CmbCaptureCoordinator.recordRefund(db, refund.copy(occurredAt = ts(9, 12, 10)))
        assertEquals(1, db.transactionDao().reviews().size)
        assertEquals(1, refunds().size)
        assertEquals(98500L, balance("CMB_4601"))
    }
}
