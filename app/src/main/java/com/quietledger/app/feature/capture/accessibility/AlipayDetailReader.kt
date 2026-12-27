package com.quietledger.app.feature.capture.accessibility

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import com.quietledger.app.core.engine.notify.PackageWhitelist
import com.quietledger.app.core.engine.payment.AlipayBillPageParser.Row
import com.quietledger.app.core.engine.payment.AlipayPayment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

/** 仅在用户主动发起的一轮中临时使用。只能打开已核对的账单行、展开订单信息和返回。 */
internal class AlipayDetailReader(
    private val service: AccessibilityService,
    private val active: () -> Boolean,
) {
    class Stopped(val reason: String, val leave: Boolean = false) : Exception(reason)

    private val audit = SyncTrace("alipay_detail")
    private val targets = mutableListOf<AccessibilityNodeInfo>()
    private var window = -1

    suspend fun read(row: Row): AlipayPayment? = withContext(Dispatchers.Main.immediate) {
        try {
            readOnMain(row)
        } finally {
            targets.clear()
        }
    }

    private suspend fun readOnMain(row: Row): AlipayPayment? {
        var lastDirection: Boolean? = null
        var steps = 0
        var settled = false
        var corrections = 0
        while (true) {
            val list = frame()
            if (list?.list != true) throw Stopped("账单页已变化", true)
            val now = System.currentTimeMillis()
            val entry = list.purchase(row, now)
            if (entry != null) {
                if (!click(list, entry, 5)) throw Stopped("未能打开交易详情")
                break
            }
            val direction = list.towardNewer(row, now)
            val fine = direction == null || (lastDirection != null && lastDirection != direction)
            if (fine && !settled) {
                // 惯性滚动或回到列表的首帧可能只有部分子节点。先原地重读，不点临近的同额记录。
                settled = true
                delay(330L)
                continue
            }
            if (steps >= 16 || (fine && ++corrections > 2)) {
                audit.event("clipped", "rows" to list.nodes.count { it.id == "billName" }, "steps" to steps)
                return null
            }
            val newer = direction ?: lastDirection ?: true
            if (current()?.windowId != window) throw Stopped("账单页已变化", true)
            val dm = service.resources.displayMetrics
            val gesture = RpaGesture.locateAlipayBill(dm.widthPixels, dm.heightPixels, newer, fine)
            if (!service.dispatchGesture(gesture, null, null)) throw Stopped("未能定位原账单")
            steps++
            settled = false
            lastDirection = newer
            audit.event("locate", "newer" to newer, "fine" to fine, "gap" to (direction == null))
            delay(if (fine) 780L else 1050L)
        }
        audit.event("open")
        var expanded = false
        var observed: AlipayDetailScreen? = null
        var matched: AlipayPayment? = null
        for (attempt in 0 until 22) {
            delay(if (attempt == 0) 370L else 160L)
            val screen = frame() ?: continue
            if (!screen.detail) continue
            observed = screen
            if (!screen.belongsTo(row)) continue
            matched = screen.payment(row)
            if (matched != null) break
            val more = screen.more
            if (!expanded && more != null) {
                expanded = click(screen, more, 1)
                if (!expanded) break
                audit.event("expanded")
            }
        }
        val last = observed
        if (last == null || !last.belongsTo(row)) {
            audit.event("mismatch", "detail" to (last != null), "nodes" to last?.nodes?.size)
            throw Stopped("交易详情与原账单未对上", true)
        }
        audit.event("read", "order" to (matched != null), "payee" to !matched?.payee.isNullOrBlank(),
            "funding" to matched?.funding?.kind?.name, "suffix" to !matched?.funding?.last4.isNullOrBlank(),
            "expanded" to expanded)
        val back = last.back ?: throw Stopped("未找到详情返回入口", true)
        if (!click(last, back, 1)) throw Stopped("未能返回账单列表", true)
        repeat(20) {
            delay(if (it == 0) 250L else 125L)
            val restored = frame()
            if (restored?.list == true) return matched
        }
        throw Stopped("返回账单列表超时", true)
    }

    private suspend fun current(): AccessibilityNodeInfo? {
        coroutineContext.ensureActive()
        if (!active()) throw Stopped("本轮已结束", true)
        val root = service.rootInActiveWindow ?: return null
        if (root.packageName?.toString() != PackageWhitelist.ALIPAY) throw Stopped("已离开支付宝", true)
        return root
    }

    private suspend fun frame(): AlipayDetailScreen? {
        val root = current() ?: return null
        targets.clear()
        window = root.windowId
        val dm = service.resources.displayMetrics
        val width = dm.widthPixels.coerceAtLeast(1)
        val height = dm.heightPixels.coerceAtLeast(1)
        val nodes = mutableListOf<AlipayDetailScreen.Node>()
        val rect = Rect()
        var visited = 0
        fun collect(node: AccessibilityNodeInfo, depth: Int) {
            if (++visited > 2500 || depth > 50) throw Stopped("账单节点未读全")
            if (node.packageName?.toString()?.let { it != PackageWhitelist.ALIPAY } == true) return
            if (node.isPassword) throw Stopped("需要本人验证", true)
            val text = AccessibilityNodes.safeText(node)?.trim().orEmpty()
            val desc = AccessibilityNodes.safeDesc(node)?.trim().orEmpty()
            if (!node.isEditable && (text.isNotEmpty() || desc.isNotEmpty())) {
                node.getBoundsInScreen(rect)
                nodes += AlipayDetailScreen.Node(node.viewIdResourceName.orEmpty().substringAfterLast('/'), text, desc,
                    rect.left * 1000 / width, rect.top * 1000 / height, rect.right * 1000 / width,
                    rect.bottom * 1000 / height, node.isVisibleToUser && !rect.isEmpty, node.isClickable)
                targets += node
            }
            for (i in 0 until AccessibilityNodes.safeChildCount(node)) {
                AccessibilityNodes.safeChild(node, i)?.let { collect(it, depth + 1) }
            }
        }
        collect(root, 0)
        return AlipayDetailScreen(nodes).also { if (it.blocked) throw Stopped("需要本人验证", true) }
    }

    private suspend fun click(screen: AlipayDetailScreen, hit: AlipayDetailScreen.Node, hops: Int): Boolean {
        if (!hit.visible || screen.blocked || current()?.windowId != window) return false
        val node = targets.getOrNull(screen.nodes.indexOfFirst { it === hit }) ?: return false
        if (!node.refresh() || !node.isVisibleToUser || node.windowId != window ||
            node.packageName?.toString() != PackageWhitelist.ALIPAY ||
            hit.value !in listOf(AccessibilityNodes.safeText(node)?.trim(), AccessibilityNodes.safeDesc(node)?.trim())) return false
        return AccessibilityNodes.clickClickableAncestor(node, hops)
    }
}
