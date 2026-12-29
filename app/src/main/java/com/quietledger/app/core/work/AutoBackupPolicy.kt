package com.quietledger.app.core.work

import com.quietledger.app.core.model.LedgerZone
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/**
 * 自动备份间隔选项：
 * - 小时档位（3h / 6h / 12h）：以用户设定时间（HH:mm）为锚点对齐周期。
 * - 天数档位（每天 / 自定义 1..30 天）：在设定时间（HH:mm）按天周期执行。
 */
enum class AutoBackupInterval(
    val key: String,
    val label: String,
    val shortLabel: String,
    val periodHours: Int?,
) {
    HOURS_3("3h", "每 3 小时", "3小时", 3),
    HOURS_6("6h", "每 6 小时", "6小时", 6),
    HOURS_12("12h", "每 12 小时", "12小时", 12),
    DAILY("daily", "每天", "每天", null),
    CUSTOM_DAYS("custom_days", "自定义天数", "自定义", null);

    val isHourly: Boolean get() = periodHours != null

    companion object {
        fun fromKey(key: String?): AutoBackupInterval =
            entries.firstOrNull { it.key == key } ?: DAILY
    }
}

/**
 * 自动备份保留份数档位（默认保留最近 5 份，0 表示不自动清理）。
 */
enum class AutoBackupRetention(val count: Int, val label: String) {
    KEEP_5(5, "保留 5 份"),
    KEEP_10(10, "保留 10 份"),
    KEEP_20(20, "保留 20 份"),
    UNLIMITED(0, "不清理");

    companion object {
        const val DEFAULT_COUNT = 5

        fun fromCount(count: Int): AutoBackupRetention =
            entries.firstOrNull { it.count == count } ?: KEEP_5
    }
}

/**
 * 自动备份配置与运行时状态快照。
 */
data class AutoBackupConfig(
    val enabled: Boolean = false,
    val treeUri: String? = null,
    val folderName: String? = null,
    val interval: AutoBackupInterval = AutoBackupInterval.DAILY,
    val customDays: Int = DEFAULT_CUSTOM_DAYS,
    val hour: Int = DEFAULT_HOUR,
    val minute: Int = DEFAULT_MINUTE,
    val retentionCount: Int = AutoBackupRetention.DEFAULT_COUNT,
    val lastBackupAt: Long = 0L,
    val nextScheduledAt: Long = 0L,
    val lastError: String? = null,
    val lastNotifiedFailureAt: Long = 0L,
    val hasPassword: Boolean = false,
) {
    companion object {
        const val DEFAULT_HOUR = 3
        const val DEFAULT_MINUTE = 0
        const val DEFAULT_CUSTOM_DAYS = 3
        const val MIN_CUSTOM_DAYS = 1
        const val MAX_CUSTOM_DAYS = 30
    }

    fun sanitized(): AutoBackupConfig = copy(
        customDays = customDays.coerceIn(MIN_CUSTOM_DAYS, MAX_CUSTOM_DAYS),
        hour = hour.coerceIn(0, 23),
        minute = minute.coerceIn(0, 59),
        retentionCount = if (retentionCount <= 0) 0 else retentionCount,
        lastError = AutoBackupError.sanitize(lastError),
    )

    fun effectiveDays(): Int = when (interval) {
        AutoBackupInterval.DAILY -> 1
        AutoBackupInterval.CUSTOM_DAYS -> customDays.coerceIn(MIN_CUSTOM_DAYS, MAX_CUSTOM_DAYS)
        else -> 0
    }

    fun cadenceSummary(): String = when (interval) {
        AutoBackupInterval.CUSTOM_DAYS -> "每 ${effectiveDays()} 天"
        else -> interval.label
    }
}

/** 只允许预定义的错误文案进入设置、通知和持久化状态，兼容升级前保存的任意异常消息。 */
internal object AutoBackupError {
    const val PASSWORD_REQUIRED = "自动备份已暂停，请设置备份口令"
    const val DIRECTORY = "目录授权已失效"
    const val WRITE = "备份失败，请检查目录权限和剩余空间"
    const val SAVE = "设置未保存，请检查口令和目录权限"
    const val RELEASE = "旧目录授权未能释放，下次启动时将重试"

    fun sanitize(value: String?): String? = when (value) {
        null, "" -> null
        PASSWORD_REQUIRED, DIRECTORY, WRITE, RELEASE -> value
        else -> WRITE
    }
}

/**
 * SAF 目录内自动备份文件元数据，用于跨 Provider 统一排序清理。
 */
data class AutoBackupFileMeta<T>(
    val item: T,
    val name: String,
    val lastModified: Long,
)

/**
 * 自动备份排程、文件名与滚动保留纯策略（无 Android/Context 依赖，可独立单测）。
 */
object AutoBackupPolicy {
    // 只轮换新格式的加密文件。旧版明文由用户自行保管或删除。
    const val FILE_PREFIX = "quietledger-auto-encrypted-"
    const val FILE_SUFFIX = ".json"
    const val FAILURE_NOTIFY_COOLDOWN_MS = 12L * 60L * 60L * 1000L

    private val FILE_TIME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
    private val NAME_STAMP_REGEX = Regex("""^quietledger-auto-encrypted-(\d{8}-\d{6})(?:-\d+| \(\d+\))?\.json$""")

    /** 生成自动备份文件名（精确到秒，避免同一分钟多次触发冲突）。 */
    fun backupFileName(nowMillis: Long, zone: ZoneId = LedgerZone.current): String {
        val stamp = ZonedDateTime.ofInstant(Instant.ofEpochMilli(nowMillis), zone).format(FILE_TIME_FMT)
        return "$FILE_PREFIX$stamp$FILE_SUFFIX"
    }

    /** 判断文件名是否为本功能生成的自动备份文件（绝不触碰手动备份或其他文件）。 */
    fun isAutoBackupFileName(name: String?): Boolean =
        name != null && NAME_STAMP_REGEX.matches(name)

    /**
     * 计算下一次计划触发时间戳（UTC millis）。
     *
     * @param afterBackupSuccess `true` 表示刚完成一次周期/补跑备份，需推进到下一周期；
     *                           `false` 表示用户保存/开启设置时的首次排程。
     */
    fun computeNextTriggerAt(
        nowMillis: Long,
        config: AutoBackupConfig,
        afterBackupSuccess: Boolean,
        zone: ZoneId = LedgerZone.current,
    ): Long {
        val safe = config.sanitized()
        val nowZdt = ZonedDateTime.ofInstant(Instant.ofEpochMilli(nowMillis), zone)
        val periodHours = safe.interval.periodHours
        if (periodHours != null) {
            return computeNextHourlySlot(
                nowZdt = nowZdt,
                nowMillis = nowMillis,
                anchorHour = safe.hour,
                anchorMinute = safe.minute,
                periodHours = periodHours,
                minLeadMillis = if (afterBackupSuccess) 60_000L else 0L,
            )
        }

        val days = safe.effectiveDays().coerceAtLeast(1)
        val today = nowZdt.toLocalDate()
        val todaySlot = today.atTime(safe.hour, safe.minute).atZone(zone)
        val todaySlotMillis = todaySlot.toInstant().toEpochMilli()

        if (!afterBackupSuccess) {
            return if (todaySlotMillis > nowMillis) {
                todaySlotMillis
            } else {
                today.plusDays(1L).atTime(safe.hour, safe.minute).atZone(zone).toInstant().toEpochMilli()
            }
        }

        // 刚完成一次周期备份或逾期补跑：按设定天数步进，同时避免在同一天锚点前补跑后跳过当天太远
        val nextDayOffset = if (nowMillis < todaySlotMillis) {
            (days - 1).coerceAtLeast(0).toLong()
        } else {
            days.toLong()
        }
        var target = today.plusDays(nextDayOffset).atTime(safe.hour, safe.minute).atZone(zone)
        if (target.toInstant().toEpochMilli() <= nowMillis) {
            target = today.plusDays(days.toLong()).atTime(safe.hour, safe.minute).atZone(zone)
        }
        return target.toInstant().toEpochMilli()
    }

    /** 是否已经到点（且尚未覆盖本次计划时间），用于冷启动与回到前台补跑。 */
    fun isOverdue(config: AutoBackupConfig, nowMillis: Long): Boolean =
        config.enabled &&
            !config.treeUri.isNullOrBlank() &&
            config.nextScheduledAt > 0L &&
            nowMillis >= config.nextScheduledAt

    /** 失败通知节流判断：仅在启用状态下，同一天（12 小时冷却窗口）不重复轰炸。 */
    fun shouldNotifyFailure(config: AutoBackupConfig, nowMillis: Long): Boolean {
        if (!config.enabled) return false
        if (config.lastNotifiedFailureAt <= 0L) return true
        return nowMillis - config.lastNotifiedFailureAt >= FAILURE_NOTIFY_COOLDOWN_MS
    }

    /**
     * 计算滚动清理应删除的旧备份列表：
     * - 仅匹配 [isAutoBackupFileName] 的文件；
     * - 优先按文件名内嵌时间戳降序，其次按 `lastModified`、文件名降序，保留前 [retentionCount] 份。
     */
    fun <T> filesToPrune(
        files: List<AutoBackupFileMeta<T>>,
        retentionCount: Int,
    ): List<T> {
        if (retentionCount <= 0) return emptyList()
        val matched = files.filter { isAutoBackupFileName(it.name) }
        if (matched.size <= retentionCount) return emptyList()
        val sortedNewestFirst = matched.sortedWith(
            compareByDescending<AutoBackupFileMeta<T>> { extractStampSortKey(it.name) }
                .thenByDescending { it.lastModified }
                .thenByDescending { it.name },
        )
        return sortedNewestFirst.drop(retentionCount).map { it.item }
    }

    private fun extractStampSortKey(name: String): String =
        NAME_STAMP_REGEX.matchEntire(name)?.groupValues?.getOrNull(1) ?: ""

    private fun computeNextHourlySlot(
        nowZdt: ZonedDateTime,
        nowMillis: Long,
        anchorHour: Int,
        anchorMinute: Int,
        periodHours: Int,
        minLeadMillis: Long,
    ): Long {
        val threshold = nowMillis + minLeadMillis
        var slot = nowZdt.toLocalDate().atTime(anchorHour, anchorMinute).atZone(nowZdt.zone)
        val step = periodHours.toLong()
        while (true) {
            val prev = slot.minusHours(step)
            if (prev.toInstant().toEpochMilli() > threshold) {
                slot = prev
            } else {
                break
            }
        }
        while (slot.toInstant().toEpochMilli() <= threshold) {
            slot = slot.plusHours(step)
        }
        return slot.toInstant().toEpochMilli()
    }
}
