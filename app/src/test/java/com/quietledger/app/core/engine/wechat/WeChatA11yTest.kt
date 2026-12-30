package com.quietledger.app.core.engine.wechat

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.entity.AaReceivableEntity
import com.quietledger.app.core.database.entity.TransactionEntity
import com.quietledger.app.core.engine.ledger.RefundRules
import com.quietledger.app.core.engine.ledger.StatsRules
import com.quietledger.app.core.engine.manual.ManualEntry
import com.quietledger.app.core.engine.payment.*
import com.quietledger.app.core.model.*
import com.quietledger.app.feature.capture.LedgerCaptureBridge
import com.quietledger.app.feature.capture.SingleSourceLedger
import com.quietledger.app.feature.capture.accessibility.WeChatA11yCollector
import com.quietledger.app.feature.capture.accessibility.WeChatAccessibilityCoordinator
import com.quietledger.app.feature.capture.accessibility.WeChatAccessibilityHandler
import com.quietledger.app.feature.capture.accessibility.WeChatNavNavigator
import com.quietledger.app.feature.ledger.home.ManualLedger
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDateTime
import java.time.ZoneOffset

/** SPEC §3.3 第 2/3 层：三页解析、800ms 防抖、三层幂等、红包转账三态、AA 预选、24 小时退回。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WeChatA11yTest {
    private val noon = LocalDateTime.of(2026, 1, 5, 12, 0, 0).toInstant(ZoneOffset.ofHours(8)).toEpochMilli()
    private val payPage = listOf("支付成功", "¥12.50", "商户名称：瑞幸咖啡", "支付方式：零钱")
    private lateinit var db: AppDatabase
    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java)
            .allowMainThreadQueries().addCallback(AppDatabase.SEED_CALLBACK)
            .addCallback(com.quietledger.app.core.database.LegacyAccountFixture).build()
        WeChatAccessibilityCoordinator.clearPendingCheckout()
    }
    @After fun tearDown() {
        WeChatAccessibilityCoordinator.clearPendingCheckout()
        db.close()
    }
    private suspend fun seed(cents: Long) =
        db.accountDao().updateBalance(db.accountDao().findByAccountKey("WECHAT_BALANCE")!!.id, cents, noon)
    private suspend fun balance() = db.accountDao().findByAccountKey("WECHAT_BALANCE")!!.balanceCents
    private suspend fun txs() = db.transactionDao().findBetween(0L, noon + 86_400_000L)
    private suspend fun pay(at: Long = noon) = LedgerCaptureBridge.persistPaymentInto(db = db,
        intent = PaymentIntent(PayChannel.WECHAT, PaymentKind.PAYMENT, 1_250L, "瑞幸咖啡", "零钱", at, "com.tencent.mm"))

    @Test fun billCannotClaimOrRefundAnotherShopsManualEntry() = runBlocking {
        seed(10_000L)
        val wallet = db.accountDao().findByAccountKey("WECHAT_BALANCE")!!
        val draft = ManualEntry.Draft(1_000L, TxType.EXPENSE, wallet.id, "dining", "甲店", noon)
        val manualId = (ManualLedger.record(db, draft, noon) as ManualLedger.Result.Inserted).txId
        val bill = WeChatBillRow("乙店", PaymentKind.PAYMENT, 1_000L, noon + 60_000L, refunded = true)
        repeat(2) { WeChatAccessibilityCoordinator.handleBillRows(db, listOf(bill), noon + 90_000L) }
        val manual = db.transactionDao().findById(manualId)!!
        assertNull(manual.wechatBillKey)
        assertEquals(1_000L, manual.effectiveAmountCents)
        assertEquals(2, txs().count { it.type == TxType.EXPENSE })
        assertEquals(9_000L, balance())

        val same = WeChatBillRow("甲店", PaymentKind.PAYMENT, 1_000L, noon)
        val result = WeChatAccessibilityCoordinator.handleBillRows(db, listOf(same), noon + 90_000L)
        assertEquals(manualId, result.single().txId)
        assertEquals(9_000L, balance())
    }

    @Test fun sameMinuteFullRefundsAreAnchoredToSeparatePaymentsAcrossRescans() = runBlocking {
        seed(10_000L)
        val label = "甲店,1月5日11点59分,支出10.00元,已全额退款,按钮。"
        val rows = WeChatBillRowParser.parseNodeRows(listOf(label, label), noon, ZoneOffset.ofHours(8)).rows
        assertEquals(2, rows.size)
        repeat(2) { WeChatAccessibilityCoordinator.handleBillRows(db, rows, noon) }
        val expenses = txs().filter { it.type == TxType.EXPENSE }
        assertEquals(2, expenses.size)
        assertEquals(2, txs().count { it.refundOfTxId != null })
        for (expense in expenses) {
            assertEquals(0L, expense.effectiveAmountCents)
            assertEquals(1, db.transactionDao().findRefundsOf(expense.id).size)
        }
        assertEquals(10_000L, balance())
    }

    @Test fun legacyRefundMarkDoesNotBlockTheSecondPaymentOrCreditTheFirstAgain() = runBlocking {
        seed(10_000L)
        val first = WeChatBillRow("甲店", PaymentKind.PAYMENT, 1_000L, noon, refunded = true)
        val second = first.copy(dedupHash = DedupHash.txHashWithSeq(noon, 1_000L, first.title, 1))
        val original = WeChatAccessibilityCoordinator.handleBillRows(db, listOf(first), noon).single().txId
        val legacyKey = DedupHash.txHash(noon, 1_000L, "甲店#账单退款标记")
        db.openHelper.writableDatabase.execSQL(
            "UPDATE transactions SET dedup_hash = ? WHERE refund_of_tx_id = ?", arrayOf<Any>(legacyKey, original),
        )
        repeat(2) { WeChatAccessibilityCoordinator.handleBillRows(db, listOf(first, second), noon) }
        assertEquals(original, db.transactionDao().findByDedupHash(legacyKey)!!.refundOfTxId)
        assertEquals(2, txs().mapNotNull { it.refundOfTxId }.distinct().size)
        assertEquals(4, txs().size)
        assertEquals(10_000L, balance())

        val dao = db.transactionDao()
        dao.updateReviewStatus(dao.findByDedupHash(legacyKey)!!.id, ReviewStatus.IGNORED)
        dao.updateEffectiveAmount(original, 1_000L)
        seed(9_000L)
        WeChatAccessibilityCoordinator.handleBillRows(db, listOf(first, second), noon)
        assertEquals(4, txs().size)
        assertEquals(9_000L, balance())
    }

    @Test fun paymentPageCannotReuseAnotherShopsLegacyManualExpense() = runBlocking {
        seed(10_000L)
        val wallet = db.accountDao().findByAccountKey("WECHAT_BALANCE")!!
        val draft = ManualEntry.Draft(1_250L, TxType.EXPENSE, wallet.id, "dining", "甲店", noon)
        val id = (ManualLedger.record(db, draft, noon) as ManualLedger.Result.Inserted).txId
        db.openHelper.writableDatabase.execSQL(
            "UPDATE transactions SET dedup_hash = ?, item_title = ? WHERE id = ?",
            arrayOf<Any>(ManualEntry.dedupHashOf(noon, 1_250L, "甲店"), "自定义标题", id),
        )
        repeat(2) { WeChatAccessibilityCoordinator.handlePage(db, payPage, noon + 1_000L) }
        assertEquals(setOf("甲店", "瑞幸咖啡"), txs().map { it.merchantRaw }.toSet())
        assertEquals(7_500L, balance())
    }

    /** 三页解析：三要素齐全才产事件；银行卡付款与缺项一律 null（宁可不记也不猜）。 */
    @Test fun testThreePageParsing() {
        val pay = WeChatPageParser.parse(payPage, noon)!!
        assertEquals(WeChatPageKind.PAY_SUCCESS, pay.page); assertEquals(PaymentKind.PAYMENT, pay.kind)
        assertEquals(1_250L, pay.amountCents); assertEquals("瑞幸咖啡", pay.counterparty); assertEquals("零钱", pay.payMethod)
        assertEquals(CaptureSource.WECHAT_A11Y, pay.toIntent().captureSource)
        assertNull(WeChatPageParser.parse(listOf("支付成功", "¥12.50", "商户名称：瑞幸", "支付方式：招商银行储蓄卡(4601)"), noon))
        assertNull(WeChatPageParser.parse(listOf("支付成功", "¥12.50", "支付方式：零钱"), noon))
        val receipt = WeChatPageParser.parse(listOf("已收款", "¥66.00", "转账人：张三"), noon)!!
        assertEquals(WeChatPageKind.RECEIPT, receipt.page); assertEquals(PaymentKind.TRANSFER_IN, receipt.kind)
        assertEquals(TxType.INCOME, receipt.type); assertEquals("social_transfer", receipt.categoryId)
        val packet = WeChatPageParser.parse(listOf("红包详情", "已存入零钱", "¥8.88", "微信红包-李四"), noon)!!
        assertEquals(WeChatPageKind.RED_PACKET, packet.page); assertEquals(PaymentKind.RED_PACKET_IN, packet.kind)
        assertEquals("李四", packet.counterparty)
    }
    /** 300ms 采集防抖：未满窗口不产快照；同一屏只产一次；非微信包名丢弃并清空状态。 */
    @Test fun testDebounceAndCollectorGate() {
        assertFalse(WeChatPageParser.debounce(1_000L, 1_799L)); assertTrue(WeChatPageParser.debounce(1_000L, 1_800L))
        assertFalse(WeChatPageParser.debounce(1_800L, 1_000L))
        val c = WeChatA11yCollector(); val screen = listOf("支付成功", "¥12.50")
        assertNull(c.onTexts("com.tencent.mm", screen, 1_000L)); assertNull(c.onTexts("com.tencent.mm", screen, 1_250L))
        assertEquals(WeChatPageKind.PAY_SUCCESS, c.onTexts("com.tencent.mm", screen, 1_300L)!!.page)
        assertNull(c.onTexts("com.tencent.mm", screen, 1_600L))
        assertNull(c.onTexts("com.tencent.mobileqq", screen, 3_000L)); assertNull(c.onTexts("com.tencent.mm", screen, 3_200L))
    }
    /** 第 2 层单源直录：落 WECHAT_BALANCE、扣零钱、来源 WECHAT_A11Y、指纹取页面时刻。 */
    @Test fun testLayer2RecordsAndDebitsWallet() = runBlocking {
        seed(10_000L); val r = WeChatAccessibilityCoordinator.handlePage(db, payPage, noon)
        assertTrue(r.created); assertTrue(r.txId > 0L)
        val tx = db.transactionDao().findById(r.txId)!!
        assertEquals(1_250L, tx.amountCents); assertEquals(1_250L, tx.effectiveAmountCents)
        assertEquals("瑞幸咖啡", tx.merchantRaw); assertEquals(EnrichmentState.RAW, tx.enrichmentState)
        assertEquals(DedupHash.txHash(noon, 1_250L, "瑞幸咖啡"), tx.dedupHash)
        assertEquals(8_750L, balance()); assertEquals(1, db.rawCaptureEventDao().count())
    }
    /** 第 2 层与第 1 层幂等：通知层已入账（差 5 秒）时不再记第二笔、不再扣零钱；同页重复渲染同样幂等。 */
    @Test fun testLayer2SwallowsLayer1RecordByWindow() = runBlocking {
        seed(10_000L); val firstId = pay(noon - 5_000L); assertTrue(firstId > 0L)
        repeat(2) { val r = WeChatAccessibilityCoordinator.handlePage(db, payPage, noon)
            assertEquals(firstId, r.txId); assertFalse(r.created) }
        assertEquals(1, db.transactionDao().count()); assertEquals(8_750L, balance())
    }
    /** 第 3 层补录：漏网页由账单页补上（收支各一笔），重复扫同一页不产生第二行、余额不动。 */
    @Test fun testLayer3BackfillsThenStaysIdempotent() = runBlocking {
        seed(10_000L)
        val page = listOf("全部交易", "今天 11:20", "蜜雪冰城", "-6.00", "昨天 09:05", "微信红包-王五", "+20.00")
        assertEquals(2, WeChatAccessibilityCoordinator.handleBillPage(db, page, noon).count { it.created })
        val rows = txs(); assertEquals(2, rows.size); assertEquals(setOf(600L, 2_000L), rows.map { it.amountCents }.toSet())
        assertTrue(rows.any { it.type == TxType.EXPENSE && it.merchantRaw == "蜜雪冰城" })
        assertTrue(rows.any { it.type == TxType.INCOME && it.categoryId == "social_transfer" })
        assertEquals(0, WeChatAccessibilityCoordinator.handleBillPage(db, page, noon).count { it.created })
        assertEquals(2, db.transactionDao().count()); assertEquals(11_400L, balance())
    }
    /** 第 3 层只为漏网补录：第 2 层已入账的同额同对象 120 秒内不重复；超窗口同额同商户是真实第二笔。 */
    @Test fun testLayer3SkipsAlreadyCapturedRows() = runBlocking {
        seed(10_000L); val direct = WeChatAccessibilityCoordinator.handlePage(db, payPage, noon); assertTrue(direct.created)
        val near = WeChatAccessibilityCoordinator.handleBillPage(db, listOf("全部交易", "今天 12:00", "瑞幸咖啡", "-12.50"), noon + 30_000L)
        assertEquals(1, near.size); assertFalse(near.single().created); assertEquals(direct.txId, near.single().txId)
        assertEquals(1, db.transactionDao().count()); assertEquals(8_750L, balance())
        assertEquals(1, WeChatAccessibilityCoordinator
            .handleBillPage(db, listOf("全部交易", "今天 12:05", "瑞幸咖啡", "-12.50"), noon + 300_000L).count { it.created })
        assertEquals(2, db.transactionDao().count())
    }
    /** 账单行方向与分类：`-` 支出、`+` 收入；红包/转账一律 social_transfer；噪声绝不当作标题。 */
    @Test fun testBillRowDirectionsAndNoise() {
        assertEquals(PaymentKind.RED_PACKET_OUT, WeChatBillParser.kindOf("微信红包-张三", "-"))
        assertEquals(PaymentKind.RED_PACKET_IN, WeChatBillParser.kindOf("微信红包-张三", "+"))
        assertEquals(PaymentKind.TRANSFER_OUT, WeChatBillParser.kindOf("转账给李四", "-"))
        assertEquals(PaymentKind.TRANSFER_IN, WeChatBillParser.kindOf("转账-李四", "+"))
        assertEquals(PaymentKind.PAYMENT, WeChatBillParser.kindOf("瑞幸咖啡", "-"))
        assertEquals(PaymentKind.REFUND, WeChatBillParser.kindOf("退款-美团", "+"))
        assertTrue(WeChatBillSemantics.isSocialTransfer("微信红包-张三")); assertFalse(WeChatBillSemantics.isSocialTransfer("瑞幸咖啡"))
        assertEquals("social_transfer", WeChatBillSemantics.categoryOf(PaymentKind.RED_PACKET_IN))
        assertEquals("uncategorized", WeChatBillSemantics.categoryOf(PaymentKind.PAYMENT))
        assertTrue(WeChatBillSemantics.canBeRefundOrigin(PaymentKind.TRANSFER_OUT))
        assertFalse(WeChatBillSemantics.canBeRefundOrigin(PaymentKind.TRANSFER_IN))
        assertTrue(WeChatBillParser.parseNodes(listOf("账单", "筛选", "今天 10:00", "-3.00", "全部交易", "-4.00"), noon).isEmpty())
        assertTrue(WeChatBillParser.parseNodes(listOf("蜜雪冰城", "-6.00"), 0L).isEmpty())
    }
    /** 三态记账：发出红包/转账 → EXPENSE；收到 → INCOME + WECHAT_BALANCE；统计口径各计一边。 */
    @Test fun testRedPacketAndTransferThreeStates() = runBlocking {
        seed(10_000L)
        val out = WeChatAccessibilityCoordinator.handlePage(db, listOf("支付成功", "¥66.00", "微信转账-张三", "支付方式：零钱"), noon)
        assertTrue(out.created)
        val outTx = db.transactionDao().findById(out.txId)!!
        assertEquals(TxType.EXPENSE, outTx.type); assertEquals("social_transfer", outTx.categoryId); assertEquals(3_400L, balance())
        val incoming = WeChatAccessibilityCoordinator.handlePage(db, listOf("已收款", "¥66.00", "转账人：张三"), noon + 60_000L)
        assertTrue(incoming.created)
        val inTx = db.transactionDao().findById(incoming.txId)!!
        assertEquals(TxType.INCOME, inTx.type); assertEquals("social_transfer", inTx.categoryId)
        assertEquals("WECHAT_BALANCE", db.accountDao().findById(inTx.accountId)!!.accountKey); assertEquals(10_000L, balance())
        val all = txs().map(SingleSourceLedger::toDomain)
        assertEquals(6_600L, StatsRules.netExpenseCents(all)); assertEquals(6_600L, StatsRules.netIncomeCents(all))
    }
    /** AA 金额完全相等 → 只返回预选标记，**绝不自动写 `aaReceivableId`**（SPEC §3.3）。 */
    @Test fun testAaPreselectedButNeverAutoBound() = runBlocking {
        seed(10_000L)
        val origin = db.transactionDao().insert(TransactionEntity(type = TxType.EXPENSE, amountCents = 10_000L,
            effectiveAmountCents = 3_400L, accountId = db.accountDao().findByAccountKey("WECHAT_BALANCE")!!.id,
            merchantRaw = "美团", merchantNormalized = "美团", itemTitle = "美团", categoryId = "dining",
            dedupHash = DedupHash.txHash(noon - 86_400_000L, 10_000L, "美团"),
            occurredAt = noon - 86_400_000L, createdAt = noon - 86_400_000L))
        val rid = db.ledgerExtrasDao().insertAaReceivable(AaReceivableEntity(originTxId = origin, totalPaidCents = 10_000L,
            selfShareCents = 3_400L, remainingCents = 6_600L, status = AaStatus.OPEN, createdAt = noon - 86_400_000L))
        val r = WeChatAccessibilityCoordinator.handlePage(db, listOf("已收款", "¥66.00", "转账人：张三"), noon)
        assertTrue(r.created); assertEquals(listOf(rid), r.preselectedAa)
        assertNull(db.transactionDao().findById(r.txId)!!.aaReceivableId)
        assertEquals(6_600L, db.ledgerExtrasDao().findAaReceivable(rid)!!.remainingCents)
        val other = WeChatAccessibilityCoordinator.handlePage(db, listOf("已收款", "¥65.00", "转账人：李四"), noon + 60_000L)
        assertTrue(other.created); assertTrue(other.preselectedAa.isEmpty())
    }
    /** 24 小时未领退回：原支出净额归零、退回行不计净收入、零钱等额加回；超出窗口不冲销。 */
    @Test fun testExpiredRefundZeroesOriginWithoutInflatingIncome() = runBlocking {
        seed(10_000L)
        val sent = WeChatAccessibilityCoordinator.handlePage(db, listOf("支付成功", "¥66.00", "微信转账-张三", "支付方式：零钱"), noon)
        assertTrue(sent.created); assertEquals(3_400L, balance())
        val expired = listOf("退款", "¥66.00", "微信转账-张三", "过期退还")
        val refund = WeChatAccessibilityCoordinator.handlePage(db, expired, noon + WeChatTransferRules.EXPIRE_WINDOW_MS)
        assertTrue(refund.created); assertEquals(sent.txId, refund.refundedOriginId)
        assertEquals(0L, db.transactionDao().findById(sent.txId)!!.effectiveAmountCents); assertEquals(10_000L, balance())
        val refundTx = db.transactionDao().findById(refund.txId)!!
        assertEquals(TxType.INCOME, refundTx.type); assertEquals(0L, refundTx.effectiveAmountCents); assertEquals(sent.txId, refundTx.refundOfTxId)
        val all = txs().map(SingleSourceLedger::toDomain)
        assertEquals(0L, StatsRules.netExpenseCents(all)); assertEquals(0L, StatsRules.netIncomeCents(all))
        assertFalse(WeChatAccessibilityCoordinator.handlePage(db, expired, noon + 30L * 3_600_000L).created)
        assertFalse(WeChatAccessibilityCoordinator.handlePage(db, listOf("退款", "¥18.00", "美团", "原路退回"), noon).created)
    }
    /** 纯规则层：24 小时常量与 RefundRules 复用；边界含等号，多 1 毫秒即 Unmatched。 */
    @Test fun testExpireWindowConstantAndRuleReuse() {
        assertEquals(86_400_000L, WeChatTransferRules.EXPIRE_WINDOW_MS)
        val origin = Transaction(id = 1L, type = TxType.EXPENSE, amountCents = 6_600L, effectiveAmountCents = 6_600L,
            accountId = 1L, merchantRaw = "张三", merchantNormalized = "张三", categoryId = "social_transfer",
            dedupHash = "h", occurredAt = noon)
        val refund = origin.copy(id = 2L, type = TxType.INCOME, amountCents = 6_600L, effectiveAmountCents = 0L,
            occurredAt = noon + WeChatTransferRules.EXPIRE_WINDOW_MS)
        val applied = WeChatTransferRules.linkExpired(refund, listOf(origin)) as RefundRules.Outcome.Applied
        assertEquals(0L, applied.origin.effectiveAmountCents)
        val justLate = refund.copy(occurredAt = noon + WeChatTransferRules.EXPIRE_WINDOW_MS + 1L)
        assertTrue(WeChatTransferRules.linkExpired(justLate, listOf(origin)) is RefundRules.Outcome.Unmatched)
    }

    @Test fun testTextNormalizerAndPrefixlessPages() {
        val simplified = WeChatTextNormalizer.toSimplified("轉賬帳紅包餘額確認傳送發給儲銀錢碼費詳匯總單筆寶實優減領開進說訊視")
        assertEquals("转账账红包余额确认传送发给储银钱码费详汇总单笔宝实优减领开进说讯视", simplified)

        val scanPay = WeChatPageParser.parse(listOf("支付成功", "星巴克", "¥32.00", "付款方式", "餘額", "完成"), noon)!!
        assertEquals(PaymentKind.PAYMENT, scanPay.kind)
        assertEquals(3_200L, scanPay.amountCents)
        assertEquals("星巴克", scanPay.counterparty)

        val redIn = WeChatPageParser.parse(listOf("紅包詳情", "已存入零錢", "DemoPal的紅包", "¥8.88"), noon)!!
        assertEquals(PaymentKind.RED_PACKET_IN, redIn.kind)
        assertEquals("DemoPal", redIn.counterparty)

        val redInFallback = WeChatPageParser.parse(listOf("紅包詳情", "已存入零錢", "¥6.66"), noon)!!
        assertEquals("微信红包", redInFallback.counterparty)
    }

    /** 繁体转账链路：图2收银台暂存 → 图3成功页（待 DemoPal 確認收款）落闸记 TRANSFER_OUT。 */
    @Test fun testTraditionalTransferCheckoutThenSuccessPage() = runBlocking {
        seed(10_000L)
        val checkout = listOf("向DemoPal轉賬", "¥ 1.00", "付款方式", "餘額", "付款")
        val pendingRes = WeChatAccessibilityCoordinator.handlePage(db, checkout, noon)
        assertFalse("收银台阶段绝不提前入账", pendingRes.created)
        assertEquals(0, db.transactionDao().count())
        assertEquals(10_000L, balance())

        val success = listOf("付款成功", "待 DemoPal 確認收款", "¥ 1.00", "完成")
        val done = WeChatAccessibilityCoordinator.handlePage(db, success, noon + 2_000L)
        assertTrue(done.created)
        val tx = db.transactionDao().findById(done.txId)!!
        assertEquals(TxType.EXPENSE, tx.type)
        assertEquals(100L, tx.amountCents)
        assertEquals("DemoPal", tx.merchantRaw)
        assertEquals("social_transfer", tx.categoryId)
        assertEquals(9_900L, balance())
    }

    /** 繁体发红包链路：图5收银台暂存 → 图6 Toast（已傳送）落闸记 RED_PACKET_OUT；超时15秒或取消不入账。 */
    @Test fun testTraditionalRedPacketCheckoutThenToastGate() = runBlocking {
        seed(10_000L)
        val checkout = listOf("微信紅包", "¥ 0.01", "付款方式", "餘額", "使用密碼")
        val staged = WeChatAccessibilityCoordinator.handlePage(db, checkout, noon)
        assertFalse(staged.created)
        assertEquals(0, db.transactionDao().count())

        val sent = WeChatAccessibilityCoordinator.handleToast(db, listOf("已傳送"), noon + 2_000L, chatTitleHint = "DemoPal")
        assertTrue(sent.created)
        val tx = db.transactionDao().findById(sent.txId)!!
        assertEquals(TxType.EXPENSE, tx.type)
        assertEquals(1L, tx.amountCents)
        assertEquals("微信红包-DemoPal", tx.merchantRaw)
        assertEquals("social_transfer", tx.categoryId)
        assertEquals(9_999L, balance())

        // 超过 15 秒有效期后再收到 Toast，不能入账（防取消/超时误记）
        WeChatAccessibilityCoordinator.handlePage(db, checkout, noon + 10_000L)
        val expiredToast = WeChatAccessibilityCoordinator.handleToast(db, listOf("已傳送"), noon + 26_000L)
        assertFalse(expiredToast.created)
        assertEquals(1, db.transactionDao().count())
    }

    /** 银行卡付款过滤：收银台选择银行卡（如招商銀行儲蓄卡(4601)）时，无论成功页或 Toast 都不写入微信零钱。 */
    @Test fun testBankCardCheckoutNeverRecordedIntoWeChatBalance() = runBlocking {
        seed(10_000L)
        WeChatAccessibilityCoordinator.handlePage(
            db,
            listOf("向DemoPal轉賬", "¥ 50.00", "付款方式", "招商銀行儲蓄卡(4601)", "付款"),
            noon,
        )
        val transferDone = WeChatAccessibilityCoordinator.handlePage(
            db,
            listOf("付款成功", "待 DemoPal 確認收款", "¥ 50.00", "完成"),
            noon + 2_000L,
        )
        assertFalse(transferDone.created)

        WeChatAccessibilityCoordinator.handlePage(
            db,
            listOf("微信紅包", "¥ 20.00", "付款方式", "招商銀行儲蓄卡(4601)", "使用密碼"),
            noon + 5_000L,
        )
        val packetDone = WeChatAccessibilityCoordinator.handleToast(db, listOf("已傳送"), noon + 6_000L)
        assertFalse(packetDone.created)
        assertEquals(0, db.transactionDao().count())
        assertEquals(10_000L, balance())
    }

    /** 模拟节点序列 1：发红包无成功页/Toast，[微信紅包, ￥0.01, Weixin Pay] → 返回聊天窗直接落闸记 RED_PACKET_OUT -1 分。 */
    @Test fun testRealWeixinPayRedPacketReturnToChatWindow() = runBlocking {
        seed(10_000L)
        assertFalse(WeChatAccessibilityCoordinator.handlePage(db, listOf("發紅包", "金額0.01¥"), noon).created)
        val checkout = WeChatAccessibilityCoordinator.handlePage(db, listOf("微信紅包", "￥0.01", "Weixin Pay"), noon + 500L)
        assertFalse(checkout.created)
        assertEquals(0, db.transactionDao().count())

        val chatReturn = WeChatAccessibilityCoordinator.handlePage(
            db,
            listOf("聊天訊息", "微信红包", "恭喜發財，大吉大利"),
            noon + 2_000L,
        )
        assertTrue(chatReturn.created)
        val tx = db.transactionDao().findById(chatReturn.txId)!!
        assertEquals(TxType.EXPENSE, tx.type)
        assertEquals(1L, tx.amountCents)
        assertEquals("social_transfer", tx.categoryId)
        assertEquals(9_999L, balance())
    }

    /** 模拟节点序列 2：转账秒点完成，未经付款成功页直接返回聊天窗，落闸记 TRANSFER_OUT -1 分且对象为 DemoPal。 */
    @Test fun testRealWeixinPayTransferFastFinishReturnToChatWindow() = runBlocking {
        seed(10_000L)
        assertFalse(WeChatAccessibilityCoordinator.handlePage(db, listOf("轉賬給 DemoPal"), noon).created)
        val checkout = WeChatAccessibilityCoordinator.handlePage(db, listOf("向DemoPal轉賬", "￥0.01", "Weixin Pay"), noon + 500L)
        assertFalse(checkout.created)
        assertEquals(0, db.transactionDao().count())

        val chatReturn = WeChatAccessibilityCoordinator.handlePage(
            db,
            listOf("聊天訊息", "微信轉賬", "你建立了一筆轉賬"),
            noon + 2_000L,
        )
        assertTrue(chatReturn.created)
        val tx = db.transactionDao().findById(chatReturn.txId)!!
        assertEquals(TxType.EXPENSE, tx.type)
        assertEquals(1L, tx.amountCents)
        assertEquals("DemoPal", tx.merchantRaw)
        assertEquals("social_transfer", tx.categoryId)
        assertEquals(9_999L, balance())
    }

    /** 模拟节点序列 3：收银台点「×」取消退回编辑页 [發紅包, 放錢進紅包] 时清除暂存、绝不入账。 */
    @Test fun testRealWeixinPayCancelBackToEditPageNeverRecords() = runBlocking {
        seed(10_000L)
        WeChatAccessibilityCoordinator.handlePage(db, listOf("微信紅包", "￥0.01", "Weixin Pay"), noon)
        val backToEdit = WeChatAccessibilityCoordinator.handlePage(db, listOf("發紅包", "放錢進紅包"), noon + 1_000L)
        assertFalse(backToEdit.created)
        // 取消后即便再退回聊天窗，也不能误记取消的那笔
        val backToChat = WeChatAccessibilityCoordinator.handlePage(db, listOf("聊天訊息", "微信红包"), noon + 2_000L)
        assertFalse(backToChat.created)
        assertEquals(0, db.transactionDao().count())
        assertEquals(10_000L, balance())
    }

    /** 微信发红包与发转账直接 AUTO_CONFIRMED 落入账单不进收件箱；收款仅在命中未结清 AA 池时留 PENDING。 */
    @Test fun testSocialTransfersAutoConfirmOutAndKeepInboxZeroUnlessAaMatched() = runBlocking {
        seed(20_000L)
        // 1. 发红包 RED_PACKET_OUT
        WeChatAccessibilityCoordinator.handlePage(db, listOf("微信紅包", "￥1.00", "Weixin Pay"), noon)
        val rpRes = WeChatAccessibilityCoordinator.handlePage(db, listOf("聊天訊息", "微信红包", "恭喜發財"), noon + 500L)
        assertTrue(rpRes.created)
        val rpTx = db.transactionDao().findById(rpRes.txId)!!
        assertEquals("social_transfer", rpTx.categoryId)
        assertEquals(ReviewStatus.AUTO_CONFIRMED, rpTx.reviewStatus)

        // 2. 发转账 TRANSFER_OUT
        WeChatAccessibilityCoordinator.handlePage(db, listOf("向DemoPal轉賬", "￥2.00", "Weixin Pay"), noon + 1_000L)
        val trRes = WeChatAccessibilityCoordinator.handlePage(db, listOf("聊天訊息", "微信轉賬", "你建立了一筆轉賬"), noon + 1_500L)
        assertTrue(trRes.created)
        val trTx = db.transactionDao().findById(trRes.txId)!!
        assertEquals("social_transfer", trTx.categoryId)
        assertEquals(ReviewStatus.AUTO_CONFIRMED, trTx.reviewStatus)

        // 3. 普通收款（无 OPEN AA 池）同样 AUTO_CONFIRMED，收件箱待核对恒为 0
        val inRes = WeChatAccessibilityCoordinator.handlePage(db, listOf("已收款", "¥5.00", "转账人：王五"), noon + 2_000L)
        assertTrue(inRes.created)
        val inTx = db.transactionDao().findById(inRes.txId)!!
        assertEquals("social_transfer", inTx.categoryId)
        assertEquals(ReviewStatus.AUTO_CONFIRMED, inTx.reviewStatus)
        assertEquals(0, db.transactionDao().findByReviewStatus(ReviewStatus.PENDING).size)

        // 4. 校验账单 Presenter 正常展示两笔支出与一笔收入
        val accounts = db.accountDao().getAll().map {
            Account(
                id = it.id,
                name = it.name,
                type = it.type,
                kind = it.kind,
                accountKey = it.accountKey,
                bankName = it.bankName,
                cardLast4 = it.cardLast4,
                balanceCents = it.balanceCents,
                isEnabled = it.isEnabled,
            )
        }
        val categories = db.accountDao().getCategories().associate { it.id to it.name }
        val domainTxs = db.transactionDao().findBetween(0L, noon + 86_400_000L).map(SingleSourceLedger::toDomain)
        val ledgerState = com.quietledger.app.feature.ledger.ledger.LedgerPresenter.present(
            accounts = accounts,
            categories = categories,
            transactions = domainTxs,
            month = java.time.YearMonth.of(2026, 1),
            filter = com.quietledger.app.feature.ledger.ledger.LedgerFilter(),
            nowMillis = noon + 3_000L,
            zone = LedgerZone.DEFAULT,
        )
        assertEquals(3, ledgerState.groups.sumOf { it.rows.size })

        // 5. 若存在 OPEN AA 待收池且来款命中金额范围，仍保留 PENDING 进收件箱方便核销
        val wxAccount = db.accountDao().findByAccountKey("WECHAT_BALANCE")!!
        val aaOriginId = db.transactionDao().insert(
            TransactionEntity(
                type = TxType.EXPENSE, amountCents = 10_000L, effectiveAmountCents = 5_000L,
                accountId = wxAccount.id, merchantRaw = "聚餐", merchantNormalized = "聚餐",
                itemTitle = "聚餐", categoryId = "dining", dedupHash = DedupHash.txHash(noon - 60_000L, 10_000L, "聚餐"),
                occurredAt = noon - 60_000L, createdAt = noon - 60_000L,
            ),
        )
        db.ledgerExtrasDao().insertAaReceivable(
            AaReceivableEntity(
                originTxId = aaOriginId, totalPaidCents = 10_000L, selfShareCents = 5_000L,
                remainingCents = 5_000L, headcount = 2, status = AaStatus.OPEN, createdAt = noon - 60_000L,
            ),
        )
        val aaRepay = WeChatAccessibilityCoordinator.handlePage(db, listOf("已收款", "¥50.00", "转账人：好友A"), noon + 4_000L)
        assertTrue(aaRepay.created)
        assertEquals(ReviewStatus.PENDING, db.transactionDao().findById(aaRepay.txId)!!.reviewStatus)
    }

    /** 回归 Bug 1：进入 DemoPal 聊天窗后再经 [發紅包, 更多資訊, 金額0.01¥] 编辑页发红包，绝不把「更多資訊」当作好友名。 */
    @Test fun testRedPacketKeepsChatFriendTitleOverComposeMoreInfo() = runBlocking {
        seed(10_000L)
        val handler = com.quietledger.app.feature.capture.accessibility.WeChatAccessibilityHandler()
        // 1. 先停留在与 DemoPal 的真实聊天窗（含聊天输入栏特征「按住說話」/「發送」）
        handler.handlePassiveScreen(db, listOf("DemoPal", "按住說話", "發送"), noon)
        // 2. 点击发红包进入编辑页 [發紅包, 更多資訊, 金額0.01¥]，不能覆盖 lastChatTitle
        handler.onWindowStateChanged()
        handler.handlePassiveScreen(db, listOf("發紅包", "更多資訊", "金額0.01¥"), noon + 500L)
        // 3. 弹出收银台并回到聊天窗落闸
        handler.onWindowStateChanged()
        handler.handlePassiveScreen(db, listOf("微信紅包", "￥0.01", "Weixin Pay"), noon + 1_000L)
        handler.onWindowStateChanged()
        val added = handler.handlePassiveScreen(db, listOf("聊天訊息", "微信红包", "恭喜發財，大吉大利"), noon + 2_000L)

        assertEquals(1, added)
        val tx = txs().single()
        assertEquals("微信红包-DemoPal", tx.merchantRaw)
        assertEquals(1L, tx.amountCents)
        assertEquals(9_999L, balance())
    }

    /** 回归 Bug 2：先收到「微信支付」占位通知 -1580 分，13 秒后无障碍扫到「付款成功 东北大学 ¥15.80」，原地升级且不双记不双扣。 */
    @Test fun testNotificationPlaceholderMergedBySuccessPageWithoutDoubleBooking() = runBlocking {
        seed(10_000L)
        val notifyTx = SingleSourceLedger.recordIntent(
            db,
            PaymentIntent(
                channel = PayChannel.WECHAT,
                kind = PaymentKind.PAYMENT,
                amountCents = 1_580L,
                merchantRaw = "微信支付",
                payMethod = "零钱",
                capturedAt = noon,
                packageName = "com.tencent.mm",
                captureSource = CaptureSource.WECHAT_NOTIF,
            ),
        )!!
        assertEquals(1, db.transactionDao().count())
        assertEquals(8_420L, balance())

        val pageRes = WeChatAccessibilityCoordinator.handlePage(
            db,
            listOf("付款成功", "东北大学", "¥15.80", "付款方式", "零钱", "完成"),
            noon + 13_000L,
        )
        assertFalse(pageRes.created)
        assertEquals(notifyTx.id, pageRes.txId)
        assertEquals(1, db.transactionDao().count())
        assertEquals(8_420L, balance())

        val upgraded = db.transactionDao().findById(notifyTx.id)!!
        assertEquals("东北大学", upgraded.merchantRaw)
        assertEquals(EnrichmentState.ENRICHED, upgraded.enrichmentState)
    }

    /** 翻看历史微信聊天窗（含转账气泡+按住转为文字）及超 24 小时的历史单笔详情页时，绝不误记账。 */
    @Test fun testHistoricalChatWindowAndOldDetailPageBlocked() = runBlocking {
        seed(10_000L)
        val decNow = 1_796_529_600_000L // 2026-12-06 12:00+08:00 附近固定时间点
        val chatTexts = listOf(
            "2026/9/16 20:45",
            "¥500.00",
            "已被接收",
            "已收款",
            "微信轉賬",
            "可按住 轉為文字",
            "¥3000.00",
        )
        assertNull(WeChatPageParser.parse(chatTexts, decNow))
        assertNull(WeChatPageParser.parse(chatTexts, noon))
        val chatResult = WeChatAccessibilityCoordinator.handlePage(db, chatTexts, decNow)
        assertFalse(chatResult.created)

        // 即使没有聊天窗控件，单笔详情页上的时间若早于 now - 24h（兼容斜杠与横杠日期）也应拦截
        val oldSlashDetail = listOf("已收款", "¥500.00", "转账人：张三", "2026/9/16 20:45")
        val oldDashDetail = listOf("已收款", "¥500.00", "转账人：张三", "2026-9-16 20:45")
        assertNull(WeChatPageParser.parse(oldSlashDetail, decNow))
        assertNull(WeChatPageParser.parse(oldDashDetail, decNow))
        assertFalse(WeChatAccessibilityCoordinator.handlePage(db, oldSlashDetail, decNow).created)
        assertEquals(0, db.transactionDao().count())
        assertEquals(10_000L, balance())
    }

    /** 真实单笔支付/收款页（24 小时内时间戳且无聊天窗标记）正常解析；收银台返回新版「可按住 轉為文字」聊天窗仍秒入账。 */
    @Test fun testRealTimeReceiptAndReturnToVoiceInputChatStillWork() = runBlocking {
        seed(10_000L)
        val slashRecentReceipt = listOf("收款成功", "转账人：张三", "¥88.00", "2026/1/5 11:30")
        val event = WeChatPageParser.parse(slashRecentReceipt, noon)!!
        assertEquals(PaymentKind.TRANSFER_IN, event.kind)
        assertEquals(8_800L, event.amountCents)
        assertEquals("张三", event.counterparty)

        val voiceBarChat = listOf("张三", "微信紅包", "恭喜發財，大吉大利", "可按住 轉為文字")
        assertTrue(WeChatPageParser.isReturnedToChatWindow(voiceBarChat))

        // 触发收银台暂存后返回新版语音输入框聊天窗，依然正常落闸记账
        val checkout = listOf("微信紅包", "¥ 5.20", "付款方式", "餘額", "使用密碼")
        assertFalse(WeChatAccessibilityCoordinator.handlePage(db, checkout, noon).created)
        val returned = WeChatAccessibilityCoordinator.handlePage(db, voiceBarChat, noon + 2_000L)
        assertTrue(returned.created)
        assertEquals(1, db.transactionDao().count())
        assertEquals(9_480L, balance())
    }

    /** 通知入账的微信支出由用户转为内部转账后，再次运行微信账单同步 / 支付结果页必须同向去重且不覆盖用户转账。 */
    @Test fun testConvertedTransferDeduplicatesAgainstWeChatBillAndPageSync() = runBlocking {
        seed(20_000L)
        val wechat = db.accountDao().findByAccountKey("WECHAT_BALANCE")!!
        val campus = db.accountDao().findByAccountKey("NEU_CAMPUS")!!
        db.accountDao().setEnabled(campus.id, true)
        db.accountDao().updateBalance(campus.id, 5_000L, noon)

        val notifyAt = noon + 20_173L
        val notifyTxId = LedgerCaptureBridge.persistPaymentInto(
            db = db,
            intent = PaymentIntent(
                PayChannel.WECHAT,
                PaymentKind.PAYMENT,
                5_000L,
                "东北大学",
                "零钱",
                notifyAt,
                com.quietledger.app.core.engine.notify.PackageWhitelist.WECHAT,
                CaptureSource.WECHAT_NOTIF,
            ),
        )
        assertTrue(notifyTxId > 0L)
        assertEquals(15_000L, balance())

        val vm = com.quietledger.app.feature.ledger.ledger.LedgerViewModel(db, LedgerZone.current)
        val convertRes = vm.convertExpenseToTransferInTx(notifyTxId, campus.id, notifyAt + 10_000L)
        assertTrue(convertRes is com.quietledger.app.feature.ledger.ledger.LedgerViewModel.ConvertToTransferResult.Converted)
        assertEquals(15_000L, balance())
        assertEquals(10_000L, db.accountDao().findById(campus.id)!!.balanceCents)

        // 1. 微信账单页精确分钟行（「东北大学」）必须命中已转换的 TRANSFER，不新增第二笔，且保留 TRANSFER 与 USER_CONFIRMED
        val billRes1 = WeChatAccessibilityCoordinator.handleBillPage(
            db,
            listOf("全部交易", "今天 12:00", "东北大学", "-50.00"),
            noon + 60_000L,
        )
        assertEquals(1, billRes1.size)
        assertFalse(billRes1.single().created)
        assertEquals(notifyTxId, billRes1.single().txId)

        // 2. 即使账单商户名写法略有差异，在 ±2 分钟同出账方向内也必须去重而不新建或覆盖分类
        val billRes2 = WeChatAccessibilityCoordinator.handleBillRows(
            db,
            listOf(WeChatBillRow("扫二维码付款-东北大学", PaymentKind.PAYMENT, 5_000L, noon)),
            noon + 90_000L,
        )
        assertEquals(1, billRes2.size)
        assertFalse(billRes2.single().created)
        assertEquals(notifyTxId, billRes2.single().txId)

        // 3. 支付结果页也必须复用原 TRANSFER
        val pageRes = WeChatAccessibilityCoordinator.handlePage(
            db,
            listOf("支付成功", "¥50.00", "商户名称：东北大学", "支付方式：零钱"),
            noon + 15_000L,
        )
        assertFalse(pageRes.created)
        assertEquals(notifyTxId, pageRes.txId)

        assertEquals(1, db.transactionDao().count())
        val stored = db.transactionDao().findById(notifyTxId)!!
        assertEquals(TxType.TRANSFER, stored.type)
        assertEquals(wechat.id, stored.accountId)
        assertEquals(campus.id, stored.targetAccountId)
        assertEquals("social_transfer", stored.categoryId)
        assertEquals(ReviewStatus.USER_CONFIRMED, stored.reviewStatus)
        assertEquals("东北大学", stored.merchantRaw)
        assertEquals(15_000L, balance())
        assertEquals(10_000L, db.accountDao().findById(campus.id)!!.balanceCents)
    }

    /** 转入方向 TRANSFER 对 WECHAT INCOME 去重；出账方向 TRANSFER 绝不误吞同分钟 WECHAT INCOME。 */
    @Test fun testConvertedTransferDedupRespectsCashDirectionOnWeChat() = runBlocking {
        seed(10_000L)
        val wechat = db.accountDao().findByAccountKey("WECHAT_BALANCE")!!
        val campus = db.accountDao().findByAccountKey("NEU_CAMPUS")!!
        db.accountDao().setEnabled(campus.id, true)

        val notifyTxId = LedgerCaptureBridge.persistPaymentInto(
            db = db,
            intent = PaymentIntent(
                PayChannel.WECHAT,
                PaymentKind.PAYMENT,
                5_000L,
                "东北大学",
                "零钱",
                noon + 10_000L,
                com.quietledger.app.core.engine.notify.PackageWhitelist.WECHAT,
                CaptureSource.WECHAT_NOTIF,
            ),
        )
        val vm = com.quietledger.app.feature.ledger.ledger.LedgerViewModel(db, LedgerZone.current)
        assertTrue(
            vm.convertExpenseToTransferInTx(notifyTxId, campus.id, noon + 20_000L)
                is com.quietledger.app.feature.ledger.ledger.LedgerViewModel.ConvertToTransferResult.Converted,
        )

        // WECHAT -> CAMPUS 的转出流水，不能拦住同分钟 WECHAT 的一笔 +¥50.00 收入
        val oppositeIncome = WeChatAccessibilityCoordinator.handleBillRows(
            db,
            listOf(WeChatBillRow("微信转账-张三", PaymentKind.TRANSFER_IN, 5_000L, noon)),
            noon + 30_000L,
        )
        assertTrue(oppositeIncome.single().created)
        assertEquals(2, db.transactionDao().count())

        // 而以 WECHAT 为 targetAccountId 的转入内部转账，必须与同分钟 +¥88.00 账单入账去重，绝不双倍加余额
        val t2 = noon + 600_000L
        db.accountDao().upsertAccount(
            com.quietledger.app.core.database.entity.AccountEntity(
                name = "招商银行卡",
                type = AccountType.BANK_CARD,
                kind = AccountKind.ASSET,
                accountKey = "CMB_4601",
                bankName = "招商银行",
                cardLast4 = "4601",
                balanceCents = 50_000L,
            ),
        )
        val cmb = db.accountDao().findByAccountKey("CMB_4601")!!
        val beforeWx = balance()!!
        val inboundTransferId = db.transactionDao().insert(
            TransactionEntity(
                type = TxType.TRANSFER,
                amountCents = 8_800L,
                effectiveAmountCents = 0L,
                accountId = cmb.id,
                targetAccountId = wechat.id,
                merchantRaw = "银行卡提现",
                merchantNormalized = "银行卡提现",
                itemTitle = "银行卡提现",
                categoryId = "social_transfer",
                classifyTier = ClassifyTier.TIER1_MEMORY,
                reviewStatus = ReviewStatus.USER_CONFIRMED,
                enrichmentState = EnrichmentState.ENRICHED,
                dedupHash = DedupHash.txHash(t2 + 12_000L, 8_800L, "银行卡提现"),
                occurredAt = t2 + 12_000L,
                createdAt = t2 + 12_000L,
                balanceApplied = true,
            ),
        )
        val creditDedup = WeChatAccessibilityCoordinator.handleBillRows(
            db,
            listOf(WeChatBillRow("零钱提现到账", PaymentKind.TRANSFER_IN, 8_800L, t2)),
            t2 + 30_000L,
        )
        assertFalse(creditDedup.single().created)
        assertEquals(inboundTransferId, creditDedup.single().txId)
        assertEquals(beforeWx, balance())
    }

    @Test fun testStatsEntryOnWeChatBillListStillSyncsOnceAcrossLanguages() = runBlocking {
        seed(10_000L)
        val rows = listOf(
            "支出￥8.00", "收入￥0.00",
            "示例书店,1月5日11点15分,支出5.00元,按钮。点按两次并按住可长按",
            "示例茶铺,1月5日10点2分,支出3.00元,按钮。",
        )
        val headers = listOf(
            listOf("账单", "筛选交易", "查找交易", "收支统计"),
            listOf("账单", "收支统计,按钮。点按两次即可激活"),
            listOf("賬單", "統計"),
        )
        headers.forEachIndexed { index, header ->
            val page = header + rows
            assertTrue(WeChatNavNavigator.isBillPage(page, noon))
            assertNull(WeChatNavNavigator.nextTarget(page, noon))
            assertFalse(WeChatBillParser.isReportOrStatsPage(page))
            val stats = WeChatAccessibilityHandler().handleScreenWithStats(db, page, noon, noon - 500L, false)
            assertEquals(2, stats.parsedRows)
            assertEquals(if (index == 0) 2 else 0, stats.inserted)
            assertEquals(2, db.transactionDao().count())
            assertEquals(9_200L, balance())
        }
    }

    @Test fun testStatsEntryOnFlatBillListKeepsOnlyTimedTransactions() {
        val page = listOf("账单", "收支统计", "全部交易", "今天 11:20", "示例书店", "-5.00")
        assertTrue(WeChatNavNavigator.isBillPage(page, noon))
        val row = WeChatBillParser.parseNodes(page, noon).single()
        assertEquals("示例书店", row.title)
        assertEquals(500L, row.amountCents)
    }

    @Test fun testStatsEntryCannotOverrideReportOrChatGuards() {
        val summary = listOf("账单", "收支统计", "支出￥8.00", "收入￥0.00")
        val rows = listOf("示例书店,1月5日11点15分,支出5.00元", "示例茶铺,1月5日10点2分,支出3.00元")
        val reports = listOf(
            summary,
            summary + "全部交易",
            summary + "全部交易" + "¥8.00",
            summary + listOf("全部交易", "更新于 11:20", "餐饮", "¥8.00"),
            summary + "月账单" + rows,
            summary + "支出排行榜" + rows,
            summary + "年度账单" + rows,
        )
        for (page in reports) {
            assertTrue(WeChatBillParser.isReportOrStatsPage(page))
            assertFalse(WeChatNavNavigator.isBillPage(page, noon))
            assertTrue(WeChatBillParser.parseNodes(page, noon).isEmpty())
        }
        assertFalse(WeChatNavNavigator.isBillPage(summary + "Weixin Pay" + rows, noon))
    }

    /** 回归：微信月账单/年度账单统计与排行榜页面（含繁简体、无时间汇总金额与 1~10 排行序号）绝不误抓为流水。 */
    @Test fun testWeChatAnnualAndMonthlyReportPagesAreNeverParsedAsBillsOrPayments() = runBlocking {
        seed(50_000L)
        val reportAt = noon + 3_600_000L
        val monthlyReportTexts = listOf(
            "月賬單",
            "全部交易",
            "共支出52筆，合計",
            "¥2,678.65",
            "每月支出對比",
            "¥1,240.25",
            "¥641.20",
            "消費支出",
            "¥146.20",
            "轉賬",
            "¥33.85",
            "Weixin紅包",
            "¥0.32",
            "當月支出排行榜(前10名)",
            "1",
            "出行示例平台",
            "¥574.00",
            "2",
            "美团平台商户",
            "¥453.67",
            "10",
            "松风校园服务",
            "¥80.00",
        )
        val annualReportTexts = listOf(
            "年度賬單",
            "月賬單",
            "共支出404筆，合計",
            "¥12,560.32",
            "消費支出",
            "¥11,732.00",
            "轉賬",
            "¥827.92",
            "Weixin紅包",
            "¥0.40",
        )
        val handler = com.quietledger.app.feature.capture.accessibility.WeChatAccessibilityHandler()
        for (texts in listOf(monthlyReportTexts, annualReportTexts)) {
            assertTrue(WeChatBillParser.isReportOrStatsPage(texts))
            assertFalse(WeChatBillParser.looksLikeBillPage(texts))
            assertTrue(WeChatBillParser.parseNodes(texts, reportAt).isEmpty())
            assertFalse(com.quietledger.app.feature.capture.accessibility.WeChatNavNavigator.isBillPage(texts, reportAt))
            assertNull(WeChatPageParser.parse(texts, reportAt))
            assertNull(WeChatPageParser.parseCheckoutSheet(texts, reportAt))
            assertFalse(WeChatPageParser.isReturnedToChatWindow(texts))
            assertEquals(0, handler.handleScreen(db, texts, reportAt, reportAt - 500L, isScrolled = false))
            assertEquals(0, handler.handlePassiveScreen(db, texts, reportAt))
        }
        // 即便手动调用了含「全部交易」页头的扁平文本，缺少时间锚点与纯数字序号的行也绝不回退 pageAt 伪造入库
        val missingTimeAndBareNumber = listOf("全部交易", "排行榜", "1", "东北大学", "¥100.00")
        assertTrue(WeChatBillParser.parseNodes(missingTimeAndBareNumber, reportAt).isEmpty())
        assertEquals(0, db.transactionDao().count())
        assertEquals(50_000L, balance())
    }
}
