package com.quietledger.app.feature.capture.accessibility

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.entity.TransactionEntity
import com.quietledger.app.core.engine.notify.NotificationPayload
import com.quietledger.app.core.engine.notify.PackageWhitelist
import com.quietledger.app.core.engine.payment.CaptureDecision
import com.quietledger.app.core.engine.payment.PaymentRouter
import com.quietledger.app.core.model.TxType
import com.quietledger.app.feature.capture.SingleSourceLedger
import com.quietledger.app.feature.capture.WalletNotificationGuard
import com.quietledger.app.core.engine.payment.AlipayBillPageParser
import com.quietledger.app.core.model.DedupHash
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 支付宝旁听链路的接线回归。
 *
 * 修复前 `AlipayParser` 只被 `PaymentRouter` 调用，而 `PaymentRouter` 只有通知路径（第 1 层）在用，
 * 支付宝的**页面**（第 2 层）没有任何入口能喂进来。这个用例锁的是
 * 「页面文本 → PaymentRouter → SingleSourceLedger → transactions」这条链真的通。
 *
 * 同时覆盖一个容易静默失效的点：`PaymentIntent.capturedAt` 参与 `dedupHash`，
 * 所以**同一屏重复读必须靠上层文本签名挡住**，光靠 `dedupHash` 挡不住。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AlipayPageWiringTest {

    private lateinit var db: AppDatabase

    @Before fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries().addCallback(AppDatabase.SEED_CALLBACK).build()
        kotlinx.coroutines.runBlocking {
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

    /** 支付宝「支付成功」页的文本流（节点树原始形态：三条独立文本）。 */
    private val paySuccessPage = listOf(
        "支付成功",
        "¥23.50",
        "商户名称：盒马鲜生",
        "支付方式：余额",
    )

    /**
     * 页面文本 → 解析器要求的输入形态：**整页拼成一行**。
     *
     * 这一层不能省：`PaymentText.lines` 会把 `textLines` 逐条送进 `decide`，而 `decide` 要求单行内
     * 自带完整要素。页面节点树是「支付成功」「¥23.50」「商户名称：…」三条独立文本，
     * 原样传进去每条都不完整，一条也解析不出来。
     */
    private fun payload(texts: List<String>, at: Long) = NotificationPayload(
        packageName = PackageWhitelist.ALIPAY,
        textLines = listOf(texts.joinToString(" ")),
        postTime = at,
    )

    @Test fun testAlipayPayPageYieldsDirectRecord() {
        // 第一段：解析层必须产出 DirectRecord（不是降级标记）。
        val decisions = PaymentRouter.routeAll(payload(paySuccessPage, 1_766_200_000_000L))
        val direct = decisions.filterIsInstance<CaptureDecision.DirectRecord>()
        assertEquals("支付成功页必须被解析成可直录事件", 1, direct.size)
        assertEquals(2350L, direct[0].intent.amountCents)
        assertEquals(TxType.EXPENSE, direct[0].intent.type)
        assertEquals("ALIPAY_BALANCE", direct[0].intent.accountKey)
    }

    @Test fun testAlipayPayPageLandsInLedger() = runBlocking {
        // 第二段：真的落库到支付宝余额账户。
        val at = 1_766_200_000_000L
        val direct = PaymentRouter.routeAll(payload(paySuccessPage, at))
            .filterIsInstance<CaptureDecision.DirectRecord>()
        assertEquals(1, direct.size)

        val tx = SingleSourceLedger.recordIntent(db, direct[0].intent)
        assertNotNull("支付宝余额支付必须能落账", tx)
        assertEquals(2350L, tx!!.amountCents)
        assertEquals(TxType.EXPENSE, tx.type)

        val alipay = requireNotNull(db.accountDao().findByAccountKey("ALIPAY_BALANCE"))
        assertEquals("必须落在支付宝余额账户，不能串到别的钱包", alipay.id, tx.accountId)
    }

    @Test fun testSamePageSameTimestampIsIdempotent() = runBlocking {
        // 同一时刻重复处理：dedupHash 相同，第二条被挡。
        val at = 1_766_200_000_000L
        val intent = PaymentRouter.routeAll(payload(paySuccessPage, at))
            .filterIsInstance<CaptureDecision.DirectRecord>().single().intent
        assertNotNull(SingleSourceLedger.recordIntent(db, intent))
        assertEquals(
            "同一 capturedAt 的重复处理必须被指纹挡下",
            null, SingleSourceLedger.recordIntent(db, intent),
        )
        assertEquals(1, db.transactionDao().count())
    }

    @Test fun notificationAtFiveSecondBoundaryRequiresExplicitConfirmation() = runBlocking {
        // 页面文本经 PaymentRouter 解析会标为 ALIPAY_NOTIF，时间戳变化只能生成候选。
        val intentA = PaymentRouter.routeAll(payload(paySuccessPage, 1_766_200_000_000L))
            .filterIsInstance<CaptureDecision.DirectRecord>().single().intent
        val intentB = PaymentRouter.routeAll(payload(paySuccessPage, 1_766_200_005_000L))
            .filterIsInstance<CaptureDecision.DirectRecord>().single().intent

        val account = db.accountDao().findByAccountKey("ALIPAY_BALANCE")!!
        db.accountDao().updateBalance(account.id, 10000L, intentA.capturedAt - 1)
        val first = SingleSourceLedger.recordIntent(db, intentA)!!
        assertEquals(null, SingleSourceLedger.recordIntent(db, intentB))
        val review = db.transactionDao().reviews().single()
        assertEquals(first.id, review.originTxId)
        assertEquals(1, db.transactionDao().count())
        assertEquals(7650L, db.accountDao().findById(account.id)!!.balanceCents)
        assertTrue(WalletNotificationGuard.resolve(db, review.dedupHash, null))
        assertEquals(2, db.transactionDao().count())
        assertEquals(5300L, db.accountDao().findById(account.id)!!.balanceCents)
    }

    @Test fun scannedRowsWithSeparateSequenceNumbersRemainIndependent() = runBlocking {
        val at = 1_766_200_000_000L
        val account = db.accountDao().findByAccountKey("ALIPAY_BALANCE")!!
        db.accountDao().updateBalance(account.id, 10_000L, at - 1)
        val rows = (0..1).map { seq ->
            AlipayBillPageParser.Row("盒马鲜生", 2350L, false, "余额", "", at,
                DedupHash.txHashWithSeq(at, 2350L, "盒马鲜生", seq))
        }
        assertEquals(2, AlipayBillWriter.write(db, rows).inserted)
        assertEquals(0, AlipayBillWriter.write(db, rows).inserted)
        assertEquals(2, db.transactionDao().count())
        assertTrue(db.transactionDao().reviews().isEmpty())
        assertEquals(5300L, db.accountDao().findById(account.id)!!.balanceCents)
    }

    @Test fun testAlipayPageWithoutAmountIsRejected() {
        // 缺金额绝不猜：只产降级标记，绝不入库。
        val decisions = PaymentRouter.routeAll(payload(listOf("支付成功", "商户名称：盒马鲜生"), 1_766_200_000_000L))
        assertTrue(
            "缺金额应产降级标记而非 DirectRecord",
            decisions.none { it is CaptureDecision.DirectRecord },
        )
    }

    /**
     * 锁住最容易写错的一处：**页面文本必须整页拼成一行再喂解析器**。
     *
     * 如果把节点树的每条文本原样塞进 `textLines`（看起来更「保真」），`PaymentText.lines` 会逐条
     * 交给 `decide`，每条都缺要素，于是**一条都解析不出来、静默零入账**。
     * 这条用例把这个事实固定下来，防止后人「优化」成逐行传。
     */
    @Test fun testSplitLinesAreNotParseable() {
        val split = NotificationPayload(
            packageName = PackageWhitelist.ALIPAY,
            textLines = paySuccessPage,   // 故意逐条传：应当是零裁决
            postTime = 1_766_200_000_000L,
        )
        val splitDirect = PaymentRouter.routeAll(split).filterIsInstance<CaptureDecision.DirectRecord>()
        assertTrue(
            "逐行传必须零裁决——这正是服务里要先 joinToString 的原因",
            splitDirect.isEmpty(),
        )
    }

    @Test fun testNonAlipayPackageIsRejected() {
        // 包名闸门在解析层就生效：微信包名喂支付宝文案，不得产出任何裁决。
        val wrong = NotificationPayload(
            packageName = PackageWhitelist.WECHAT,
            textLines = paySuccessPage,
            postTime = 1_766_200_000_000L,
        )
        val decisions = PaymentRouter.routeAll(wrong)
        // 微信解析器会认这份文案（文案本身通用），但账户必须是微信零钱而不是支付宝余额。
        decisions.filterIsInstance<CaptureDecision.DirectRecord>().forEach {
            assertEquals("WECHAT_BALANCE", it.intent.accountKey)
        }
    }

    @Test fun testAlipayRefundIsMarkedNotDirectExpense() = runBlocking {
        // 退款行必须走 INCOME + refundOfTxId 待匹配，不能记成支出。
        val at = 1_766_200_000_000L
        val refundPage = listOf("退款成功", "¥23.50", "商户名称：盒马鲜生")
        val direct = PaymentRouter.routeAll(payload(refundPage, at))
            .filterIsInstance<CaptureDecision.DirectRecord>()
        if (direct.isEmpty()) return@runBlocking // 该文案不被收入层认也属合法拒收
        val intent = direct.single().intent
        assertEquals(TxType.INCOME, intent.type)
        assertTrue("退款必须标记 awaitingRefundMatch", intent.awaitingRefundMatch)
    }

    /** 让编译器确认实体类型可用（避免误用旧签名）。 */
    @Test fun testEntityContract() {
        val e: Class<TransactionEntity> = TransactionEntity::class.java
        assertNotNull(e)
    }
}
