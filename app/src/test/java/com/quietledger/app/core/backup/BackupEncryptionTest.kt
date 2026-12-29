package com.quietledger.app.core.backup

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class BackupEncryptionTest {
    private val password = charArrayOf('口', '令') + "🚲 with spaces ".toCharArray()
    private val text = """{"merchant":"测试书店","note":"存入 🎁"}"""

    @Test fun eachExportUsesFreshSaltAndIvAndRoundTripsWithoutTrimming() {
        val first = BackupEncryption.encrypt(text, password)
        val second = BackupEncryption.encrypt(text, password)
        fun data(file: String) = Base64.getDecoder().decode(file.substringAfter("\"data\":\"").substringBefore('"'))
        val one = data(first)
        val two = data(second)
        assertFalse(one.copyOfRange(0, 16).contentEquals(two.copyOfRange(0, 16)))
        assertFalse(one.copyOfRange(16, 28).contentEquals(two.copyOfRange(16, 28)))
        assertNotEquals(first, second)
        assertFalse(first.contains("测试书店"))
        assertFalse(first.contains("with spaces"))
        assertTrue(BackupEncryption.isEncrypted(first))
        assertTrue(BackupEncryption.isEncrypted("\uFEFF$first"))
        assertFalse(BackupEncryption.isEncrypted("\uFEFF$text"))
        assertEquals(text, BackupEncryption.decrypt("\uFEFF$first", password))
        assertArrayEquals("口令🚲 with spaces ".toCharArray(), password)
    }

    @Test fun wrongPasswordChangedDataAndUnsupportedHeadersNeverReturnPlaintext() {
        val file = BackupEncryption.encrypt(text, password)
        val data = file.substringAfter("\"data\":\"").substringBefore('"')
        val changed = data.replaceRange(40, 41, if (data[40] == 'A') "B" else "A")
        assertThrows(IllegalArgumentException::class.java) {
            BackupEncryption.decrypt(file, "口令🚲 with spaces".toCharArray())
        }
        for (bad in listOf(text, file.replace(data, changed), file.dropLast(1), file + "!",
            file.replace("600000", "999999999"), file.replace("\"version\":1", "\"version\":2"))) {
            val error = assertThrows(IllegalArgumentException::class.java) { BackupEncryption.decrypt(bad, password) }
            assertFalse(error.message.orEmpty().contains("with spaces"))
            assertFalse(error.message.orEmpty().contains("测试书店"))
        }
    }

    @Test fun blankPasswordsAndOversizeUtf8AreRejectedBeforeCreatingAFile() {
        assertThrows(IllegalArgumentException::class.java) { BackupEncryption.encrypt(text, charArrayOf()) }
        assertThrows(IllegalArgumentException::class.java) { BackupEncryption.encrypt(text, "        ".toCharArray()) }
        assertThrows(BackupEncryption.TooLarge::class.java) { BackupEncryption.encrypt("中", password, 2) }
    }
}
