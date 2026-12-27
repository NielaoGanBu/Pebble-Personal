package com.quietledger.app.core.model

import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

/**
 * 账本统一时区事实来源（默认 `Asia/Shanghai`）。
 *
 * 数据库始终存储 UTC 毫秒时间戳，仅在「账单/通知本地时间文本解析」与「按月/按日切片」
 * 边界通过 [current] 转换，不受设备系统时区（如旅途漫游/测试环境 UTC）干扰。
 */
object LedgerZone {

    val DEFAULT: ZoneId = ZoneId.of("Asia/Shanghai")

    @Volatile
    var current: ZoneId = DEFAULT
        private set

    fun yearMonthOf(millis: Long, zone: ZoneId = current): YearMonth =
        YearMonth.from(Instant.ofEpochMilli(millis).atZone(zone).toLocalDate())

    fun localDateOf(millis: Long, zone: ZoneId = current): LocalDate =
        Instant.ofEpochMilli(millis).atZone(zone).toLocalDate()

    fun monthKeyOf(millis: Long, zone: ZoneId = current): String =
        yearMonthOf(millis, zone).toString()

    /** 仅供测试临时切换时区并在 finally 中通过 [reset] 还原。 */
    fun setForTest(zone: ZoneId) {
        current = zone
    }

    fun reset() {
        current = DEFAULT
    }
}
