package com.quietledger.app.feature.capture

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.QuietLedgerApp
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.engine.notify.CmbParser
import com.quietledger.app.core.engine.notify.NotificationPayload
import com.quietledger.app.core.engine.notify.NotificationRouter
import com.quietledger.app.core.engine.notify.NotifyEvent
import com.quietledger.app.core.engine.notify.PackageWhitelist
import com.quietledger.app.core.engine.payment.CaptureDecision
import com.quietledger.app.core.engine.payment.PaymentRouter
import com.quietledger.app.core.engine.wechat.WeChatPageKind
import com.quietledger.app.core.engine.wechat.WeChatPageParser
import com.quietledger.app.core.model.TxType
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 第 2 批修复回归测试：
 * 1. 微信/支付宝真实支付成功页带「支付有优惠 / 随机立减 / 点击查看账单」时不再误杀，且正确提取实付金额；
 * 2. 招行入账通知（工资/报销/转账入账）正确落 INCOME 并累加余额，同时继续排除退款避免虚增净收入。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Step2AccuracyAndIncomeTest {

    private val t0 = 1_766_600_000_000L
    private lateinit var db: AppDatabase
    private lateinit var rulesJson: String

    @Before
    fun setUp() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(ctx, AppDatabase::class.java)
            .allowMainThreadQueries()
            .addCallback(AppDatabase.SEED_CALLBACK)
            .build()
        rulesJson = ctx.assets.open(QuietLedgerApp.RULES_ASSET).bufferedReader().use { it.readText() }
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
        }
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun testWeChatPaySuccessPageSurvivesPromoBannersAndPicksActualPaidAmount() {
        val realWorldNodes = listOf(
            "支付成功",
            "随机立减 ¥2.00",
            "¥23.50",
            "商户名称：瑞幸咖啡",
            "支付方式：零钱",
            "支付有优惠",
            "点击查看账单",
        )
        val event = WeChatPageParser.parse(realWorldNodes, t0)
        assertNotNull("带优惠/底栏文案的真实支付成功页不得被误杀", event)
        assertEquals(WeChatPageKind.PAY_SUCCESS, event!!.page)
        assertEquals("应提取实付 ¥23.50 而不是立减 ¥2.00", 2_350L, event.amountCents)
        assertEquals("瑞幸咖啡", event.title)
    }

    @Test
    fun testPaymentNotificationWithInlineDiscountPicksActualPaidAmount() {
        val payload = NotificationPayload(
            packageName = PackageWhitelist.WECHAT,
            title = "微信支付",
            text = "支付成功 已优惠¥1.50 实付¥18.50 商户名称：蜜雪冰城 支付方式：零钱",
            postTime = t0,
        )
        val decision = PaymentRouter.route(payload) as? CaptureDecision.DirectRecord
        assertNotNull("带行内优惠的真实支付成功通知不得被营销词误杀", decision)
        assertEquals(1_850L, decision!!.intent.amountCents)
        assertEquals("蜜雪冰城", decision.intent.merchantRaw)
    }

    @Test
    fun testPureMarketingAndSummaryPagesStillRejected() {
        assertNull(WeChatPageParser.parse(listOf("微信支付有优惠", "满100元减20元", "点击领取"), t0))
        assertNull(WeChatPageParser.parse(listOf("微信支付凭证", "本月消费 ¥888.00", "点击查看账单"), t0))
    }

    @Test
    fun testCmbCreditNotificationParsedAndAddedToBalance() = runBlocking {
        val cmbId = db.accountDao().findByAccountKey("CMB_4601")!!.id
        db.accountDao().updateBalance(cmbId, 100_00L, t0 - 1_000L)

        val creditPayload = NotificationPayload(
            packageName = PackageWhitelist.CMB,
            title = "招商银行",
            text = "您尾号4601的账户入账人民币500.00元 付款方：学校报销",
            postTime = t0,
        )
        val events = NotificationRouter.routeAll(creditPayload)
        assertEquals(1, events.size)
        val credit = events.single() as NotifyEvent.CmbCredit
        assertEquals("4601", credit.cardLast4)
        assertEquals(50_000L, credit.amountCents)
        assertEquals("学校报销", credit.merchantRaw)

        val outcome = CmbCaptureCoordinator.recordCredit(db, credit, rulesJson, t0)
        assertTrue(outcome.inserted)
        val row = db.transactionDao().findById(outcome.transactionId!!)!!
        assertEquals(TxType.INCOME, row.type)
        assertEquals(50_000L, row.amountCents)
        assertEquals(600_00L, db.accountDao().findById(cmbId)!!.balanceCents)

        // 退款文案绝不能被当成普通入账收入
        val refundPayload = NotificationPayload(
            packageName = PackageWhitelist.CMB,
            title = "招商银行",
            text = "您尾号4601的账户退款入账人民币10.01元",
            postTime = t0 + 1_000L,
        )
        assertTrue(CmbParser.parseCredits(refundPayload).isEmpty())
    }
}
