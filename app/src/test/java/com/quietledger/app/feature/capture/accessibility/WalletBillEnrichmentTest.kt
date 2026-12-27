package com.quietledger.app.feature.capture.accessibility

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.QuietLedgerApp
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.entity.*
import com.quietledger.app.core.engine.classify.MerchantNormalizer
import com.quietledger.app.core.engine.payment.AlipayBillPageParser
import com.quietledger.app.core.engine.payment.PaymentKind
import com.quietledger.app.core.engine.wechat.WeChatBillRow
import com.quietledger.app.core.model.*
import com.quietledger.app.feature.capture.LedgerCaptureBridge
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class WalletBillEnrichmentTest {
    private val at = 1_797_225_599_832L

    @Test fun wechatPreservesRememberedPurchaseOnReplay() = checkWallet(true)
    @Test fun alipayPreservesRememberedPurchaseOnReplay() = checkWallet(false)

    private fun checkWallet(wechat: Boolean) = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        LedgerCaptureBridge.installRules(context.assets.open(QuietLedgerApp.RULES_ASSET).bufferedReader().use { it.readText() })
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries().addCallback(AppDatabase.SEED_CALLBACK).build()
        try {
            val key = if (wechat) "WECHAT_BALANCE" else "ALIPAY_BALANCE"
            val account = db.accountDao().findByAccountKey(key)!!
            db.accountDao().setEnabled(account.id, true)
            val dao = db.transactionDao()
            val bill = "扫二维码付款-给甲"
            val norm = MerchantNormalizer.normalize(bill)
            db.ledgerExtrasDao().upsertMerchantMemory(MerchantMemoryEntity(norm, "daily", 1, at,
                "宿舍小店", bill, account.id, "EXPENSE"))
            db.ledgerExtrasDao().upsertMerchantMemory(MerchantMemoryEntity(norm, "dining", 1, at,
                "错误别名", bill, account.id, "INCOME"))
            suspend fun scan(name: String, time: Long) {
                val minute = time / 60000 * 60000
                if (wechat) {
                    val r = WeChatBillRow(name, PaymentKind.PAYMENT, 600, minute)
                    assertFalse(WeChatAccessibilityCoordinator.handleBillRows(db, listOf(r), time).single().created)
                } else {
                    val r = AlipayBillPageParser.Row(name, 600, false, "", "", minute, "bill$time")
                    assertEquals(0, AlipayBillWriter.write(db, listOf(r)).inserted)
                }
            }
            val original = TransactionEntity(type = TxType.EXPENSE, amountCents = 600, effectiveAmountCents = 600,
                accountId = account.id, merchantRaw = "甲（*甲）", merchantNormalized = "甲 甲", itemTitle = "宿舍小店",
                categoryId = "daily", classifyTier = ClassifyTier.TIER1_MEMORY, reviewStatus = ReviewStatus.AUTO_CONFIRMED,
                dedupHash = "first", occurredAt = at, createdAt = at)
            val id = dao.insert(original)
            repeat(2) { scan(bill, at) }
            val result = dao.findById(id)!!
            assertEquals("宿舍小店", result.itemTitle)
            assertEquals(bill, result.merchantRaw)
            assertEquals("daily", result.categoryId)
            assertEquals(ReviewStatus.AUTO_CONFIRMED, result.reviewStatus)
            assertEquals(EnrichmentState.ENRICHED, result.enrichmentState)
            assertEquals("", result.syncKind)
            val later = at + 600000
            val other = dao.insert(original.copy(dedupHash = "second", occurredAt = later, itemTitle = "甲（*甲）",
                categoryId = "uncategorized", classifyTier = ClassifyTier.UNCLASSIFIED, reviewStatus = ReviewStatus.PENDING))
            scan(bill, later)
            assertEquals("宿舍小店", dao.findById(other)!!.itemTitle)
            assertEquals("daily", dao.findById(other)!!.categoryId)
            assertEquals("MERCHANT", dao.findById(other)!!.syncKind)
            val third = dao.insert(original.copy(dedupHash = "third", occurredAt = at + 1200000))
            scan("陌生文案", at + 1200000)
            assertEquals("daily", dao.findById(third)!!.categoryId)
            assertEquals("宿舍小店", dao.findById(third)!!.itemTitle)
            val manual = dao.insert(original.copy(dedupHash = "fourth", occurredAt = at + 1800000,
                reviewStatus = ReviewStatus.USER_CONFIRMED, itemTitle = "手动标题", categoryId = "dining"))
            scan(bill, at + 1800000)
            assertEquals("手动标题", dao.findById(manual)!!.itemTitle)
            assertEquals("dining", dao.findById(manual)!!.categoryId)
            assertEquals(4, dao.findBetween(at - 60000, at + 1800000).size)
            assertEquals(account.balanceCents, db.accountDao().findById(account.id)!!.balanceCents)
        } finally {
            db.close()
        }
    }
}
