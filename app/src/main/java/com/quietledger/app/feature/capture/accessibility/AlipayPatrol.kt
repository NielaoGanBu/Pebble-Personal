package com.quietledger.app.feature.capture.accessibility

/** 一轮同步独享，列表刷新、滚动回调和兜底轮询不各自翻页。 */
internal class AlipayPatrol(private val maxScrolls: Int) {
    enum class Action { WAIT, SCROLL, STOP }
    val reader = AlipayAccessibilityHandler()
    var incremental: AlipayIncremental? = null
    var report = AlipaySyncReport()
        private set
    private var unchanged = 0
    private var scrolls = 0
    private var loadingPolls = 0
    private var previous = emptySet<String>()
    var overlap: Int? = null
        private set

    fun page(result: AlipayAccessibilityHandler.PageResult, atEnd: Boolean): Action {
        val out = result.outcome
        val markers = result.markers
        overlap = if (previous.isNotEmpty() && markers.isNotEmpty()) markers.count { it in previous } else null
        val stationary = if (markers.isNotEmpty()) markers == previous else result.fresh == 0
        if (markers.isNotEmpty()) previous = markers
        report = report.copy(
            read = report.read + result.fresh,
            inserted = report.inserted + out.inserted,
            linked = report.linked + out.linked,
            held = report.held + out.held,
            failed = report.failed + out.failed,
            partial = report.partial || result.partial || overlap == 0,
        )
        if (out.failed > 0) return Action.STOP
        if (atEnd || result.reachedBoundary) return Action.STOP
        if (result.loading) {
            loadingPolls++
            if (incremental != null && loadingPolls == 4 && stationary && markers.isNotEmpty() && scrolls < maxScrolls) {
                // 原生列表底部有时只露出加载占位，需要再滚动一次才发起下一页请求。
                scrolls++
                return Action.SCROLL
            }
            if (loadingPolls < (if (incremental != null) 14 else 5)) return Action.WAIT
            stop("后续账单加载超时")
            return Action.STOP
        }
        loadingPolls = 0
        if (result.rows == 0 && markers.isEmpty()) return Action.WAIT
        unchanged = if (stationary) unchanged + 1 else 0
        if (unchanged >= 2) return Action.STOP
        if (scrolls >= maxScrolls) {
            if (maxScrolls > 0) stop("已到翻页上限")
            return Action.STOP
        }
        scrolls++
        return Action.SCROLL
    }

    fun stop(reason: String) {
        report = report.copy(reason = reason)
    }
}

data class AlipaySyncReport(
    val read: Int = 0,
    val inserted: Int = 0,
    val held: Int = 0,
    val failed: Int = 0,
    val partial: Boolean = false,
    val reason: String = "",
    val linked: Int = 0,
) {
    fun summary(): String = buildString {
        append("支付宝：")
        if (read == 0) {
            append("未读到账单")
            if (reason.isNotEmpty()) append("，").append(reason)
            append("，请确认已登录并打开账单页")
            return@buildString
        }
        append("读取 $read 笔，新增 $inserted 笔")
        if (linked > 0) append("，关联 $linked 笔")
        if (held > 0) append("，$held 笔待核对")
        if (failed > 0) append("，$failed 笔入账失败")
        if (reason.isNotEmpty()) append("，").append(reason)
        if (partial || reason.isNotEmpty() || failed > 0) append("，仅核对已读取部分")
    }
}
