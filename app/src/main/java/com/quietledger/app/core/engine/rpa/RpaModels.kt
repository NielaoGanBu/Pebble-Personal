package com.quietledger.app.core.engine.rpa

import com.quietledger.app.core.engine.notify.PackageWhitelist

/** SPEC §3.2 的全部量化常量：轮询节拍、防空壳阈值、0.7 屏滚动、3 屏上限与三条护栏预算。 */
object RpaConfig {
    /** 唯一目标包：智慧东大；与 `PackageWhitelist.NEU_CAMPUS` 同一事实来源，禁止另写字面量。 */
    const val TARGET_PACKAGE: String = PackageWhitelist.NEU_CAMPUS
    /** 500ms × 30 次 = 15 秒；防空壳要求文本 ≥ 20 且至少 1 条严格金额节点。 */
    const val POLL_INTERVAL_MS: Long = 500L
    const val MAX_STABLE_ATTEMPTS: Int = 30
    const val MIN_TEXT_NODES: Int = 20
    const val MIN_AMOUNT_HITS: Int = 1
    /** 每次下滑 0.7 屏高（严禁固定 600px），最多 3 屏；连续 3 条已入库即水位线早停。 */
    const val SCROLL_FRACTION: Float = 0.7f
    const val MAX_SCREENS: Int = 3
    const val WATERMARK_CONSECUTIVE: Int = 3
    /** 单次巡检 20 秒总超时、一键总巡检 30 秒；稳定轮询总预算 30 × 500ms = 15 秒。 */
    const val TOTAL_TIMEOUT_MS: Long = 20_000L
    const val ONE_TAP_TIMEOUT_MS: Long = 30_000L
    const val STABLE_BUDGET_MS: Long = POLL_INTERVAL_MS * MAX_STABLE_ATTEMPTS
    /** 护栏 3 关键词；命中即中止并提示手动登录。 */
    val LOGIN_KEYWORDS: List<String> = listOf("登录", "密码", "人脸", "验证码")
    private val NON_LOGIN_PHRASES: List<String> = listOf("修改查询密码", "修改密码", "重置查询密码")
    fun isTargetRoot(pkg: String?): Boolean = pkg == TARGET_PACKAGE
    fun isLoginScreen(texts: List<String>): Boolean = texts.any { raw ->
        val sanitized = NON_LOGIN_PHRASES.fold(raw) { acc, phrase -> acc.replace(phrase, "") }
        LOGIN_KEYWORDS.any { k -> sanitized.contains(k) }
    }
    /** 进入校园卡服务与交易明细页的候选文案；找不到就保持当前状态，绝不猜坐标。 */
    val ENTRY_TEXTS: List<String> = listOf("校园卡", "一卡通", "校园卡服务")
    val BILL_TEXTS: List<String> = listOf("交易明细", "消费明细", "账单")
}

/** 状态机输入事件；[RpaEvent.Appeared] 的语义是「上一步等待的页面已出现」。 */
sealed interface RpaEvent {
    data object Start : RpaEvent
    data object Appeared : RpaEvent
    data class PageStable(val textNodeCount: Int, val amountHits: Int) : RpaEvent
    data class ScrapeDone(val newRecords: Int, val consecutiveKnown: Int) : RpaEvent
    data object UserLeft : RpaEvent
    data object LoginRequired : RpaEvent
    data object Timeout : RpaEvent
    data object Reset : RpaEvent
}

/** 状态机输出给宿主的原子动作；Android 侧只负责执行，判据全部留在状态机内。 */
sealed interface RpaAction {
    data object LaunchTarget : RpaAction
    data object ClickEntry : RpaAction
    data object ClickBills : RpaAction
    data class SampleStability(val attempt: Int, val intervalMs: Long) : RpaAction
    data class ScrollDown(val fraction: Float) : RpaAction
    data class ScrapeScreen(val screenIndex: Int) : RpaAction
    data object ReturnToEntry : RpaAction
    data object ReleaseControl : RpaAction
    data class ScheduleTimeout(val afterMs: Long) : RpaAction
    data class NotifyUser(val message: String) : RpaAction
}

/** 中止/收尾原因码；`code` 供日志与测试断言，`message` 是给用户的提示。 */
enum class RpaReason(val code: String, val message: String) {
    EMPTY_SHELL("EMPTY_SHELL", "流水页 15 秒内未渲染出内容（空壳），已安全中止"),
    LOGIN_REQUIRED("LOGIN_REQUIRED", "检测到登录/密码/人脸/验证码页面，请手动登录后重试"),
    USER_LEFT("USER_LEFT", "用户已切出目标应用，控制权已释放"),
    TOTAL_TIMEOUT("TOTAL_TIMEOUT", "单次巡检超过 20 秒，已强制回到空闲"),
    WATERMARK_REACHED("WATERMARK_REACHED", "连续 3 条已入库，水位线早停"),
    SCREEN_LIMIT("SCREEN_LIMIT", "已翻满 3 屏，停止滚动"),
    COMPLETED("COMPLETED", "巡检完成，已返回")
}
