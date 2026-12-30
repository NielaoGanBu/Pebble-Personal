package com.quietledger.app.feature.capture

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.QuietLedgerApp
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.entity.AccountEntity
import com.quietledger.app.core.engine.classify.CategoryRulesSource
import com.quietledger.app.core.engine.notify.PackageWhitelist
import com.quietledger.app.core.engine.payment.PayChannel
import com.quietledger.app.core.engine.payment.PaymentIntent
import com.quietledger.app.core.engine.payment.PaymentKind
import com.quietledger.app.core.model.AccountKind
import com.quietledger.app.core.model.AccountType
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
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
class BankSmsRoutingTest {
    private lateinit var db: AppDatabase
    private val zone = ZoneId.of("Asia/Shanghai")
    private val at = LocalDateTime.of(2026, 12, 27, 11, 10).atZone(zone).toInstant().toEpochMilli()
    private val accounts get() = db.accountDao()
    private val dao get() = db.transactionDao()
    @Before fun prepare() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries().addCallback(AppDatabase.SEED_CALLBACK).build()
        CategoryRulesSource.resetForTest()
        LedgerCaptureBridge.installRules(context.assets.open(QuietLedgerApp.RULES_ASSET).bufferedReader().use { it.readText() })
        runBlocking {
            card("中国工商银行")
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
    private suspend fun pay(
        channel: PayChannel, time: Long, method: String = "", identity: String = "order-$time",
        merchant: String = "青竹书店",
    ) = LedgerCaptureBridge.persistPaymentInto(db, PaymentIntent(
        channel, PaymentKind.PAYMENT, 1200L, merchant, method, time,
        if (channel == PayChannel.ALIPAY) PackageWhitelist.ALIPAY else PackageWhitelist.WECHAT,
    ), identity)

    @Test fun minuteBoundary() = runBlocking {
        val cmb=card("招商银行","5678")
        pay(PayChannel.WECHAT,at+59000)
        BankSms.handle(db,"95555","尾号5678消费12元，商户：微信支付-青竹书店",at+61000)
        assertEquals(18800L,balance(cmb)+balance(wallet(PayChannel.WECHAT)))
        assertEquals(1,dao.count())
    }
    @Test fun noMerchant() = runBlocking {
        val cmb=card("招商银行","5678")
        pay(PayChannel.WECHAT,at)
        BankSms.handle(db,"95555","您尾号5678账户微信支付消费12元，余额88元",at+10000)
        assertEquals(18800L,balance(cmb)+balance(wallet(PayChannel.WECHAT)))
        assertEquals(1,dao.count())
    }
    private suspend fun refund(body: String) {
        val cmb=card("招商银行","5678")
        BankSms.handle(db,"95555","尾号5678消费12元，商户：青竹书店",at)
        assertEquals(8800L,balance(cmb))
        BankSms.handle(db,"95555",body,at+100000)
        assertEquals(8800L,balance(cmb))
    }
    @Test fun otherShop() = runBlocking { refund("尾号5678退款12元，商户：大山超市") }
    @Test fun pendingRefund() = runBlocking { refund("您尾号5678消费的12元正在退款，请耐心等待。") }
    private suspend fun ignored(body: String) {
        BankSms.handle(db,"95588",body,at)
        assertEquals(0,dao.count())
        assertTrue(dao.reviews().isEmpty())
        assertEquals(0,db.rawCaptureEventDao().count())
    }
    @Test fun code() = runBlocking { ignored("尾号1234账户支出12元，商户：书店 动态校验号：4532，切勿泄漏") }
    @Test fun phone() = runBlocking { ignored("您的账户支出12元，绑定手机尾号1234。") }
    @Test fun future() = runBlocking { ignored("您尾号1234卡将在明日10时扣款12元，请保持余额充足。") }
    @Test fun cancelled() = runBlocking { ignored("尾号1234消费12元交易已取消") }
    @Test fun summary() = runBlocking { ignored("您尾号1234信用卡本期账单消费总额5000元") }
    @Test fun cumulativeCreditCannotReachTheOnlyMatchingCard() = runBlocking {
        val icbc = accounts.findByAccountKey("card-中国工商银行-1234")!!.id
        ignored("尾号1234账户本月累计转入500元")
        assertEquals(10_000L, balance(icbc))
        BankSms.handle(db, "95588", "尾号1234账户转入500元", at)
        assertEquals(1, dao.count())
        assertEquals(60_000L, balance(icbc))
    }
}
