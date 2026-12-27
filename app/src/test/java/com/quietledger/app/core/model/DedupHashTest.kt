package com.quietledger.app.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 去重指纹与时间窗口：基准一律 UTC 毫秒，跨零点不敏感（SPEC §3.1 / §4.1）。 */
class DedupHashTest {

    private val day1 = 1_764_316_780_000L // 23:59:40
    private val day2 = day1 + 30_000L // 次日 00:00:10

    @Test
    fun testMidnightWindowUsesUtcMillis() {
        // 跨零点 30 秒：绝对毫秒差 30_000 <= 60_000，必须命中合并窗口
        assertEquals(30_000L, day2 - day1)
        assertTrue(TimeWindows.within(day1, day2, TimeWindows.MERGE_WINDOW_MS))
        // 反向入参同样命中，判定与调用顺序无关
        assertTrue(TimeWindows.within(day2, day1, TimeWindows.MERGE_WINDOW_MS))
        // 61 秒超出合并窗口；边界 60 秒命中、60_001 毫秒不命中
        assertFalse(TimeWindows.within(day1, day1 + 61_000L, TimeWindows.MERGE_WINDOW_MS))
        assertTrue(TimeWindows.within(day1, day1 + 60_000L, TimeWindows.MERGE_WINDOW_MS))
        assertFalse(TimeWindows.within(day1, day1 + 60_001L, TimeWindows.MERGE_WINDOW_MS))
        // 15 秒信号窗口：跨零点 30 秒不命中、14 秒命中
        assertFalse(TimeWindows.within(day1, day2, TimeWindows.SIGNAL_WINDOW_MS))
        assertTrue(TimeWindows.within(day2, day2 - 14_000L, TimeWindows.SIGNAL_WINDOW_MS))
    }

    @Test
    fun testWindowConstantsMatchSpec() {
        assertEquals(60_000L, TimeWindows.MERGE_WINDOW_MS)
        assertEquals(15_000L, TimeWindows.SIGNAL_WINDOW_MS)
        assertEquals(60_000L, TimeWindows.SIGNAL_EXPIRE_MS)
        assertEquals(120_000L, TimeWindows.TRANSFER_WINDOW_MS)
        assertEquals(300_000L, TimeWindows.DELAYED_ENRICH_WINDOW_MS)
        assertEquals(15_000L, TimeWindows.BURST_GUARD_MS)
        assertEquals(30, TimeWindows.REFUND_WINDOW_DAYS)
        assertEquals(30L * 86_400_000L, TimeWindows.refundWindowMs())
    }

    @Test
    fun testTxHashIsStableAndTimeSensitive() {
        val a = DedupHash.txHash(day1, 1_001L, "招商银行")
        assertEquals(a, DedupHash.txHash(day1, 1_001L, "招商银行"))
        assertEquals(64, a.length)
        assertTrue(a.all { it in '0'..'9' || it in 'a'..'f' })
        // 时间、金额、商户任一变化都必须改变指纹；跨零点 30 秒是两笔不同时间
        assertNotEquals(a, DedupHash.txHash(day1 + 1L, 1_001L, "招商银行"))
        assertNotEquals(a, DedupHash.txHash(day1, 1_002L, "招商银行"))
        assertNotEquals(a, DedupHash.txHash(day1, 1_001L, "校园卡"))
        assertNotEquals(
            DedupHash.txHash(day1, 1_001L, "校园卡"),
            DedupHash.txHash(day2, 1_001L, "校园卡")
        )
    }

    @Test
    fun testSha256HexKnownVector() {
        // 标准向量，反证实现没有偷换编码
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            DedupHash.sha256Hex("")
        )
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            DedupHash.sha256Hex("abc")
        )
        // 分隔符参与拼接：合并参数与整串不是同一输入
        assertNotEquals(DedupHash.sha256Hex("ab", "c"), DedupHash.sha256Hex("a", "bc"))
    }
}
