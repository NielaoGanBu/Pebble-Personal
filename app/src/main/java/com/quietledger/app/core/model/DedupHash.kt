package com.quietledger.app.core.model

import java.security.MessageDigest

/**
 * SHA-256 去重指纹（SPEC §3.1 / §3.3 第 3 层）。
 * 时间参数始终是 UTC 毫秒，不含任何自然日/时区概念，因此跨零点不影响指纹稳定性。
 */
object DedupHash {

    private const val FIELD_SEPARATOR = "\u001F"
    private const val HEX_DIGITS = "0123456789abcdef"

    /** 多段内容以 0x1F 分隔后取 SHA-256，返回 64 位小写 hex。 */
    fun sha256Hex(vararg parts: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        parts.forEachIndexed { index, part ->
            if (index > 0) digest.update(FIELD_SEPARATOR.toByteArray(Charsets.UTF_8))
            digest.update(part.toByteArray(Charsets.UTF_8))
        }
        return digest.digest().joinToString("") { byte ->
            val value = byte.toInt() and 0xFF
            "${HEX_DIGITS[value ushr 4]}${HEX_DIGITS[value and 0x0F]}"
        }
    }

    /** 流水指纹：UTC 毫秒原样参与，商户名不归一化（归一化属分类器职责）。 */
    fun txHash(occurredAtMillis: Long, amountCents: Long, merchantOrTitle: String): String =
        sha256Hex(occurredAtMillis.toString(), amountCents.toString(), merchantOrTitle)

    /** 同分钟同金额同商户第 k 条（k >= 0）的去重哈希；k == 0 保持与 [txHash] 一致以兼容历史数据。 */
    fun txHashWithSeq(occurredAtMillis: Long, amountCents: Long, merchantOrTitle: String, seq: Int): String {
        val base = txHash(occurredAtMillis, amountCents, merchantOrTitle)
        return if (seq <= 0) base else "$base#$seq"
    }
}
