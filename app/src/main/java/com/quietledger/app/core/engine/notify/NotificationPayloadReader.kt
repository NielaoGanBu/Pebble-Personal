package com.quietledger.app.core.engine.notify

import android.app.Notification
import android.service.notification.StatusBarNotification
import com.quietledger.app.core.database.entity.PendingSignalEntity
import com.quietledger.app.core.model.SignalSource
import com.quietledger.app.core.model.TimeWindows
import com.quietledger.app.core.privacy.SensitiveText

/**
 * `StatusBarNotification` → [NotificationPayload] 的唯一转换点。先过滤敏感通知，再选择展示文本；
 * 折叠通知的金额常在 `EXTRA_TEXT_LINES` 或同 `groupKey` 子通知里，`groupKey == null` 时不合并外部通知。
 */
object NotificationPayloadReader {

    /** 系统同时投递子通知时，摘要只是展示副本。只检查分组元数据，绝不展开其他通知正文。 */
    internal fun readBank(sbn: StatusBarNotification, active: () -> List<StatusBarNotification>): NotificationPayload? {
        fun summary(n: StatusBarNotification) = n.notification.flags and Notification.FLAG_GROUP_SUMMARY != 0
        if (summary(sbn) && active().any {
                it.packageName == sbn.packageName && !summary(it) &&
                    GroupMergeRules.shouldMerge(sbn.groupKey, sbn.key, it.groupKey, it.key)
            }) return null
        return read(sbn).takeUnless { it.combinedText.isBlank() || it.isSensitive }
    }

    fun read(sbn: StatusBarNotification, active: List<StatusBarNotification> = emptyList()): NotificationPayload {
        val own = readNotice(sbn) ?: return NotificationPayload(sbn.packageName, postTime = sbn.postTime, groupKey = sbn.groupKey)
        // 折叠行可能是同额的两笔交易，保留次数。展开文本和正文只取一份。
        if (BankApp.forPackage(sbn.packageName) != null) {
            return NotificationPayload(sbn.packageName, own.title, own.text, own.lines, sbn.postTime, sbn.groupKey)
        }
        // 先筛后读：白名单外包名与不同组通知不进候选集，extract 绝不触碰它们的 extras。
        val siblings = active.filter {
            it.packageName == sbn.packageName && PackageWhitelist.isAllowed(it.packageName) && sbn.groupKey != null &&
                GroupMergeRules.shouldMerge(sbn.groupKey, sbn.key, it.groupKey, it.key)
        }
        return assemblePayload(own, siblings.mapNotNull(::readNotice), sbn.postTime)
    }

    internal fun readNotice(sbn: StatusBarNotification): NotificationNotice? {
        if (!PackageWhitelist.isAllowed(sbn.packageName)) return null
        val extras = sbn.notification?.extras ?: return null
        fun value(key: String) = extras.getCharSequence(key)?.toString().orEmpty()
        val title = value(Notification.EXTRA_TITLE)
        val text = value(Notification.EXTRA_TEXT)
        val lines = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
            ?.mapNotNull { it?.toString()?.takeIf(String::isNotBlank) }.orEmpty()
        val bigText = value(Notification.EXTRA_BIG_TEXT)
        // 展开标题、摘要和长正文仅作排除依据。即使有逐行文本，也不能跳过长正文里的认证提示。
        val secondary = listOf(value(Notification.EXTRA_TITLE_BIG), bigText, value(Notification.EXTRA_SUB_TEXT),
            value(Notification.EXTRA_SUMMARY_TEXT), value(Notification.EXTRA_INFO_TEXT))
        if (secondary.any(String::isNotBlank) && SensitiveText.isSensitive(secondary.joinToString("\n"))) return null
        return NotificationNotice(sbn.packageName, sbn.key, sbn.groupKey, title, text,
            lines.ifEmpty { listOf(bigText).filter(String::isNotBlank) }).takeUnless { it.isSensitive }
    }

    /** 电商信号 → `pending_signals` 实体；`consumed` 恒为 false，交由融合引擎消费。 */
    fun toEntity(event: NotifyEvent.EcommerceSignal): PendingSignalEntity =
        signalEntity(event.signal.source, event.signal.merchantHint, event.signal.packageName, event.signal.capturedAt)

    /** 页面/无障碍抓到的纯文本也复用同一入口，避免各处重复 +60s 计算。 */
    fun signalEntity(
        source: SignalSource, merchantHint: String, packageName: String, capturedAt: Long
    ): PendingSignalEntity = PendingSignalEntity(
        source = source, merchantHint = merchantHint, packageName = packageName,
        capturedAt = capturedAt, expiresAt = capturedAt + TimeWindows.SIGNAL_EXPIRE_MS, consumed = false)
}
