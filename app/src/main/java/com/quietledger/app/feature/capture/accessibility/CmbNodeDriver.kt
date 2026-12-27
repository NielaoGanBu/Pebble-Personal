package com.quietledger.app.feature.capture.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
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
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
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
    @Suppress("DEPRECATION")
    private fun ownsFocus(id: Int): Boolean {
        if (block != null || loginActivity) return false
        val windows = service.windows
        try {
            return windows.any { it.id == id && it.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
                it.isActive && it.isFocused } && windows.none { it.id != id && (it.isActive || it.isFocused) }
        } finally {
            if (Build.VERSION.SDK_INT < 33) windows.forEach { it.recycle() }
        }
    }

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
        var visited = 0
        var authenticating = false
        fun visit(node: AccessibilityNodeInfo, depth: Int) {
            if (depth > 60 || ++visited > 2600 || block != null || authenticating) return
            if (node.isPassword) {
                authenticating = true
                return
            }
            if (node.packageName?.toString()?.let { it != PackageWhitelist.CMB } == true) return
            if (!node.isEditable) {
                val text = AccessibilityNodes.safeText(node)?.trim()
                val desc = AccessibilityNodes.safeDesc(node)?.trim()
                if (text != null || desc != null) {
                    node.getBoundsInScreen(rect)
                    val x = rect.centerX().toFloat() / width
                    val y = rect.centerY().toFloat() / height
                    val visible = node.isVisibleToUser && !rect.isEmpty && x in 0f..1f && y in 0f..1f
                    fun add(value: String) {
                        if (CmbScreen.isSecurityWarning(value)) {
                            block = CmbScreen.Block.SECURITY
                            return
                        }
                        nodes += CmbScreen.Node(value, x, y, visible)
                        targets += node
                    }
                    if (text != null) add(text)
                    if (desc != null && desc != text) add(desc)
                }
            }
            for (i in 0 until AccessibilityNodes.safeChildCount(node)) {
                if (block != null || authenticating || visited > 2600) break
                AccessibilityNodes.safeChild(node, i)?.let { visit(it, depth + 1) }
            }
        }
        visit(root, 0)
        if (visited > 2600) block = CmbScreen.Block.TRUNCATED
        window = root.windowId
        if (authenticating || loginActivity) {
            targets.clear()
            return CmbScreen(pkg, block = block, awaitingUser = true)
        }
        return CmbScreen(pkg, nodes, block).also { latest = it }
    }

    private fun current(screen: CmbScreen): Boolean {
        if (screen !== latest || block != null || screen.nodes.isEmpty() || screen.login || screen.loginCancelled) return false
        val root = root()
        val valid = root != null && root.packageName?.toString() == PackageWhitelist.CMB &&
            root.windowId == window && ownsFocus(window) && screen === latest && block == null && !loginActivity
        if (!valid) latest = null
        return valid
    }

    override fun refresh(page: CmbScreen): Boolean {
        if (!current(page)) return false
        val node = root() ?: return false
        if (node.windowId != window || node.packageName?.toString() != PackageWhitelist.CMB) return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) service.clearCachedSubtree(node)
        else node.refresh()
    }

    override fun click(screen: CmbScreen, index: Int): Boolean {
        val item = screen.nodes.getOrNull(index)?.takeIf { it.visible } ?: return false
        val hit = targets.getOrNull(index) ?: return false
        if (!current(screen) || !hit.refresh() || !hit.isVisibleToUser || hit.isPassword || hit.isEditable ||
            hit.packageName?.toString() != PackageWhitelist.CMB || hit.windowId != window ||
            (AccessibilityNodes.safeText(hit)?.trim() != item.text && AccessibilityNodes.safeDesc(hit)?.trim() != item.text)
        ) return false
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
