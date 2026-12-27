package com.quietledger.app.core.engine.wechat

import android.content.Context
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import com.google.android.accessibility.selecttospeak.SelectToSpeakService
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.engine.payment.PayChannel
import com.quietledger.app.core.engine.payment.PaymentIntent
import com.quietledger.app.core.engine.payment.PaymentKind
import com.quietledger.app.core.model.LedgerZone
import com.quietledger.app.feature.capture.LedgerCaptureBridge
import com.quietledger.app.feature.capture.WalletNotificationGuard
import com.quietledger.app.feature.capture.accessibility.AccessibilityNodes
import com.quietledger.app.feature.capture.accessibility.WeChatAccessibilityCoordinator as WeChat
import com.quietledger.app.feature.capture.accessibility.WeChatAccessibilityHandler
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.LocalDateTime

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WeChatRepeatPaymentTest {
    private lateinit var db: AppDatabase
    private val at = LocalDateTime.of(2026, 12, 26, 15, 12).atZone(LedgerZone.current).toInstant().toEpochMilli()
    private val chat = listOf("小林", "聊天訊息", "按住說話")
    private val transfer = listOf("向小林轉賬", "￥1.00", "Weixin Pay")
    private val success = listOf("付款成功", "待 小林 確認收款", "¥1.00", "完成")
    private val packet = listOf("微信紅包", "￥1.00", "Weixin Pay")
    private val row = "转账-转给小林,12月26日15点12分,支出1.00元,按钮。点按两次并按住可长按"
    private val red = "微信红包,12月26日15点12分,支出1.00元,按钮。点按两次并按住可长按"

    @Before fun before() = runBlocking {
        WeChat.clearPendingCheckout()
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java)
            .allowMainThreadQueries().addCallback(AppDatabase.SEED_CALLBACK).build()
        db.accountDao().updateBalance(account().id, 10000, at)
        Unit
    }

    @After fun after() {
        WeChat.clearPendingCheckout()
        db.close()
    }

    private suspend fun account() = db.accountDao().findByAccountKey("WECHAT_BALANCE")!!
    private suspend fun page(texts: List<String>, offset: Long) =
        WeChat.handlePage(db, texts, at + offset, chatTitleHint = "小林")
    private suspend fun checkPayments(n: Int, pending: Int = 0) {
        assertEquals("账单数", n, db.transactionDao().count())
        assertEquals("零钱", 10000L - n * 100L, account().balanceCents)
        assertEquals("待核对", pending, db.transactionDao().reviews().size)
    }
    private suspend fun notify(offset: Long, key: String, kind: PaymentKind = PaymentKind.TRANSFER_OUT) =
        LedgerCaptureBridge.persistPaymentInto(db, PaymentIntent(PayChannel.WECHAT, kind,
            100, "小林", "零钱", at + offset, "com.tencent.mm"), key)

    @Test fun twoCheckoutsSamePersonAndAmountCountTwiceEvenWithRepeatedSuccess() = runBlocking {
        val handler = WeChatAccessibilityHandler()
        suspend fun see(lines: List<String>, ms: Long) = handler.handlePassiveScreen(db, lines, at + ms)
        repeat(2) { i ->
            val base = 3000L * i
            see(transfer, base)
            see(transfer + "使用密码", base + 100)
            see(success, base + 900)
            handler.onWindowStateChanged()
            see(success + "查看账单", base + 1100)
            see(chat, base + 1800)
            checkPayments(i + 1)
        }
    }

    @Test fun sameAmountTransferThenPacketToastAndChatCountExactlyTwice() = runBlocking {
        page(transfer, 0)
        val first = page(success, 900)
        page(chat, 1200)
        page(packet, 2200)
        WeChat.handleToast(db, listOf("已傳送"), at + 3000, "小林")
        page(chat + "恭喜發財", 3200)
        checkPayments(2)
        assertEquals("小林", db.transactionDao().findById(first.txId)!!.merchantRaw)
        assertTrue(db.transactionDao().findBetween(at, at + 4000).any { it.merchantRaw.contains("红包") })
    }

    @Test fun chatReturnOnlyAndSecondFriendMustNotRenameOrConsumeFirstPayment() = runBlocking {
        page(transfer, 0)
        val first = page(chat, 600)
        page(listOf("向小张转账", "￥1.00", "Weixin Pay"), 1300)
        page(chat, 2000)
        checkPayments(2)
        assertEquals("小林", db.transactionDao().findById(first.txId)!!.merchantRaw)
    }

    @Test fun sameRecipientAfterReturningToChatWithoutCheckoutGoesToReviewOnce() = runBlocking {
        page(success, 1000)
        page(success + "查看账单", 1200)
        checkPayments(1)
        page(chat, 1800)
        page(success, 9000)
        page(success + "查看账单", 9100)
        checkPayments(1, 1)
        val held = db.transactionDao().reviews().single()
        assertEquals(1, WalletNotificationGuard.matches(db, held).size)
        assertTrue(WalletNotificationGuard.resolve(db, held.dedupHash, null))
        checkPayments(2)
    }

    @Test fun noticeFirstThenAnotherCheckoutAndDelayedNoticeAreEachMatchedOnlyOnce() = runBlocking {
        page(transfer, 0)
        notify(600, "first")
        page(success, 1000)
        checkPayments(1)
        page(chat, 1400)
        page(transfer, 2000)
        page(success, 3000)
        checkPayments(2)
        notify(10000, "second")
        notify(10000, "second")
        checkPayments(2)
    }

    @Test fun twoIdenticalBillRowsRemainTwoAfterScrollingAndRescan() = runBlocking {
        val handler = WeChatAccessibilityHandler()
        val screen = listOf("支出￥2.00", row, row)
        repeat(2) {
            handler.handleScreen(db, screen, at + 80000, at, false)
            handler.handleScreen(db, screen.take(2), at + 85000, at, true)
            checkPayments(2)
            handler.onWindowStateChanged()
        }
    }

    @Test fun syncCannotCleanUpAnUnmatchedSuccessfulPaymentOrSwapKinds() = runBlocking {
        page(transfer, 0)
        val first = page(success, 900)
        page(packet, 3000)
        val second = page(chat + "恭喜发财", 3900)
        val lines = listOf("转账-转给小林,12月26日15点13分,支出3.00元", red,
            "转账-转给小林,12月26日15点11分,支出2.00元")
        val partial = WeChatBillRowParser.parse(lines, at + 180000).rows
        val matched = WeChat.handleBillRows(db, partial, at + 180000)
        assertEquals(second.txId, matched[1].txId)
        assertEquals("小林", db.transactionDao().findById(first.txId)?.merchantRaw)
        val full = WeChatBillRowParser.parse(listOf(red, row), at + 180000).rows
        val again = WeChat.handleBillRows(db, full, at + 180000)
        assertEquals(listOf(second.txId, first.txId), again.map { it.txId })
        assertEquals(4, db.transactionDao().count())
        assertEquals(9300L, account().balanceCents)
    }

    @Test fun paymentToastRequiresAValidCheckoutAndIsConsumedOnce() = runBlocking {
        WeChat.handleToast(db, listOf("付款成功"), at)
        checkPayments(0)
        page(transfer, 500)
        WeChat.handleToast(db, listOf("付款成功"), at + 1200)
        checkPayments(1)
        page(success, 1550)
        page(chat, 1700)
        page(packet, 2400)
        WeChat.handleToast(db, listOf("付款成功"), at + 3000, "小林")
        WeChat.handleToast(db, listOf("已传送"), at + 3200, "小林")
        page(chat, 3300)
        checkPayments(2)
    }

    @Test fun sameSuccessWithoutTransferTextOnRefreshCannotBecomeAPurchase() = runBlocking {
        val labels = listOf("付款成功", "小林", "￥1.00", "完成")
        page(transfer, 0)
        page(labels, 600)
        page(labels + "查看账单", 900)
        checkPayments(1)
    }

    @Test fun bothNoticeFirstAndHeldSecondNoticeAreConsumedAndCannotDebitAgain() = runBlocking {
        page(transfer, 0)
        notify(300, "n1")
        page(success, 500)
        page(chat, 650)
        page(transfer, 1000)
        notify(1200, "n2")
        page(transfer + "使用密码", 1250)
        page(success, 1400)
        notify(1200, "n2")
        checkPayments(2)
        page(chat, 1800)
        page(packet, 2300)
        notify(2600, "red", PaymentKind.RED_PACKET_OUT)
        WeChat.handleToast(db, listOf("已发送"), at + 2800, "小林")
        checkPayments(3)
    }

    @Test fun newBillResolvesHeldPageButOneRowCannotConfirmTwoPayments() = runBlocking {
        page(success, 400)
        page(chat, 880)
        page(success, 8100)
        val key = db.transactionDao().reviews().single().dedupHash
        val handler = WeChatAccessibilityHandler()
        handler.handleScreen(db, listOf("支出￥1.00", row), at + 71000, at, false)
        checkPayments(1, 1)
        handler.handleScreen(db, listOf("支出￥2.00", row, row), at + 72000, at, true)
        checkPayments(2)
        assertFalse(WalletNotificationGuard.resolve(db, key, null))
        handler.onWindowStateChanged()
        handler.handleScreen(db, listOf("支出￥2.00", row, row), at + 74000, at, false)
        checkPayments(2)
    }

    @Test fun repeatedScanAfterAnUncertainPageWasMergedKeepsOne() = runBlocking {
        val original = page(success, 400)
        page(chat, 880)
        page(success, 8100)
        val key = db.transactionDao().reviews().single().dedupHash
        assertTrue(WalletNotificationGuard.resolve(db, key, original.txId))
        assertFalse(WalletNotificationGuard.resolve(db, key, null))
        repeat(2) { WeChat.handleBillRows(db, WeChatBillRowParser.parse(listOf(row), at + 90000).rows, at + 90000) }
        checkPayments(1)
    }

    @Test fun consecutiveSuccessPagesWithDifferentKindsWithoutCheckoutAreNotMerged() = runBlocking {
        page(success, 0)
        page(listOf("付款成功", "微信红包-小林", "￥1.00", "完成"), 1900)
        checkPayments(2)
    }

    @Test fun distinctCheckoutsWithSameExplicitMinuteSurviveAfterTwoScans() = runBlocking {
        val labels = success + "2026/12/26 15:12"
        repeat(3) { i ->
            val base = i * 4000L
            page(transfer, base)
            page(labels, base + 710)
            page(chat, base + 980)
        }
        checkPayments(3)
        repeat(2) {
            val handler = WeChatAccessibilityHandler()
            handler.handleScreen(db, listOf("支出￥3.00", row, row, row), at + 85000, at, false)
            checkPayments(3)
        }
    }

    @Test fun duplicateLabelsAndMirroredNodesAreOneButSeparateRowsAreTwo() = runBlocking {
        val controller = Robolectric.buildService(SelectToSpeakService::class.java).create()
        try {
            val root = AccessibilityNodeInfo().apply {
                packageName = "com.tencent.mm"
                text = "支出￥2.00"
            }
            fun addNode(y: Int) {
                val node = AccessibilityNodeInfo().apply {
                    text = row.substringBefore(",按钮")
                    contentDescription = row
                    setBoundsInScreen(Rect(0, y, 900, y + 120))
                }
                shadowOf(root).addChild(node)
            }
            val handler = WeChatAccessibilityHandler()
            suspend fun sync(time: Long) {
                val labels = AccessibilityNodes.collectLabelsWithWindowFallback(
                    controller.get(), root, 10, 100, "com.tencent.mm")
                handler.handleScreen(db, labels, time, at, false)
            }
            addNode(310)
            addNode(310)
            addNode(312) // 父子节点位置有少许差异，仍是同一行
            shadowOf(root).addChild(AccessibilityNodeInfo().apply { text = row })
            sync(at + 70000)
            checkPayments(1)
            addNode(490)
            sync(at + 80000)
            checkPayments(2)
            handler.onWindowStateChanged()
            sync(at + 90000)
            checkPayments(2)
        } finally {
            controller.destroy()
        }
    }

    @Test fun racingToastAndChatCanOnlyConsumeTheSamePacketOnce() = runBlocking {
        repeat(3) { i ->
            val base = 2500L * i
            page(packet, base)
            val toast = async { WeChat.handleToast(db, listOf("已发送"), at + base + 901, "小林") }
            val back = async { page(chat + "恭喜发财", base + 902) }
            assertEquals(1, listOf(toast.await(), back.await()).count { it.created })
            checkPayments(i + 1)
        }
    }

    @Test fun cancelExpiredOrCardFundedCheckoutDoesNotChargeTheWallet() = runBlocking {
        page(transfer, 10)
        page(listOf("新增转账说明"), 500)
        WeChat.handleToast(db, listOf("付款成功"), at + 700)
        page(packet, 910)
        WeChat.handleToast(db, listOf("已发送"), at + 16000)
        page(transfer + listOf("付款方式", "招商银行储蓄卡"), 20000)
        WeChat.handleToast(db, listOf("付款成功"), at + 20800)
        page(chat, 21000)
        checkPayments(0)
    }

    @Test fun packetLabelVariantsMustMatchTheSuccessfulPacketWithoutConsumingATransfer() = runBlocking {
        page(transfer, 0)
        val original = page(success, 800)
        page(chat, 1300)
        page(packet, 2000)
        val received = page(chat, 2900)
        listOf("微信红包（单发）", "微信紅包（單發）", "微信红包-发给小林").forEach { title ->
            val rows = WeChatBillRowParser.parse(listOf(red.replace("微信红包", title), row), at + 80000).rows
            val results = WeChat.handleBillRows(db, rows, at + 80000)
            assertEquals(listOf(received.txId, original.txId), results.map { it.txId })
            checkPayments(2)
        }
    }

    @Test fun twoTransfersAcrossMinuteAndPacketWithChatAliasAreThreeCentsEvenAfterRepeatSync() = runBlocking {
        suspend fun oneCent(labels: List<String>, ms: Long) =
            page(labels.map { it.replace("1.00", "0.01") }, ms)
        oneCent(transfer, 51000)
        val older = oneCent(success, 54650)
        page(chat, 55700)
        oneCent(transfer, 59400)
        val newer = oneCent(success, 61932)
        page(chat, 63000)
        oneCent(packet, 69000)
        val sent = WeChat.handleToast(db, listOf("已傳送"), at + 71280, "备注")
        assertEquals(9997L, account().balanceCents)
        val transferBill = row.replace("1.00", "0.01")
        val packetBill = red.replace("微信红包", "微信红包-发给小林")
            .replace("1.00", "0.01").replace("点12分", "点13分")
        val rows = WeChatBillRowParser.parse(listOf(packetBill, transferBill.replace("点12分", "点13分"),
            transferBill), at + 124000).rows
        repeat(2) {
            val matches = WeChat.handleBillRows(db, rows, at + 124000)
            assertEquals(listOf(sent.txId, newer.txId, older.txId), matches.map { it.txId })
            assertFalse(matches.any { it.created })
            assertEquals(3, db.transactionDao().count())
            assertEquals(9997L, account().balanceCents)
            assertEquals("微信红包-发给小林", db.transactionDao().findById(sent.txId)!!.merchantRaw)
        }
    }

    @Test fun packetTitleFromChatCannotHideAnotherPacketOrBeReusedOutsideItsMinute() = runBlocking {
        page(packet, 0)
        val sent = WeChat.handleToast(db, listOf("已傳送"), at + 700, "旧备注")
        val first = red.replace("微信红包", "微信红包-发给小林")
        val second = red.replace("微信红包", "微信红包-发给小李")
        val nextMinute = first.replace("点12分", "点13分")
        val sync = WeChatBillRowParser.parse(listOf(nextMinute, second, first), at + 90000).rows
        repeat(2) {
            val res = WeChat.handleBillRows(db, sync, at + 90000)
            assertFalse(res.first().txId == sent.txId)
            assertTrue(res.drop(1).any { it.txId == sent.txId })
            assertEquals(3, res.map { it.txId }.toSet().size)
            checkPayments(3)
        }
    }

    @Test fun packetChatAliasNeverBlocksTheRealPayeeInEitherNotificationOrder() = runBlocking {
        page(packet, 0)
        notify(300, "pkt-before", PaymentKind.RED_PACKET_OUT)
        WeChat.handleToast(db, listOf("已傳送"), at + 700, "旧备注")
        checkPayments(1)
        page(chat, 1000)
        page(packet, 3500)
        WeChat.handleToast(db, listOf("已傳送"), at + 4200, "旧备注")
        notify(10100, "pkt-after", PaymentKind.RED_PACKET_OUT)
        notify(10100, "pkt-after", PaymentKind.RED_PACKET_OUT)
        checkPayments(2)
        val statement = red.replace("微信红包", "微信红包-发给小林")
        val handler = WeChatAccessibilityHandler()
        repeat(2) {
            handler.handleScreen(db, listOf("支出￥2.00", statement, statement), at + 80000, at, false)
            handler.onWindowStateChanged()
            checkPayments(2)
        }
    }

    @Test fun hintMismatchOnSuccessPageAfterToastMustNotCreateASecondPacket() = runBlocking {
        page(packet, 0)
        WeChat.handleToast(db, listOf("已傳送"), at + 500, "旧备注")
        page(listOf("付款成功", "微信红包-小林", "￥1.00", "完成"), 860)
        page(chat, 1050)
        checkPayments(1)
    }

    @Test fun packetChatHintCannotConsumeAnUnrelatedPurchaseSuccess() = runBlocking {
        page(packet, 0)
        WeChat.handleToast(db, listOf("已傳送"), at + 400, "旧备注")
        page(chat, 800)
        page(listOf("付款成功", "商户名称：文具店", "￥1.00", "完成"), 6500)
        checkPayments(2)
    }

    @Test fun sevenPennyRowsAcrossMidnightMustReserveEachMinutesOwnOriginal() = runBlocking {
        val firstAt = LocalDateTime.of(2025, 10, 8, 23, 47).atZone(LedgerZone.current).toInstant().toEpochMilli()
        val now = firstAt + 36 * 60000
        fun line(time: String, packet: Boolean = false): String =
            (if (packet) "微信红包-发给小林" else "转账-转给小林") + "," + time + ",支出0.05元,按钮。"
        val t47 = "10月8日23点47分"
        val t49 = "10月8日23点49分"
        val t18 = "10月9日0点18分"
        val t19 = "10月9日0点19分"
        val labels = listOf(line(t19, true), line(t19), line(t18), line(t49), line(t49), line(t47, true), line(t47))
        val prior = WeChat.handleBillRows(db, WeChatBillRowParser.parse(labels.takeLast(2), now).rows, now)
        suspend fun capture(t: Long, sheet: List<String>, result: List<String>) {
            WeChat.handlePage(db, sheet.map { it.replace("1.00", "0.05") }, t)
            WeChat.handlePage(db, result.map { it.replace("1.00", "0.05") }, t + 800, chatTitleHint = "小林")
        }
        capture(firstAt + 147400, transfer, success)
        capture(firstAt + 31 * 60000 + 48800, transfer, success)
        capture(firstAt + 32 * 60000 + 2300, transfer, success)
        capture(firstAt + 32 * 60000 + 10600, packet, chat)
        assertEquals(6, db.transactionDao().count())
        val rows = WeChatBillRowParser.parseNodeRows(labels, now).rows
        repeat(2) { i ->
            val results = WeChat.handleBillRows(db, rows, now + i * 1000L)
            assertEquals(7, results.map { it.txId }.toSet().size)
            assertEquals(prior.map { it.txId }, results.takeLast(2).map { it.txId })
            assertEquals(if (i == 0) 1 else 0, results.count { it.created })
            assertEquals(7, db.transactionDao().count())
            assertEquals(9965L, account().balanceCents)
        }
    }

    @Test fun adjacentBillRowsWithOnePixelOverlapRemainSeparate() = runBlocking {
        val service = Robolectric.buildService(SelectToSpeakService::class.java).create()
        try {
            val root = AccessibilityNodeInfo().apply { packageName = "com.tencent.mm" }
            listOf(1157, 1349).forEach { y ->
                shadowOf(root).addChild(AccessibilityNodeInfo().apply {
                    contentDescription = row
                    setBoundsInScreen(Rect(0, y, 1200, y + 193))
                })
            }
            val labels = AccessibilityNodes.collectLabelsWithWindowFallback(service.get(), root, 10, 100, "com.tencent.mm")
            assertEquals(2, WeChatBillRowParser.parseNodeRows(labels, at + 60000).rows.size)
        } finally { service.destroy() }
    }

    @Test fun twoIndexedBillButtonsWithEmptyBoundsAreNotTheSameNode() = runBlocking {
        val service = Robolectric.buildService(SelectToSpeakService::class.java).create()
        try {
            val root = AccessibilityNodeInfo().apply { packageName = "com.tencent.mm" }
            repeat(2) { index ->
                val item = AccessibilityNodeInfo().apply {
                    contentDescription = row
                    text = row.substringBefore(",按钮")
                    isClickable = true
                    collectionItemInfo = AccessibilityNodeInfo.CollectionItemInfo.Builder()
                        .setRowIndex(index).setColumnIndex(0).setRowSpan(1).setColumnSpan(1).build()
                }
                shadowOf(root).addChild(item)
                shadowOf(item).addChild(AccessibilityNodeInfo().apply { text = row })
            }
            val labels = AccessibilityNodes.collectLabelsWithWindowFallback(service.get(), root, 10, 100, "com.tencent.mm")
            assertEquals(2, WeChatBillRowParser.parseNodeRows(labels, at + 60000).rows.size)
        } finally { service.destroy() }
    }

    @Test fun clippedButtonsInSeparateRowsSurviveWhenWeChatKeepsOffscreenItems() = runBlocking {
        val service = Robolectric.buildService(SelectToSpeakService::class.java).create()
        try {
            val root = AccessibilityNodeInfo().apply { packageName = "com.tencent.mm" }
            fun addLine(top: Int, bottom: Int) {
                val holder = AccessibilityNodeInfo()
                shadowOf(root).addChild(holder)
                val item = AccessibilityNodeInfo().apply {
                    contentDescription = row
                    setBoundsInScreen(Rect(0, top, 1200, bottom))
                }
                shadowOf(holder).addChild(item)
                val child = AccessibilityNodeInfo().apply { contentDescription = row }
                shadowOf(item).addChild(child)
            }
            addLine(377, 377)
            addLine(377, 377)
            fun read() = AccessibilityNodes.collectLabelsWithWindowFallback(service.get(), root, 10, 100, "com.tencent.mm")
            val handler = WeChatAccessibilityHandler()
            handler.handleScreen(db, read(), at + 60000, at, false)
            checkPayments(2)
            addLine(377, 550)
            handler.handleScreen(db, read(), at + 63000, at, true)
            checkPayments(3)
            handler.onWindowStateChanged()
            handler.handleScreen(db, read(), at + 67000, at, false)
            checkPayments(3)
        } finally { service.destroy() }
    }
}
