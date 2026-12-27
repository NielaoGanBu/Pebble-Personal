package com.quietledger.app.feature.ledger

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.entity.AccountEntity
import com.quietledger.app.core.model.Account
import com.quietledger.app.core.model.AccountKind
import com.quietledger.app.core.model.AccountType
import com.quietledger.app.core.model.Category
import com.quietledger.app.core.model.LedgerZone
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.Transaction
import com.quietledger.app.core.model.TxType
import com.quietledger.app.feature.inbox.InboxPresenter
import com.quietledger.app.feature.ledger.home.BankCardOrderStore
import com.quietledger.app.feature.ledger.home.HomePresenter
import com.quietledger.app.feature.ledger.home.HomeViewModel
import com.quietledger.app.feature.ledger.ledger.LedgerFilter
import com.quietledger.app.feature.ledger.ledger.LedgerPresenter
import com.quietledger.app.feature.ledger.ledger.LedgerViewModel
import java.time.LocalDate
import java.time.YearMonth
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UiUpgradeRegressionTest {

    private lateinit var context: Context
    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .addCallback(AppDatabase.SEED_CALLBACK)
            .build()
        runBlocking {
            db.accountDao().upsertAccount(
                AccountEntity(
                    name = "招商银行卡",
                    type = AccountType.BANK_CARD,
                    kind = AccountKind.ASSET,
                    accountKey = "CMB_4601",
                    bankName = "招商银行",
                    cardLast4 = "4601",
                ),
            )
            listOf("ALIPAY_BALANCE", "NEU_CAMPUS", "ALIPAY_HUABEI").forEach { key ->
                db.accountDao().findByAccountKey(key)?.let { db.accountDao().setEnabled(it.id, true) }
            }
        }
        BankCardOrderStore.saveOrder(context, emptyList())
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun ledgerViewModel_selectMonth_switchesTargetAndRejectsFuture() = runBlocking {
        val vm = LedgerViewModel(db, LedgerZone.DEFAULT)
        val currentMonth = YearMonth.now(LedgerZone.DEFAULT)
        val targetPast = YearMonth.of(2026, 11).let {
            if (it <= currentMonth) it else currentMonth.minusMonths(1)
        }

        vm.selectMonth(targetPast)
        val switched = withTimeout(5_000L) {
            vm.state.first { !it.loading && it.monthKey == targetPast.toString() }
        }
        assertEquals(targetPast.toString(), switched.monthKey)

        // 未来月份必须被拒绝，selectedMonth 维持在 targetPast
        val futureMonth = currentMonth.plusMonths(2)
        vm.selectMonth(futureMonth)
        val afterFuture = withTimeout(2_000L) { vm.state.first { !it.loading } }
        assertEquals(targetPast.toString(), afterFuture.monthKey)
    }

    @Test
    fun merchantTitle_preservesOriginalUppercaseInAllPresenters() {
        val zone = LedgerZone.DEFAULT
        val today = LocalDate.of(2026, 11, 15)
        val nowMillis = today.atStartOfDay(zone).toInstant().toEpochMilli() + 12 * 3600_000L
        val acct = Account(
            id = 1L,
            name = "招商银行",
            type = AccountType.BANK_CARD,
            kind = AccountKind.ASSET,
            accountKey = "CMB_4601",
            balanceCents = 100_000L,
            cardLast4 = "4601",
        )
        val tx = Transaction(
            id = 10L,
            type = TxType.EXPENSE,
            amountCents = 1500L,
            effectiveAmountCents = 1500L,
            accountId = 1L,
            merchantRaw = "餐费支出-二食堂D15",
            merchantNormalized = "餐费支出-二食堂d15",
            itemTitle = "餐费支出-二食堂D15",
            categoryId = "dining",
            reviewStatus = ReviewStatus.PENDING,
            dedupHash = "d15_case_test",
            occurredAt = nowMillis,
        )
        val cats = mapOf("dining" to "餐饮")

        val homeState = HomePresenter.present(listOf(acct), cats, listOf(tx), null, nowMillis, zone)
        assertEquals("餐费支出-二食堂D15", homeState.todayRows.single().title)

        val ledgerState = LedgerPresenter.present(
            accounts = listOf(acct),
            categories = cats,
            transactions = listOf(tx),
            month = YearMonth.from(today),
            filter = LedgerFilter(),
            nowMillis = nowMillis,
            zone = zone,
        )
        assertEquals("餐费支出-二食堂D15", ledgerState.groups.single().rows.single().title)
        assertEquals("餐费支出-二食堂D15", ledgerState.categoryBreakdown.single().topMerchant)

        val detail = LedgerPresenter.detail(tx, listOf(acct), cats, zone)
        assertEquals("餐费支出-二食堂D15", detail.row.title)

        val inboxState = InboxPresenter.present(
            accounts = listOf(acct),
            categories = listOf(Category(id = "dining", name = "餐饮")),
            transactions = listOf(tx),
            receivables = emptyList(),
            origins = emptyMap(),
            zone = zone,
        )
        assertEquals("餐费支出-二食堂D15", inboxState.cards.single().title)
    }

    @Test
    fun bankCardOrderStore_persistsReorderAndAppendsNewCards() = runBlocking {
        val c1 = db.accountDao().findByAccountKey("CMB_4601")!!
        val c2Id = db.accountDao().upsertAccount(
            AccountEntity(
                name = "平安工资卡",
                type = AccountType.BANK_CARD,
                kind = AccountKind.ASSET,
                accountKey = "BANK_PINGAN_5012",
                bankName = "平安银行",
                cardLast4 = "5012",
                balanceCents = 200_000L,
                isEnabled = true,
            ),
        )
        val c3Id = db.accountDao().upsertAccount(
            AccountEntity(
                name = "工行储蓄卡",
                type = AccountType.BANK_CARD,
                kind = AccountKind.ASSET,
                accountKey = "BANK_ICBC_8899",
                bankName = "工商银行",
                cardLast4 = "8899",
                balanceCents = 50_000L,
                isEnabled = true,
            ),
        )

        val vm = HomeViewModel(db, LedgerZone.DEFAULT, context)
        vm.reorderBankCards(listOf(c3Id, c1.id, c2Id))

        val reordered = withTimeout(5_000L) {
            vm.state.first { !it.loading && it.bankCards.map { c -> c.accountId } == listOf(c3Id, c1.id, c2Id) }
        }
        assertEquals(listOf(c3Id, c1.id, c2Id), reordered.bankCards.map { it.accountId })

        // 新添第 4 张卡且重建 HomeViewModel，前 3 张维持持久化顺序、新卡追加在末尾
        val c4Id = db.accountDao().upsertAccount(
            AccountEntity(
                name = "中行卡",
                type = AccountType.BANK_CARD,
                kind = AccountKind.ASSET,
                accountKey = "BANK_BOC_0001",
                bankName = "中国银行",
                cardLast4 = "0001",
                balanceCents = 10_000L,
                isEnabled = true,
            ),
        )
        val reloadedVm = HomeViewModel(db, LedgerZone.DEFAULT, context)
        val reloaded = withTimeout(5_000L) {
            reloadedVm.state.first { !it.loading && it.bankCards.size == 4 }
        }
        assertEquals(listOf(c3Id, c1.id, c2Id, c4Id), reloaded.bankCards.map { it.accountId })
        assertTrue(BankCardOrderStore.loadOrder(context) == listOf(c3Id, c1.id, c2Id))
    }
}
