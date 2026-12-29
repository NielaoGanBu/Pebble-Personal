package com.quietledger.app.feature.capture

import android.app.Application
import android.app.Notification
import android.service.notification.StatusBarNotification
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.QuietLedgerApp
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.entity.AccountEntity
import com.quietledger.app.core.engine.classify.CategoryRulesSource
import com.quietledger.app.core.engine.notify.BankApp
import com.quietledger.app.core.engine.notify.NotificationPayload
import com.quietledger.app.core.engine.notify.NotificationPayloadReader
import com.quietledger.app.core.engine.notify.NotificationRouter
import com.quietledger.app.core.engine.notify.PackageWhitelist
import com.quietledger.app.core.engine.payment.CaptureDecision
import com.quietledger.app.core.engine.payment.PaymentRouter
import com.quietledger.app.core.model.AccountKind
import com.quietledger.app.core.model.AccountType
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class NotificationEntryPrivacyTest {
    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private val at = 1_797_600_000_000L
    private val debit = "尾号1234消费12元，商户：测试书店"
    private val payment = "支付成功 ¥12.00 商户：测试书店"
    private val wallets = listOf(PackageWhitelist.WECHAT, PackageWhitelist.ALIPAY)
    private val audit = listOf("短信码：123456", "动态校验号：4532", "身份核验码：6789", "动态令牌：4321",
        "客户邮箱：demo@example.org")

    @Test fun auditInputsNeverCreateTransactionsReviewsSignalsTracesOrMemory() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java)
            .allowMainThreadQueries().addCallback(AppDatabase.SEED_CALLBACK).build()
        val previous = LedgerCaptureBridge.databaseOrNull()
        val rules = LedgerCaptureBridge.rulesJson
        try {
            LedgerCaptureBridge.install(db)
            LedgerCaptureBridge.installRules(app.assets.open(QuietLedgerApp.RULES_ASSET).bufferedReader().use { it.readText() })
            val card = db.accountDao().upsertAccount(AccountEntity(name = "工商银行1234",
                type = AccountType.BANK_CARD, kind = AccountKind.ASSET, accountKey = "audit-icbc",
                bankName = "工商银行", cardLast4 = "1234", balanceCents = 10_000L, isEnabled = true))
            val memories = db.ledgerExtrasDao().getAllMerchantMemories()
            audit.forEachIndexed { index, sample ->
                val time = at + index * 300_000L
                BankSms.handle(db, "95588", "$debit $sample", time)
                for (pkg in wallets) {
                    val payload = NotificationPayload(pkg, text = "$payment $sample", postTime = time)
                    assertTrue(PaymentCaptureCoordinator.handle(payload).isEmpty)
                }
            }
            assertEquals(0, db.transactionDao().count())
            assertTrue(db.transactionDao().reviews().isEmpty())
            assertEquals(0, db.pendingSignalDao().count())
            assertEquals(0, db.rawCaptureEventDao().count())
            assertEquals(memories, db.ledgerExtrasDao().getAllMerchantMemories())
            assertEquals(10_000L, db.accountDao().findById(card)!!.balanceCents)

            BankSms.handle(db, "95588", debit, at)
            assertEquals("测试书店", db.transactionDao().findBetween(at, at + 1).single().merchantRaw)
            assertEquals(8_800L, db.accountDao().findById(card)!!.balanceCents)
        } finally {
            LedgerCaptureBridge.uninstall(db)
            previous?.let { LedgerCaptureBridge.install(it) }
            LedgerCaptureBridge.installRules(rules)
            if (rules.isBlank()) CategoryRulesSource.resetForTest()
            db.close()
        }
    }

    @Test fun checkBeforeTrimmingBalancesSplittingRowsOrGeneratingFallbacks() {
        val templates = mapOf(
            BankApp.ICBC.packageName to debit,
            PackageWhitelist.CMB to "您尾号1234的账户扣款人民币12元",
            PackageWhitelist.JD_FINANCE to "您使用【微信】支付的订单退款12元",
            PackageWhitelist.TAOBAO to "订单已付款",
        )
        val samples = audit + listOf("驗\u200b證 碼：４５６７", "動\n態 令牌：4321", "demo＠example．org", "O T P: 2345")
        for (sample in samples) {
            assertNull(BankSms.parse("$debit，余额88元\n$sample"))
            for ((pkg, line) in templates) {
                val clean = NotificationPayload(pkg, text = line, postTime = at)
                assertEquals(pkg, 1, NotificationRouter.routeAll(clean).size)
                assertTrue(NotificationRouter.routeAll(clean.copy(textLines = listOf(line, sample))).isEmpty())
            }
            for (pkg in wallets) {
                val clean = NotificationPayload(pkg, text = payment, postTime = at)
                assertTrue(PaymentRouter.route(clean) is CaptureDecision.DirectRecord)
                assertTrue(PaymentRouter.routeAll(clean.copy(title = sample)).isEmpty())
                assertTrue(PaymentRouter.routeAll(clean.copy(text = sample, textLines = listOf(payment))).isEmpty())
                assertTrue(PaymentRouter.routeAll(clean.copy(textLines = listOf("支付成功", sample))).isEmpty())
            }
        }
    }

    @Suppress("DEPRECATION")
    @Test fun expandedTextAndSiblingTitlesAreCheckedBeforeDroppingFields() {
        fun notice(id: Int, title: String, text: String): StatusBarNotification {
            val note = Notification.Builder(app, "capture").setGroup("audit")
                .setContentTitle(title).setContentText(text).build()
            val pkg = PackageWhitelist.WECHAT
            return StatusBarNotification(pkg, pkg, id, null, 1, 1, 1, note, android.os.Process.myUserHandle(), at)
        }
        val summary = notice(1, "支付通知", "共两笔")
        val secret = notice(2, "动态令牌：4321", payment)
        val other = notice(3, "支付通知", "已支付 ¥8.00 商户：HOTPOT")
        val payload = NotificationPayloadReader.read(summary, listOf(secret, other))
        val intent = (PaymentRouter.routeAll(payload).single() as CaptureDecision.DirectRecord).intent
        assertEquals(800L, intent.amountCents)
        assertEquals("HOTPOT", intent.merchantRaw)
        assertTrue(PaymentRouter.routeAll(NotificationPayloadReader.read(secret, listOf(other))).isEmpty())
        for (field in listOf(Notification.EXTRA_BIG_TEXT, Notification.EXTRA_TITLE_BIG, Notification.EXTRA_SUB_TEXT)) {
            val folded = notice(4, "支付通知", payment)
            folded.notification.extras.putCharSequenceArray(Notification.EXTRA_TEXT_LINES, arrayOf(payment))
            folded.notification.extras.putCharSequence(field, "身份核验码：6789")
            assertNull(NotificationPayloadReader.readNotice(folded))
        }
    }
}
