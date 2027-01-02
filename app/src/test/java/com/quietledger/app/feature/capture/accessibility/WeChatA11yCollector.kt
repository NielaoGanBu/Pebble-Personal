package com.quietledger.app.feature.capture.accessibility

import com.quietledger.app.core.engine.notify.PackageWhitelist
import com.quietledger.app.core.engine.wechat.WeChatPageKind
import com.quietledger.app.core.engine.wechat.WeChatPageParser
import com.quietledger.app.core.engine.wechat.WeChatTextNormalizer

/** 一帧稳定后的微信文本流；`page` 为 null 表示未识别到三页之一（只看 `isBillPage` 走第 3 层）。 */
data class WeChatSnapshot(val page: WeChatPageKind?, val isBillPage: Boolean, val texts: List<String>, val stableAt: Long)

/**
 * SPEC §3.3 第 2/3 层的无障碍文本流入口（纯 Kotlin，不引用 android.*，便于 JVM 单测）。
 * 每帧先做包名校验（非微信直接丢弃并清空状态）；文本签名一变就重置防抖计时，同一屏只产一次快照，
 * 默认防抖窗口缩短至 300ms 避免用户秒点「完成」来不及采集。
 */
class WeChatA11yCollector(private val windowMs: Long = DEFAULT_DEBOUNCE_MS) {
    private var signature: String = ""
    private var stableSince: Long = 0L
    private var emitted: String = ""

    fun onTexts(packageName: String?, texts: List<String>, now: Long): WeChatSnapshot? {
        if (packageName != PackageWhitelist.WECHAT) { reset(); return null }
        val cleaned = texts.map(String::trim).filter(String::isNotEmpty).distinct()
        if (cleaned.isEmpty()) return null
        val sig = cleaned.joinToString(SIGN)
        if (sig != signature) { signature = sig; stableSince = now; emitted = ""; return null }
        if (now - stableSince < windowMs || emitted == sig) return null
        emitted = sig
        return WeChatSnapshot(WeChatPageParser.pageOf(sig), isBillPage(cleaned), cleaned, now)
    }
    fun reset() { signature = ""; stableSince = 0L; emitted = "" }

    fun isBillPage(lines: List<String>): Boolean =
        lines.any { WeChatTextNormalizer.toSimplified(it).contains("账单") } && lines.count { AMOUNT.matches(it) } >= 2

    companion object {
        const val DEFAULT_DEBOUNCE_MS: Long = 300L
        private const val SIGN = "\u001F"
        val AMOUNT = Regex("^[+-]?\\s*[¥￥]?[0-9][0-9,]*(?:\\.[0-9]{1,2})?\\s*元?$")
    }
}
