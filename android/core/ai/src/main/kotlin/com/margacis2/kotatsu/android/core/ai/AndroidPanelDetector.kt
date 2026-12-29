package com.margacis2.kotatsu.android.core.ai

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import com.margacis2.kotatsu.android.core.database.KotatsuAndroidDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class NormalizedPanelRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val score: Float = 1f
) {
    val width: Float get() = (right - left).coerceAtLeast(0.01f)
    val height: Float get() = (bottom - top).coerceAtLeast(0.01f)
    val centerX: Float get() = (left + right) / 2f
    val centerY: Float get() = (top + bottom) / 2f
}

class AndroidPanelDetector(
    db: KotatsuAndroidDatabase
) {
    val modelManager = AndroidPanelModelManager(db)
    private var activeSession: OrtSession? = null
    private var activeModelPath: String? = null

    suspend fun detectPanels(
        bitmap: Bitmap,
        variant: AndroidPanelModelVariant,
        isRightToLeft: Boolean,
        confidenceThreshold: Float = 0.35f
    ): List<NormalizedPanelRect> = withContext(Dispatchers.IO) {
        if (bitmap.width <= 0 || bitmap.height <= 0) return@withContext emptyList()
        val modelFile = modelManager.modelFileIfInstalled(variant) ?: return@withContext emptyList()

        modelManager.withEngineLock {
            val env = OrtEnvironment.getEnvironment()
            val session = getOrLoadSession(env, modelFile)
            val inputName = session.inputNames.first()
            val (inW, inH) = resolveInputSize(session, inputName, variant.inputSize)
            val prep = preprocess(bitmap, variant.isYolo, inW, inH)
            val shape = longArrayOf(1L, 3L, inH.toLong(), inW.toLong())
            val rawBoxes = mutableListOf<NormalizedPanelRect>()

            OnnxTensor.createTensor(env, prep.buffer, shape).use { inputTensor ->
                session.run(mapOf(inputName to inputTensor)).use { outputs ->
                    if (variant.isYolo) {
                        parseYoloOutput(outputs[0].value, prep, confidenceThreshold, rawBoxes)
                    } else {
                        parseRfDetrOutput(outputs, confidenceThreshold, rawBoxes)
                    }
                }
            }

            val deduped = suppressContained(applyNms(rawBoxes, iouThreshold = 0.45f))
            sortPanelsInReadingOrder(deduped, isRightToLeft)
        }
    }

    @Synchronized
    fun closeSession() {
        runCatching { activeSession?.close() }
        activeSession = null
        activeModelPath = null
    }

    private fun getOrLoadSession(env: OrtEnvironment, modelFile: File): OrtSession {
        val path = modelFile.absolutePath
        val existing = activeSession
        if (existing != null && activeModelPath == path) return existing
        closeSession()
        val opts = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(2)
        }
        val created = opts.use { env.createSession(path, it) }
        activeSession = created
        activeModelPath = path
        return created
    }

    private fun resolveInputSize(session: OrtSession, name: String, fallback: Int): Pair<Int, Int> {
        val shape = (session.inputInfo[name]?.info as? TensorInfo)?.shape
        if (shape != null && shape.size == 4 && shape[2] > 0 && shape[3] > 0) {
            return shape[3].toInt() to shape[2].toInt()
        }
        return fallback to fallback
    }

    private class Prepared(
        val buffer: FloatBuffer,
        val inW: Int,
        val inH: Int,
        val scaleX: Float,
        val scaleY: Float,
        val padX: Int,
        val padY: Int,
        val origW: Float,
        val origH: Float
    )

    private fun preprocess(bitmap: Bitmap, letterbox: Boolean, inW: Int, inH: Int): Prepared {
        val origW = bitmap.width.toFloat()
        val origH = bitmap.height.toFloat()
        var scaleX = inW / origW
        var scaleY = inH / origH
        var padX = 0
        var padY = 0

        val canvasBitmap = Bitmap.createBitmap(inW, inH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(canvasBitmap)
        canvas.drawColor(Color.rgb(114, 114, 114))
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

        if (letterbox) {
            val s = min(inW / origW, inH / origH)
            val newW = (origW * s).roundToInt().coerceIn(1, inW)
            val newH = (origH * s).roundToInt().coerceIn(1, inH)
            padX = (inW - newW) / 2
            padY = (inH - newH) / 2
            scaleX = newW / origW
            scaleY = newH / origH
            canvas.drawBitmap(
                bitmap,
                Rect(0, 0, bitmap.width, bitmap.height),
                RectF(padX.toFloat(), padY.toFloat(), (padX + newW).toFloat(), (padY + newH).toFloat()),
                paint
            )
        } else {
            canvas.drawBitmap(
                bitmap,
                Rect(0, 0, bitmap.width, bitmap.height),
                RectF(0f, 0f, inW.toFloat(), inH.toFloat()),
                paint
            )
        }

        val pixels = IntArray(inW * inH)
        canvasBitmap.getPixels(pixels, 0, inW, 0, 0, inW, inH)
        canvasBitmap.recycle()

        val plane = inW * inH
        val buffer = ByteBuffer.allocateDirect(3 * plane * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        val mean = floatArrayOf(0.485f, 0.456f, 0.406f)
        val std = floatArrayOf(0.229f, 0.224f, 0.225f)

        for (i in 0 until plane) {
            val rgb = pixels[i]
            val r = ((rgb ushr 16) and 0xFF) / 255f
            val g = ((rgb ushr 8) and 0xFF) / 255f
            val b = (rgb and 0xFF) / 255f
            if (letterbox) {
                buffer.put(i, r)
                buffer.put(plane + i, g)
                buffer.put(2 * plane + i, b)
            } else {
                buffer.put(i, (r - mean[0]) / std[0])
                buffer.put(plane + i, (g - mean[1]) / std[1])
                buffer.put(2 * plane + i, (b - mean[2]) / std[2])
            }
        }
        buffer.rewind()
        return Prepared(buffer, inW, inH, scaleX, scaleY, padX, padY, origW, origH)
    }

    private class Candidate(val a: Float, val b: Float, val c: Float, val d: Float, val score: Float)

    private fun parseYoloOutput(
        rawValue: Any?,
        prep: Prepared,
        threshold: Float,
        out: MutableList<NormalizedPanelRect>
    ) {
        val matrix = (rawValue as? Array<*>)?.firstOrNull() as? Array<*> ?: return
        if (matrix.isEmpty()) return
        val firstRow = matrix[0] as? FloatArray ?: return

        val channelsFirst = matrix.size < firstRow.size
        val candidates = ArrayList<Candidate>()

        if (channelsFirst) {
            if (matrix.size < 5) return
            val r0 = matrix[0] as FloatArray
            val r1 = matrix[1] as FloatArray
            val r2 = matrix[2] as FloatArray
            val r3 = matrix[3] as FloatArray
            val r4 = matrix[4] as FloatArray
            for (i in r0.indices) {
                if (r4[i] >= threshold) candidates.add(Candidate(r0[i], r1[i], r2[i], r3[i], r4[i]))
            }
        } else {
            for (rowAny in matrix) {
                val row = rowAny as? FloatArray ?: continue
                if (row.size < 5) continue
                if (row.size >= 6 && row[5].toInt() != 0) continue
                if (row[4] >= threshold) candidates.add(Candidate(row[0], row[1], row[2], row[3], row[4]))
            }
        }
        if (candidates.isEmpty()) return

        val normalized = candidates.all { max(max(it.a, it.b), max(it.c, it.d)) <= 1.5f }
        val sx = if (normalized) prep.inW.toFloat() else 1f
        val sy = if (normalized) prep.inH.toFloat() else 1f

        for (c in candidates) {
            val px1 = if (channelsFirst) (c.a - c.c / 2f) * sx else c.a * sx
            val py1 = if (channelsFirst) (c.b - c.d / 2f) * sy else c.b * sy
            val px2 = if (channelsFirst) (c.a + c.c / 2f) * sx else c.c * sx
            val py2 = if (channelsFirst) (c.b + c.d / 2f) * sy else c.d * sy

            val x1 = ((px1 - prep.padX) / prep.scaleX / prep.origW).coerceIn(0f, 1f)
            val y1 = ((py1 - prep.padY) / prep.scaleY / prep.origH).coerceIn(0f, 1f)
            val x2 = ((px2 - prep.padX) / prep.scaleX / prep.origW).coerceIn(0f, 1f)
            val y2 = ((py2 - prep.padY) / prep.scaleY / prep.origH).coerceIn(0f, 1f)

            if (x2 - x1 > 0.03f && y2 - y1 > 0.03f) {
                out.add(NormalizedPanelRect(x1, y1, x2, y2, c.score))
            }
        }
    }

    private fun parseRfDetrOutput(
        outputs: OrtSession.Result,
        threshold: Float,
        out: MutableList<NormalizedPanelRect>
    ) {
        val boxesValue = outputs.get("dets").orElse(null) ?: if (outputs.size() > 0) outputs[0] else null
        val logitsValue = outputs.get("labels").orElse(null) ?: if (outputs.size() > 1) outputs[1] else null

        var boxes = (boxesValue?.value as? Array<*>)?.firstOrNull() as? Array<*> ?: return
        var logits = (logitsValue?.value as? Array<*>)?.firstOrNull() as? Array<*> ?: return

        val boxDim = (boxes.firstOrNull() as? FloatArray)?.size
        val logitDim = (logits.firstOrNull() as? FloatArray)?.size
        if (boxDim != 4 && logitDim == 4) {
            val tmp = boxes; boxes = logits; logits = tmp
        }

        val numClasses = (logits.firstOrNull() as? FloatArray)?.size ?: return
        val panelIdx = when {
            numClasses >= 4 -> 1
            numClasses == 3 -> 0
            numClasses == 2 -> 1
            else -> 0
        }

        for (i in boxes.indices) {
            val box = boxes[i] as? FloatArray ?: continue
            val scores = logits.getOrNull(i) as? FloatArray ?: continue
            if (box.size < 4 || panelIdx >= scores.size) continue

            val prob = 1f / (1f + exp(-scores[panelIdx]))
            if (prob < threshold) continue

            val cx = box[0]; val cy = box[1]; val w = box[2]; val h = box[3]
            val x1 = (cx - w / 2f).coerceIn(0f, 1f)
            val y1 = (cy - h / 2f).coerceIn(0f, 1f)
            val x2 = (cx + w / 2f).coerceIn(0f, 1f)
            val y2 = (cy + h / 2f).coerceIn(0f, 1f)

            if (x2 - x1 > 0.03f && y2 - y1 > 0.03f) {
                out.add(NormalizedPanelRect(x1, y1, x2, y2, prob))
            }
        }
    }

    companion object {
        val FULL_PAGE = NormalizedPanelRect(0f, 0f, 1f, 1f)

        fun applyNms(boxes: List<NormalizedPanelRect>, iouThreshold: Float): List<NormalizedPanelRect> {
            val sorted = boxes.sortedByDescending { it.score }
            val kept = mutableListOf<NormalizedPanelRect>()
            for (candidate in sorted) {
                val overlaps = kept.any { existing -> computeIoU(existing, candidate) > iouThreshold }
                if (!overlaps) kept.add(candidate)
            }
            return kept
        }

        private fun intersectionArea(a: NormalizedPanelRect, b: NormalizedPanelRect): Float {
            val w = (min(a.right, b.right) - max(a.left, b.left)).coerceAtLeast(0f)
            val h = (min(a.bottom, b.bottom) - max(a.top, b.top)).coerceAtLeast(0f)
            return w * h
        }

        private fun computeIoU(a: NormalizedPanelRect, b: NormalizedPanelRect): Float {
            val inter = intersectionArea(a, b)
            val union = (a.width * a.height) + (b.width * b.height) - inter
            return if (union <= 0f) 0f else inter / union
        }

        fun suppressContained(boxes: List<NormalizedPanelRect>): List<NormalizedPanelRect> {
            if (boxes.size < 3) return boxes
            return boxes.filter { outer ->
                val outerArea = outer.width * outer.height
                val inside = boxes.count { other ->
                    val otherArea = other.width * other.height
                    other !== outer &&
                        otherArea < outerArea * 0.9f &&
                        intersectionArea(outer, other) / otherArea >= 0.9f
                }
                inside < 2
            }
        }

        fun sortPanelsInReadingOrder(
            panels: List<NormalizedPanelRect>,
            isRightToLeft: Boolean
        ): List<NormalizedPanelRect> {
            if (panels.size <= 1) return panels
            val tol = 0.01f

            fun split(
                sorted: List<NormalizedPanelRect>,
                lo: (NormalizedPanelRect) -> Float,
                hi: (NormalizedPanelRect) -> Float
            ): List<List<NormalizedPanelRect>> {
                val groups = mutableListOf(mutableListOf(sorted[0]))
                var edge = hi(sorted[0])
                for (p in sorted.drop(1)) {
                    if (lo(p) >= edge - tol) groups.add(mutableListOf(p)) else groups.last().add(p)
                    edge = max(edge, hi(p))
                }
                return groups
            }

            val rows = split(panels.sortedBy { it.top }, { it.top }, { it.bottom })
            if (rows.size > 1) return rows.flatMap { sortPanelsInReadingOrder(it, isRightToLeft) }

            val cols = split(panels.sortedBy { it.left }, { it.left }, { it.right })
                .let { if (isRightToLeft) it.reversed() else it }
            if (cols.size > 1) return cols.flatMap { sortPanelsInReadingOrder(it, isRightToLeft) }

            return panels.sortedWith(
                compareBy<NormalizedPanelRect> { (it.top * 20).toInt() }
                    .thenBy { if (isRightToLeft) -it.right else it.left }
            )
        }
    }
}
