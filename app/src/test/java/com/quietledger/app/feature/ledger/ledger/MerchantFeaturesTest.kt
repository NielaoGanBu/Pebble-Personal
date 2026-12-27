package com.quietledger.app.feature.ledger.ledger

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.entity.MerchantMemoryEntity
import com.quietledger.app.core.database.entity.TransactionEntity
import com.quietledger.app.core.engine.classify.MerchantNormalizer
import com.quietledger.app.core.model.LedgerZone
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.TxType
import com.quietledger.app.feature.capture.AccountRefundLedger
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MerchantFeaturesTest {
    private val today = LocalDate.of(2026, 12, 24)
    private val zone = LedgerZone.DEFAULT
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var db: AppDatabase
    private var account = 0L
    private val dao get() = db.transactionDao()
    @Before fun setup() = runBlocking {
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries()
            .addCallback(AppDatabase.SEED_CALLBACK).build()
        account = db.accountDao().findByAccountKey("WECHAT_BALANCE")!!.id
        db.accountDao().updateBalance(account, 90000, 1L)
    }
    @After fun close() { db.close() }

    private fun row(id: Long, name: String, cents: Long, age: Int, type: TxType = TxType.EXPENSE): TransactionEntity {
        val at = today.minusDays(age.toLong()).atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
        return TransactionEntity(id = id, type = type, amountCents = cents, effectiveAmountCents = cents,
            merchantRaw = name, merchantNormalized = MerchantNormalizer.normalize(name), reviewStatus = ReviewStatus.USER_CONFIRMED,
            accountId = account, categoryId = "dining", occurredAt = at, createdAt = at, dedupHash = "test$id")
    }
    private fun book(rows: List<TransactionEntity>, groups: Map<String, Set<String>> = emptyMap()) =
        ShopBook.build(rows, emptyList(), groups, emptyMap(), emptyMap(), zone, today)

    @Test fun partialRefundUsesAvailableAmountAndNeverChangesBalance() = runBlocking {
        val paid = row(1, "京东自营旗舰店", 3850, 4).copy(effectiveAmountCents = 3350)
        val previous = row(2, "退款", 500, 2, TxType.INCOME).copy(refundOfTxId = 1)
        val next = row(3, "京东-退款", 2635, 0, TxType.INCOME)
        listOf(paid, previous, next).forEach { dao.insert(it) }
        val option = ReceivedRefund.options(db, next, manualSearch = true).single()
        assertEquals(3350L, option.available)
        assertEquals(500L, option.refunded)
        assertTrue(ReceivedRefund.link(db, next.id, option))
        assertFalse(ReceivedRefund.link(db, next.id, option))
        assertEquals(715L, dao.findById(1)!!.effectiveAmountCents)
        assertEquals(90000L, db.accountDao().findById(account)!!.balanceCents)
        assertEquals(ShopStats(1, 715L), book(dao.findBetween(0, Long.MAX_VALUE)).rows.stats(CategoryExpenseMode.NET))
    }

    @Test fun recommendationsUseScopedAliasGroupAndDateWhileManualCanFindUnrelatedPartial() = runBlocking {
        val next = row(100, "京东-退款", 2635, 0, TxType.INCOME)
        val groups = mapOf("电商" to setOf("京东", "商城总部"))
        val expenses = listOf(
            row(1,"京东",6990,1), row(2,"京东",2635,4), row(3,"商城总部",9800,5),
            row(4,"京东旗舰店",4400,2), row(5,"超市",6000,6), row(6,"店铺分号",3300,3),
            row(7,"京东",4500,31), row(8,"京东",3800,91), row(9,"京东",1000,1),
            row(10,"忽略",5000,1).copy(reviewStatus = ReviewStatus.IGNORED),
            row(11,"不同账户",5000,1).copy(accountId = db.accountDao().findByAccountKey("ALIPAY_BALANCE")!!.id),
            row(12,"全退",5500,3).copy(effectiveAmountCents = 0), row(13,"京东",3300,-1),
        )
        (expenses + next).forEach { dao.insert(it) }
        db.ledgerExtrasDao().upsertMerchantMemory(MerchantMemoryEntity("店铺分号", "dining", lastUsedAt = 1L,
            displayAlias = "京东", accountId = account, txType = "EXPENSE"))
        val all = ReceivedRefund.options(db, next, manualSearch = true, groups = groups)
        assertEquals((1L..7L).toSet(), all.map { it.originId }.toSet())
        val suggested = ReceivedRefund.recommended(all)
        assertEquals(3, suggested.size)
        assertEquals(2L, suggested.first().originId)
        assertTrue(suggested.all { it.withinMonth })
        assertEquals("已归并商家", all.single { it.originId == 3L }.reason)
        assertEquals("商家别名", all.single { it.originId == 6L }.reason)
        assertTrue(searchRefunds(all, false, "京东", "", "45").isEmpty())
        assertEquals(7L, searchRefunds(all, true, "京东", "11-23", "45.00").single().originId)
        assertEquals(2, searchRefunds(all, false, "电商", "", "").count { it.originId in setOf(1L, 2L) })
        val manual = searchRefunds(all, false, "超市", "12.18", "60").single()
        assertTrue(ReceivedRefund.link(db, 100, manual, groups))
        assertEquals(3365L, dao.findById(5)!!.effectiveAmountCents)
    }

    @Test fun oldOrderCanBeFoundManuallyAndCrossMonthNetIsNotRewritten() = runBlocking {
        val paid = row(1,"文具店",10000,90)
        val refund = row(2,"文具店退款",2635,0,TxType.INCOME)
        dao.insert(paid); dao.insert(refund)
        assertTrue(ReceivedRefund.options(db, refund).isEmpty())
        val option = ReceivedRefund.options(db, refund, manualSearch = true).single()
        assertTrue(option.crossMonth)
        assertTrue(ReceivedRefund.link(db, 2, option))
        assertEquals(10000L, dao.findById(1)!!.effectiveAmountCents)
        assertEquals(7365L, book(dao.findBetween(0L, Long.MAX_VALUE)).rows.single().net)
    }

    @Test fun pendingNotificationRejectsStalePreviewAndAppliesOnlyOnce() = runBlocking {
        dao.insert(row(1,"文具店",6990,1))
        AccountRefundLedger.holdRefund(db, account, 2635L, row(2,"",1,0).occurredAt, "原路退回", "held123")
        val review = dao.reviews().single()
        val old = AccountRefundLedger.reviewOptions(db, review).single()
        assertFalse(AccountRefundLedger.resolveReview(db, review.dedupHash, 1, old.copy(available = 2500L)))
        assertTrue(AccountRefundLedger.resolveReview(db, review.dedupHash, 1, old))
        assertFalse(AccountRefundLedger.resolveReview(db, review.dedupHash, 1, old))
        assertEquals(92635L, db.accountDao().findById(account)!!.balanceCents)
        assertEquals(4355L, dao.findById(1)!!.effectiveAmountCents)
    }

    @Test fun countsAaRefundAndSpreadWithoutDoubleCounting() {
        val tx = listOf(row(1,"美团",16470,3).copy(aaReceivableId = 1, effectiveAmountCents = 8235),
            row(2,"微信支付-美团",2000,4).copy(effectiveAmountCents = 0),
            row(3,"退款",2000,3,TxType.INCOME).copy(refundOfTxId = 2),
            row(4,"浴室充值",1000,0).copy(monthlySpread = true),
            row(5,"充值",10000,0,TxType.TRANSFER),
            row(6,"美团",2200,5).copy(excludeFromBudget = true),
            row(7,"美团",5500,8).copy(excludeFromStats = true),
            row(8,"美团",860,6).copy(reviewStatus = ReviewStatus.IGNORED))
        val data = book(tx)
        assertEquals(ShopStats(2, 10435L), data.rank(ShopPeriod.MONTH, CategoryExpenseMode.NET, ShopSort.COUNT).first().stats)
        assertEquals(ShopStats(3, 24170L), data.rank(ShopPeriod.MONTH, CategoryExpenseMode.TOTAL, ShopSort.AMOUNT).first().stats)
        assertEquals(ShopStats(3, 11435L), data.rows.stats(CategoryExpenseMode.NET))
    }

    @Test fun oneOffMerchantEditsAreVisibleByBothNames() = runBlocking {
        val paid = row(1,"电商收银台", 6990, 1).copy(itemTitle = "小书店",
            classifyTier = com.quietledger.app.core.model.ClassifyTier.TIER1_MEMORY)
        dao.insert(paid)
        val option = ReceivedRefund.options(db, row(2,"小书店退款",2635,0,TxType.INCOME), manualSearch = true).single()
        assertEquals("小书店", option.merchant)
        assertEquals("商家别名", option.reason)
        assertTrue("电商收银台" in option.search)
        assertEquals("小书店", book(listOf(paid)).rows.single().shop.title)
    }

    @Test fun rollingWindowsAndSorts() {
        val data = book(listOf(row(1,"甲店",100,0),row(2,"甲店",200,3),row(3,"乙店",500,6),
            row(4,"春天",100,29),row(5,"春天",100,30),row(6,"深秋",100,89),row(7,"深秋",100,90),row(8,"年初",100,366)))
        assertEquals(listOf(3,4,6,7,8),ShopPeriod.entries.map { data.period(it).size })
        assertEquals("甲店", data.rank(ShopPeriod.MONTH,CategoryExpenseMode.NET,ShopSort.COUNT).first().name.label)
        assertEquals("乙店", data.rank(ShopPeriod.MONTH,CategoryExpenseMode.NET,ShopSort.AVERAGE).first().name.label)
    }

    @Test fun manualGroupsPersistAndSplitWithoutTouchingTransactions() = runBlocking {
        val original = listOf(row(1,"京东",6990,1), row(2,"京东自营",3850,3))
        original.forEach { dao.insert(it) }
        val store = MerchantGroups(context)
        val keys = setOf("京东", "京东自营")
        assertNull(store.change("京东购物", keys, false))
        val saved = MerchantGroups(context).read()
        assertEquals(keys, saved["京东购物"])
        assertEquals(ShopStats(2,10840), book(original,saved).rank(ShopPeriod.MONTH,CategoryExpenseMode.NET,ShopSort.COUNT).single().stats)
        assertNotNull(store.change("冲突", keys, false))
        assertNull(store.change("京东购物", keys, true))
        assertEquals(2, book(original,store.read()).originals.size)
        assertEquals(original, dao.findBetween(0L, Long.MAX_VALUE))
    }
}
