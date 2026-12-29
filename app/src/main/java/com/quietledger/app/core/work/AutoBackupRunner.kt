package com.quietledger.app.core.work

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import com.quietledger.app.MainActivity
import com.quietledger.app.core.backup.BackupEncryption
import com.quietledger.app.core.backup.BackupRepository
import com.quietledger.app.core.database.AppDatabase
import kotlinx.coroutines.CancellationException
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
 * SAF 写入层只接收加密后的备份文件，单测可注入临时目录。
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

    /** 和自动、补跑、立即备份共用同一把锁，保存期间不会向刚解除绑定的目录写入。 */
    internal suspend fun saveSettings(
        context: Context,
        draft: AutoBackupConfig,
        password: CharArray?,
        gateway: AutoBackupGateway = SafAutoBackupGateway,
        grants: AutoBackupGrants = SafAutoBackupGrants(context),
        vault: AutoBackupPasswordVault = AutoBackupPasswordVault(),
    ): AutoBackupConfig = try {
        withContext(Dispatchers.IO) {
            runMutex.withLock {
                val previous = AutoBackupStore.load(context)
                val tree = draft.treeUri
                require(!draft.enabled || !tree.isNullOrBlank())
                val wrapped = when {
                    tree == null -> null
                    password != null -> vault.seal(password)
                    previous.lastError == AutoBackupError.PASSWORD_REQUIRED -> null
                    else -> AutoBackupStore.wrappedPassword(context)
                }
                val verify = tree != null && (draft.enabled || tree != previous.treeUri || password != null)
                if (verify) vault.open(requireNotNull(wrapped)).fill('\u0000')
                var acquired: String? = null
                val saved = try {
                    if (tree != null && verify) {
                        if (tree !in grants.persisted()) {
                            // 请求可能在系统已记住授权后才报错，失败时也要检查本次新增的授权。
                            acquired = tree
                            grants.take(tree)
                        }
                        check(gateway.verifyWritable(context, tree))
                    }
                    val config = draft.sanitized().copy(
                        folderName = when {
                            tree == null -> null
                            verify -> gateway.resolveFolderName(context, tree)
                            else -> previous.folderName
                        },
                        lastBackupAt = previous.lastBackupAt,
                        lastNotifiedFailureAt = previous.lastNotifiedFailureAt,
                        lastError = null,
                    )
                    val nextAt = if (config.enabled) {
                        AutoBackupPolicy.computeNextTriggerAt(System.currentTimeMillis(), config, false)
                    } else 0L
                    AutoBackupStore.commitSettings(context, config.copy(nextScheduledAt = nextAt), wrapped)
                } catch (e: Exception) {
                    acquired?.let { treeToRelease ->
                        runCatching {
                            if (treeToRelease in grants.persisted()) grants.release(treeToRelease)
                        }
                    }
                    throw e
                }
                val result = if (releaseUnused(grants, saved.treeUri)) saved else {
                    AutoBackupStore.update(context) { it.copy(lastError = AutoBackupError.RELEASE) }
                }
                AutoBackupWorker.syncSchedule(context)
                result
            }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        // 不将 Keystore、目录提供方或系统异常中的路径和参数带出保存边界。
        throw IllegalStateException(AutoBackupError.SAVE)
    } finally {
        password?.fill('\u0000')
    }

    /** 升级时处理旧版残留的读写目录树，也重试上次保存后未完成的释放。 */
    internal suspend fun reconcilePermissions(
        context: Context,
        grants: AutoBackupGrants = SafAutoBackupGrants(context),
    ) = withContext(Dispatchers.IO) {
        runMutex.withLock {
            val current = AutoBackupStore.load(context)
            val complete = releaseUnused(grants, current.treeUri)
            if (complete && current.lastError == AutoBackupError.RELEASE) {
                AutoBackupStore.update(context) { it.copy(lastError = null) }
            } else if (!complete && current.lastError == null) {
                AutoBackupStore.update(context) { it.copy(lastError = AutoBackupError.RELEASE) }
            }
            Unit
        }
    }

    private fun releaseUnused(grants: AutoBackupGrants, keep: String?): Boolean {
        val persisted = runCatching { grants.persisted() }.getOrNull() ?: return false
        var success = true
        for (tree in persisted) {
            if (tree != keep && runCatching { grants.release(tree) }.isFailure) success = false
        }
        return success
    }

    internal suspend fun runScheduled(
        context: Context,
        db: AppDatabase,
        nowMillis: Long = System.currentTimeMillis(),
        gateway: AutoBackupGateway = SafAutoBackupGateway,
        vault: AutoBackupPasswordVault = AutoBackupPasswordVault(),
    ): AutoBackupRunResult = runMutex.withLock {
        val config = AutoBackupStore.load(context)
        if (!config.enabled || config.treeUri.isNullOrBlank()) {
            return@withLock AutoBackupRunResult.Skipped
        }
        executeLocked(context, db, config, nowMillis, false, gateway, vault)
    }

    internal suspend fun runIfOverdue(
        context: Context,
        db: AppDatabase,
        nowMillis: Long = System.currentTimeMillis(),
        gateway: AutoBackupGateway = SafAutoBackupGateway,
        vault: AutoBackupPasswordVault = AutoBackupPasswordVault(),
    ): AutoBackupRunResult {
        if (!AutoBackupPolicy.isOverdue(AutoBackupStore.load(context), nowMillis)) {
            return AutoBackupRunResult.Skipped
        }
        return runMutex.withLock {
            val latest = AutoBackupStore.load(context)
            if (!AutoBackupPolicy.isOverdue(latest, nowMillis)) {
                return@withLock AutoBackupRunResult.Skipped
            }
            executeLocked(context, db, latest, nowMillis, false, gateway, vault)
        }
    }

    internal suspend fun runNow(
        context: Context,
        db: AppDatabase,
        nowMillis: Long = System.currentTimeMillis(),
        gateway: AutoBackupGateway = SafAutoBackupGateway,
        vault: AutoBackupPasswordVault = AutoBackupPasswordVault(),
    ): AutoBackupRunResult = runMutex.withLock {
        val config = AutoBackupStore.load(context)
        if (config.treeUri.isNullOrBlank()) {
            return@withLock AutoBackupRunResult.Failure("请先选择自动备份文件夹", notified = false)
        }
        executeLocked(context, db, config, nowMillis, true, gateway, vault)
    }

    private class PasswordUnavailable : Exception()

    private suspend fun executeLocked(
        context: Context,
        db: AppDatabase,
        config: AutoBackupConfig,
        nowMillis: Long,
        isManual: Boolean,
        gateway: AutoBackupGateway,
        vault: AutoBackupPasswordVault,
    ): AutoBackupRunResult {
        val appContext = context.applicationContext
        val uriString = config.treeUri
            ?: return AutoBackupRunResult.Failure("未选择自动备份文件夹", notified = false)
        val fileName = AutoBackupPolicy.backupFileName(nowMillis)
        return try {
            val prunedCount = withContext(Dispatchers.IO) {
                val password = try {
                    vault.open(requireNotNull(AutoBackupStore.wrappedPassword(appContext)))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    throw PasswordUnavailable()
                }
                val encrypted = try {
                    if (!gateway.verifyWritable(appContext, uriString)) throw SecurityException()
                    val json = BackupRepository(db, appContext.contentResolver).exportText(nowMillis)
                    if (json.isBlank()) throw IOException()
                    BackupEncryption.encrypt(json, password)
                } finally {
                    password.fill('\u0000')
                }
                gateway.writeAndPrune(
                    context = appContext,
                    treeUriString = uriString,
                    fileName = fileName,
                    jsonText = encrypted,
                    retentionCount = config.retentionCount,
                )
            }

            val nextAt = when {
                !config.enabled -> 0L
                !isManual -> AutoBackupPolicy.computeNextTriggerAt(nowMillis, config, afterBackupSuccess = true)
                config.nextScheduledAt > nowMillis -> config.nextScheduledAt
                else -> AutoBackupPolicy.computeNextTriggerAt(nowMillis, config, afterBackupSuccess = false)
            }
            AutoBackupStore.update(appContext) { latest ->
                latest.copy(
                    lastBackupAt = nowMillis,
                    nextScheduledAt = if (latest.enabled) nextAt else 0L,
                    lastError = null,
                )
            }
            if (config.enabled) {
                AutoBackupWorker.syncSchedule(appContext, nowMillis = nowMillis)
            }
            AutoBackupRunResult.Success(fileName = fileName, prunedCount = prunedCount, nextScheduledAt = nextAt)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val reason = when (e) {
                is PasswordUnavailable -> AutoBackupError.PASSWORD_REQUIRED
                is SecurityException -> AutoBackupError.DIRECTORY
                else -> AutoBackupError.WRITE
            }
            Log.w(TAG, "Auto backup failed")
            val latestBeforeNotify = AutoBackupStore.load(appContext)
            val notified = !isManual &&
                AutoBackupPolicy.shouldNotifyFailure(latestBeforeNotify, nowMillis) &&
                runCatching { notifyFailure(appContext) }.getOrDefault(false)
            val nextAt = when {
                !config.enabled || e is PasswordUnavailable -> 0L
                !isManual -> AutoBackupPolicy.computeNextTriggerAt(nowMillis, config, afterBackupSuccess = true)
                else -> config.nextScheduledAt
            }
            AutoBackupStore.update(appContext) { latest ->
                latest.copy(
                    enabled = latest.enabled && e !is PasswordUnavailable,
                    nextScheduledAt = if (latest.enabled) nextAt else 0L,
                    lastError = reason,
                    lastNotifiedFailureAt = if (notified) nowMillis else latest.lastNotifiedFailureAt,
                )
            }
            if (config.enabled && (!isManual || e is PasswordUnavailable)) {
                AutoBackupWorker.syncSchedule(appContext, nowMillis = nowMillis)
            }
            AutoBackupRunResult.Failure(reason = reason, notified = notified)
        }
    }

    internal fun notifyFailure(context: Context): Boolean {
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
        val detail = "请前往「我的 → 自动备份」检查设置"
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("轻账自动备份失败")
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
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
