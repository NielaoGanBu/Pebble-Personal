package com.quietledger.app.feature.capture.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.quietledger.app.core.engine.notify.PackageWhitelist

/** 只采集主动同步期间的招行窗口。位置来自本次页面节点，只用于可见性判断和点按。 */
internal class CmbNodeDriver(private val service: AccessibilityService) : CmbAccessibilityPatrol.Driver {
    @Volatile private var block: CmbScreen.Block? = null
    @Volatile private var loginActivity = false
    private var window = -1
    @Volatile private var latest: CmbScreen? = null
    private val targets = mutableListOf<AccessibilityNodeInfo>()

    fun interrupt() { block = CmbScreen.Block.INTERRUPTED }

    fun observe(event: AccessibilityEvent) {
        if (event.packageName?.toString() != PackageWhitelist.CMB ||
            event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val name = event.className?.toString() ?: return
        when {
            CmbScreen.isSecurityWarning(name) -> block = CmbScreen.Block.SECURITY
            name.endsWith("LoginActivity", ignoreCase = true) -> {
                loginActivity = true
                latest = null
            }
            name.endsWith("Activity") -> loginActivity = false
        }
    }

    private fun root(): AccessibilityNodeInfo? = runCatching { service.rootInActiveWindow }.getOrNull()

    // 指纹框出现时，旧页面仍可能有可见节点。只核实交互窗口的归属和焦点，不读取系统弹窗内容。
    private fun ownsFocus(id: Int) = block == null && !loginActivity && AccessibilityNodes.ownsFocus(service, id)

    override fun read(): CmbScreen {
        latest = null
        targets.clear()
        block?.let { return CmbScreen(null, block = it) }
        val root = root() ?: return CmbScreen(null, awaitingUser = loginActivity)
        val pkg = root.packageName?.toString()
        if (pkg != PackageWhitelist.CMB) return CmbScreen(pkg)
        if (!ownsFocus(root.windowId)) return CmbScreen(pkg, block = block, awaitingUser = true)
        val display = service.resources.displayMetrics
        val width = display.widthPixels.coerceAtLeast(1)
        val height = display.heightPixels.coerceAtLeast(1)
        val nodes = mutableListOf<CmbScreen.Node>()
        val rect = Rect()
        val status = AccessibilityNodes.scan(root, PackageWhitelist.CMB, 60, 2600, stopOnAuth = true) { item ->
            if (block != null || loginActivity) return@scan false
            val node = item.node
            val text = item.text?.trim()
            val desc = item.desc?.trim()
            if (text != null || desc != null) {
                node.getBoundsInScreen(rect)
                val x = rect.centerX().toFloat() / width
                val y = rect.centerY().toFloat() / height
                val visible = node.isVisibleToUser && !rect.isEmpty && x in 0f..1f && y in 0f..1f
                for (value in listOfNotNull(text, desc).distinct()) {
                    if (CmbScreen.isSecurityWarning(value)) {
                        block = CmbScreen.Block.SECURITY
                        return@scan false
                    }
                    nodes += CmbScreen.Node(value, x, y, visible)
                    targets += node
                }
            }
            true
        }
        if (status == AccessibilityNodes.Scan.TRUNCATED) block = CmbScreen.Block.TRUNCATED
        window = root.windowId
        if (status == AccessibilityNodes.Scan.AUTH || loginActivity) {
            targets.clear()
            return CmbScreen(pkg, block = block, awaitingUser = true)
        }
        return CmbScreen(pkg, nodes, block).also { latest = it }
    }

    private fun current(screen: CmbScreen): Boolean {
        if (screen !== latest || block != null || screen.nodes.isEmpty() || screen.login || screen.loginCancelled) return false
        val root = root()
        val valid = root != null && AccessibilityNodes.readableRoot(root, PackageWhitelist.CMB) &&
            root.windowId == window && ownsFocus(window) && screen === latest && block == null && !loginActivity
        if (!valid) latest = null
        return valid
    }

    override fun refresh(page: CmbScreen): Boolean {
        if (!current(page)) return false
        val node = root() ?: return false
        if (node.windowId != window || !AccessibilityNodes.readableRoot(node, PackageWhitelist.CMB)) return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) service.clearCachedSubtree(node)
        else node.refresh()
    }

    override fun click(screen: CmbScreen, index: Int): Boolean {
        val item = screen.nodes.getOrNull(index)?.takeIf { it.visible } ?: return false
        val hit = targets.getOrNull(index) ?: return false
        if (!current(screen) || !hit.refresh() || !hit.isVisibleToUser ||
            !AccessibilityNodes.matchesLabel(hit, PackageWhitelist.CMB, window, item.text)) return false
        val rect = Rect().also(hit::getBoundsInScreen)
        val dm = service.resources.displayMetrics
        if (rect.isEmpty || kotlin.math.abs(rect.centerY() - item.y * dm.heightPixels) > dm.heightPixels * .018f ||
            kotlin.math.abs(rect.centerX() - item.x * dm.widthPixels) > dm.widthPixels * .018f || !current(screen)) return false
        if (AccessibilityNodes.clickClickableAncestor(hit, maxHops = 3)) return true
        if (!current(screen)) return false
        return gesture(screen, Path().apply { moveTo(rect.exactCenterX(), rect.exactCenterY()) }, 65L)
    }

    override fun back(screen: CmbScreen): Boolean =
        current(screen) && service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)

    override fun scroll(screen: CmbScreen, down: Boolean): Boolean {
        if (!current(screen)) return false
        val dm = service.resources.displayMetrics
        val start = if (down) .77f else .38f
        val end = if (down) .38f else .77f
        return gesture(screen, Path().apply {
            moveTo(dm.widthPixels * .40f, dm.heightPixels * start)
            lineTo(dm.widthPixels * .40f, dm.heightPixels * end)
        }, 470L)
    }

    private fun gesture(screen: CmbScreen, path: Path, duration: Long): Boolean {
        val request = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, duration)).build()
        return current(screen) && service.dispatchGesture(request, null, null)
    }
}
