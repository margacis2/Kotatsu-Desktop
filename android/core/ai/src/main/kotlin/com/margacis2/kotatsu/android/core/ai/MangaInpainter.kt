package com.margacis2.kotatsu.android.core.ai

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.graphics.Bitmap
import com.margacis2.kotatsu.companion.core.translation.SharedTranslationCatalog
import com.margacis2.kotatsu.companion.core.translation.SharedTranslationModelSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Surgical manga text remover using LaMa Fourier ONNX models (`Liiesl/lama-manga-onnx-quant`).
 * Packs exact single-input tensor `input [1, 4, 512, 512]` (masked RGB 0..1 + mask 0/1) on
 * context-padded 512px patch clusters around detected text regions, preserving bubble strokes
 * and full-resolution artwork everywhere else. Never replaces pages with blank white rectangles
 * if the ONNX model is missing or inference fails.
 */
class MangaInpainter(
    private val modelManager: TranslationModelManager
) : InpainterEngine {

    private val mutex = Mutex()
    private var activeKey: String = ""
    private var activeSession: OrtSession? = null
    private var activeEp: String = "CPUExecutionProvider"

    @Volatile
    internal var lastStageProfile: OrtStageProfileSnapshot = OrtStageProfileSnapshot()
        private set

    private var inpInitNs: Long = 0L
    private var inpPreNs: Long = 0L
    private var inpInferNs: Long = 0L
    private var inpPostNs: Long = 0L
    private var inpScratchModelSize: Int = 0
    private var inpPatchFloats: FloatArray? = null
    private var inpPatchBuf: java.nio.FloatBuffer? = null
    private var inpGenPixels: IntArray? = null

    init {
        modelManager.registerUnloadHook { id ->
            if (activeKey.startsWith("$id|")) closeSessions()
        }
    }

    override suspend fun inpaintRegions(
        originalBitmap: Bitmap,
        regions: List<DetectedTextRegion>,
        modelId: String,
        threads: Int
    ): Result<InpaintOutcome> = withContext(Dispatchers.IO) {
        if (regions.isEmpty()) {
            return@withContext Result.success(
                InpaintOutcome(bitmap = null, inpaintingApplied = false, modelIdUsed = "none", fallbackNote = null)
            )
        }
        if (modelId.isBlank()) {
            return@withContext Result.success(
                InpaintOutcome(
                    bitmap = null,
                    inpaintingApplied = false,
                    modelIdUsed = "deactivated",
                    fallbackNote = "Inpainting model is deactivated. Activate LaMa Manga in AI Studio to erase original text."
                )
            )
        }

        val resolvedId = if (modelManager.isModelReady(modelId)) modelId else {
            listOf("lama_manga_int8", "lama_manga_fp16").firstOrNull { modelManager.isModelReady(it) }
        }
        if (resolvedId == null) {
            return@withContext Result.success(
                InpaintOutcome(
                    bitmap = null,
                    inpaintingApplied = false,
                    modelIdUsed = modelId,
                    fallbackNote = "Inpainting model not installed — download LaMa Manga INT8 (59.8 MB) to erase original text cleanly. View OCR & translations in the Translation sheet."
                )
            )
        }

        val spec = modelManager.validateInstalledModelFiles(resolvedId).getOrElse { err ->
            return@withContext Result.success(
                InpaintOutcome(
                    bitmap = null,
                    inpaintingApplied = false,
                    modelIdUsed = resolvedId,
                    fallbackNote = "Inpainting unavailable (${err.message}). Original image preserved."
                )
            )
        }
        val onnxFile = modelManager.componentFile(spec, "inpainter") ?: return@withContext Result.success(
            InpaintOutcome(null, false, resolvedId, "Missing inpainter ONNX component.")
        )

        val w = originalBitmap.width
        val h = originalBitmap.height
        val preT0 = System.nanoTime()
        val pagePixels = IntArray(w * h)
        originalBitmap.getPixels(pagePixels, 0, w, 0, 0, w, h)

        val mask = buildRefinedTextMask(pagePixels, w, h, regions)
        val patchWindows = buildClusteredPatchWindows(w, h, regions)
        if (patchWindows.isEmpty()) {
            return@withContext Result.success(InpaintOutcome(null, false, resolvedId, null))
        }

        return@withContext try {
            val outPixels = pagePixels.copyOf()
            inpInitNs = 0L
            inpPreNs = System.nanoTime() - preT0
            inpInferNs = 0L
            inpPostNs = 0L
            mutex.withLock {
                val initT0 = System.nanoTime()
                val hadCached = activeSession != null && activeKey == "${spec.id}|${threads.coerceIn(1, 4)}"
                val sess = getOrCreateSession(spec, onnxFile, threads)
                if (!hadCached) inpInitNs = System.nanoTime() - initT0
                for (win in patchWindows) {
                    currentCoroutineContext().ensureActive()
                    inpaintWindowInto(sess, pagePixels, mask, outPixels, w, h, win, spec.inputSize)
                }
            }
            val postT0 = System.nanoTime()
            val resultBmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            resultBmp.setPixels(outPixels, 0, w, 0, 0, w, h)
            inpPostNs += (System.nanoTime() - postT0)
            lastStageProfile = OrtStageProfileSnapshot(
                modelId = spec.id,
                modelVersion = spec.expectedSizeBytes.toString(),
                executionProvider = activeEp,
                inputDimensions = "${w}x${h}->${spec.inputSize}",
                initMs = inpInitNs / 1_000_000.0,
                preprocessMs = inpPreNs / 1_000_000.0,
                inferMs = inpInferNs / 1_000_000.0,
                postprocessMs = inpPostNs / 1_000_000.0,
                count = patchWindows.size
            )
            Result.success(
                InpaintOutcome(
                    bitmap = resultBmp,
                    inpaintingApplied = true,
                    modelIdUsed = spec.id,
                    fallbackNote = null
                )
            )
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            Result.success(
                InpaintOutcome(
                    bitmap = null,
                    inpaintingApplied = false,
                    modelIdUsed = spec.id,
                    fallbackNote = "Inpainting failed (${t.message?.take(64) ?: "ONNX error"}). Original artwork preserved."
                )
            )
        }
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
        inpScratchModelSize = 0
        inpPatchFloats = null
        inpPatchBuf = null
        inpGenPixels = null
    }

    private fun getOrCreateSession(
        spec: SharedTranslationModelSpec,
        file: File,
        threads: Int
    ): OrtSession {
        val eff = threads.coerceIn(1, 4)
        val useArena = file.length() <= 40L * 1024L * 1024L && !spec.id.contains("fp16", ignoreCase = true)
        val key = "${spec.id}|$eff|$useArena"
        val cur = activeSession
        if (cur != null && activeKey == key) return cur
        closeSessionsLocked()
        val env = OrtEnvironment.getEnvironment()
        val allowXnn = !spec.id.contains("fp16", ignoreCase = true) && OrtTranslationSupport.shouldAllowXnnpack(spec.id)
        val (s, ep) = OrtTranslationSupport.createSessionWithProvider(
            env = env,
            modelPath = file.absolutePath,
            modelId = spec.id,
            threads = eff,
            allowXnnpack = allowXnn,
            useArena = useArena
        )
        activeSession = s
        activeKey = key
        activeEp = ep
        return s
    }

    private fun inpaintWindowInto(
        session: OrtSession,
        srcPixels: IntArray,
        mask: ByteArray,
        outPixels: IntArray,
        pageW: Int,
        pageH: Int,
        win: PatchWindow,
        modelSize: Int
    ) {
        val preT0 = System.nanoTime()
        val cw = win.width.coerceAtLeast(8)
        val ch = win.height.coerceAtLeast(8)
        val patchBmp = Bitmap.createBitmap(cw, ch, Bitmap.Config.ARGB_8888)
        val patchSrc = IntArray(cw * ch)
        for (y in 0 until ch) {
            System.arraycopy(srcPixels, (win.top + y) * pageW + win.left, patchSrc, y * cw, cw)
        }
        patchBmp.setPixels(patchSrc, 0, cw, 0, 0, cw, ch)
        val scaledPatch = Bitmap.createScaledBitmap(patchBmp, modelSize, modelSize, true)
        patchBmp.recycle()

        val scaledPixels = IntArray(modelSize * modelSize)
        scaledPatch.getPixels(scaledPixels, 0, modelSize, 0, 0, modelSize, modelSize)
        scaledPatch.recycle()

        val plane = modelSize * modelSize
        if (inpScratchModelSize != modelSize || inpPatchFloats == null || inpGenPixels == null) {
            inpScratchModelSize = modelSize
            inpPatchFloats = FloatArray(4 * plane)
            inpGenPixels = IntArray(plane)
        }
        val floats = inpPatchFloats!!
        val plane2 = plane shl 1
        val plane3 = plane * 3
        val scale = 1f / 255f
        for (my in 0 until modelSize) {
            val py = (win.top + (my * ch / modelSize)).coerceIn(0, pageH - 1)
            val maskRow = py * pageW
            val outRow = my * modelSize
            for (mx in 0 until modelSize) {
                val px = (win.left + (mx * cw / modelSize)).coerceIn(0, pageW - 1)
                val m = if (mask[maskRow + px] != 0.toByte()) 1.0f else 0.0f
                val keep = 1.0f - m
                val pos = outRow + mx
                val rgb = scaledPixels[pos]
                val factor = keep * scale
                floats[pos] = ((rgb ushr 16) and 0xFF) * factor
                floats[plane + pos] = ((rgb ushr 8) and 0xFF) * factor
                floats[plane2 + pos] = (rgb and 0xFF) * factor
                floats[plane3 + pos] = m
            }
        }
        val buf = OrtTranslationSupport.obtainReusableFloatBuffer(inpPatchBuf, 4 * plane).also {
            inpPatchBuf = it
            it.put(floats, 0, 4 * plane)
            it.rewind()
        }
        inpPreNs += (System.nanoTime() - preT0)

        val env = OrtEnvironment.getEnvironment()
        val inName = session.inputNames.firstOrNull { it.contains("in", ignoreCase = true) } ?: session.inputNames.first()
        var outPlanes: FloatArray
        OnnxTensor.createTensor(env, buf, longArrayOf(1L, 4L, modelSize.toLong(), modelSize.toLong())).use { tIn ->
            val infT0 = System.nanoTime()
            session.run(mapOf(inName to tIn)).use { res ->
                inpInferNs += (System.nanoTime() - infT0)
                val outT = res[0] as OnnxTensor
                val fb = outT.floatBuffer
                outPlanes = FloatArray(fb.remaining()).also { fb.get(it) }
            }
        }
        val postT0 = System.nanoTime()

        // Handle model output in either [0, 1] or [0, 255] safely
        var maxSample = 0f
        val stepSample = max(1, outPlanes.size / 512)
        var sIdx = 0
        while (sIdx < outPlanes.size) {
            if (outPlanes[sIdx] > maxSample) maxSample = outPlanes[sIdx]
            sIdx += stepSample
        }
        val scaleOut = if (maxSample > 2.5f) 1f else 255f

        val genPatch = inpGenPixels!!
        for (i in 0 until plane) {
            val r = (outPlanes[i] * scaleOut).roundToInt().coerceIn(0, 255)
            val g = (outPlanes[plane + i] * scaleOut).roundToInt().coerceIn(0, 255)
            val b = (outPlanes[2 * plane + i] * scaleOut).roundToInt().coerceIn(0, 255)
            genPatch[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }

        val genBmp = Bitmap.createBitmap(modelSize, modelSize, Bitmap.Config.ARGB_8888)
        genBmp.setPixels(genPatch, 0, modelSize, 0, 0, modelSize, modelSize)
        val rescaledOut = Bitmap.createScaledBitmap(genBmp, cw, ch, true)
        genBmp.recycle()
        val restored = IntArray(cw * ch)
        rescaledOut.getPixels(restored, 0, cw, 0, 0, cw, ch)
        rescaledOut.recycle()

        // Blend ONLY masked + narrow 2px feathered pixels so untouched art & bubble borders stay bit-exact
        for (y in 0 until ch) {
            val py = win.top + y
            for (x in 0 until cw) {
                val px = win.left + x
                val alpha = maskAlphaAt(mask, pageW, pageH, px, py)
                if (alpha <= 0f) continue
                val origPx = outPixels[py * pageW + px]
                val newPx = restored[y * cw + x]
                outPixels[py * pageW + px] = if (alpha >= 0.99f) newPx else blendArgb(origPx, newPx, alpha)
            }
        }
        inpPostNs += (System.nanoTime() - postT0)
    }

    companion object {
        internal fun buildRefinedTextMask(
            pixels: IntArray,
            pageW: Int,
            pageH: Int,
            regions: List<DetectedTextRegion>
        ): ByteArray {
            val mask = ByteArray(pageW * pageH)
            val dilatePx = (max(pageW, pageH) / 360).coerceIn(2, 6)

            for (region in regions) {
                // Keep bubble border ring untouched when speech bubble boundary is known
                val protectL = if (region.isBubble) (region.bubbleBox.left * pageW).roundToInt() + 4 else 0
                val protectT = if (region.isBubble) (region.bubbleBox.top * pageH).roundToInt() + 4 else 0
                val protectR = if (region.isBubble) (region.bubbleBox.right * pageW).roundToInt() - 4 else pageW
                val protectB = if (region.isBubble) (region.bubbleBox.bottom * pageH).roundToInt() - 4 else pageH

                for (tb in region.textBoxes) {
                    var x1 = (tb.left * pageW).roundToInt() - dilatePx
                    var y1 = (tb.top * pageH).roundToInt() - dilatePx
                    var x2 = (tb.right * pageW).roundToInt() + dilatePx
                    var y2 = (tb.bottom * pageH).roundToInt() + dilatePx

                    if (region.isBubble && protectR - protectL > 16 && protectB - protectT > 16) {
                        x1 = max(x1, protectL)
                        y1 = max(y1, protectT)
                        x2 = min(x2, protectR)
                        y2 = min(y2, protectB)
                    } else {
                        x1 = max(0, x1); y1 = max(0, y1)
                        x2 = min(pageW, x2); y2 = min(pageH, y2)
                    }

                    for (y in y1 until y2) {
                        val row = y * pageW
                        for (x in x1 until x2) {
                            mask[row + x] = 1
                        }
                    }
                }
            }
            return mask
        }

        internal data class PatchWindow(
            val left: Int,
            val top: Int,
            val right: Int,
            val bottom: Int
        ) {
            val width: Int get() = right - left
            val height: Int get() = bottom - top
            fun intersects(other: PatchWindow): Boolean =
                left < other.right && other.left < right && top < other.bottom && other.top < bottom
        }

        internal fun buildClusteredPatchWindows(
            pageW: Int,
            pageH: Int,
            regions: List<DetectedTextRegion>
        ): List<PatchWindow> {
            val basePad = (max(pageW, pageH) * 0.045f).roundToInt().coerceIn(36, 96)
            val rects = regions.map { r ->
                val b = r.tightTextBox
                val minSide = 280
                val x1 = ((b.left * pageW).roundToInt() - basePad).coerceIn(0, max(0, pageW - 1))
                val y1 = ((b.top * pageH).roundToInt() - basePad).coerceIn(0, max(0, pageH - 1))
                val x2 = ((b.right * pageW).roundToInt() + basePad).coerceIn(x1 + 1, pageW)
                val y2 = ((b.bottom * pageH).roundToInt() + basePad).coerceIn(y1 + 1, pageH)
                val cx = (x1 + x2) / 2
                val cy = (y1 + y2) / 2
                val w = max(x2 - x1, min(pageW, minSide))
                val h = max(y2 - y1, min(pageH, minSide))
                val sq = max(w, h).coerceAtMost(min(max(pageW, pageH), 768))
                val l = (cx - sq / 2).coerceIn(0, max(0, pageW - sq))
                val t = (cy - sq / 2).coerceIn(0, max(0, pageH - sq))
                PatchWindow(l, t, min(pageW, l + sq), min(pageH, t + sq))
            }.toMutableList()

            // Merge intersecting or close windows cleanly up to 840x840 to minimize redundant LaMa passes
            val maxUnionSide = max(768, min(pageW, 860))
            val proxPad = 96
            val merged = mutableListOf<PatchWindow>()
            while (rects.isNotEmpty()) {
                var cur = rects.removeAt(0)
                var changed = true
                while (changed) {
                    changed = false
                    val it = rects.iterator()
                    while (it.hasNext()) {
                        val other = it.next()
                        val nearOrOverlapping =
                            cur.left - proxPad < other.right &&
                                other.left - proxPad < cur.right &&
                                cur.top - proxPad < other.bottom &&
                                other.top - proxPad < cur.bottom
                        if (nearOrOverlapping) {
                            val union = PatchWindow(
                                min(cur.left, other.left),
                                min(cur.top, other.top),
                                max(cur.right, other.right),
                                max(cur.bottom, other.bottom)
                            )
                            if (union.width <= maxUnionSide && union.height <= maxUnionSide) {
                                cur = union
                                it.remove()
                                changed = true
                            }
                        }
                    }
                }
                merged.add(cur)
            }
            return merged
        }

        private fun maskAlphaAt(mask: ByteArray, w: Int, h: Int, x: Int, y: Int): Float {
            if (mask[y * w + x] != 0.toByte()) return 1f
            var neighbors = 0
            for (dy in -1..1) {
                val ny = y + dy
                if (ny !in 0 until h) continue
                for (dx in -1..1) {
                    val nx = x + dx
                    if (nx in 0 until w && mask[ny * w + nx] != 0.toByte()) neighbors++
                }
            }
            return if (neighbors > 0) (neighbors / 9f).coerceIn(0f, 0.75f) else 0f
        }

        private fun blendArgb(a: Int, b: Int, t: Float): Int {
            val inv = 1f - t
            val r = (((a ushr 16) and 0xFF) * inv + ((b ushr 16) and 0xFF) * t).roundToInt().coerceIn(0, 255)
            val g = (((a ushr 8) and 0xFF) * inv + ((b ushr 8) and 0xFF) * t).roundToInt().coerceIn(0, 255)
            val bl = ((a and 0xFF) * inv + (b and 0xFF) * t).roundToInt().coerceIn(0, 255)
            return (0xFF shl 24) or (r shl 16) or (g shl 8) or bl
        }
    }
}
