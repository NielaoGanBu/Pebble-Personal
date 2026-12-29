package com.quietledger.app.core.backup

import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * v1 的 JSON 头是固定的 GCM 附加认证数据，data 为 Base64(盐 | IV | 密文 | 标签)。
 * 只接受本版本的固定参数，不能由文件指定派生耗时。调用方应在后台执行并在用完后清空口令。
 */
object BackupEncryption {
    private const val ITERATIONS = 600_000
    private const val SALT_BYTES = 16
    private const val IV_BYTES = 12
    private const val TAG_BYTES = 16
    private const val PREFIX_BYTES = SALT_BYTES + IV_BYTES
    private const val MAGIC = "{\"format\":\"quietledger.encrypted\""
    private const val HEADER = "$MAGIC,\"version\":1,\"kdf\":\"PBKDF2-HMAC-SHA256\"," +
        "\"iterations\":$ITERATIONS,\"cipher\":\"AES-256-GCM\",\"data\":\""
    private const val END = "\"}"
    private val random = SecureRandom()

    internal const val MAX_PLAIN_BYTES = 32 * 1024 * 1024

    internal fun maxFileBytes(plainBytes: Int): Int =
        HEADER.length + ((plainBytes + PREFIX_BYTES + TAG_BYTES + 2) / 3) * 4 + END.length + 3 // 可选 UTF-8 BOM

    fun isEncrypted(text: String): Boolean = text.startsWith(MAGIC, if (text.startsWith('\uFEFF')) 1 else 0)

    /** 读旧文件可以接受明文，写文件只能接受本版本生成的封装。先检查再创建或截断目标文件。 */
    internal fun requireEncryptedForWrite(text: String, maxBytes: Int = MAX_PLAIN_BYTES) {
        checkSize(text.length, maxFileBytes(maxBytes))
        require(text.startsWith(HEADER) && text.endsWith(END))
        val end = text.length - END.length
        val length = end - HEADER.length
        require(length > 0 && length % 4 == 0)
        val padding = when {
            text[end - 1] != '=' -> 0
            text[end - 2] == '=' -> 2
            else -> 1
        }
        val size = length / 4 * 3 - padding - PREFIX_BYTES - TAG_BYTES
        require(size >= 0)
        checkSize(size, maxBytes)
        for (i in HEADER.length until end - padding) {
            val c = text[i]
            require(c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '+' || c == '/')
        }
    }

    fun encrypt(text: String, password: CharArray): String = encrypt(text, password, MAX_PLAIN_BYTES)

    internal fun encrypt(text: String, password: CharArray, maxBytes: Int): String {
        require(password.any { !it.isWhitespace() }) { "请输入备份口令" }
        checkSize(text.length, maxBytes)
        val plain = text.encodeToByteArray(throwOnInvalidSequence = true)
        try {
            checkSize(plain.size, maxBytes)
            val salt = ByteArray(SALT_BYTES).also(random::nextBytes)
            val iv = ByteArray(IV_BYTES).also(random::nextBytes)
            val cipher = cipher(Cipher.ENCRYPT_MODE, password, salt, iv)
            val data = ByteArray(PREFIX_BYTES + plain.size + TAG_BYTES)
            salt.copyInto(data)
            iv.copyInto(data, SALT_BYTES)
            cipher.doFinal(plain, 0, plain.size, data, PREFIX_BYTES)
            return HEADER + Base64.getEncoder().encodeToString(data) + END
        } finally {
            plain.fill(0)
        }
    }

    /** 任何解密失败均拒绝，绝不把认证失败的输入当成旧版明文。 */
    fun decrypt(text: String, password: CharArray): String = decrypt(text, password, MAX_PLAIN_BYTES)

    internal fun decrypt(text: String, password: CharArray, maxBytes: Int): String {
        try {
            val start = if (text.startsWith('\uFEFF')) 1 else 0
            require(password.isNotEmpty() && text.length <= maxFileBytes(maxBytes))
            require(text.startsWith(HEADER, start) && text.endsWith(END))
            val body = text.substring(start + HEADER.length, text.length - END.length)
            require(body.length % 4 == 0)
            val data = Base64.getDecoder().decode(body)
            require(data.size >= PREFIX_BYTES + TAG_BYTES)
            checkSize(data.size - PREFIX_BYTES - TAG_BYTES, maxBytes)
            // Java 解码器会忽略最后一组中的填充位，只允许规范编码。
            if (body.endsWith('=')) {
                val tail = data.copyOfRange(data.size - data.size % 3, data.size)
                require(body.endsWith(Base64.getEncoder().encodeToString(tail)))
            }
            val salt = data.copyOfRange(0, SALT_BYTES)
            val iv = data.copyOfRange(SALT_BYTES, PREFIX_BYTES)
            val cipher = cipher(Cipher.DECRYPT_MODE, password, salt, iv)
            val plain = cipher.doFinal(data, PREFIX_BYTES, data.size - PREFIX_BYTES)
            return try {
                plain.decodeToString(throwOnInvalidSequence = true)
            } finally {
                plain.fill(0)
            }
        } catch (_: GeneralSecurityException) {
            throw IllegalArgumentException("口令错误或备份文件已损坏")
        } catch (_: IllegalArgumentException) {
            throw IllegalArgumentException("备份文件损坏或版本不受支持")
        }
    }

    internal class TooLarge : java.io.IOException()

    internal fun checkSize(size: Int, limit: Int) {
        if (size > limit) throw TooLarge()
    }

    private fun cipher(mode: Int, password: CharArray, salt: ByteArray, iv: ByteArray): Cipher {
        val spec = PBEKeySpec(password, salt, ITERATIONS, 256)
        val key = try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
        return try {
            Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BYTES * 8, iv))
                updateAAD(HEADER.encodeToByteArray())
            }
        } finally {
            key.fill(0)
        }
    }
}
