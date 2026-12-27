package com.quietledger.app.core.engine.campus

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import com.quietledger.app.core.engine.ocr.OcrBox
import com.quietledger.app.core.engine.ocr.OfflineOcrEngine

/**
 * 东北大学一卡通 `validateimage.ashx` 离线验证码识别器：
 * - 将原始 4 位数字验证码放大 3 倍并在四周填充 24px 白色边距，提升小字号在 PP-OCR 下的检出率；
 * - 复用现有离线 [OfflineOcrEngine]，合并按横坐标排序后的文本并做易混淆数字归一，仅返回严格 4 位纯数字。
 */
object CampusEcardCaptchaOcr {

    private const val SCALE_FACTOR = 3
    private const val WHITE_PADDING_PX = 24
    private const val CAPTCHA_DIGIT_LENGTH = 4

    suspend fun recognize(engine: OfflineOcrEngine, imageBytes: ByteArray): String? {
        if (imageBytes.isEmpty()) return null
        val raw = BitmapFactory.decodeByteArray(imageBytes, 0, imageBytes.size) ?: return null
        val prepared = preprocessBitmap(raw)
        if (prepared !== raw) raw.recycle()
        return try {
            val boxes = engine.recognize(prepared)
            cleanCaptchaDigits(boxes)
        } finally {
            prepared.recycle()
        }
    }

    internal fun preprocessBitmap(source: Bitmap): Bitmap {
        val scaledW = (source.width * SCALE_FACTOR).coerceAtLeast(1)
        val scaledH = (source.height * SCALE_FACTOR).coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(source, scaledW, scaledH, true)
        val padded = Bitmap.createBitmap(
            scaledW + WHITE_PADDING_PX * 2,
            scaledH + WHITE_PADDING_PX * 2,
            Bitmap.Config.ARGB_8888,
        )
        val canvas = Canvas(padded)
        canvas.drawColor(Color.WHITE)
        canvas.drawBitmap(scaled, WHITE_PADDING_PX.toFloat(), WHITE_PADDING_PX.toFloat(), null)
        if (scaled !== source) scaled.recycle()
        return padded
    }

    internal fun cleanCaptchaDigits(boxes: List<OcrBox>): String? {
        if (boxes.isEmpty()) return null
        val merged = boxes.sortedBy { it.left }.joinToString(separator = "") { it.text }
        return cleanDigitsString(merged)
    }

    internal fun cleanDigitsString(rawText: String): String? {
        if (rawText.isBlank()) return null
        val sb = StringBuilder(CAPTCHA_DIGIT_LENGTH)
        for (ch in rawText) {
            val mapped = when (ch) {
                'I', 'l', '|' -> '1'
                'O', 'o' -> '0'
                'S', 's' -> '5'
                else -> ch
            }
            if (mapped in '0'..'9') {
                sb.append(mapped)
            }
        }
        return if (sb.length == CAPTCHA_DIGIT_LENGTH) sb.toString() else null
    }
}
