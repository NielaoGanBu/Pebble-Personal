package com.quietledger.app.core.work

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.documentfile.provider.DocumentFile
import com.quietledger.app.MainActivity
import com.quietledger.app.core.backup.BackupRepository
import com.quietledger.app.core.database.AppDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException

sealed class AutoBackupRunResult {
    data class Success(
        val fileName: String,
        val prunedCount: Int,
        val nextScheduledAt: Long,
    ) : AutoBackupRunResult()

    data object Skipped : AutoBackupRunResult()

    data class Failure(
        val reason: String,
        val notified: Boolean,
    ) : AutoBackupRunResult()
}

/**
 * 抽象 SAF 目录读写与清理网关，便于生产走 DocumentFile、单测注入临时目录。
 */
interface AutoBackupGateway {
    fun resolveFolderName(context: Context, treeUriString: String): String?
    fun verifyWritable(context: Context, treeUriString: String): Boolean
    fun writeAndPrune(
        context: Context,
        treeUriString: String,
        fileName: String,
        jsonText: String,
        retentionCount: Int,
    ): Int
}

object SafAutoBackupGateway : AutoBackupGateway {
    override fun resolveFolderName(context: Context, treeUriString: String): String? {
        val uri = runCatching { Uri.parse(treeUriString) }.getOrNull() ?: return null
        val docName = runCatching { DocumentFile.fromTreeUri(context, uri)?.name }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
        if (docName != null) return docName
        return uri.lastPathSegment
            ?.substringAfterLast(':')
            ?.substringAfterLast('/')
            ?.takeIf { it.isNotBlank() }
            ?: "已选目录"
    }

    override fun verifyWritable(context: Context, treeUriString: String): Boolean {
        val uri = runCatching { Uri.parse(treeUriString) }.getOrNull() ?: return false
        if (!hasPersistedReadWritePermission(context, uri)) return false
        val dir = runCatching { DocumentFile.fromTreeUri(context, uri) }.getOrNull() ?: return false
        return dir.exists() && dir.isDirectory && dir.canWrite()
    }

    override fun writeAndPrune(
        context: Context,
        treeUriString: String,
        fileName: String,
        jsonText: String,
        retentionCount: Int,
    ): Int {
        val uri = runCatching { Uri.parse(treeUriString) }.getOrNull()
            ?: throw IllegalStateException("自动备份目录地址无效")
        if (!hasPersistedReadWritePermission(context, uri)) {
            throw IllegalStateException("目录授权已失效，请重新选择备份文件夹")
        }
        val dir = DocumentFile.fromTreeUri(context, uri)
            ?.takeIf { it.exists() && it.isDirectory && it.canWrite() }
            ?: throw IllegalStateException("备份文件夹不存在或无写入权限")

        val uniqueName = resolveUniqueName(dir, fileName)
        val created = dir.createFile("application/json", uniqueName)
            ?: throw IOException("无法在所选目录创建备份文件")
        try {
            val out = context.contentResolver.openOutputStream(created.uri, "wt")
                ?: throw IOException("无法打开备份文件写入流")
            out.use { stream ->
                stream.write(jsonText.toByteArray(Charsets.UTF_8))
                stream.flush()
            }
        } catch (t: Throwable) {
            runCatching { created.delete() }
            throw t
        }

        if (retentionCount <= 0) return 0
        val metas = dir.listFiles()
            .asSequence()
            .filter { !it.isDirectory }
            .mapNotNull { doc ->
                val name = doc.name ?: return@mapNotNull null
                AutoBackupFileMeta(item = doc, name = name, lastModified = doc.lastModified())
            }
            .toList()
        var pruned = 0
        for (oldFile in AutoBackupPolicy.filesToPrune(metas, retentionCount)) {
            if (runCatching { oldFile.delete() }.getOrDefault(false)) {
                pruned++
            }
        }
        return pruned
    }

    private fun hasPersistedReadWritePermission(context: Context, uri: Uri): Boolean =
        runCatching {
            context.contentResolver.persistedUriPermissions.any {
                it.uri == uri && it.isReadPermission && it.isWritePermission
            }
        }.getOrDefault(false)

    private fun resolveUniqueName(dir: DocumentFile, fileName: String): String {
        if (dir.findFile(fileName) == null) return fileName
        val base = fileName.removeSuffix(AutoBackupPolicy.FILE_SUFFIX)
        for (idx in 1..20) {
            val candidate = "$base-$idx${AutoBackupPolicy.FILE_SUFFIX}"
            if (dir.findFile(candidate) == null) return candidate
        }
        return "$base-${System.nanoTime()}${AutoBackupPolicy.FILE_SUFFIX}"
    }
}

/**
 * 自动备份执行引擎：
 * - 只导出主账本 JSON（[BackupRepository.exportText]），不含存款基金；
 * - 全流程受互斥锁保护，防止冷启动/回到前台/WorkManager/手动触发并发写重；
 * - 成功静默；仅后台失败按冷却窗低打扰通知。
 */
object AutoBackupRunner {
    private const val TAG = "AutoBackupRunner"
    private const val CHANNEL_ID = "auto_backup_alerts"
    private const val CHANNEL_NAME = "自动备份异常提醒"
    private const val NOTIFICATION_ID = 4102

    private val runMutex = Mutex()

    /** 持久化 SAF 目录树授权并返回 `(treeUriString, folderName)`。 */
    fun persistTreePermission(
        context: Context,
        treeUri: Uri,
        gateway: AutoBackupGateway = SafAutoBackupGateway,
    ): Pair<String, String?> {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        runCatching { context.contentResolver.takePersistableUriPermission(treeUri, flags) }
        val uriString = treeUri.toString()
        val folderName = gateway.resolveFolderName(context, uriString)
        return uriString to folderName
    }

    suspend fun runScheduled(
        context: Context,
        db: AppDatabase,
        nowMillis: Long = System.currentTimeMillis(),
        gateway: AutoBackupGateway = SafAutoBackupGateway,
    ): AutoBackupRunResult = runMutex.withLock {
        val config = AutoBackupStore.load(context)
        if (!config.enabled || config.treeUri.isNullOrBlank()) {
            return@withLock AutoBackupRunResult.Skipped
        }
        executeLocked(context, db, config, nowMillis, isManual = false, gateway = gateway)
    }

    suspend fun runIfOverdue(
        context: Context,
        db: AppDatabase,
        nowMillis: Long = System.currentTimeMillis(),
        gateway: AutoBackupGateway = SafAutoBackupGateway,
    ): AutoBackupRunResult {
        if (!AutoBackupPolicy.isOverdue(AutoBackupStore.load(context), nowMillis)) {
            return AutoBackupRunResult.Skipped
        }
        return runMutex.withLock {
            val latest = AutoBackupStore.load(context)
            if (!AutoBackupPolicy.isOverdue(latest, nowMillis)) {
                return@withLock AutoBackupRunResult.Skipped
            }
            executeLocked(context, db, latest, nowMillis, isManual = false, gateway = gateway)
        }
    }

    suspend fun runNow(
        context: Context,
        db: AppDatabase,
        nowMillis: Long = System.currentTimeMillis(),
        gateway: AutoBackupGateway = SafAutoBackupGateway,
    ): AutoBackupRunResult = runMutex.withLock {
        val config = AutoBackupStore.load(context)
        if (config.treeUri.isNullOrBlank()) {
            return@withLock AutoBackupRunResult.Failure("请先选择自动备份文件夹", notified = false)
        }
        executeLocked(context, db, config, nowMillis, isManual = true, gateway = gateway)
    }

    private suspend fun executeLocked(
        context: Context,
        db: AppDatabase,
        config: AutoBackupConfig,
        nowMillis: Long,
        isManual: Boolean,
        gateway: AutoBackupGateway,
    ): AutoBackupRunResult {
        val appContext = context.applicationContext
        val uriString = config.treeUri
            ?: return AutoBackupRunResult.Failure("未选择自动备份文件夹", notified = false)
        val fileName = AutoBackupPolicy.backupFileName(nowMillis)
        return try {
            val (prunedCount, resolvedName) = withContext(Dispatchers.IO) {
                val jsonText = BackupRepository(db, appContext.contentResolver).exportText(nowMillis)
                if (jsonText.isBlank()) throw IOException("导出的账本数据为空")
                val pruned = gateway.writeAndPrune(
                    context = appContext,
                    treeUriString = uriString,
                    fileName = fileName,
                    jsonText = jsonText,
                    retentionCount = config.retentionCount,
                )
                val folderName = gateway.resolveFolderName(appContext, uriString)
                pruned to folderName
            }

            val nextAt = when {
                !config.enabled -> 0L
                !isManual -> AutoBackupPolicy.computeNextTriggerAt(nowMillis, config, afterBackupSuccess = true)
                config.nextScheduledAt > nowMillis -> config.nextScheduledAt
                else -> AutoBackupPolicy.computeNextTriggerAt(nowMillis, config, afterBackupSuccess = false)
            }
            AutoBackupStore.update(appContext) { latest ->
                latest.copy(
                    folderName = resolvedName ?: latest.folderName,
                    lastBackupAt = nowMillis,
                    nextScheduledAt = if (latest.enabled) nextAt else 0L,
                    lastError = null,
                )
            }
            if (config.enabled) {
                AutoBackupWorker.syncSchedule(appContext, nowMillis = nowMillis)
            }
            AutoBackupRunResult.Success(fileName = fileName, prunedCount = prunedCount, nextScheduledAt = nextAt)
        } catch (t: Throwable) {
            val reason = t.message?.takeIf { it.isNotBlank() } ?: "自动备份写入失败"
            Log.w(TAG, "auto backup failed (manual=$isManual)")
            val latestBeforeNotify = AutoBackupStore.load(appContext)
            val notified = !isManual &&
                AutoBackupPolicy.shouldNotifyFailure(latestBeforeNotify, nowMillis) &&
                notifyFailure(appContext, reason)
            val nextAt = when {
                !config.enabled -> 0L
                !isManual -> AutoBackupPolicy.computeNextTriggerAt(nowMillis, config, afterBackupSuccess = true)
                else -> config.nextScheduledAt
            }
            AutoBackupStore.update(appContext) { latest ->
                latest.copy(
                    nextScheduledAt = if (latest.enabled) nextAt else 0L,
                    lastError = reason,
                    lastNotifiedFailureAt = if (notified) nowMillis else latest.lastNotifiedFailureAt,
                )
            }
            if (config.enabled && !isManual) {
                AutoBackupWorker.syncSchedule(appContext, nowMillis = nowMillis)
            }
            AutoBackupRunResult.Failure(reason = reason, notified = notified)
        }
    }

    internal fun notifyFailure(context: Context, reason: String): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return false
        if (mgr.getNotificationChannel(CHANNEL_ID) == null) {
            mgr.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_DEFAULT).apply {
                    description = "仅在自动备份写入失败或目录权限失效时提醒"
                },
            )
        }
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            context,
            NOTIFICATION_ID,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val detail = "$reason，请前往「我的 → 自动备份」检查目录权限"
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("轻账自动备份失败")
            .setContentText(detail)
            .setStyle(NotificationCompat.BigTextStyle().bigText(detail))
            .setContentIntent(pi)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .build()
        return runCatching {
            mgr.notify(NOTIFICATION_ID, notification)
            true
        }.getOrDefault(false)
    }
}
