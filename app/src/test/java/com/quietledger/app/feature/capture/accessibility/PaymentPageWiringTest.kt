package com.quietledger.app.feature.capture.accessibility

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.model.TxType
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 微信/云闪付旁听链路的接线回归（阶段 20 遗留项）。
 *
 * 修复前 `WeChatAccessibilityCoordinator` 与 `UnionPayCaptureCoordinator` 全仓零调用方——
 * 解析器和协调器都写好了、单测也绿，但**没有任何无障碍服务把页面文本喂给它们**。
 * 这些用例锁的是「页面文本 → 协调器 → transactions」这条链真的通，
 * 断言直接看数据库，不看中间对象的字段。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PaymentPageWiringTest {

    private lateinit var db: AppDatabase

    @Before fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries().addCallback(AppDatabase.SEED_CALLBACK).build()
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
            listOf("ALIPAY_BALANCE", "NEU_CAMPUS", "ALIPAY_HUABEI").forEach { key ->
                db.accountDao().findByAccountKey(key)?.let { db.accountDao().setEnabled(it.id, true) }
            }
        }
    }

    @After fun tearDown() { db.close() }

    private suspend fun wechatAccountId(): Long =
        requireNotNull(db.accountDao().findByAccountKey("WECHAT_BALANCE")).id

    /** 微信「支付成功」页的文本流（与第 2 层解析器认的要素一致）。 */
    private val paySuccessPage = listOf(
        "支付成功",
        "¥18.00",
        "商户名称：瑞幸咖啡",
        "支付方式：零钱",
    )

    @Test fun testWeChatPayPageLandsInLedger() = runBlocking {
        val at = 1_766_100_000_000L
        val r = WeChatAccessibilityCoordinator.handlePage(db, paySuccessPage, at)

        assertTrue("支付成功页必须直录成账", r.created)
        val rows = db.transactionDao().findBetween(at - 1000, at + 1000)
        assertEquals(1, rows.size)
        assertEquals(TxType.EXPENSE, rows[0].type)
        assertEquals(1800L, rows[0].amountCents)
        assertEquals(wechatAccountId(), rows[0].accountId)
        assertTrue("商户名应被解析出来", rows[0].merchantRaw.contains("瑞幸"))
    }

    @Test fun testWeChatPayPageTwiceIsIdempotent() = runBlocking {
        val at = 1_766_100_000_000L
        assertTrue(WeChatAccessibilityCoordinator.handlePage(db, paySuccessPage, at).created)
        // 同一页面被读两次（防抖窗口内重复回调）：不得落第二笔。
        val second = WeChatAccessibilityCoordinator.handlePage(db, paySuccessPage, at)
        assertFalse(second.created)
        assertEquals(1, db.transactionDao().count())
    }

    @Test fun testWeChatPageWithoutAmountIsRejected() = runBlocking {
        // 缺金额的页面绝不猜：既不落账也不抛异常。
        val r = WeChatAccessibilityCoordinator.handlePage(db, listOf("支付成功", "商户名称：瑞幸咖啡"), 1_766_100_000_000L)
        assertFalse(r.created)
        assertEquals(0, db.transactionDao().count())
    }

    @Test fun testDebounceBlocksUnstableSnapshot() = runBlocking {
        val at = 1_766_100_000_000L
        // 页面刚变化 100ms（< 800ms 防抖窗口）：必须拒收，避免读到半截文本。
        val r = WeChatAccessibilityCoordinator.handlePage(db, paySuccessPage, at, debounceFrom = at - 100L)
        assertFalse(r.created)
        assertTrue(r.reason.contains("防抖"))
        assertEquals(0, db.transactionDao().count())
    }
}
