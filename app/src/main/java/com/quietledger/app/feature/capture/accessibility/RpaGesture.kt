package com.quietledger.app.feature.capture.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo

/**
 * SPEC §3.2「坐标手势与分辨率适配」的唯一实现：**严禁写死像素坐标**。落点只有两种来源——无障碍节点的
 * `boundsInScreen` 中心，或调用方给的归一化比例；手势像素一律在 [tap]/[scrollDown] 内即时「比例 × 屏幕尺寸」算。
 */
object RpaGesture {
    const val SCROLL_FRACTION: Float = 0.7f

    /** 归一化落点；构造即校验落在 0..1，越界直接抛错而不是悄悄点歪。 */
    data class Target(val xRatio: Float, val yRatio: Float) {
        init { require(xRatio in 0f..1f && yRatio in 0f..1f) { "归一化比例必须落在 0..1" } }
    }

    /** 节点可见时取 `boundsInScreen` 中心并归一化；否则退化为调用方给的 `(xRatio, yRatio)`。 */
    fun targetOf(node: AccessibilityNodeInfo?, screenWidth: Int, screenHeight: Int,
                 xRatio: Float, yRatio: Float): Target {
        val bounds = Rect()
        node?.getBoundsInScreen(bounds)
        if (node == null || bounds.isEmpty || screenWidth <= 0 || screenHeight <= 0) return Target(xRatio, yRatio)
        val (cx, cy) = centerRatio(bounds.centerX(), bounds.centerY(), screenWidth, screenHeight)
        return Target(cx, cy)
    }

    /** 节点中心 → 归一化比例；屏幕尺寸由调用方提供，测试可用固定值。 */
    fun centerRatio(centerX: Int, centerY: Int, screenWidth: Int, screenHeight: Int): Pair<Float, Float> =
        Pair((centerX.toFloat() / screenWidth).coerceIn(0f, 1f), (centerY.toFloat() / screenHeight).coerceIn(0f, 1f))

    /** 点击手势：像素 = 比例 × 屏幕尺寸。 */
    fun tap(target: Target, screenWidth: Int, screenHeight: Int): GestureDescription {
        val path = Path().apply { moveTo(target.xRatio * screenWidth, target.yRatio * screenHeight) }
        return GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, TAP_DURATION_MS))
            .build()
    }

    /** 下滑手势：起点 [SCROLL_START_RATIO] 屏高，终点 = 起点 − `fraction` 屏高（默认正好 0.7 屏）。 */
    fun scrollDown(screenWidth: Int, screenHeight: Int, fraction: Float = SCROLL_FRACTION): GestureDescription =
        swipeUp(screenWidth, screenHeight, fraction, SCROLL_DURATION_MS)

    // 支付宝原生账单松手后还有惯性，短距离慢划为前后两屏保留重叠行。
    fun scrollAlipay(screenWidth: Int, screenHeight: Int): GestureDescription =
        swipeUp(screenWidth, screenHeight, 0.32f, 680L)

    /** 详情回查从旧到新，向下拖动列表，避免切进详情打断原生列表的分页请求。 */
    fun locateAlipayBill(screenWidth: Int, screenHeight: Int, newer: Boolean, fine: Boolean): GestureDescription {
        val distance = if (fine) 0.14f else 0.32f
        if (!newer) return swipeUp(screenWidth, screenHeight, distance, if (fine) 430L else 680L)
        val path = Path().apply {
            moveTo(screenWidth * 0.5f, screenHeight * 0.34f)
            lineTo(screenWidth * 0.5f, screenHeight * (0.34f + distance))
        }
        return GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, if (fine) 430L else 600L))
            .build()
    }

    private fun swipeUp(screenWidth: Int, screenHeight: Int, fraction: Float, durationMs: Long): GestureDescription {
        require(fraction > 0f && fraction <= 1f) { "滚动比例必须在 (0, 1]" }
        val x = screenWidth * SCROLL_X_RATIO
        val startY = screenHeight * SCROLL_START_RATIO
        val endY = (startY - screenHeight * fraction).coerceAtLeast(0f)
        val path = Path().apply { moveTo(x, startY); lineTo(x, endY) }
        return GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, durationMs))
            .build()
    }

    const val TAP_DURATION_MS: Long = 60L
    const val SCROLL_DURATION_MS: Long = 320L
    const val SCROLL_START_RATIO: Float = 0.85f
    const val SCROLL_X_RATIO: Float = 0.5f

    /** 把 [AccessibilityService.dispatchGesture] 包成可注入的窄接口（回调只用于失败上报）。 */
    class ServiceDispatcher(private val service: AccessibilityService) : GestureDispatcher {
        override fun dispatch(gesture: GestureDescription): Boolean =
            runCatching { service.dispatchGesture(gesture, null, null) }.getOrDefault(false)
    }
}

/** 供宿主执行手势的窄接口：生产用 [RpaGesture.ServiceDispatcher]，测试可注入假实现。 */
interface GestureDispatcher { fun dispatch(gesture: GestureDescription): Boolean }
