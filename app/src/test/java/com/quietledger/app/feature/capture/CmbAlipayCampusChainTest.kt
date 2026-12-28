package com.quietledger.app.feature.capture

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.QuietLedgerApp
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.entity.MerchantMemoryEntity
import com.quietledger.app.core.database.entity.SyncReviewEntity
import com.quietledger.app.core.database.entity.TransactionEntity
import com.quietledger.app.core.engine.classify.MerchantNormalizer
import com.quietledger.app.core.engine.campus.CampusBillRecord
import com.quietledger.app.core.engine.cmb.CmbBillPageParser
import com.quietledger.app.core.engine.fusion.CaptureRole
import com.quietledger.app.core.engine.ledger.TransferRules
import com.quietledger.app.core.engine.notify.NotifyEvent
import com.quietledger.app.core.engine.notify.PackageWhitelist
import com.quietledger.app.core.engine.payment.AlipayBillPageParser
import com.quietledger.app.core.engine.payment.PayChannel
import com.quietledger.app.core.engine.payment.PaymentIntent
import com.quietledger.app.core.engine.payment.PaymentKind
import com.quietledger.app.core.model.AccountKeys
import com.quietledger.app.core.model.CaptureSource
import com.quietledger.app.core.model.ClassifyTier
import com.quietledger.app.core.model.DedupHash
import com.quietledger.app.core.model.EnrichmentState
import com.quietledger.app.core.model.LedgerZone
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.TxType
import com.quietledger.app.feature.capture.accessibility.AlipayBillWriter
import com.quietledger.app.feature.capture.accessibility.CampusLedgerWriter
import com.quietledger.app.feature.capture.accessibility.CmbBillWriter
import com.quietledger.app.core.engine.cmb.CmbBillRow
import com.quietledger.app.feature.ledger.ledger.LedgerViewModel
import com.quietledger.app.feature.ledger.ledger.BudgetMode
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDateTime

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CmbAlipayCampusChainTest {

    private lateinit var db: AppDatabase
    private lateinit var rulesJson: String
    private val zone = LedgerZone.current

    private fun ts(year: Int, month: Int, day: Int, hour: Int, minute: Int, second: Int = 0): Long =
        LocalDateTime.of(year, month, day, hour, minute, second).atZone(zone).toInstant().toEpochMilli()

    @Before
    fun setUp() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(ctx, AppDatabase::class.java)
            .allowMainThreadQueries()
            .addCallback(AppDatabase.SEED_CALLBACK)
            .addCallback(com.quietledger.app.core.database.LegacyAccountFixture)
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
            listOf("ALIPAY_BALANCE", "NEU_CAMPUS").forEach { key ->
                db.accountDao().findByAccountKey(key)?.let { db.accountDao().setEnabled(it.id, true) }
            }
        }
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test fun schoolDebitAndWalletTopUpInSameMinuteAreSeparate() = runBlocking {
        verifySeparateTopUp(manual = false)
    }

    @Test fun unrelatedTopUpIsNotOfferedAsSchoolDebitInInbox() = runBlocking {
        verifySeparateTopUp(manual = true)
    }

    private suspend fun verifySeparateTopUp(manual: Boolean) {
        val accounts = db.accountDao()
        val dao = db.transactionDao()
        accounts.deleteById(accounts.findByAccountKey("NEU_CAMPUS")!!.id)
        val card = accounts.findByAccountKey("CMB_4601")!!
        val wallet = accounts.findByAccountKey("WECHAT_BALANCE")!!
        val at = ts(2026, 11, 30, 9, 5)
        // 已向零钱转入 11.88 元。15 秒后另一笔同额的学校扣款应单独记支出。
        val transfer = TransactionEntity(
            type = TxType.TRANSFER, accountId = card.id, targetAccountId = wallet.id,
            merchantRaw = "微信零钱充值", merchantNormalized = "微信零钱充值", categoryId = "social_transfer",
            amountCents = 1_188L, effectiveAmountCents = 0L, reviewStatus = ReviewStatus.USER_CONFIRMED,
            dedupHash = "existing-topup", occurredAt = at, createdAt = at,
        )
        val original = dao.insert(transfer)
        accounts.updateBalance(card.id, 8_812L, at)
        accounts.updateBalance(wallet.id, 6_188L, at)
        val school = scan(at + 15_000, "东北大学_充值_一卡通充值", "cmbq:independent-school", 1_188)
            .copy(fromQuery = true, bankTime = at + 15_000)
        if (manual) {
            val review = SyncReviewEntity(school.dedupHash, card.id, school.amountCents, school.occurredAt,
                school.merchantRaw, false, false, 0L)
            dao.addReview(review)
            assertTrue(CmbBillWriter.adjacentMatches(db, review).isEmpty())
            assertFalse(CmbBillWriter.resolveDuplicate(db, review.dedupHash, original, rulesJson))
            assertTrue(CmbBillWriter.resolveDuplicate(db, review.dedupHash, null, rulesJson))
        }
        repeat(2) { CmbBillWriter.writeBankRows(db, listOf(school), rulesJson, at + 60_000) }
        assertEquals(2, dao.count())
        val expense = dao.findBetween(0, Long.MAX_VALUE).single { it.type == TxType.EXPENSE }
        assertEquals(1_188L, expense.effectiveAmountCents)
        assertEquals(card.id, expense.accountId)
        assertEquals(transfer.copy(id = original), dao.findById(original))
        assertEquals(7_624L, accounts.findById(card.id)!!.balanceCents)
        assertEquals(6_188L, accounts.findById(wallet.id)!!.balanceCents)
        assertTrue(dao.reviews().isEmpty())
    }

    @Test fun rescanningAnOldRechargeAfterDisablingTheAccountCannotDebitTheCardAgain() = runBlocking {
        val accounts = db.accountDao()
        val card = accounts.findByAccountKey("CMB_4601")!!
        val legacy = accounts.findByAccountKey("NEU_CAMPUS")!!
        val at = ts(2026, 11, 30, 9, 10)
        accounts.updateBalance(card.id, 10_000L, at - 60_000)
        accounts.updateBalance(legacy.id, 700L, at - 60_000)
        val old = scan(at, "东北大学_充值_一卡通充值", "historical-transfer", 1_188)
        CmbBillWriter.writeBankRows(db, listOf(old), rulesJson, at + 60_000)
        val before = db.transactionDao().findBetween(0, Long.MAX_VALUE).single()
        assertEquals(TxType.TRANSFER, before.type)
        accounts.setEnabled(legacy.id, false)
        val again = old.copy(dedupHash = "cmbq:historical-transfer", fromQuery = true, bankTime = at)
        repeat(2) { CmbBillWriter.writeBankRows(db, listOf(again), rulesJson, at + 90_000) }
        val after = db.transactionDao().findBetween(0, Long.MAX_VALUE).single()
        assertEquals(before.id, after.id)
        assertEquals(TxType.TRANSFER, after.type)
        assertEquals(legacy.id, after.targetAccountId)
        assertEquals(0L, after.effectiveAmountCents)
        assertEquals(8_812L, accounts.findById(card.id)!!.balanceCents)
        assertEquals(1_888L, accounts.findById(legacy.id)!!.balanceCents)
        assertTrue(db.transactionDao().reviews().isEmpty())
    }

    @Test fun noLegacyAccountBankSchoolDebitIsSpendingEvenAfterAlipaySync() = runBlocking {
        val accounts = db.accountDao()
        accounts.deleteById(accounts.findByAccountKey("NEU_CAMPUS")!!.id)
        val card = accounts.findByAccountKey("CMB_4601")!!
        val wallet = accounts.findByAccountKey("ALIPAY_BALANCE")!!
        val at = ts(2026, 11, 30, 10, 0)
        accounts.updateBalance(card.id, 10_000L, at - 60_000)
        accounts.updateBalance(wallet.id, 5_000L, at - 60_000)
        val merchant = "东北大学_充值_一卡通充值"
        val bank = scan(at, merchant, "school-bank", 1_200L)
        val bill = AlipayBillPageParser.Row(
            merchantRaw = merchant, amountCents = 1_200L, isCredit = false, payStatus = "交易成功",
            methodHint = "招商银行储蓄卡(4601)", categoryHint = "", occurredAt = at + 20_000L,
            dedupHash = DedupHash.txHashWithSeq(at + 20_000L, 1_200L, merchant, 0),
        )
        repeat(3) {
            CmbBillWriter.writeBankRows(db, listOf(bank), rulesJson, at + 60_000)
            AlipayBillWriter.write(db, listOf(bill), rulesJson, at + 60_000)
        }
        val tx = db.transactionDao().findBetween(0L, Long.MAX_VALUE).single()
        assertEquals(card.id, tx.accountId)
        assertEquals(TxType.EXPENSE, tx.type)
        assertEquals(1_200L, tx.effectiveAmountCents)
        assertNull(tx.targetAccountId)
        assertEquals(8_800L, accounts.findById(card.id)!!.balanceCents)
        assertEquals(5_000L, accounts.findById(wallet.id)!!.balanceCents)
        assertTrue(db.transactionDao().reviews().isEmpty())
        assertEquals(4, accounts.count())
        assertNull(accounts.findByAccountKey("NEU_CAMPUS"))
    }

    @Test fun alipayBalancePaymentCannotCreditAnInactiveSchoolWallet() = runBlocking {
        val accounts = db.accountDao()
        val legacy = accounts.findByAccountKey("NEU_CAMPUS")!!
        val wallet = accounts.findByAccountKey("ALIPAY_BALANCE")!!
        val at = ts(2026, 11, 30, 11, 0)
        accounts.updateBalance(wallet.id, 5_000L, at - 60_000)
        accounts.updateBalance(legacy.id, 700L, at - 60_000)
        accounts.setEnabled(legacy.id, false)
        val bill = AlipayBillPageParser.Row(
            merchantRaw = "校园卡充值", amountCents = 1_200L, isCredit = false, payStatus = "交易成功",
            methodHint = "余额", categoryHint = "", occurredAt = at,
            dedupHash = DedupHash.txHashWithSeq(at, 1_200L, "校园卡充值", 0),
        )
        repeat(2) { AlipayBillWriter.write(db, listOf(bill), rulesJson, at + 60_000) }
        val tx = db.transactionDao().findBetween(0L, Long.MAX_VALUE).single()
        assertEquals(wallet.id, tx.accountId)
        assertEquals(TxType.EXPENSE, tx.type)
        assertNull(tx.targetAccountId)
        assertEquals(1_200L, tx.effectiveAmountCents)
        assertEquals(3_800L, accounts.findById(wallet.id)!!.balanceCents)
        assertEquals(700L, accounts.findById(legacy.id)!!.balanceCents)
    }

    @Test
    fun alipayAndCmbBidirectionalSilentMergeWithinTwoMinutes() = runBlocking {
        val cmb = db.accountDao().findByAccountKey("CMB_4601")!!
        val alipay = db.accountDao().findByAccountKey("ALIPAY_BALANCE")!!
        db.accountDao().updateBalance(cmb.id, 100_000L, ts(2026, 11, 30, 0, 0))
        db.accountDao().updateBalance(alipay.id, 50_000L, ts(2026, 11, 30, 0, 0))

        // 方向 A：支付宝先记 -¥1.00，3 秒后招行通知 -¥1.00 -> 库中仅 1 笔，归属 CMB_4601，支付宝余额不变，招行 -¥1.00
        val t1 = ts(2026, 11, 30, 10, 0, 0)
        SingleSourceLedger.recordIntent(
            db,
            PaymentIntent(PayChannel.ALIPAY, PaymentKind.PAYMENT, 100L, "支付", "", t1, PackageWhitelist.ALIPAY, CaptureSource.ALIPAY_NOTIF),
            rulesJson,
        )!!
        assertEquals(49_900L, db.accountDao().findById(alipay.id)!!.balanceCents)

        CmbCaptureCoordinator.record(
            db,
            NotifyEvent.CmbDebit(
                cardLast4 = "4601",
                amountCents = 100L,
                merchantRaw = "支付宝",
                occurredAt = t1 + 3_000L,
                packageName = PackageWhitelist.CMB,
                isRepayment = false,
            ),
            rulesJson,
        )
        val allAfterA = db.transactionDao().findBetween(t1 - 60_000L, t1 + 60_000L)
        assertEquals(1, allAfterA.size)
        assertEquals(cmb.id, allAfterA.single().accountId)
        assertEquals(50_000L, db.accountDao().findById(alipay.id)!!.balanceCents)
        assertEquals(99_900L, db.accountDao().findById(cmb.id)!!.balanceCents)

        // 方向 B：招行先记 -¥1.00，随后支付宝账单同步抓到「东北大学_充值_一卡通充值 -¥1.00」-> 不新建、支付宝余额不动、招行商户名补全
        val t2 = ts(2026, 11, 30, 11, 0, 0)
        CmbCaptureCoordinator.record(
            db,
            NotifyEvent.CmbDebit(
                cardLast4 = "4601",
                amountCents = 100L,
                merchantRaw = "",
                occurredAt = t2,
                packageName = PackageWhitelist.CMB,
                isRepayment = false,
            ),
            rulesJson,
        )
        assertEquals(99_800L, db.accountDao().findById(cmb.id)!!.balanceCents)

        val aliRow = AlipayBillPageParser.Row(
            merchantRaw = "东北大学_充值_一卡通充值",
            amountCents = 100L,
            isCredit = false,
            payStatus = "交易成功",
            methodHint = "招商银行储蓄卡(4601)",
            categoryHint = "",
            occurredAt = t2 + 30_000L,
            dedupHash = DedupHash.txHashWithSeq(t2 + 30_000L, 100L, "东北大学_充值_一卡通充值", 0),
        )
        AlipayBillWriter.write(db, listOf(aliRow), rulesJson, t2 + 40_000L)

        val allAfterB = db.transactionDao().findBetween(t2 - 60_000L, t2 + 60_000L)
        assertEquals(1, allAfterB.size)
        assertEquals(cmb.id, allAfterB.single().accountId)
        assertEquals("东北大学_充值_一卡通充值", allAfterB.single().merchantRaw)
        assertEquals(50_000L, db.accountDao().findById(alipay.id)!!.balanceCents)
        assertEquals(99_800L, db.accountDao().findById(cmb.id)!!.balanceCents)
    }

    @Test
    fun fullChainCmbToAlipayToCampusNetExpenseZeroAndIdempotent() = runBlocking {
        val cmb = db.accountDao().findByAccountKey("CMB_4601")!!
        val alipay = db.accountDao().findByAccountKey("ALIPAY_BALANCE")!!
        val campus = db.accountDao().findByAccountKey("NEU_CAMPUS")!!
        db.accountDao().updateBalance(cmb.id, 100_000L, ts(2026, 11, 30, 0, 0))
        db.accountDao().updateBalance(alipay.id, 50_000L, ts(2026, 11, 30, 0, 0))
        db.accountDao().updateBalance(campus.id, 10_000L, ts(2026, 11, 30, 0, 0))

        // 1. 招行 -¥1.00 + 支付宝余额充值 +¥1.00 -> 招行 -1、支付宝 +1
        val t1 = ts(2026, 11, 30, 14, 0, 0)
        CmbCaptureCoordinator.record(
            db,
            NotifyEvent.CmbDebit(
                cardLast4 = "4601",
                amountCents = 100L,
                merchantRaw = "支付宝充值",
                occurredAt = t1,
                packageName = PackageWhitelist.CMB,
                isRepayment = false,
            ),
            rulesJson,
        )
        val aliRecharge = AlipayBillPageParser.Row(
            merchantRaw = "余额充值",
            amountCents = 100L,
            isCredit = true,
            payStatus = "交易成功",
            categoryHint = "",
            occurredAt = t1 + 5_000L,
            dedupHash = DedupHash.txHashWithSeq(t1 + 5_000L, 100L, "余额充值#IN", 0),
        )
        AlipayBillWriter.write(db, listOf(aliRecharge), rulesJson, t1 + 10_000L)
        assertEquals(99_900L, db.accountDao().findById(cmb.id)!!.balanceCents)
        assertEquals(50_100L, db.accountDao().findById(alipay.id)!!.balanceCents)

        // 2. 支付宝充校园卡 -¥1.00 + 校园卡巡检 +¥1.00（时间戳差 90 秒）
        val t2 = ts(2026, 11, 30, 14, 10, 0)
        SingleSourceLedger.recordIntent(
            db,
            PaymentIntent(PayChannel.ALIPAY, PaymentKind.PAYMENT, 100L, "一卡通充值", "余额", t2, PackageWhitelist.ALIPAY, CaptureSource.ALIPAY_NOTIF),
            rulesJson,
        )!!
        assertEquals(50_000L, db.accountDao().findById(alipay.id)!!.balanceCents)

        val campusRecord = CampusBillRecord(
            merchant = "支付宝充值圈款",
            occurredAt = t2 + 90_000L,
            amountCents = 100L,
            isCredit = true,
            type = TxType.TRANSFER,
            dedupHash = DedupHash.txHashWithSeq(t2 + 90_000L, 100L, "支付宝充值圈款", 0),
        )
        val firstCampus = CampusLedgerWriter.write(db, listOf(campusRecord), rulesJson, t2 + 95_000L)
        assertEquals(1, firstCampus.inserted)
        assertEquals(50_000L, db.accountDao().findById(alipay.id)!!.balanceCents)
        assertEquals(10_100L, db.accountDao().findById(campus.id)!!.balanceCents)

        // 净支出必须恒为 0
        val allTxs = db.transactionDao().findBetween(t1 - 60_000L, t2 + 180_000L)
        assertEquals(0L, allTxs.filter { it.type == TxType.EXPENSE }.sumOf { it.effectiveAmountCents })
        assertTrue(allTxs.all { it.type == TxType.TRANSFER })

        // 3. 再次运行校园卡巡检，校园卡余额绝不二次 +1
        val secondCampus = CampusLedgerWriter.write(db, listOf(campusRecord), rulesJson, t2 + 120_000L)
        assertEquals(0, secondCampus.inserted)
        assertEquals(10_100L, db.accountDao().findById(campus.id)!!.balanceCents)
    }

    @Test
    fun alipayNotificationAndAlipayBillAuthoritativeDeduplication() = runBlocking {
        val alipay = db.accountDao().findByAccountKey("ALIPAY_BALANCE")!!
        db.accountDao().updateBalance(alipay.id, 50_000L, ts(2026, 11, 30, 0, 0))

        val t = ts(2026, 11, 30, 15, 0, 0)
        SingleSourceLedger.recordIntent(
            db,
            PaymentIntent(PayChannel.ALIPAY, PaymentKind.PAYMENT, 100L, "支付", "余额", t, PackageWhitelist.ALIPAY, CaptureSource.ALIPAY_NOTIF),
            rulesJson,
        )!!
        assertEquals(49_900L, db.accountDao().findById(alipay.id)!!.balanceCents)

        val billRow = AlipayBillPageParser.Row(
            merchantRaw = "蜜雪冰城",
            amountCents = 100L,
            isCredit = false,
            payStatus = "交易成功",
            categoryHint = "",
            occurredAt = t + 20_000L,
            dedupHash = DedupHash.txHashWithSeq(t + 20_000L, 100L, "蜜雪冰城", 0),
        )
        AlipayBillWriter.write(db, listOf(billRow), rulesJson, t + 25_000L)

        val txs = db.transactionDao().findBetween(t - 60_000L, t + 60_000L)
        assertEquals(1, txs.size)
        assertEquals("蜜雪冰城", txs.single().merchantRaw)
        assertEquals(EnrichmentState.ENRICHED, txs.single().enrichmentState)
        assertEquals(49_900L, db.accountDao().findById(alipay.id)!!.balanceCents)
    }

    @Test
    fun cmbBillPageParserParsesBillAndIgnoresNonBillPagesAndClassifiesTransfers() {
        val pageAt = ts(2026, 11, 30, 18, 0)
        val billTexts = listOf(
            "收支明细",
            "全部",
            "支出",
            "收入",
            "2026-11-30",
            "朝朝宝转入",
            "-100.00",
            "14:20",
            "余额 12,345.67",
            "朝朝宝转出",
            "+50.00",
            "15:10",
            "瑞幸咖啡",
            "-18.50",
            "16:05",
            "零元测试",
            "-0.00",
            "16:06",
        )
        assertTrue(CmbBillPageParser.looksLikeBillPage(billTexts))
        val parsed = CmbBillPageParser.parse(billTexts, pageAt, zone)
        assertEquals(3, parsed.rows.size)
        assertEquals("朝朝宝转入", parsed.rows[0].merchantRaw)
        assertEquals(10_000L, parsed.rows[0].amountCents)
        assertFalse(parsed.rows[0].isCredit)
        assertEquals(TxType.TRANSFER, TransferRules.classifyType(parsed.rows[0].merchantRaw, parsed.rows[0].isCredit))

        assertEquals("朝朝宝转出", parsed.rows[1].merchantRaw)
        assertEquals(5_000L, parsed.rows[1].amountCents)
        assertTrue(parsed.rows[1].isCredit)
        assertEquals(TxType.TRANSFER, TransferRules.classifyType(parsed.rows[1].merchantRaw, parsed.rows[1].isCredit))

        assertEquals("瑞幸咖啡", parsed.rows[2].merchantRaw)
        assertEquals(1_850L, parsed.rows[2].amountCents)
        assertEquals(TxType.EXPENSE, TransferRules.classifyType(parsed.rows[2].merchantRaw, parsed.rows[2].isCredit))

        val homeOrTransferTexts = listOf("招商银行", "我的资产", "12,345.67", "快速转账", "收支明细")
        assertFalse(CmbBillPageParser.looksLikeBillPage(homeOrTransferTexts))
    }

    @Test
    fun alipayRawNotificationThenAlipayCampusBillThenCampusPatrolNoDoubleDelta() = runBlocking {
        val alipay = db.accountDao().findByAccountKey("ALIPAY_BALANCE")!!
        val campus = db.accountDao().findByAccountKey("NEU_CAMPUS")!!
        db.accountDao().updateBalance(alipay.id, 50_000L, ts(2026, 11, 30, 0, 0))
        db.accountDao().updateBalance(campus.id, 10_000L, ts(2026, 11, 30, 0, 0))

        // 1. 支付宝先收到裸通知 -¥1.00
        val t = ts(2026, 11, 30, 19, 0, 0)
        SingleSourceLedger.recordIntent(
            db,
            PaymentIntent(PayChannel.ALIPAY, PaymentKind.PAYMENT, 100L, "支付", "余额", t, PackageWhitelist.ALIPAY, CaptureSource.ALIPAY_NOTIF),
            rulesJson,
        )!!
        assertEquals(49_900L, db.accountDao().findById(alipay.id)!!.balanceCents)

        // 2. 支付宝同步扫到「东北大学_充值_一卡通充值 -¥1.00」-> 原地升级为 TRANSFER(ALIPAY -> CAMPUS)，仅给校园卡加 1 次 +¥1.00
        val aliRow = AlipayBillPageParser.Row(
            merchantRaw = "东北大学_充值_一卡通充值",
            amountCents = 100L,
            isCredit = false,
            payStatus = "交易成功",
            categoryHint = "",
            occurredAt = t + 20_000L,
            dedupHash = DedupHash.txHashWithSeq(t + 20_000L, 100L, "东北大学_充值_一卡通充值", 0),
        )
        AlipayBillWriter.write(db, listOf(aliRow), rulesJson, t + 25_000L)
        assertEquals(49_900L, db.accountDao().findById(alipay.id)!!.balanceCents)
        assertEquals(10_100L, db.accountDao().findById(campus.id)!!.balanceCents)

        // 3. 再运行校园卡巡检 +¥1.00 -> 命中已配对分支幂等跳过，绝不重复加钱
        val campusRecord = CampusBillRecord(
            merchant = "支付宝充值圈款",
            occurredAt = t + 80_000L,
            amountCents = 100L,
            isCredit = true,
            type = TxType.TRANSFER,
            dedupHash = DedupHash.txHashWithSeq(t + 80_000L, 100L, "支付宝充值圈款", 0),
        )
        val campusOut = CampusLedgerWriter.write(db, listOf(campusRecord), rulesJson, t + 90_000L)
        assertEquals(0, campusOut.inserted)

        val txs = db.transactionDao().findBetween(t - 60_000L, t + 180_000L)
        assertEquals(1, txs.size)
        val tx = txs.single()
        assertEquals(TxType.TRANSFER, tx.type)
        assertEquals(alipay.id, tx.accountId)
        assertEquals(campus.id, tx.targetAccountId)
        assertEquals("东北大学_充值_一卡通充值", tx.merchantRaw)
        assertEquals(EnrichmentState.ENRICHED, tx.enrichmentState)
        assertEquals(49_900L, db.accountDao().findById(alipay.id)!!.balanceCents)
        assertEquals(10_100L, db.accountDao().findById(campus.id)!!.balanceCents)
        assertEquals(0L, txs.filter { it.type == TxType.EXPENSE }.sumOf { it.effectiveAmountCents })
    }

    @Test
    fun cmbCardToCardSymmetricTransferMovesBalancesWithoutDoubling() = runBlocking {
        val cmb4601 = db.accountDao().findByAccountKey("CMB_4601")!!
        db.accountDao().updateBalance(cmb4601.id, 50_000L, ts(2026, 12, 1, 0, 0))
        val homeVm = com.quietledger.app.feature.ledger.home.HomeViewModel(db, zone)
        val add4602 = homeVm.addManualBankCardInTx("备用卡[4602]", "招商银行", "4602", ts(2026, 12, 1, 0, 1))
        val card4602Id = add4602.accountId!!

        val t = ts(2026, 12, 1, 15, 55, 0)
        val rows = listOf(
            com.quietledger.app.core.engine.cmb.CmbBillRow(
                merchantRaw = "转账-示例云杉(4602)",
                amountCents = 15_000L,
                isCredit = false,
                cardLast4 = "4601",
                occurredAt = t,
                excludeFromBudget = true,
                needsManualReview = false,
                dedupHash = DedupHash.txHashWithSeq(t, 15_000L, "转账-示例云杉(4602)", 0),
            ),
            com.quietledger.app.core.engine.cmb.CmbBillRow(
                merchantRaw = "转账-示例云杉(4601)",
                amountCents = 15_000L,
                isCredit = true,
                cardLast4 = "4602",
                occurredAt = t,
                excludeFromBudget = true,
                needsManualReview = false,
                dedupHash = DedupHash.txHashWithSeq(t, 15_000L, "转账-示例云杉(4601)#CMB_IN", 0),
            ),
        )
        val out = com.quietledger.app.feature.capture.accessibility.CmbBillWriter.writeBankRows(db, rows, rulesJson, t + 5_000L)
        assertEquals(1, out.inserted)
        assertEquals(1, out.merged)

        val stored = db.transactionDao().findBetween(t - 60_000L, t + 60_000L)
        assertEquals(1, stored.size)
        val tx = stored.single()
        assertEquals(TxType.TRANSFER, tx.type)
        assertEquals(cmb4601.id, tx.accountId)
        assertEquals(card4602Id, tx.targetAccountId)
        assertEquals(false, tx.excludeFromBudget)
        assertEquals(35_000L, db.accountDao().findById(cmb4601.id)!!.balanceCents)
        assertEquals(15_000L, db.accountDao().findById(card4602Id)!!.balanceCents)

        // 验证账单副标题包含尾号
        val accountsDomain = db.accountDao().getAll().map(com.quietledger.app.feature.ledger.home.HomeViewModel::toAccount).associateBy { it.id }
        val rowModel = com.quietledger.app.feature.ledger.ledger.LedgerPresenter.rowOf(
            com.quietledger.app.feature.capture.SingleSourceLedger.toDomain(tx),
            accountsDomain,
            mapOf("social_transfer" to "转账"),
        )
        assertTrue(rowModel.subtitle.contains("尾号4601"))
        assertTrue(rowModel.subtitle.contains("4602"))
    }

    @Test
    fun addManualBankCardAndRenameAccountPersistAndRefreshSnapshot() = runBlocking {
        val homeVm = com.quietledger.app.feature.ledger.home.HomeViewModel(db, zone)
        // 非法尾号拦截
        assertFalse(homeVm.addManualBankCardInTx("", "平安银行", "12a").success)
        assertFalse(homeVm.addManualBankCardInTx("", "平安银行", "123").success)
        assertFalse(homeVm.addManualBankCardInTx("", "  ", "5012").success)

        // 名称留空默认拼接 银行[尾号]
        val added = homeVm.addManualBankCardInTx("", "平安银行", "5012", ts(2026, 12, 1, 16, 0))
        assertTrue(added.success)
        val cardId = added.accountId!!
        val entity = db.accountDao().findById(cardId)!!
        assertEquals("平安银行[5012]", entity.name)
        assertEquals(0L, entity.balanceCents)
        assertTrue(entity.isEnabled)
        assertTrue(entity.isIncludedInNetWorth)

        // 同银行同尾号防重
        val dup = homeVm.addManualBankCardInTx("其他名称", "平安银行", "5012", ts(2026, 12, 1, 16, 1))
        assertFalse(dup.success)
        assertEquals("该银行尾号已存在", dup.message)

        // 改名后数据库与首页快照同步更新且余额不受影响
        db.accountDao().updateBalance(cardId, 43_100L, ts(2026, 12, 1, 16, 2))
        assertFalse(homeVm.renameAccountInTx(cardId, "   "))
        assertTrue(homeVm.renameAccountInTx(cardId, "平安工资卡", ts(2026, 12, 1, 16, 3)))
        assertEquals("平安工资卡", db.accountDao().findById(cardId)!!.name)
        assertEquals(43_100L, db.accountDao().findById(cardId)!!.balanceCents)

        val snap = homeVm.snapshot(ts(2026, 12, 1, 16, 5))
        assertTrue(snap.bankCards.any { it.accountId == cardId && it.name == "平安工资卡" && it.balanceCents == 43_100L })
    }

    @Test
    fun deleteBankCardPhysicalDeletesEmptyCardAndSoftDisablesLinkedCard() = runBlocking {
        val homeVm = com.quietledger.app.feature.ledger.home.HomeViewModel(db, zone)
        val emptyCard = homeVm.addManualBankCardInTx("零流水卡", "交通银行", "7788", ts(2026, 12, 1, 10, 0))
        val linkedCard = homeVm.addManualBankCardInTx("工资卡", "工商银行", "6699", ts(2026, 12, 1, 10, 1))
        val emptyId = emptyCard.accountId!!
        val linkedId = linkedCard.accountId!!

        // 1. 无关联流水的卡：物理删除
        val deleteEmpty = homeVm.deleteBankCardInTx(emptyId, ts(2026, 12, 1, 10, 5))
        assertTrue(deleteEmpty.removed)
        assertTrue(deleteEmpty.physicalDeleted)
        assertEquals("已删除「零流水卡」", deleteEmpty.message)
        assertNull(db.accountDao().findById(emptyId))

        // 2. 有关联历史流水的卡：给卡校准余额并写入 1 笔流水
        db.accountDao().updateBalance(linkedId, 40_000L, ts(2026, 12, 1, 10, 6))
        val txTime = ts(2026, 12, 1, 11, 0)
        val recordRes = com.quietledger.app.feature.ledger.home.ManualLedger.record(
            db,
            com.quietledger.app.core.engine.manual.ManualEntry.Draft(
                amountCents = 5_000L,
                type = TxType.EXPENSE,
                accountId = linkedId,
                categoryId = "dining",
                merchant = "测试食堂",
                occurredAt = txTime,
            ),
            nowMillis = txTime + 1_000L,
        )
        assertTrue(recordRes is com.quietledger.app.feature.ledger.home.ManualLedger.Result.Inserted)
        val snapBefore = homeVm.snapshot(txTime + 2_000L)
        assertTrue(snapBefore.bankCards.any { it.accountId == linkedId })
        val expectedLinkedBalance = db.accountDao().findById(linkedId)!!.balanceCents!!

        // 软移出不崩溃（避免 FOREIGN KEY RESTRICT），历史流水保留且总净资产扣减
        val deleteLinked = homeVm.deleteBankCardInTx(linkedId, txTime + 3_000L)
        assertTrue(deleteLinked.removed)
        assertFalse(deleteLinked.physicalDeleted)
        assertEquals("已移出「工资卡」（历史流水已保留）", deleteLinked.message)

        val disabledEntity = db.accountDao().findById(linkedId)!!
        assertFalse(disabledEntity.isEnabled)
        assertFalse(disabledEntity.isIncludedInNetWorth)
        assertEquals(1, db.transactionDao().countByAccount(linkedId))

        val snapAfter = homeVm.snapshot(txTime + 4_000L)
        assertFalse(snapAfter.bankCards.any { it.accountId == linkedId })
        assertEquals(snapBefore.netWorthCents - expectedLinkedBalance, snapAfter.netWorthCents)
    }

    @Test
    fun alipayMillisecondRefreshUpgradesPlaceholderOnlyAfterExplicitMerge() = runBlocking {
        val alipay = db.accountDao().findByAccountKey("ALIPAY_BALANCE")!!
        db.accountDao().updateBalance(alipay.id, 10_000L, ts(2026, 12, 1, 0, 0))

        val t = ts(2026, 12, 1, 20, 46, 0)
        // 第 1 条通知：占位商户名 -1.00
        SingleSourceLedger.recordIntent(
            db,
            PaymentIntent(PayChannel.ALIPAY, PaymentKind.PAYMENT, 100L, "支付", "余额", t, PackageWhitelist.ALIPAY, CaptureSource.ALIPAY_NOTIF),
            rulesJson,
        )
        // 500ms 后通知刷新重发（不同 postTime 毫秒导致 DedupHash 不同，但带真实商户名）
        SingleSourceLedger.recordIntent(
            db,
            PaymentIntent(PayChannel.ALIPAY, PaymentKind.PAYMENT, 100L, "瑞幸咖啡", "余额", t + 500L, PackageWhitelist.ALIPAY, CaptureSource.ALIPAY_NOTIF),
            rulesJson,
        )

        val review = db.transactionDao().reviews().single()
        assertEquals("支付", db.transactionDao().findById(review.originTxId)!!.merchantRaw)
        assertEquals(9_900L, db.accountDao().findById(alipay.id)!!.balanceCents)
        assertTrue(WalletNotificationGuard.resolve(db, review.dedupHash, review.originTxId, rulesJson))
        val txs = db.transactionDao().findBetween(t - 60_000L, t + 60_000L)
        assertEquals(1, txs.size)
        assertEquals("瑞幸咖啡", txs.single().merchantRaw)
        assertEquals(9_900L, db.accountDao().findById(alipay.id)!!.balanceCents)
    }

    @Test
    fun cmbMoneyFundIgnoredImmediatelyWithoutRestartAndSurvivesColdStartHeal() = runBlocking {
        val cmb = db.accountDao().findByAccountKey("CMB_4601")!!
        db.accountDao().updateBalance(cmb.id, 50_000L, ts(2026, 12, 1, 0, 0))

        val t = ts(2026, 12, 1, 15, 53, 0)
        val row = com.quietledger.app.core.engine.cmb.CmbBillRow(
            merchantRaw = "朝朝宝赎回",
            amountCents = 100L,
            isCredit = true,
            cardLast4 = "4601",
            occurredAt = t,
            excludeFromBudget = false,
            needsManualReview = false,
            dedupHash = DedupHash.txHashWithSeq(t, 100L, "朝朝宝赎回#CMB_IN", 0),
        )
        val out = com.quietledger.app.feature.capture.accessibility.CmbBillWriter.writeBankRows(db, listOf(row), rulesJson, t + 1_000L)
        assertEquals(0, out.inserted)

        // 无需重启即刻 IGNORED + INCOME（保留 +¥1.00，不动余额，不计支出/收入）
        val stored = db.transactionDao().findBetween(t - 60_000L, t + 60_000L).single()
        assertEquals(com.quietledger.app.core.model.ReviewStatus.IGNORED, stored.reviewStatus)
        assertEquals(TxType.INCOME, stored.type)
        assertEquals(0L, stored.effectiveAmountCents)
        assertTrue(stored.excludeFromBudget)
        assertNull(stored.targetAccountId)
        assertEquals(50_000L, db.accountDao().findById(cmb.id)!!.balanceCents)

        // 模拟冷启动顺序自愈：先 healMoneyFundRows 再 healOrphanTransfers，绝不把 +¥ 翻成 EXPENSE 负号
        db.transactionDao().healMoneyFundRows()
        db.transactionDao().healOrphanTransfers()
        val afterHeal = db.transactionDao().findById(stored.id)!!
        assertEquals(TxType.INCOME, afterHeal.type)
        assertEquals(com.quietledger.app.core.model.ReviewStatus.IGNORED, afterHeal.reviewStatus)
    }

    @Test
    fun cmbQueryTransferWithoutParenthesesDeduplicatesToSingleTransferWithZeroNet() = runBlocking {
        val cmb4601 = db.accountDao().findByAccountKey("CMB_4601")!!
        db.accountDao().updateBalance(cmb4601.id, 50_000L, ts(2026, 12, 1, 0, 0))
        val homeVm = com.quietledger.app.feature.ledger.home.HomeViewModel(db, zone)
        val card4602Id = homeVm.addManualBankCardInTx("备用卡[4602]", "招商银行", "4602", ts(2026, 12, 1, 0, 1)).accountId!!

        val t = ts(2026, 12, 1, 15, 55, 0)
        val rows = listOf(
            com.quietledger.app.core.engine.cmb.CmbBillRow(
                merchantRaw = "转账-姓名 4602",
                amountCents = 15_000L,
                isCredit = false,
                cardLast4 = "4601",
                occurredAt = t,
                excludeFromBudget = true,
                needsManualReview = false,
                dedupHash = DedupHash.txHashWithSeq(t, 15_000L, "转账-姓名 4602", 0),
            ),
            com.quietledger.app.core.engine.cmb.CmbBillRow(
                merchantRaw = "转账-姓名 4601",
                amountCents = 15_000L,
                isCredit = true,
                cardLast4 = "4602",
                occurredAt = t,
                excludeFromBudget = true,
                needsManualReview = false,
                dedupHash = DedupHash.txHashWithSeq(t, 15_000L, "转账-姓名 4601#CMB_IN", 0),
            ),
        )
        val out = com.quietledger.app.feature.capture.accessibility.CmbBillWriter.writeBankRows(db, rows, rulesJson, t + 2_000L)
        assertEquals(1, out.inserted)
        assertEquals(1, out.merged)

        val txs = db.transactionDao().findBetween(t - 60_000L, t + 60_000L)
        assertEquals(1, txs.size)
        val tx = txs.single()
        assertEquals(TxType.TRANSFER, tx.type)
        assertEquals(cmb4601.id, tx.accountId)
        assertEquals(card4602Id, tx.targetAccountId)
        assertEquals(0L, tx.effectiveAmountCents)
        assertEquals(35_000L, db.accountDao().findById(cmb4601.id)!!.balanceCents)
        assertEquals(15_000L, db.accountDao().findById(card4602Id)!!.balanceCents)
        val domainTxs = txs.map(com.quietledger.app.feature.capture.SingleSourceLedger::toDomain)
        assertEquals(0L, com.quietledger.app.core.engine.ledger.StatsRules.netExpenseCents(domainTxs))
        assertEquals(0L, com.quietledger.app.core.engine.ledger.StatsRules.netIncomeCents(domainTxs))
    }

    @Test
    fun unionPayIncomeExternalTransferAndUnmatchedAlipayRechargeHaveZeroOrphanTransfers() = runBlocking {
        val cmb = db.accountDao().findByAccountKey("CMB_4601")!!
        val alipay = db.accountDao().findByAccountKey("ALIPAY_BALANCE")!!
        db.accountDao().updateBalance(cmb.id, 10_000L, ts(2026, 12, 1, 0, 0))
        db.accountDao().updateBalance(alipay.id, 5_000L, ts(2026, 12, 1, 0, 0))

        val t = ts(2026, 12, 1, 16, 0, 0)
        // 1. 招行「银联代付 +500.00」-> INCOME 且余额 +500.00
        // 2. 招行「银联转账(云闪付) +62.70」-> TRANSFER(external -> CMB_4601)，余额 +62.70，净支出 0
        val cmbRows = listOf(
            com.quietledger.app.core.engine.cmb.CmbBillRow(
                merchantRaw = "银联代付",
                amountCents = 50_000L,
                isCredit = true,
                cardLast4 = "4601",
                occurredAt = t,
                excludeFromBudget = false,
                needsManualReview = false,
                dedupHash = DedupHash.txHashWithSeq(t, 50_000L, "银联代付#CMB_IN", 0),
            ),
            com.quietledger.app.core.engine.cmb.CmbBillRow(
                merchantRaw = "银联转账(云闪付)",
                amountCents = 6_270L,
                isCredit = true,
                cardLast4 = "4601",
                occurredAt = t + 60_000L,
                excludeFromBudget = false,
                needsManualReview = false,
                dedupHash = DedupHash.txHashWithSeq(t + 60_000L, 6_270L, "银联转账(云闪付)#CMB_IN", 0),
            ),
        )
        com.quietledger.app.feature.capture.accessibility.CmbBillWriter.writeBankRows(db, cmbRows, rulesJson, t + 90_000L)

        // 3. 支付宝无配对「余额充值 +1.00」-> 降级为 INCOME 且余额 +1.00
        val aliRow = AlipayBillPageParser.Row(
            merchantRaw = "余额充值",
            amountCents = 100L,
            isCredit = true,
            payStatus = "交易成功",
            categoryHint = "",
            occurredAt = t + 300_000L,
            dedupHash = DedupHash.txHashWithSeq(t + 300_000L, 100L, "余额充值#ALI_IN", 0),
        )
        AlipayBillWriter.write(db, listOf(aliRow), rulesJson, t + 310_000L)

        assertEquals(66_270L, db.accountDao().findById(cmb.id)!!.balanceCents)
        assertEquals(5_100L, db.accountDao().findById(alipay.id)!!.balanceCents)

        val all = db.transactionDao().findBetween(t - 60_000L, t + 600_000L)
        assertEquals(3, all.size)
        val payIn = all.first { it.merchantRaw == "银联代付" }
        assertEquals(TxType.INCOME, payIn.type)
        assertNull(payIn.targetAccountId)

        val unionTransfer = all.first { it.merchantRaw == "银联转账(云闪付)" }
        val external = db.accountDao().findByAccountKey(com.quietledger.app.core.model.AccountKeys.EXTERNAL_TRANSFER)!!
        assertEquals(TxType.TRANSFER, unionTransfer.type)
        assertEquals(external.id, unionTransfer.accountId)
        assertEquals(cmb.id, unionTransfer.targetAccountId)

        val aliIn = all.first { it.merchantRaw == "余额充值" }
        assertEquals(TxType.INCOME, aliIn.type)
        assertNull(aliIn.targetAccountId)

        // 数据库绝不存在 TRANSFER + targetAccountId == null 的孤儿行
        assertTrue(all.none { it.type == TxType.TRANSFER && it.targetAccountId == null })
        val domainAll = all.map(com.quietledger.app.feature.capture.SingleSourceLedger::toDomain)
        assertEquals(0L, com.quietledger.app.core.engine.ledger.StatsRules.netExpenseCents(domainAll))
    }

    @Test
    fun cmbBareNotificationUpgradesInPlaceToTransferWhenQueryArrivesWithoutDoubleDelta() = runBlocking {
        val cmb = db.accountDao().findByAccountKey("CMB_4601")!!
        val campus = db.accountDao().findByAccountKey("NEU_CAMPUS")!!
        db.accountDao().updateBalance(cmb.id, 50_000L, ts(2026, 12, 1, 0, 0))
        db.accountDao().updateBalance(campus.id, 10_000L, ts(2026, 12, 1, 0, 0))

        // 1. 招行裸扣款通知 -1.00 先入库（EXPENSE，招行余额 -100）
        val t = ts(2026, 12, 1, 18, 0, 0)
        CmbCaptureCoordinator.record(
            db,
            NotifyEvent.CmbDebit(
                cardLast4 = "4601",
                amountCents = 100L,
                merchantRaw = "",
                occurredAt = t,
                packageName = PackageWhitelist.CMB,
                isRepayment = false,
            ),
            rulesJson,
        )
        assertEquals(49_900L, db.accountDao().findById(cmb.id)!!.balanceCents)

        // 2. 随后招行 银行流水 扫到「东北大学 -1.00」-> 原地升级为 TRANSFER(招行 -> 校园卡)，绝不二次扣招行
        val queryRow = com.quietledger.app.core.engine.cmb.CmbBillRow(
            merchantRaw = "东北大学",
            amountCents = 100L,
            isCredit = false,
            cardLast4 = "4601",
            occurredAt = t + 10_000L,
            excludeFromBudget = false,
            needsManualReview = false,
            dedupHash = DedupHash.txHashWithSeq(t + 10_000L, 100L, "东北大学", 0),
        )
        val out = com.quietledger.app.feature.capture.accessibility.CmbBillWriter.writeBankRows(
            db, listOf(queryRow), rulesJson, t + 15_000L,
        )
        assertEquals(0, out.inserted)
        assertEquals(1, out.merged)

        val txs = db.transactionDao().findBetween(t - 60_000L, t + 60_000L)
        assertEquals(1, txs.size)
        val tx = txs.single()
        assertEquals(TxType.TRANSFER, tx.type)
        assertEquals(cmb.id, tx.accountId)
        assertEquals(campus.id, tx.targetAccountId)
        assertEquals("social_transfer", tx.categoryId)
        assertEquals("东北大学", tx.merchantRaw)
        assertEquals(EnrichmentState.ENRICHED, tx.enrichmentState)
        assertEquals(0L, tx.effectiveAmountCents)
        assertEquals(49_900L, db.accountDao().findById(cmb.id)!!.balanceCents)
        assertEquals(10_100L, db.accountDao().findById(campus.id)!!.balanceCents)
        val domainTxs = txs.map(com.quietledger.app.feature.capture.SingleSourceLedger::toDomain)
        assertEquals(0L, com.quietledger.app.core.engine.ledger.StatsRules.netExpenseCents(domainTxs))
    }

    @Test
    fun unmanagedSubcardCreditFirstThenMainCardDebitDeduplicatesReverseOrder() = runBlocking {
        val cmb4601 = db.accountDao().findByAccountKey("CMB_4601")!!
        db.accountDao().updateBalance(cmb4601.id, 50_000L, ts(2026, 12, 1, 0, 0))

        val t = ts(2026, 12, 1, 19, 0, 0)
        // 倒序：先扫到未纳管副卡 9999 的入账行，后扫到主卡 4601 的出账行
        val rows = listOf(
            com.quietledger.app.core.engine.cmb.CmbBillRow(
                merchantRaw = "转账-姓名(4601)",
                amountCents = 15_000L,
                isCredit = true,
                cardLast4 = "9999",
                occurredAt = t,
                excludeFromBudget = true,
                needsManualReview = false,
                dedupHash = DedupHash.txHashWithSeq(t, 15_000L, "转账-姓名(4601)#CMB_IN", 0),
            ),
            com.quietledger.app.core.engine.cmb.CmbBillRow(
                merchantRaw = "转账-姓名(9999)",
                amountCents = 15_000L,
                isCredit = false,
                cardLast4 = "4601",
                occurredAt = t,
                excludeFromBudget = true,
                needsManualReview = false,
                dedupHash = DedupHash.txHashWithSeq(t, 15_000L, "转账-姓名(9999)", 0),
            ),
        )
        val out = com.quietledger.app.feature.capture.accessibility.CmbBillWriter.writeBankRows(
            db, rows, rulesJson, t + 5_000L,
        )
        assertEquals(1, out.inserted)
        assertEquals(1, out.merged)

        val txs = db.transactionDao().findBetween(t - 60_000L, t + 60_000L)
        assertEquals(1, txs.size)
        val tx = txs.single()
        val external = db.accountDao().findByAccountKey(com.quietledger.app.core.model.AccountKeys.EXTERNAL_TRANSFER)!!
        assertEquals(TxType.TRANSFER, tx.type)
        assertEquals(cmb4601.id, tx.accountId)
        assertEquals(external.id, tx.targetAccountId)
        assertEquals(35_000L, db.accountDao().findById(cmb4601.id)!!.balanceCents)
        val domainTxs = txs.map(com.quietledger.app.feature.capture.SingleSourceLedger::toDomain)
        assertEquals(0L, com.quietledger.app.core.engine.ledger.StatsRules.netExpenseCents(domainTxs))
        assertEquals(0L, com.quietledger.app.core.engine.ledger.StatsRules.netIncomeCents(domainTxs))
    }

    @Test
    fun contextLinkedUnrenamedUserConfirmedRowUpgradesMerchantOnCmbQuerySync() = runBlocking {
        val cmb4601 = db.accountDao().findByAccountKey("CMB_4601")!!
        val initialBal = cmb4601.balanceCents
        val notifTime = 1_796_876_985_258L // 12:29:45
        val queryTime = 1_796_876_940_000L // 12:29:00

        db.transactionDao().insert(
            TransactionEntity(
                type = TxType.EXPENSE,
                amountCents = 2064L,
                effectiveAmountCents = 2064L,
                accountId = cmb4601.id,
                merchantRaw = "京东",
                merchantNormalized = "京东",
                itemTitle = "京东",
                categoryId = "shopping",
                classifyTier = ClassifyTier.TIER1_MEMORY,
                reviewStatus = ReviewStatus.USER_CONFIRMED,
                enrichmentState = EnrichmentState.CONTEXT_LINKED,
                dedupHash = DedupHash.txHash(notifTime, 2064L, "京东"),
                occurredAt = notifTime,
                createdAt = notifTime,
                mergedRolesMask = CaptureRole.BANK_NOTIFY.bit,
            ),
        )

        val rows = listOf(
            com.quietledger.app.core.engine.cmb.CmbBillRow(
                merchantRaw = "示例市春日区山野食堂砂锅饭…",
                amountCents = 2064L,
                isCredit = false,
                cardLast4 = "4601",
                occurredAt = queryTime,
                excludeFromBudget = false,
                needsManualReview = false,
                dedupHash = DedupHash.txHashWithSeq(queryTime, 2064L, "示例市春日区山野食堂砂锅饭…", 0),
            ),
        )
        val out = com.quietledger.app.feature.capture.accessibility.CmbBillWriter.writeBankRows(
            db, rows, rulesJson, queryTime + 60_000L,
        )
        assertEquals(0, out.inserted)
        assertEquals(1, out.merged)

        val tx = db.transactionDao().findBetween(queryTime - 60_000L, notifTime + 60_000L).single()
        assertEquals("示例市春日区山野食堂砂锅饭…", tx.merchantRaw)
        assertEquals("示例市春日区山野食堂砂锅饭…", tx.itemTitle)
        assertEquals(EnrichmentState.ENRICHED, tx.enrichmentState)
        assertEquals(ReviewStatus.USER_CONFIRMED, tx.reviewStatus)
        assertEquals("shopping", tx.categoryId)
        assertEquals(initialBal, db.accountDao().findById(cmb4601.id)!!.balanceCents)
    }

    @Test
    fun contextLinkedManuallyRenamedRowKeepsCustomAliasOnCmbQuerySync() = runBlocking {
        val cmb4601 = db.accountDao().findByAccountKey("CMB_4601")!!
        val notifTime = 1_796_876_985_258L
        val queryTime = 1_796_876_940_000L

        db.transactionDao().insert(
            TransactionEntity(
                type = TxType.EXPENSE,
                amountCents = 2064L,
                effectiveAmountCents = 2064L,
                accountId = cmb4601.id,
                merchantRaw = "京东",
                merchantNormalized = "京东",
                itemTitle = "我手动备注的砂锅饭",
                categoryId = "dining",
                classifyTier = ClassifyTier.TIER1_MEMORY,
                reviewStatus = ReviewStatus.USER_CONFIRMED,
                enrichmentState = EnrichmentState.CONTEXT_LINKED,
                dedupHash = DedupHash.txHash(notifTime, 2064L, "京东"),
                occurredAt = notifTime,
                createdAt = notifTime,
                mergedRolesMask = CaptureRole.BANK_NOTIFY.bit,
            ),
        )

        val rows = listOf(
            com.quietledger.app.core.engine.cmb.CmbBillRow(
                merchantRaw = "示例市春日区山野食堂砂锅饭…",
                amountCents = 2064L,
                isCredit = false,
                cardLast4 = "4601",
                occurredAt = queryTime,
                excludeFromBudget = false,
                needsManualReview = false,
                dedupHash = DedupHash.txHashWithSeq(queryTime, 2064L, "示例市春日区山野食堂砂锅饭…", 0),
            ),
        )
        val out = com.quietledger.app.feature.capture.accessibility.CmbBillWriter.writeBankRows(
            db, rows, rulesJson, queryTime + 60_000L,
        )
        assertEquals(0, out.inserted)
        assertEquals(1, out.merged)

        val tx = db.transactionDao().findBetween(queryTime - 60_000L, notifTime + 60_000L).single()
        assertEquals("京东", tx.merchantRaw)
        assertEquals("我手动备注的砂锅饭", tx.itemTitle)
        assertEquals(EnrichmentState.CONTEXT_LINKED, tx.enrichmentState)
    }

    @Test fun sameMerchantTwoDaysOffAndAcrossMonthDoesNotChargeAgain() = runBlocking {
        val dao = db.transactionDao()
        val account = db.accountDao().findByAccountKey("CMB_4601")!!
        db.accountDao().updateBalance(account.id, 100000, 0)
        val base = scan(ts(2026, 12, 12, 11, 41, 18), "京东测试文创旗舰店", "gift", 1572)
        val wrong = base.copy(occurredAt = ts(2026, 12, 14, 11, 41), dedupHash = "wrong")
        val month = base.copy(occurredAt = ts(2027, 1, 2, 11, 41), dedupHash = "month")
        suspend fun save(vararg rows: CmbBillRow) =
            CmbBillWriter.writeBankRows(db, rows.toList(), rulesJson)
        assertEquals(1, save(base).inserted)
        assertEquals(2, save(wrong, month).conflicts)
        assertEquals(1, dao.count())
        val original = dao.findByDedupHash("gift")!!
        assertTrue(CmbBillWriter.resolveDuplicate(db, "wrong", original.id, rulesJson))
        assertTrue(CmbBillWriter.ignoreBankReview(db, "month"))
        assertEquals(0, save(wrong, month).inserted)
        assertEquals(98428L, db.accountDao().findById(account.id)!!.balanceCents)
        assertEquals(1, save(wrong.copy(dedupHash = "different", merchantRaw = "山城热面")).inserted)
        assertEquals(1, save(month.copy(dedupHash = "later", occurredAt = ts(2027, 1, 2, 11, 47))).inserted)
        assertEquals(0, dao.reviews().size)
    }

    @Test fun uncertainDateCannotChangeMerchantOrBudgetOnSameMinuteCollision() = runBlocking {
        val at = ts(2026, 12, 14, 11, 41)
        val local = scan(at, "早餐店", "local", 1572)
        val unknown = local.copy(merchantRaw = "礼品卡店", dedupHash = "collision",
            excludeFromBudget = true, dateUncertain = true, needsManualReview = true)
        CmbBillWriter.writeBankRows(db, listOf(local), rulesJson)
        val dao = db.transactionDao()
        val original = dao.findByDedupHash("local")!!
        assertEquals(1, CmbBillWriter.writeBankRows(db, listOf(unknown), rulesJson).conflicts)
        assertEquals(original, dao.findById(original.id))
        assertEquals(original.id, dao.reviews().single().originTxId)
        assertTrue(CmbBillWriter.ignoreBankReview(db, "collision"))
        assertEquals(original, dao.findById(original.id))
    }

    @Test fun uncertainDatesStayUnpostedUntilChosenAndIgnoreIsPersistent() = runBlocking {
        val account = db.accountDao().findByAccountKey("CMB_4601")!!
        db.accountDao().updateBalance(account.id, 10000, 0)
        val item = scan(ts(2026, 12, 14, 9, 32), "春风便利店", "uncertain", 860)
            .copy(dateUncertain = true, needsManualReview = true)
        val rows = listOf(item, item.copy(dedupHash = "other", amountCents = 120))
        assertEquals(2, CmbBillWriter.writeBankRows(db, rows, rulesJson).conflicts)
        assertEquals(0, db.transactionDao().count())
        assertEquals(10000L, db.accountDao().findById(account.id)!!.balanceCents)
        assertTrue(CmbBillWriter.ignoreBankReview(db, "uncertain"))
        assertFalse(CmbBillWriter.resolveDuplicate(db, "uncertain", null, rulesJson))
        assertTrue(CmbBillWriter.resolveDuplicate(db, "other", null, rulesJson))
        assertFalse(CmbBillWriter.resolveDuplicate(db, "other", null, rulesJson))
        assertEquals(0, CmbBillWriter.writeBankRows(db, rows, rulesJson).conflicts)
        assertTrue(db.transactionDao().reviews().isEmpty())
        assertEquals(9880L, db.accountDao().findById(account.id)!!.balanceCents)
    }

    @Test fun shiftedTransferBothLegsShareOneDecisionAndMoveEachBalanceOnce() = runBlocking {
        val main = db.accountDao().findByAccountKey("CMB_4601")!!.id
        val peer = com.quietledger.app.feature.ledger.home.HomeViewModel(db, zone)
            .addManualBankCardInTx("备用卡", "招商银行", "4602").accountId!!
        db.accountDao().updateBalance(main, 50000L, 0L)
        db.accountDao().updateBalance(peer, 0L, 0L)
        fun legs(day: Int): List<CmbBillRow> {
            val debit = scan(ts(2026, 12, day, 19, 7), "转账一自己(4602)", "debit$day", 15000)
            return listOf(debit, debit.copy(dedupHash = "credit$day", isCredit = true,
                merchantRaw = "转账一自己(4601)", cardLast4 = "4602"))
        }
        suspend fun scanDay(day: Int) = CmbBillWriter.writeBankRows(db, legs(day), rulesJson)
        assertEquals(1, scanDay(7).inserted)
        val original = db.transactionDao().findByDedupHash("debit7")!!
        assertEquals(1, scanDay(8).conflicts)
        assertTrue(CmbBillWriter.resolveDuplicate(db, "debit8", original.id, rulesJson))
        assertEquals(0, scanDay(8).conflicts)
        assertEquals(original, db.transactionDao().findById(original.id))
        assertEquals(35000L, db.accountDao().findById(main)!!.balanceCents)
        assertEquals(15000L, db.accountDao().findById(peer)!!.balanceCents)
        assertEquals(1, scanDay(10).conflicts)
        assertTrue(CmbBillWriter.resolveDuplicate(db, "debit10", null, rulesJson))
        assertEquals(0, scanDay(10).inserted)
        assertEquals(20000L, db.accountDao().findById(main)!!.balanceCents)
        assertEquals(30000L, db.accountDao().findById(peer)!!.balanceCents)
        assertEquals(2, db.transactionDao().count())
    }

    @Test fun shiftedRefundAndPurchaseDoNotCreateSecondPair() = runBlocking {
        val card = db.accountDao().findByAccountKey("CMB_4601")!!
        db.accountDao().updateBalance(card.id, 50000L, 0L)
        fun rows(day: Int) = listOf(
            scan(ts(2026, 12, day, 18, 23), "云杉测试商行", "pay$day", 1852),
            scan(ts(2026, 12, day, 18, 23), "京东商城-云杉测试商行退款", "refund$day", 1852).copy(isCredit = true),
        )
        val dao = db.transactionDao()
        assertEquals(2, CmbBillWriter.writeBankRows(db, rows(9), rulesJson).inserted)
        val refund = dao.findByDedupHash("refund9")!!
        assertEquals(dao.findByDedupHash("pay9")!!.id, refund.refundOfTxId)
        assertEquals(2, CmbBillWriter.writeBankRows(db, rows(10), rulesJson).conflicts)
        assertTrue(CmbBillWriter.resolveDuplicate(db, "refund10", refund.id, rulesJson))
        assertTrue(CmbBillWriter.resolveDuplicate(db, "pay10", refund.refundOfTxId, rulesJson))
        assertEquals(refund, dao.findById(refund.id))
        assertEquals(2, dao.count())
        assertEquals(50000L, db.accountDao().findById(card.id)!!.balanceCents)
    }

    private fun scan(time: Long, merchant: String, hash: String, amount: Long = 12436L) =
        CmbBillRow(merchant, amount, false, "4601", time, false, false, hash)

    @Test fun mergedWalletNotificationReplayAfterBankWindowDoesNotDebitWallet() = runBlocking {
        val card = db.accountDao().findByAccountKey("CMB_4601")!!
        val at = ts(2026, 12, 14, 17, 32)
        db.accountDao().updateBalance(card.id, 100_000L, at)
        for ((idx, channel) in PayChannel.entries.withIndex()) {
            val cents = 1000L + idx
            val wallet = db.accountDao().findByAccountKey(channel.accountKey)!!
            db.accountDao().updateBalance(wallet.id, 10_000L, at)
            val bankName = if (channel == PayChannel.ALIPAY) "支付宝-瑞幸咖啡" else ""
            CmbCaptureCoordinator.record(db, NotifyEvent.CmbDebit("4601", cents, bankName, at, PackageWhitelist.CMB), rulesJson)
            val pkg = if (channel == PayChannel.ALIPAY) PackageWhitelist.ALIPAY else PackageWhitelist.WECHAT
            val event = PaymentIntent(channel, PaymentKind.PAYMENT, cents, "瑞幸咖啡", "", at + 8000L, pkg)
            LedgerCaptureBridge.persistPaymentInto(db, event, "bank-linked")
            LedgerCaptureBridge.persistPaymentInto(db, event.copy(capturedAt = at + 180_000L), "bank-linked")
            assertEquals(10_000L, db.accountDao().findById(wallet.id)!!.balanceCents)
        }
        assertEquals(2, db.transactionDao().count())
        assertEquals(97_999L, db.accountDao().findById(card.id)!!.balanceCents)
        assertTrue(db.transactionDao().reviews().isEmpty())
    }

    @Test fun twoBareDebits1859msApartThenRepeatedCampusScanOnlyMoveMoneyOnce() = runBlocking {
        val card = db.accountDao().findByAccountKey("CMB_4601")!!
        val campus = db.accountDao().findByAccountKey("NEU_CAMPUS")!!
        val minute = ts(2026, 12, 14, 17, 32)
        db.accountDao().updateBalance(card.id, 100_000L, minute)
        db.accountDao().updateBalance(campus.id, 782L, minute)
        val debit = NotifyEvent.CmbDebit("4601", 5000L, "", minute + 14_317L, PackageWhitelist.CMB)
        suspend fun post(event: NotifyEvent.CmbDebit, identity: String): CmbCaptureCoordinator.Outcome {
            val id = LedgerCaptureBridge.persistInto(db, event)
            return CmbCaptureCoordinator.record(db, event, rulesJson, trace = CmbNotificationGuard.Trace(id, identity))
        }
        val first = post(debit, "private-key-1").transactionId!!
        val second = debit.copy(occurredAt = minute + 16_176L)
        assertFalse(post(second, "private-key-2").inserted)
        val traces = db.rawCaptureEventDao().recentNotifications(minute, minute + 60_000L, 5000L, "CMB_DEBIT")
        assertEquals(2, traces.size)
        assertTrue(traces.all { it.linkedTransactionId == first && "private-key" !in it.rawTextSanitized })
        assertTrue(traces.any { "decision=held" in it.rawTextSanitized })
        val dao = db.transactionDao()
        val review = dao.reviews().single()
        assertEquals(first, review.originTxId)
        val row = scan(minute, "东北大学", "campus-query", 5000L)
        repeat(3) { CmbBillWriter.writeBankRows(db, listOf(row), rulesJson) }
        assertEquals(first, CmbBillWriter.adjacentMatches(db, review).single().id)
        assertTrue(CmbBillWriter.resolveDuplicate(db, review.dedupHash, first, rulesJson))
        assertFalse(post(second, "private-key-2").inserted)
        assertTrue(dao.reviews().isEmpty())
        assertEquals(1, dao.count())
        val tx = dao.findById(first)!!
        assertEquals(TxType.TRANSFER, tx.type)
        assertEquals(campus.id, tx.targetAccountId)
        assertEquals(0L, tx.effectiveAmountCents)
        assertEquals(0L, com.quietledger.app.core.engine.ledger.StatsRules.netExpenseCents(listOf(SingleSourceLedger.toDomain(tx))))
        assertEquals(95_000L, db.accountDao().findById(card.id)!!.balanceCents)
        assertEquals(5782L, db.accountDao().findById(campus.id)!!.balanceCents)
        val home = com.quietledger.app.feature.ledger.home.HomePresenter.present(
            emptyList(), emptyMap(), listOf(SingleSourceLedger.toDomain(tx)),
            com.quietledger.app.core.model.BudgetConfig("2026-12", 100_000L), minute + 60_000L, zone)
        val quota = home.quota as com.quietledger.app.core.engine.budget.BudgetCalculator.Outcome.Ready
        assertEquals(0L, quota.spentTodayCents)
        assertEquals(0L, quota.spentBeforeTodayCents)
    }

    @Test fun sameIdentityReplaysAfterUpgradeAndAmbiguousDebitCanBeConfirmedOnce() = runBlocking {
        val at = ts(2026, 12, 14, 17, 32)
        val card = db.accountDao().findByAccountKey("CMB_4601")!!
        db.accountDao().updateBalance(card.id, 100_000L, at)
        val debit = NotifyEvent.CmbDebit("4601", 5000L, "", at, PackageWhitelist.CMB)
        val identity = CmbNotificationGuard.Trace(identity = "same")
        val id = CmbCaptureCoordinator.record(db, debit, rulesJson, trace = identity).transactionId!!
        CmbBillWriter.writeBankRows(db, listOf(scan(at, "东北大学", "query", 5000L)), rulesJson)
        val next = debit.copy(occurredAt = at + 1859)
        assertEquals(id, CmbCaptureCoordinator.record(db, next, rulesJson, trace = identity).transactionId)
        assertTrue(db.transactionDao().reviews().isEmpty())
        val real = next.copy(merchantRaw = "另一家商户")
        assertFalse(CmbCaptureCoordinator.record(db, real, rulesJson).inserted)
        val review = db.transactionDao().reviews().single()
        assertEquals(id, review.originTxId)
        assertTrue(CmbBillWriter.resolveDuplicate(db, review.dedupHash, null, rulesJson))
        assertFalse(CmbBillWriter.resolveDuplicate(db, review.dedupHash, null, rulesJson))
        assertFalse(CmbCaptureCoordinator.record(db, real, rulesJson).inserted)
        assertEquals(2, db.transactionDao().count())
        assertEquals(90_000L, db.accountDao().findById(card.id)!!.balanceCents)
    }

    @Test fun separateCardAndDirectionAreIndependentAndFiveSecondBoundaryIsInclusive() = runBlocking {
        val card = db.accountDao().findByAccountKey("CMB_4601")!!
        db.accountDao().upsertAccount(card.copy(id = 0, accountKey = "CMB_4602", cardLast4 = "4602"))
        val at = ts(2026, 12, 14, 17, 32)
        val debit = NotifyEvent.CmbDebit("4601", 5000L, "", at, PackageWhitelist.CMB)
        val income = NotifyEvent.CmbCredit("4601", 5000L, "", at, PackageWhitelist.CMB)
        assertTrue(CmbCaptureCoordinator.record(db, debit, rulesJson).inserted)
        assertTrue(CmbCaptureCoordinator.record(db, debit.copy(cardLast4 = "4602"), rulesJson).inserted)
        assertTrue(CmbCaptureCoordinator.recordCredit(db, income, rulesJson).inserted)
        assertFalse(CmbCaptureCoordinator.recordCredit(db, income.copy(occurredAt = at + 5000), rulesJson).inserted)
        assertFalse(CmbCaptureCoordinator.record(db, debit.copy(occurredAt = at + 5000), rulesJson).inserted)
        assertTrue(CmbCaptureCoordinator.record(db, debit.copy(occurredAt = at + 5001), rulesJson).inserted)
        assertEquals(2, db.transactionDao().reviews().size)
        assertEquals(4, db.transactionDao().count())
    }

    @Test fun concurrentSameAmountDebitsCanBeConfirmedAsTwoSeparateCampusTransfers() = runBlocking {
        val at = ts(2026, 12, 14, 17, 32)
        val card = db.accountDao().findByAccountKey("CMB_4601")!!
        val campus = db.accountDao().findByAccountKey("NEU_CAMPUS")!!
        db.accountDao().updateBalance(card.id, 100_000L, at)
        db.accountDao().updateBalance(campus.id, 782L, at)
        val debit = NotifyEvent.CmbDebit("4601", 5000L, "东北大学", at, PackageWhitelist.CMB)
        val jobs = listOf(0L, 1859L).map { delay ->
            async(kotlinx.coroutines.Dispatchers.Default) {
                CmbCaptureCoordinator.record(db, debit.copy(occurredAt = at + delay), rulesJson)
            }
        }
        assertEquals(1, jobs.map { it.await() }.count { it.inserted })
        val rows = listOf(scan(at, "东北大学", "first", 5000L), scan(at, "东北大学", "second", 5000L))
        CmbBillWriter.writeBankRows(db, rows, rulesJson)
        val dao = db.transactionDao()
        assertEquals(1, dao.count())
        assertEquals(95_000L, db.accountDao().findById(card.id)!!.balanceCents)
        assertEquals(5782L, db.accountDao().findById(campus.id)!!.balanceCents)
        assertTrue(CmbBillWriter.resolveDuplicate(db, dao.reviews().single().dedupHash, null, rulesJson))
        CmbBillWriter.writeBankRows(db, rows, rulesJson)
        assertEquals(2, dao.count())
        assertTrue(dao.findBetween(at - 1, at + 3000).all { it.type == TxType.TRANSFER && it.effectiveAmountCents == 0L })
        assertEquals(90_000L, db.accountDao().findById(card.id)!!.balanceCents)
        assertEquals(10782L, db.accountDao().findById(campus.id)!!.balanceCents)
    }

    @Test fun wechatCsvAndBillScanAtSameSecondKeepOneExpenseWithDifferentTitles() = runBlocking {
        val at = ts(2024, 5, 21, 10, 27)
        val wx = db.accountDao().findByAccountKey("WECHAT_BALANCE")!!
        db.accountDao().setEnabled(wx.id, true)
        db.accountDao().updateBalance(wx.id, 10_000L, at)
        val csv = "时间,类型,金额,账户,商户,分类,备注\n2024-05-21 10:27,支出,18.50,微信,纸鸢咖啡,餐饮,测试"
        val importer = com.quietledger.app.core.backup.CsvBillImporter
        assertEquals(1, importer.import(db, csv, true, zone, rulesJson).insertedCount)
        val bill = com.quietledger.app.core.engine.wechat.WeChatBillRow("纸鸢咖啡校园店", PaymentKind.PAYMENT, 1850L, at)
        repeat(2) {
            com.quietledger.app.feature.capture.accessibility.WeChatAccessibilityCoordinator
                .handleBillRows(db, listOf(bill), at + 60000)
        }
        assertEquals(0, importer.import(db, csv, true, zone, rulesJson).insertedCount)
        assertEquals(1, db.transactionDao().count())
        assertEquals(8150L, db.accountDao().findById(wx.id)!!.balanceCents)
    }

    @Test fun legacyDuplicateIsFlaggedWithoutAutoDeletingOrChangingItsBalance() = runBlocking {
        val at = ts(2026, 12, 14, 17, 32, 14)
        val debit = NotifyEvent.CmbDebit("4601", 5000L, "", at, PackageWhitelist.CMB)
        val dao = db.transactionDao()
        val id = CmbCaptureCoordinator.record(db, debit, rulesJson).transactionId!!
        val tx = dao.findById(id)!!
        val other = dao.insert(tx.copy(id = 0, occurredAt = at + 1859, dedupHash = "legacy", reviewStatus = ReviewStatus.PENDING))
        db.accountDao().updateBalance(tx.accountId, 90_000L, at)
        val row = scan(at - 14000, "东北大学", "legacy-scan", 5000L)
        assertEquals(1, CmbBillWriter.writeBankRows(db, listOf(row), rulesJson).conflicts)
        assertEquals(0, CmbBillWriter.writeBankRows(db, listOf(row), rulesJson).conflicts)
        assertEquals("NEAR_TRANSFER", dao.findById(other)!!.syncKind)
        assertEquals(2, dao.count())
        assertEquals(90_000L, db.accountDao().findById(tx.accountId)!!.balanceCents)
    }

    @Test fun adjacentDayScanDoesNotChangeBalanceAndMergeSurvivesRescan() = runBlocking {
        val dao = db.transactionDao()
        val time = ts(2026, 12, 8, 16, 13, 33)
        val id = CmbCaptureCoordinator.record(db, NotifyEvent.CmbDebit(
            "4601", 12436L, "", time, PackageWhitelist.CMB), rulesJson).transactionId!!
        dao.updateClassification(id, "entertainment", ClassifyTier.TIER1_MEMORY, ReviewStatus.USER_CONFIRMED, false)
        dao.updateExcludeFromBudget(id, true)
        val card = db.accountDao().findByAccountKey("CMB_4601")!!
        val row = scan(ts(2026, 12, 9, 16, 13), "万事达卡跨境线上支付", "wrong-day")
        val result = CmbBillWriter.writeBankRows(db, listOf(row), rulesJson)
        assertEquals(1, result.conflicts)
        assertEquals(0, result.inserted)
        assertEquals(1, dao.count())
        assertEquals(id, dao.reviews().single().originTxId)
        assertEquals(0, CmbBillWriter.writeBankRows(db, listOf(row), rulesJson).conflicts)
        assertTrue(CmbBillWriter.resolveDuplicate(db, row.dedupHash, id, rulesJson))
        assertFalse(CmbBillWriter.resolveDuplicate(db, row.dedupHash, null, rulesJson))
        assertTrue(dao.reviews().isEmpty())
        assertEquals(0, CmbBillWriter.writeBankRows(db, listOf(row), rulesJson).inserted)
        val original = dao.findById(id)!!
        assertEquals(time, original.occurredAt)
        assertEquals("entertainment", original.categoryId)
        assertTrue(original.excludeFromBudget)
        assertEquals(card.balanceCents, db.accountDao().findById(card.id)!!.balanceCents)
    }

    @Test fun sameMinuteQueryMergeUpgradesMerchantAndAppliesMemoryOverTimePrior() = runBlocking {
        val dao = db.transactionDao()
        val time = ts(2026, 12, 18, 12, 17, 0)
        val queryMerchant = "东北大学校园超市"
        val norm = com.quietledger.app.core.engine.classify.MerchantNormalizer.normalize(queryMerchant)
        val card = db.accountDao().findByAccountKey("CMB_4601")!!
        db.ledgerExtrasDao().upsertMerchantMemory(
            com.quietledger.app.core.database.entity.MerchantMemoryEntity(
                merchantNormalized = norm,
                categoryId = "daily",
                displayAlias = "校园超市",
                accountId = card.id,
                txType = TxType.EXPENSE.name,
                hitCount = 3,
                lastUsedAt = time - 86_400_000L,
            ),
        )
        // 先到通知：无真实商户名，用户仅点击「确认」，保留时段先验（TIER3_HEURISTIC -> dining）。
        val id = CmbCaptureCoordinator.record(
            db, NotifyEvent.CmbDebit("4601", 1000L, "", time, PackageWhitelist.CMB), rulesJson,
        ).transactionId!!
        dao.updateClassification(id, "dining", ClassifyTier.TIER3_HEURISTIC, ReviewStatus.USER_CONFIRMED, false)
        val balanceAfterDebit = db.accountDao().findById(card.id)!!.balanceCents
        // 后到 银行流水 冲突（同一分钟 12:17）：用户点击「合并到原订单」。
        dao.addReview(
            com.quietledger.app.core.database.entity.SyncReviewEntity(
                dedupHash = "query_1204_10",
                accountId = card.id,
                amountCents = 1000L,
                occurredAt = time,
                merchantRaw = queryMerchant,
                isCredit = false,
                excludeFromBudget = false,
                originTxId = id,
                resolved = false,
            ),
        )
        assertTrue(CmbBillWriter.resolveDuplicate(db, "query_1204_10", id, rulesJson))
        val updated = dao.findById(id)!!
        assertEquals(queryMerchant, updated.merchantRaw)
        assertEquals("校园超市", updated.itemTitle)
        assertEquals("daily", updated.categoryId)
        assertEquals(ClassifyTier.TIER1_MEMORY, updated.classifyTier)
        assertEquals(ReviewStatus.USER_CONFIRMED, updated.reviewStatus)
        assertEquals(time, updated.occurredAt)
        assertEquals(balanceAfterDebit, db.accountDao().findById(card.id)!!.balanceCents)
    }

    @Test fun deletedMergedBillCanBeReviewedAgainWithoutDoubleDebit() = runBlocking {
        val card = db.accountDao().findByAccountKey("CMB_4601")!!
        val at = ts(2026, 12, 18, 12, 17)
        db.accountDao().updateBalance(card.id, 10000L, at)
        val dao = db.transactionDao()
        val id = CmbCaptureCoordinator.record(
            db, NotifyEvent.CmbDebit("4601", 1000L, "", at, PackageWhitelist.CMB), rulesJson,
        ).transactionId!!
        val row = scan(at, "校园超市", "merged", 1000L).copy(dateUncertain = true, needsManualReview = true)
        db.ledgerExtrasDao().upsertMerchantMemory(
            com.quietledger.app.core.database.entity.MerchantMemoryEntity(
                merchantNormalized = com.quietledger.app.core.engine.classify.MerchantNormalizer.normalize(row.merchantRaw),
                categoryId = "daily", accountId = card.id, txType = TxType.EXPENSE.name,
                hitCount = 3, lastUsedAt = at - 86_400_000L,
            ),
        )
        val ignored = row.copy(dedupHash = "ignored")
        suspend fun sync() = CmbBillWriter.writeBankRows(db, listOf(row, ignored), rulesJson)
        assertEquals(2, sync().conflicts)
        assertTrue(CmbBillWriter.resolveDuplicate(db, row.dedupHash, id, rulesJson))
        assertTrue(CmbBillWriter.ignoreBankReview(db, ignored.dedupHash))
        assertEquals(0, sync().conflicts)
        com.quietledger.app.feature.ledger.ledger.TxRemovalLedger.remove(db, id)
        assertEquals(1, sync().conflicts)
        assertEquals(0, sync().conflicts)
        assertEquals("merged", dao.reviews().single().dedupHash)
        assertEquals(0L, dao.reviews().single().originTxId)
        assertEquals(10000L, db.accountDao().findById(card.id)!!.balanceCents)
        assertTrue(CmbBillWriter.resolveDuplicate(db, row.dedupHash, null, rulesJson))
        assertEquals(0, sync().inserted)
        assertTrue(dao.reviews().isEmpty())
        val restored = dao.findByDedupHash(row.dedupHash)!!
        assertEquals("校园超市", restored.merchantRaw)
        assertEquals("daily", restored.categoryId)
        assertEquals(ClassifyTier.TIER1_MEMORY, restored.classifyTier)
        assertEquals(9000L, db.accountDao().findById(card.id)!!.balanceCents)
    }

    @Test fun independentNextDayPurchaseRequiresExplicitChoiceAndDebitsJustOnce() = runBlocking {
        val account = db.accountDao().findByAccountKey("CMB_4601")!!
        db.accountDao().updateBalance(account.id, 100000L, 0L)
        val rows = (8..9).map { scan(ts(2026, 12, it, 16, 42), "超市", "real-$it") }
        val result = CmbBillWriter.writeBankRows(db, rows, rulesJson)
        assertEquals(1, result.inserted)
        assertEquals(1, result.conflicts)
        assertEquals(87564L, db.accountDao().findById(account.id)!!.balanceCents)
        assertEquals("NEW", db.transactionDao().findByDedupHash("real-8")!!.syncKind)
        assertTrue(CmbBillWriter.resolveDuplicate(db, "real-9", null, rulesJson))
        assertFalse(CmbBillWriter.resolveDuplicate(db, "real-9", null, rulesJson))
        assertEquals(2, db.transactionDao().count())
        assertEquals(75128L, db.accountDao().findById(account.id)!!.balanceCents)
    }

    @Test fun merchantMemoryReplacesConfirmedLunchGuessButNotHandPickedCategory() = runBlocking {
        val card = db.accountDao().findByAccountKey("CMB_4601")!!
        val dao = db.transactionDao()
        val merchant = "示例云桥共享洗衣有限公司"
        val norm = "示例云桥共享洗衣"
        db.ledgerExtrasDao().upsertMerchantMemory(com.quietledger.app.core.database.entity.MerchantMemoryEntity(
            merchantNormalized = norm, categoryId = "utilities", displayAlias = "浴室充值", lastUsedAt = ts(2026, 12, 2, 20, 38),
            accountId = card.id, txType = "EXPENSE"))
        for (i in 0..2) {
            val time = ts(2026, 12, 16, 12, 11 + i * 6)
            val id = CmbCaptureCoordinator.record(db, NotifyEvent.CmbDebit(
                "4601", 1000L, "", time + 34000, PackageWhitelist.CMB), rulesJson).transactionId!!
            assertEquals(ClassifyTier.TIER3_HEURISTIC, dao.findById(id)!!.classifyTier)
            if (i == 1) dao.updateReviewStatus(id, ReviewStatus.USER_CONFIRMED)
            if (i == 2) dao.updateClassification(id, "entertainment", ClassifyTier.TIER1_MEMORY, ReviewStatus.USER_CONFIRMED, false)
            val out = CmbBillWriter.writeBankRows(db, listOf(scan(time, merchant, "wash-$i", 1000)), rulesJson)
            assertEquals(1, out.updated)
            val saved = dao.findById(id)!!
            assertEquals("MERCHANT", saved.syncKind)
            assertEquals("浴室充值", saved.itemTitle)
            assertEquals(if (i == 2) "entertainment" else "utilities", saved.categoryId)
            assertEquals(i > 0, saved.monthlySpread)
            if (i == 0) assertTrue(LedgerViewModel(db, zone).setBudgetModeInTx(id, BudgetMode.SPREAD, true))
        }
        assertEquals(3, dao.count())
    }

    @Test
    fun cmbNotificationsNeverChargeAnotherBankWithSameSuffix() = runBlocking {
        val home = com.quietledger.app.feature.ledger.home.HomeViewModel(db, zone)
        val other = home.addManualBankCardInTx("工资卡", "平安银行", "5678").accountId!!
        val time = ts(2026, 12, 12, 18, 0)
        val debit = NotifyEvent.CmbDebit("5678", 600L, "面馆", time, PackageWhitelist.CMB)
        assertFalse(CmbCaptureCoordinator.record(db, debit, rulesJson).inserted)
        val cmb = home.addManualBankCardInTx("日常卡", "招行", "5678").accountId!!
        assertTrue(CmbCaptureCoordinator.record(db, debit, rulesJson).inserted)
        assertEquals(-600L, db.accountDao().findById(cmb)!!.balanceCents)
        assertEquals(0L, db.accountDao().findById(other)!!.balanceCents)
    }

    @Test
    fun cmbQueryRejectsUnmanagedDisabledAmbiguousAndSelfTransferRows() = runBlocking {
        val time = ts(2026, 12, 12, 18, 0)
        val main = db.accountDao().findByAccountKey("CMB_4601")!!
        db.accountDao().updateBalance(main.id, 9000L, time)
        val home = com.quietledger.app.feature.ledger.home.HomeViewModel(db, zone)
        val other = home.addManualBankCardInTx("储蓄", "招商银行", "9999").accountId!!
        val writer = com.quietledger.app.feature.capture.accessibility.CmbBillWriter
        fun row(id: Int, suffix: String?, name: String = "商店$id") =
            com.quietledger.app.core.engine.cmb.CmbBillRow(
                merchantRaw = name, amountCents = 100L + id, isCredit = false,
                cardLast4 = suffix, occurredAt = time + id * 300000L, excludeFromBudget = false,
                needsManualReview = false, dedupHash = "unsafe-card-$id",
            )
        val unknown = writer.writeBankRows(db, listOf(row(1, "1234"), row(2, null),
            row(3, "4601", "转账-本人(4601)")), rulesJson)
        assertEquals(0, unknown.inserted)
        db.accountDao().setEnabled(other, false)
        assertEquals(0, writer.writeBankRows(db, listOf(row(4, "9999")), rulesJson).inserted)
        assertEquals(0, db.transactionDao().count())
        assertEquals(9000L, db.accountDao().findById(main.id)!!.balanceCents)
    }

    @Test
    fun freshSeededDbWithoutDefaultCmbAllowsManualBankCardAndCrossMergeAndQuery() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val freshDb = Room.inMemoryDatabaseBuilder(ctx, AppDatabase::class.java)
            .allowMainThreadQueries()
            .addCallback(AppDatabase.SEED_CALLBACK)
            .build()
        try {
            // 1. 首次安装仅开启微信零钱，不预置任何带尾号的银行卡
            val initialEnabled = freshDb.accountDao().getEnabled().map { it.accountKey }
            assertEquals(listOf("WECHAT_BALANCE"), initialEnabled)
            assertNull(com.quietledger.app.core.database.BankCardLookup.findDefaultCmb(freshDb.accountDao().getEnabled()))

            val baseT = ts(2026, 12, 1, 10, 0, 0)
            // 无银行卡时，缺尾号的招行 银行流水 必须安全跳过，不崩不写脏账
            val skippedWhenEmpty = com.quietledger.app.feature.capture.accessibility.CmbBillWriter.writeBankRows(
                freshDb,
                listOf(
                    com.quietledger.app.core.engine.cmb.CmbBillRow(
                        merchantRaw = "无卡跳过商户",
                        amountCents = 500L,
                        isCredit = false,
                        cardLast4 = null,
                        occurredAt = baseT,
                        excludeFromBudget = false,
                        needsManualReview = false,
                        dedupHash = DedupHash.txHashWithSeq(baseT, 500L, "无卡跳过商户", 0),
                    ),
                ),
                rulesJson,
                baseT + 5_000L,
            )
            assertEquals(0, skippedWhenEmpty.inserted)
            assertEquals(0, skippedWhenEmpty.merged)
            assertTrue(freshDb.transactionDao().findBetween(baseT - 10_000L, baseT + 10_000L).isEmpty())

            // 2. 用户按需启用支付宝并手动添加自己的招商银行卡（非预置 CMB_4601）
            val alipay = freshDb.accountDao().findByAccountKey("ALIPAY_BALANCE")!!
            freshDb.accountDao().setEnabled(alipay.id, true)
            val added = com.quietledger.app.feature.ledger.home.HomeViewModel(freshDb, zone)
                .addManualBankCardInTx(
                    name = "招行主卡",
                    bankName = "招商银行",
                    cardLast4 = "6789",
                    nowMillis = baseT,
                )
            assertTrue(added.success)
            val customCmb = freshDb.accountDao().findById(added.accountId!!)!!
            assertTrue(customCmb.accountKey.startsWith("MANUAL_BANK_6789_"))
            freshDb.accountDao().updateBalance(customCmb.id, 100_000L, baseT)
            freshDb.accountDao().updateBalance(alipay.id, 50_000L, baseT)

            // 3. 招行通知采集（尾号 6789）正确落到自建银行卡
            val tExp = baseT + 60_000L
            CmbCaptureCoordinator.record(
                freshDb,
                NotifyEvent.CmbDebit(
                    cardLast4 = "6789",
                    amountCents = 1_000L,
                    merchantRaw = "瑞幸咖啡",
                    occurredAt = tExp,
                    packageName = PackageWhitelist.CMB,
                    isRepayment = false,
                ),
                rulesJson,
            )
            assertEquals(99_000L, freshDb.accountDao().findById(customCmb.id)!!.balanceCents)

            // 4. 跨源合并方向 A：支付宝先记泛通知，随后招行 6789 通知合并到该自建卡
            val tCrossA = baseT + 180_000L
            SingleSourceLedger.recordIntent(
                freshDb,
                PaymentIntent(PayChannel.ALIPAY, PaymentKind.PAYMENT, 200L, "支付", "", tCrossA, PackageWhitelist.ALIPAY, CaptureSource.ALIPAY_NOTIF),
                rulesJson,
            )!!
            CmbCaptureCoordinator.record(
                freshDb,
                NotifyEvent.CmbDebit(
                    cardLast4 = "6789",
                    amountCents = 200L,
                    merchantRaw = "支付宝",
                    occurredAt = tCrossA + 3_000L,
                    packageName = PackageWhitelist.CMB,
                    isRepayment = false,
                ),
                rulesJson,
            )
            val crossATx = freshDb.transactionDao().findBetween(tCrossA - 5_000L, tCrossA + 10_000L).single()
            assertEquals(customCmb.id, crossATx.accountId)
            assertEquals(50_000L, freshDb.accountDao().findById(alipay.id)!!.balanceCents)
            assertEquals(98_800L, freshDb.accountDao().findById(customCmb.id)!!.balanceCents)

            // 5. 跨源合并方向 B：招行先扣 300 分，支付宝账单「余额充值 +300 分」经 AlipayCmbCrossMerger 合并到同一张自建卡
            val tCrossB = baseT + 360_000L
            CmbCaptureCoordinator.record(
                freshDb,
                NotifyEvent.CmbDebit(
                    cardLast4 = "6789",
                    amountCents = 300L,
                    merchantRaw = "支付宝充值",
                    occurredAt = tCrossB,
                    packageName = PackageWhitelist.CMB,
                    isRepayment = false,
                ),
                rulesJson,
            )
            AlipayBillWriter.write(
                freshDb,
                listOf(
                    AlipayBillPageParser.Row(
                        merchantRaw = "余额充值",
                        amountCents = 300L,
                        isCredit = true,
                        payStatus = "交易成功",
                        categoryHint = "",
                        occurredAt = tCrossB + 4_000L,
                        dedupHash = DedupHash.txHashWithSeq(tCrossB + 4_000L, 300L, "余额充值#IN", 0),
                    ),
                ),
                rulesJson,
                tCrossB + 8_000L,
            )
            val crossBTx = freshDb.transactionDao().findBetween(tCrossB - 5_000L, tCrossB + 15_000L).single()
            assertEquals(TxType.TRANSFER, crossBTx.type)
            assertEquals(customCmb.id, crossBTx.accountId)
            assertEquals(alipay.id, crossBTx.targetAccountId)
            assertEquals(98_500L, freshDb.accountDao().findById(customCmb.id)!!.balanceCents)
            assertEquals(50_300L, freshDb.accountDao().findById(alipay.id)!!.balanceCents)

            // 6. 银行流水 漏识尾号时动态回退到用户唯一启用的招商银行卡
            val tQuery = baseT + 600_000L
            val queryOut = com.quietledger.app.feature.capture.accessibility.CmbBillWriter.writeBankRows(
                freshDb,
                listOf(
                    com.quietledger.app.core.engine.cmb.CmbBillRow(
                        merchantRaw = "美团外卖",
                        amountCents = 1_500L,
                        isCredit = false,
                        cardLast4 = null,
                        occurredAt = tQuery,
                        excludeFromBudget = false,
                        needsManualReview = false,
                        dedupHash = DedupHash.txHashWithSeq(tQuery, 1_500L, "美团外卖", 0),
                    ),
                ),
                rulesJson,
                tQuery + 5_000L,
            )
            assertEquals(1, queryOut.inserted)
            val queryTx = freshDb.transactionDao().findBetween(tQuery - 5_000L, tQuery + 5_000L).single()
            assertEquals(customCmb.id, queryTx.accountId)
        } finally {
            freshDb.close()
        }
    }

    @Test
    fun convertedTransferDeduplicatesAgainstCmbQueryAndAlipayCrossMergerWithoutReverting() = runBlocking {
        val cmb4601 = db.accountDao().findByAccountKey("CMB_4601")!!
        val alipay = db.accountDao().findByAccountKey("ALIPAY_BALANCE")!!
        val homeVm = com.quietledger.app.feature.ledger.home.HomeViewModel(db, zone)
        val card4602Id = homeVm.addManualBankCardInTx("备用卡[4602]", "招商银行", "4602", ts(2026, 12, 1, 0, 1)).accountId!!

        val t0 = ts(2026, 12, 2, 0, 0)
        db.accountDao().updateBalance(cmb4601.id, 50_000L, t0)
        db.accountDao().updateBalance(card4602Id, 10_000L, t0)
        db.accountDao().updateBalance(alipay.id, 20_000L, t0)

        // 1. 招行通知记为 4601 EXPENSE，用户手工改为 TRANSFER(4601 -> 4602)
        val t1 = ts(2026, 12, 2, 14, 10, 22)
        val debitId = CmbCaptureCoordinator.record(
            db,
            NotifyEvent.CmbDebit(
                cardLast4 = "4601",
                amountCents = 6_000L,
                merchantRaw = "支付宝快捷支付",
                occurredAt = t1,
                packageName = PackageWhitelist.CMB,
                isRepayment = false,
            ),
            rulesJson,
        ).transactionId!!
        val vm = LedgerViewModel(db, zone)
        assertTrue(
            vm.convertExpenseToTransferInTx(debitId, card4602Id, t1 + 5_000L)
                is LedgerViewModel.ConvertToTransferResult.Converted,
        )

        // 1a. 招行 银行流水 再次扫到相同分钟的普通 EXPENSE（指定卡尾号 + 漏识别尾号）均必须去重并保持 TRANSFER
        val minute1 = ts(2026, 12, 2, 14, 10, 0)
        val queryWithLast4 = CmbBillRow(
            merchantRaw = "京东支付",
            amountCents = 6_000L,
            isCredit = false,
            cardLast4 = "4601",
            occurredAt = minute1,
            excludeFromBudget = false,
            needsManualReview = false,
            dedupHash = DedupHash.txHashWithSeq(minute1, 6_000L, "京东支付", 0),
        )
        assertEquals(0, CmbBillWriter.writeBankRows(db, listOf(queryWithLast4), rulesJson, minute1 + 40_000L).inserted)

        val queryNoLast4 = queryWithLast4.copy(
            merchantRaw = "快捷消费",
            cardLast4 = null,
            dedupHash = DedupHash.txHashWithSeq(minute1, 6_000L, "快捷消费", 0),
        )
        assertEquals(0, CmbBillWriter.writeBankRows(db, listOf(queryNoLast4), rulesJson, minute1 + 50_000L).inserted)

        // 1b. 对侧 4602 卡片的转入行 & 外部 TRANSFER 文案也均不重复记账
        val queryCredit4602 = CmbBillRow(
            merchantRaw = "银联转入",
            amountCents = 6_000L,
            isCredit = true,
            cardLast4 = "4602",
            occurredAt = minute1,
            excludeFromBudget = false,
            needsManualReview = false,
            dedupHash = DedupHash.txHashWithSeq(minute1, 6_000L, "银联转入#CMB_IN", 0),
        )
        assertEquals(0, CmbBillWriter.writeBankRows(db, listOf(queryCredit4602), rulesJson, minute1 + 55_000L).inserted)

        // 1c. 支付宝账单扫到同分钟同额支出，跨源合并器识别到该 TRANSFER(4601 -> 4602) 并跳过，不动支付宝余额
        val aliDup = AlipayBillPageParser.Row(
            merchantRaw = "网购订单",
            amountCents = 6_000L,
            isCredit = false,
            payStatus = "交易成功",
            categoryHint = "",
            occurredAt = minute1,
            dedupHash = DedupHash.txHashWithSeq(minute1, 6_000L, "网购订单", 0),
        )
        assertEquals(0, AlipayBillWriter.write(db, listOf(aliDup), rulesJson, minute1 + 60_000L).inserted)

        val stored1 = db.transactionDao().findById(debitId)!!
        assertEquals(TxType.TRANSFER, stored1.type)
        assertEquals(cmb4601.id, stored1.accountId)
        assertEquals(card4602Id, stored1.targetAccountId)
        assertEquals(ReviewStatus.USER_CONFIRMED, stored1.reviewStatus)
        assertEquals(1, db.transactionDao().findBetween(t1 - 60_000L, t1 + 90_000L).size)
        assertEquals(44_000L, db.accountDao().findById(cmb4601.id)!!.balanceCents)
        assertEquals(16_000L, db.accountDao().findById(card4602Id)!!.balanceCents)
        assertEquals(20_000L, db.accountDao().findById(alipay.id)!!.balanceCents)

        // 2. 用户若手工将 TRANSFER(4601 -> 4602) 改回 EXPENSE(USER_CONFIRMED)，招行 银行流水 重扫转账文案不再新建也不强行改回 TRANSFER
        val t2 = ts(2026, 12, 2, 16, 20, 0)
        val trId = db.transactionDao().insert(
            TransactionEntity(
                type = TxType.TRANSFER,
                amountCents = 3_000L,
                effectiveAmountCents = 0L,
                accountId = cmb4601.id,
                targetAccountId = card4602Id,
                merchantRaw = "转账-备用卡 4602",
                merchantNormalized = "转账 备用卡 4602",
                itemTitle = "转账-备用卡 4602",
                categoryId = "social_transfer",
                classifyTier = ClassifyTier.TIER1_MEMORY,
                reviewStatus = ReviewStatus.AUTO_CONFIRMED,
                dedupHash = DedupHash.txHash(t2 + 12_000L, 3_000L, "转账-备用卡 4602"),
                occurredAt = t2 + 12_000L,
                createdAt = t2 + 12_000L,
                balanceApplied = false,
            ),
        )
        assertTrue(vm.convertTransferToExpenseInTx(trId, t2 + 20_000L))
        val queryTransferRescan = CmbBillRow(
            merchantRaw = "转账 尾号4602",
            amountCents = 3_000L,
            isCredit = false,
            cardLast4 = "4601",
            occurredAt = t2,
            excludeFromBudget = true,
            needsManualReview = false,
            dedupHash = DedupHash.txHashWithSeq(t2, 3_000L, "转账 尾号4602", 0),
        )
        assertEquals(0, CmbBillWriter.writeBankRows(db, listOf(queryTransferRescan), rulesJson, t2 + 40_000L).inserted)
        val stored2 = db.transactionDao().findById(trId)!!
        assertEquals(TxType.EXPENSE, stored2.type)
        assertEquals(ReviewStatus.USER_CONFIRMED, stored2.reviewStatus)
        assertEquals(1, db.transactionDao().findBetween(t2 - 60_000L, t2 + 90_000L).size)
    }

    @Test fun bankQueryThreeRoundsKeepTwoEqualPaymentsAndOneTransfer() = runBlocking {
        val main = db.accountDao().findByAccountKey("CMB_4601")!!.id
        val other = com.quietledger.app.feature.ledger.home.HomeViewModel(db, zone)
            .addManualBankCardInTx("备用卡", "招商银行", "4602").accountId!!
        db.accountDao().updateBalance(main, 100000L, 0L)
        db.accountDao().updateBalance(other, 0L, 0L)
        val base = ts(2026, 12, 20, 12, 4, 3)
        val first = scan(base, "小卖部", "cmbq:first", 16).copy(fromQuery = true)
        val second = first.copy(occurredAt = base + 15_000, dedupHash = "cmbq:second")
        val out = scan(base + 600_000, "转账-自己(4602)", "cmbq:out", 35000).copy(fromQuery = true)
        val arrival = out.copy(merchantRaw = "转账-自己(4601)", isCredit = true, cardLast4 = "4602", dedupHash = "cmbq:in")
        val page = listOf(arrival, out, second, first)
        repeat(3) {
            val result = CmbBillWriter.writeBankRows(db, page, rulesJson)
            assertEquals(if (it == 0) 3 else 0, result.inserted)
            assertEquals(0, result.failed)
            assertEquals(3, db.transactionDao().count())
            assertEquals(64968L, db.accountDao().findById(main)!!.balanceCents)
            assertEquals(35000L, db.accountDao().findById(other)!!.balanceCents)
        }
    }

    @Test fun pendingRefundFromNotificationDoesNotReceiveSecondPostingOnQuery() = runBlocking {
        val card = db.accountDao().findByAccountKey("CMB_4601")!!.id
        val at = ts(2026, 12, 26, 0, 26)
        db.accountDao().updateBalance(card, 80_000, at)
        AccountRefundLedger.holdRefund(db, card, 2635, at + 1811, "境外线上消费退款", "notice")
        val refund = scan(at, "境外线上消费退款", "cmbq:refund", 2635).copy(isCredit = true, fromQuery = true)
        repeat(3) { assertEquals(0, CmbBillWriter.writeBankRows(db, listOf(refund), rulesJson).inserted) }
        assertEquals(0, db.transactionDao().count())
        assertEquals(1, db.transactionDao().reviews().size)
        assertEquals(80000L, db.accountDao().findById(card)!!.balanceCents)
    }

    private fun foreignDetail() = scan(ts(2026, 12, 24, 17, 42),
        "万事达卡跨境线上支付，DEMOCO*CATALOG\\SANDBOX", "cmbq:detail", 24682)
        .copy(bankTime = ts(2026, 12, 26, 0, 32, 7), fromQuery = true)

    private fun oldBankRow(card: Long) = SyncReviewEntity("old-bank", card, 24682,
        ts(2026, 12, 26, 0, 32), "万事达卡跨境线上支付，DEMOCO*C…", false, false, 0L)

    private suspend fun remember(card: Long, merchant: String) {
        db.ledgerExtrasDao().upsertMerchantMemory(MerchantMemoryEntity(
            merchantNormalized = MerchantNormalizer.normalize(merchant), rawSample = merchant,
            categoryId = "daily", accountId = card, txType = "EXPENSE",
            displayAlias = "订阅服务", lastUsedAt = ts(2026, 12, 20, 12, 0)))
    }

    @Test fun delayedNoticeWithUniqueLegacyBankEvidenceIsEnrichedOnceWithoutReposting() = runBlocking {
        val dao = db.transactionDao()
        val card = db.accountDao().findByAccountKey("CMB_4601")!!.id
        val notice = NotifyEvent.CmbDebit("4601", 24682, "", ts(2026, 12, 26, 8, 9, 15), PackageWhitelist.CMB)
        db.accountDao().updateBalance(card, 100000, 0L)
        dao.addReview(oldBankRow(card))
        val id = CmbCaptureCoordinator.record(db, notice, rulesJson).transactionId!!
        val original = dao.findById(id)!!
        val row = foreignDetail()
        suspend fun sync(input: CmbBillRow) = CmbBillWriter.writeBankRows(db, listOf(input), rulesJson)
        val first = sync(row)
        assertEquals(0, first.inserted)
        assertEquals(1, first.updated)
        val enriched = dao.findById(id)!!
        assertEquals(row.merchantRaw, enriched.merchantRaw)
        assertEquals(row.occurredAt, enriched.occurredAt)
        assertEquals(original.dedupHash, enriched.dedupHash)
        assertEquals(original.createdAt, enriched.createdAt)
        assertEquals(original.effectiveAmountCents, enriched.effectiveAmountCents)
        assertEquals(id, dao.review("old-bank")!!.originTxId)
        assertTrue(dao.reviews().isEmpty())
        assertEquals(id, CmbCaptureCoordinator.record(db, notice, rulesJson).transactionId)
        repeat(2) {
            assertEquals(0, sync(row).updated)
            assertEquals(0, sync(row.copy(occurredAt = row.bankTime)).inserted)
            assertEquals(enriched, dao.findById(id))
        }
        assertEquals(1, dao.count())
        assertEquals(75318L, db.accountDao().findById(card)!!.balanceCents)
    }

    @Test fun sameQueryIdentityGainsSecondsAndLaterMemoryButPreservesUserEdits() = runBlocking {
        val dao = db.transactionDao()
        val card = db.accountDao().findByAccountKey("CMB_4601")!!.id
        val at = ts(2026, 12, 18, 12, 17)
        val row = scan(at, "银行卡消费", "cmbq:known", 1000L).copy(fromQuery = true, needsManualReview = true)
        suspend fun sync(input: CmbBillRow) = CmbBillWriter.writeBankRows(db, listOf(input), rulesJson)
        assertEquals(1, sync(row).inserted)
        val id = dao.findByDedupHash(row.dedupHash)!!.id
        val balance = db.accountDao().findById(card)!!.balanceCents
        val full = row.copy(merchantRaw = "东北大学校园超市", occurredAt = at + 17000, bankTime = at + 17000,
            needsManualReview = false)
        assertEquals(1, sync(full).updated)
        assertEquals(full.occurredAt, dao.findById(id)!!.occurredAt)
        assertEquals(full.merchantRaw, dao.findById(id)!!.merchantRaw)
        remember(card, full.merchantRaw)
        sync(full)
        val remembered = dao.findById(id)!!
        assertEquals("订阅服务", remembered.itemTitle)
        assertEquals("daily", remembered.categoryId)
        assertEquals(ClassifyTier.TIER1_MEMORY, remembered.classifyTier)
        sync(row)
        assertEquals(remembered, dao.findById(id))
        dao.updateAliasAndCategory(id, "我改的名字", "utilities", ClassifyTier.TIER1_MEMORY, ReviewStatus.USER_CONFIRMED)
        dao.updateOccurredAt(id, at + 32000)
        dao.setBudget(id, true, false, true)
        val manual = dao.findById(id)!!
        repeat(2) {
            assertEquals(0, sync(full).updated)
            assertEquals(manual, dao.findById(id))
        }
        assertEquals(1, dao.count())
        assertEquals(balance, db.accountDao().findById(card)!!.balanceCents)
    }

    @Test fun resolvedQueryLinkReusesOriginalButUnacceptedReviewDoesNotChangeIt() = runBlocking {
        val dao = db.transactionDao()
        val card = db.accountDao().findByAccountKey("CMB_4601")!!.id
        val row = foreignDetail()
        val notice = NotifyEvent.CmbDebit("4601", 24682, "", ts(2026, 12, 26, 8, 9, 15), PackageWhitelist.CMB)
        val id = CmbCaptureCoordinator.record(db, notice, rulesJson).transactionId!!
        val original = dao.findById(id)!!
        val balance = db.accountDao().findById(card)!!.balanceCents
        remember(card, row.merchantRaw)
        dao.addReview(oldBankRow(card).copy(dedupHash = row.dedupHash, originTxId = id))
        suspend fun sync() = CmbBillWriter.writeBankRows(db, listOf(row), rulesJson)
        assertEquals(0, sync().inserted)
        assertEquals(original, dao.findById(id))
        dao.resolveReview(row.dedupHash, id)
        assertEquals(1, sync().updated)
        val enriched = dao.findById(id)!!
        assertEquals("订阅服务", enriched.itemTitle)
        assertEquals("daily", enriched.categoryId)
        assertEquals(row.occurredAt, enriched.occurredAt)
        assertEquals(0, sync().updated)
        assertEquals(enriched, dao.findById(id))
        assertEquals(balance, db.accountDao().findById(card)!!.balanceCents)
    }

    @Test fun ambiguousLegacyBankEvidenceCannotPickADelayedDebitByAmount() = runBlocking {
        val dao = db.transactionDao()
        val card = db.accountDao().findByAccountKey("CMB_4601")!!.id
        val row = foreignDetail()
        val at = ts(2026, 12, 26, 8, 9, 15)
        val notice = NotifyEvent.CmbDebit("4601", 24682, "", at, PackageWhitelist.CMB)
        val id = CmbCaptureCoordinator.record(db, notice, rulesJson).transactionId!!
        val original = dao.findById(id)!!
        dao.addReview(oldBankRow(card))
        val other = row.copy(bankTime = row.bankTime + 3600000, occurredAt = row.occurredAt + 3600000,
            dedupHash = "cmbq:another")
        CmbBillWriter.writeBankRows(db, listOf(row, other), rulesJson)
        assertEquals(original, dao.findById(id))
        assertFalse(dao.review("old-bank")!!.resolved)
        val id2 = CmbCaptureCoordinator.record(db, notice.copy(occurredAt = at + 600000), rulesJson).transactionId!!
        val second = dao.findById(id2)!!
        val balance = db.accountDao().findById(card)!!.balanceCents
        assertEquals(0, CmbBillWriter.writeBankRows(db, listOf(row), rulesJson).inserted)
        assertEquals(original, dao.findById(id))
        assertEquals(second, dao.findById(id2))
        assertFalse(dao.review("old-bank")!!.resolved)
        assertEquals(balance, db.accountDao().findById(card)!!.balanceCents)
    }

    @Test fun uniqueNearbyNotificationUsesBankSecondsWithoutChangingItsIdentity() = runBlocking {
        val card = db.accountDao().findByAccountKey("CMB_4601")!!.id
        val at = ts(2026, 12, 18, 12, 17, 39)
        val id = CmbCaptureCoordinator.record(db, NotifyEvent.CmbDebit(
            "4601", 1888, "", at, PackageWhitelist.CMB), rulesJson).transactionId!!
        val original = db.transactionDao().findById(id)!!
        val balance = db.accountDao().findById(card)!!.balanceCents
        val row = scan(at - 11000, "校内商户", "cmbq:near", 1888).copy(fromQuery = true)
        repeat(3) {
            assertEquals(0, CmbBillWriter.writeBankRows(db, listOf(row), rulesJson).inserted)
            val after = db.transactionDao().findById(id)!!
            assertEquals(original.dedupHash, after.dedupHash)
            assertEquals(row.occurredAt, after.occurredAt)
            assertEquals(row.merchantRaw, after.merchantRaw)
            assertEquals(balance, db.accountDao().findById(card)!!.balanceCents)
        }
    }

    @Test fun originalNotificationAndBankIdentityBothSurviveLateAuthorizationAndReplay() = runBlocking {
        val card = db.accountDao().findByAccountKey("CMB_4601")!!.id
        val dao = db.transactionDao()
        val detail = foreignDetail()
        val posted = detail.copy(occurredAt = detail.bankTime)
        val notice = NotifyEvent.CmbDebit("4601", detail.amountCents, "", detail.bankTime + 15000, PackageWhitelist.CMB)
        val id = CmbCaptureCoordinator.record(db, notice, rulesJson).transactionId!!
        val balance = db.accountDao().findById(card)!!.balanceCents
        suspend fun sync(row: CmbBillRow) = CmbBillWriter.writeBankRows(db, listOf(row), rulesJson)
        assertEquals(1, sync(posted).updated)
        assertEquals(posted.bankTime, dao.findById(id)!!.occurredAt)
        val concurrent = listOf(async { sync(detail) }, async { sync(detail) }).map { it.await() }
        assertEquals(1, concurrent.sumOf { it.updated })
        assertEquals(0, concurrent.sumOf { it.inserted + it.conflicts + it.failed })
        val enriched = dao.findById(id)!!
        assertEquals(detail.occurredAt, enriched.occurredAt)
        assertEquals(id, CmbCaptureCoordinator.record(db, notice, rulesJson).transactionId)
        assertEquals(0, sync(posted).inserted)
        assertEquals(enriched, dao.findById(id))
        assertTrue(dao.reviews().isEmpty())
        assertEquals(1, dao.count())
        assertEquals(balance, db.accountDao().findById(card)!!.balanceCents)
    }

    @Test fun manualAliasCategoryBudgetAndTimeSurviveFirstBankEnrichment() = runBlocking {
        val card = db.accountDao().findByAccountKey("CMB_4601")!!.id
        val dao = db.transactionDao()
        val at = ts(2026, 12, 18, 12, 17, 12)
        val row = scan(at, "校园小卖部", "cmbq:edited", 1000L).copy(fromQuery = true)
        val id = CmbCaptureCoordinator.record(db,
            NotifyEvent.CmbDebit("4601", 1000, "", at + 23000, PackageWhitelist.CMB), rulesJson).transactionId!!
        remember(card, row.merchantRaw)
        val viewModel = LedgerViewModel(db, zone)
        viewModel.updateTxWithFutureInTx(id, "utilities", "我手写的标题", applyToFuture = false)
        viewModel.setBudgetModeInTx(id, BudgetMode.SPREAD, false)
        dao.updateOccurredAt(id, at + 5000)
        val manual = dao.findById(id)!!
        repeat(2) {
            assertEquals(0, CmbBillWriter.writeBankRows(db, listOf(row), rulesJson).inserted)
            val saved = dao.findById(id)!!
            assertEquals("我手写的标题", saved.itemTitle)
            assertEquals("utilities", saved.categoryId)
            assertEquals(manual.occurredAt, saved.occurredAt)
            assertEquals(manual.reviewStatus, saved.reviewStatus)
            assertTrue(saved.budgetLocked && saved.monthlySpread)
            assertEquals(row.merchantRaw, saved.merchantRaw)
            assertEquals(manual.syncKind, saved.syncKind)
        }
    }

    @Test fun sameMinuteTwoDebitsNeverReceiveOneAnothersBankInfo() = runBlocking {
        val dao = db.transactionDao()
        val at = ts(2026, 12, 18, 12, 17, 10)
        val originals = listOf(at, at + 20000).map { time ->
            val id = CmbCaptureCoordinator.record(db, NotifyEvent.CmbDebit(
                "4601", 1000L, "", time, PackageWhitelist.CMB), rulesJson).transactionId!!
            dao.findById(id)!!
        }
        val page = listOf(scan(at - 3000, "第一家", "cmbq:a", 1000).copy(fromQuery = true),
            scan(at + 15000, "第二家", "cmbq:b", 1000).copy(fromQuery = true))
        repeat(2) {
            val result = CmbBillWriter.writeBankRows(db, page, rulesJson)
            assertEquals(0, result.inserted + result.updated + result.failed)
            assertEquals(originals, originals.map { dao.findById(it.id) })
            assertEquals(2, dao.count())
        }
    }

    @Test fun ignoredLegacyRowStillRequiresMatchingBankEvidence() = runBlocking {
        val dao = db.transactionDao()
        val card = db.accountDao().findByAccountKey("CMB_4601")!!.id
        val id = CmbCaptureCoordinator.record(db, NotifyEvent.CmbDebit(
            "4601", 24682, "", ts(2026, 12, 26, 8, 9, 15), PackageWhitelist.CMB), rulesJson).transactionId!!
        val before = dao.findById(id)
        val old = oldBankRow(card)
        dao.addReview(old)
        val row = foreignDetail()
        suspend fun sync(input: CmbBillRow) = CmbBillWriter.writeBankRows(db, listOf(input), rulesJson)
        assertEquals(0, sync(row.copy(merchantRaw = "另一家商户")).updated)
        assertFalse(dao.review(old.dedupHash)!!.resolved)
        assertTrue(CmbBillWriter.ignoreBankReview(db, old.dedupHash))
        assertEquals(0, sync(row.copy(merchantRaw = "另一家商户")).updated)
        assertEquals(0, sync(row.copy(merchantRaw = old.merchantRaw)).updated)
        assertEquals(0, sync(row.copy(dateUncertain = true)).updated)
        assertEquals(before, dao.findById(id))
        assertEquals(1, sync(row).updated)
        assertEquals(row.merchantRaw, dao.findById(id)!!.itemTitle)
        assertEquals(1, dao.count())
        assertEquals(old.copy(resolved = true), dao.review(old.dedupHash))
        // 忽略项永远不能独立生成账单，即使通知原单已被删除。
        com.quietledger.app.feature.ledger.ledger.TxRemovalLedger.remove(db, id)
        val replay = sync(row)
        assertEquals(0, replay.inserted + replay.conflicts + replay.failed)
        assertEquals(0, dao.count())
        assertTrue(dao.reviews().isEmpty())
    }

    @Test fun confirmedExcludedDebitSurvivesIgnoredLegacyScanAndReceivesVerifiedBankDetailsOnce() = runBlocking {
        val card = db.accountDao().findByAccountKey("CMB_4601")!!.id
        val dao = db.transactionDao()
        val row = foreignDetail()
        val old = oldBankRow(card)
        db.ledgerExtrasDao().upsertMerchantMemory(MerchantMemoryEntity(
            merchantNormalized = MerchantNormalizer.normalize(old.merchantRaw), rawSample = old.merchantRaw,
            categoryId = "entertainment", accountId = card, txType = "EXPENSE", lastUsedAt = old.occurredAt - 86400000))
        db.accountDao().updateBalance(card, 100000, 0L)
        val notice = NotifyEvent.CmbDebit("4601", 24682, "", ts(2026, 12, 26, 8, 9, 15) + 219, PackageWhitelist.CMB)
        val id = CmbCaptureCoordinator.record(db, notice, rulesJson).transactionId!!
        // 正式版实际顺序：确认无商户的通知，锁定非本月预算，再忽略旧识别，最后主动同步。
        com.quietledger.app.feature.inbox.InboxViewModel(db, zone).confirmInTx(id)
        assertTrue(LedgerViewModel(db, zone).setBudgetModeInTx(id, BudgetMode.EXCLUDED, false))
        val before = dao.findById(id)!!
        assertEquals(ReviewStatus.USER_CONFIRMED, before.reviewStatus)
        assertEquals(ClassifyTier.UNCLASSIFIED, before.classifyTier)
        assertTrue(before.excludeFromBudget && before.budgetLocked)
        dao.addReview(old)
        assertTrue(CmbBillWriter.ignoreBankReview(db, old.dedupHash))
        val ignored = dao.review(old.dedupHash)!!
        suspend fun sync() = CmbBillWriter.writeBankRows(db, listOf(row), rulesJson)
        val results = listOf(async { sync() }, async { sync() }).map { it.await() }
        assertEquals(1, results.sumOf { it.updated })
        assertEquals(0, results.sumOf { it.inserted + it.conflicts + it.failed })
        val after = dao.findById(id)!!
        assertEquals(row.merchantRaw, after.itemTitle)
        assertEquals(row.merchantRaw, after.merchantRaw)
        assertEquals(row.occurredAt, after.occurredAt)
        assertEquals("entertainment", after.categoryId)
        assertEquals(ClassifyTier.TIER1_MEMORY, after.classifyTier)
        assertEquals(before.reviewStatus, after.reviewStatus)
        assertTrue(after.excludeFromBudget && after.budgetLocked && !after.monthlySpread)
        assertEquals(before.createdAt, after.createdAt)
        assertEquals(before.dedupHash, after.dedupHash)
        assertEquals(before.accountId, after.accountId)
        assertEquals(before.effectiveAmountCents, after.effectiveAmountCents)
        assertEquals(before.balanceApplied, after.balanceApplied)
        assertEquals(id, CmbCaptureCoordinator.record(db, notice, rulesJson).transactionId)
        assertEquals(0, sync().updated)
        assertEquals(after, dao.findById(id))
        assertEquals(ignored, dao.review(old.dedupHash))
        assertTrue(dao.reviews().isEmpty())
        assertEquals(1, dao.count())
        assertEquals(75318L, db.accountDao().findById(card)!!.balanceCents)
    }

    @Test fun ignoredLegacyEvidenceCannotOverrideManualEditsOrSelectBetweenEqualDebits() = runBlocking {
        val card = db.accountDao().findByAccountKey("CMB_4601")!!.id
        val dao = db.transactionDao()
        val row = foreignDetail()
        val old = oldBankRow(card)
        val notice = NotifyEvent.CmbDebit("4601", 24682, "", ts(2026, 12, 26, 8, 9, 15), PackageWhitelist.CMB)
        val id = CmbCaptureCoordinator.record(db, notice, rulesJson).transactionId!!
        dao.addReview(old)
        assertTrue(CmbBillWriter.ignoreBankReview(db, old.dedupHash))
        remember(card, row.merchantRaw)
        val ledger = LedgerViewModel(db, zone)
        ledger.updateTxWithFutureInTx(id, "utilities", "我的名称", applyToFuture = false)
        assertTrue(ledger.setBudgetModeInTx(id, BudgetMode.EXCLUDED, false))
        val manual = dao.findById(id)!!
        suspend fun sync() = CmbBillWriter.writeBankRows(db, listOf(row), rulesJson)
        assertEquals(0, sync().updated)
        assertEquals(manual, dao.findById(id))
        val second = CmbCaptureCoordinator.record(db, notice.copy(occurredAt = notice.occurredAt + 600000), rulesJson)
        val other = dao.findById(second.transactionId!!)!!
        val balance = db.accountDao().findById(card)!!.balanceCents
        val result = sync()
        assertEquals(0, result.updated + result.inserted + result.conflicts + result.failed)
        assertEquals(manual, dao.findById(id))
        assertEquals(other, dao.findById(other.id))
        assertEquals(2, dao.count())
        assertEquals(balance, db.accountDao().findById(card)!!.balanceCents)
        assertTrue(dao.reviews().isEmpty())
    }

    @Test fun justConfirmingNoticeStillAcceptsBankTimeAndRememberedMerchant() = runBlocking {
        val card = db.accountDao().findByAccountKey("CMB_4601")!!.id
        val dao = db.transactionDao()
        val row = scan(ts(2026, 12, 18, 12, 17, 9), "校内水务中心", "cmbq:confirmed", 1000).copy(fromQuery = true)
        val id = CmbCaptureCoordinator.record(db, NotifyEvent.CmbDebit(
            "4601", 1000L, "", row.occurredAt + 24000, PackageWhitelist.CMB), rulesJson).transactionId!!
        dao.updateReviewStatus(id, ReviewStatus.USER_CONFIRMED)
        remember(card, row.merchantRaw)
        assertEquals(1, CmbBillWriter.writeBankRows(db, listOf(row), rulesJson).updated)
        val saved = dao.findById(id)!!
        assertEquals(row.occurredAt, saved.occurredAt)
        assertEquals("订阅服务", saved.itemTitle)
        assertEquals("daily", saved.categoryId)
        assertEquals(ReviewStatus.USER_CONFIRMED, saved.reviewStatus)
    }

    @Test fun matchingNoticeAlreadyCompleteStillLinksLaterAuthorization() = runBlocking {
        val card = db.accountDao().findByAccountKey("CMB_4601")!!.id
        val dao = db.transactionDao()
        val row = foreignDetail()
        val id = CmbCaptureCoordinator.record(db, NotifyEvent.CmbDebit(
            "4601", 24682, row.merchantRaw, row.bankTime, PackageWhitelist.CMB), rulesJson).transactionId!!
        val balance = db.accountDao().findById(card)!!.balanceCents
        suspend fun sync(input: CmbBillRow) = CmbBillWriter.writeBankRows(db, listOf(input), rulesJson)
        assertEquals(0, sync(row.copy(occurredAt = row.bankTime)).updated)
        assertEquals(1, sync(row).updated)
        assertEquals(row.occurredAt, dao.findById(id)!!.occurredAt)
        assertEquals(0, sync(row.copy(occurredAt = row.bankTime)).inserted)
        assertEquals(row.occurredAt, dao.findById(id)!!.occurredAt)
        assertTrue(dao.reviews().isEmpty())
        assertEquals(1, dao.count())
        assertEquals(balance, db.accountDao().findById(card)!!.balanceCents)
    }

    @Test fun verifiedLegacyLabelRecoversItsScopedMemoryButDoesNotBecomeAPrefixRule() = runBlocking {
        val card = db.accountDao().findByAccountKey("CMB_4601")!!.id
        val dao = db.transactionDao()
        val old = oldBankRow(card)
        val row = foreignDetail()
        val memory = MerchantMemoryEntity(
            merchantNormalized = MerchantNormalizer.normalize(old.merchantRaw), rawSample = old.merchantRaw,
            categoryId = "entertainment", accountId = card, txType = "EXPENSE", lastUsedAt = old.occurredAt - 86400000)
        db.ledgerExtrasDao().upsertMerchantMemory(memory)
        dao.addReview(old)
        val id = CmbCaptureCoordinator.record(db, NotifyEvent.CmbDebit(
            "4601", 24682, "", ts(2026, 12, 26, 8, 9, 15), PackageWhitelist.CMB), rulesJson).transactionId!!
        val balance = db.accountDao().findById(card)!!.balanceCents
        suspend fun sync(input: CmbBillRow) = CmbBillWriter.writeBankRows(db, listOf(input), rulesJson)
        repeat(2) {
            assertEquals(if (it == 0) 1 else 0, sync(row).updated)
            val saved = dao.findById(id)!!
            assertEquals("entertainment", saved.categoryId)
            assertEquals(row.merchantRaw, saved.itemTitle)
            assertEquals(ClassifyTier.TIER1_MEMORY, saved.classifyTier)
            assertEquals(row.occurredAt, saved.occurredAt)
            assertEquals(balance, db.accountDao().findById(card)!!.balanceCents)
        }
        assertNull(db.ledgerExtrasDao().findMerchantMemoryForScope(
            MerchantNormalizer.normalize(row.merchantRaw), card, "EXPENSE"))
        // 同一缩写还可能表示另一商户。没有属于这笔的旧行，不能靠前缀套用。
        val otherAt = ts(2026, 12, 26, 15, 30)
        val other = CmbCaptureCoordinator.record(db, NotifyEvent.CmbDebit(
            "4601", 12000, "", otherAt, PackageWhitelist.CMB), rulesJson).transactionId!!
        sync(scan(otherAt, "万事达卡跨境线上支付，DEMOCO*CLOUD", "cmbq:other", 12000).copy(fromQuery = true))
        assertFalse(dao.findById(other)!!.categoryId == "entertainment")
        // 完整名称后来有了记忆，优先用完整名称对应的分类和别名。
        remember(card, row.merchantRaw)
        assertEquals(1, sync(row).updated)
        assertEquals("daily", dao.findById(id)!!.categoryId)
        assertEquals("订阅服务", dao.findById(id)!!.itemTitle)
    }

    @Test fun delayedOverseasNotificationOnlySuggestsMergeAndPreservesBalances() = runBlocking {
        val card = db.accountDao().findByAccountKey("CMB_4601")!!.id
        val at = ts(2026, 12, 26, 8, 9, 15)
        db.accountDao().updateBalance(card, 100_000, at)
        val notice = NotifyEvent.CmbDebit("4601", 24682, "", at, PackageWhitelist.CMB)
        val original = CmbCaptureCoordinator.record(db, notice, rulesJson).transactionId!!
        val row = scan(ts(2026, 12, 24, 17, 42), "境外商户", "cmbq:foreign", 24682)
            .copy(bankTime = ts(2026, 12, 26, 0, 32), fromQuery = true)
        repeat(3) { assertEquals(0, CmbBillWriter.writeBankRows(db, listOf(row), rulesJson).inserted) }
        val review = db.transactionDao().reviews().single()
        assertEquals(original, review.originTxId)
        assertEquals(original, CmbBillWriter.adjacentMatches(db, review).single().id)
        assertEquals(1, db.transactionDao().count())
        assertEquals(75318L, db.accountDao().findById(card)!!.balanceCents)
    }

    @Test fun ignoredLegacyReviewIsNotRepostedUnderNewIdentity() = runBlocking {
        val card = db.accountDao().findByAccountKey("CMB_4601")!!.id
        val at = ts(2026, 12, 24, 17, 5)
        val dao = db.transactionDao()
        dao.addReview(com.quietledger.app.core.database.entity.SyncReviewEntity(
            "legacy", card, 1590, at, "商户…", false, false, 0, resolved = true))
        val row = scan(at + 21_000, "商户名称", "cmbq:new", 1590).copy(fromQuery = true)
        assertEquals(0, CmbBillWriter.writeBankRows(db, listOf(row), rulesJson).inserted)
        assertEquals(0, dao.count())
        assertEquals(1, CmbBillWriter.writeBankRows(db, listOf(row.copy(
            occurredAt = at + 600_000, bankTime = at + 600_000, dedupHash = "cmbq:later")), rulesJson).inserted)
    }

    @Test fun shortenedBankNoticesNeverReplaceKnownMerchantAndCanRecoverLostMemory() = runBlocking {
        val at = ts(2026, 12, 18, 12, 17)
        val card = db.accountDao().findByAccountKey("CMB_4601")!!.id
        db.accountDao().updateBalance(card, 10000L, at)
        val dao = db.transactionDao()
        val company = "深圳测试设备科技有限公司"
        val alias = "浴室充值"
        val norm = com.quietledger.app.core.engine.classify.MerchantNormalizer.normalize(company)
        db.ledgerExtrasDao().upsertMerchantMemory(com.quietledger.app.core.database.entity.MerchantMemoryEntity(
            merchantNormalized = norm, categoryId = "utilities", accountId = card, txType = "EXPENSE",
            displayAlias = alias, rawSample = company, lastUsedAt = at - 1))
        val id = CmbCaptureCoordinator.record(db,
            NotifyEvent.CmbDebit("4601", 1000L, company, at, PackageWhitelist.CMB), rulesJson).transactionId!!
        val before = dao.findById(id)!!
        val row = scan(at, "深圳测试设备科…", "cmbq:short", 1000).copy(fromQuery = true)
        assertEquals(0, CmbBillWriter.writeBankRows(db, listOf(row), rulesJson).updated)
        assertEquals(before, dao.findById(id))

        // 旧通知里含有渠道前缀和截断标点，还可用同步前的标题校验原记忆。
        dao.updateMerchantAndEnrichment(id, "消费-深圳测试设备科…", "消费 深圳测试设备科",
            "消费-深圳测试设备科…", null, EnrichmentState.ENRICHED)
        dao.updateClassification(id, "daily", ClassifyTier.TIER2_RULE, ReviewStatus.AUTO_CONFIRMED, false)
        dao.markSync(id, "MERCHANT", alias)
        repeat(3) {
            assertEquals(0, CmbBillWriter.writeBankRows(db, listOf(row), rulesJson).inserted)
            val repaired = dao.findById(id)!!
            assertEquals(company, repaired.merchantRaw)
            assertEquals(alias, repaired.itemTitle)
            assertEquals("utilities", repaired.categoryId)
            assertEquals(ClassifyTier.TIER1_MEMORY, repaired.classifyTier)
            assertEquals(9000L, db.accountDao().findById(card)!!.balanceCents)
        }
    }
}
