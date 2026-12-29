package com.quietledger.app.core.privacy

import java.text.Normalizer

/** 只判定，不保存原文。调用方应在拆行、截余额和提取字段之前检查完整消息。 */
object SensitiveText {
    private val invisible = Regex("""[\p{Cf}\u034F\uFE00-\uFE0F]""")
    private val authentication = Regex(
        """(?:[验驗][证證]|校[验驗]|核[验驗]|[认認][证證]|[确確][认認]|[识識][别別]|安全|授[权權]|交易|短信|[动動][态態])(?:代?[码碼]|[号號])|""" +
            """令牌|口令|密[码碼]|一次性代?[码碼]|(?:支付|付款)[码碼][:为為是]?\d|""" +
            """(?:[请請]勿|切勿|不要)(?:泄[露漏]|外泄|告知|[转轉][发發])|(?:分[钟鐘]|秒)[内內]有效""",
    )
    // 保留英文词界，避免把 HOTPOT 这样的正常商户当成 OTP。
    private val english = Regex(
        """(?<![a-z])(?:[th]?o\s*t\s*p|passcode|password|one[-\s]?time\s*(?:code|token)|""" +
            """(?:verification|security|authentication)\s*code|(?:security|dynamic)\s*token|cv[cv]2?|pin\s*code)(?![a-z])""",
        RegexOption.IGNORE_CASE,
    )
    private val email = Regex("""[邮郵]箱|[电電]子[邮郵]件|@[\p{L}\p{N}_-]+[.。][\p{L}\p{N}]""")
    private val mobile = Regex(
        """(?<!\d)(?:(?:\+?86|0086)[-.]?)?1[3-9]\d[-.]?(?:\d{4}|\*{4})[-.]?\d{4}(?!\d)""",
    )
    private val identity = Regex("""(?:身份[证證]|[证證]件)[号號]|(?<!\d)\d{6}(?:19|20)\d{2}[01]\d[0-3]\d\d{3}[\dxX](?!\d)""")

    fun isSensitive(text: String): Boolean {
        if (text.isBlank()) return false
        // 只归一化检测副本，保留原始卡尾、金额、商户和换行供正常交易解析。
        val visible = Normalizer.normalize(text, Normalizer.Form.NFKC).replace(invisible, "")
        if (english.containsMatchIn(visible)) return true
        val compact = visible.filterNot(Char::isWhitespace)
        return authentication.containsMatchIn(compact) || email.containsMatchIn(compact) ||
            mobile.containsMatchIn(compact) || identity.containsMatchIn(compact)
    }
}
