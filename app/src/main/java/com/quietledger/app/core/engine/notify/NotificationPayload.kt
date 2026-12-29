package com.quietledger.app.core.engine.notify

import com.quietledger.app.core.privacy.SensitiveText

/**
 * 从 `StatusBarNotification` 摘出来的纯 Kotlin 快照（不引用任何 android.*），
 * 便于在 JVM 单测里逐字回放真实通知文本。
 */
data class NotificationPayload(
    val packageName: String,
    val title: String = "",
    val text: String = "",
    /** 逐条通知文本（每条通知的正文与各行各算一条），顺序即展示顺序；绝不跨条拼串。 */
    val textLines: List<String> = emptyList(),
    val postTime: Long,
    val groupKey: String? = null
) {
    init { require(packageName.isNotBlank()) { "packageName 不可为空" } }

    /** 合并顺序固定 title → textLines → text，去重保序；金额常只在 textLines 里。 */
    val combinedText: String by lazy {
        (listOf(title) + textLines + listOf(text))
            .map { it.trim() }.filter { it.isNotEmpty() }.distinct().joinToString(" ")
    }

    // 折叠正文、标题和展开行必须在拆行前一起检查，避免单独一行看似正常的扣款被放行。
    internal val isSensitive: Boolean by lazy { sensitiveNotice(title, text, textLines) }
}

// 不先去重。标题与折叠正文可能共同组成一个标签，展开行也可能将标签拆开。
private fun sensitiveNotice(title: String, text: String, lines: List<String>): Boolean =
    SensitiveText.isSensitive("$title\n$text") ||
        (lines.isNotEmpty() && SensitiveText.isSensitive((listOf(title) + lines + text).joinToString("\n")))

/**
 * 折叠通知的同组判定（SPEC §2 隐私硬护栏）：**`groupKey == null` 时绝不合并**。
 * Android 对未分组通知返回 null，直接比较 `null == null` 会把全部未分组通知读进来。
 */
object GroupMergeRules {
    fun shouldMerge(selfGroupKey: String?, selfKey: String, otherGroupKey: String?, otherKey: String): Boolean =
        selfGroupKey != null && otherGroupKey == selfGroupKey && otherKey != selfKey
}

/** 通知纯 Kotlin 快照，让折叠合并规则可在 JVM 上直接验证。 */
data class NotificationNotice(
    val packageName: String,
    val key: String,
    val groupKey: String?,
    val title: String = "",
    val text: String = "",
    val lines: List<String> = emptyList()
) {
    internal val isSensitive: Boolean by lazy { sensitiveNotice(title, text, lines) }
}

/** `groupKey == null` 时只取自身，绝不碰任何外部通知；子通知正文按条保留，不先拼串。 */
fun assemblePayload(self: NotificationNotice, active: List<NotificationNotice>, postTime: Long): NotificationPayload {
    if (self.isSensitive) return NotificationPayload(self.packageName, postTime = postTime, groupKey = self.groupKey)
    val others = active.filter { it.packageName == self.packageName &&
        GroupMergeRules.shouldMerge(self.groupKey, self.key, it.groupKey, it.key) &&
        // 合并时会丢弃子通知标题，必须先按原通知检查。独立的安全子通知仍可处理。
        !it.isSensitive }
    // 每条 text 与每行 line 各算一条独立文本：拼串后 AMOUNT_REGEX 只会取到第一笔金额。
    val texts = (self.lines + listOf(self.text) + others.flatMap { it.lines + listOf(it.text) })
        .map(String::trim).filter(String::isNotEmpty).distinct()
    return NotificationPayload(self.packageName, self.title, self.text, texts, postTime, self.groupKey)
}
