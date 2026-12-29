package com.quietledger.app.core.work

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 自动备份持久化配置仓库（SharedPreferences），并用轻量修订计数通知设置页即时刷新。
 */
object AutoBackupStore {
    private const val PREFS_NAME = "quietledger_auto_backup_prefs"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_TREE_URI = "tree_uri"
    private const val KEY_FOLDER_NAME = "folder_name"
    private const val KEY_INTERVAL = "interval"
    private const val KEY_CUSTOM_DAYS = "custom_days"
    private const val KEY_HOUR = "hour"
    private const val KEY_MINUTE = "minute"
    private const val KEY_RETENTION_COUNT = "retention_count"
    private const val KEY_LAST_BACKUP_AT = "last_backup_at"
    private const val KEY_NEXT_SCHEDULED_AT = "next_scheduled_at"
    private const val KEY_LAST_ERROR = "last_error"
    private const val KEY_LAST_NOTIFIED_FAILURE_AT = "last_notified_failure_at"
    private const val KEY_WRAPPED_PASSWORD = "wrapped_password_v1"

    private val _revision = MutableStateFlow(0L)
    val revision: StateFlow<Long> = _revision.asStateFlow()

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    internal fun wrappedPassword(context: Context): String? =
        prefs(context).getString(KEY_WRAPPED_PASSWORD, null)?.takeIf { it.isNotBlank() }

    @Synchronized
    fun load(context: Context): AutoBackupConfig {
        val p = prefs(context)
        val stored = AutoBackupConfig(
            enabled = p.getBoolean(KEY_ENABLED, false),
            treeUri = p.getString(KEY_TREE_URI, null)?.takeIf { it.isNotBlank() },
            folderName = p.getString(KEY_FOLDER_NAME, null)?.takeIf { it.isNotBlank() },
            interval = AutoBackupInterval.fromKey(p.getString(KEY_INTERVAL, null)),
            customDays = p.getInt(KEY_CUSTOM_DAYS, AutoBackupConfig.DEFAULT_CUSTOM_DAYS),
            hour = p.getInt(KEY_HOUR, AutoBackupConfig.DEFAULT_HOUR),
            minute = p.getInt(KEY_MINUTE, AutoBackupConfig.DEFAULT_MINUTE),
            retentionCount = p.getInt(KEY_RETENTION_COUNT, AutoBackupRetention.DEFAULT_COUNT),
            lastBackupAt = p.getLong(KEY_LAST_BACKUP_AT, 0L),
            nextScheduledAt = p.getLong(KEY_NEXT_SCHEDULED_AT, 0L),
            lastError = p.getString(KEY_LAST_ERROR, null),
            lastNotifiedFailureAt = p.getLong(KEY_LAST_NOTIFIED_FAILURE_AT, 0L),
        )
        val wrapped = wrappedPassword(context)
        val safe = stored.forStorage(wrapped)
        // 冷启动、旧任务和手动执行均从这里经过。迁移时保留已绑定目录和上次备份信息。
        if (safe.lastError != stored.lastError || safe.enabled != stored.enabled) {
            edit(context, safe, wrapped).apply()
        }
        return safe
    }

    private fun AutoBackupConfig.forStorage(wrapped: String?): AutoBackupConfig {
        val safe = sanitized().copy(hasPassword = !wrapped.isNullOrBlank())
        if (!safe.enabled || safe.hasPassword) return safe
        return safe.copy(enabled = false, nextScheduledAt = 0L, lastError = AutoBackupError.PASSWORD_REQUIRED)
    }

    @Synchronized
    fun save(context: Context, config: AutoBackupConfig): AutoBackupConfig {
        val wrapped = wrappedPassword(context)
        val safe = config.forStorage(wrapped)
        edit(context, safe, wrapped).apply()
        _revision.value = _revision.value + 1L
        return safe
    }

    /** 在 IO 线程一次提交目录、排程及密封口令，确认落盘后才能释放旧授权。 */
    @Synchronized
    internal fun commitSettings(context: Context, config: AutoBackupConfig, wrapped: String?): AutoBackupConfig {
        val previous = load(context)
        val previousWrapped = wrappedPassword(context)
        val safe = config.forStorage(wrapped)
        if (!edit(context, safe, wrapped).commit()) {
            // SharedPreferences 在磁盘失败前已经更新了内存视图。
            edit(context, previous, previousWrapped).apply()
            error("Auto backup settings unavailable")
        }
        _revision.value = _revision.value + 1L
        return safe
    }

    private fun edit(context: Context, safe: AutoBackupConfig, wrapped: String?): SharedPreferences.Editor =
        prefs(context).edit().apply {
            putString(KEY_WRAPPED_PASSWORD, wrapped)
            putBoolean(KEY_ENABLED, safe.enabled)
            if (safe.treeUri != null) putString(KEY_TREE_URI, safe.treeUri) else remove(KEY_TREE_URI)
            if (safe.folderName != null) putString(KEY_FOLDER_NAME, safe.folderName) else remove(KEY_FOLDER_NAME)
            putString(KEY_INTERVAL, safe.interval.key)
            putInt(KEY_CUSTOM_DAYS, safe.customDays)
            putInt(KEY_HOUR, safe.hour)
            putInt(KEY_MINUTE, safe.minute)
            putInt(KEY_RETENTION_COUNT, safe.retentionCount)
            putLong(KEY_LAST_BACKUP_AT, safe.lastBackupAt)
            putLong(KEY_NEXT_SCHEDULED_AT, safe.nextScheduledAt)
            if (safe.lastError != null) putString(KEY_LAST_ERROR, safe.lastError) else remove(KEY_LAST_ERROR)
            putLong(KEY_LAST_NOTIFIED_FAILURE_AT, safe.lastNotifiedFailureAt)
        }

    @Synchronized
    fun update(context: Context, transform: (AutoBackupConfig) -> AutoBackupConfig): AutoBackupConfig =
        save(context, transform(load(context)))

    fun clearForTest(context: Context) {
        prefs(context).edit().clear().commit()
        _revision.value = _revision.value + 1L
    }
}
