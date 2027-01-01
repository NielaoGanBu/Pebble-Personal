package com.quietledger.app.core.database

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.core.database.entity.AccountEntity
import com.quietledger.app.core.database.entity.SyncReviewEntity
import com.quietledger.app.core.database.entity.TransactionEntity
import com.quietledger.app.core.model.AccountKind
import com.quietledger.app.core.model.AccountType
import com.quietledger.app.core.model.ClassifyTier
import com.quietledger.app.core.model.EnrichmentState
import com.quietledger.app.core.model.ReviewStatus
import com.quietledger.app.core.model.TxType
import com.quietledger.app.core.ui.theme.ThemeMode
import com.quietledger.app.core.ui.theme.ThemeModeStore
import com.quietledger.app.core.ui.theme.ThemePreference
import com.quietledger.app.core.work.OfflineUpgrade
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** v1.2.1 和本次更新同为 Room v11。在隔离的测试应用内走正式建库和升级清理路径。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CoverInstallDataRetentionTest {
    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private val at = 1_797_600_000_000L

    @After fun cleanUp() {
        app.deleteDatabase(AppDatabase.NAME)
        app.deleteSharedPreferences(ThemePreference.PREFS_NAME)
        app.deleteSharedPreferences("offline_upgrade_v1")
    }

    @Test
    fun fileBackedReopenPreservesLedgerAccountsSettingsAndPendingReviews() = runBlocking(Dispatchers.IO) {
        ThemeModeStore.write(app, ThemeMode.DARK)
        val expectedReview: SyncReviewEntity
        val expectedAccounts: List<AccountEntity>
        val expectedTransaction: TransactionEntity

        val first = AppDatabase.build(app)
        try {
            val accounts = first.accountDao()
            val wallet = accounts.findByAccountKey("ALIPAY_BALANCE")!!
            accounts.setEnabled(wallet.id, true)
            accounts.updateBalance(wallet.id, 12_345L, at)
            val cardId = accounts.upsertAccount(AccountEntity(
                name = "工商银行1234",
                type = AccountType.BANK_CARD,
                kind = AccountKind.ASSET,
                accountKey = "retention-bank-1234",
                bankName = "工商银行",
                cardLast4 = "1234",
                balanceCents = 67_890L,
                isIncludedInNetWorth = false,
                isEnabled = true,
                updatedAt = at,
            ))
            expectedAccounts = accounts.getAll()
            expectedTransaction = TransactionEntity(
                type = TxType.EXPENSE,
                amountCents = 3_200L,
                effectiveAmountCents = 3_200L,
                accountId = cardId,
                orderId = "fixture-order",
                merchantRaw = "麦当劳",
                merchantNormalized = "麦当劳",
                itemTitle = "麦当劳",
                categoryId = "dining",
                classifyTier = ClassifyTier.TIER2_RULE,
                reviewStatus = ReviewStatus.AUTO_CONFIRMED,
                enrichmentState = EnrichmentState.ENRICHED,
                dedupHash = "retention-transaction",
                occurredAt = at,
                createdAt = at,
            ).let { it.copy(id = first.transactionDao().insert(it)) }
            expectedReview = SyncReviewEntity(
                dedupHash = "wallet-notice:PAYMENT:retention-review",
                accountId = wallet.id,
                amountCents = 3_200L,
                occurredAt = at + 5_000L,
                merchantRaw = "麦当劳",
                isCredit = false,
                excludeFromBudget = false,
                originTxId = expectedTransaction.id,
                fundingHint = "银行卡通知待核对",
            )
            first.transactionDao().addReview(expectedReview)
        } finally {
            first.close()
        }

        assertTrue(app.getDatabasePath(AppDatabase.NAME).isFile)
        OfflineUpgrade.run(app, cancelWork = {}, deleteKey = {}, clearSession = {})
        val reopened = AppDatabase.build(app)
        try {
            assertEquals(expectedAccounts, reopened.accountDao().getAll())
            assertEquals(1, reopened.transactionDao().count())
            assertEquals(expectedTransaction, reopened.transactionDao().findById(expectedTransaction.id))
            assertEquals(listOf(expectedReview), reopened.transactionDao().reviews())
            assertEquals(1, reopened.transactionDao().pendingCount())
            assertEquals(ThemeMode.DARK, ThemeModeStore.read(app))
        } finally {
            reopened.close()
        }
    }
}
