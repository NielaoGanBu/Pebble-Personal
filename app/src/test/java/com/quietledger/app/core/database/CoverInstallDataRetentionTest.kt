package com.quietledger.app.core.database

import android.app.Application
import android.content.Context
import androidx.room.Room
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
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 文件型 Room 覆盖安装回归，确保升级重开不会破坏用户账本或待核对数据。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CoverInstallDataRetentionTest {
    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private val dbName = "cover_install_retention_test.db"
    private val at = 1_797_600_000_000L

    private fun open(): AppDatabase = Room.databaseBuilder(app, AppDatabase::class.java, dbName)
        .allowMainThreadQueries()
        .addMigrations(
            AppDatabase.MIGRATION_1_2,
            AppDatabase.MIGRATION_2_3,
            AppDatabase.MIGRATION_3_4,
            AppDatabase.MIGRATION_4_5,
            AppDatabase.MIGRATION_5_6,
            AppDatabase.MIGRATION_6_7,
            AppDatabase.MIGRATION_7_8,
            AppDatabase.MIGRATION_8_9,
            AppDatabase.MIGRATION_9_10,
            AppDatabase.MIGRATION_10_11,
        )
        .addCallback(AppDatabase.SEED_CALLBACK)
        .build()

    @Test
    fun fileBackedReopenPreservesLedgerAccountsSettingsAndPendingReviews() = runBlocking {
        app.deleteDatabase(dbName)
        val settings = app.getSharedPreferences("theme_preference", Context.MODE_PRIVATE)
        settings.edit().putString("mode", "DARK").putBoolean("retention_marker", true).commit()
        var expectedReview = SyncReviewEntity(
            dedupHash = "retention-review",
            accountId = 0L,
            amountCents = 3_200L,
            occurredAt = at + 5_000L,
            merchantRaw = "麦当劳",
            isCredit = false,
            excludeFromBudget = false,
            originTxId = 0L,
            resolved = false,
            fundingHint = "银行卡通知待核对",
        )
        var expectedCard: AccountEntity
        var expectedTransaction: TransactionEntity

        val first = open()
        try {
            val accounts = first.accountDao()
            val wallet = accounts.findByAccountKey("WECHAT_BALANCE")!!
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
            expectedCard = accounts.findById(cardId)!!
            expectedTransaction = TransactionEntity(
                type = TxType.EXPENSE,
                amountCents = 3_200L,
                effectiveAmountCents = 3_200L,
                accountId = cardId,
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
            expectedReview = expectedReview.copy(accountId = wallet.id)
            first.transactionDao().addReview(expectedReview)
        } finally {
            first.close()
        }

        val reopened = open()
        try {
            val accounts = reopened.accountDao()
            val card = accounts.findByAccountKey("retention-bank-1234")
            assertNotNull(card)
            assertEquals(expectedCard, card)
            assertEquals(12_345L, accounts.findByAccountKey("WECHAT_BALANCE")!!.balanceCents)
            assertTrue(accounts.findByAccountKey("WECHAT_BALANCE")!!.isEnabled)
            assertFalse(card!!.isIncludedInNetWorth)

            assertEquals(expectedTransaction, reopened.transactionDao().findById(expectedTransaction.id))
            val pending = reopened.transactionDao().reviews().single()
            assertEquals(expectedReview, pending)
            assertEquals("DARK", settings.getString("mode", null))
            assertTrue(settings.getBoolean("retention_marker", false))
        } finally {
            reopened.close()
            settings.edit().remove("mode").remove("retention_marker").commit()
            app.deleteDatabase(dbName)
        }
    }
}
