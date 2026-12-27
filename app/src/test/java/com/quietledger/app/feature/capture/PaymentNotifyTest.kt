package com.quietledger.app.feature.capture

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.engine.ledger.StatsRules
import com.quietledger.app.core.engine.notify.NotificationPayload
import com.quietledger.app.core.engine.notify.PackageWhitelist
import com.quietledger.app.core.engine.payment.AlipayParser
import com.quietledger.app.core.engine.payment.CaptureDecision
import com.quietledger.app.core.engine.payment.PayChannel
import com.quietledger.app.core.engine.payment.PaymentIntent
import com.quietledger.app.core.engine.payment.PaymentKind
import com.quietledger.app.core.engine.payment.PaymentRouter
import com.quietledger.app.core.engine.payment.WechatPayParser
import com.quietledger.app.core.model.CaptureSource
import com.quietledger.app.core.model.DedupHash
import com.quietledger.app.core.model.EnrichmentState
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.TxType
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.async
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** SPEC §3.3 第 1 层：零钱直录、零钱通合并、缺金额降级、退款待匹配、营销/账单文案拦截。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PaymentNotifyTest {
    private val postTime = 1_766_100_000_000L
    private lateinit var db: AppDatabase

    @Before fun setUp() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(ctx, AppDatabase::class.java)
            .allowMainThreadQueries().addCallback(AppDatabase.SEED_CALLBACK).build()
        val rules = ctx.assets.open("rules/categories_v1.json").bufferedReader().use { it.readText() }
        LedgerCaptureBridge.installRules(rules)
        runBlocking {
            db.accountDao().findByAccountKey("ALIPAY_BALANCE")?.let { db.accountDao().setEnabled(it.id, true) }
        }
    }
    @After fun tearDown() { LedgerCaptureBridge.uninstall(db); db.close() }

    private fun payload(pkg: String, text: String, lines: List<String> = emptyList(), title: String = "微信支付") =
        NotificationPayload(pkg, title, text, lines, postTime)
    private fun wechat(text: String, lines: List<String> = emptyList()) = payload(PackageWhitelist.WECHAT, text, lines)
    private fun alipay(text: String) = payload(PackageWhitelist.ALIPAY, text, title = "支付宝")
    private fun intentOf(p: NotificationPayload) = (PaymentRouter.route(p) as CaptureDecision.DirectRecord).intent
    private suspend fun accountId(key: String) = db.accountDao().findByAccountKey(key)!!.id
    private suspend fun balanceOf(key: String) = db.accountDao().findByAccountKey(key)!!.balanceCents
    private suspend fun record(intent: PaymentIntent) = LedgerCaptureBridge.persistPaymentInto(db, intent)
    private suspend fun seed(key: String, cents: Long) = db.accountDao().updateBalance(accountId(key), cents, postTime - 1)

    /** 零钱支付：金额到分、落 WECHAT_BALANCE、来源 WECHAT_NOTIF，并真的扣减钱包余额。 */
    @Test fun testWechatBalancePaymentRecordedAndWalletDebited() = runBlocking {
        seed("WECHAT_BALANCE", 10_000L); val intent = intentOf(wechat("支付成功 ¥12.00 商户名称：瑞幸咖啡 支付方式：零钱"))
        assertEquals(1_200L, intent.amountCents); assertEquals("瑞幸咖啡", intent.merchantRaw); assertEquals("零钱", intent.payMethod)
        assertEquals("WECHAT_BALANCE", intent.accountKey); assertEquals(TxType.EXPENSE, intent.type)
        assertEquals(CaptureSource.WECHAT_NOTIF, intent.captureSource); assertEquals(PayChannel.WECHAT, intent.channel)
        val tx = db.transactionDao().findById(record(intent))!!
        assertEquals(1_200L, tx.amountCents); assertEquals(1_200L, tx.effectiveAmountCents); assertEquals("瑞幸咖啡", tx.merchantRaw)
        // 接入 Classifier 后「瑞幸咖啡」命中 rules/categories_v1.json 的「瑞幸」→ dining + AUTO_CONFIRMED
        assertEquals("dining", tx.categoryId); assertEquals(ReviewStatus.AUTO_CONFIRMED, tx.reviewStatus); assertEquals(EnrichmentState.RAW, tx.enrichmentState)
        assertEquals(8_800L, balanceOf("WECHAT_BALANCE")); assertEquals(1, db.rawCaptureEventDao().count())
    }
    /** 零钱通与零钱共用同一账户，支付方式不进指纹（同笔重复推送不因渠道文案差异重复入账）。 */
    @Test fun testWechatLingqiantongMergesIntoBalanceAccount() {
        val a = intentOf(wechat("支付成功 ¥30.00 商户名称：美团 支付方式：零钱"))
        val b = intentOf(wechat("支付成功 ¥30.00 商户名称：美团 支付方式：零钱通"))
        assertEquals("WECHAT_BALANCE", a.accountKey); assertEquals("WECHAT_BALANCE", b.accountKey)
        assertEquals("零钱", a.payMethod); assertEquals("零钱通", b.payMethod)
        assertEquals(PaymentKind.PAYMENT, a.kind); assertEquals(a.title, b.title)
    }
    /** 通知折叠/不含金额：只产降级标记，三张表都不得新增。 */
    @Test fun testMissingAmountYieldsFallbackAndNeverInserts() = runBlocking {
        LedgerCaptureBridge.install(db); val p = wechat("支付成功 商户名称：瑞幸咖啡 支付方式：零钱")
        val fallback = PaymentRouter.route(p) as CaptureDecision.NeedsAccessibilityFallback
        assertEquals(PackageWhitelist.WECHAT, fallback.packageName); assertEquals(postTime, fallback.capturedAt)
        assertEquals(PayChannel.WECHAT, fallback.channel)
        assertEquals(CaptureDecision.NeedsAccessibilityFallback.REASON_MISSING_AMOUNT, fallback.reason)
        val outcome = PaymentCaptureCoordinator.handle(p)
        assertTrue(outcome.recordedTxIds.isEmpty()); assertEquals(1, outcome.fallbacks.size)
        assertEquals(0, db.transactionDao().count()); assertEquals(0, db.rawCaptureEventDao().count()); assertEquals(0, db.pendingSignalDao().count())
    }
    /** 退款通知：回填 `refundOfTxId` 后 **不得抬高净收入**，且原支出净额真的下降（SPEC §4.2）。 */
    @Test fun testRefundNoticeLinksOriginAndNeverCountsAsIncome() = runBlocking {
        LedgerCaptureBridge.install(db); val payId = record(intentOf(wechat("支付成功 ¥18.00 商户名称：美团 支付方式：零钱")))
        val refundIntent = intentOf(wechat("微信支付 退款成功 ¥18.00 商户名称：美团"))
        assertEquals(PaymentKind.REFUND, refundIntent.kind); assertTrue(refundIntent.awaitingRefundMatch)
        val tx = db.transactionDao().findById(record(refundIntent))!!
        assertEquals(1_800L, tx.amountCents); assertEquals(payId, tx.refundOfTxId); assertEquals("美团", tx.itemTitle)
        assertEquals(TxType.INCOME, refundIntent.type); assertEquals(0L, StatsRules.netIncomeCents(listOf(SingleSourceLedger.toDomain(tx))))
        assertEquals(0L, db.transactionDao().findById(payId)!!.effectiveAmountCents)
        val all = listOf(db.transactionDao().findById(payId)!!, tx).map(SingleSourceLedger::toDomain)
        assertEquals(0L, StatsRules.netIncomeCents(all)); assertEquals(0L, StatsRules.netExpenseCents(all))
    }
    /** 无原支出可匹配时**绝不静默入账**：宁可不落行，也不把 18 元退款虚增成收入。 */
    @Test fun testUnmatchedRefundIsNotRecordedAsIncome() = runBlocking {
        assertEquals(0L, record(intentOf(wechat("微信支付 退款成功 ¥18.00 商户名称：美团"))))
        assertEquals(0, db.transactionDao().count())
        assertEquals(0L, StatsRules.netIncomeCents(db.transactionDao().findBetween(0L, postTime + 1).map(SingleSourceLedger::toDomain)))
    }
    /** 支付宝余额支付：落 ALIPAY_BALANCE、来源 ALIPAY_NOTIF，余额宝同样合并。 */
    @Test fun testAlipayBalancePaymentRecorded() = runBlocking {
        seed("ALIPAY_BALANCE", 5_000L); val direct = intentOf(alipay("支付成功 ¥25.50 商户名称：淘宝 支付方式：余额"))
        assertEquals("ALIPAY_BALANCE", intentOf(alipay("支付成功 ¥25.50 商户名称：淘宝 支付方式：余额宝")).accountKey)
        assertEquals("ALIPAY_BALANCE", direct.accountKey); assertEquals(CaptureSource.ALIPAY_NOTIF, direct.captureSource)
        assertEquals(2_550L, db.transactionDao().findById(record(direct))!!.amountCents)
        assertEquals(2_450L, balanceOf("ALIPAY_BALANCE"))
    }
    /** 花呗与银行卡付款不属第 1 层：既不直录也不产降级标记（花呗 Phase 4、银行卡归招行推送）。 */
    @Test fun testNonWalletMethodsProduceNothing() {
        for (text in listOf("支付成功 ¥25.50 商户名称：淘宝 支付方式：花呗",
            "支付成功 ¥25.50 商户名称：淘宝 支付方式：招商银行储蓄卡(4601)",
            "支付成功 ¥25.50 商户名称：淘宝 支付方式：信用卡")) assertTrue(text, PaymentRouter.routeAll(alipay(text)).isEmpty())
        for (text in listOf("支付成功 ¥25.50 商户名称：瑞幸 支付方式：工商银行储蓄卡",
            "零钱提现 ¥100.00 到账 招商银行储蓄卡")) assertTrue(text, PaymentRouter.routeAll(wechat(text)).isEmpty())
    }
    /** 微信红包/转账收发三态：发出记支出、收到记收入，均默认 social_transfer。 */
    @Test fun testRedPacketAndTransferDirections() {
        val out = intentOf(wechat("转账 ¥66.00 转给 张三 支付方式：零钱"))
        assertEquals(PaymentKind.TRANSFER_OUT, out.kind); assertEquals(TxType.EXPENSE, out.type); assertEquals("social_transfer", out.categoryId)
        val packetIn = intentOf(wechat("微信红包 已存入零钱 ¥8.88 收款方 李四"))
        assertEquals(PaymentKind.RED_PACKET_IN, packetIn.kind); assertEquals(TxType.INCOME, packetIn.type); assertEquals("social_transfer", packetIn.categoryId)
        val received = intentOf(wechat("已收款 ¥20.00 转账 王五"))
        assertEquals(PaymentKind.TRANSFER_IN, received.kind); assertEquals(TxType.INCOME, received.type)
    }
    /** 折叠通知逐条解析：两笔金额各出 1 条，绝不拼串后只取第一笔。 */
    @Test fun testFoldedPaymentLinesParsedIndividually() {
        val lines = listOf("支付成功 ¥11.00 商户名称：瑞幸 支付方式：零钱", "支付成功 ¥22.00 商户名称：蜜雪冰城 支付方式：零钱")
        val intents = WechatPayParser.parse(wechat("[2条]", lines)).map { (it as CaptureDecision.DirectRecord).intent }
        assertEquals(listOf(1_100L, 2_200L), intents.map { it.amountCents })
        assertEquals(listOf("瑞幸", "蜜雪冰城"), intents.map { it.merchantRaw }); assertEquals(0, AlipayParser.parse(wechat("[2条]", lines)).size)
    }
    /** 重复推送幂等：交易 1 行、原始事件 1 条、余额只扣一次，且返回同一 id。 */
    @Test fun testDuplicateDeliveryIsIdempotent() = runBlocking {
        seed("WECHAT_BALANCE", 10_000L)
        val intent = intentOf(wechat("支付成功 ¥12.00 商户名称：瑞幸咖啡 支付方式：零钱")); val first = record(intent)
        assertEquals(first, record(intent)); assertEquals(1, db.transactionDao().count()); assertEquals(1, db.rawCaptureEventDao().count())
        assertEquals(DedupHash.txHash(postTime, 1_200L, "瑞幸咖啡"), db.transactionDao().findById(first)!!.dedupHash)
        assertEquals(8_800L, balanceOf("WECHAT_BALANCE"))
    }
    @Test fun replayAndFiveSecondWindowHandleBothWalletsAndPreserveBalances() = runBlocking {
        LedgerCaptureBridge.install(db)
        val dao = db.transactionDao()
        for (channel in PayChannel.entries) {
            val key = channel.accountKey
            seed(key, 10_000L)
            val intent = if (channel == PayChannel.WECHAT) intentOf(wechat("支付成功 ¥12.00 商户名称：瑞幸咖啡 支付方式：零钱"))
                else intentOf(alipay("支付成功 ¥12.00 商户名称：瑞幸咖啡 支付方式：余额"))
            suspend fun post(id: String, event: PaymentIntent) = PaymentCaptureCoordinator.record(
                listOf(CaptureDecision.DirectRecord(event)), id).recordedTxIds
            val original = post("first", intent).single()
            assertEquals(original, post("first", intent.copy(capturedAt = postTime + 65_000L)).single())
            assertTrue(dao.reviews().isEmpty())
            val refresh = intent.copy(capturedAt = postTime + 3000L, merchantRaw = "瑞幸咖啡校园店")
            assertTrue(post("second", refresh).isEmpty())
            assertTrue(post("second", refresh.copy(capturedAt = postTime + 9000L)).isEmpty())
            val review = dao.reviews().single()
            assertEquals(original, review.originTxId)
            assertEquals(accountId(key), review.accountId)
            assertEquals(8800L, balanceOf(key))
            assertTrue(WalletNotificationGuard.resolve(db, review.dedupHash, original))
            assertTrue(post("second", refresh.copy(capturedAt = postTime + 60_000L)).isEmpty())
            assertTrue(dao.reviews().isEmpty())
            assertTrue(post("third", intent.copy(capturedAt = postTime + 5000L)).isEmpty())
            val real = dao.reviews().single()
            assertTrue(WalletNotificationGuard.resolve(db, real.dedupHash, null))
            assertTrue(!WalletNotificationGuard.resolve(db, real.dedupHash, null))
            assertEquals(7600L, balanceOf(key))
            post("third", intent.copy(capturedAt = postTime + 10_001L))
            assertEquals(7600L, balanceOf(key))
            assertTrue(dao.reviews().isEmpty())
        }
        assertEquals(4, dao.count())
    }

    @Test fun differentIdentityAtSameTimeDoesNotCollapseAndOtherAmountsAndDirectionsPass() = runBlocking {
        seed("WECHAT_BALANCE", 10_000L)
        val a = intentOf(wechat("支付成功 ¥12.00 商户名称：瑞幸咖啡 支付方式：零钱"))
        val dbDao = db.transactionDao()
        suspend fun post(id: String, intent: PaymentIntent) = LedgerCaptureBridge.persistPaymentInto(db, intent, id)
        val jobs = listOf("a", "b").map { async(kotlinx.coroutines.Dispatchers.Default) { post(it, a) } }
        assertEquals(1, jobs.map { it.await() }.count { it > 0 })
        assertEquals(8800L, balanceOf(a.accountKey))
        val review = dbDao.reviews().single()
        assertTrue(post("d", a.copy(amountCents = 600L)) > 0)
        val income = a.copy(kind = PaymentKind.TRANSFER_IN)
        assertTrue(post("e", income) > 0)
        assertEquals(0L, post("f", income.copy(capturedAt = postTime + 1000)))
        val credit = dbDao.reviews().single { it.isCredit }
        assertTrue(!WalletNotificationGuard.resolve(db, credit.dedupHash, review.originTxId))
        assertTrue(WalletNotificationGuard.resolve(db, credit.dedupHash, null))
        assertEquals(10_000L - 1200L - 600L + 2400L, balanceOf(a.accountKey))
        assertEquals(1, dbDao.reviews().size)
        assertEquals(4, dbDao.count())
    }

    @Test fun unmatchedRefundReplayDoesNotCreateRepeatedSignals() = runBlocking {
        val intent = intentOf(wechat("微信支付 退款成功 ¥18.00 商户名称：美团"))
        repeat(2) {
            LedgerCaptureBridge.persistPaymentInto(db, intent.copy(capturedAt = postTime + 90_000L * it), "refund")
        }
        assertEquals(0, db.pendingSignalDao().count())
        assertEquals(0, db.transactionDao().count())
        assertTrue(AccountRefundLedger.isRefundReview(db.transactionDao().reviews().single().dedupHash))
    }

    @Test fun placeholderOutsideFiveSecondsDoesNotSwallowAnotherPurchase() = runBlocking {
        val a = intentOf(alipay("支付成功 ¥25.50 商户名称：淘宝 支付方式：余额")).copy(merchantRaw = "支付")
        seed(a.accountKey, 10_000L)
        assertTrue(record(a) > 0)
        assertTrue(record(a.copy(capturedAt = postTime + 5001L)) > 0)
        assertEquals(4900L, balanceOf(a.accountKey))
        assertTrue(db.transactionDao().reviews().isEmpty())
    }

    /** 非白名单与营销文案一律不产裁决；微信/支付宝互不串台。 */
    @Test fun testForeignPackagesAndMarketingIgnored() {
        for (pkg in listOf("com.android.mms", "com.tencent.mobileqq", PackageWhitelist.PINDUODUO))
            assertTrue(pkg, PaymentRouter.routeAll(payload(pkg, "支付成功 ¥12.00 商户名称：瑞幸")).isEmpty())
        assertTrue(WechatPayParser.parse(alipay("支付成功 ¥9.90 商户名称：淘宝 支付方式：余额")).isEmpty())
        assertTrue(AlipayParser.parse(wechat("支付成功 ¥9.90 商户名称：瑞幸 支付方式：零钱")).isEmpty())
        for (text in listOf("您有一笔新订单", "优惠券已到账", "账户安全提醒")) assertTrue(text, PaymentRouter.routeAll(wechat(text)).isEmpty())
        assertNotEquals(PayChannel.WECHAT.accountKey, PayChannel.ALIPAY.accountKey)
    }
    /** S10-1 / S10-5 硬断言：营销话术与账单/凭证/汇总文案（含裸「消费」）都不得变成支出或扣余额。 */
    @Test fun testMarketingAndReceiptWordingNeverBecomesExpense() = runBlocking {
        val marketing = listOf("微信支付有优惠：满100元减20元，点击领取", "微信支付 立减金已到账，最高可减50元",
            "支付宝支付有优惠：满200元减30元，点击领取", "微信支付 优惠券已到账，本周有效")
        val statements = listOf("微信支付凭证 本月消费 ¥888.00，点击查看账单", "本月消费 ¥888.00 点击查看账单",
            "微信消费报告 本月共消费 ¥1,234.00 点击查看", "支付宝 本月消费汇总 ¥666.00，点击查看账单")
        for (text in marketing + statements) {
            assertTrue(text, PaymentRouter.routeAll(wechat(text)).isEmpty()); assertTrue(text, PaymentRouter.routeAll(alipay(text)).isEmpty())
        }
        LedgerCaptureBridge.install(db); seed("WECHAT_BALANCE", 10_000L)
        for (text in marketing + statements) PaymentCaptureCoordinator.handle(wechat(text))
        assertEquals(0, db.transactionDao().count()); assertEquals(0, db.rawCaptureEventDao().count())
        assertEquals(0, db.pendingSignalDao().count()); assertEquals(10_000L, balanceOf("WECHAT_BALANCE"))
        val receipt = intentOf(wechat("微信支付收款到账 ¥66.00")); assertEquals(PaymentKind.RECEIPT_IN, receipt.kind)
        assertEquals(TxType.INCOME, receipt.type); assertEquals(6_600L, receipt.amountCents); assertEquals("WECHAT_BALANCE", receipt.accountKey)
        assertEquals(TxType.INCOME, db.transactionDao().findById(record(receipt))!!.type); assertEquals(16_600L, balanceOf("WECHAT_BALANCE"))
    }
    /** S10-6：单源直录在事务内完成，扣余额走原子 SQL——连扣两笔（含复用陈旧账户快照）都不得丢失扣减。 */
    @Test fun testConsecutiveDebitsAccumulateWithoutLostUpdate() = runBlocking {
        seed("WECHAT_BALANCE", 10_000L)
        record(intentOf(wechat("支付成功 ¥12.00 商户名称：瑞幸 支付方式：零钱")))
        record(intentOf(wechat("支付成功 ¥22.00 商户名称：蜜雪冰城 支付方式：零钱")))
        assertEquals(2, db.transactionDao().count()); assertEquals(2, db.rawCaptureEventDao().count()); assertEquals(6_600L, balanceOf("WECHAT_BALANCE"))
        // 旧实现是「读 balance → 覆盖写」：同一份陈旧 AccountEntity 连扣两次只会扣一笔，原子 UPDATE 必须扣两次。
        val stale = db.accountDao().findByAccountKey("WECHAT_BALANCE")!!
        SingleSourceLedger.applyWalletDelta(db, stale, intentOf(wechat("支付成功 ¥1.00 商户名称：A 支付方式：零钱")))
        SingleSourceLedger.applyWalletDelta(db, stale, intentOf(wechat("支付成功 ¥2.00 商户名称：B 支付方式：零钱")))
        assertEquals(6_300L, balanceOf("WECHAT_BALANCE"))
        SingleSourceLedger.applyWalletDelta(db, stale, intentOf(wechat("支付成功 ¥9,999.00 商户名称：C 支付方式：零钱")))
        assertEquals(-993_600L, balanceOf("WECHAT_BALANCE")) // 取消夹零，保留真实有符号负余额
    }
}
