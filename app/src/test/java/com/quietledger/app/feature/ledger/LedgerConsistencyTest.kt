package com.quietledger.app.feature.ledger

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.os.Looper
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.entity.BudgetConfigEntity
import com.quietledger.app.core.database.entity.SyncReviewEntity
import com.quietledger.app.core.database.entity.TransactionEntity
import com.quietledger.app.core.engine.budget.BudgetCalculator
import com.quietledger.app.core.model.LedgerZone
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.TxType
import com.quietledger.app.core.work.EveningReviewReminderWorker
import com.quietledger.app.feature.inbox.InboxViewModel
import com.quietledger.app.feature.ledger.home.HomeViewModel
import com.quietledger.app.feature.ledger.ledger.LedgerDetail
import com.quietledger.app.feature.ledger.ledger.LedgerViewModel
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LedgerConsistencyTest {
    private lateinit var db: AppDatabase
    private val zone = LedgerZone.DEFAULT
    private val now = System.currentTimeMillis()
    private val dao get() = db.transactionDao()
    private var wx = 0L

    @Before fun setup() = runBlocking {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Application>(), AppDatabase::class.java)
            .allowMainThreadQueries().addCallback(AppDatabase.SEED_CALLBACK).build()
        wx = db.accountDao().findByAccountKey("WECHAT_BALANCE")!!.id
    }

    @After fun close() = db.close()

    private suspend fun insert(key: String, cents: Long, type: TxType = TxType.EXPENSE,
                               at: Long = now, target: Long? = null, status: ReviewStatus = ReviewStatus.USER_CONFIRMED) =
        dao.insert(TransactionEntity(type = type, amountCents = cents, accountId = wx, targetAccountId = target,
            effectiveAmountCents = if (target != null) 0L else cents, merchantRaw = key, categoryId = "daily",
            occurredAt = at, createdAt = at, dedupHash = key, reviewStatus = status))

    private suspend fun awaitUi(condition: () -> Boolean) = withTimeout(5_000L) {
        while (!condition()) {
            delay(10)
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test fun homeAndInboxCountAllUnresolvedReviewsOutsideTheBudgetWindow() = runBlocking {
        val old = now - 100L * 86_400_000L
        val review = SyncReviewEntity("refund:old", wx, 500, old, "退款", true, false, 0)
        dao.addReview(review)
        dao.addReview(review.copy(dedupHash = "refund:resolved", resolved = true))
        val home = HomeViewModel(db, zone)
        val inbox = InboxViewModel(db, zone)
        awaitUi { !inbox.state.value.loading }
        assertEquals(1, inbox.state.value.pendingCount)
        assertEquals(1, dao.pendingCount())
        assertEquals(1, home.snapshot(now).pendingCount)
        assertEquals(1, withTimeout(5_000L) { home.state.first { !it.loading } }.pendingCount)
        insert("old", 500L, at = old, status = ReviewStatus.PENDING)
        assertEquals(2, home.snapshot(now).pendingCount)
        dao.resolveReview(review.dedupHash)
        assertEquals(1, home.snapshot(now).pendingCount)
        dao.updateReviewStatus(dao.findByDedupHash("old")!!.id, ReviewStatus.USER_CONFIRMED)
        assertEquals(0, dao.pendingCount())
        assertEquals(0, withTimeout(5_000L) { home.state.first { !it.loading && it.pendingCount == 0 } }.pendingCount)
    }

    @Test fun eveningReminderFollowsUnresolvedReviewEvenWithoutPendingTransactions() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val manager = requireNotNull(app.getSystemService(NotificationManager::class.java))
        val review = SyncReviewEntity("refund:notify", wx, 500, now, "退款", true, false, 0)
        dao.addReview(review)
        EveningReviewReminderWorker.remindIfPending(app, db)
        val reminder = manager.activeNotifications.single { it.notification.channelId == "evening_review_reminder" }
        manager.cancel(reminder.id)
        dao.resolveReview(review.dedupHash)
        EveningReviewReminderWorker.remindIfPending(app, db)
        assertTrue(manager.activeNotifications.none { it.notification.channelId == "evening_review_reminder" })
    }

    @Test fun subscribedHomeRollsOverAtLocalMidnightWithoutDbWritesOrResume() = runBlocking {
        val midnight = LocalDate.parse("2027-01-01").atStartOfDay(zone).toInstant().toEpochMilli()
        val clock = AtomicLong(midnight - 250L)
        val home = HomeViewModel(db, zone, clock = clock::get)
        val yesterday = insert("昨天", 500L, at = midnight - 1_000L)
        val today = insert("今天", 600L, at = midnight)
        val initial = withTimeout(5_000L) { home.state.first { !it.loading } }
        assertEquals(listOf(yesterday), initial.todayRows.map { it.txId })
        clock.set(midnight)
        val changed = withTimeout(5_000L) { home.state.first { it.dateLabel != initial.dateLabel } }
        assertEquals(listOf(today), changed.todayRows.map { it.txId })
    }

    @Test fun retainedHomeRefreshesDateBudgetAndTransactionWindow() = runBlocking {
        fun at(day: String) = LocalDate.parse(day).atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
        var clock = at("2026-12-31")
        val next = at("2027-01-03")
        val home = HomeViewModel(db, zone, clock = { clock })
        val extras = db.ledgerExtrasDao()
        extras.upsertBudgetConfig(BudgetConfigEntity("2026-12", 20_000L, updatedAt = clock))
        extras.upsertBudgetConfig(BudgetConfigEntity("2027-01", 40_000L, updatedAt = clock))
        insert("跨年之前", 100L, at = clock)
        insert("一月一日", 200L, at = at("2027-01-01"))
        val today = insert("一月三日", 300L, at = next)
        val initial = withTimeout(5_000L) { home.state.first { !it.loading } }
        assertEquals(100L, (initial.quota as BudgetCalculator.Outcome.Ready).spentTodayCents)
        clock = next
        home.refreshDate()
        assertEquals("2027-01", home.currentMonthKey())
        val changed = withTimeout(5_000L) { home.state.first { it.dateLabel != initial.dateLabel } }
        assertEquals(listOf(today), changed.todayRows.map { it.txId })
        val quota = changed.quota as BudgetCalculator.Outcome.Ready
        assertEquals("2027-01", quota.config.monthKey)
        assertEquals(200L, quota.spentBeforeTodayCents)
        assertEquals(300L, quota.spentTodayCents)
    }

    @Test fun aaCannotHideIncomeBeyondTheOriginalOutlay() = runBlocking {
        val ledger = LedgerViewModel(db, zone)
        val inbox = InboxViewModel(db, zone)
        val origin = insert("聚餐", 10_000L)
        assertTrue(ledger.splitAaByHeadcountInTx(origin, 2, now))
        val poolId = dao.findById(origin)!!.aaReceivableId!!
        val paid = insert("已收", 3_000L, TxType.INCOME)
        assertTrue(ledger.linkAaRepaymentInTx(paid, poolId))
        val tooMuch = insert("大额收入", 7_001L, TxType.INCOME, status = ReviewStatus.PENDING)
        val before = dao.findById(tooMuch)
        assertFalse(inbox.linkAaRepaymentInTx(tooMuch, poolId))
        assertFalse(ledger.linkAaRepaymentInTx(tooMuch, poolId))
        assertEquals(before, dao.findById(tooMuch))
        assertEquals(2_000L, db.ledgerExtrasDao().findAaReceivable(poolId)!!.remainingCents)
        assertEquals(5_000L, dao.findById(origin)!!.effectiveAmountCents)
        val excessCent = insert("多一分", 2_001L, TxType.INCOME)
        assertFalse(ledger.linkAaRepaymentInTx(excessCent, poolId))
        assertNull(dao.findById(excessCent)!!.aaReceivableId)
        assertTrue(ledger.linkAaRepaymentInTx(paid, poolId))
        assertTrue(inbox.linkAaRepaymentInTx(insert("余款", 2_000L, TxType.INCOME), poolId))
        assertEquals(0L, db.ledgerExtrasDao().findAaReceivable(poolId)!!.remainingCents)
    }

    @Test fun refusedAaRebindPreservesBothPoolsAndCountsApprovedRefunds() = runBlocking {
        val vm = LedgerViewModel(db, zone)
        val first = insert("甲餐", 10_000L)
        val second = insert("乙餐", 10_000L)
        assertTrue(vm.splitAaByHeadcountInTx(first, 2, now))
        assertTrue(vm.splitAaByHeadcountInTx(second, 2, now))
        val firstPool = dao.findById(first)!!.aaReceivableId!!
        val secondPool = dao.findById(second)!!.aaReceivableId!!
        val income = insert("好友", 5_000L, TxType.INCOME)
        assertTrue(vm.linkAaRepaymentInTx(income, firstPool))
        dao.insert(TransactionEntity(type = TxType.INCOME, amountCents = 5_001L, effectiveAmountCents = 0L,
            refundOfTxId = second, accountId = wx, merchantRaw = "退款", categoryId = "daily",
            occurredAt = now, createdAt = now, dedupHash = "approved", reviewStatus = ReviewStatus.USER_CONFIRMED))
        assertFalse(vm.linkAaRepaymentInTx(income, secondPool))
        assertEquals(firstPool, dao.findById(income)!!.aaReceivableId)
        assertEquals(0L, db.ledgerExtrasDao().findAaReceivable(firstPool)!!.remainingCents)
        assertEquals(5_000L, db.ledgerExtrasDao().findAaReceivable(secondPool)!!.remainingCents)
    }

    @Test fun disabledAccountsAreNamedOnBothSidesButNotOfferedForNewTransfers() = runBlocking {
        val ali = db.accountDao().findByAccountKey("ALIPAY_BALANCE")!!
        val transfer = insert("跨账户", 1_000L, TxType.TRANSFER, target = ali.id)
        val expense = insert("消费", 500L)
        db.accountDao().setEnabled(wx, false)
        val ledger = LedgerViewModel(db, zone)
        val state = withTimeout(5_000L) { ledger.state.first { !it.loading } }
        val row = state.groups.flatMap { it.rows }.single { it.txId == transfer }
        assertTrue(row.subtitle, "微信零钱" in row.subtitle && ali.name in row.subtitle)
        assertFalse(state.filters.any { it.label == ali.name || it.label == "微信零钱" })
        ledger.openTx(transfer)
        awaitUi { ledger.detail.value is LedgerDetail.Tx }
        assertEquals("微信零钱 → ${ali.name}", (ledger.detail.value as LedgerDetail.Tx).model.accountLabel)
        ledger.openTx(expense)
        awaitUi { (ledger.detail.value as? LedgerDetail.Tx)?.model?.row?.txId == expense }
        assertTrue((ledger.detail.value as LedgerDetail.Tx).model.transferTargets.none { it.accountId == ali.id })
        db.accountDao().setEnabled(wx, true)
        ledger.openWallet(wx)
        awaitUi { ledger.detail.value is LedgerDetail.Wallet }
        val wallet = (ledger.detail.value as LedgerDetail.Wallet).model
        assertTrue(ali.name in wallet.recent.single { it.txId == transfer }.subtitle)
    }
}
