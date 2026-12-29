package com.quietledger.app.core.work

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import com.quietledger.app.core.backup.BackupEncryption
import java.io.IOException

internal interface AutoBackupGrants {
    fun persisted(): Set<String>
    fun take(tree: String)
    fun release(tree: String)
}

internal class SafAutoBackupGrants(context: Context) : AutoBackupGrants {
    private val resolver = context.contentResolver
    private val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION

    // 旧版本只有自动备份持久化读写目录树。不能清理单文件、树内文档或只读授权。
    override fun persisted(): Set<String> = resolver.persistedUriPermissions
        .filter { it.isReadPermission && it.isWritePermission && isTreeRoot(it.uri) }
        .mapTo(mutableSetOf()) { it.uri.toString() }

    override fun take(tree: String) {
        val uri = Uri.parse(tree)
        require(isTreeRoot(uri))
        resolver.takePersistableUriPermission(uri, flags)
    }

    override fun release(tree: String) {
        val uri = Uri.parse(tree)
        require(isTreeRoot(uri))
        resolver.releasePersistableUriPermission(uri, flags)
    }

    private fun isTreeRoot(uri: Uri): Boolean =
        uri.scheme == "content" && uri.pathSegments.size == 2 && DocumentsContract.isTreeUri(uri)
}

/** 直接查询 SAF，避免 DocumentFile 在查询失败时将提供方的异常消息写入日志。 */
object SafAutoBackupGateway : AutoBackupGateway {
    private fun root(tree: Uri): Uri =
        DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))

    override fun resolveFolderName(context: Context, treeUriString: String): String? = runCatching {
        val uri = root(Uri.parse(treeUriString))
        context.contentResolver.query(uri, arrayOf(Document.COLUMN_DISPLAY_NAME), null, null, null)
            ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
            ?.takeIf { it.isNotBlank() && !it.contains("://") }
    }.getOrNull()

    override fun verifyWritable(context: Context, treeUriString: String): Boolean = runCatching {
        if (treeUriString !in SafAutoBackupGrants(context).persisted()) return false
        val uri = root(Uri.parse(treeUriString))
        val columns = arrayOf(Document.COLUMN_MIME_TYPE, Document.COLUMN_FLAGS)
        context.contentResolver.query(uri, columns, null, null, null)?.use {
            it.moveToFirst() && it.getString(0) == Document.MIME_TYPE_DIR &&
                (it.getInt(1) and Document.FLAG_DIR_SUPPORTS_CREATE) != 0
        } == true
    }.getOrDefault(false)

    override fun writeAndPrune(
        context: Context,
        treeUriString: String,
        fileName: String,
        jsonText: String,
        retentionCount: Int,
    ): Int {
        BackupEncryption.requireEncryptedForWrite(jsonText)
        require(AutoBackupPolicy.isAutoBackupFileName(fileName))
        val resolver = context.contentResolver
        val tree = Uri.parse(treeUriString)
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val columns = arrayOf(
            Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE, Document.COLUMN_LAST_MODIFIED,
        )
        val existing = mutableListOf<AutoBackupFileMeta<Uri>>()
        val names = mutableSetOf<String>()
        resolver.query(children, columns, null, null, null)?.use { cursor ->
            while (cursor.moveToNext()) {
                val name = cursor.getString(1) ?: continue
                names.add(name)
                if (cursor.getString(2) == Document.MIME_TYPE_DIR || !AutoBackupPolicy.isAutoBackupFileName(name)) continue
                val doc = DocumentsContract.buildDocumentUriUsingTree(tree, cursor.getString(0))
                existing.add(AutoBackupFileMeta(doc, name, cursor.getLong(3)))
            }
        } ?: throw IOException()

        var uniqueName = fileName
        var index = 1
        while (uniqueName in names) {
            uniqueName = fileName.removeSuffix(".json") + "-${index++}.json"
        }
        val created = DocumentsContract.createDocument(resolver, root(tree), "application/json", uniqueName)
            ?: throw IOException()
        try {
            val output = resolver.openOutputStream(created, "wt") ?: throw IOException()
            output.use {
                it.write(jsonText.toByteArray(Charsets.UTF_8))
                it.flush()
            }
        } catch (error: Exception) {
            runCatching { DocumentsContract.deleteDocument(resolver, created) }
            throw error
        }

        if (retentionCount <= 0) return 0
        // 只删除写入之前已有的旧加密文件，系统时间回拨也保留本次成功的备份。
        val old = existing.filter { it.item != created }
        val victims = if (retentionCount == 1) old.map { it.item }
            else AutoBackupPolicy.filesToPrune(old, retentionCount - 1)
        return victims.count {
            runCatching { DocumentsContract.deleteDocument(resolver, it) }.getOrDefault(false)
        }
    }
}
