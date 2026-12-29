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
class SmsReviewProbeTest {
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

    private val sms="尾号1234通过支付宝快捷支付12.00元，商户：青竹书店，余额100.00元"
    private suspend fun probe(expected: Int) {
        assertEquals("card="+balance(bank)+" wallet="+balance(wallet(PayChannel.ALIPAY))+" reviews="+dao.reviews().size,expected,dao.count())
    }
    @Test fun delayedSms() = runBlocking {
        pay(PayChannel.ALIPAY,at)
        BankSms.handle(db,"95588",sms,at+75000)
        probe(1)
    }
    @Test fun changedLabel() = runBlocking {
        pay(PayChannel.ALIPAY,at)
        BankSms.handle(db,"95588","尾号1234消费12元，商户：杭州青竹文化有限公司",at+1000)
        post(sms,time=at+2000)
        probe(1)
    }
    @Test fun pendingDebit() = runBlocking {
        BankSms.handle(db,"95588","尾号1234拟于明日扣款12元，请确保余额充足",at)
        probe(0)
    }
    @Test fun smsRepeated() = runBlocking {
        BankSms.handle(db,"95588",sms,at)
        BankSms.handle(db,"95588",sms,at+8000)
        probe(1)
    }
    @Test fun failedCard() = runBlocking {
        BankSms.handle(db,"95588","您的尾号1234卡消费12元未通过，请联系银行",at)
        probe(0)
    }
    @Test fun missingTail() = runBlocking {
        BankSms.handle(db,"95588","尾号1234消费12元，商户：青竹书店",at)
        post("支付宝快捷支付12元，商户：青竹书店",time=at+20000)
        probe(1)
    }
    @Test fun lateBothBankSignals() = runBlocking {
        pay(PayChannel.ALIPAY,at)
        post(sms,time=at+65000)
        BankSms.handle(db,"95588",sms,at+75000)
        probe(1)
    }
    @Test fun bankFirstDelayedAlipay() = runBlocking {
        BankSms.handle(db,"95588",sms,at)
        pay(PayChannel.ALIPAY,at+75000)
        probe(1)
    }
    @Test fun amountFromReminder() = runBlocking {
        BankSms.handle(db,"95588","您的尾号1234卡已设置消费提醒，单笔消费超过12元将发送短信",at)
        probe(0)
    }
    @Test fun creditRejected() = runBlocking {
        BankSms.handle(db,"95588","您尾号1234的储蓄卡转入12元未通过审核",at)
        probe(0)
    }
    @Test fun explicitWalletAndCardAreSeparate() = runBlocking {
        pay(PayChannel.ALIPAY,at,method="支付宝余额")
        BankSms.handle(db,"95588",sms,at+1000)
        probe(2)
    }
    @Test fun codeLeak() = runBlocking {
        BankSms.handle(db,"95588","尾号1234拟快捷支付12元，商户：青竹书店\n短信码：123456，5分钟内有效",at)
        assertFalse("code saved in merchant", rows().any { it.merchantRaw.contains("123456") })
        probe(0)
    }
    @Test fun recipientTail() = runBlocking {
        BankSms.handle(db,"95588","您已向尾号1234的账户转出12元",at)
        probe(0)
    }
    @Test fun wanYuan() = runBlocking {
        BankSms.handle(db,"95588","尾号1234转入人民币1.2万元",at)
        assertTrue("actual cents "+rows().map { it.amountCents },rows().all { it.amountCents==1200000L })
    }
    @Test fun cmbWeChatSmsAndApp() = runBlocking {
        val cmb=card("招商银行","5678")
        pay(PayChannel.WECHAT,at)
        BankSms.handle(db,"95555","尾号5678消费12元，商户：微信支付-青竹书店",at+10000)
        val event=NotifyEvent.CmbDebit("5678",1200,"微信支付-青竹书店",at+20000,PackageWhitelist.CMB)
        CmbCaptureCoordinator.record(db,event,LedgerCaptureBridge.rulesJson,trace=CmbNotificationGuard.Trace(LedgerCaptureBridge.persistInto(db,event),"app-test"))
        assertEquals("card="+balance(cmb)+" wallet="+balance(wallet(PayChannel.WECHAT)),1,dao.count())
    }
}
