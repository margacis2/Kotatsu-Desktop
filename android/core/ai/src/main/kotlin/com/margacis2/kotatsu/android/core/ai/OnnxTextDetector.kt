package com.margacis2.kotatsu.android.core.ai

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import com.margacis2.kotatsu.android.core.common.AndroidAiPerformanceProfile
import com.margacis2.kotatsu.android.core.common.AndroidReadingDirection
import com.margacis2.kotatsu.companion.core.translation.SharedTranslationAdapterType
import com.margacis2.kotatsu.companion.core.translation.SharedTranslationCatalog
import com.margacis2.kotatsu.companion.core.translation.SharedTranslationModelSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.LongBuffer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * ONNX text & speech-bubble detector supporting:
 * - RT-DETRv2 comic bubble/text detector (`bubble`, `text_bubble`, `text_free`)
 * - PP-OCRv3 DBNet dense probability-map detector (also usable standalone or for intra-bubble line splitting)
 * - Automatic vertical slicing for tall webtoon strips + RTL/LTR/Vertical reading order sorting
 */
class OnnxTextDetector(
    private val modelManager: TranslationModelManager
) : TextDetectorEngine {

    private val mutex = Mutex()
    private var activeSession: OrtSession? = null
    private var activeKey: String = ""
    private var activeEp: String = "CPUExecutionProvider"
    private var rtDetrScratchSize: Int = 0
    private var rtDetrBmp: Bitmap? = null
    private var rtDetrPixels: IntArray? = null
    private var rtDetrFloats: FloatArray? = null
    private var rtDetrBuf: java.nio.FloatBuffer? = null
    private var rtDetrSzBuf: java.nio.LongBuffer? = null
    private val scalePaint = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG)

    @Volatile
    internal var lastStageProfile: OrtStageProfileSnapshot = OrtStageProfileSnapshot()
        private set

    private var runPreNs: Long = 0L
    private var runInferNs: Long = 0L
    private var runPostNs: Long = 0L

    init {
        modelManager.registerUnloadHook { modelId ->
            if (activeKey.startsWith("$modelId|")) {
                closeSessions()
            }
        }
    }

    override suspend fun detect(
        bitmap: Bitmap,
        modelId: String,
        readingDirection: AndroidReadingDirection,
        profile: AndroidAiPerformanceProfile,
        threads: Int
    ): Result<List<DetectedTextRegion>> = withContext(Dispatchers.IO) {
        runCatching {
            if (modelId.isBlank()) {
                error("Text detector model is deactivated. Tap Activate in AI Studio -> Translator.")
            }
            val spec = modelManager.validateInstalledModelFiles(modelId).getOrThrow()
            val file = modelManager.componentFile(spec, "detector")
                ?: error("Detector ONNX missing for ${spec.name}")

            mutex.withLock {
                runPreNs = 0L
                runInferNs = 0L
                runPostNs = 0L
                val initT0 = System.nanoTime()
                val hadCached = activeSession != null && activeKey == "${spec.id}|${file.absolutePath}|${threads.coerceIn(1, 4)}"
                val session = getOrCreateSession(spec, file, threads)
                val initMs = if (hadCached) 0.0 else (System.nanoTime() - initT0) / 1_000_000.0
                val rawRegions = when (spec.adapterType) {
                    SharedTranslationAdapterType.RTDETR_COMIC_BUBBLE ->
                        detectRtDetrPagedOrSliced(bitmap, session, spec.inputSize, profile)
                    SharedTranslationAdapterType.PPOCR_DB_DETECTOR ->
                        detectDbNetRegions(bitmap, session, profile)
                    else -> error("Unsupported detector adapter: ${spec.adapterType}")
                }
                val sortT0 = System.nanoTime()
                val sorted = sortRegionsInReadingOrder(rawRegions, readingDirection)
                runPostNs += (System.nanoTime() - sortT0)
                lastStageProfile = OrtStageProfileSnapshot(
                    modelId = spec.id,
                    modelVersion = spec.expectedSizeBytes.toString(),
                    executionProvider = activeEp,
                    inputDimensions = "${bitmap.width}x${bitmap.height}->${spec.inputSize}",
                    initMs = initMs,
                    preprocessMs = runPreNs / 1_000_000.0,
                    inferMs = runInferNs / 1_000_000.0,
                    postprocessMs = runPostNs / 1_000_000.0,
                    count = sorted.size
                )
                sorted
            }
        }
    }

    /**
     * Optional intra-region line splitter using PP-OCRv3 DBNet if installed, otherwise fast
     * projection-profile segmentation for vertical/horizontal speech bubble strips.
     */
    suspend fun detectLinesWithinBitmap(
        crop: Bitmap,
        isVertical: Boolean,
        threads: Int
    ): List<NormalizedBox> = withContext(Dispatchers.IO) {
        val dbSpec = SharedTranslationCatalog.getSpec("ppocr_v3_mobile_det")
        if (dbSpec != null && modelManager.isModelReady(dbSpec.id)) {
            val f = modelManager.componentFile(dbSpec, "detector")
            if (f != null && f.exists()) {
                val boxes = runCatching {
                    mutex.withLock {
                        val sess = getOrCreateSession(dbSpec, f, threads)
                        runDbNetBoxes(crop, sess, targetMaxSide = 640, thresh = 0.28f)
                    }
                }.getOrDefault(emptyList())
                if (boxes.isNotEmpty()) {
                    return@withContext sortLines(boxes, isVertical)
                }
            }
        }
        splitLinesByProjection(crop, isVertical)
    }

    override fun closeSessions() {
        val acquired = mutex.tryLock()
        try {
            if (acquired) closeSessionsLocked()
        } finally {
            if (acquired) mutex.unlock()
        }
    }

    private fun closeSessionsLocked() {
        runCatching { activeSession?.close() }
        activeSession = null
        activeKey = ""
        runCatching { rtDetrBmp?.let { if (!it.isRecycled) it.recycle() } }
        rtDetrBmp = null
        rtDetrScratchSize = 0
        rtDetrPixels = null
        rtDetrFloats = null
        rtDetrBuf = null
    }

    private fun getOrCreateSession(
        spec: SharedTranslationModelSpec,
        modelFile: File,
        threads: Int
    ): OrtSession {
        val effThreads = threads.coerceIn(1, 4)
        val key = "${spec.id}|${modelFile.absolutePath}|$effThreads"
        val cur = activeSession
        if (cur != null && activeKey == key) return cur
        closeSessionsLocked()
        val env = OrtEnvironment.getEnvironment()
        val (sess, epUsed) = OrtTranslationSupport.createSessionWithProvider(
            env = env,
            modelPath = modelFile.absolutePath,
            modelId = spec.id,
            threads = effThreads,
            allowXnnpack = OrtTranslationSupport.shouldAllowXnnpack(spec.id)
        )
        activeSession = sess
        activeKey = key
        activeEp = epUsed
        return sess
    }

    private fun detectRtDetrPagedOrSliced(
        bitmap: Bitmap,
        session: OrtSession,
        inputSize: Int,
        profile: AndroidAiPerformanceProfile
    ): List<DetectedTextRegion> {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return emptyList()

        val aspect = h.toFloat() / w.toFloat()
        if (aspect <= 2.1f) {
            return runRtDetrOnSlice(bitmap, session, inputSize, 0f, 1f)
        }

        // Tall Webtoon strip: slice vertically with 22% overlap so bubbles never get squashed
        val sliceH = (w * 1.45f).roundToInt().coerceAtLeast(min(h, 640))
        val stepH = (sliceH * 0.78f).roundToInt().coerceAtLeast(1)
        val maxSlices = when (profile) {
            AndroidAiPerformanceProfile.BATTERY_SAVER -> 8
            AndroidAiPerformanceProfile.BALANCED -> 14
            AndroidAiPerformanceProfile.PERFORMANCE -> 24
        }
        val rawBubbles = mutableListOf<RawDet>()
        val rawTexts = mutableListOf<RawDet>()

        var topPx = 0
        var count = 0
        while (topPx < h && count < maxSlices) {
            val bottomPx = min(h, topPx + sliceH)
            val actualTop = if (bottomPx - topPx < sliceH / 2 && topPx > 0) max(0, h - sliceH) else topPx
            val sliceBmp = Bitmap.createBitmap(bitmap, 0, actualTop, w, bottomPx - actualTop)
            try {
                val sliceTopNorm = actualTop.toFloat() / h.toFloat()
                val sliceSpanNorm = (bottomPx - actualTop).toFloat() / h.toFloat()
                val dets = runRtDetrRaw(sliceBmp, session, inputSize)
                for (d in dets) {
                    val mapped = NormalizedBox(
                        left = d.box.left,
                        top = (sliceTopNorm + d.box.top * sliceSpanNorm).coerceIn(0f, 1f),
                        right = d.box.right,
                        bottom = (sliceTopNorm + d.box.bottom * sliceSpanNorm).coerceIn(0f, 1f)
                    )
                    val globalDet = RawDet(d.label, d.score, mapped)
                    if (d.label == 0) rawBubbles.add(globalDet) else rawTexts.add(globalDet)
                }
            } finally {
                sliceBmp.recycle()
            }
            if (bottomPx >= h) break
            topPx += stepH
            count++
        }
        return pairBubblesAndTexts(
            bubbles = nmsRaw(rawBubbles, 0.45f),
            texts = nmsRaw(rawTexts, 0.45f)
        )
    }

    private data class RawDet(val label: Int, val score: Float, val box: NormalizedBox)

    private fun runRtDetrOnSlice(
        bitmap: Bitmap,
        session: OrtSession,
        inputSize: Int,
        topNormOffset: Float,
        heightNormScale: Float
    ): List<DetectedTextRegion> {
        val raw = runRtDetrRaw(bitmap, session, inputSize).map { d ->
            if (topNormOffset == 0f && heightNormScale == 1f) d
            else d.copy(
                box = NormalizedBox(
                    d.box.left,
                    (topNormOffset + d.box.top * heightNormScale).coerceIn(0f, 1f),
                    d.box.right,
                    (topNormOffset + d.box.bottom * heightNormScale).coerceIn(0f, 1f)
                )
            )
        }
        val bubbles = nmsRaw(raw.filter { it.label == 0 }, 0.45f)
        val texts = nmsRaw(raw.filter { it.label != 0 }, 0.45f)
        return pairBubblesAndTexts(bubbles, texts)
    }

    private fun runRtDetrRaw(
        bitmap: Bitmap,
        session: OrtSession,
        inputSize: Int
    ): List<RawDet> {
        val preT0 = System.nanoTime()
        val plane = inputSize * inputSize
        if (rtDetrScratchSize != inputSize || rtDetrBmp == null || rtDetrBmp?.isRecycled == true) {
            runCatching { rtDetrBmp?.let { if (!it.isRecycled) it.recycle() } }
            rtDetrScratchSize = inputSize
            rtDetrBmp = Bitmap.createBitmap(inputSize, inputSize, Bitmap.Config.ARGB_8888)
            rtDetrPixels = IntArray(plane)
            rtDetrFloats = FloatArray(3 * plane)
        }
        val dstBmp = rtDetrBmp!!
        val canvas = android.graphics.Canvas(dstBmp)
        canvas.drawBitmap(
            bitmap,
            android.graphics.Rect(0, 0, bitmap.width, bitmap.height),
            android.graphics.Rect(0, 0, inputSize, inputSize),
            scalePaint
        )
        val pixels = rtDetrPixels!!
        dstBmp.getPixels(pixels, 0, inputSize, 0, 0, inputSize, inputSize)

        val floats = rtDetrFloats!!
        val plane2 = plane shl 1
        for (i in 0 until plane) {
            val px = pixels[i]
            floats[i] = ((px ushr 16) and 0xFF) * (1f / 255f)
            floats[plane + i] = ((px ushr 8) and 0xFF) * (1f / 255f)
            floats[plane2 + i] = (px and 0xFF) * (1f / 255f)
        }
        val imgBuf = OrtTranslationSupport.obtainReusableFloatBuffer(rtDetrBuf, 3 * plane).also {
            rtDetrBuf = it
            it.put(floats, 0, 3 * plane)
            it.rewind()
        }

        // Feeding [1000, 1000] yields 0..1000 normalized coords invariant to [W, H] vs [H, W] axis ordering
        val szBuf = OrtTranslationSupport.obtainReusableLongBuffer(rtDetrSzBuf, 2).also {
            rtDetrSzBuf = it
            it.put(1000L)
            it.put(1000L)
            it.rewind()
        }
        val env = OrtEnvironment.getEnvironment()
        val imgName = session.inputNames.firstOrNull { it.contains("image") } ?: "images"
        val szName = session.inputNames.firstOrNull { it.contains("size") } ?: "orig_target_sizes"
        runPreNs += (System.nanoTime() - preT0)

        return OnnxTensor.createTensor(env, imgBuf, longArrayOf(1L, 3L, inputSize.toLong(), inputSize.toLong())).use { tImg ->
            OnnxTensor.createTensor(env, szBuf, longArrayOf(1L, 2L)).use { tSz ->
                val infT0 = System.nanoTime()
                session.run(mapOf(imgName to tImg, szName to tSz)).use { res ->
                    runInferNs += (System.nanoTime() - infT0)
                    val postT0 = System.nanoTime()
                    val labelsArr = ((res.get("labels").orElse(res.get(0)).value) as? Array<*>)?.firstOrNull() as? LongArray
                        ?: run {
                            runPostNs += (System.nanoTime() - postT0)
                            return@use emptyList()
                        }
                    val boxesArr = ((res.get("boxes").orElse(res.get(1)).value) as? Array<*>)?.firstOrNull() as? Array<*>
                        ?: run {
                            runPostNs += (System.nanoTime() - postT0)
                            return@use emptyList()
                        }
                    val scoresArr = ((res.get("scores").orElse(res.get(2)).value) as? Array<*>)?.firstOrNull() as? FloatArray
                        ?: run {
                            runPostNs += (System.nanoTime() - postT0)
                            return@use emptyList()
                        }

                    val out = ArrayList<RawDet>()
                    for (i in scoresArr.indices) {
                        val score = scoresArr[i]
                        val lbl = labelsArr.getOrNull(i)?.toInt() ?: continue
                        val thresh = if (lbl == 0) 0.35f else 0.32f
                        if (score < thresh) continue
                        val coords = boxesArr.getOrNull(i) as? FloatArray ?: continue
                        if (coords.size < 4) continue
                        val normScale = if (max(coords[2], coords[3]) <= 1.5f) 1f else 1000f
                        val l = (coords[0] / normScale).coerceIn(0f, 1f)
                        val t = (coords[1] / normScale).coerceIn(0f, 1f)
                        val r = (coords[2] / normScale).coerceIn(0f, 1f)
                        val b = (coords[3] / normScale).coerceIn(0f, 1f)
                        if (r - l > 0.008f && b - t > 0.008f) {
                            out.add(RawDet(lbl, score, NormalizedBox(l, t, r, b)))
                        }
                    }
                    runPostNs += (System.nanoTime() - postT0)
                    out
                }
            }
        }
    }

    private fun pairBubblesAndTexts(
        bubbles: List<RawDet>,
        texts: List<RawDet>
    ): List<DetectedTextRegion> {
        val result = mutableListOf<DetectedTextRegion>()
        val usedTexts = BooleanArray(texts.size)

        // Group text detections inside their enclosing speech bubble
        for (bubble in bubbles) {
            val inner = mutableListOf<RawDet>()
            for (tIdx in texts.indices) {
                if (usedTexts[tIdx]) continue
                val txt = texts[tIdx]
                if (containmentRatio(txt.box, bubble.box) >= 0.45f) {
                    usedTexts[tIdx] = true
                    inner.add(txt)
                }
            }
            if (inner.isEmpty() && bubble.score < 0.48f) continue
            val textBoxes = inner.map { it.box }
            val tightH = if (textBoxes.isNotEmpty()) textBoxes.maxOf { it.height } else bubble.box.height
            val tightW = if (textBoxes.isNotEmpty()) textBoxes.maxOf { it.width } else bubble.box.width
            result.add(
                DetectedTextRegion(
                    index = result.size,
                    bubbleBox = bubble.box,
                    textBoxes = textBoxes.ifEmpty { listOf(shrinkBox(bubble.box, 0.14f)) },
                    isBubble = true,
                    isVerticalHint = tightH > tightW * 1.12f,
                    confidence = inner.maxOfOrNull { it.score } ?: bubble.score
                )
            )
        }

        // Remaining un-bubbled text blocks (narration boxes, SFX, standalone dialogue)
        for (tIdx in texts.indices) {
            if (usedTexts[tIdx]) continue
            val txt = texts[tIdx]
            result.add(
                DetectedTextRegion(
                    index = result.size,
                    bubbleBox = txt.box,
                    textBoxes = listOf(txt.box),
                    isBubble = txt.label == 1,
                    isVerticalHint = txt.box.height > txt.box.width * 1.15f,
                    confidence = txt.score
                )
            )
        }
        return result
    }

    private fun detectDbNetRegions(
        bitmap: Bitmap,
        session: OrtSession,
        profile: AndroidAiPerformanceProfile
    ): List<DetectedTextRegion> {
        val targetMax = when (profile) {
            AndroidAiPerformanceProfile.BATTERY_SAVER -> 640
            AndroidAiPerformanceProfile.BALANCED -> 960
            AndroidAiPerformanceProfile.PERFORMANCE -> 1152
        }
        val boxes = runDbNetBoxes(bitmap, session, targetMax, thresh = 0.30f)
        val merged = mergeCloseBoxes(boxes)
        return merged.mapIndexed { idx, box ->
            val tightMatches = boxes.filter { containmentRatio(it, box) > 0.5f }.ifEmpty { listOf(box) }
            DetectedTextRegion(
                index = idx,
                bubbleBox = box,
                textBoxes = tightMatches,
                isBubble = false,
                isVerticalHint = box.height > box.width * 1.15f,
                confidence = 0.85f
            )
        }
    }

    private fun runDbNetBoxes(
        bitmap: Bitmap,
        session: OrtSession,
        targetMaxSide: Int,
        thresh: Float
    ): List<NormalizedBox> {
        val origW = bitmap.width
        val origH = bitmap.height
        if (origW <= 0 || origH <= 0) return emptyList()
        val scale = min(1f, targetMaxSide.toFloat() / max(origW, origH).toFloat())
        val inW = (((origW * scale) / 32f).roundToInt() * 32).coerceIn(32, targetMaxSide)
        val inH = (((origH * scale) / 32f).roundToInt() * 32).coerceIn(32, targetMaxSide)

        val resized = Bitmap.createScaledBitmap(bitmap, inW, inH, true)
        val pixels = IntArray(inW * inH)
        resized.getPixels(pixels, 0, inW, 0, 0, inW, inH)
        if (resized !== bitmap) resized.recycle()

        val plane = inW * inH
        val buf = ByteBuffer.allocateDirect(3 * plane * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        val mean = floatArrayOf(0.485f, 0.456f, 0.406f)
        val std = floatArrayOf(0.229f, 0.224f, 0.225f)
        for (i in 0 until plane) {
            val px = pixels[i]
            val r = ((px ushr 16) and 0xFF) / 255f
            val g = ((px ushr 8) and 0xFF) / 255f
            val b = (px and 0xFF) / 255f
            buf.put(i, (r - mean[0]) / std[0])
            buf.put(plane + i, (g - mean[1]) / std[1])
            buf.put(2 * plane + i, (b - mean[2]) / std[2])
        }
        buf.rewind()

        val env = OrtEnvironment.getEnvironment()
        val inName = session.inputNames.first()
        return OnnxTensor.createTensor(env, buf, longArrayOf(1L, 3L, inH.toLong(), inW.toLong())).use { tIn ->
            session.run(mapOf(inName to tIn)).use { res ->
                val raw = res[0].value
                val map2d: Array<FloatArray>? = when (raw) {
                    is Array<*> -> {
                        val b0 = raw.firstOrNull() as? Array<*>
                        val c0 = b0?.firstOrNull() as? Array<*>
                        @Suppress("UNCHECKED_CAST")
                        c0 as? Array<FloatArray>
                    }
                    else -> null
                }
                if (map2d == null) return@use emptyList()
                extractConnectedComponents(map2d, inW, inH, thresh)
            }
        }
    }

    companion object {
        internal fun sortRegionsInReadingOrder(
            regions: List<DetectedTextRegion>,
            dir: AndroidReadingDirection
        ): List<DetectedTextRegion> {
            if (regions.size <= 1) return regions.mapIndexed { idx, r -> r.copy(index = idx) }
            val rtl = dir == AndroidReadingDirection.RTL
            val bandTolerance = 0.08f
            val sorted = regions.sortedWith { a, b ->
                val ayBand = (a.bubbleBox.top / bandTolerance).toInt()
                val byBand = (b.bubbleBox.top / bandTolerance).toInt()
                val overlapY = min(a.bubbleBox.bottom, b.bubbleBox.bottom) - max(a.bubbleBox.top, b.bubbleBox.top)
                val minH = min(a.bubbleBox.height, b.bubbleBox.height).coerceAtLeast(0.01f)
                if (overlapY > minH * 0.35f || ayBand == byBand) {
                    if (rtl) b.bubbleBox.centerX.compareTo(a.bubbleBox.centerX)
                    else a.bubbleBox.centerX.compareTo(b.bubbleBox.centerX)
                } else {
                    a.bubbleBox.top.compareTo(b.bubbleBox.top)
                }
            }
            return sorted.mapIndexed { idx, r -> r.copy(index = idx) }
        }

        internal fun splitLinesByProjection(crop: Bitmap, isVertical: Boolean): List<NormalizedBox> {
            val w = crop.width
            val h = crop.height
            if (w <= 4 || h <= 4) return listOf(NormalizedBox(0f, 0f, 1f, 1f))
            val pixels = IntArray(w * h)
            crop.getPixels(pixels, 0, w, 0, 0, w, h)

            val span = if (isVertical) w else h
            val orth = if (isVertical) h else w
            val counts = IntArray(span)
            for (y in 0 until h) {
                for (x in 0 until w) {
                    val px = pixels[y * w + x]
                    val luma = (((px ushr 16) and 0xFF) * 77 + ((px ushr 8) and 0xFF) * 150 + (px and 0xFF) * 29) ushr 8
                    if (luma < 140) {
                        counts[if (isVertical) x else y]++
                    }
                }
            }
            val minInk = max(1, (orth * 0.015f).toInt())
            val segments = mutableListOf<IntRange>()
            var start = -1
            for (i in 0 until span) {
                if (counts[i] >= minInk) {
                    if (start < 0) start = i
                } else if (start >= 0) {
                    if (i - start >= max(4, (span * 0.05f).toInt())) {
                        segments.add(start until i)
                    }
                    start = -1
                }
            }
            if (start >= 0 && span - start >= max(4, (span * 0.05f).toInt())) {
                segments.add(start until span)
            }
            if (segments.size <= 1) return listOf(NormalizedBox(0f, 0f, 1f, 1f))

            val ordered = if (isVertical) segments.reversed() else segments
            return ordered.map { rng ->
                val a = (rng.first.toFloat() / span - 0.02f).coerceIn(0f, 1f)
                val b = ((rng.last + 1).toFloat() / span + 0.02f).coerceIn(0f, 1f)
                if (isVertical) NormalizedBox(a, 0f, b, 1f) else NormalizedBox(0f, a, 1f, b)
            }
        }

        private fun sortLines(boxes: List<NormalizedBox>, isVertical: Boolean): List<NormalizedBox> =
            if (isVertical) boxes.sortedByDescending { it.centerX }
            else boxes.sortedBy { it.centerY }

        private fun extractConnectedComponents(
            probMap: Array<FloatArray>,
            w: Int,
            h: Int,
            thresh: Float
        ): List<NormalizedBox> {
            val step = if (w * h > 400_000) 2 else 1
            val gw = (w + step - 1) / step
            val gh = (h + step - 1) / step
            val visited = BooleanArray(gw * gh)
            val boxes = mutableListOf<NormalizedBox>()
            val queue = IntArray(gw * gh)

            fun isHot(gx: Int, gy: Int): Boolean {
                val py = min(h - 1, gy * step)
                val px = min(w - 1, gx * step)
                return (probMap.getOrNull(py)?.getOrNull(px) ?: 0f) >= thresh
            }

            for (gy in 0 until gh) {
                for (gx in 0 until gw) {
                    val idx = gy * gw + gx
                    if (visited[idx] || !isHot(gx, gy)) continue
                    var head = 0; var tail = 0
                    queue[tail++] = idx
                    visited[idx] = true
                    var minX = gx; var maxX = gx; var minY = gy; var maxY = gy
                    while (head < tail) {
                        val cur = queue[head++]
                        val cx = cur % gw
                        val cy = cur / gw
                        if (cx < minX) minX = cx
                        if (cx > maxX) maxX = cx
                        if (cy < minY) minY = cy
                        if (cy > maxY) maxY = cy
                        for (dy in -1..1) {
                            for (dx in -1..1) {
                                val nx = cx + dx; val ny = cy + dy
                                if (nx in 0 until gw && ny in 0 until gh) {
                                    val nIdx = ny * gw + nx
                                    if (!visited[nIdx] && isHot(nx, ny)) {
                                        visited[nIdx] = true
                                        queue[tail++] = nIdx
                                    }
                                }
                            }
                        }
                    }
                    val pad = 0.008f
                    val l = ((minX * step).toFloat() / w - pad).coerceIn(0f, 1f)
                    val t = ((minY * step).toFloat() / h - pad).coerceIn(0f, 1f)
                    val r = (((maxX + 1) * step).toFloat() / w + pad).coerceIn(0f, 1f)
                    val b = (((maxY + 1) * step).toFloat() / h + pad).coerceIn(0f, 1f)
                    if (r - l > 0.012f && b - t > 0.012f) {
                        boxes.add(NormalizedBox(l, t, r, b))
                    }
                }
            }
            return boxes
        }

        private fun mergeCloseBoxes(boxes: List<NormalizedBox>): List<NormalizedBox> {
            if (boxes.size <= 1) return boxes
            val remaining = boxes.toMutableList()
            val merged = mutableListOf<NormalizedBox>()
            while (remaining.isNotEmpty()) {
                var cur = remaining.removeAt(0)
                var changed = true
                while (changed) {
                    changed = false
                    val it = remaining.iterator()
                    while (it.hasNext()) {
                        val other = it.next()
                        val gapX = max(0f, max(cur.left, other.left) - min(cur.right, other.right))
                        val gapY = max(0f, max(cur.top, other.top) - min(cur.bottom, other.bottom))
                        if (gapX < 0.025f && gapY < 0.03f) {
                            cur = NormalizedBox(
                                min(cur.left, other.left),
                                min(cur.top, other.top),
                                max(cur.right, other.right),
                                max(cur.bottom, other.bottom)
                            )
                            it.remove()
                            changed = true
                        }
                    }
                }
                merged.add(cur)
            }
            return merged
        }

        private fun nmsRaw(boxes: List<RawDet>, iouThresh: Float): List<RawDet> {
            val sorted = boxes.sortedByDescending { it.score }
            val kept = mutableListOf<RawDet>()
            for (cand in sorted) {
                val overlaps = kept.any { computeIou(cand.box, it.box) > iouThresh }
                if (!overlaps) kept.add(cand)
            }
            return kept
        }

        private fun computeIou(a: NormalizedBox, b: NormalizedBox): Float {
            val ix1 = max(a.left, b.left); val iy1 = max(a.top, b.top)
            val ix2 = min(a.right, b.right); val iy2 = min(a.bottom, b.bottom)
            if (ix2 <= ix1 || iy2 <= iy1) return 0f
            val inter = (ix2 - ix1) * (iy2 - iy1)
            val union = a.area + b.area - inter
            return if (union <= 0f) 0f else inter / union
        }

        private fun containmentRatio(inner: NormalizedBox, outer: NormalizedBox): Float {
            val ix1 = max(inner.left, outer.left); val iy1 = max(inner.top, outer.top)
            val ix2 = min(inner.right, outer.right); val iy2 = min(inner.bottom, outer.bottom)
            if (ix2 <= ix1 || iy2 <= iy1) return 0f
            return ((ix2 - ix1) * (iy2 - iy1)) / inner.area.coerceAtLeast(1e-6f)
        }

        private fun shrinkBox(b: NormalizedBox, frac: Float): NormalizedBox {
            val dx = b.width * frac
            val dy = b.height * frac
            return NormalizedBox(
                (b.left + dx).coerceIn(0f, 1f),
                (b.top + dy).coerceIn(0f, 1f),
                (b.right - dx).coerceIn(0f, 1f),
                (b.bottom - dy).coerceIn(0f, 1f)
            )
        }
    }
}
