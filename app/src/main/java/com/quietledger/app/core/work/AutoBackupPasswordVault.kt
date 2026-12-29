package com.quietledger.app.core.work

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.nio.ByteBuffer
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** 设备密钥仅保护本机保存的口令。备份文件本身始终使用用户口令，换设备仍可恢复。 */
internal class AutoBackupPasswordVault(
    private val key: (create: Boolean) -> SecretKey = ::androidBackupKey,
) {
    fun seal(password: CharArray): String {
        require(isValid(password))
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(true))
        val iv = cipher.iv
        check(iv.size == IV_BYTES)
        val bytes = ByteArray(password.size * 2)
        return try {
            ByteBuffer.wrap(bytes).asCharBuffer().put(password)
            Base64.getEncoder().encodeToString(iv + cipher.doFinal(bytes))
        } finally {
            bytes.fill(0)
        }
    }

    fun open(sealed: String): CharArray {
        val data = Base64.getDecoder().decode(sealed)
        require(data.size > IV_BYTES + TAG_BITS / 8)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(false), GCMParameterSpec(TAG_BITS, data, 0, IV_BYTES))
        val bytes = cipher.doFinal(data, IV_BYTES, data.size - IV_BYTES)
        return try {
            require(bytes.size % 2 == 0)
            val password = CharArray(bytes.size / 2)
            ByteBuffer.wrap(bytes).asCharBuffer().get(password)
            if (!isValid(password)) {
                password.fill('\u0000')
                error("Invalid password")
            }
            password
        } finally {
            bytes.fill(0)
        }
    }

    companion object {
        const val MIN_LENGTH = 8
        private const val IV_BYTES = 12
        private const val TAG_BITS = 128

        fun isValid(password: CharArray) = password.size >= MIN_LENGTH && password.any { !it.isWhitespace() }
    }
}

private const val KEY_ALIAS = "quietledger_auto_backup_password_v1"
private const val KEYSTORE = "AndroidKeyStore"

private fun androidBackupKey(create: Boolean): SecretKey {
    val store = KeyStore.getInstance(KEYSTORE).apply { load(null) }
    (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
    check(create)
    val spec = KeyGenParameterSpec.Builder(
        KEY_ALIAS,
        KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
    )
        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
        .setKeySize(256)
        .build()
    return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE).run {
        init(spec)
        generateKey()
    }
}
