package com.quietledger.app.feature.capture

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.QuietLedgerApp
import com.quietledger.app.feature.capture.review.CmbBillWriter
import com.quietledger.app.feature.inbox.InboxViewModel
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.entity.AccountEntity
import com.quietledger.app.core.engine.classify.CategoryRulesSource
import com.quietledger.app.core.engine.notify.PackageWhitelist
import com.quietledger.app.core.engine.payment.PayChannel
import com.quietledger.app.core.engine.payment.PaymentIntent
import com.quietledger.app.core.engine.payment.PaymentKind
import com.quietledger.app.core.model.AccountKind
import com.quietledger.app.core.model.AccountType
import com.quietledger.app.core.model.Money
import com.quietledger.app.core.model.TxType
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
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

    private suspend fun assertSmsActions(originalId: Long) {
        val vm = InboxViewModel(db, zone)
        withTimeout(5_000L) {
            while (vm.state.value.loading) {
                delay(10)
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            }
        }
        val cards = vm.state.value.duplicates
        assertEquals(2, cards.size)
        assertTrue(cards.all { it.canIgnore && !it.bankQuery && it.matches.single().first == originalId })
    }

    @Test fun icbcNetTransferAppliesOnlyTheIncomingAmountToTheOwnersCardOnce() = runBlocking {
        val owner = accounts.findByAccountKey("card-中国工商银行-1234")!!.id
        val other = card("工商银行", "5678")
        val body = "尾号1234卡1月2日15:08手机银行收入(网转)5,000元，余额11,761.03元，" +
            "对方户名：林某，对方账号：6222****5678。【工商银行】"
        BankSms.handle(db, "95533", body, at)
        BankSms.handle(db, "10695588", body, at)
        ignored(body.replace("尾号1234", "尾号0009"))
        ignored(body.removePrefix("尾号1234卡"))
        ignored(body.replace("对方户名", "另收5,000元，对方户名"))
        ignored(body.replace("对方户名", "交易已撤销，对方户名"))
        assertEquals(10_000L, balance(owner))
        assertEquals(10_000L, balance(other))

        for (sender in listOf("95588", "+8695588")) BankSms.handle(db, sender, body, at)
        val row = dao.findBetween(at, at + 1L).single()
        assertEquals(TxType.INCOME, row.type)
        assertEquals(owner, row.accountId)
        assertEquals(500_000L, row.amountCents)
        assertTrue(row.balanceApplied)
        assertEquals(1, db.rawCaptureEventDao().count())
        assertTrue(dao.reviews().isEmpty())
        assertEquals(510_000L, balance(owner))
        assertEquals(10_000L, balance(other))

        repeat(2) { BankSms.handle(db, "95588", body, at + 30_000L) }
        assertEquals(listOf(row), BankNotificationLedger.matches(db, dao.reviews().single()))
        assertEquals(1, dao.count())
        assertEquals(510_000L, balance(owner))
        assertEquals(10_000L, balance(other))
    }

    @Test fun incomingTransfersCreditOnlyTheirOwnCardAndRepeatsDoNotAddMoney() = runBlocking {
        val abc = card("农业银行", "8807")
        val bocom = card("交通银行", "6507")
        val remittance = "尾号8807账户收到跨行汇款1,514.70元"
        val transfer = "您尾号6507账户收到转账1,833.70元，余额5005.51元"
        BankSms.handle(db, "95559", remittance, at)
        BankSms.handle(db, "10086", transfer, at)
        BankSms.handle(db, "95559", "$transfer，待到账", at)
        assertEquals(0, dao.count())
        assertTrue(dao.reviews().isEmpty())
        assertEquals(0, db.rawCaptureEventDao().count())

        for (prefix in listOf("+86", "")) {
            BankSms.handle(db, "${prefix}95599", remittance, at)
            BankSms.handle(db, "${prefix}95559", transfer, at)
        }
        val rows = dao.findBetween(at, at + 1L)
        assertEquals(2, rows.size)
        assertTrue(rows.all { it.type == TxType.INCOME && it.balanceApplied })
        assertEquals(mapOf(abc to 151470L, bocom to 183370L), rows.associate { it.accountId to it.amountCents })
        assertTrue(dao.reviews().isEmpty())

        repeat(2) { BankSms.handle(db, "95559", transfer, at + 30_000L) }
        val pending = dao.reviews().single()
        assertTrue(pending.isCredit)
        val original = rows.single { it.accountId == bocom }
        assertEquals(listOf(original), BankNotificationLedger.matches(db, pending))
        assertTrue(BankNotificationLedger.resolve(db, pending.dedupHash, original.id))
        assertEquals(2, dao.count())
        assertEquals(161470L, balance(abc))
        assertEquals(193370L, balance(bocom))
    }

    @Test fun detailedReceiptsUseTheCorrectCardBalanceAndReviewPath() = runBlocking {
        val icbc = accounts.findByAccountKey("card-中国工商银行-1234")!!.id
        val cmb = card("招商银行", "5678")
        val incoming = "您1234账户于08:16收到跨行汇款，汇款人张某，入账金额26.35元；活期余额人民币50,649.75元"
        val transfer = "您尾号5678的储蓄卡今日收到转账，付款人周某，实收98.48元\n余额：9000元"
        ignored("$incoming，交易已撤销")
        ignored("您1234账户昨日共消费15元，合计3笔")
        ignored("尾号1234借记卡今日转出12元，交易已撤销")
        ignored("汇款人尾号1234借记卡收到转账12元")
        repeat(2) {
            BankSms.handle(db, "95588", incoming, at)
            BankSms.handle(db, "95555", transfer, at)
        }
        BankSms.handle(db, "95588", "尾号1234借记卡今日向赵某转账5.90元成功，余额88元", at + 10_000L)
        assertEquals(3, dao.count())
        assertEquals(12_045L, balance(icbc))
        assertEquals(19_848L, balance(cmb))
        assertTrue(dao.reviews().isEmpty())
        BankSms.handle(db, "95588", incoming, at + 30_000L)
        val pending = dao.reviews().single()
        val original = BankNotificationLedger.matches(db, pending).single()
        assertEquals(TxType.INCOME, original.type)
        assertEquals(2635L, original.amountCents)
        assertTrue(BankNotificationLedger.resolve(db, pending.dedupHash, original.id))
        assertEquals(3, dao.count())
        assertEquals(12_045L, balance(icbc))
    }

    @Test fun postedNoticeWithPayerIsReplayedOnceAndConflictsLeaveNoTrace() = runBlocking {
        val icbc = accounts.findByAccountKey("card-中国工商银行-1234")!!.id
        val message = "【工商银行】动账通知：您的借记卡（尾号1234）于15:20收到刘某的转账，余额990元，入账金额38.06元"
        for (state in listOf("交易作废", "尚在清算", "已拒收", "交易已终止", "已挂账")) {
            ignored("尾号1234卡收到转账38.06元，余额990元，备注：$state")
            ignored("$message，附言：$state")
        }
        ignored(message.replace("尾号1234", "尾号5678"))
        ignored(message.replace("您的借记卡", "付款人借记卡"))
        assertEquals(10_000L, balance(icbc))
        repeat(2) { BankSms.handle(db, "95588", message, at) }
        val row = dao.findBetween(at, at + 1L).single()
        assertEquals(TxType.INCOME, row.type)
        assertEquals(icbc, row.accountId)
        assertEquals(3806L, row.amountCents)
        assertEquals(13_806L, balance(icbc))
        BankSms.handle(db, "95588", message, at + 30_000L)
        val pending = dao.reviews().single()
        assertEquals(listOf(row), BankNotificationLedger.matches(db, pending))
        assertTrue(BankNotificationLedger.ignore(db, pending.dedupHash))
        assertEquals(1, dao.count())
        assertEquals(13_806L, balance(icbc))
    }

    @Test fun combinedReceiptFieldsRespectConflictsAndOnlyCreditThePostedAmountOnce() = runBlocking {
        val icbc = accounts.findByAccountKey("card-中国工商银行-1234")!!.id
        val message = "您尾号1234的工资卡【资金入账通知】：收到跨行汇款成功，付款户名：韩＊本次到账15.03元，" +
            "余额880元，附言“材料费”，款项已成功到账。敬请查收。"
        for (other in listOf("下个星期到账", "仅供测试", "对方已拒收", "作废", "另收8元", "尾号5678")) {
            ignored(message.replace("材料费", other))
        }
        ignored(message.replace("本次到账15.03元，", ""))
        ignored(message.replace("工资卡", "工资卡，尾号4321账户"))
        assertEquals(10_000L, balance(icbc))

        repeat(2) { BankSms.handle(db, "95588", message, at) }
        val row = dao.findBetween(at, at + 1L).single()
        assertEquals(TxType.INCOME, row.type)
        assertEquals(icbc, row.accountId)
        assertEquals(1503L, row.amountCents)
        assertTrue(dao.reviews().isEmpty())
        BankSms.handle(db, "+8695588", message, at + 30_000L)
        assertEquals(listOf(row), BankNotificationLedger.matches(db, dao.reviews().single()))
        assertEquals(1, dao.count())
        assertEquals(11_503L, balance(icbc))
    }

    @Test fun aRestatedCreditPostsOnceAndASeparateReplayGoesToReview() = runBlocking {
        val cmb = card("招商银行", "0083")
        val icbc = accounts.findByAccountKey("card-中国工商银行-1234")!!.id
        val notice = "【招商银行】您尾号0083借记卡刚刚账户贷记入账25.70元；\n金额为25.7元，款项已入账，余额900元"
        for (bad in listOf(
            notice.replace("25.7元", "26元"), notice.replace("金额为", "另有一笔金额为"),
            notice.replace("您", "对方"), notice.replace("金额为", "余额1元，金额为"),
            "$notice，交易已撤销", "$notice，备注：测试数据", "$notice，预计下周到账",
        )) BankSms.handle(db, "95555", bad, at)
        assertEquals(0, dao.count())
        assertTrue(dao.reviews().isEmpty())
        assertEquals(0, db.rawCaptureEventDao().count())
        assertEquals(10_000L, balance(cmb))

        for (country in listOf("", "+86")) {
            BankSms.handle(db, country + "95555", notice, at)
            BankSms.handle(db, country + "95588", "您尾号1234的卡刚才收到他行来账9.08元，已到账", at)
        }
        val rows = dao.findBetween(at, at + 1L)
        assertEquals(2, rows.size)
        assertTrue(rows.all { it.type == TxType.INCOME && it.balanceApplied })
        assertEquals(mapOf(cmb to 2570L, icbc to 908L), rows.associate { it.accountId to it.amountCents })
        assertTrue(dao.reviews().isEmpty())

        BankSms.handle(db, "95555", notice, at + 30_000L)
        val pending = dao.reviews().single()
        assertTrue(pending.isCredit)
        assertEquals(rows.filter { it.accountId == cmb }, CmbNotificationGuard.matches(db, pending))
        assertEquals(2, dao.count())
        assertEquals(12_570L, balance(cmb))
        assertEquals(10_908L, balance(icbc))
    }

    @Test fun icbcRepeatStillHasItsOriginalAfterReceiptPurge() = runBlocking {
        val body = "尾号1234消费12元，商户：青竹书店"
        for (offset in listOf(0L, 30_000L, 60_000L)) BankSms.handle(db, "95588", body, at + offset)
        val original = dao.findBetween(at, at + 60_000L).single()
        val pending = dao.reviews()
        assertEquals(2, pending.size)
        db.rawCaptureEventDao().purgeOlderThan(at + 86_400_000L)
        assertEquals(0, db.rawCaptureEventDao().count())
        assertSmsActions(original.id)
        assertTrue(BankNotificationLedger.matches(db, pending.first().copy(isCredit = true)).isEmpty())
        assertTrue(BankNotificationLedger.matches(db, pending.first().copy(amountCents = 1234L)).isEmpty())
        assertEquals(listOf(original), BankNotificationLedger.matches(db, pending.first()))
        assertTrue(BankNotificationLedger.resolve(db, pending.first().dedupHash, original.id))
        assertTrue(BankNotificationLedger.ignore(db, pending.last().dedupHash))
        assertEquals(0L, dao.review(pending.last().dedupHash)!!.originTxId)
        assertEquals(8_800L, balance(original.accountId))
        assertEquals(1, dao.count())
    }

    @Test fun cmbRepeatCanBeIgnoredOrLinkedAfterReceiptPurge() = runBlocking {
        val bank = card("招商银行", "5678")
        val body = "尾号5678消费12元，商户：青竹书店"
        for (offset in listOf(0L, 30_000L, 60_000L)) BankSms.handle(db, "95555", body, at + offset)
        val original = dao.findBetween(at, at + 60_000L).single()
        val pending = dao.reviews()
        assertEquals(2, pending.size)
        db.rawCaptureEventDao().purgeOlderThan(at + 86_400_000L)
        assertSmsActions(original.id)
        assertTrue(CmbNotificationGuard.matches(db, pending.first().copy(accountId = wallet(PayChannel.ALIPAY))).isEmpty())
        assertTrue(CmbNotificationGuard.matches(db, pending.first().copy(isCredit = true)).isEmpty())
        assertTrue(CmbBillWriter.ignoreBankReview(db, pending.first().dedupHash))
        assertEquals(0L, dao.review(pending.first().dedupHash)!!.originTxId)
        assertEquals(listOf(original), CmbBillWriter.adjacentMatches(db, pending.last()))
        assertTrue(CmbBillWriter.resolveDuplicate(db, pending.last().dedupHash, original.id))
        assertEquals(8_800L, balance(bank))
        assertEquals(1, dao.count())
    }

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
    @Test fun voidChargeCreatesNeitherRefundReviewNorUnmatchedEvent() = runBlocking {
        val id = accounts.findByAccountKey("card-中国工商银行-1234")!!.id
        ignored("尾号1234消费20.20元，本笔已冲正")
        ignored("尾号1234消费20.20元，余额79.80元，该笔交易已冲正")
        assertEquals(10_000L, balance(id))

        repeat(2) { BankSms.handle(db, "95588", "尾号1234消费冲正20.20元", at) }
        assertTrue(AccountRefundLedger.isRefundReview(dao.reviews().single().dedupHash))
        assertEquals(1, db.rawCaptureEventDao().recentNotifications(
            at, at + 1, 2020L, AccountRefundLedger.EVENT_UNMATCHED,
        ).size)
        assertEquals(0, dao.count())
        assertEquals(10_000L, balance(id))
    }

    @Test fun voidChargeCannotRefundAnEarlierPurchaseAtTheSameMerchant() = runBlocking {
        val id = accounts.findByAccountKey("card-中国工商银行-1234")!!.id
        val charge = "尾号1234消费20.20元，商户：青竹书店"
        BankSms.handle(db, "95588", charge, at)
        val original = dao.findBetween(at, at + 1).single()
        val events = db.rawCaptureEventDao().count()
        assertEquals(7_980L, balance(id))

        BankSms.handle(db, "95588", "$charge，本笔已冲正", at + 60_000)
        BankSms.handle(db, "95588", "尾号1234消费20.20元，本笔已冲正", at + 90_000)
        assertEquals(7_980L, balance(id))
        assertEquals(original, dao.findById(original.id))
        assertEquals(1, dao.count())
        assertTrue(dao.findRefundsOf(original.id).isEmpty())
        assertTrue(dao.reviews().isEmpty())
        assertEquals(events, db.rawCaptureEventDao().count())

        repeat(2) { BankSms.handle(db, "95588", "尾号1234消费冲正20.20元，商户：青竹书店", at + 120_000) }
        assertEquals(2020L, dao.findRefundsOf(original.id).single().amountCents)
        assertEquals(0L, dao.findById(original.id)!!.effectiveAmountCents)
        assertEquals(10_000L, balance(id))
        assertTrue(dao.reviews().isEmpty())
    }

    @Test fun fullReversalCannotRefundAnEarlierChargeOnEitherBank() = runBlocking {
        assertNoRefundOfPriorCharges("本笔已全额冲正")
    }

    @Test fun bankReversalCannotRefundAnEarlierChargeOnEitherBank() = runBlocking {
        assertNoRefundOfPriorCharges("该交易已被银行冲正")
    }

    @Test fun completedReversalCannotRefundAnEarlierChargeOnEitherBank() = runBlocking {
        assertNoRefundOfPriorCharges("本笔已完成冲正")
    }

    @Test fun ambiguousAndPendingReversalsCannotRestoreTheOriginalAmount() = runBlocking {
        assertNoRefundOfPriorCharges(
            "交易冲正", "本次部分冲正，退款已到账", "余额79.80元，已冲正，退款已到账9元",
            "本笔冲正失败", "本笔尚未全额冲正", "冲正申请处理中", "本笔已完成冲正，款项尚在清算",
        )
    }

    private suspend fun assertNoRefundOfPriorCharges(vararg endings: String) {
        val ids = listOf(accounts.findByAccountKey("card-中国工商银行-1234")!!.id, card("招商银行", "5678"))
        val messages = listOf("95588" to "尾号1234消费20.20元，商户：青竹书店",
            "95555" to "尾号5678消费20.20元，商户：青竹书店")
        for ((sender, charge) in messages) BankSms.handle(db, sender, charge, at)
        val originals = dao.findBetween(at, at + 1)
        val events = db.rawCaptureEventDao().count()
        val expected = listOf(7_980L, 7_980L)
        assertEquals(2, originals.size)
        assertEquals(expected, ids.map { balance(it) })
        for ((index, ending) in endings.withIndex()) {
            for ((sender, charge) in messages) {
                repeat(2) { BankSms.handle(db, sender, "$charge，$ending", at + (index + 1) * 60_000L) }
            }
            assertEquals(ending, expected, ids.map { balance(it) })
            assertEquals(ending, 2, dao.count())
            for (origin in originals) {
                assertEquals(ending, origin, dao.findById(origin.id))
                assertTrue(ending, dao.findRefundsOf(origin.id).isEmpty())
            }
            assertTrue(ending, dao.reviews().isEmpty())
            assertEquals(ending, events, db.rawCaptureEventDao().count())
        }
    }

    @Test fun successiveStatusMessagesPreserveAllThreeDebitsAndTheirCombinedBalance() = runBlocking {
        val id = card("中国工商银行", "6825")
        accounts.updateBalance(id, 104_000L, at)
        val cases = listOf(
            Triple("青禾花店", 5181L, "本笔已全额冲正"),
            Triple("苍松书屋", 5282L, "该交易已被银行冲正"),
            Triple("橙光文具", 5383L, "本笔已完成冲正"),
        )
        var expected = 104_000L
        for ((index, case) in cases.withIndex()) {
            val (merchant, cents, status) = case
            val time = at + index * 120_000L
            val charge = "尾号6825消费" + Money.format(cents) + "元，商户：$merchant"
            BankSms.handle(db, "95588", charge, time)
            expected -= cents
            assertEquals(expected, balance(id))
            val events = db.rawCaptureEventDao().count()
            repeat(2) { BankSms.handle(db, "95588", "$charge，$status", time + 30_000) }
            assertEquals(expected, balance(id))
            assertEquals(events, db.rawCaptureEventDao().count())
        }
        val rows = dao.findBetween(at, at + 360_000)
        assertEquals(3, rows.size)
        assertTrue(rows.all { it.type == TxType.EXPENSE && it.balanceApplied && it.refundOfTxId == null })
        assertEquals(cases.map { it.second }, rows.map { it.effectiveAmountCents }.sorted())
        assertEquals(88_154L, balance(id))
        assertTrue(dao.reviews().isEmpty())
    }

    @Test fun explicitPartialReversalUsesOnlyItsOwnAmountAfterReviewAndReplay() = runBlocking {
        val id = card("招商银行", "5678")
        val charge = "尾号5678消费20.20元，商户：青竹书店"
        BankSms.handle(db, "95555", charge, at)
        val original = dao.findBetween(at, at + 1).single()
        val message = "尾号5678部分冲正金额5.05元，商户：青竹书店，已入账"
        repeat(2) { BankSms.handle(db, "95555", message, at + 60_000) }
        val review = dao.reviews().single()
        assertTrue(AccountRefundLedger.isRefundReview(review.dedupHash))
        assertEquals(505L, review.amountCents)
        assertEquals(id, review.accountId)
        assertEquals(7_980L, balance(id))
        assertEquals(original, dao.findById(original.id))
        assertTrue(AccountRefundLedger.resolveReview(db, review.dedupHash, original.id))
        BankSms.handle(db, "95555", message, at + 60_000)
        assertEquals(505L, dao.findRefundsOf(original.id).single().amountCents)
        assertEquals(1_515L, dao.findById(original.id)!!.effectiveAmountCents)
        assertEquals(8_485L, balance(id))
        assertTrue(dao.reviews().isEmpty())
    }

    @Test fun aConfirmedReturnCanStillReverseAPurchaseOnce() = runBlocking {
        val id = accounts.findByAccountKey("card-中国工商银行-1234")!!.id
        val charge = "尾号1234消费20.20元，商户：青竹书店"
        BankSms.handle(db, "95588", charge, at)
        val original = dao.findBetween(at, at + 1).single()
        repeat(2) { BankSms.handle(db, "95588", "$charge，本笔已全额冲正，退款已到账", at + 60_000) }
        assertEquals(2020L, dao.findRefundsOf(original.id).single().amountCents)
        assertEquals(0L, dao.findById(original.id)!!.effectiveAmountCents)
        assertTrue(dao.reviews().isEmpty())
        assertEquals(10_000L, balance(id))
    }

    @Test fun referencedReversalWaitsForSelectionEvenWithAnIdenticalPurchase() = runBlocking {
        val id = accounts.findByAccountKey("card-中国工商银行-1234")!!.id
        val charge = "尾号1234消费20.20元，商户：青竹书店"
        BankSms.handle(db, "95588", charge, at)
        val original = dao.findBetween(at, at + 1).single()
        val reversal = "$charge，本笔已冲正，原交易流水号：A1028"
        BankSms.handle(db, "95555", reversal, at + 60_000)
        assertTrue(dao.reviews().isEmpty())
        repeat(2) { BankSms.handle(db, "95588", reversal, at + 60_000) }
        val review = dao.reviews().single()
        assertTrue(AccountRefundLedger.isRefundReview(review.dedupHash))
        assertEquals(2020L, review.amountCents)
        assertEquals(id, review.accountId)
        assertEquals(7_980L, balance(id))
        assertEquals(original, dao.findById(original.id))
        assertTrue(AccountRefundLedger.resolveReview(db, review.dedupHash, original.id))
        BankSms.handle(db, "95588", reversal, at + 60_000)
        assertTrue(dao.reviews().isEmpty())
        assertEquals(2020L, dao.findRefundsOf(original.id).single().amountCents)
        assertEquals(10_000L, balance(id))
    }

    @Test fun cmbIgnoresVoidedPurchaseButHonorsActualReturnOfFunds() = runBlocking {
        val id = card("招商银行", "5678")
        val charge = "尾号5678消费20.20元，商户：青竹书店"
        BankSms.handle(db, "95555", charge, at)
        val original = dao.findBetween(at, at + 1).single()
        BankSms.handle(db, "95555", "$charge，本次消费已冲正", at + 60_000)
        assertEquals(7_980L, balance(id))
        assertEquals(original, dao.findById(original.id))
        assertTrue(dao.reviews().isEmpty())
        BankSms.handle(db, "95555", "$charge，本次消费已冲正，退款已到账", at + 120_000)
        assertEquals(2020L, dao.findRefundsOf(original.id).single().amountCents)
        assertEquals(10_000L, balance(id))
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
