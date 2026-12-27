package com.quietledger.app.core.engine.ocr

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.nio.FloatBuffer
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 纯离线 PP-OCRv6 small ONNX Runtime 推理引擎（`assets/ocr/` 内置模型，0 联网权限）。
 *
 * 字符表直接读模型 metadata 的 `character` 字段（训练时嵌入的权威字符表，18708 行 + CTC blank
 * 对齐 vocab=18710），不依赖外部字典文件，杜绝字典行数与模型 vocab 对不齐导致的字符错位。
 */
class RapidOcrOnnxEngine(private val context: Context) : OfflineOcrEngine {

    private val initMutex = Mutex()
    private var env: OrtEnvironment? = null
    private var detSession: OrtSession? = null
    private var recSession: OrtSession? = null
    private var dict: List<String> = emptyList()

    override suspend fun recognize(bitmap: Bitmap): List<OcrBox> = withContext(Dispatchers.Default) {
        ensureLoaded()
        val environment = env ?: return@withContext emptyList()
        val det = detSession ?: return@withContext emptyList()
        val rec = recSession ?: return@withContext emptyList()
        if (dict.isEmpty() || bitmap.width <= 0 || bitmap.height <= 0) return@withContext emptyList()

        val rawBoxes = detectBoxes(environment, det, bitmap)
        if (rawBoxes.isEmpty()) return@withContext emptyList()

        val results = mutableListOf<OcrBox>()
        for (rect in rawBoxes) {
            recognizeCrop(environment, rec, bitmap, rect.left, rect.top, rect.right, rect.bottom)?.let(results::add)
        }
        results
    }

    private fun recognizeCrop(
        environment: OrtEnvironment,
        rec: OrtSession,
        bitmap: Bitmap,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
    ): OcrBox? {
        if (bitmap.width < 4 || bitmap.height < 4) return null
        val l = left.roundToInt().coerceIn(0, bitmap.width - 1)
        val t = top.roundToInt().coerceIn(0, bitmap.height - 1)
        val maxW = bitmap.width - l
        val maxH = bitmap.height - t
        if (maxW < 4 || maxH < 4) return null
        val w = (right.roundToInt() - l).coerceIn(4, maxW)
        val h = (bottom.roundToInt() - t).coerceIn(4, maxH)
        val crop = Bitmap.createBitmap(bitmap, l, t, w, h)
        val (text, conf) = recognizeLine(environment, rec, crop)
        if (crop !== bitmap) crop.recycle()
        return if (text.isBlank()) null
        else OcrBox(text, l.toFloat(), t.toFloat(), (l + w).toFloat(), (t + h).toFloat(), conf)
    }

    private suspend fun ensureLoaded() {
        if (detSession != null && recSession != null && dict.isNotEmpty()) return
        initMutex.withLock {
            if (detSession != null && recSession != null && dict.isNotEmpty()) return
            val environment = OrtEnvironment.getEnvironment()
            val assets = context.assets
            val detBytes = assets.open("$OCR_ASSET_DIR/$DET_MODEL").use { it.readBytes() }
            val recBytes = assets.open("$OCR_ASSET_DIR/$REC_MODEL").use { it.readBytes() }
            val opts = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(2)
            }
            env = environment
            detSession = environment.createSession(detBytes, opts)
            recSession = environment.createSession(recBytes, opts)
            // 字符表从 rec 模型 metadata 的 `character` 字段读（PP-OCRv6 训练时嵌入，权威一致）。
            dict = buildDict(recSession!!)
        }
    }

    /**
     * 从模型 metadata 读字符表：索引 0 是 CTC blank（空串），其后是 metadata `character` 的逐行字符。
     * 模型输出 vocab=18710，character 有 18708 行，中间对齐差异（末位 padding）由 `bestIdx < dict.size`
     * 的边界检查兜底，不会越界。
     */
    private fun buildDict(session: OrtSession): List<String> {
        val character = runCatching {
            session.metadata.getCustomMetadataValue("character").orElse(null)
        }.getOrNull() ?: return emptyList()
        return buildList {
            add("") // CTC blank，索引 0
            character.split('\n').forEach { line -> add(line) }
        }
    }

    private data class RectFBox(val left: Float, val top: Float, val right: Float, val bottom: Float)

    private fun detectBoxes(env: OrtEnvironment, session: OrtSession, src: Bitmap): List<RectFBox> {
        val maxSide = 960f
        val scale = min(1f, maxSide / max(src.width, src.height))
        val targetW = (((src.width * scale) / 32f).roundToInt().coerceAtLeast(1)) * 32
        val targetH = (((src.height * scale) / 32f).roundToInt().coerceAtLeast(1)) * 32
        val resized = if (targetW == src.width && targetH == src.height) {
            src
        } else {
            Bitmap.createScaledBitmap(src, targetW, targetH, true)
        }

        val pixels = IntArray(targetW * targetH)
        resized.getPixels(pixels, 0, targetW, 0, 0, targetW, targetH)
        if (resized != src) resized.recycle()

        val planeSize = targetW * targetH
        val buf = FloatBuffer.allocate(3 * planeSize)
        val arr = buf.array()
        // ImageNet BGR/RGB 均值方差归一化 (PP-OCRv4 det)
        val mean = floatArrayOf(0.485f, 0.456f, 0.406f)
        val std = floatArrayOf(0.229f, 0.224f, 0.225f)
        for (i in 0 until planeSize) {
            val px = pixels[i]
            val r = Color.red(px) / 255f
            val g = Color.green(px) / 255f
            val b = Color.blue(px) / 255f
            arr[i] = (r - mean[0]) / std[0]
            arr[planeSize + i] = (g - mean[1]) / std[1]
            arr[2 * planeSize + i] = (b - mean[2]) / std[2]
        }

        val inputName = session.inputNames.first()
        val tensor = OnnxTensor.createTensor(env, buf, longArrayOf(1, 3, targetH.toLong(), targetW.toLong()))
        val output = tensor.use { t ->
            session.run(mapOf(inputName to t)).use { res ->
                val outTensor = res[0] as OnnxTensor
                outTensor.floatBuffer.let { fb ->
                    FloatArray(fb.remaining()).also { fb.get(it) }
                }
            }
        }

        // 连通域扫描二值化概率图 (threshold = 0.30f)，提取文本外接框
        val mask = BooleanArray(planeSize) { output[it] > DET_THRESH }
        val visited = BooleanArray(planeSize)
        val boxes = mutableListOf<RectFBox>()
        val queue = IntArray(planeSize)
        val scaleX = src.width.toFloat() / targetW
        val scaleY = src.height.toFloat() / targetH

        for (start in 0 until planeSize) {
            if (!mask[start] || visited[start]) continue
            var head = 0
            var tail = 0
            queue[tail++] = start
            visited[start] = true
            var minX = targetW
            var minY = targetH
            var maxX = 0
            var maxY = 0
            var area = 0
            while (head < tail) {
                val idx = queue[head++]
                val x = idx % targetW
                val y = idx / targetW
                area++
                if (x < minX) minX = x
                if (x > maxX) maxX = x
                if (y < minY) minY = y
                if (y > maxY) maxY = y
                val neighbors = intArrayOf(
                    if (x > 0) idx - 1 else -1,
                    if (x + 1 < targetW) idx + 1 else -1,
                    if (y > 0) idx - targetW else -1,
                    if (y + 1 < targetH) idx + targetW else -1,
                )
                for (n in neighbors) {
                    if (n >= 0 && mask[n] && !visited[n]) {
                        visited[n] = true
                        queue[tail++] = n
                    }
                }
            }
            if (area < 12) continue
            val bw = maxX - minX + 1
            val bh = maxY - minY + 1
            if (bw < 4 || bh < 3) continue
            // 适度 unclip 扩展文字边界，避免切掉符号与小数点
            val padX = (bh * 0.35f).coerceAtLeast(2f)
            val padY = (bh * 0.28f).coerceAtLeast(2f)
            boxes += RectFBox(
                left = ((minX - padX) * scaleX).coerceIn(0f, src.width.toFloat()),
                top = ((minY - padY) * scaleY).coerceIn(0f, src.height.toFloat()),
                right = ((maxX + 1 + padX) * scaleX).coerceIn(0f, src.width.toFloat()),
                bottom = ((maxY + 1 + padY) * scaleY).coerceIn(0f, src.height.toFloat()),
            )
        }
        return boxes.sortedWith(compareBy({ it.top }, { it.left }))
    }

    private fun recognizeLine(env: OrtEnvironment, session: OrtSession, crop: Bitmap): Pair<String, Float> {
        val recH = 48
        val ratio = crop.width.toFloat() / crop.height.coerceAtLeast(1)
        val recW = (recH * ratio).roundToInt().coerceIn(16, 640)
        val resized = Bitmap.createScaledBitmap(crop, recW, recH, true)
        val pixels = IntArray(recW * recH)
        resized.getPixels(pixels, 0, recW, 0, 0, recW, recH)
        if (resized != crop) resized.recycle()

        val planeSize = recW * recH
        val buf = FloatBuffer.allocate(3 * planeSize)
        val arr = buf.array()
        for (i in 0 until planeSize) {
            val px = pixels[i]
            arr[i] = (Color.red(px) / 255f - 0.5f) / 0.5f
            arr[planeSize + i] = (Color.green(px) / 255f - 0.5f) / 0.5f
            arr[2 * planeSize + i] = (Color.blue(px) / 255f - 0.5f) / 0.5f
        }

        val inputName = session.inputNames.first()
        val tensor = OnnxTensor.createTensor(env, buf, longArrayOf(1, 3, recH.toLong(), recW.toLong()))
        val (probs, shape) = tensor.use { t ->
            session.run(mapOf(inputName to t)).use { res ->
                val outTensor = res[0] as OnnxTensor
                val s = outTensor.info.shape
                val fb = outTensor.floatBuffer
                FloatArray(fb.remaining()).also { fb.get(it) } to s
            }
        }

        if (shape.size < 3) return "" to 0f
        val timeSteps = shape[1].toInt()
        val numClasses = shape[2].toInt()
        val sb = StringBuilder()
        var lastIdx = 0
        var confSum = 0f
        var charCount = 0

        for (t in 0 until timeSteps) {
            val offset = t * numClasses
            var bestIdx = 0
            var bestVal = Float.NEGATIVE_INFINITY
            for (c in 0 until numClasses) {
                val v = probs[offset + c]
                if (v > bestVal) {
                    bestVal = v
                    bestIdx = c
                }
            }
            if (bestIdx > 0 && bestIdx != lastIdx && bestIdx < dict.size) {
                sb.append(dict[bestIdx])
                confSum += bestVal
                charCount++
            }
            lastIdx = bestIdx
        }
        val avgConf = if (charCount > 0) (confSum / charCount).coerceIn(0f, 1f) else 0f
        return sb.toString().trim() to avgConf
    }

    companion object {
        private const val OCR_ASSET_DIR = "ocr"
        private const val DET_MODEL = "PP-OCRv6_det_small.onnx"
        private const val REC_MODEL = "PP-OCRv6_rec_small.onnx"
        /** PP-OCRv6 det 后处理阈值（configs/det/PP-OCRv6/PP-OCRv6_small_det.yml 的 thresh=0.2）。 */
        private const val DET_THRESH = 0.20f
    }
}
