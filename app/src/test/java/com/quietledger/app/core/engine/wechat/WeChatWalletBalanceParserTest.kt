package com.quietledger.app.core.engine.wechat

import com.quietledger.app.feature.capture.accessibility.WeChatNavNavigator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WeChatWalletBalanceParserTest {

    @Test
    fun parseServicesMallIndexPage_picksSingleBalanceWithoutDoublingDuplicateNodes() {
        // 根据钱包页结构合成 11 个带文字节点
        val wxNowTexts = listOf(
            "更多",
            "服務",
            "收付款",
            "錢包¥63.40",
            "收付款",
            "錢包",
            "¥63.40",
            "生活服務",
            "城市服務",
            "交通出行",
            "機票車票",
        )
        assertEquals(6_340L, WeChatWalletBalanceParser.parseBalanceCents(wxNowTexts))
        assertEquals(
            WeChatNavNavigator.Target.WALLET,
            WeChatNavNavigator.nextTarget(wxNowTexts, 1_796_529_600_000L),
        )
    }

    @Test
    fun parseServicesPage_fallsBackToInlineWalletDescAndIgnoresChatWindows() {
        val mergedOnly = listOf("服務", "收付款", "錢包¥0.00", "生活服務")
        assertEquals(0L, WeChatWalletBalanceParser.parseBalanceCents(mergedOnly))

        val chatNoise = listOf("2025/7/14 20:45", "¥500.00", "已被接收", "微信轉賬", "可按住 轉為文字", "¥3000.00")
        assertNull(WeChatWalletBalanceParser.parseBalanceCents(chatNoise))
    }

    @Test
    fun parseWalletDetailPage_navigatesToBillAcrossTraditionalAndSuffixedLabels() {
        val walletDetailTexts = listOf(
            "錢包",
            "賬單",
            "零錢 ¥41.15",
            "零錢通",
            "¥22.25",
            "銀行卡",
            "分付",
        )
        assertEquals(6_340L, WeChatWalletBalanceParser.parseBalanceCents(walletDetailTexts))
        assertEquals(
            WeChatNavNavigator.Target.BILL,
            WeChatNavNavigator.nextTarget(walletDetailTexts, 1_796_529_600_000L),
        )

        val walletDetailSeparateNodes = listOf(
            "錢包",
            "賬單，按鈕",
            "零錢",
            "¥63.40",
            "微信支付分",
        )
        assertEquals(6_340L, WeChatWalletBalanceParser.parseBalanceCents(walletDetailSeparateNodes))
        assertEquals(
            WeChatNavNavigator.Target.BILL,
            WeChatNavNavigator.nextTarget(walletDetailSeparateNodes, 1_796_529_600_000L),
        )
    }
}
