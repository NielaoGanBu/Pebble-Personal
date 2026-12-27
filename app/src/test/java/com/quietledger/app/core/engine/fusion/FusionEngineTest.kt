package com.quietledger.app.core.engine.fusion
import com.quietledger.app.core.model.CaptureSource
import com.quietledger.app.core.model.EnrichmentState
import com.quietledger.app.core.model.PendingSignal
import com.quietledger.app.core.model.SignalSource
import com.quietledger.app.core.model.TimeWindows
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** SPEC §4.1 规则 A/B/C 的时序与边界：跨零点、同源连刷、双向信号关联、延迟回填。 */
class FusionEngineTest {
    private fun t(iso: String): Long = Instant.parse(iso).toEpochMilli()
    private fun bank(id: Long, at: Long, merchant: String = "招商银行", amountCents: Long = 5_000L, orderId: String? = null) =
        FusionTx(id, amountCents, at, CaptureSource.CMB_APP_NOTIF, merchant, orderId, cardLast4 = "4601")
    private fun wechat(id: Long, at: Long, merchant: String = "瑞幸咖啡", amountCents: Long = 5_000L, orderId: String? = null) =
        FusionTx(id, amountCents, at, CaptureSource.WECHAT_A11Y, merchant, orderId)
    private fun signal(id: Long, at: Long, source: SignalSource = SignalSource.PDD_NOTIF, hint: String = "拼多多",
        consumed: Boolean = false, expiresAt: Long = at + TimeWindows.SIGNAL_EXPIRE_MS) =
        PendingSignal(id, source, hint, capturedAt = at, expiresAt = expiresAt, consumed = consumed)
    @Test
    fun testMergeAcrossMidnightWithin60s() {
        val bankAt = t("2026-11-19T23:59:40Z")
        val payAt = t("2026-11-20T00:00:10Z")
        assertEquals("跨零点必须相差 30s", 30_000L, payAt - bankAt)
        val existing = bank(1L, bankAt)
        val merged = FusionEngine.tryMergeCrossSource(wechat(0L, payAt), listOf(existing))
        if (merged !is MergeResult.Merged) throw AssertionError("跨零点同金额跨源必须合并，实际=$merged")
        assertEquals(1L, merged.targetId)
        assertEquals(CaptureSource.WECHAT_A11Y, merged.incomingSource)
        assertEquals("保留先到银行行的时间", bankAt, merged.tx.occurredAt)
        assertEquals(5_000L, merged.tx.amountCents)
        assertEquals("先到的银行商户不被覆盖", "招商银行", merged.tx.merchantRaw)
        assertEquals(EnrichmentState.CONTEXT_LINKED, merged.tx.enrichmentState)
        // 60s 含边界、61s 不合并：窗口按绝对毫秒差而非自然日。
        val exactly60 = FusionEngine.tryMergeCrossSource(wechat(0L, bankAt + TimeWindows.MERGE_WINDOW_MS), listOf(existing))
        assertTrue("60s 边界必须合并", exactly60 is MergeResult.Merged)
        val over61 = FusionEngine.tryMergeCrossSource(wechat(0L, bankAt + TimeWindows.MERGE_WINDOW_MS + 1_000L), listOf(existing))
        assertEquals(MergeSkipReason.OUT_OF_WINDOW, (over61 as MergeResult.Independent).reason)
        assertEquals(1L, over61.nearestCandidateId)
    }
    @Test
    fun testSameSourceBurstNotMerged() {
        val firstAt = t("2026-11-20T12:00:00Z")
        val secondAt = firstAt + 16_000L // 食堂连刷第二笔：16 秒 > 15 秒守卫
        val first = wechat(1L, firstAt, "食堂绑盘机", 1_200L)
        val result = FusionEngine.tryMergeCrossSource(wechat(0L, secondAt, "食堂绑盘机", 1_200L), listOf(first))
        if (result !is MergeResult.Independent) throw AssertionError("同源同金额相隔 16s 必须是两笔，实际=$result")
        assertEquals(MergeSkipReason.SAME_SOURCE_BURST, result.reason)
        assertEquals(1L, result.nearestCandidateId)
        // 商户名不同也照样 SAME_SOURCE_BURST：保守连刷判定刻意不看商户名。
        val other = FusionEngine.tryMergeCrossSource(wechat(0L, secondAt, "春苗超市", 1_200L), listOf(first))
        assertEquals(MergeSkipReason.SAME_SOURCE_BURST, (other as MergeResult.Independent).reason)
        // 15s 内的同源同金额视为重复推送，允许合并。
        val duplicated = FusionEngine.tryMergeCrossSource(wechat(0L, firstAt + TimeWindows.BURST_GUARD_MS, "食堂绑盘机", 1_200L), listOf(first))
        assertTrue("15s 内重复推送应合并", duplicated is MergeResult.Merged)
    }
    @Test
    fun testAmountMismatchAndOrderIdIdempotent() {
        val at = t("2026-11-20T12:00:00Z")
        val existing = bank(7L, at, amountCents = 5_000L)
        val amountDiff = FusionEngine.tryMergeCrossSource(wechat(0L, at, amountCents = 5_001L), listOf(existing))
        assertEquals(MergeSkipReason.AMOUNT_MISMATCH, (amountDiff as MergeResult.Independent).reason)
        // 同 orderId 即使金额不同、跨 10 分钟也判幂等（重复抓取同一订单）。
        val sameOrder = FusionEngine.tryMergeCrossSource(
            wechat(0L, at + 10 * 60_000L, amountCents = 9_999L, orderId = "ORD-20261120-1"),
            listOf(existing.copy(orderId = "ORD-20261120-1"))
        )
        if (sameOrder !is MergeResult.Idempotent) throw AssertionError("同 orderId 必须幂等，实际=$sameOrder")
        assertEquals(7L, sameOrder.targetId)
        val otherOrder = FusionEngine.tryMergeCrossSource(wechat(0L, at, orderId = "ORD-X"), listOf(existing.copy(orderId = "ORD-Y")))
        assertTrue("不同 orderId 不得误判幂等", otherOrder is MergeResult.Merged)
    }
    @Test
    fun testFrontendOnlyDoesNotMergeWithItself() {
        val at = t("2026-11-20T12:00:00Z")
        val alipay = FusionTx(3L, 5_000L, at, CaptureSource.ALIPAY_A11Y, "淘宝")
        // 同属前端但分属两个支付 App：来源不互补，必须各自成账。
        val result = FusionEngine.tryMergeCrossSource(wechat(0L, at, "微信转账"), listOf(alipay))
        assertEquals(MergeSkipReason.SOURCE_NOT_COMPLEMENTARY, (result as MergeResult.Independent).reason)
        // 同一 App 的通知与无障碍同族，15s 内抓到的是同一笔。
        val sameApp = FusionEngine.tryMergeCrossSource(FusionTx(0L, 5_000L, at + 1_000L, CaptureSource.ALIPAY_NOTIF), listOf(alipay))
        assertTrue(sameApp is MergeResult.Merged)
    }
    @Test
    fun testSignalArrivesBeforeDebit() {
        val signalAt = t("2026-11-20T12:00:00Z")
        val debitAt = signalAt + 9_000L
        val link = FusionEngine.attachPendingSignal(bank(11L, debitAt, ""), listOf(signal(21L, signalAt)), now = debitAt)
        if (link !is SignalLink.Linked) throw AssertionError("唯一命中必须关联，实际=$link")
        assertEquals(11L, link.txId)
        assertEquals(21L, link.signalId)
        assertEquals("拼多多", link.merchantRaw)
        assertEquals(EnrichmentState.CONTEXT_LINKED, link.enrichmentState)
    }
    @Test
    fun testSignalArrivesAfterDebit() {
        val debitAt = t("2026-11-20T12:00:00Z")
        val signalAt = debitAt + 12_000L
        val link = FusionEngine.attachSignalToExistingTx(
            signal(22L, signalAt, SignalSource.JD_NOTIF, "京东"), listOf(bank(12L, debitAt, "")), now = signalAt
        )
        if (link !is SignalLink.Linked) throw AssertionError("反向唯一命中必须关联，实际=$link")
        assertEquals(12L, link.txId)
        assertEquals(22L, link.signalId)
        assertEquals("京东", link.merchantRaw)
        assertEquals(EnrichmentState.CONTEXT_LINKED, link.enrichmentState)
    }
    @Test
    fun testSignalOutside15sOrExpiredDoesNotLink() {
        val at = t("2026-11-20T12:00:00Z")
        val tx = bank(13L, at, "")
        val tooLate = signal(23L, at + TimeWindows.SIGNAL_WINDOW_MS + 1_000L)
        assertTrue("超出 ±15s 不得关联", FusionEngine.attachPendingSignal(tx, listOf(tooLate), now = tooLate.capturedAt) is SignalLink.NoMatch)
        // 已消费 / 已过期的信号即便落在窗口内也不得复用。
        assertTrue(FusionEngine.attachPendingSignal(tx, listOf(signal(24L, at, consumed = true)), now = at) is SignalLink.NoMatch)
        val expired = signal(25L, at, expiresAt = at + 2_000L)
        assertTrue("逻辑过期后不得关联", FusionEngine.attachPendingSignal(tx, listOf(expired), now = at + 5_000L) is SignalLink.NoMatch)
        // 已有商户的账单不再被信号改写。
        assertTrue(FusionEngine.attachPendingSignal(bank(14L, at), listOf(signal(26L, at)), now = at) is SignalLink.NoMatch)
    }
    @Test
    fun testAmbiguousSignalsAreNotAutoBound() {
        val at = t("2026-11-20T12:00:00Z")
        val tx = bank(15L, at, "")
        val ambiguous = FusionEngine.attachPendingSignal(
            tx, listOf(signal(27L, at - 3_000L), signal(28L, at + 3_000L, SignalSource.TAOBAO_NOTIF, "淘宝")), now = at
        )
        if (ambiguous !is SignalLink.Ambiguous) throw AssertionError("多候选必须交收件箱，实际=$ambiguous")
        assertEquals(listOf(27L, 28L), ambiguous.candidateIds)
        // 反向同样不猜：两条裸扣款都在窗口内时返回歧义。
        val reverse = FusionEngine.attachSignalToExistingTx(
            signal(29L, at), listOf(tx, bank(16L, at + 1_000L, "")), now = at
        )
        if (reverse !is SignalLink.Ambiguous) throw AssertionError("反向多候选必须歧义，实际=$reverse")
        assertEquals(listOf(15L, 16L), reverse.candidateIds)
    }
    @Test
    fun testSignalHintMappingIsDerivedConstant() {
        assertEquals("拼多多", SignalHints.hintOf(SignalSource.PDD_NOTIF))
        assertEquals("淘宝", SignalHints.hintOf(SignalSource.TAOBAO_NOTIF))
        assertEquals("京东", SignalHints.hintOf(SignalSource.JD_NOTIF))
        val all = SignalHints.allHints()
        assertEquals(SignalSource.entries.size, all.size)
        assertTrue("派生常量不得返回空串", all.none { it.second.isBlank() })
    }
    @Test
    fun testDelayedCardEnrichWithin300s() {
        val payAt = t("2026-11-20T12:00:00Z")
        val existing = bank(31L, payAt, amountCents = 880L)
        val card = FusionTx(
            0L, 880L, payAt + TimeWindows.DELAYED_ENRICH_WINDOW_MS, CaptureSource.UNIONPAY_A11Y, "罗森便利店", cardLast4 = "4601"
        )
        val enriched = FusionEngine.matchDelayedCard(card, listOf(existing))
        if (enriched !is DelayedCardResult.Enriched) throw AssertionError("300s 边界内必须命中升级，实际=$enriched")
        assertEquals(31L, enriched.targetId)
        assertEquals("罗森便利店", enriched.tx.merchantRaw)
        assertEquals(EnrichmentState.ENRICHED, enriched.tx.enrichmentState)
        assertEquals(TimeWindows.DELAYED_ENRICH_WINDOW_MS, enriched.timeDeltaMs)
        assertTrue("必须要求重跑分类", enriched.needsReclassify)
        assertTrue("必须要求重跑内部转账判定", enriched.needsTransferCheck)
        // 301s / 尾号不同 / 金额不同 → 幂等新增，不升级。
        val tooLate = card.copy(occurredAt = payAt + TimeWindows.DELAYED_ENRICH_WINDOW_MS + 1_000L)
        assertTrue(FusionEngine.matchDelayedCard(tooLate, listOf(existing)) is DelayedCardResult.InsertNew)
        assertTrue(FusionEngine.matchDelayedCard(card.copy(cardLast4 = "9999"), listOf(existing)) is DelayedCardResult.InsertNew)
        assertTrue(FusionEngine.matchDelayedCard(card.copy(amountCents = 881L), listOf(existing)) is DelayedCardResult.InsertNew)
    }
    @Test
    fun testFusionTxRejectsIllegalAmount() {
        val error = runCatching { FusionTx(0L, 0L, 1L, CaptureSource.CMB_APP_NOTIF) }.exceptionOrNull()
        assertTrue("0 分不是合法金额", error is IllegalArgumentException)
        val tx = bank(1L, 1_000L, "")
        val linked = tx.withMerchant("拼多多", EnrichmentState.CONTEXT_LINKED)
        assertEquals("拼多多", linked.merchantRaw)
        assertEquals(EnrichmentState.CONTEXT_LINKED, linked.enrichmentState)
        assertEquals("回填不得改动时间", tx.occurredAt, linked.occurredAt)
        assertEquals("回填不得改动金额", tx.amountCents, linked.amountCents)
    }
}
