package com.quietledger.app.feature.capture

import android.app.Notification
import android.content.Context
import android.service.notification.StatusBarNotification
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.engine.fusion.SignalHints
import com.quietledger.app.core.engine.notify.CmbParser
import com.quietledger.app.core.engine.notify.EcommerceParser
import com.quietledger.app.core.engine.notify.GroupMergeRules
import com.quietledger.app.core.engine.notify.NotificationNotice
import com.quietledger.app.core.engine.notify.NotificationPayload
import com.quietledger.app.core.engine.notify.NotificationPayloadReader
import com.quietledger.app.core.engine.notify.NotificationRouter
import com.quietledger.app.core.engine.notify.NotifyEvent
import com.quietledger.app.core.engine.notify.PackageWhitelist
import com.quietledger.app.core.engine.notify.assemblePayload
import com.quietledger.app.core.model.SignalSource
import com.quietledger.app.core.model.TimeWindows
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

/** SPEC §2 白名单硬护栏 + §3 招行扣款 / 电商无金额信号 + §4.1 规则 B 的 60 秒过期与真落库。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NotificationParserTest {
    private val postTime = 1_766_000_000_000L
    private lateinit var db: AppDatabase

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java)
            .allowMainThreadQueries().addCallback(AppDatabase.SEED_CALLBACK).build()
    }
    @After fun tearDown() { LedgerCaptureBridge.uninstall(db); db.close() }

    private fun payload(pkg: String, title: String = "", text: String = "", lines: List<String> = emptyList(), groupKey: String? = null) =
        NotificationPayload(pkg, title, text, lines, postTime, groupKey)
    private fun cmb(lines: List<String>, pkg: String = PackageWhitelist.CMB) =
        payload(pkg, "招商银行", "[${lines.size}条]", lines)
    private fun notice(key: String, text: String = "", lines: List<String> = emptyList()) =
        NotificationNotice(PackageWhitelist.CMB, key, "grp", "招商银行", text, lines)
    private fun amounts(p: NotificationPayload) = CmbParser.parse(p).map { it.amountCents }
    private fun builder(title: String, text: CharSequence, group: String? = null) =
        Notification.Builder(ApplicationProvider.getApplicationContext<Context>(), "capture")
            .setContentTitle(title).setContentText(text).apply { if (group != null) setGroup(group) }
    private fun sbn(pkg: String, id: Int, builder: Notification.Builder) = StatusBarNotification(
        pkg, pkg, id, pkg, id, 1, 1, builder.build(), android.os.Process.myUserHandle(), postTime
    )

    @Test fun testWhitelistMatchesSpecExactly() {
        assertEquals(setOf("cmb.pb", "com.xunmeng.pinduoduo",
            "com.icbc", "com.chinamworld.main", "com.android.bankabc", "com.chinamworld.bocmbci",
            "com.bankcomm.Bankcomm", "com.yitong.mbank.psbc", "com.pingan.paces.ccms", "com.ecitic.bank.mobile",
            "cn.com.spdb.mobilebank.per", "com.cebbank.mobile.cemb", "com.cib.cibmb",
            "cn.com.cmbc.newmbank", "com.cgbchina.xpt",
            "com.taobao.taobao", "com.jingdong.app.mall", "com.tencent.mm",
            "com.eg.android.AlipayGphone", "com.sunyt.testdemo",
            // 12-09 用户确认加入京东金融（只读退款 / 支付待确认两类推送）。
            "com.jd.jrapp"), PackageWhitelist.ALL)
    }

    /** 白名单外一律 null；未列入本阶段的渠道（微信/支付宝/校园）也不产事件。 */
    @Test fun testNonWhitelistedPackagesProduceNothing() {
        assertFalse(PackageWhitelist.isAllowed("")); assertFalse(PackageWhitelist.isAllowed(null))
        for (pkg in listOf("com.android.mms", "com.tencent.mobileqq", "com.example.fake", "cmb.pb.fake", "com.unionpay")) {
            assertFalse(pkg, PackageWhitelist.isAllowed(pkg))
            assertNull(pkg, PackageWhitelist.ecommerceSourceOf(pkg))
            assertNull(pkg, NotificationRouter.route(payload(pkg, text = CMB_TEXT)))
            assertTrue(pkg, CmbParser.parse(payload(pkg, text = CMB_TEXT)).isEmpty())
            assertNull(pkg, EcommerceParser.parse(payload(pkg, text = "恭喜您完成支付")))
        }
        for (pkg in listOf(PackageWhitelist.WECHAT, PackageWhitelist.ALIPAY, PackageWhitelist.NEU_CAMPUS)) {
            assertNull(pkg, NotificationRouter.route(payload(pkg, text = "支付成功 ¥12.00")))
        }
    }

    /** 模拟样本 `您尾号4601的账户扣款人民币10.01元` 解析到分。 */
    @Test fun testCmbSampleParsedToCents() {
        val e = CmbParser.parse(payload(PackageWhitelist.CMB, "招商银行", CMB_TEXT)).single()
        assertEquals("4601", e.cardLast4); assertEquals(1_001L, e.amountCents)
        assertEquals(postTime, e.occurredAt); assertEquals(PackageWhitelist.CMB, e.packageName)
        assertFalse(e.isRepayment); assertEquals("", e.merchantRaw)
    }

    /** 快捷支付无「人民币/¥」前缀样本解析为 100 分 CmbDebit。 */
    @Test fun testCmbQuickPayWithoutRmbPrefixParsedToCents() {
        val quickPay = CmbParser.parse(
            payload(PackageWhitelist.CMB, "招商银行", "您账户4601于12月01日20:46快捷支付1.00元")
        ).single()
        assertEquals("4601", quickPay.cardLast4)
        assertEquals(100L, quickPay.amountCents)
        assertEquals(postTime, quickPay.occurredAt)
        assertFalse(quickPay.isRepayment)
    }

    /** 退款/入账不当支出；金额与尾号不合法时宁可不入账。 */
    @Test fun testCmbRejectsRefundAndMalformed() {
        for (text in listOf("您尾号4601的账户退款人民币10.01元", "您尾号4601的账户扣款人民币10.011元",
            "您的账户扣款人民币10.01元", "您尾号4601的账户扣款人民币0.00元")) {
            assertTrue(text, CmbParser.parse(payload(PackageWhitelist.CMB, text = text)).isEmpty())
        }
    }

    /** 折叠通知（EXTRA_TEXT_LINES）两笔各出一条，1001 与 2000 都不能丢。 */
    @Test fun testFoldedNoticeKeepsBothDebits() {
        val folded = cmb(listOf(CMB_TEXT, CMB_TEXT_20))
        assertEquals("招商银行 $CMB_TEXT $CMB_TEXT_20 [2条]", folded.combinedText)
        assertEquals(listOf(CMB_TEXT, CMB_TEXT_20), folded.textLines)
        val events = NotificationRouter.routeAll(folded)
        assertEquals(listOf(1_001L, 2_000L), events.map { (it as NotifyEvent.CmbDebit).amountCents })
        assertTrue(events.all { it is NotifyEvent.CmbDebit && it.cardLast4 == "4601" })
    }

    /** 真实折叠形态：同 groupKey 子通知各自只有 EXTRA_TEXT，两笔都要出且不重复。 */
    @Test fun testGroupedChildTextsEachProduceOneDebit() {
        val a = notice("k1", CMB_TEXT); val b = notice("k2", CMB_TEXT_20)
        val folded = assemblePayload(a, listOf(a, b), postTime)
        assertEquals(listOf(CMB_TEXT, CMB_TEXT_20), folded.textLines)
        assertEquals(listOf(1_001L, 2_000L), amounts(folded))
        // 汇总通知（自身 text 就是第一笔）回调时不得把第一笔产出两次。
        val summary = notice("k9", CMB_TEXT)
        assertEquals(listOf(1_001L, 2_000L), amounts(assemblePayload(summary, listOf(summary, a, b), postTime)))
    }

    /** 一条带 textLines 多行、一条只带 EXTRA_TEXT：两侧都解析，重复文本只出一次。 */
    @Test fun testLinesAndChildTextBothParsed() {
        val a = notice("k1", lines = listOf(CMB_TEXT, CMB_TEXT_20))
        val b = notice("k2", CMB_TEXT_40); val c = notice("k3", CMB_TEXT) // c 与 a 首行重复
        val folded = assemblePayload(a, listOf(a, b, c), postTime)
        assertEquals(listOf(CMB_TEXT, CMB_TEXT_20, CMB_TEXT_40), folded.textLines)
        assertEquals(listOf(1_001L, 2_000L, 4_000L), amounts(folded))
        assertEquals(3, NotificationRouter.routeAll(folded).size)
    }

    /** groupKey 为 null 绝不合并（否则会读入非白名单通知）；同 groupKey 子通知必须合并。 */
    @Test fun testGroupMergeOnlyForNonNullSameGroup() {
        assertFalse(GroupMergeRules.shouldMerge(null, "k1", null, "k2"))
        assertFalse(GroupMergeRules.shouldMerge("g1", "k1", "g1", "k1"))
        assertTrue(GroupMergeRules.shouldMerge("g1", "k1", "g1", "k2"))
        val self = NotificationNotice(PackageWhitelist.CMB, "k1", null, "招商银行", lines = listOf(CMB_TEXT))
        val outsider = NotificationNotice("com.android.mms", "k2", null, lines = listOf(CMB_TEXT_20))
        val lone = assemblePayload(self, listOf(self, outsider), postTime)
        assertNull(lone.groupKey); assertEquals(listOf(CMB_TEXT), lone.textLines); assertEquals(listOf(1_001L), amounts(lone))
        val a = NotificationNotice(PackageWhitelist.CMB, "k1", "grp", "招商银行")
        val b = NotificationNotice(PackageWhitelist.CMB, "k2", "grp", lines = listOf(CMB_TEXT_20))
        val stranger = NotificationNotice(PackageWhitelist.CMB, "k3", "other", lines = listOf("尾号4601扣款人民币99.00元"))
        assertEquals(listOf(2_000L), amounts(assemblePayload(a, listOf(a, b, stranger), postTime)))
    }

    /** 电商只产无金额信号：merchantHint 由 SignalHints 派生，过期恰为 60 秒。 */
    @Test fun testEcommerceSignalHasNoAmountAndExpiresIn60s() {
        val cases = listOf(
            Triple(PackageWhitelist.PINDUODUO, "拼单已发起提醒", SignalSource.PDD_NOTIF),
            Triple(PackageWhitelist.TAOBAO, "订单已付款成功", SignalSource.TAOBAO_NOTIF),
            Triple(PackageWhitelist.JD, "订单支付成功", SignalSource.JD_NOTIF))
        for ((pkg, text, source) in cases) {
            val event = NotificationRouter.route(payload(pkg, "支付提醒", text))
            assertTrue("$pkg -> $event", event is NotifyEvent.EcommerceSignal)
            val s = (event as NotifyEvent.EcommerceSignal).signal
            assertEquals(source, s.source); assertEquals(pkg, s.packageName); assertEquals(postTime, s.capturedAt)
            assertEquals(TimeWindows.SIGNAL_EXPIRE_MS, s.expiresAt - s.capturedAt)
            assertEquals(60_000L, s.expiresAt - s.capturedAt); assertFalse(s.consumed)
            assertEquals(SignalHints.hintOf(source), s.merchantHint)
        }
        assertEquals(listOf("拼多多", "淘宝", "京东"), listOf(
            SignalSource.PDD_NOTIF, SignalSource.TAOBAO_NOTIF, SignalSource.JD_NOTIF).map { SignalHints.hintOf(it) })
    }

    /** 营销/物流推送不含支付字眼，绝不能污染 pending_signals。 */
    @Test fun testEcommerceMarketingNoticeIgnored() {
        for (text in listOf("您的包裹已发货", "限时优惠券已到账", "物流已更新", "您有红包待领取")) {
            assertNull(text, EcommerceParser.parse(payload(PackageWhitelist.PINDUODUO, text = text)))
            assertNull(text, EcommerceParser.parse(payload(PackageWhitelist.TAOBAO, text = text)))
            assertNull(text, EcommerceParser.parse(payload(PackageWhitelist.JD, text = text)))
        }
    }

    /** 电商信号真落 `pending_signals`；招行扣款真落 `raw_capture_events` 并保留来源包名。 */
    @Test fun testEventsReallyPersisted() = runBlocking {
        LedgerCaptureBridge.install(db)
        assertTrue(LedgerCaptureBridge.isInstalled())
        LedgerCaptureBridge.persist(
            NotificationRouter.route(payload(PackageWhitelist.PINDUODUO, "拼多多", "拼单已发起提醒"))
                as NotifyEvent.EcommerceSignal)
        assertEquals(1, db.pendingSignalDao().count())
        val s = db.pendingSignalDao().findMatchable(postTime - 1, postTime + 1, postTime).single()
        assertEquals(SignalSource.PDD_NOTIF, s.source); assertEquals("拼多多", s.merchantHint)
        assertEquals(60_000L, s.expiresAt - s.capturedAt); assertFalse(s.consumed)
        val excluded = "com.cmbchina.ccd.pluto.cmbActivity"
        assertFalse(PackageWhitelist.isAllowed(excluded))
        assertFalse(PackageWhitelist.isCmb(excluded))
        assertTrue(NotificationRouter.routeAll(cmb(listOf(CMB_TEXT), excluded)).isEmpty())
        assertTrue(CmbParser.parse(cmb(listOf(CMB_TEXT), excluded)).isEmpty())
        val events = NotificationRouter.routeAll(cmb(listOf(CMB_TEXT, CMB_TEXT_20)))
        for (e in events) LedgerCaptureBridge.persist(e)
        assertEquals(2, db.rawCaptureEventDao().count())
        val debits = events.map { it as NotifyEvent.CmbDebit }
        assertEquals(listOf(PackageWhitelist.CMB), debits.map { it.packageName }.distinct())
        assertEquals(listOf(1_001L, 2_000L), debits.map { it.amountCents })
        LedgerCaptureBridge.uninstall(db)
        assertFalse(LedgerCaptureBridge.isInstalled()); assertNull(LedgerCaptureBridge.signalDao())
    }

    /** 真 android 对象走通：构造器派生非空 groupKey，文本经 EXTRA_TEXT 读取。 */
    @Test fun testStatusBarNotificationReadThroughAssembler() {
        val p = NotificationPayloadReader.read(sbn(PackageWhitelist.CMB, 1, builder("招商银行", CMB_TEXT)))
        assertEquals(PackageWhitelist.CMB, p.packageName); assertEquals(postTime, p.postTime)
        assertEquals(listOf(1_001L), amounts(p))
    }

    /** SPEC §2：`active` 里混入非白名单通知时，连它的 extras 都不许读（旧实现会 eager extract）。 */
    @Test fun testNonWhitelistedActiveNoticeNeverRead() {
        val spy = CountingText(CMB_TEXT_20)
        val selfSbn = sbn(PackageWhitelist.CMB, 1, builder("招商银行", CMB_TEXT, "grp"))
        val outsiderSbn = sbn("com.android.mms", 1, builder("短信", spy, "grp"))
        val p = NotificationPayloadReader.read(selfSbn, listOf(selfSbn, outsiderSbn))
        assertEquals(0, spy.reads) // 白名单外通知的正文一次都没被 toString
        assertEquals(listOf(CMB_TEXT), p.textLines); assertEquals(listOf(1_001L), amounts(p))
        // 阳性对照：同组白名单兄弟必须被读到（哨兵计数），两笔都出，且短信哨兵仍为 0。
        val siblingSpy = CountingText(CMB_TEXT_20)
        val sibling = sbn(PackageWhitelist.CMB, 2, builder("招商银行", siblingSpy, "grp"))
        val merged = NotificationPayloadReader.read(selfSbn, listOf(selfSbn, sibling))
        assertTrue("哨兵未生效，用例无鉴别力", siblingSpy.reads > 0)
        assertEquals(listOf(1_001L, 2_000L), amounts(merged)); assertEquals(0, spy.reads)
    }

    @Test fun bankSummaryOnlyIfNoOwnChildAndNoOtherPackageRead() {
        val pkg = "com.icbc"
        val summary = sbn(pkg, 1, builder("工商银行", CMB_TEXT, "g").setGroupSummary(true))
        val child = sbn(pkg, 2, builder("工商银行", CMB_TEXT, "g"))
        val spy = CountingText(CMB_TEXT_20)
        val foreign = sbn("com.chinamworld.main", 3, builder("建设银行", spy, "g"))
        assertNull(NotificationPayloadReader.readBank(summary) { listOf(child, foreign) })
        assertEquals(CMB_TEXT, NotificationPayloadReader.readBank(summary) { listOf(foreign) }?.text)
        assertEquals(CMB_TEXT, NotificationPayloadReader.readBank(child) { error("单条不枚举其他通知") }?.text)
        assertEquals(0, spy.reads)
    }

    @Test fun testNotificationIdentityCacheBlocksRedeliveryWithoutDroppingNewTransactions() {
        val cache = NotificationIdentityCache()
        val text = "您账户4601于12月01日22:23快捷支付1.00元"

        // 1. 同一条带 when 的通知在 61 秒后重投：拦截
        assertTrue(cache.markIfNew(PackageWhitelist.CMB, "0|cmb.pb|101|null|10353", 1_764_600_000_000L, text, nowElapsedMs = 1_000L))
        assertFalse(cache.markIfNew(PackageWhitelist.CMB, "0|cmb.pb|101|null|10353", 1_764_600_000_000L, text, nowElapsedMs = 62_000L))

        // 2. 30 秒后新的真实同额消费（不同 when 或不同 key）：绝不误伤
        assertTrue(cache.markIfNew(PackageWhitelist.CMB, "0|cmb.pb|101|null|10353", 1_764_600_030_000L, text, nowElapsedMs = 31_000L))
        assertTrue(cache.markIfNew(PackageWhitelist.CMB, "0|cmb.pb|102|null|10353", 1_764_600_000_000L, text, nowElapsedMs = 31_000L))

        // 3. when == 0 的特殊情况：仅 3s 内防抖，30s 后放行同金额新消费
        assertTrue(cache.markIfNew(PackageWhitelist.CMB, "0|cmb.pb|103|null|10353", 0L, text, nowElapsedMs = 100_000L))
        assertFalse(cache.markIfNew(PackageWhitelist.CMB, "0|cmb.pb|103|null|10353", 0L, text, nowElapsedMs = 100_500L))
        assertTrue(cache.markIfNew(PackageWhitelist.CMB, "0|cmb.pb|103|null|10353", 0L, text, nowElapsedMs = 130_000L))

        // 4. 摘要不可逆、不含明文
        val digest = NotificationIdentityCache.digestOf(PackageWhitelist.CMB, "k", 1L, text)
        assertEquals(64, digest.length)
        assertFalse(digest.contains("4601"))
    }

    /** `toString()` 被调用即计数的哨兵，用来证明「没读」而不是「读了没用」。 */
    private class CountingText(private val raw: String) : CharSequence {
        var reads = 0
        override val length get() = raw.length
        override fun get(index: Int) = raw[index]
        override fun subSequence(startIndex: Int, endIndex: Int): CharSequence = raw.subSequence(startIndex, endIndex)
        override fun toString() = raw.also { reads++ }
    }

    private companion object {
        const val CMB_TEXT = "您尾号4601的账户扣款人民币10.01元"
        const val CMB_TEXT_20 = "您尾号4601的账户扣款人民币20.00元"
        const val CMB_TEXT_40 = "您尾号4601的账户扣款人民币40.00元"
    }
}
