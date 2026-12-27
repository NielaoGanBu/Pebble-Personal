package com.quietledger.app.feature.capture.accessibility

import android.content.Context
import android.content.Intent
import android.view.accessibility.AccessibilityEvent
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.android.accessibility.selecttospeak.SelectToSpeakService
import com.quietledger.app.QuietLedgerApp
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.engine.campus.CampusBillRecord
import com.quietledger.app.core.engine.notify.PackageWhitelist
import com.quietledger.app.core.engine.rpa.RpaConfig
import com.quietledger.app.core.engine.rpa.RpaReason
import com.quietledger.app.core.model.RpaState
import com.quietledger.app.core.model.TxType
import com.quietledger.app.feature.capture.LedgerCaptureBridge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 精简后的双无障碍服务回归测试：
 * 1. 服务 A（[SelectToSpeakService]）生命周期、非白名单包过滤、`preparePatrol` 与 `onUnbind`；
 * 2. 服务 B 纯 Kotlin 协调器（[CampusRpaCoordinator]）脱离真机的状态流转与护栏 2 测试。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BillAccessibilityServicesTest {

    @Test
    fun testPassiveServiceConnectFilterPatrolAndUnbind() {
        val controller = Robolectric.buildService(SelectToSpeakService::class.java).create()
        val service = controller.get()
        callOnServiceConnected(service)
        assertSame(service, SelectToSpeakService.billCurrent)

        val unrelated = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED).apply {
            packageName = "com.example.other"
        }
        service.onAccessibilityEvent(unrelated)

        service.preparePatrol(timeoutMs = 5_000L) {}
        assertNotNull(service.onPatrolFinished)

        service.onUnbind(Intent())
        assertNull(SelectToSpeakService.billCurrent)
        assertNull(service.onPatrolFinished)
        controller.destroy()
    }

    @Test
    fun testCampusRpaCoordinatorDrivesStateAndAbortsOnBackWithoutDevice() {
        var finished: CampusRpaCoordinator.PatrolResult? = null
        var launched = false
        var activeRootPkg: String? = "com.quietledger.app"
        val coordinator = CampusRpaCoordinator(object : CampusRpaCoordinator.Host {
            override fun nowElapsedMs(): Long = 1_000L
            override fun schedule(delayMs: Long, block: () -> Unit) = Unit
            override fun cancelScheduled() = Unit
            override fun launchTarget(): Boolean {
                launched = true
                return true
            }
            override fun readActiveRootPackage(): String? = activeRootPkg
            override fun readActiveTexts(): List<String> = emptyList()
            override fun tryClick(texts: List<String>): Boolean = false
            override fun scrollDown(fraction: Float) = Unit
            override fun performBack() = Unit
            override fun notifyUser(message: String) = Unit
            override fun flushRecords(
                records: List<CampusBillRecord>,
                reasonCode: String,
                onDone: (CampusRpaCoordinator.PatrolResult) -> Unit,
            ) {
                onDone(CampusRpaCoordinator.PatrolResult(reasonCode, 0, 0, records.size))
            }
        })
        coordinator.onPatrolFinished = { finished = it }

        assertTrue(coordinator.startPatrol())
        assertTrue(launched)
        assertEquals(RpaState.LAUNCHING, coordinator.currentState)

        activeRootPkg = RpaConfig.TARGET_PACKAGE
        coordinator.onAccessibilityEvent(
            packageName = RpaConfig.TARGET_PACKAGE,
            isWindowStateChanged = true,
            rootPackage = RpaConfig.TARGET_PACKAGE,
            texts = listOf("智慧东大"),
        )
        assertEquals(RpaState.NAVIGATING_TO_ENTRY, coordinator.currentState)

        coordinator.onBackKeyPressed()
        assertFalse(coordinator.isRunning)
        assertEquals(RpaReason.USER_LEFT.code, finished?.reason)
    }

    @Test
    fun testCampusRpaCoordinatorScrapesSmallNodeCountDecemberPageAndSkipsToBillsWhenAlreadyOpen() {
        var finished: CampusRpaCoordinator.PatrolResult? = null
        var elapsed = 1_000L
        var seq = 0L
        data class ScheduledTask(val fireAt: Long, val id: Long, val block: () -> Unit)
        val queue = java.util.PriorityQueue<ScheduledTask>(
            compareBy<ScheduledTask> { it.fireAt }.thenBy { it.id }
        )
        // 模拟列表节点（仅 8 个文本节点 < 20，且 App 已直接停留在交易明细页）
        val dec1Texts = listOf(
            "交易明细",
            "12月",
            "筛选",
            "受网络延迟或系统同步时效影响，交易明细可能短暂延迟显示，实际消费以账户实际扣款为准。",
            "餐费支出-星禾食堂甲档",
            "创建时间: 2024-12-01 17:41:00\n支付时间: 2024-12-01 17:41:00",
            "-18.75元",
        )
        val coordinator = CampusRpaCoordinator(object : CampusRpaCoordinator.Host {
            override fun nowElapsedMs(): Long = elapsed
            override fun schedule(delayMs: Long, block: () -> Unit) {
                queue.add(ScheduledTask(elapsed + delayMs, seq++, block))
            }
            override fun cancelScheduled() = queue.clear()
            override fun launchTarget(): Boolean = true
            override fun readActiveRootPackage(): String = RpaConfig.TARGET_PACKAGE
            override fun readActiveTexts(): List<String> = dec1Texts
            override fun tryClick(texts: List<String>): Boolean = false
            override fun scrollDown(fraction: Float) = Unit
            override fun performBack() = Unit
            override fun notifyUser(message: String) = Unit
            override fun flushRecords(
                records: List<CampusBillRecord>,
                reasonCode: String,
                onDone: (CampusRpaCoordinator.PatrolResult) -> Unit,
            ) {
                onDone(CampusRpaCoordinator.PatrolResult(reasonCode, records.size, 0, records.size))
            }
        })
        coordinator.onPatrolFinished = { finished = it }

        assertTrue(coordinator.startPatrol())
        // 按调度时间顺序推进虚拟时钟，模拟完成首屏与翻页采集后自动结束
        var guard = 0
        while (queue.isNotEmpty() && coordinator.isRunning && guard++ < 80) {
            val next = queue.poll() ?: break
            elapsed = maxOf(elapsed, next.fireAt)
            next.block.invoke()
        }
        assertFalse(coordinator.isRunning)
        assertNotNull(finished)
        assertEquals(1, finished?.scraped)
        assertEquals(RpaReason.COMPLETED.code, finished?.reason)
    }

    @Test
    fun testBillListOnlyScrapesDuringActiveSyncWhilePassiveWeChatRedPacketAndTransferStillWork() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .addCallback(AppDatabase.SEED_CALLBACK)
            .build()
        val rules = context.assets.open(QuietLedgerApp.RULES_ASSET).bufferedReader().use { it.readText() }
        LedgerCaptureBridge.install(db)
        LedgerCaptureBridge.installRules(rules)
        WeChatAccessibilityCoordinator.clearPendingCheckout()
        kotlinx.coroutines.runBlocking {
            db.accountDao().findByAccountKey("WECHAT_BALANCE")?.let {
                db.accountDao().setEnabled(it.id, true)
                db.accountDao().updateBalance(it.id, 100_000L, 1L)
            }
            db.accountDao().findByAccountKey("ALIPAY_BALANCE")?.let {
                db.accountDao().setEnabled(it.id, true)
                db.accountDao().updateBalance(it.id, 100_000L, 1L)
            }
        }

        val controller = Robolectric.buildService(SelectToSpeakService::class.java).create()
        val service = controller.get()
        callOnServiceConnected(service)
        try {
            val now = 1_797_515_000_000L
            val wechatBillTexts = listOf(
                "账单",
                "全部交易",
                "京东,12月17日11点51分,支出16.00元,按钮。点按两次并按住可长按",
                "美团,12月17日12点2分,支出12.00元,按钮。点按两次并按住可长按",
            )
            val wechatAnnualReportTexts = listOf(
                "年度賬單",
                "月賬單",
                "共支出404筆，合計",
                "¥12,560.32",
                "消費支出",
                "¥11,732.00",
                "轉賬",
                "¥827.92",
            )
            val alipayBillTexts = listOf(
                "2026年12月",
                "全部",
                "瑞幸咖啡，-15.00元，付款成功，餐饮美食，支付宝余额，12-17 10:00",
            )

            fun awaitWeChat(texts: List<String>, ts: Long) {
                val latch = java.util.concurrent.CountDownLatch(1)
                service.handleWeChatTexts(db, null, texts, isScrolled = false, now = ts) { latch.countDown() }
                assertTrue("等待微信处理超时", latch.await(5, java.util.concurrent.TimeUnit.SECONDS))
            }

            fun awaitAlipay(texts: List<String>, ts: Long) {
                val latch = java.util.concurrent.CountDownLatch(1)
                service.handleAlipayTexts(db, texts, isScrolled = false, now = ts) { latch.countDown() }
                assertTrue("等待支付宝处理超时", latch.await(5, java.util.concurrent.TimeUnit.SECONDS))
            }

            // 1. 非同步期间：打开微信账单列表、微信年度账单、支付宝账单列表，一律不抓节点树入库
            awaitWeChat(wechatBillTexts, now)
            awaitWeChat(wechatAnnualReportTexts, now + 1_000L)
            awaitAlipay(alipayBillTexts, now + 2_000L)
            kotlinx.coroutines.runBlocking {
                assertEquals("非同步期不得抓取账单列表与年报", 0, db.transactionDao().count())
            }

            // 2. 非同步期间：平时聊天、微信发红包收银台+返回聊天窗落闸、以及收款成功页仍正常工作
            awaitWeChat(listOf("张三", "按住说话", "发送"), now + 3_000L)
            awaitWeChat(listOf("微信红包", "￥10.00", "Weixin Pay"), now + 4_000L)
            awaitWeChat(listOf("聊天信息", "微信红包", "恭喜发财，大吉大利"), now + 5_000L)
            awaitWeChat(listOf("已收款", "¥66.00", "转账人：李四"), now + 6_000L)
            val passiveRows = kotlinx.coroutines.runBlocking { db.transactionDao().findBetween(0L, Long.MAX_VALUE) }
            assertEquals("平时红包与转账必须正常实时记账", 2, passiveRows.size)
            assertTrue(passiveRows.any { it.type == TxType.EXPENSE && it.amountCents == 1_000L && it.merchantRaw == "微信红包-张三" })
            assertTrue(passiveRows.any { it.type == TxType.INCOME && it.amountCents == 6_600L && it.merchantRaw == "李四" })

            // 3. 主动点击微信同步期间：年度账单仍被第二道保险拦截；模拟微信账单列表正常抓入
            service.preparePatrol(timeoutMs = 10_000L, expectedForegroundPackage = PackageWhitelist.WECHAT) {}
            awaitWeChat(wechatAnnualReportTexts, now + 7_000L)
            kotlinx.coroutines.runBlocking {
                assertEquals("同步窗口内翻到年度账单仍不得入库", 2, db.transactionDao().count())
            }
            awaitWeChat(wechatBillTexts, now + 8_000L)
            kotlinx.coroutines.runBlocking {
                assertEquals("主动同步模拟微信账单列表必须正常入库", 4, db.transactionDao().count())
            }

            // 4. 主动点击支付宝同步期间：支付宝账单正常抓入
            service.preparePatrol(timeoutMs = 10_000L, expectedForegroundPackage = PackageWhitelist.ALIPAY) {}
            awaitAlipay(alipayBillTexts, now + 9_000L)
            kotlinx.coroutines.runBlocking {
                assertEquals("主动同步支付宝账单必须正常入库", 5, db.transactionDao().count())
            }
        } finally {
            service.onUnbind(Intent())
            controller.destroy()
            WeChatAccessibilityCoordinator.clearPendingCheckout()
            LedgerCaptureBridge.uninstall(db)
            db.close()
        }
    }

    @Test fun alipayDeduplicatesTextAndDescriptionButKeepsTwoDifferentRows() {
        val controller = Robolectric.buildService(SelectToSpeakService::class.java).create()
        try {
            val label = "秋水文具，-1.00元，余额，日用，，12-17 10:00"
            val root = android.view.accessibility.AccessibilityNodeInfo.obtain().apply {
                packageName = PackageWhitelist.ALIPAY
            }
            for (top in listOf(100, 100, 204)) {
                val row = android.view.accessibility.AccessibilityNodeInfo.obtain().apply {
                    text = label
                    contentDescription = label
                    setBoundsInScreen(android.graphics.Rect(0, top, 400, top + 100))
                }
                org.robolectric.Shadows.shadowOf(root).addChild(row)
            }
            val labels = AccessibilityNodes.collectLabelsWithWindowFallback(controller.get(), root, 10, 40, PackageWhitelist.ALIPAY)
            assertEquals(listOf(label, label), labels)
        } finally {
            controller.destroy()
        }
    }

    private fun callOnServiceConnected(service: Any) {
        val m = service.javaClass.getDeclaredMethod("onServiceConnected")
        m.isAccessible = true
        m.invoke(service)
    }
}
