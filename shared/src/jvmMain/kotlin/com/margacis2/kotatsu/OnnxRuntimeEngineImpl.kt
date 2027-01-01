package com.margacis2.kotatsu

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import java.awt.Color
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Loaded dynamically inside [OnnxRuntimeLoader.IsolatedOrtClassLoader].
 * Do NOT reference this class directly from the main app; always interact via [PanelDetectorEngine].
 */
class OnnxRuntimeEngineImpl : PanelDetectorEngine {

    private val environment: OrtEnvironment by lazy { OrtEnvironment.getEnvironment() }
    private val diagLogged = ConcurrentHashMap.newKeySet<String>()

    private var activeModelPath: String? = null
    private var activeSession: OrtSession? = null

    @Synchronized
    override fun inspectAndValidateModel(modelFile: File, fallbackInputSize: Int): Int {
        OrtSession.SessionOptions().use { opts ->
            environment.createSession(modelFile.absolutePath, opts).use { s ->
                val firstInput = s.inputInfo.values.firstOrNull()?.info as? TensorInfo
                    ?: error("Model has no valid tensor input.")
                require(firstInput.shape.size == 4) {
                    "Expected 4D image input [1, 3, H, W], got ${firstInput.shape.toList()}"
                }
                val h = firstInput.shape[2].toInt()
                return if (h > 0) h else fallbackInputSize
            }
        }
    }

    @Synchronized
    override fun detectPanels(
        image: BufferedImage,
        modelId: String,
        modelFile: File,
        isYolo: Boolean,
        fallbackInputSize: Int,
        isRightToLeft: Boolean,
        confidenceThreshold: Float
    ): List<NormalizedPanelRect> {
        if (image.width <= 0 || image.height <= 0 || !modelFile.exists()) return emptyList()

        val session = getOrLoadSession(modelFile)
        val inputName = session.inputNames.first()
        val (inW, inH) = resolveInputSize(session, inputName, fallbackInputSize)
        val prep = preprocess(image, isYolo, inW, inH)
        val shape = longArrayOf(1L, 3L, inH.toLong(), inW.toLong())
        val rawBoxes = mutableListOf<NormalizedPanelRect>()

        OnnxTensor.createTensor(environment, prep.buffer, shape).use { inputTensor ->
            session.run(mapOf(inputName to inputTensor)).use { outputs ->
                if (isYolo) {
                    parseYoloOutput(modelId, outputs[0].value, prep, confidenceThreshold, rawBoxes)
                } else {
                    parseRfDetrOutput(modelId, outputs, confidenceThreshold, rawBoxes)
                }
            }
        }

        val deduped = OnnxPanelDetector.suppressContained(OnnxPanelDetector.applyNms(rawBoxes, iouThreshold = 0.45f))
        return OnnxPanelDetector.sortPanelsInReadingOrder(deduped, isRightToLeft)
    }

    @Synchronized
    override fun closeSession() {
        runCatching { activeSession?.close() }
        activeSession = null
        activeModelPath = null
    }

    private fun getOrLoadSession(modelFile: File): OrtSession {
        val path = modelFile.absolutePath
        val existing = activeSession
        if (existing != null && activeModelPath == path) return existing

        closeSession()
        val tryDml = !com.margacis2.kotatsu.companion.core.BackendFailureTracker.isMarkedUnsafe(
            path,
            com.margacis2.kotatsu.companion.core.AiBackendType.DIRECTML
        )
        val created = if (tryDml) {
            val dmlOpts = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(2)
                setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL)
                runCatching { setCPUArenaAllocator(false) }
                val ok = runCatching {
                    val m = OrtSession.SessionOptions::class.java.getDeclaredMethod(
                        "addExecutionProvider",
                        String::class.java,
                        Map::class.java
                    )
                    m.isAccessible = true
                    m.invoke(this, "DML", mapOf("device_id" to "0"))
                }.isSuccess || runCatching {
                    javaClass.getMethod("addDirectML", Int::class.javaPrimitiveType).invoke(this, 0)
                }.isSuccess
                if (ok) runCatching { setMemoryPatternOptimization(false) }
            }
            try {
                dmlOpts.use { environment.createSession(path, it) }
            } catch (_: Throwable) {
                com.margacis2.kotatsu.companion.core.BackendFailureTracker.recordFailure(
                    path,
                    com.margacis2.kotatsu.companion.core.AiBackendType.DIRECTML
                )
                OrtSession.SessionOptions().apply {
                    setIntraOpNumThreads(2)
                    runCatching { setCPUArenaAllocator(false) }
                }.use { environment.createSession(path, it) }
            }
        } else {
            OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(2)
                runCatching { setCPUArenaAllocator(false) }
            }.use { environment.createSession(path, it) }
        }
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

    private fun preprocess(image: BufferedImage, letterbox: Boolean, inW: Int, inH: Int): Prepared {
        val origW = image.width.toFloat()
        val origH = image.height.toFloat()
        var scaleX = inW / origW
        var scaleY = inH / origH
        var padX = 0
        var padY = 0

        val canvas = BufferedImage(inW, inH, BufferedImage.TYPE_INT_RGB)
        val g = canvas.createGraphics()
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
            g.color = Color(114, 114, 114)
            g.fillRect(0, 0, inW, inH)

            if (letterbox) {
                val s = min(inW / origW, inH / origH)
                val newW = (origW * s).roundToInt().coerceIn(1, inW)
                val newH = (origH * s).roundToInt().coerceIn(1, inH)
                padX = (inW - newW) / 2
                padY = (inH - newH) / 2
                scaleX = newW / origW
                scaleY = newH / origH
                g.drawImage(image, padX, padY, newW, newH, null)
            } else {
                g.drawImage(image, 0, 0, inW, inH, null)
            }
        } finally {
            g.dispose()
        }

        val pixels = canvas.getRGB(0, 0, inW, inH, null, 0, inW)
        val plane = inW * inH
        val buffer = ByteBuffer.allocateDirect(3 * plane * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        val mean = floatArrayOf(0.485f, 0.456f, 0.406f)
        val std = floatArrayOf(0.229f, 0.224f, 0.225f)

        for (i in 0 until plane) {
            val rgb = pixels[i]
            val r = ((rgb shr 16) and 0xFF) / 255f
            val gr = ((rgb shr 8) and 0xFF) / 255f
            val b = (rgb and 0xFF) / 255f
            if (letterbox) {
                buffer.put(i, r)
                buffer.put(plane + i, gr)
                buffer.put(2 * plane + i, b)
            } else {
                buffer.put(i, (r - mean[0]) / std[0])
                buffer.put(plane + i, (gr - mean[1]) / std[1])
                buffer.put(2 * plane + i, (b - mean[2]) / std[2])
            }
        }
        buffer.rewind()
        return Prepared(buffer, inW, inH, scaleX, scaleY, padX, padY, origW, origH)
    }

    private class Candidate(val a: Float, val b: Float, val c: Float, val d: Float, val score: Float)

    private fun parseYoloOutput(
        modelId: String,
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

        if (diagLogged.add(modelId)) {
            panelLog("$modelId output matrix=${matrix.size}x${firstRow.size} candidates>=${threshold}: ${candidates.size}")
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

    private fun panelClassIndex(numClasses: Int): Int = when {
        numClasses >= 4 -> 1
        numClasses == 3 -> 0
        numClasses == 2 -> 1
        else -> 0
    }

    private fun parseRfDetrOutput(
        modelId: String,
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
        val panelIdx = panelClassIndex(numClasses)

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
}
