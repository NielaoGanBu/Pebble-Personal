package com.quietledger.app.core.engine.wechat

import com.quietledger.app.core.model.Money

/**
 * 微信「服務 / 錢包」页面钱包余额纯函数提取器（无 Android 依赖）。
 *
 * 根据实机 `MallIndexUIv2` 节点树规则：
 * - 页面同时存在合并卡片（`content-desc="錢包¥41.15"`）与独立金额节点（`content-desc="¥41.15"`），
 *   **严格二选一，绝不将两个重复节点叠加**；
 * - 优先识别「服務 / 支付」页钱包卡片总余额；仅当未经过服务页而停留在「錢包」详情页时，
 *   才兜底读取「零錢」（与可选的「零錢通」）纯金额节点作为补充。
 */
object WeChatWalletBalanceParser {

    private val PURE_YUAN_REGEX = Regex("""^[¥￥]\s*([0-9][0-9,]*(?:\.[0-9]{1,2})?)\s*$""")
    private val INLINE_YUAN_REGEX = Regex("""[¥￥]\s*([0-9][0-9,]*(?:\.[0-9]{1,2})?)""")

    fun parseBalanceCents(texts: List<String>): Long? {
        if (texts.isEmpty()) return null
        val cleaned = texts.map(String::trim).filter(String::isNotEmpty)
        if (cleaned.isEmpty()) return null
        val sim = cleaned.map(WeChatTextNormalizer::toSimplified)

        parseFromServicesPage(sim)?.let { return it }
        return parseFromWalletDetailPage(sim)
    }

    private fun parseFromServicesPage(sim: List<String>): Long? {
        val isServicesPage = sim.any { it == "收付款" } &&
            sim.any { s ->
                s == "服务" || s == "支付" || s.contains("生活服务") || s.contains("腾讯服务") || s.contains("交通出行")
            }
        if (!isServicesPage) return null

        for (i in sim.indices) {
            val s = sim[i]
            val isWalletNode = s == "钱包" || s.startsWith("钱包¥") || s.startsWith("钱包￥") || s.startsWith("钱包 ")
            if (!isWalletNode) continue

            // 若紧邻后 1~2 个节点存在独立纯金额节点（如 ¥41.15），优先直接取独立节点；否则从合并节点提取。
            val standaloneAfter = (i + 1..minOf(i + 2, sim.lastIndex))
                .firstNotNullOfOrNull { idx -> parsePureYuanCents(sim[idx]) }
            if (standaloneAfter != null) return standaloneAfter

            parseInlineYuanCents(s)?.let { return it }
        }
        return null
    }

    private fun parseFromWalletDetailPage(sim: List<String>): Long? {
        val hasBill = sim.any { s -> s == "账单" || (s.startsWith("账单") && s.length <= 8) }
        val hasLooseChange = sim.any { s -> s == "零钱" || s.startsWith("零钱¥") || s.startsWith("零钱￥") || s.startsWith("零钱 ") }
        if (!hasBill || !hasLooseChange) return null

        var looseChangeCents: Long? = null
        var miniFundCents: Long? = null

        for (i in sim.indices) {
            val s = sim[i]
            if (looseChangeCents == null &&
                (s == "零钱" || s.startsWith("零钱¥") || s.startsWith("零钱￥") || s.startsWith("零钱 "))
            ) {
                looseChangeCents = parseInlineYuanCents(s)
                    ?: sim.getOrNull(i + 1)?.let(::parsePureYuanCents)
            } else if (miniFundCents == null &&
                (s == "零钱通" || s.startsWith("零钱通¥") || s.startsWith("零钱通￥") || s.startsWith("零钱通 "))
            ) {
                miniFundCents = parseInlineYuanCents(s)
                    ?: sim.getOrNull(i + 1)?.let(::parsePureYuanCents)
            }
        }
        return looseChangeCents?.let { it + (miniFundCents ?: 0L) }
    }

    private fun parsePureYuanCents(text: String): Long? {
        val m = PURE_YUAN_REGEX.matchEntire(text.trim()) ?: return null
        return Money.fromYuan(m.groupValues[1])?.takeIf { it >= 0L }
    }

    private fun parseInlineYuanCents(text: String): Long? {
        val m = INLINE_YUAN_REGEX.find(text) ?: return null
        return Money.fromYuan(m.groupValues[1])?.takeIf { it >= 0L }
    }
}
