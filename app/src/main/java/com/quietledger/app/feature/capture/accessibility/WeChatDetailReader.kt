package com.quietledger.app.feature.capture.accessibility

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityNodeInfo
import com.quietledger.app.core.database.AppDatabase
import com.quietledger.app.core.engine.notify.PackageWhitelist
import com.quietledger.app.core.engine.wechat.WeChatBillRow
import com.quietledger.app.core.engine.wechat.WeChatBillRowParser
import com.quietledger.app.core.engine.wechat.WeChatPaymentDetail
import com.quietledger.app.feature.capture.WeChatCmbMatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** 仅跟随本轮用户主动发起的微信同步。一个冲突最多看一次，不另外翻页找订单。 */
internal class WeChatDetailReader(private val waitFrame: suspend () -> Unit = { delay(150L) }) {
    private val attempted = mutableSetOf<String>()
    private val seenOrders = mutableSetOf<String>()
    @Volatile var busy = false
        private set

    data class Result(val added: Int, val onList: Boolean)

    /** 无障碍节点仅在主线程、当前微信窗口中即时读取。不保留节点，不使用坐标兜底。 */
    suspend fun check(
        db: AppDatabase, labels: List<String>, at: Long, service: AccessibilityService, active: () -> Boolean,
    ): Result {
        if (attempted.size >= LIMIT) return Result(0, true)
        val rows = WeChatBillRowParser.parseNodeRows(labels, at).rows
        if (rows.isEmpty()) return Result(0, true)
        val pending = WeChatCmbMatcher.pendingRows(db, rows).filterNot { it.dedupHash in attempted }
        if (pending.isEmpty()) return Result(0, true)
        var added = 0
        busy = true
        try {
            for (row in pending) {
                if (attempted.size >= LIMIT) break
                if (!attempted.add(row.dedupHash)) continue
                val result = withContext(Dispatchers.Main.immediate) {
                    open(service, rows, row, at, active)
                }
                if (!result.onList || !active()) return Result(added, false)
                val proof = result.proof ?: continue
                if (seenOrders.add(proof.fingerprint)) added += WeChatCmbMatcher.confirmDetail(db, row, proof)
            }
            return Result(added, true)
        } finally {
            busy = false
        }
    }

    private data class Visit(val onList: Boolean, val proof: WeChatPaymentDetail? = null)

    private suspend fun open(
        service: AccessibilityService, page: List<WeChatBillRow>, row: WeChatBillRow, at: Long, active: () -> Boolean,
    ): Visit {
        fun root(): AccessibilityNodeInfo? = if (!active()) null else runCatching {
            service.rootInActiveWindow?.takeIf {
                AccessibilityNodes.readableRoot(it, PackageWhitelist.WECHAT) &&
                    AccessibilityNodes.ownsFocus(service, it.windowId, allowMissing = true)
            }
        }.getOrNull()
        fun texts(node: AccessibilityNodeInfo) = AccessibilityNodes.collectLabels(node, 40, 2500)
        val current = root() ?: return Visit(false)
        val dm = service.resources.displayMetrics
        val target = AccessibilityNodes.wechatRowNode(current, page, page.indexOf(row), at, dm.widthPixels, dm.heightPixels)
            ?: return Visit(WeChatNavNavigator.isBillPage(texts(current), at))
        if (!active() || !AccessibilityNodes.clickClickableAncestor(target, maxHops = 3)) return Visit(true)
        repeat(12) {
            waitFrame()
            if (!active()) return Visit(false)
            val frame = root() ?: return@repeat
            val detail = WeChatPaymentDetail.parse(texts(frame), row) ?: return@repeat
            // 只有仍在这笔订单详情时才返回。已切应用、页面不符或只读到半页时一律停止操作。
            if (!active() || !service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)) return Visit(false)
            repeat(10) {
                waitFrame()
                if (!active()) return Visit(false)
                val screen = root()?.let(::texts)
                if (screen != null && WeChatNavNavigator.isBillPage(screen, at) &&
                    WeChatBillRowParser.parseNodeRows(screen, at).rows.any { it == row }) return Visit(true, detail)
            }
            return Visit(false)
        }
        return Visit(false)
    }

    private companion object {
        const val LIMIT = 4
    }
}
