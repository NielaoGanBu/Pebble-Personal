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
import com.quietledger.app.core.engine.notify.NotifyEvent
import com.quietledger.app.core.engine.notify.NotificationPayload
import com.quietledger.app.core.engine.notify.NotificationPayloadReader
import com.quietledger.app.core.engine.notify.PackageWhitelist
import com.quietledger.app.core.engine.payment.CaptureDecision
import com.quietledger.app.core.engine.payment.PaymentKind
import com.quietledger.app.core.model.AccountKind
import com.quietledger.app.core.model.AccountType
import com.quietledger.app.core.model.CaptureSource
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.TxType
import com.quietledger.app.feature.capture.review.AlipayBillReview
import com.quietledger.app.feature.ledger.ledger.TxRemovalLedger
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.FileDescriptor
import java.io.PrintWriter
import java.io.StringWriter

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AlipayNotificationTest {
    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private val at = 1_797_600_000_000L
    private val text = "你在麦当劳有一笔32.00元的免密/自动扣款支付，点此查看详情。"
    private val payload = NotificationPayload("com.eg.android.AlipayGphone", "交易提醒", text, postTime = at)

    @Suppress("DEPRECATION")
    private fun notice(id: Int, pkg: String = payload.packageName, title: String = payload.title): StatusBarNotification {
        val note = Notification.Builder(app, "transaction-reminders")
            .setContentTitle(title).setContentText(text).setWhen(at).build()
        return StatusBarNotification(pkg, pkg, id, null, 1, 1, 1, note, android.os.Process.myUserHandle(), at)
    }

    private fun status(service: LedgerNotificationListener): String {
        val out = StringWriter()
        val dump = service.javaClass.getDeclaredMethod("dump", FileDescriptor::class.java,
            PrintWriter::class.java, Array<String>::class.java)
        dump.isAccessible = true
        dump.invoke(service, FileDescriptor(), PrintWriter(out), arrayOf("pebble-alipay-status"))
        return out.toString().trim()
    }

    @Test fun nativeNotificationAndExpandedCopiesYieldOneExpenseWithUnknownFunding() {
        val sbn = notice(1)
        sbn.notification.extras.putCharSequence(Notification.EXTRA_BIG_TEXT, text)
        val read = NotificationPayloadReader.read(sbn)
        assertEquals(payload.title, read.title)
        assertEquals(listOf(text), read.textLines)
        val decision = PaymentCaptureCoordinator.decide(read).single() as CaptureDecision.DirectRecord
        with(decision.intent) {
            assertEquals(CaptureSource.ALIPAY_NOTIF, captureSource)
            assertEquals(PaymentKind.PAYMENT, kind)
            assertEquals("ALIPAY_BALANCE", accountKey)
            assertEquals("", payMethod)
            assertEquals(at, capturedAt)
            assertEquals(3200L, amountCents)
            assertEquals("麦当劳", merchantRaw)
        }
        val expanded = payload.copy(text = "[2条]", textLines = listOf(text, text.replace("32.00", "7.50")))
        assertEquals(listOf(3200L, 750L), PaymentCaptureCoordinator.decide(expanded).map {
            (it as CaptureDecision.DirectRecord).intent.amountCents
        })
    }

    @Test fun unrelatedSourcesAndUncertainChargesAreNotPayments() {
        assertNull(NotificationPayloadReader.readNotice(notice(2, "com.example.wallet", "来自支付宝的免密扣款账单")))
        for (invalid in listOf(
            payload.copy(packageName = PackageWhitelist.WECHAT),
            payload.copy(packageName = "com.eg.android.AlipayGphone.other"),
            payload.copy(title = "扣款预告"),
            payload.copy(postTime = 0L),
            payload.copy(textLines = listOf(text, "验证码：123456")),
            payload.copy(textLines = listOf(text.substringBefore("32.00"), text.substringAfter("一笔"))),
        )) assertTrue(PaymentCaptureCoordinator.decide(invalid).isEmpty())

        for (line in listOf(
            "自动扣款32元", "免密支付32元，点此查看详情。", "即将自动扣款32元，请确保余额充足",
            text.replace("有一笔", "将有一笔"), text.replace("有一笔", "预计有一笔"),
            text.replace("有一笔", "明日有一笔"), text.replace("有一笔", "没有一笔"),
            text.replace("有一笔", "有一笔8元和一笔"), text.replace("麦当劳", "优惠券"),
            text.replace("支付，", "支付失败，"), text.replace("支付，", "支付待确认，"),
            text.replace("点此查看详情", "点击领取优惠"), text.replace("麦当劳", "信用卡还款"),
            text.replace("麦当劳", "用户138****0000"), text.replace("麦当劳", "张**"),
            text.replace("32.00", "0.00"), text.replace("32.00", "32.001"), text.replace("32.00", ""),
            text.replace("32.00", "99999999999999999999"), text.replace("32.00", "3,2.00"),
            text + "支付方式：花呗", text + "付款方式：招商银行储蓄卡",
        )) assertTrue(line, PaymentCaptureCoordinator.decide(payload.copy(text = line)).isEmpty())
    }

    private fun withLedger(block: suspend (AppDatabase) -> Unit) = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java)
            .allowMainThreadQueries().addCallback(AppDatabase.SEED_CALLBACK).build()
        val previous = LedgerCaptureBridge.databaseOrNull()
        val rules = LedgerCaptureBridge.rulesJson
        LedgerCaptureBridge.install(db)
        LedgerCaptureBridge.installRules(app.assets.open(QuietLedgerApp.RULES_ASSET).bufferedReader().use { it.readText() })
        try {
            block(db)
        } finally {
            LedgerCaptureBridge.uninstall(db)
            previous?.let { LedgerCaptureBridge.install(it) }
            LedgerCaptureBridge.installRules(rules)
            if (rules.isBlank()) CategoryRulesSource.resetForTest()
            db.close()
        }
    }

    @Suppress("DEPRECATION")
    @Test fun wechatReplayAfterServiceRecreationAndRevokedAlipayDoNotDoubleCharge() = withLedger { db ->
        val accounts = db.accountDao()
        val wallet = accounts.findByAccountKey("WECHAT_BALANCE")!!
        accounts.setEnabled(wallet.id, true)
        accounts.updateBalance(wallet.id, 10_000L, at - 1)
        val message = Notification.Builder(app, "transaction-reminders").setContentTitle("微信支付")
            .setContentText("支付成功 ¥12.00 商户名称：瑞幸咖啡 支付方式：零钱").setWhen(at).build()
        val pkg = PackageWhitelist.WECHAT
        val sbn = StatusBarNotification(pkg, pkg, 901, null, 1, 1, 1, message, android.os.Process.myUserHandle(), at)
        repeat(2) {
            val controller = Robolectric.buildService(LedgerNotificationListener::class.java).create()
            val service = controller.get()
            try {
                service.connectForTest()
                service.onNotificationPosted(sbn)
                val tx = withTimeout(5_000L) {
                    db.transactionDao().observeBetween(at, at + 1).first { it.isNotEmpty() }.single()
                }
                assertEquals(wallet.id, tx.accountId)
                val manager = org.robolectric.Shadows.shadowOf(app.getSystemService(android.app.NotificationManager::class.java))
                manager.setNotificationListenerAccessGranted(android.content.ComponentName(app, LedgerNotificationListener::class.java), false)
                service.onNotificationPosted(notice(987))
                assertTrue(status(service).endsWith("posted=0 recognized=0"))
            } finally {
                controller.destroy()
            }
        }
        assertEquals(1, db.transactionDao().count())
        assertEquals(8_800L, accounts.findById(wallet.id)!!.balanceCents)
        assertTrue(db.transactionDao().reviews().isEmpty())
    }

    @Test fun nativeAlertResolvedAsHuabeiIncreasesDebtOnceAndDeletionRestoresIt() = withLedger { db ->
        val accounts = db.accountDao()
        val wallet = accounts.findByAccountKey("ALIPAY_BALANCE")!!.id
        val debt = accounts.findByAccountKey("ALIPAY_HUABEI")!!.id
        accounts.setEnabled(wallet, true)
        accounts.setEnabled(debt, true)
        accounts.updateBalance(wallet, 10_000L, at - 1)
        accounts.updateBalance(debt, 3_000L, at - 1)
        val bank = accounts.upsertAccount(AccountEntity(name = "招商银行4601",
            type = AccountType.BANK_CARD, kind = AccountKind.ASSET, accountKey = "CMB_4601",
            bankName = "招商银行", cardLast4 = "4601", balanceCents = 10_000L))
        CmbCaptureCoordinator.record(db, NotifyEvent.CmbDebit(
            cardLast4 = "4601", amountCents = 3_200L, merchantRaw = "",
            occurredAt = at, packageName = "cmb.pb", isRepayment = false,
        ), LedgerCaptureBridge.rulesJson)
        val alert = payload.copy(postTime = at + 3_000L)
        assertTrue(PaymentCaptureCoordinator.handle(alert).isEmpty)
        val dao = db.transactionDao()
        val key = dao.reviews().single().dedupHash
        assertTrue(key.startsWith("ali-notice:"))
        assertTrue(AlipayBillReview.resolve(db, key, accountId = debt))
        assertFalse(AlipayBillReview.resolve(db, key, accountId = debt))
        PaymentCaptureCoordinator.handle(alert)
        assertEquals(2, dao.count())
        assertEquals(6_200L, accounts.findById(debt)!!.balanceCents)
        TxRemovalLedger.remove(db, dao.findByAlipayBill(key)!!.id)
        assertEquals(3_000L, accounts.findById(debt)!!.balanceCents)
        assertEquals(10_000L, accounts.findById(wallet)!!.balanceCents)
        assertEquals(6_800L, accounts.findById(bank)!!.balanceCents)
    }

    @Test fun matchingBankReceiptAndNativeAlertChargeOnlyTheCardInEitherOrder() = withLedger { db ->
        val accounts = db.accountDao()
        val wallet = accounts.findByAccountKey("ALIPAY_BALANCE")!!.id
        accounts.setEnabled(wallet, true)
        accounts.updateBalance(wallet, 10_000L, at - 1)
        val card = accounts.upsertAccount(AccountEntity(name = "工商银行1234",
            type = AccountType.BANK_CARD, kind = AccountKind.ASSET, accountKey = "test-bank",
            bankName = "工商银行", cardLast4 = "1234", balanceCents = 10_000L))
        val bank = BankNotificationCapture()
        suspend fun receipt(time: Long) {
            bank.receive(db, BankApp.ICBC, "card-$time", time) {
                NotificationPayload(BankApp.ICBC.packageName, "交易提醒",
                    "尾号1234通过支付宝快捷支付32.00元，商户：麦当劳，余额100.00元", postTime = time)
            }.single()
        }
        val first = PaymentCaptureCoordinator.handle(payload).recordedTxIds.single()
        receipt(at + 1000L)
        assertEquals(card, db.transactionDao().findById(first)!!.accountId)
        receipt(at + 300_000L)
        val second = PaymentCaptureCoordinator.handle(payload.copy(postTime = at + 301_000L)).recordedTxIds.single()
        assertTrue(first != second)
        assertEquals(listOf(card, card), db.transactionDao().findBetween(at, at + 302_000L).map { it.accountId })
        assertTrue(db.transactionDao().reviews().isEmpty())
        assertEquals(10_000L, accounts.findById(wallet)!!.balanceCents)
        assertEquals(3600L, accounts.findById(card)!!.balanceCents)
    }

    @Config(sdk = [34, 35])
    @Test fun listenerBooksOnceOnlyWhenEnabledAndHoldsSecondIdentityForReview() = withLedger { db ->
        val controller = Robolectric.buildService(LedgerNotificationListener::class.java).create()
        try {
            val service = controller.get()
            service.connectForTest()
            val accounts = db.accountDao()
            val wallet = accounts.findByAccountKey("ALIPAY_BALANCE")!!
            assertFalse(wallet.isEnabled)
            val dao = db.transactionDao()
            assertTrue(PaymentCaptureCoordinator.handle(payload).isEmpty)
            assertEquals(0, dao.count())
            assertTrue(dao.reviews().isEmpty())
            assertEquals(0, db.rawCaptureEventDao().count())

            accounts.setEnabled(wallet.id, true)
            accounts.updateBalance(wallet.id, 10_000L, at - 1)
            val original = notice(3)
            service.onNotificationPosted(notice(4, "com.example.wallet", "来自支付宝的免密扣款账单"))
            assertEquals("connected=true posted=0 recognized=0", status(service))
            service.onNotificationPosted(notice(6, title = "验证码：123456"))
            assertEquals("connected=true posted=1 recognized=0", status(service))
            service.onNotificationPosted(original)
            service.onListenerDisconnected()
            service.onNotificationPosted(original)
            service.onListenerConnected()
            service.onNotificationPosted(original)
            assertEquals("connected=true posted=3 recognized=1", status(service))
            val tx = withTimeout(5000L) { dao.observeBetween(at, at + 1).first { it.isNotEmpty() }.single() }
            assertEquals(wallet.id, tx.accountId)
            assertEquals(TxType.EXPENSE, tx.type)
            assertEquals(3200L, tx.amountCents)
            assertEquals("麦当劳", tx.merchantRaw)
            assertEquals("dining", tx.categoryId)
            assertEquals(ReviewStatus.AUTO_CONFIRMED, tx.reviewStatus)
            assertNull(tx.alipayBillKey)
            assertTrue(dao.reviews().isEmpty())
            val trace = db.rawCaptureEventDao().recentNotifications(at, at, 3200L, LedgerCaptureBridge.EVENT_PAYMENT).single()
            assertEquals(CaptureSource.ALIPAY_NOTIF, trace.source)
            assertEquals(tx.id, trace.linkedTransactionId)
            assertFalse(trace.rawTextSanitized.contains("麦当劳"))

            // 跳过进程缓存重放同一系统身份，仍只返回原单。不同身份的近时同额提醒交给收件箱。
            val identity = NotificationIdentityCache.digestOf(original.packageName, original.key, at, payload.combinedText)
            assertEquals(listOf(tx.id), PaymentCaptureCoordinator.record(
                PaymentCaptureCoordinator.decide(payload.copy(postTime = at + 60_000L)), identity).recordedTxIds)
            service.onNotificationPosted(notice(5))
            val review = withTimeout(5000L) { dao.observeReviews().first { it.isNotEmpty() }.single() }
            assertEquals("connected=true posted=4 recognized=2", status(service))
            assertEquals(tx.id, review.originTxId)
            assertEquals(1, dao.count())
            assertEquals(6800L, accounts.findById(wallet.id)!!.balanceCents)
        } finally {
            controller.destroy()
        }
    }
}
