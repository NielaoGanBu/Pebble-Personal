package com.quietledger.app.core.engine.ocr

import android.graphics.Bitmap

/**
 * 离线 OCR 识别出的单框结果（像素坐标系，原点在图像左上角）。
 */
data class OcrBox(
    val text: String,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val confidence: Float,
) {
    val centerX: Float get() = (left + right) / 2f
    val centerY: Float get() = (top + bottom) / 2f
    val width: Float get() = (right - left).coerceAtLeast(0f)
    val height: Float get() = (bottom - top).coerceAtLeast(0f)
}

/**
 * 纯离线 OCR 引擎抽象（便于 JVM 单测注入假实现，不依赖 GMS / 网络）。
 */
interface OfflineOcrEngine {
    suspend fun recognize(bitmap: Bitmap): List<OcrBox>
}
