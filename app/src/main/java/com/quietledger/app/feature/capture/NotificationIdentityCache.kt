package com.quietledger.app.feature.capture

import java.security.MessageDigest

/**
 * 进程内通知对象去重缓存（供 [LedgerNotificationListener] 拦截 HyperOS / Android 同一条通知的重复投递）。
 *
 * - 只保存不可逆 SHA-256 摘要，不在内存或日志留存明文通知文案（遵守 SPEC §2 隐私边界）；
 * - 以 `(packageName, sbnKey, notificationWhen, combinedText)` 为唯一键：
 *   - 若 `notificationWhen > 0`（绝大多数通知均有独立创建时间），在 [timedTtlMs] 内命中即视为同一条通知的重发/刷新；
 *   - 若 `notificationWhen <= 0`（极少数未填时间戳的通知），仅在 [zeroWhenBurstTtlMs] 短窗内防抖，避免误伤后续同金额新交易。
 */
class NotificationIdentityCache(
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val timedTtlMs: Long = DEFAULT_TIMED_TTL_MS,
    private val zeroWhenBurstTtlMs: Long = DEFAULT_ZERO_WHEN_BURST_MS,
) {
    private data class Entry(val recordedAtMs: Long, val hasWhen: Boolean)

    private val entries = object : LinkedHashMap<String, Entry>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>?): Boolean =
            size > maxEntries
    }

    @Synchronized
    fun isDuplicate(
        packageName: String,
        sbnKey: String,
        notificationWhen: Long,
        combinedText: String,
        nowElapsedMs: Long,
    ): Boolean {
        val digest = digestOf(packageName, sbnKey, notificationWhen, combinedText)
        val existing = entries[digest] ?: return false
        val ttl = if (existing.hasWhen) timedTtlMs else zeroWhenBurstTtlMs
        val expired = (nowElapsedMs - existing.recordedAtMs) > ttl
        if (expired) {
            entries.remove(digest)
            return false
        }
        return true
    }

    /** 若尚未见过则记入缓存并返回 `true`；若在有效期内置为重复并返回 `false`。 */
    @Synchronized
    fun markIfNew(
        packageName: String,
        sbnKey: String,
        notificationWhen: Long,
        combinedText: String,
        nowElapsedMs: Long,
    ): Boolean {
        if (isDuplicate(packageName, sbnKey, notificationWhen, combinedText, nowElapsedMs)) {
            return false
        }
        val digest = digestOf(packageName, sbnKey, notificationWhen, combinedText)
        entries[digest] = Entry(recordedAtMs = nowElapsedMs, hasWhen = notificationWhen > 0L)
        return true
    }

    @Synchronized
    fun clear() {
        entries.clear()
    }

    companion object {
        const val DEFAULT_MAX_ENTRIES: Int = 256
        const val DEFAULT_TIMED_TTL_MS: Long = 2L * 60L * 60L * 1000L
        const val DEFAULT_ZERO_WHEN_BURST_MS: Long = 3_000L

        internal fun digestOf(
            packageName: String,
            sbnKey: String,
            notificationWhen: Long,
            combinedText: String,
        ): String {
            val md = MessageDigest.getInstance("SHA-256")
            md.update(packageName.toByteArray(Charsets.UTF_8))
            md.update(0)
            md.update(sbnKey.toByteArray(Charsets.UTF_8))
            md.update(0)
            md.update(notificationWhen.toString().toByteArray(Charsets.UTF_8))
            md.update(0)
            md.update(combinedText.trim().toByteArray(Charsets.UTF_8))
            return md.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
