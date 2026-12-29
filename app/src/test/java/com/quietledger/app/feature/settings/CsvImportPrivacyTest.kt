package com.quietledger.app.feature.settings

import com.quietledger.app.core.backup.CsvImportPreview
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class CsvImportPrivacyTest {
    @Test fun providerAndParserExceptionsNeverReachHintsOrPreview() = runBlocking {
        val hints = mutableListOf<String>()
        val text = readCsvForImport({ hints.add(it) }) {
            throw IOException("content://example.invalid/private/statement.csv")
        }
        assertNull(text)
        assertEquals(listOf("读取 CSV 文件失败，请检查文件和读取权限"), hints)
        val preview = previewCsvForImport("虚构账单,20.50") { error("解析失败 $it") }
        assertEquals(CsvImportPreview(headerError = "解析 CSV 失败，请检查表头和文件格式"), preview)
    }

    @Test fun validInputHeaderHintsAndCancellationPassThroughUnchanged() = runBlocking {
        val csv = "时间,金额\r\n示例,15.00"
        assertEquals(csv, readCsvForImport({ error(it) }) { csv.byteInputStream() })
        val header = CsvImportPreview(headerError = "表头须为指定格式")
        assertSame(header, previewCsvForImport(csv) {
            assertEquals(csv, it)
            header
        })
        val cancelled = runCatching {
            previewCsvForImport(csv) { throw CancellationException("dismissed") }
        }.exceptionOrNull()
        assertTrue(cancelled is CancellationException)
    }

    @Test fun csvBodyAndEditorStayOutOfSavedState() {
        val path = "src/main/java/com/quietledger/app/feature/settings/CsvImportSheet.kt"
        val source = listOf(File(path), File("app", path)).first { it.isFile }.readText()
        assertTrue("var csvText by remember {" in source)
        assertFalse("rememberSaveable" in source)
        assertTrue(Regex("""LocalSaveableStateRegistry provides null\)\s*\{\s*BasicTextField\(\s*value = csvText""")
            .containsMatchIn(source))
    }
}
