package com.quietledger.app.core.engine.campus

import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** 双时间字段解析：occurredAt 取**支付时间**、创建时间只作旁证；页面时间无时区字面量，显式按北京时间 UTC+8 存 epoch，严禁依赖默认时区。 */
object CampusTimeParser {

    const val PAY_TIME_LABEL = "支付时间"
    const val CREATE_TIME_LABEL = "创建时间"

    /** 页面时间的固定时区基准：北京时间。 */
    val PAGE_ZONE: ZoneOffset = ZoneOffset.ofHours(8)

    private val FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
    private val PATTERN = "\\s*[:：]\\s*(\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2})"
    private val PAY_TIME_REGEX = Regex(PAY_TIME_LABEL + PATTERN)
    private val CREATE_TIME_REGEX = Regex(CREATE_TIME_LABEL + PATTERN)

    fun isTimeNode(text: String) = text.contains(PAY_TIME_LABEL) || text.contains(CREATE_TIME_LABEL)

    /** 优先支付时间，缺失退化创建时间，都没有返回 null（三元组作废）。 */
    fun parseOccurredAt(text: String): Long? = matchMillis(PAY_TIME_REGEX, text) ?: matchMillis(CREATE_TIME_REGEX, text)

    fun parseCreatedAt(text: String): Long? = matchMillis(CREATE_TIME_REGEX, text)

    private fun matchMillis(regex: Regex, text: String): Long? {
        val raw = regex.find(text)?.groupValues?.getOrNull(1) ?: return null
        return try {
            LocalDateTime.parse(raw, FORMATTER).toInstant(PAGE_ZONE).toEpochMilli()
        } catch (_: java.time.format.DateTimeParseException) {
            null
        }
    }
}
