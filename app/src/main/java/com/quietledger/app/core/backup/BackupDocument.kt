package com.quietledger.app.core.backup

import android.content.ContentResolver
import android.net.Uri
import com.quietledger.app.core.backup.BackupEncryption.checkSize
import java.io.ByteArrayOutputStream
import java.io.IOException

/** 手动备份只使用系统文件选择器本次授予的读写权限，不保存 URI。 */
internal object BackupDocument {
    /** 加密文件需额外容纳 Base64、固定头和 GCM 标签。明文仍按原始上限校验。 */
    fun read(resolver: ContentResolver, uri: Uri, maxBytes: Int): String {
        val fileLimit = BackupEncryption.maxFileBytes(maxBytes)
        val bytes = resolver.openInputStream(uri)?.use { input ->
            val buffer = ByteArray(8192)
            val result = ByteArrayOutputStream()
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                checkSize(result.size() + count, fileLimit)
                result.write(buffer, 0, count)
            }
            result.toByteArray()
        } ?: throw IOException()
        val text = bytes.decodeToString(throwOnInvalidSequence = true)
        if (!BackupEncryption.isEncrypted(text)) checkSize(bytes.size, maxBytes)
        return text
    }

    fun write(resolver: ContentResolver, uri: Uri, text: String, maxBytes: Int) {
        BackupEncryption.requireEncryptedForWrite(text, maxBytes)
        val bytes = text.encodeToByteArray()
        val stream = resolver.openOutputStream(uri, "wt") ?: throw IOException()
        stream.use { it.write(bytes) }
    }
}
