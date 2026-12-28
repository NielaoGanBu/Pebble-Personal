package com.quietledger.app.feature.capture.accessibility

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.quietledger.app.QuietLedgerApp
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.database.entity.AccountEntity
import com.quietledger.app.core.engine.cmb.CmbBillRow
import com.quietledger.app.core.engine.cmb.CmbQueryMatcher.Verified
import com.quietledger.app.core.engine.cmb.CmbQueryParser
import com.quietledger.app.core.engine.notify.PackageWhitelist
import com.quietledger.app.core.model.AccountKind
import com.quietledger.app.core.model.AccountType
import com.quietledger.app.core.model.LedgerZone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.LocalDateTime

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [34], application = android.app.Application::class)
class CmbAccessibilityPatrolTest {
    @get:Rule val tmp = TemporaryFolder()
    private val now = LocalDateTime.of(2026, 12, 26, 18, 0).atZone(LedgerZone.current).toInstant().toEpochMilli()
    private val pkg = PackageWhitelist.CMB
    private val one = "招商银行一卡通(1234)"
    private val two = "招商银行一卡通(II类)(5678)"
    private val notification = listOf("动账通知", "快捷支付扣款", "12-26 12:16", "支付金额", "￥", "18.31",
        "交易账户", "尾号1234", "交易备注", "支付宝-京东支付-匿名商户", "已加载全部")
    private val rows = listOf("网联协议支付", "余额:0.00", "-18.31", "2026-12-26",
        "朝朝宝赎回", "余额:18.31", "+18.31", "2026-12-26")
    private val detail = listOf("交易详情", "-￥18.31", "余额 ￥0.00", "交易卡号", "****1234",
        "交易时间", "2026-12-26 12:16:15", "交易币种", "人民币(￥)", "银行交易类型", "网联协议支付", "备注", "匿名商户")
    private val other = listOf("账户结息", "余额:100.00", "+0.19", "2026-12-21")
    private val interest = listOf("交易详情", "+￥0.19", "交易卡号", "****5678", "交易时间", "2026-12-21 03:25:40",
        "交易币种", "人民币(￥)", "银行交易类型", "账户结息")

    private fun page(labels: List<String>) = CmbScreen(pkg, labels.map {
        CmbScreen.Node(it, .87f, if (it.startsWith("消息") || it == "动账通知") .08f else .48f)
    })

    private inner class Bank : CmbAccessibilityPatrol.Driver {
        var screen = "home"
        var active = one
        var selectedRange = "最近一周"
        var lastRows = rows
        var otherRows = other
        var messages = notification
        var detailByIndex = emptyMap<Int, List<String>>()
        var secondDetail = interest
        var clickedIndex = -1
        var cache: CmbQueryCache? = null
        var commit: suspend (List<CmbBillRow>) -> CmbBillWriter.Outcome = { CmbBillWriter.Outcome(inserted = it.size) }
        var allDetails = detail
        var noMessages = false
        var headerHidden = false
        var scrolled = false
        var refreshes = 0
        override fun refresh(page: CmbScreen): Boolean {
            refreshes++
            return true
        }
        var login = 0
        var change: (String, CmbScreen) -> CmbScreen = { _, p -> p }
        var beforeSave = false
        var saves = 0
        var written = listOf<CmbBillRow>()
        val actions = mutableListOf<String>()
        val actionTimes = mutableListOf<Long>()
        var elapsed = 0L
        override fun uptimeMillis() = elapsed
        override suspend fun pause(ms: Long) { elapsed += ms }
        private fun record(action: String) {
            actions += action
            actionTimes += elapsed
        }
        override fun read(): CmbScreen {
            if (login-- > 0) return CmbScreen("com.android.systemui")
            val labels = when (screen) {
                "home" -> listOf("账户总览按钮", "收支明细按钮", "全部按钮") +
                    if (noMessages) emptyList() else listOf("消息,有1条未读消息，按钮")
                "center" -> listOf("消息", "一键已读", "动账通知", "待办")
                "messages" -> messages
                "all" -> listOf("全部", "交易查询按钮", "交易查询", "转账", "通知收款人")
                "list" -> listOf("交易查询", selectedRange, "银行卡", active, "子账户", "人民币 活期结算户01") +
                    if (active == one) lastRows else otherRows
                "detail" -> if (active == one) detailByIndex[clickedIndex] ?: allDetails else secondDetail
                "cards" -> listOf("交易查询", "选择银行卡", "选项 1 卡片名称 招商银行一卡通 卡片尾号1234",
                    "选项 2 卡片名称 招商银行一卡通(II类) 卡片尾号5678")
                "range" -> listOf("最近一周", "最近一月", "最近三月")
                else -> error(screen)
            }
            val data = page(labels)
            if (screen == "list" && headerHidden && scrolled) {
                return CmbScreen(pkg, data.nodes.map { if (it.text == active) it.copy(visible = false, y = 0f) else it })
            }
            return change(screen, data)
        }
        override fun click(screen: CmbScreen, index: Int): Boolean {
            val label = screen.nodes[index].label
            record(label)
            this.screen = when {
                label.startsWith("消息") -> "center"
                label == "动账通知" -> "messages"
                label == "全部" -> "all"
                label == "交易查询" -> "list"
                label in listOf(one, two) -> "cards"
                label.startsWith("选项 2") -> { active = two; "list" }
                screen.query?.rows?.any { it.node == index } == true -> {
                    clickedIndex = requireNotNull(screen.query).rows.indexOfFirst { it.node == index }
                    "detail"
                }
                label == "最近一周" -> "range"
                label == "最近一月" -> { selectedRange = label; "list" }
                else -> error("unexpected click $label")
            }
            return true
        }
        override fun back(screen: CmbScreen): Boolean {
            this.screen = when (this.screen) {
                "center" -> "home"
                "all" -> { beforeSave = true; "home" }
                "detail" -> { scrolled = true; "list" }
                "list" -> "all"
                "messages" -> "center"
                else -> error("unexpected back")
            }
            record("back")
            return true
        }
        override fun scroll(screen: CmbScreen, down: Boolean): Boolean {
            scrolled = down
            record("scroll")
            return true
        }
        fun sync(cards: List<String> = listOf("1234"), deep: Boolean = false,
            trace: SyncTrace = SyncTrace("test", null)) = runBlocking {
            CmbAccessibilityPatrol(this@Bank, cards, deep, now, trace, cache).run(10_000L) {
                assertTrue(beforeSave)
                assertEquals("home", screen)
                saves++
                written = it
                commit(it)
            }
        }
    }

    private fun Bank.foreignCharge() = apply {
        lastRows = listOf("境外线上消费", "余额:0.00", "-18.31", "2026-12-26")
        allDetails = detail.map { it.replace("网联协议支付", "境外线上消费") }
        messages = listOf("动账通知", "境外消费扣款", "12-26 12:16", "扣款金额", "￥18.31",
            "交易账户", "尾号1234", "授权时间", "12月24日18:29", "交易备注", "通知短名…", "已加载全部")
    }

    @Test fun queryFirstWithoutMessagesForNormalAndDeepSync() {
        for (deep in listOf(false, true)) {
            val bank = Bank()
            assertEquals(2, bank.sync(listOf("1234", "5678"), deep).inserted)
            assertEquals(listOf("全部", "交易查询"), bank.actions.take(2))
            assertFalse(bank.actions.any { it.startsWith("消息") || it == "动账通知" })
        }
    }

    @Test fun afterFingerprintWaitsForActualRowsEvenWhenAnEmptyCardOrAnAmountIsVisible() {
        val bank = Bank()
        var start = -1L
        bank.change = { stage, screen ->
            if (stage != "list") screen else {
                if (start < 0) start = bank.elapsed
                val header = screen.texts.dropLast(rows.size)
                when (bank.elapsed - start) {
                    in 0L..999L -> CmbScreen(pkg, awaitingUser = true)
                    in 1000L..1999L -> page(listOf("交易查询", "余额:100.00", "+18.31"))
                    in 2000L..3499L -> page(header + "暂无交易记录")
                    in 3500L..4499L -> page(screen.texts + "加载中")
                    else -> screen
                }
            }
        }
        val result = bank.sync()
        assertEquals(result.message, 1, result.inserted)
        assertTrue(bank.actionTimes.none { it in start until start + 4_500L })
        assertEquals(listOf("全部", "交易查询", "-18.31"), bank.actions.take(3))
        assertEquals(0, bank.refreshes)
    }

    @Test fun fingerprintThenEmptyQueryCannotUnlockNavigationOrPublishCache() {
        val bank = cached()
        var seen = false
        bank.change = { stage, screen ->
            if (stage != "list") screen else if (!seen) {
                seen = true
                CmbScreen(pkg, awaitingUser = true)
            } else page(screen.texts.dropLast(rows.size) + "暂无交易记录")
        }
        val result = bank.sync()
        assertTrue(result.stayOnScreen && result.message.contains("8 秒"))
        assertEquals(listOf("全部", "交易查询"), bank.actions)
        assertEquals(0, bank.saves)
        assertTrue(tmp.root.listFiles()!!.isEmpty())
    }

    @Test fun onlyMissingForeignAuthorizationOpensMessagesAfterAllEnabledCards() {
        val bank = Bank().foreignCharge()
        bank.allDetails = bank.allDetails.dropLast(2)
        assertEquals(2, bank.sync(listOf("1234", "5678")).inserted)
        assertEquals(1, bank.actions.count { it == "动账通知" })
        assertTrue(bank.actions.indexOf("动账通知") > bank.actions.indexOf("+0.19"))
        val charge = bank.written.single { !it.isCredit }
        assertEquals("境外线上消费", charge.merchantRaw)
        assertEquals(LocalDateTime.of(2026, 12, 24, 18, 29).atZone(LedgerZone.current).toInstant().toEpochMilli(),
            charge.occurredAt)
        assertTrue(charge.bankTime > charge.occurredAt)
    }

    @Test fun foreignTimeInDetailAvoidsMessagesAndUsesActualTime() {
        for (label in listOf("12月24日18:29", "2026-12-24 18:29:00")) {
            val bank = Bank().foreignCharge().apply { allDetails = allDetails + listOf("授权时间", label) }
            assertEquals(1, bank.sync().inserted)
            assertFalse("动账通知" in bank.actions)
            assertEquals(LocalDateTime.of(2026, 12, 24, 18, 29).atZone(LedgerZone.current).toInstant().toEpochMilli(),
                bank.written.single().occurredAt)
        }
    }

    @Test fun noMessageLookupForBlankMerchantCrossBorderFeeOrForeignRefund() {
        for (kind in listOf("网联协议支付", "跨境汇款手续费", "境外线上消费退款")) {
            val bank = Bank().apply {
                lastRows = rows.take(4).map { it.replace("网联协议支付", kind) }
                allDetails = detail.dropLast(2).map { it.replace("网联协议支付", kind) }
                if ("退款" in kind) {
                    lastRows = lastRows.map { it.replace("-18.31", "+18.31") }
                    allDetails = allDetails.map { it.replace("-￥18.31", "+￥18.31") }
                }
            }
            assertEquals(kind, 1, bank.sync().inserted)
            assertFalse(kind, "动账通知" in bank.actions)
            if (kind == "网联协议支付") assertTrue(bank.written.single().needsManualReview)
            if ("退款" in kind) assertTrue("退款" in bank.written.single().merchantRaw)
        }
    }

    @Test fun queriesBothEnabledCardsIncludingInterestAndFiltersSweeps() {
        val bank = Bank()
        val result = bank.sync(listOf("5678", "1234"))
        assertEquals(result.message, 2, result.inserted)
        assertEquals(1, bank.saves)
        assertEquals(listOf(19L, 1831L), bank.written.map { it.amountCents })
        assertEquals("账户结息", bank.written.first().merchantRaw)
        assertEquals("匿名商户", bank.written.last().merchantRaw)
        assertEquals(setOf("5678", "1234"), bank.written.map { it.cardLast4 }.toSet())
    }

    @Test fun onlyEnabledCardIsQueriedAndFirstCardMayBeDisabled() {
        val bank = Bank()
        assertEquals(1, bank.sync(listOf("5678")).inserted)
        assertEquals("5678", bank.written.single().cardLast4)
        assertFalse("-18.31" in bank.actions)
    }

    @Test fun coldSyncUsesFullMerchantFromDetailInsteadOfShortMessage() {
        val bank = Bank().apply { allDetails = detail.dropLast(1) + "匿名商户完整门店名" }
        assertEquals(1, bank.sync().inserted)
        assertEquals("匿名商户完整门店名", bank.written.single().merchantRaw)
        assertTrue("-18.31" in bank.actions && "动账通知" !in bank.actions)
    }

    @Test fun noNotificationEntryStillUsesFullTransactions() {
        val bank = Bank().apply { noMessages = true }
        assertEquals(1, bank.sync().inserted)
        assertTrue("-18.31" in bank.actions)
    }

    @Test fun deepReadsMonthAndNormalDoesNotRequestIt() {
        val bank = Bank().apply {
            lastRows = rows.map { it.replace("12-26", "12-12") }
            allDetails = detail.map { it.replace("12-26", "12-12") }
        }
        assertEquals(0, bank.sync().inserted)
        assertFalse("最近一月" in bank.actions)
        assertEquals(1, bank.sync(deep = true).inserted)
        assertTrue("最近一月" in bank.actions)
    }

    @Test fun fingerprintOverlayWaitsButNeverReceivesAnAction() {
        val bank = Bank().apply { login = 3 }
        assertEquals(1, bank.sync().inserted)
        assertEquals("全部", bank.actions.first())
    }

    @Test fun sharingWarningByTextOrActivityImmediatelyStopsBeforeMoreActions() {
        for (label in listOf("检测到您正在共享/录制屏幕", "cmb.pb.ScreenShareWaringActivity",
            "cmb.pb.ScreenShareWarningActivity", "检测到您正在使用系统屏幕录制或其他APP触发屏幕共享功能")) {
            val bank = Bank()
            bank.change = { stage, p -> if (stage == "detail") page(listOf(label)) else p }
            val result = bank.sync()
            assertTrue(result.message.contains("安全提示"))
            assertTrue(result.stayOnScreen)
            assertEquals("-18.31", bank.actions.last())
            assertEquals(0, bank.saves)
        }
    }

    @Test fun unavailableOrDuplicatedCardSuffixNeverChoosesDefault() {
        for (list in listOf(listOf("1234", "1234"), listOf(""), listOf("1234", "9999"))) {
            val bank = Bank()
            assertEquals(0, bank.sync(list).inserted)
            assertEquals(0, bank.saves)
        }
    }

    @Test fun interruptedOnSecondCardDiscardsFirstCardToo() {
        val bank = Bank()
        bank.change = { stage, p -> if (stage == "cards") CmbScreen(null, block = CmbScreen.Block.INTERRUPTED) else p }
        assertTrue(bank.sync(listOf("1234", "5678")).stayOnScreen)
        assertEquals(0, bank.saves)
    }

    @Test fun leavingForLauncherOrAnotherAppNeverFollowsOrWrites() {
        for (other in listOf("com.miui.home", "com.tencent.mm", "com.quietledger.app")) {
            val bank = Bank()
            bank.change = { stage, p -> if (stage == "list") CmbScreen(other) else p }
            assertTrue(bank.sync().stayOnScreen)
            assertEquals("交易查询", bank.actions.last())
            assertEquals(0, bank.saves)
        }
    }

    @Test fun cancellationIsNotRetriedOrReportedAsSuccess() {
        val bank = Bank()
        bank.change = { stage, p -> if (stage == "detail") throw CancellationException("cancelled") else p }
        assertThrows(CancellationException::class.java) { bank.sync() }
        assertEquals(0, bank.saves)
    }

    @Test fun noPostingWhenDetailMismatchOrListMissingDate() {
        val bank = Bank().apply { allDetails = detail.map { it.replace("****1234", "****5555") } }
        assertTrue(bank.sync().message.contains("不一致"))
        assertEquals(0, bank.saves)
        val torn = Bank().apply { lastRows = rows.dropLast(1) }
        assertTrue(torn.sync().message.contains("信息不全"))
        assertEquals(0, torn.saves)
    }

    @Test fun refreshesTitleOnlyWebViewsAndWaitsForActualRows() {
        val bank = Bank().foreignCharge()
        bank.change = { stage, p -> when {
            stage == "messages" && bank.refreshes == 1 -> page(listOf("返回，按钮", "动账通知", "消息"))
            stage == "list" && bank.refreshes == 0 -> page(listOf("返回，按钮", "交易查询", "消息"))
            else -> p
        } }
        assertEquals(1, bank.sync().inserted)
        assertEquals(2, bank.refreshes)
        assertEquals(1, bank.saves)
    }

    @Test fun returnsToCardPickerWithoutRelaunchingQueryAfterScrolling() {
        val bank = Bank().apply { headerHidden = true }
        assertEquals(2, bank.sync(listOf("1234", "5678")).inserted)
        assertEquals(1, bank.actions.count { it == "交易查询" })
        assertEquals(1, bank.actions.count { it == "scroll" })
    }

    @Test fun noZeroSuccessWhenPageIsUnavailable() {
        val bank = Bank()
        bank.change = { stage, p -> if (stage == "list") page(listOf("交易查询", "网络异常")) else p }
        assertTrue(bank.sync().message.contains("未能读取"))
        assertEquals(0, bank.saves)
    }

    @Test fun explicitEmptyQueryAndNoPost() {
        val bank = Bank().apply { lastRows = listOf("暂无交易记录") }
        assertTrue(bank.sync().message.contains("核对 0 笔"))
        assertEquals(0, bank.saves)
    }

    @Test fun diagnosticJournalDescribesNavigationWithoutRawFieldsOrCard() {
        val dir = tmp.newFolder()
        val journal = SyncJournal(dir)
        val bank = Bank()
        assertEquals(1, bank.sync(trace = SyncTrace("cmb_nodes", journal)).inserted)
        assertTrue(journal.closeAndWait())
        val events = dir.listFiles()!!.single().readText()
        assertTrue("complete" in events && "detail" in events && "query_ready" in events && "msgEnter" !in events)
        assertFalse("匿名商户" in events || "尾号1234" in events || "18.31" in events || "一卡通" in events)
    }

    private fun cached(id: Long = 1L) = Bank().apply {
        cache = CmbQueryCache(tmp.root, mapOf("1234" to id, "5678" to 2L))
    }

    private fun payment(value: String, day: Int) =
        listOf("网联协议支付", "余额:0.00", "-$value", "2026-12-$day")

    private fun receipt(value: String, day: Int, at: String = "12:16:15") = detail.map {
        it.replace("18.31", value).replace("26 12:16:15", "$day $at")
    }

    @Test fun unchangedBatchAfterRestartReadsBothCurrentListsAndKeepsEveryFingerprint() {
        val cards = listOf("1234", "5678")
        val initial = cached()
        assertEquals(2, initial.sync(cards).inserted)
        assertFalse("动账通知" in initial.actions)
        assertTrue("+0.19" in initial.actions)
        val next = cached()
        assertEquals(2, next.sync(cards).inserted)
        assertEquals(initial.written, next.written)
        assertTrue("交易查询" in next.actions && next.actions.any { it.startsWith("选项 2") })
        assertTrue(next.actions.none { it in setOf("动账通知", "-18.31", "+0.19", "scroll") })
        val raw = tmp.root.listFiles()!!.single().readText()
        assertFalse("18.31" in raw || "1234)" in raw || "交易备注" in raw || "余额:" in raw)
    }

    @Test fun cacheRetainsThePaymentChannelAndDoesNotStoreTheWholeMemo() {
        val first = cached().apply { allDetails = detail.map { it.replace("匿名商户", "财付通-微信支付-匿名商户") } }
        assertEquals(1, first.sync().inserted)
        val debit = first.written.single()
        assertEquals("匿名商户", debit.merchantRaw)
        assertEquals(CmbQueryParser.Channel.WECHAT, debit.channel)
        val next = cached()
        assertEquals(1, next.sync().inserted)
        assertEquals(debit, next.written.single())
        assertFalse("-18.31" in next.actions)
        assertFalse("财付通-微信支付" in tmp.root.listFiles()!!.single().readText())
    }

    private fun seedLegacyNoticeOnly(bank: Bank) {
        bank.screen = "list"
        val row = requireNotNull(bank.read().query).rows.first()
        bank.screen = "home"
        val today = LedgerZone.localDateOf(now)
        val evidence = CmbQueryParser.messages(bank.messages, today).single()
        requireNotNull(bank.cache).publish(today, today, listOf(Verified(row, evidence, fromDetail = false)),
            SyncTrace("test", null))
    }

    @Test fun legacyNoticeOnlyRequiresDetailAndEmptyBankCannotReplayCachedRows() {
        seedLegacyNoticeOnly(cached())
        val deleted = cached().apply { allDetails = detail.map { it.replace("匿名商户", "详细商户") } }
        assertEquals(1, deleted.sync().inserted)
        assertTrue("-18.31" in deleted.actions)
        assertEquals("详细商户", deleted.written.single().merchantRaw)
        val empty = cached().apply { lastRows = listOf("暂无交易记录") }
        assertEquals(0, empty.sync().inserted)
        assertEquals(0, empty.saves)
    }

    @Test fun previousAuthorizationNeedsExactPostingMinuteAndNeverReplacesDetailMerchant() {
        seedLegacyNoticeOnly(cached().foreignCharge())
        val same = cached().foreignCharge()
        assertEquals(1, same.sync().inserted)
        assertTrue("-18.31" in same.actions && "动账通知" !in same.actions)
        val original = same.written.single()
        assertEquals("匿名商户", original.merchantRaw)
        assertTrue(original.bankTime > original.occurredAt)

        seedLegacyNoticeOnly(cached().foreignCharge())
        val different = cached().foreignCharge().apply {
            allDetails = allDetails.map { it.replace("12:16:15", "13:01:45") }
        }
        assertEquals(1, different.sync().inserted)
        assertTrue("动账通知" in different.actions)
        val charge = different.written.single()
        assertEquals(charge.bankTime, charge.occurredAt)
    }

    @Test fun unavailableAuthorizationCanBeSupplementedOnNextRunWithoutOpeningTheDetailAgain() {
        val first = cached().foreignCharge().apply { noMessages = true }
        assertEquals(1, first.sync().inserted)
        val original = first.written.single()
        assertEquals(original.bankTime, original.occurredAt)
        val second = cached().foreignCharge()
        assertEquals(1, second.sync().inserted)
        assertTrue("动账通知" in second.actions && "-18.31" !in second.actions)
        val updated = second.written.single()
        assertEquals(original.dedupHash, updated.dedupHash)
        assertTrue(updated.occurredAt < updated.bankTime)
        val replay = cached().foreignCharge()
        assertEquals(1, replay.sync().inserted)
        assertEquals(second.written, replay.written)
        assertFalse("动账通知" in replay.actions)
    }

    @Test fun messagesCannotSupplyAnUnverifiedRowOrChangeANeighboringPayment() {
        val bank = Bank().foreignCharge().apply {
            lastRows = lastRows + payment("6.00", 25)
            detailByIndex = mapOf(1 to receipt("6.00", 25).dropLast(2))
            messages = messages.dropLast(1) + listOf(
                "快捷支付扣款", "12-25 12:16", "支付金额", "￥6.00", "交易账户", "尾号1234", "交易备注", "另一个商家",
                "快捷支付扣款", "12-25 12:18", "支付金额", "￥1.00", "交易账户", "尾号1234", "已加载全部")
        }
        assertEquals(2, bank.sync().inserted)
        assertEquals("银行卡消费", bank.written.single { it.amountCents == 600L }.merchantRaw)
        assertEquals(2, bank.written.size)
        assertTrue(bank.written.single { it.amountCents == 1831L }.let { it.bankTime > it.occurredAt })
    }

    @Test fun securityStopDuringOptionalLookupDiscardsBothCardsAndKeepsPreviousCache() {
        val cards = listOf("1234", "5678")
        assertEquals(2, cached().sync(cards).inserted)
        val old = tmp.root.listFiles()!!.single().readBytes()
        val bank = cached().foreignCharge()
        bank.change = { stage, p -> if (stage == "messages") CmbScreen(null, block = CmbScreen.Block.SECURITY) else p }
        val result = bank.sync(cards)
        assertTrue(result.stayOnScreen && result.message.contains("安全提示"))
        assertEquals(0, bank.saves)
        assertEquals("动账通知", bank.actions.last())
        assertArrayEquals(old, tmp.root.listFiles()!!.single().readBytes())
    }

    @Test fun newHeadAndBackdatedMiddleAreFoundEvenBeyondSeveralKnownRows() {
        val old = cached().apply {
            lastRows = rows + payment("6.00", 25) + payment("7.00", 24) + payment("8.00", 22)
            detailByIndex = mapOf(2 to receipt("6.00", 25), 3 to receipt("7.00", 24), 4 to receipt("8.00", 22))
        }
        assertEquals(4, old.sync().inserted)
        val fresh = cached().apply {
            lastRows = payment("3.00", 26) + old.lastRows.dropLast(4) + payment("9.00", 23) + payment("8.00", 22)
            detailByIndex = mapOf(0 to receipt("3.00", 26, "14:22:07"), 5 to receipt("9.00", 23))
        }
        assertEquals(6, fresh.sync().inserted)
        assertEquals(listOf("-3.00", "-9.00"), fresh.actions.filter { it.startsWith("-") })
        assertFalse("动账通知" in fresh.actions)
        assertEquals(old.written, fresh.written.filter { it.amountCents !in setOf(300L, 900L) })
        val full = Bank().apply {
            lastRows = fresh.lastRows
            detailByIndex = fresh.detailByIndex + mapOf(3 to receipt("6.00", 25),
                4 to receipt("7.00", 24), 6 to receipt("8.00", 22))
        }
        assertEquals(6, full.sync().inserted)
        assertEquals(full.written, fresh.written)
    }

    @Test fun sameMinuteSameAmountGrowsByOneThenReplaysAndRecoversDeletionAgainstRoom() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val rules = ctx.assets.open(QuietLedgerApp.RULES_ASSET).bufferedReader().use { it.readText() }
        val db = Room.inMemoryDatabaseBuilder(ctx, AppDatabase::class.java).allowMainThreadQueries()
            .addCallback(AppDatabase.SEED_CALLBACK).build()
        try {
            val account = runBlocking {
                db.accountDao().upsertAccount(AccountEntity(name = "卡", type = AccountType.BANK_CARD,
                    kind = AccountKind.ASSET, accountKey = "CMB_1234", bankName = "招商银行",
                    cardLast4 = "1234", balanceCents = 100_000L))
                db.accountDao().findByAccountKey("CMB_1234")!!.id
            }
            fun scan(count: Int, added: Int): Bank {
                val bank = cached().apply {
                    lastRows = if (count == 1) rows else rows + rows
                    if (count == 2) detailByIndex = mapOf(0 to receipt("18.31", 26, "12:16:38"), 2 to detail)
                    commit = { CmbBillWriter.writeBankRows(db, it, rules, now) }
                }
                val result = bank.sync()
                assertEquals(result.message, added, result.inserted)
                runBlocking {
                    assertEquals(count, db.transactionDao().count())
                    assertEquals(100_000L - count * 1831L, db.accountDao().findById(account)!!.balanceCents)
                }
                return bank
            }
            val first = scan(1, 1).written.single()
            val second = scan(2, 1)
            assertEquals(2, second.actions.count { it == "-18.31" })
            assertEquals(first, second.written.first())
            assertEquals(first.dedupHash + "#1", second.written.last().dedupHash)
            repeat(2) { assertFalse("-18.31" in scan(2, 0).actions) }
            runBlocking {
                val id = db.transactionDao().findByDedupHash(second.written.last().dedupHash)!!.id
                com.quietledger.app.feature.ledger.ledger.TxRemovalLedger.remove(db, id)
                assertEquals(98_169L, db.accountDao().findById(account)!!.balanceCents)
            }
            scan(2, 1)
            scan(2, 0)
        } finally {
            db.close()
        }
    }

    @Test fun changedBalanceOrTypeInvalidatesTheWholeGroupNotOtherAmounts() {
        assertEquals(1, cached().sync().inserted)
        val changed = cached().apply {
            lastRows = rows.map { it.replace(":0.00", ":1.00") }
            allDetails = detail.map { it.replace("￥0.00", "￥1.00") }
        }
        assertEquals(1, changed.sync().inserted)
        assertTrue("-18.31" in changed.actions)
        val renamed = cached().apply {
            lastRows = changed.lastRows.map { it.replace("网联协议支付", "快捷支付") }
            allDetails = changed.allDetails.map { it.replace("网联协议支付", "快捷支付") }
        }
        assertEquals(1, renamed.sync().inserted)
        assertTrue("-18.31" in renamed.actions)
    }

    @Test fun changedAccountDamagedFileExpiredWeekAndDeepModeAlwaysRecheck() {
        assertEquals(1, cached().sync().inserted)
        val cache = requireNotNull(cached().cache)
        val today = LedgerZone.localDateOf(now)
        val trace = SyncTrace("test", null)
        assertNotNull(cache.read(today.plusDays(6), trace))
        assertNull(cache.read(today.plusDays(7), trace))
        assertNull(cache.read(today.minusDays(1), trace))
        val otherAccount = cached(id = 9L)
        assertEquals(1, otherAccount.sync().inserted)
        assertTrue("-18.31" in otherAccount.actions && "动账通知" !in otherAccount.actions)
        val file = tmp.root.listFiles()!!.single()
        file.writeText(file.readText().replace("匿名商户", "错误商户"))
        val repaired = cached(id = 9L)
        assertEquals(1, repaired.sync().inserted)
        assertTrue("-18.31" in repaired.actions && "动账通知" !in repaired.actions)
        assertEquals("匿名商户", repaired.written.single().merchantRaw)
        val deep = cached(id = 9L)
        assertEquals(1, deep.sync(deep = true).inserted)
        assertTrue("动账通知" !in deep.actions && "最近一月" in deep.actions && "-18.31" in deep.actions)
    }

    @Test fun securityInterruptionTornListOrFailedCommitNeverPublishesNewEvidence() {
        assertEquals(1, cached().sync().inserted)
        val previous = tmp.root.listFiles()!!.single().readText()
        fun next() = cached().apply {
            lastRows = payment("6.00", 26) + rows
            detailByIndex = mapOf(0 to receipt("6.00", 26))
        }
        val guard = next()
        guard.change = { stage, p -> if (stage == "detail") page(listOf("检测到您正在共享/录制屏幕")) else p }
        assertTrue(guard.sync().stayOnScreen)
        assertEquals(0, guard.saves)
        val drift = next()
        drift.change = { stage, p ->
            if (stage == "list" && drift.scrolled) page(p.texts + payment("7.00", 25)) else p
        }
        assertTrue(drift.sync().message.contains("变化"))
        assertEquals(0, drift.saves)
        val failed = next().apply { commit = { CmbBillWriter.Outcome(failed = 1) } }
        assertTrue(failed.sync().message.contains("失败"))
        assertEquals(previous, tmp.root.listFiles()!!.single().readText())
        val retry = next()
        assertEquals(2, retry.sync().inserted)
        assertTrue("-6.00" in retry.actions && "-18.31" !in retry.actions)
    }

    @Test fun newOverseasChargeReadsAuthorizationAndKeepsItOnTheNextIncrement() {
        assertEquals(1, cached().sync().inserted)
        fun next() = cached().apply {
            lastRows = listOf("境外消费扣款", "余额:0.00", "-26.35", "2026-12-26") + rows
            allDetails = receipt("26.35", 26, "12:20:07").map { it.replace("网联协议支付", "境外消费扣款") }
            messages = listOf("动账通知", "境外消费扣款", "12-26 12:20", "扣款金额", "￥26.35",
                "交易账户", "尾号1234", "授权时间", "12-24 09:30", "已加载全部")
        }
        val fresh = next()
        assertEquals(2, fresh.sync().inserted)
        assertTrue(fresh.actions.indexOf("动账通知") > fresh.actions.indexOf("-26.35"))
        val charge = fresh.written.single { it.amountCents == 2635L }
        assertEquals(LocalDateTime.of(2026, 12, 24, 9, 30).atZone(LedgerZone.current).toInstant().toEpochMilli(),
            charge.occurredAt)
        val replay = next()
        assertEquals(2, replay.sync().inserted)
        assertEquals(fresh.written, replay.written)
        assertFalse("动账通知" in replay.actions)
    }

    @Test fun laterCreditOnSecondCardPairsWithPreviouslySeenDebit() {
        val cards = listOf("1234", "5678")
        fun pair() = cached().apply {
            lastRows = listOf("行内转出", "余额:0.00", "-18.31", "2026-12-26")
            allDetails = detail.map { it.replace("网联协议支付", "行内转出").replace("匿名商户", "本人") }
            messages = listOf("动账通知", "暂无记录")
            otherRows = listOf("行内转入", "余额:18.31", "+18.31", "2026-12-26")
            secondDetail = allDetails.map { it.replace("行内转出", "行内转入").replace("****1234", "****5678")
                .replace("-￥18.31", "+￥18.31").replace("￥0.00", "￥18.31") }
        }
        val out = pair().apply { otherRows = listOf("暂无交易记录") }
        assertEquals(1, out.sync(cards).inserted)
        assertTrue(out.written.single().needsManualReview)
        val both = pair()
        assertEquals(2, both.sync(cards).inserted)
        assertTrue("+18.31" in both.actions && "-18.31" !in both.actions && "动账通知" !in both.actions)
        assertEquals(setOf("转账-本人(1234)", "转账-本人(5678)"), both.written.map { it.merchantRaw }.toSet())
        val replay = pair()
        assertEquals(2, replay.sync(cards).inserted)
        assertEquals(both.written, replay.written)
    }

    @Test fun missingOneOfTwoEqualPaymentsStopsBeforeAssigningSequenceNumbers() {
        assertEquals(1, cached().sync().inserted)
        val bank = cached().apply { lastRows = rows + rows }
        bank.change = { stage, page ->
            if (stage != "list") page else {
                val index = requireNotNull(page.query).rows[2].node
                CmbScreen(pkg, page.nodes.mapIndexed { i, node -> if (i == index) node.copy(visible = false) else node })
            }
        }
        assertTrue(bank.sync().message.contains("同额交易详情不完整"))
        assertEquals(0, bank.saves)
        val retry = cached()
        assertEquals(1, retry.sync().inserted)
        assertFalse("-18.31" in retry.actions)
    }

    @Test fun ordinaryCreditDoesNotConsultMessagesOrBorrowTheirRefundLabel() {
        assertEquals(1, cached().sync().inserted)
        val fresh = cached().apply {
            lastRows = listOf("网联协议支付", "余额:0.00", "+18.31", "2026-12-26") + rows
            allDetails = detail.map { it.replace("-￥18.31", "+￥18.31") }
            messages = notification.map { it.replace("快捷支付扣款", "快捷支付退款").replace("支付金额", "退款金额") }
        }
        assertEquals(2, fresh.sync().inserted)
        assertTrue("动账通知" !in fresh.actions && "-18.31" !in fresh.actions && "+18.31" in fresh.actions)
        assertEquals("匿名商户", fresh.written.single { it.isCredit }.merchantRaw)
        assertEquals("匿名商户", fresh.written.single { !it.isCredit }.merchantRaw)
    }

    @Test fun unwritableCacheDoesNotUndoOrRepeatASuccessfulCommit() {
        val badDir = tmp.newFile()
        val bank = Bank().apply { cache = CmbQueryCache(badDir, mapOf("1234" to 1L)) }
        assertEquals(1, bank.sync().inserted)
        assertEquals(1, bank.saves)
        assertEquals(0L, badDir.length())
        assertNull(requireNotNull(bank.cache).read(LedgerZone.localDateOf(now), SyncTrace("test", null)))
    }

    @Test fun verificationOverVisibleTargetPausesAllActionsUntilItReallyCloses() {
        val bank = Bank().foreignCharge()
        var start = -1L
        bank.change = { stage, screen ->
            if (stage == "messages" && start < 0) start = bank.elapsed
            if (stage == "messages" && bank.elapsed - start < 7_500L)
                page(screen.texts + "请使用指纹完成身份验证")
            else screen
        }
        val result = bank.sync()
        assertTrue(start >= 0)
        assertEquals("验证没结束就发出了操作", emptyList<Long>(), bank.actionTimes.filter { it in start until start + 7_500L })
        assertEquals(result.message, 1, result.inserted)
        assertEquals(1, bank.actions.count { it == "动账通知" })
        assertEquals(1, bank.saves)
    }

    @Test fun verificationGetsEightSecondsEvenIfOrdinaryPageWaitIsShorter() {
        val bank = Bank().foreignCharge()
        var start = -1L
        bank.change = { stage, screen ->
            if (stage == "center" && start < 0) start = bank.elapsed
            if (stage == "center" && bank.elapsed - start < 7_800L) CmbScreen("com.android.systemui")
            else screen
        }
        val result = bank.sync()
        assertEquals(result.message, 1, result.inserted)
        assertTrue(bank.actionTimes.none { it in start until start + 7_800L })
        assertEquals(1, bank.actions.count { it == "动账通知" })
    }

    @Test fun verificationAtThePageTimeoutDoesNotHandControlBackToLedger() {
        val bank = Bank()
        var start = -1L
        bank.change = { stage, screen ->
            if (stage != "all") screen else {
                if (start < 0) start = bank.elapsed
                if (bank.elapsed - start < 7_200L) page(listOf("全部"))
                else CmbScreen("com.android.systemui")
            }
        }
        val result = bank.sync()
        assertTrue(result.message, result.stayOnScreen && result.message.contains("8 秒"))
        assertEquals(7_200L + 8_000L, bank.elapsed - start)
        assertEquals(1, bank.actions.size)
        assertEquals(0, bank.saves)
    }

    @Test fun verificationTimeoutLeavesBankOnScreenAndDoesNotCommitEvenAfterSwitchingCards() {
        val bank = cached()
        var start = -1L
        bank.change = { stage, screen ->
            if (stage == "list" && bank.active == two) {
                if (start < 0) start = bank.elapsed
                page(screen.texts + "请验证指纹")
            } else screen
        }
        val result = bank.sync(listOf("1234", "5678"))
        assertTrue(start >= 0)
        assertEquals(8_000L, bank.elapsed - start)
        assertTrue(result.stayOnScreen && result.message.contains("8 秒"))
        assertTrue(bank.actionTimes.none { it >= start })
        assertEquals(0, bank.saves)
        assertTrue(tmp.root.listFiles()!!.isEmpty())
    }

    @Test fun verificationCancellationNeverContinuesOnThePageBehindThePrompt() {
        val bank = Bank()
        var seen = false
        bank.change = { stage, screen ->
            if (stage != "detail") screen
            else if (!seen) {
                seen = true
                page(screen.texts + "指纹登录")
            } else page(screen.texts + "已取消指纹验证")
        }
        val result = bank.sync()
        assertTrue(result.stayOnScreen && result.message.contains("取消"))
        assertEquals("-18.31", bank.actions.last())
        assertEquals(0, bank.saves)
    }

    @Test fun verificationTimeoutOnBankLoginDoesNotRefreshOrBringLedgerToFront() {
        val bank = Bank()
        var start = -1L
        bank.change = { stage, screen ->
            if (stage != "list") screen else {
                if (start < 0) start = bank.elapsed
                page(listOf("交易查询", "请使用指纹登录"))
            }
        }
        val result = bank.sync()
        assertTrue(result.stayOnScreen)
        assertEquals(0, bank.refreshes)
        assertEquals(8_000L, bank.elapsed - start)
        assertEquals(0, bank.saves)
        assertEquals("交易查询", bank.actions.last())
    }

    @Test fun securityWarningOrSwitchingAwayDuringVerificationInterruptsImmediately() {
        for (stop in listOf(CmbScreen(null, block = CmbScreen.Block.SECURITY), CmbScreen("com.miui.home"))) {
            val bank = Bank()
            var start = -1L
            bank.change = { stage, screen ->
                if (stage != "list") screen else if (start < 0) {
                    start = bank.elapsed
                    CmbScreen("com.android.systemui")
                } else stop
            }
            val result = bank.sync()
            assertTrue(result.stayOnScreen)
            assertTrue(result.message.contains(if (stop.block != null) "安全提示" else "切出"))
            assertEquals(500L, bank.elapsed - start)
            assertEquals(0, bank.saves)
            assertEquals("交易查询", bank.actions.last())
        }
    }

    @Test fun intermittentBehindPageDoesNotResetEightSecondsOrTriggerASecondTap() {
        val bank = Bank().foreignCharge()
        var start = -1L
        var frames = 0
        bank.change = { stage, screen ->
            if (stage != "messages") screen else {
                if (start < 0) start = bank.elapsed
                if (++frames % 2 == 0) screen else CmbScreen("com.miui.biometrics")
            }
        }
        val result = bank.sync()
        assertTrue(result.stayOnScreen)
        assertTrue(bank.elapsed - start in 8_000L..8_240L)
        assertEquals(1, bank.actions.count { it == "动账通知" })
        assertEquals(0, bank.saves)
        assertTrue(bank.actionTimes.none { it >= start })
    }

    @Test fun loginCoveringTheFinalHomeCheckCannotWriteTheLedgerOrCache() {
        val bank = cached()
        var homeReads = 0
        bank.change = { stage, screen ->
            if (bank.beforeSave && stage == "home" && ++homeReads > 2)
                page(screen.texts + "指纹验证")
            else screen
        }
        val result = bank.sync()
        assertTrue(result.stayOnScreen && result.message.contains("8 秒"))
        assertEquals(0, bank.saves)
        assertTrue(tmp.root.listFiles()!!.isEmpty())
    }

    @Test fun loggedInIncrementalSyncHasNoExtraAuthenticationDelay() {
        val seed = cached()
        assertEquals(1, seed.sync().inserted)
        val warm = cached()
        assertEquals(1, warm.sync().inserted)
        assertEquals(listOf("全部", "交易查询", "back", "back"), warm.actions)
        assertEquals(2 * 520L + 2 * 540L + 5 * 240L, warm.elapsed)
    }

    @Test fun promptRacingWithClickWaitsForDestinationWithoutRetryingEntry() = runBlocking {
        val bank = Bank()
        var prompt = false
        val driver = object : CmbAccessibilityPatrol.Driver by bank {
            override fun click(screen: CmbScreen, index: Int): Boolean {
                val ok = bank.click(screen, index)
                if (screen.nodes[index].label != "交易查询") return ok
                // 导航已由银行接管，旧按钮此时失效。再次点击会打断验证。
                prompt = true
                return false
            }

            override fun read(): CmbScreen {
                if (!prompt) return bank.read()
                prompt = false
                return CmbScreen("com.android.systemui")
            }
        }
        val result = CmbAccessibilityPatrol(driver, listOf("1234"), false, now).run(10_000L) {
            assertEquals("home", bank.screen)
            CmbBillWriter.Outcome(inserted = it.size)
        }
        assertEquals(result.message, 1, result.inserted)
        assertEquals(1, bank.actions.count { it == "交易查询" })
    }

    @Test fun leavingLoginForTheWrongPageWillNotRenavigateOrReplaceTheCache() {
        val seed = cached()
        assertEquals(1, seed.sync().inserted)
        val baseline = tmp.root.listFiles()!!.single().readBytes()
        val bank = cached()
        var seen = false
        bank.change = { stage, screen ->
            if (stage != "list") screen
            else if (!seen) {
                seen = true
                CmbScreen(pkg, awaitingUser = true)
            } else page(listOf("账户总览按钮", "收支明细按钮", "全部按钮"))
        }
        val result = bank.sync()
        assertTrue(result.stayOnScreen && result.message.contains("8 秒"))
        assertEquals(listOf("全部", "交易查询"), bank.actions)
        assertEquals(0, bank.saves)
        assertArrayEquals(baseline, tmp.root.listFiles()!!.single().readBytes())
    }
}
