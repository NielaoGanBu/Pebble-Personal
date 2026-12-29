package com.quietledger.app.feature.capture.accessibility

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.os.Build
import android.text.InputType
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.quietledger.app.core.engine.notify.PackageWhitelist
import com.quietledger.app.core.engine.wechat.WeChatBillRowParser
import com.quietledger.app.core.engine.payment.AlipayBillPageParser

/** 列表、详情和导航共用同一条读取路径。先核实窗口和控件，再取文字或请求子节点。 */
internal object AccessibilityNodes {
    private val packages = setOf(PackageWhitelist.WECHAT, PackageWhitelist.ALIPAY, PackageWhitelist.CMB)
    private enum class Access { READ, SKIP, AUTH }
    enum class Scan { COMPLETE, AUTH, TRUNCATED }

    private fun passwordInput(type: Int): Boolean {
        val variation = type and InputType.TYPE_MASK_VARIATION
        return when (type and InputType.TYPE_MASK_CLASS) {
            InputType.TYPE_CLASS_NUMBER -> variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
            InputType.TYPE_CLASS_TEXT -> variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
            else -> false
        }
    }

    private fun access(node: AccessibilityNodeInfo, pkg: String, window: Int, root: Boolean): Access = runCatching {
        // WebView 虚拟子节点可能省略包名，只允许在已经验证的同窗父节点下继承。
        val owner = node.packageName?.toString()
        if (node.windowId != window || (owner != pkg && (root || owner != null))) return Access.SKIP
        if (node.isPassword || (Build.VERSION.SDK_INT >= 34 && node.isAccessibilityDataSensitive)) return Access.AUTH
        val type = node.inputType
        if (passwordInput(type)) return Access.AUTH
        if (node.isEditable || type != InputType.TYPE_NULL) return Access.SKIP
        val name = node.className?.toString().orEmpty()
        if (name.endsWith("EditText", true) || name.endsWith("AutoCompleteTextView", true) ||
            name.endsWith("TextField", true) ||
            node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT }) return Access.SKIP
        Access.READ
    }.getOrDefault(Access.SKIP)

    // 刷新后的点击目标或单独传入的子树也必须验证祖先，不能从输入框内部重新起读。
    private fun ancestorsReadable(node: AccessibilityNodeInfo, pkg: String, window: Int): Boolean = runCatching {
        var ancestor = node.parent
        var hops = 0
        while (ancestor != null) {
            if (++hops > 60 || access(ancestor, pkg, window, root = false) != Access.READ) return false
            ancestor = ancestor.parent
        }
        true
    }.getOrDefault(false)

    fun readableRoot(node: AccessibilityNodeInfo?, pkg: String): Boolean = node != null && pkg in packages &&
        runCatching {
            access(node, pkg, node.windowId, root = true) == Access.READ && ancestorsReadable(node, pkg, node.windowId)
        }.getOrDefault(false)

    /** 只取唯一活动且聚焦的应用窗口。系统未列出窗口时，微信和支付宝仅使用 rootInActiveWindow。 */
    @Suppress("DEPRECATION")
    private fun <T> withFocusedWindow(
        service: AccessibilityService, id: Int, allowMissing: Boolean, read: (AccessibilityWindowInfo?) -> T,
    ): T? = runCatching {
        val windows = service.windows.orEmpty()
        try {
            if (windows.isEmpty() && allowMissing) return@runCatching read(null)
            val current = windows.singleOrNull { it.isActive || it.isFocused } ?: return null
            if (current.id != id || !current.isActive || !current.isFocused ||
                current.type != AccessibilityWindowInfo.TYPE_APPLICATION) return null
            read(current)
        } finally {
            if (Build.VERSION.SDK_INT < 33) windows.forEach { it.recycle() }
        }
    }.getOrNull()

    fun ownsFocus(service: AccessibilityService, id: Int, allowMissing: Boolean = false): Boolean =
        withFocusedWindow(service, id, allowMissing) { true } == true

    private fun label(value: CharSequence?): String? =
        value?.takeIf { it.length in 1..1024 }?.toString()?.takeIf { it.isNotBlank() }

    class ReadableNode internal constructor(
        val node: AccessibilityNodeInfo, val id: Int, val parent: Int, val depth: Int,
    ) {
        val text get() = runCatching { label(node.text) }.getOrNull()
        val desc get() = runCatching { label(node.contentDescription) }.getOrNull()
    }

    /** 回调返回 false 立即结束。敏感子树既不进入回调，也不请求其子节点。 */
    fun scan(
        root: AccessibilityNodeInfo?, pkg: String, maxDepth: Int, maxNodes: Int,
        stopOnAuth: Boolean = false, visit: (ReadableNode) -> Boolean,
    ): Scan {
        if (root == null || pkg !in packages || maxNodes <= 0 || maxDepth < 0) return Scan.TRUNCATED
        val window = runCatching { root.windowId }.getOrNull() ?: return Scan.TRUNCATED
        if (!ancestorsReadable(root, pkg, window)) return Scan.TRUNCATED
        var visited = 0
        var result = Scan.COMPLETE
        fun walk(node: AccessibilityNodeInfo, depth: Int, parent: Int): Boolean {
            val id = ++visited
            when (access(node, pkg, window, root = depth == 0)) {
                Access.SKIP -> return true
                Access.AUTH -> {
                    if (stopOnAuth) result = Scan.AUTH
                    return !stopOnAuth
                }
                Access.READ -> Unit
            }
            if (!visit(ReadableNode(node, id, parent, depth))) return false
            val count = runCatching { node.childCount }.getOrDefault(0)
            for (i in 0 until count) {
                if (depth >= maxDepth || visited >= maxNodes) {
                    result = Scan.TRUNCATED
                    return false
                }
                val child = runCatching { node.getChild(i) }.getOrNull()
                if (child == null) visited++ else if (!walk(child, depth + 1, id)) return false
            }
            return true
        }
        walk(root, 0, 0)
        return result
    }

    /** 点击前 refresh 可能已把旧节点更新成输入框或移入受保护子树。 */
    fun matchesLabel(hit: AccessibilityNodeInfo, pkg: String, window: Int, expected: String): Boolean = runCatching {
        if (pkg !in packages || access(hit, pkg, window, root = true) != Access.READ) return false
        if (!ancestorsReadable(hit, pkg, window)) return false
        label(hit.text)?.trim() == expected || label(hit.contentDescription)?.trim() == expected
    }.getOrDefault(false)

    fun collectLabels(root: AccessibilityNodeInfo?, maxDepth: Int, maxNodes: Int): List<String> =
        collectLabels(root, maxDepth, maxNodes, PackageWhitelist.WECHAT, null)

    private class VisibleBillRows(private val alipay: Boolean = false) {
        fun isRow(label: String) = if (alipay) AlipayBillPageParser.isRowLabel(label) else WeChatBillRowParser.isRowLabel(label)

        private data class Position(
            val node: Int, val parent: Int, val depth: Int, val rect: Rect, val index: Int?, val button: Boolean,
        )
        private val positions = mutableMapOf<String, MutableList<Position>>()

        fun isNew(node: AccessibilityNodeInfo, label: String, id: Int, parent: Int, depth: Int): Boolean {
            val key = label.trim().substringBefore(",按钮").substringBefore(",按鈕")
            val seen = positions.getOrPut(key) { mutableListOf() }
            // 同一节点的文字与描述、父行及镜像子节点只算一次。
            if (seen.any { it.node == id || it.node == parent }) return false
            val bounds = Rect()
            runCatching { node.getBoundsInScreen(bounds) }
            val index = runCatching { node.collectionItemInfo?.rowIndex?.takeIf { it >= 0 } }.getOrNull()
            val button = runCatching { node.isClickable }.getOrDefault(false) ||
                label.contains(",按钮") || label.contains(",按鈕")
            val position = Position(id, parent, depth, bounds, index, button)
            for ((i, old) in seen.withIndex()) {
                val siblings = parent != 0 && parent == old.parent
                val overlap = minOf(old.rect.bottom, bounds.bottom) - maxOf(old.rect.top, bounds.top)
                val same = when {
                    siblings && old.index != null && index != null -> old.index == index
                    // 微信滚动后会保留屏外流水，每一行都可能裁成同一个零高度矩形。
                    // 每个独立行容器内的同层按钮仍各算一次，普通文本和嵌套副本不增加笔数。
                    alipay && (bounds.isEmpty || old.rect.isEmpty) -> old.depth != depth
                    bounds.isEmpty || old.rect.isEmpty ->
                        !(parent != 0 && old.depth == depth && old.button && button &&
                            (!siblings || (bounds.isEmpty && old.rect.isEmpty)))
                    // 微信相邻行有时共享边缘像素，只有主体重合才视为镜像。
                    else -> overlap * 2 >= minOf(bounds.height(), old.rect.height())
                }
                if (same) {
                    if (old.rect.isEmpty && !bounds.isEmpty) seen[i] = position
                    return false
                }
            }
            seen += position
            return true
        }
    }

    private fun collectLabels(
        root: AccessibilityNodeInfo?, maxDepth: Int, maxNodes: Int, pkg: String, rows: VisibleBillRows?,
        onRow: ((AccessibilityNodeInfo) -> Unit)? = null,
    ): List<String> {
        val out = mutableListOf<String>()
        scan(root, pkg, maxDepth, maxNodes) { item ->
            fun add(label: String) {
                if (rows != null && rows.isRow(label)) {
                    if (!rows.isNew(item.node, label, item.id, item.parent, item.depth)) return
                    onRow?.invoke(item.node)
                }
                out += label
            }
            item.text?.let(::add)
            item.desc?.let(::add)
            true
        }
        return out
    }

    /** 重用列表采集的去镜像规则，只有整个列表顺序未变、目标仍在屏幕内才允许点开。 */
    internal fun wechatRowNode(
        root: AccessibilityNodeInfo, expected: List<com.quietledger.app.core.engine.wechat.WeChatBillRow>,
        index: Int, pageAt: Long, width: Int, height: Int,
    ): AccessibilityNodeInfo? {
        val nodes = mutableListOf<AccessibilityNodeInfo>()
        val labels = collectLabels(root, 40, 2500, PackageWhitelist.WECHAT, VisibleBillRows()) { nodes += it }
        if (nodes.size != expected.size || !WeChatNavNavigator.isBillPage(labels, pageAt) ||
            WeChatBillRowParser.parseNodeRows(labels, pageAt).rows != expected) return null
        val hit = nodes.getOrNull(index) ?: return null
        val rect = Rect()
        return hit.takeIf {
            runCatching {
                it.getBoundsInScreen(rect)
                it.isVisibleToUser && !rect.isEmpty && rect.centerX() in 1 until width && rect.centerY() in 1 until height
            }.getOrDefault(false)
        }
    }

    /** 仅采集当前屏幕可见区域内的节点文本（排除 ViewPager 离屏页签，专供自动导航状态机判断当前页）。 */
    fun collectVisibleLabels(
        root: AccessibilityNodeInfo?,
        maxDepth: Int,
        maxNodes: Int,
        screenWidth: Int,
        screenHeight: Int,
    ): List<String> {
        root ?: return emptyList()
        val out = mutableListOf<String>()
        val rect = Rect()
        scan(root, PackageWhitelist.WECHAT, maxDepth, maxNodes) { item ->
            val node = item.node
            val visible = runCatching {
                if (!node.isVisibleToUser) return@runCatching false
                node.getBoundsInScreen(rect)
                !rect.isEmpty && rect.centerX() in 0..screenWidth && rect.centerY() in 0..screenHeight
            }.getOrDefault(false)
            if (visible) {
                item.text?.let(out::add)
                item.desc?.let(out::add)
            }
            true
        }
        return out
    }

    /** WebView 读空只重试同一活动应用窗口，无法确认归属时不读其他窗口。 */
    fun collectLabelsWithWindowFallback(
        service: AccessibilityService,
        root: AccessibilityNodeInfo?,
        maxDepth: Int,
        maxNodes: Int,
        expectedPackage: String,
    ): List<String> {
        if (root == null || !readableRoot(root, expectedPackage)) return emptyList()
        val rows = when (expectedPackage) {
            PackageWhitelist.WECHAT -> VisibleBillRows()
            PackageWhitelist.ALIPAY -> VisibleBillRows(alipay = true)
            else -> return emptyList()
        }
        return withFocusedWindow(service, root.windowId, allowMissing = true) { window ->
            val primary = collectLabels(root, maxDepth, maxNodes, expectedPackage, rows)
            if (primary.isNotEmpty()) return@withFocusedWindow primary
            val retry = window?.root?.takeIf { it.windowId == root.windowId } ?: return@withFocusedWindow emptyList()
            collectLabels(retry, maxDepth, maxNodes, expectedPackage, rows)
        }.orEmpty()
    }

    fun findNodeByLabel(
        node: AccessibilityNodeInfo?,
        targets: List<String>,
        exact: Boolean,
        maxDepth: Int,
        depth: Int = 0,
        requireVisible: Boolean = false,
    ): AccessibilityNodeInfo? {
        val pkg = runCatching { node?.packageName?.toString() }.getOrNull() ?: return null
        var hit: AccessibilityNodeInfo? = null
        scan(node, pkg, maxDepth - depth, 2500) { item ->
            if (requireVisible && !runCatching { item.node.isVisibleToUser }.getOrDefault(false)) return@scan true
            fun matches(label: String?) = label != null && targets.any { if (exact) label == it else label.contains(it) }
            if (matches(item.text) || matches(item.desc)) hit = item.node
            hit == null
        }
        return hit
    }

    /** 仅通过原生 `ACTION_CLICK` 向上寻找可点击祖先节点触发点击，不注入手势或滑动。 */
    fun clickClickableAncestor(hit: AccessibilityNodeInfo, maxHops: Int = 12): Boolean {
        val pkg = runCatching { hit.packageName?.toString() }.getOrNull() ?: return false
        if (pkg !in packages) return false
        val window = runCatching { hit.windowId }.getOrNull() ?: return false
        if (!ancestorsReadable(hit, pkg, window)) return false
        var cur: AccessibilityNodeInfo? = hit
        repeat(maxHops) {
            val node = cur ?: return false
            if (access(node, pkg, window, root = false) != Access.READ) return false
            if (runCatching { node.isClickable }.getOrDefault(false)) {
                if (runCatching { node.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)) {
                    return true
                }
            }
            cur = runCatching { node.parent }.getOrNull()
        }
        return false
    }

    /** 检查节点或其向上 [maxHops] 级祖先中是否存在可点击节点。 */
    private fun hasClickableAncestor(node: AccessibilityNodeInfo, maxHops: Int = 6): Boolean {
        val window = runCatching { node.windowId }.getOrNull() ?: return false
        var cur: AccessibilityNodeInfo? = node
        repeat(maxHops) {
            val current = cur ?: return false
            if (access(current, PackageWhitelist.WECHAT, window, root = false) != Access.READ) return false
            if (runCatching { current.isClickable }.getOrDefault(false)) return true
            cur = runCatching { current.parent }.getOrNull()
        }
        return false
    }

    /**
     * 按繁简归一 + 可点击祖先 + 屏幕位置偏好，查找最佳微信导航目标节点。
     * 解决「錢包¥41.15」拼接文本、「賬單」在右上角/需祖先点击、或「我」与顶栏重名的问题。
     */
    fun findBestNavNode(
        root: AccessibilityNodeInfo?,
        simplifiedTargets: List<String>,
        screenWidth: Int,
        screenHeight: Int,
        preferTopMaxYRatio: Float? = null,
        preferBottomMinYRatio: Float? = null,
        maxDepth: Int = 40,
        normalizer: (String) -> String = { it },
    ): AccessibilityNodeInfo? {
        root ?: return null
        val normalizedTargets = simplifiedTargets.map { normalizer(it.trim()) }.filter { it.isNotEmpty() }.toSet()
        if (normalizedTargets.isEmpty()) return null

        var bestNode: AccessibilityNodeInfo? = null
        var bestScore = Int.MIN_VALUE
        val rect = Rect()

        fun scoreText(raw: String, bounds: Rect, clickable: Boolean, visible: Boolean): Int? {
            val norm = normalizer(raw.trim())
            if (norm.isEmpty()) return null
            val exact = norm in normalizedTargets
            val prefix = !exact && normalizedTargets.any { t ->
                norm.startsWith(t) && (norm.length <= t.length + 14)
            }
            if (!exact && !prefix) return null

            var score = if (exact) 100 else 60
            if (clickable) score += 40
            if (visible && !bounds.isEmpty && bounds.width() > 0 && bounds.height() > 0 &&
                bounds.centerX() in 1 until screenWidth && bounds.centerY() in 1 until screenHeight
            ) {
                score += 30
            }
            if (preferTopMaxYRatio != null && screenHeight > 0 && !bounds.isEmpty &&
                bounds.centerY() <= screenHeight * preferTopMaxYRatio
            ) {
                score += 35
            }
            if (preferBottomMinYRatio != null && screenHeight > 0 && !bounds.isEmpty &&
                bounds.centerY() >= screenHeight * preferBottomMinYRatio
            ) {
                score += 35
            }
            return score
        }

        scan(root, PackageWhitelist.WECHAT, maxDepth, 2500) { item ->
            val node = item.node
            val t = item.text.orEmpty()
            val d = item.desc.orEmpty()
            if (t.isNotEmpty() || d.isNotEmpty()) {
                val visible = runCatching { node.isVisibleToUser }.getOrDefault(true)
                runCatching { node.getBoundsInScreen(rect) }
                val clickable = hasClickableAncestor(node)
                val s1 = if (t.isNotEmpty()) scoreText(t, rect, clickable, visible) else null
                val s2 = if (d.isNotEmpty()) scoreText(d, rect, clickable, visible) else null
                val s = listOfNotNull(s1, s2).maxOrNull()
                if (s != null && s > bestScore) {
                    bestScore = s
                    bestNode = node
                }
            }
            true
        }
        return bestNode
    }
}
