package com.quietledger.app.feature.capture

import android.app.Notification
import android.content.Context
import android.service.notification.StatusBarNotification
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.QuietLedgerApp
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.entity.AccountEntity
import com.quietledger.app.core.engine.classify.CategoryRulesSource
import com.quietledger.app.core.engine.notify.BankApp
import com.quietledger.app.core.engine.notify.NotificationPayload
import com.quietledger.app.core.engine.notify.NotificationRouter
import com.quietledger.app.core.engine.notify.NotifyEvent
import com.quietledger.app.core.engine.notify.PackageWhitelist
import com.quietledger.app.core.engine.payment.AlipayBillPageParser
import com.quietledger.app.core.engine.payment.AlipayPayment
import com.quietledger.app.core.engine.payment.PayChannel
import com.quietledger.app.core.engine.payment.PaymentIntent
import com.quietledger.app.core.engine.payment.PaymentKind
import com.quietledger.app.core.engine.payment.PaymentRouter
import com.quietledger.app.core.engine.wechat.WeChatBillRow
import com.quietledger.app.core.model.AccountKind
import com.quietledger.app.core.model.AccountType
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.TxType
import com.quietledger.app.feature.capture.BankNotificationLedger.Outcome
import com.quietledger.app.feature.capture.accessibility.AlipayBillWriter
import com.quietledger.app.feature.capture.review.CmbBillWriter
import com.quietledger.app.feature.capture.accessibility.WeChatAccessibilityCoordinator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDateTime
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BankNotificationLedgerTest {
    private lateinit var db: AppDatabase
    private val capture = BankNotificationCapture()
    private val zone = ZoneId.of("Asia/Shanghai")
    private val at = LocalDateTime.of(2026, 12, 27, 11, 10).atZone(zone).toInstant().toEpochMilli()
    private val accounts get() = db.accountDao()
    private val dao get() = db.transactionDao()
    private val debit = "尾号1234消费12.00元，商户：青竹书店，余额9,999.00元"
    private val credit = "尾号1234工资入账12.00元，余额8,888.00元"
    private var bank = 0L

    @Before fun prepare() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries().addCallback(AppDatabase.SEED_CALLBACK).build()
        CategoryRulesSource.resetForTest()
        LedgerCaptureBridge.installRules(context.assets.open(QuietLedgerApp.RULES_ASSET).bufferedReader().use { it.readText() })
        runBlocking {
            bank = card("中国工商银行")
            PayChannel.entries.forEach {
                accounts.setEnabled(wallet(it), true)
                accounts.updateBalance(wallet(it), 10_000L, at)
            }
        }
    }

    @After fun close() {
        db.close()
        CategoryRulesSource.resetForTest()
    }

    private suspend fun card(name: String, tail: String = "1234", enabled: Boolean = true) =
        accounts.upsertAccount(AccountEntity(name = name + tail, type = AccountType.BANK_CARD,
            kind = AccountKind.ASSET, accountKey = "card-$name-$tail", bankName = name, cardLast4 = tail,
            balanceCents = 10_000L, isEnabled = enabled))
    private suspend fun balance(id: Long) = accounts.findById(id)!!.balanceCents!!
    private suspend fun wallet(channel: PayChannel) = accounts.findByAccountKey(channel.accountKey)!!.id
    private suspend fun rows() = dao.findBetween(0L, at + 86_400_000L)
    private suspend fun post(
        body: String = debit, key: String = "a", time: Long = at, stamp: Long = time,
        issuer: BankApp = BankApp.ICBC, lines: List<String> = emptyList(),
        inbox: BankNotificationCapture = capture,
    ) = inbox.receive(db, issuer, key, stamp) {
        NotificationPayload(issuer.packageName, issuer.label, body, lines, time)
    }

    private suspend fun pay(
        channel: PayChannel, time: Long, method: String = "", identity: String = "order-$time",
        merchant: String = "青竹书店",
    ) = LedgerCaptureBridge.persistPaymentInto(db, PaymentIntent(
        channel, PaymentKind.PAYMENT, 1200L, merchant, method, time,
        if (channel == PayChannel.ALIPAY) PackageWhitelist.ALIPAY else PackageWhitelist.WECHAT,
    ), identity)

    // S = 银行短信，A = 银行 App，P = 支付平台。检查全部到达顺序和实际余额。
    @Test fun threeSourcesWithDelays() = runBlocking {
        val problems = mutableListOf<String>()
        var index = 0
        for (channel in PayChannel.entries) {
            for (offsets in listOf(listOf(0L, 1000L, 75000L), listOf(0L, 65000L, 75000L), listOf(0L, 30000L, 119000L))) {
                for (order in listOf("SAP","SPA","ASP","APS","PSA","PAS")) {
                    val start = at + index++ * 600000L
                    val before = balance(bank) + balance(wallet(channel))
                    val count = dao.count()
                    val body = "尾号1234通过${channel.label}快捷支付12.00元，商户：青竹书店，余额100.00元"
                    order.forEachIndexed { i, source ->
                        val moment = start + offsets[i]
                        when (source) {
                            'S' -> BankSms.handle(db, "95588", body, moment)
                            'A' -> post(body, key="app-$moment", time=moment)
                            'P' -> pay(channel, moment)
                        }
                    }
                    val charged = before - balance(bank) - balance(wallet(channel))
                    val entries = dao.count() - count
                    if (charged != 1200L || entries != 1)
                        problems += "$channel $order $offsets cents=$charged count=$entries"
                }
            }
        }
        assertTrue(problems.joinToString(), problems.isEmpty())
    }

    @Test fun smsAppAndAlipayChargeOnceInAllSixOrders() = runBlocking {
        val body = "【工商银行】尾号1234通过支付宝快捷支付12.00元，商户：青竹书店，余额100.00元"
        listOf("SAP", "SPA", "ASP", "APS", "PSA", "PAS").forEachIndexed { i, order ->
            val time = at + i * 300_000L
            order.forEachIndexed { j, source ->
                val whenMs = time + j * 10_000
                when (source) {
                    'S' -> repeat(2) { BankSms.handle(db, "+8695588", body, whenMs) }
                    'A' -> post(body, time = whenMs)
                    'P' -> pay(PayChannel.ALIPAY, whenMs)
                }
            }
            assertEquals(order, i + 1, dao.count())
            assertEquals(order, 10_000L - (i + 1) * 1200L, balance(bank))
            assertEquals(order, 10_000L, balance(wallet(PayChannel.ALIPAY)))
        }
    }

    @Test fun smsRejectsUnknownSendersCodesAndWrongCards() = runBlocking {
        for (sender in listOf("10695588", "1".repeat(11), "95533", "工商银行")) {
            BankSms.handle(db, sender, debit, at)
        }
        listOf("验证码123456，$debit", "交易失败，$debit", "尾号1234可用余额99元", "消费12元",
            "尾号4321消费12元", "尾号1234消费12元，另消费9元", "尾号1234消费USD12元").forEach {
            BankSms.handle(db, "95588", it, at)
        }
        assertEquals(0, dao.count())
        assertTrue(dao.reviews().isEmpty())
        BankSms.handle(db, "95588", credit, at)
        assertEquals(11_200L, balance(bank))
        assertEquals(1, dao.count())
    }

    @Test fun smsDelayedAfterBankCanBeLinkedWithoutAnotherDebit() = runBlocking {
        post()
        BankSms.handle(db, "95588", "您1234账户消费12元，余额88元【工商银行】", at + 95_000)
        val review = dao.reviews().single { !it.resolved }
        val original = rows().single()
        assertEquals(original.id, BankNotificationLedger.matches(db, review).single().id)
        assertTrue(BankNotificationLedger.resolve(db, review.dedupHash, original.id))
        assertEquals(8800L, balance(bank))
        assertEquals(1, dao.count())
    }

    @Test fun cmbSmsAndAppInBothOrders() = runBlocking {
        val cmb = card("招商银行", "5678")
        val body = "您尾号5678的账户消费人民币12.00元，余额800元【招商银行】"
        suspend fun app(time: Long) {
            val event = NotifyEvent.CmbDebit("5678", 1200, "青竹书店", time, PackageWhitelist.CMB)
            val trace = CmbNotificationGuard.Trace(LedgerCaptureBridge.persistInto(db, event), "app-$time")
            CmbCaptureCoordinator.record(db, event, LedgerCaptureBridge.rulesJson, trace = trace)
        }
        BankSms.handle(db, "95555", body, at)
        app(at + 30_000)
        app(at + 300_000)
        BankSms.handle(db, "95555", body, at + 350_000)
        assertEquals(7600L, balance(cmb))
        assertEquals(2, dao.count())
        assertEquals(2, dao.reviews().count { !it.resolved })
    }

    @Test fun smsRequiresBothOptInAndSystemPermission() {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        val permission = android.Manifest.permission.RECEIVE_SMS
        val shadow = org.robolectric.Shadows.shadowOf(app)
        shadow.grantPermissions(permission)
        assertFalse(BankSms.enabled(app))
        BankSms.setEnabled(app, true)
        assertTrue(BankSms.enabled(app))
        shadow.denyPermissions(permission)
        assertFalse(BankSms.enabled(app))
        BankSms.setEnabled(app, false)
        shadow.grantPermissions(permission)
        assertFalse(BankSms.enabled(app))
    }

    @Test fun thirteenBanksSameSuffixIndependentAndReplaySafe() = runBlocking {
        BankApp.entries.forEach { app ->
            val cardId = if (app == BankApp.ICBC) bank else card(app.label)
            assertEquals(Outcome.INSERTED, post(issuer = app).single())
            assertEquals(Outcome.REPLAY, post(issuer = app, inbox = BankNotificationCapture()).single())
            assertEquals(8800L, balance(cardId))
            assertEquals(Outcome.INSERTED, post(credit, issuer = app).single())
            assertEquals(10000L, balance(cardId))
        }
        assertEquals(BankApp.entries.size * 2, dao.count())
        assertTrue(dao.reviews().isEmpty())
        val traces = db.rawCaptureEventDao().recentNotifications(at, at, 1200, "BANK_DEBIT")
        assertEquals(BankApp.entries.map { it.packageName }.toSet(), traces.map { it.packageName }.toSet())
        assertTrue(traces.none { "青竹" in it.rawTextSanitized || "余额" in it.rawTextSanitized })
    }

    @Test fun platformListenerAcceptsThirteenIssuersAndIgnoresRemovedApp() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val controller = Robolectric.buildService(LedgerNotificationListener::class.java)
        val listener = controller.get()
        listener.connectForTest()
        LedgerCaptureBridge.install(db)
        try {
            fun send(pkg: String, id: Int, builder: Notification.Builder) {
                val notification = builder.setWhen(at).build()
                listener.onNotificationPosted(StatusBarNotification(pkg, pkg, id, null, 1000, 0, 0,
                    notification, android.os.Process.myUserHandle(), at))
            }
            fun builder() = Notification.Builder(context, "test").setContentTitle("动账提醒").setContentText(debit)
            card("招商银行")
            send("com.cmbchina.ccd.pluto.cmbActivity", 99, builder())
            for ((i, app) in BankApp.entries.withIndex()) {
                if (app != BankApp.ICBC) card(app.label)
                send(app.packageName, i, builder())
            }
            withTimeout(10_000L) { while (dao.count() < BankApp.entries.size) delay(10) }
            assertEquals(BankApp.entries.size, dao.count())
            val grouped = Notification.Builder(context, "test").setContentTitle("变动通知").setContentText("新增两条")
                .setStyle(Notification.InboxStyle().addLine("尾号1234消费9元").addLine("尾号1234消费9元"))
            send(BankApp.ICBC.packageName, 88, grouped)
            withTimeout(10_000L) { while (dao.reviews().isEmpty()) delay(10) }
            assertEquals(7900L, balance(bank))
            assertEquals(900L, dao.reviews().single().amountCents)
            assertEquals(14, dao.count())
        } finally {
            controller.destroy()
            LedgerCaptureBridge.uninstall(db)
        }
    }

    @Test fun differentTailAndAmountNeverHitFiveSecondGuard() = runBlocking {
        val second = card("工商银行", "4321")
        post()
        post(debit.replace("1234", "4321"), time = at + 1000L)
        post(debit.replace("12.00元", "9.00元"), time = at + 1800L)
        assertEquals(7900L, balance(bank))
        assertEquals(8800L, balance(second))
        assertEquals(3, dao.count())
        assertTrue(dao.reviews().isEmpty())
    }

    @Test fun disabledIssuerNeverReadsTextAndOtherTailCannotFallBack() = runBlocking {
        accounts.setEnabled(bank, false)
        card("中国银行")
        assertTrue(capture.receive(db, BankApp.ICBC, "a", at) { error("不应读取通知") }.isEmpty())
        card("工行", "4321")
        assertEquals(Outcome.SKIPPED, post().single())
        assertTrue(rows().isEmpty())
        assertTrue(dao.reviews().isEmpty())
        assertEquals(0, db.rawCaptureEventDao().count())
    }

    @Test fun missingTailNeedsAccountDecisionAndDisabledChoiceIsRejected() = runBlocking {
        val other = card("建行")
        val second = card("工行", "4321")
        assertEquals(Outcome.HELD, post("消费12.00元").single())
        val review = dao.reviews().single()
        assertEquals(0L, review.accountId)
        val event = BankNotificationLedger.movement(review)
        assertEquals(listOf(bank, second), BankNotificationLedger.choices(event, accounts.getAll()).map { it.id })
        assertFalse(BankNotificationLedger.resolve(db, review.dedupHash, null, other))
        accounts.setEnabled(second, false)
        assertFalse(BankNotificationLedger.resolve(db, review.dedupHash, null, second))
        assertEquals(0, dao.count())
        assertTrue(BankNotificationLedger.resolve(db, review.dedupHash, null, bank))
        assertEquals(8800L, balance(bank))
        assertEquals(Outcome.REPLAY, post("消费12.00元").single())
        assertEquals(Outcome.HELD, post("转入5元", "new").single())
        assertTrue(BankNotificationLedger.ignore(db, dao.reviews().single().dedupHash))
        assertEquals(Outcome.REPLAY, post("转入5元", "new").single())
        assertEquals(1, dao.count())
    }

    @Test fun fiveSecondsHoldsUntilMergeOrNewWithBothDirections() = runBlocking {
        assertEquals(Outcome.INSERTED, post().single())
        val original = rows().single()
        assertEquals(Outcome.REPLAY, post(debit.replace("青竹书店", "青竹书店一店"), time = at + 60_000L, stamp = at).single())
        assertEquals(Outcome.HELD, post(key = "b", time = at + 5000).single())
        val review = dao.reviews().single()
        assertEquals(original.id, BankNotificationLedger.matches(db, review).single().id)
        assertEquals(8800L, balance(bank))
        assertFalse(BankNotificationLedger.resolve(db, review.dedupHash, original.id + 999L))
        assertTrue(BankNotificationLedger.resolve(db, review.dedupHash, original.id))
        assertEquals(Outcome.REPLAY, post(key = "b", time = at + 5000).single())
        assertEquals(Outcome.HELD, post(key = "c", time = at + 1000).single())
        val key = dao.reviews().single().dedupHash
        assertTrue(BankNotificationLedger.resolve(db, key, null))
        assertFalse(BankNotificationLedger.resolve(db, key, null))
        assertEquals(7600L, balance(bank))
        assertEquals(Outcome.INSERTED, post(credit).single())
        assertEquals(Outcome.HELD, post(credit, key = "d", time = at + 2).single())
        assertEquals(8800L, balance(bank))
        assertEquals(Outcome.INSERTED, post(key = "e", time = at + 10001).single())
        assertEquals(4, dao.count())
    }

    @Test fun foldedLinesRepostedAndConcurrentCallbacksDoNotDoubleDebit() = runBlocking {
        val results = List(6) {
            async(Dispatchers.IO) { post(inbox = BankNotificationCapture()).single() }
        }.awaitAll()
        assertEquals(1, results.count { it == Outcome.INSERTED })
        assertEquals(5, results.count { it == Outcome.REPLAY })
        assertEquals(Outcome.REPLAY, post().single())
        assertEquals(listOf(Outcome.HELD, Outcome.INSERTED),
            post(time = at + 999, lines = listOf(debit, debit, credit)))
        assertTrue(post(time = at + 1300, lines = listOf(debit, debit, credit)).isEmpty())
        assertEquals(1, dao.reviews().size)
        assertEquals(2, dao.count())
        assertEquals(10000L, balance(bank))
    }

    @Test fun refundOnlyOffsetsMatchingCardAndUncertainRefundStaysInInbox() = runBlocking {
        post()
        val original = rows().single()
        val refund = "尾号1234消费退款12元，商户：青竹书店"
        assertEquals(Outcome.INSERTED, post(refund, "refund", at + 30_000).single())
        assertEquals(Outcome.REPLAY, post(refund, "refund", at + 30_000).single())
        assertEquals(original.id, rows().single { it.type == TxType.INCOME }.refundOfTxId)
        assertEquals(0L, dao.findById(original.id)!!.effectiveAmountCents)
        assertEquals(10000L, balance(bank))
        assertEquals(Outcome.HELD, post("尾号1234退款50.00元", "extra", at + 40_000).single())
        assertEquals(2, dao.count())
        assertTrue(AccountRefundLedger.isRefundReview(dao.reviews().single().dedupHash))
        assertEquals(10000L, balance(bank))
    }

    @Test fun bankFirstThenWechatOrAlipayOnlyFillsOnce() = runBlocking {
        for ((index, channel) in PayChannel.entries.withIndex()) {
            val time = at + index * 200_000L
            val body = "尾号1234通过${channel.label}快捷支付12.00元"
            assertEquals(Outcome.INSERTED, post(body, time = time).single())
            val tx = rows().single { it.occurredAt == time }
            assertEquals(tx.id, pay(channel, time + 2000))
            pay(channel, time + 2000)
            assertEquals("青竹书店", dao.findById(tx.id)!!.merchantRaw)
            assertEquals(10_000L, balance(wallet(channel)))
        }
        assertEquals(7600L, balance(bank))
        assertEquals(2, dao.count())
        assertTrue(dao.reviews().isEmpty())
    }

    @Test fun walletFirstReassignsOriginalWithoutSecondDebitInBothChannels() = runBlocking {
        for ((index, channel) in PayChannel.entries.withIndex()) {
            val time = at + index * 200_000L
            val id = pay(channel, time)
            assertEquals(8800L, balance(wallet(channel)))
            dao.updateExcludeFromBudget(id, true)
            val text = "尾号1234消费12元，商户：${channel.label}-青竹书店"
            assertEquals(Outcome.MERGED, post(text, time = time + 4500L).single())
            assertEquals(Outcome.REPLAY, post(text, time = time + 4500L).single())
            pay(channel, time)
            val original = dao.findById(id)!!
            assertEquals(bank, original.accountId)
            assertTrue(original.excludeFromBudget)
            assertEquals(10000L, balance(wallet(channel)))
        }
        assertEquals(7600L, balance(bank))
        assertEquals(2, dao.count())
        assertTrue(dao.reviews().isEmpty())
    }

    @Test fun calibratedWechatNoticeMovesToOrdinaryBankWithoutCreditingChange() = runBlocking {
        val wx = wallet(PayChannel.WECHAT)
        val id = pay(PayChannel.WECHAT, at)
        assertEquals(8_800L, balance(wx))
        accounts.updateBalance(wx, 10_000L, at + 5_000)
        repeat(2) { BankSms.handle(db, "95588", "尾号1234消费12元，商户：微信支付-青竹书店", at + 75_000) }
        assertEquals(id, rows().single().id)
        assertEquals(bank, rows().single().accountId)
        assertEquals(10_000L, balance(wx))
        assertEquals(8_800L, balance(bank))
        assertTrue(dao.reviews().isEmpty())

        // 校准只覆盖当时已有的暂扣。后来新收到的微信付款迁移时仍然需要恢复零钱。
        pay(PayChannel.WECHAT, at + 300_000)
        assertEquals(8_800L, balance(wx))
        assertEquals(Outcome.MERGED, post("尾号1234消费12元，商户：微信支付-青竹书店", time = at + 310_000).single())
        assertEquals(10_000L, balance(wx))
        assertEquals(7_600L, balance(bank))
    }

    @Test fun calibratedWechatNoticeMovesToCmbWithoutCreditingChange() = runBlocking {
        val cmb = card("招商银行", "5678")
        val wx = wallet(PayChannel.WECHAT)
        val id = pay(PayChannel.WECHAT, at)
        assertEquals(8_800L, balance(wx))
        accounts.updateBalance(wx, 7_654L, at + 2_000)
        repeat(2) { BankSms.handle(db, "95555", "尾号5678消费12元，商户：微信支付-青竹书店", at + 10_000) }
        assertEquals(id, rows().single().id)
        assertEquals(cmb, rows().single().accountId)
        assertEquals(7_654L, balance(wx))
        assertEquals(8_800L, balance(cmb))
        assertTrue(dao.reviews().isEmpty())
    }

    @Test fun calibrationDuringBankReviewSurvivesManualMergeForBothBanks() = runBlocking {
        val cmb = card("招商银行", "5678")
        val wx = wallet(PayChannel.WECHAT)
        val first = pay(PayChannel.WECHAT, at)
        BankSms.handle(db, "95588", "尾号1234账户微信支付消费12元", at + 10_000)
        accounts.updateBalance(wx, 9_123L, at + 15_000)
        assertTrue(BankNotificationLedger.resolve(db, dao.reviews().single().dedupHash, first))
        assertEquals(9_123L, balance(wx))
        assertEquals(8_800L, balance(bank))
        val second = pay(PayChannel.WECHAT, at + 300_000)
        BankSms.handle(db, "95555", "尾号5678账户微信支付消费12元", at + 310_000)
        accounts.updateBalance(wx, 7_321L, at + 315_000)
        assertTrue(CmbBillWriter.resolveDuplicate(db, dao.reviews().single().dedupHash, second))
        assertEquals(7_321L, balance(wx))
        assertEquals(8_800L, balance(cmb))
        assertEquals(2, dao.count())
        assertTrue(dao.reviews().isEmpty())
    }

    @Test fun cmbWithoutChannelAlsoPreservesCalibratedPlaceholderNotice() = runBlocking {
        val cmb = card("招商银行", "5678")
        val wx = wallet(PayChannel.WECHAT)
        val id = pay(PayChannel.WECHAT, at, merchant = "")
        accounts.updateBalance(wx, 9_000L, at + 2_000)
        BankSms.handle(db, "95555", "尾号5678消费12元，商户：青竹书店", at + 10_000)
        assertEquals(id, rows().single().id)
        assertEquals(cmb, rows().single().accountId)
        assertEquals(9_000L, balance(wx))
        assertEquals(8_800L, balance(cmb))
    }

    @Test fun explicitWalletPaymentsStaySeparateInEitherOrder() = runBlocking {
        var time = at
        for (channel in PayChannel.entries) {
            val method = if (channel == PayChannel.WECHAT) "零钱" else "余额"
            pay(channel, time, method)
            post(time = time + 500L)
            time += 200_000L
            post(time = time)
            pay(channel, time + 500L, method)
            assertEquals(7600L, balance(wallet(channel)))
            time += 200_000L
        }
        assertEquals(5200L, balance(bank))
        assertEquals(8, dao.count())
        assertTrue(dao.reviews().isEmpty())
    }

    @Test fun noBlindMergingAcrossShopsChannelsOrCmb() = runBlocking {
        val cmb = card("招商银行")
        val debitWx = "尾号1234消费12元，商户：财付通-青竹书店"
        post(debitWx)
        pay(PayChannel.ALIPAY, at + 2000L)
        assertEquals(8800L, balance(wallet(PayChannel.ALIPAY)))
        post(time = at + 180_000L)
        pay(PayChannel.WECHAT, at + 181_000L, merchant = "月光餐厅")
        assertEquals(8800L, balance(wallet(PayChannel.WECHAT)))
        val notify = NotificationRouter.routeAll(NotificationPayload(PackageWhitelist.CMB, "招商银行",
            "您尾号1234的账户扣款人民币12.00元", postTime = at + 400_000)).single() as NotifyEvent.CmbDebit
        CmbCaptureCoordinator.record(db, notify, LedgerCaptureBridge.rulesJson, notify.occurredAt)
        post(time = at + 400_001)
        assertEquals(8800L, balance(cmb))
        assertEquals(6400L, balance(bank))
        assertEquals(6, dao.count())
    }

    @Test fun ambiguousPaymentHeldAndUserCanMergeOrConfirmNew() = runBlocking {
        post("尾号1234消费12.00元")
        pay(PayChannel.WECHAT, at + 1000L)
        val pending = dao.reviews().single()
        assertEquals(10000L, balance(wallet(PayChannel.WECHAT)))
        assertEquals(rows().single().id, WalletNotificationGuard.matches(db, pending).single().id)
        assertTrue(WalletNotificationGuard.resolve(db, pending.dedupHash, rows().single().id))
        assertEquals(1, dao.count())
        post("尾号1234消费12.00元", time = at + 200_000L)
        pay(PayChannel.WECHAT, at + 201_000L)
        assertTrue(WalletNotificationGuard.resolve(db, dao.reviews().single().dedupHash, null))
        assertEquals(3, dao.count())
        assertEquals(8800L, balance(wallet(PayChannel.WECHAT)))
        assertEquals(7600L, balance(bank))
    }

    @Test fun delayedReceiptWithDifferentShopLabelOnSameChannelRequiresReviewInEitherOrder() = runBlocking {
        val bankText = "尾号1234消费12元，商户：财付通-青竹商贸有限公司"
        post(bankText)
        pay(PayChannel.WECHAT, at + 15_000L)
        assertEquals(1, dao.reviews().size)
        assertEquals(8800L, balance(bank))
        assertEquals(10000L, balance(wallet(PayChannel.WECHAT)))
        pay(PayChannel.ALIPAY, at + 300_000L)
        assertEquals(Outcome.HELD, post(bankText.replace("财付通", "支付宝"), time = at + 315_000L).single())
        assertEquals(2, dao.reviews().size)
        assertEquals(2, dao.count())
        assertEquals(8800L, balance(bank))
        assertEquals(8800L, balance(wallet(PayChannel.ALIPAY)))
    }

    @Test fun cannotPickBetweenTwoWalletsOrMoveAnEditedRecord() = runBlocking {
        val wx = pay(PayChannel.WECHAT, at)
        val ali = pay(PayChannel.ALIPAY, at + 1)
        assertEquals(Outcome.HELD, post(time = at + 500L).single())
        val held = dao.reviews().single()
        assertEquals(setOf(wx, ali), BankNotificationLedger.matches(db, held).map { it.id }.toSet())
        assertEquals(10000L, balance(bank))
        assertTrue(BankNotificationLedger.resolve(db, held.dedupHash, ali))
        assertEquals(8800L, balance(wallet(PayChannel.WECHAT)))
        assertEquals(10000L, balance(wallet(PayChannel.ALIPAY)))
        assertEquals(8800L, balance(bank))
        val edited = pay(PayChannel.WECHAT, at + 240_000L)
        dao.updateReviewStatus(edited, ReviewStatus.USER_CONFIRMED)
        val snapshot = dao.findById(edited)
        post(time = at + 241_000L)
        assertEquals(snapshot, dao.findById(edited))
        assertEquals(8800L, balance(bank))
        assertEquals(edited, dao.reviews().single().originTxId)
    }

    @Test fun sameTimeExpandedRowCannotHideAnotherMerchantOrConfuseRefreshOrder() = runBlocking {
        val other = debit.replace("青竹书店", "晨光超市")
        post()
        assertEquals(listOf(Outcome.HELD), post(lines = listOf(other, debit)))
        assertTrue(post(lines = listOf(debit, other)).isEmpty())
        assertEquals("晨光超市", dao.reviews().single().merchantRaw)
        assertEquals(8800L, balance(bank))
    }

    @Test fun crossWalletReceiptStaysOnTheFirstChannelInEitherOrder() = runBlocking {
        post()
        pay(PayChannel.WECHAT, at + 2000)
        pay(PayChannel.ALIPAY, at + 2200)
        assertEquals(2, dao.count())
        assertEquals(8800L, balance(wallet(PayChannel.ALIPAY)))
        assertEquals(10000L, balance(wallet(PayChannel.WECHAT)))
        val second = at + 300_000L
        pay(PayChannel.ALIPAY, second)
        post(time = second + 2000)
        pay(PayChannel.WECHAT, second + 2200)
        assertEquals(4, dao.count())
        assertEquals(8800L, balance(wallet(PayChannel.WECHAT)))
        assertEquals(8800L, balance(wallet(PayChannel.ALIPAY)))
        assertEquals(7600L, balance(bank))
        assertTrue(dao.reviews().isEmpty())
    }

    @Test fun refundFromBothChannelsBelongsToOriginalCardInEitherOrder() = runBlocking {
        for ((i, channel) in PayChannel.entries.withIndex()) {
            val time = at + i * 900000L
            val store = "山中书店$i"
            post("尾号1234消费12元，商户：${channel.label}-$store", time = time)
            val refund = "尾号1234退款12元，商户：${channel.label}-$store"
            val intent = PaymentIntent(channel, PaymentKind.REFUND, 1200L, store, capturedAt = time + 30_000L,
                packageName = if (channel == PayChannel.WECHAT) PackageWhitelist.WECHAT else PackageWhitelist.ALIPAY)
            if (i == 0) LedgerCaptureBridge.persistPaymentInto(db, intent, "refund-$i")
            post(refund, "refund-$i", time + 32_000L)
            LedgerCaptureBridge.persistPaymentInto(db, intent, "refund-$i")
            assertEquals(10000L, balance(wallet(channel)))
            assertEquals(10000L, balance(bank))
            assertTrue(dao.reviews().isEmpty())
        }
        assertEquals(4, dao.count())
        assertEquals(2, rows().count { it.refundOfTxId != null && it.accountId == bank })
    }

    @Test fun sameBankReceiptCannotAbsorbTwoDistinctWalletNotices() = runBlocking {
        post()
        val first = pay(PayChannel.WECHAT, at + 200)
        pay(PayChannel.WECHAT, at + 1000)
        assertEquals(1, dao.count())
        assertEquals(first, dao.reviews().single().originTxId)
        assertEquals(10000L, balance(wallet(PayChannel.WECHAT)))
        assertEquals(8800L, balance(bank))
    }

    @Test fun wechatBillRescanDoesNotTurnBankPaymentIntoAnotherWalletEntry() = runBlocking {
        post("尾号1234消费12元，商户：微信支付-青竹书店", time = at + 24000L)
        val row = WeChatBillRow("青竹书店", PaymentKind.PAYMENT, 1200L, at)
        repeat(2) { WeChatAccessibilityCoordinator.handleBillRows(db, listOf(row), at + 60_000L) }
        assertEquals(1, dao.count())
        assertEquals(8800L, balance(bank))
        assertEquals(10000L, balance(wallet(PayChannel.WECHAT)))
        assertTrue(dao.reviews().isEmpty())
    }

    private fun aliRow(method: String = "中国工商银行储蓄卡（1234）"): AlipayBillPageParser.Row {
        val row = AlipayBillPageParser.parse(
            listOf("2026年12月", "青竹书店，-12.00元，购物，，12-27 11:10"), at + 3600_000L, zone,
        ).rows.single()
        val payment = AlipayPayment.parse(row, at + 12_000L, "-12.00", method, "1".repeat(28),
            "青竹书店", row.merchantRaw, success = true, refunded = false)
        assertNotNull(payment)
        return row.copy(payment = payment)
    }

    @Test fun alipayVerifiedBillBeforeBankResolvesOnlyMatchingAccount() = runBlocking {
        val row = aliRow()
        assertEquals(1, AlipayBillWriter.write(db, listOf(row), LedgerCaptureBridge.rulesJson).held)
        assertEquals(0, dao.count())
        val ccb = card("建设银行")
        post(issuer = BankApp.CCB, time = at + 12_000L)
        assertEquals(1, dao.reviews().size)
        post(time = at + 13_000L)
        assertTrue(dao.reviews().isEmpty())
        assertEquals(bank, dao.findByAlipayBill(row.billKey)!!.accountId)
        assertEquals(2, dao.count())
        assertEquals(8800L, balance(ccb))
        assertEquals(8800L, balance(bank))
        assertEquals(10000L, balance(wallet(PayChannel.ALIPAY)))
    }

    @Test fun bankThenVerifiedAliBillChecksChannelAndNeverRecharges() = runBlocking {
        val row = aliRow("工商银行储蓄卡（1234）")
        post("尾号1234通过支付宝快捷支付12.00元", time = at + 13000L)
        repeat(2) { AlipayBillWriter.write(db, listOf(row), LedgerCaptureBridge.rulesJson) }
        assertEquals(bank, dao.findByAlipayBill(row.billKey)!!.accountId)
        assertEquals(1, dao.count())
        assertEquals(8800L, balance(bank))
        assertEquals(10000L, balance(wallet(PayChannel.ALIPAY)))
        assertTrue(dao.reviews().isEmpty())
    }

    @Test fun wechatAndAliExplicitBankMethodNeverChargeWallet() {
        for (pkg in listOf(PackageWhitelist.WECHAT, PackageWhitelist.ALIPAY)) {
            for (method in listOf("工商银行(1234)", "农业银行借记卡", "中国银行储蓄卡", "中国銀行(1234)")) {
                val payload = NotificationPayload(pkg, "付款成功", "消费12元，付款成功，付款方式：$method", postTime = at)
                assertTrue(method, PaymentRouter.routeAll(payload).isEmpty())
            }
        }
    }
}
