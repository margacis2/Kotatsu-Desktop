package com.margacis2.kotatsu.ai.translation

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import com.margacis2.kotatsu.companion.core.translation.SharedTranslationAdapterType
import com.margacis2.kotatsu.companion.core.translation.SharedTranslationModelSpec
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.geom.AffineTransform
import java.awt.image.BufferedImage
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.LongBuffer
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pure-JVM ONNX inference engine loaded inside `OnnxRuntimeLoader.IsolatedOrtClassLoader`.
 * Supports:
 * - RT-DETRv2 comic speech bubble & text detector (`detector-v4-s_int8.onnx` / `detector_int8.onnx`)
 * - PP-OCRv3 DBNet dense text probability detector (`det.onnx`)
 * - Manga-OCR Base INT8 + KV-cache (Japanese vertical & horizontal)
 * - PaddleOCR PP-OCRv5 CTC recognition (Korean / Chinese / Japanese / English)
 * - Helsinki-NLP / Xenova OPUS-MT Marian INT8 seq2seq translators (JA/KO/ZH -> EN)
 * - LaMa Fourier manga text-removal inpainter (`input [1,4,512,512]`)
 */
class OnnxTranslationEngineImpl : DesktopTranslationEngine {

    private var detKey = ""
    private var detSession: OrtSession? = null

    private var mangaOcrKey = ""
    private var mangaEncSession: OrtSession? = null
    private var mangaKvSession: OrtSession? = null
    private var mangaDecSession: OrtSession? = null
    private var mangaVocab: List<String> = emptyList()

    private var paddleKey = ""
    private var paddleSession: OrtSession? = null
    private var paddleDict: List<String> = emptyList()

    private var mtKey = ""
    private var mtEncSession: OrtSession? = null
    private var mtDecSession: OrtSession? = null

    private var inpaintKey = ""
    private var inpaintSession: OrtSession? = null

    private var detEp = "CPUExecutionProvider"
    private var ocrEp = "CPUExecutionProvider"
    private var mtEp = "CPUExecutionProvider"
    private var inpEp = "CPUExecutionProvider"

    @Volatile private var profInitNs = 0L
    @Volatile private var profDetPreNs = 0L
    @Volatile private var profDetInferNs = 0L
    @Volatile private var profDetPostNs = 0L
    @Volatile private var profOcrPreNs = 0L
    @Volatile private var profOcrInferNs = 0L
    @Volatile private var profOcrPostNs = 0L
    @Volatile private var profOcrTokens = 0
    @Volatile private var profTrPreNs = 0L
    @Volatile private var profTrInferNs = 0L
    @Volatile private var profTrPostNs = 0L
    @Volatile private var profInpPreNs = 0L
    @Volatile private var profInpInferNs = 0L
    @Volatile private var profInpPostNs = 0L

    override fun resetStageTimings() {
        profInitNs = 0L
        profDetPreNs = 0L
        profDetInferNs = 0L
        profDetPostNs = 0L
        profOcrPreNs = 0L
        profOcrInferNs = 0L
        profOcrPostNs = 0L
        profOcrTokens = 0
        profTrPreNs = 0L
        profTrInferNs = 0L
        profTrPostNs = 0L
        profInpPreNs = 0L
        profInpInferNs = 0L
        profInpPostNs = 0L
    }

    override fun stageTimings(): DesktopEngineStageTimings {
        val epLabel = listOf(detEp, ocrEp, mtEp, inpEp)
            .filter { it.isNotBlank() }
            .distinct()
            .joinToString("+")
            .ifBlank { "CPUExecutionProvider" }
        return DesktopEngineStageTimings(
            executionProvider = epLabel,
            initMs = profInitNs / 1_000_000.0,
            detectPreMs = profDetPreNs / 1_000_000.0,
            detectInferMs = profDetInferNs / 1_000_000.0,
            detectPostMs = profDetPostNs / 1_000_000.0,
            ocrPreMs = profOcrPreNs / 1_000_000.0,
            ocrInferMs = profOcrInferNs / 1_000_000.0,
            ocrPostMs = profOcrPostNs / 1_000_000.0,
            ocrTokens = profOcrTokens,
            trPreMs = profTrPreNs / 1_000_000.0,
            trInferMs = profTrInferNs / 1_000_000.0,
            trPostMs = profTrPostNs / 1_000_000.0,
            inpaintPreMs = profInpPreNs / 1_000_000.0,
            inpaintInferMs = profInpInferNs / 1_000_000.0,
            inpaintPostMs = profInpPostNs / 1_000_000.0
        )
    }

    override fun detectRegions(
        image: BufferedImage,
        spec: SharedTranslationModelSpec,
        modelFile: File,
        direction: DesktopReadingDirection,
        threads: Int
    ): List<DesktopDetectedRegion> {
        val sess = ensureDetSession(spec, modelFile, threads)
        val raw = when (spec.adapterType) {
            SharedTranslationAdapterType.RTDETR_COMIC_BUBBLE -> detectRtDetr(image, sess, spec.inputSize)
            SharedTranslationAdapterType.PPOCR_DB_DETECTOR -> detectDbNet(image, sess, min(960, spec.inputSize))
            else -> throw IllegalArgumentException("Unsupported detector adapter: ${spec.adapterType}")
        }
        return sortReadingOrder(raw, direction)
    }

    override fun recognizeRegion(
        crop: BufferedImage,
        isVerticalHint: Boolean,
        spec: SharedTranslationModelSpec,
        componentFiles: Map<String, File>,
        threads: Int
    ): Pair<String, Float> = when (spec.adapterType) {
        SharedTranslationAdapterType.MANGA_OCR_VIT_KV -> runMangaOcr(crop, spec, componentFiles, threads)
        SharedTranslationAdapterType.PPOCR_CTC_REC -> runPaddleOcr(crop, isVerticalHint, spec, componentFiles, threads)
        else -> throw IllegalArgumentException("Unsupported OCR adapter: ${spec.adapterType}")
    }

    override fun translateTextsOffline(
        texts: List<String>,
        spec: SharedTranslationModelSpec,
        componentFiles: Map<String, File>,
        tokenizer: DesktopSentencePieceTokenizer,
        threads: Int
    ): List<String> {
        ensureMtSessions(spec, componentFiles, threads)
        val enc = mtEncSession!!
        val dec = mtDecSession!!
        return texts.map { raw ->
            val clean = raw.trim()
            if (clean.isEmpty()) "" else runSingleMarian(enc, dec, tokenizer, spec, clean)
        }
    }

    override fun inpaintRegions(
        image: BufferedImage,
        regions: List<DesktopDetectedRegion>,
        spec: SharedTranslationModelSpec,
        modelFile: File,
        threads: Int
    ): DesktopInpaintOutcome {
        if (regions.isEmpty()) {
            return DesktopInpaintOutcome(image = null, applied = false, modelIdUsed = "none", fallbackNote = null)
        }
        var sess = ensureInpaintSession(spec, modelFile, threads)
        val w = image.width
        val h = image.height
        val src = IntArray(w * h)
        image.getRGB(0, 0, w, h, src, 0, w)
        val out = src.copyOf()
        val mask = buildTextMask(w, h, regions)
        val windows = buildPatchWindows(w, h, regions)
        val modelSize = spec.inputSize.coerceAtLeast(256)
        val env = OrtEnvironment.getEnvironment()
        val inName = sess.inputNames.firstOrNull { it.contains("in", ignoreCase = true) } ?: sess.inputNames.first()
        val plane = modelSize * modelSize
        val buf = reusableInpaintBuf?.takeIf { it.capacity() >= 4 * plane }
            ?: ByteBuffer.allocateDirect(4 * plane * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().also { reusableInpaintBuf = it }
        if (reusableInpaintScale.size < plane) reusableInpaintScale = IntArray(plane)
        val scaledPx = reusableInpaintScale

        for (win in windows) {
            val preT0 = System.nanoTime()
            val cw = win.width.coerceAtLeast(8)
            val ch = win.height.coerceAtLeast(8)
            val patchImg = BufferedImage(cw, ch, BufferedImage.TYPE_INT_ARGB)
            val patchLen = cw * ch
            if (reusableInpaintPx.size < patchLen) reusableInpaintPx = IntArray(patchLen)
            val patchArr = reusableInpaintPx
            for (y in 0 until ch) {
                System.arraycopy(src, (win.top + y) * w + win.left, patchArr, y * cw, cw)
            }
            patchImg.setRGB(0, 0, cw, ch, patchArr, 0, cw)
            val scaled = scaleImage(patchImg, modelSize, modelSize)
            scaled.getRGB(0, 0, modelSize, modelSize, scaledPx, 0, modelSize)

            buf.clear()
            for (my in 0 until modelSize) {
                val py = (win.top + (my * ch / modelSize)).coerceIn(0, h - 1)
                for (mx in 0 until modelSize) {
                    val px = (win.left + (mx * cw / modelSize)).coerceIn(0, w - 1)
                    val m = if (mask[py * w + px] != 0.toByte()) 1f else 0f
                    val keep = 1f - m
                    val pos = my * modelSize + mx
                    val rgb = scaledPx[pos]
                    buf.put(pos, ((rgb ushr 16) and 0xFF) / 255f * keep)
                    buf.put(plane + pos, ((rgb ushr 8) and 0xFF) / 255f * keep)
                    buf.put(2 * plane + pos, (rgb and 0xFF) / 255f * keep)
                    buf.put(3 * plane + pos, m)
                }
            }
            buf.limit(4 * plane)
            buf.position(0)
            profInpPreNs += (System.nanoTime() - preT0)

            val outPlanes: FloatArray = OnnxTensor.createTensor(
                env,
                buf,
                longArrayOf(1L, 4L, modelSize.toLong(), modelSize.toLong())
            ).use { tIn ->
                val infT0 = System.nanoTime()
                try {
                    sess.run(mapOf(inName to tIn)).use { res ->
                        profInpInferNs += (System.nanoTime() - infT0)
                        val fb = (res[0] as OnnxTensor).floatBuffer
                        FloatArray(fb.remaining()).also { fb.get(it) }
                    }
                } catch (err: Throwable) {
                    if (!inpEp.contains("DirectML", ignoreCase = true)) throw err
                    com.margacis2.kotatsu.companion.core.BackendFailureTracker.recordFailure(
                        modelFile.absolutePath,
                        com.margacis2.kotatsu.companion.core.AiBackendType.DIRECTML
                    )
                    runCatching { inpaintSession?.close() }
                    inpaintSession = null
                    inpaintKey = ""
                    sess = ensureInpaintSession(spec, modelFile, threads)
                    val retryT0 = System.nanoTime()
                    sess.run(mapOf(inName to tIn)).use { res ->
                        profInpInferNs += (System.nanoTime() - retryT0)
                        val fb = (res[0] as OnnxTensor).floatBuffer
                        FloatArray(fb.remaining()).also { fb.get(it) }
                    }
                }
            }
            val postT0 = System.nanoTime()

            var maxSample = 0f
            val step = max(1, outPlanes.size / 512)
            var idx = 0
            while (idx < outPlanes.size) {
                if (outPlanes[idx] > maxSample) maxSample = outPlanes[idx]
                idx += step
            }
            val scaleOut = if (maxSample > 2.5f) 1f else 255f
            val genArr = IntArray(plane)
            for (i in 0 until plane) {
                val r = (outPlanes[i] * scaleOut).roundToInt().coerceIn(0, 255)
                val g = (outPlanes[plane + i] * scaleOut).roundToInt().coerceIn(0, 255)
                val b = (outPlanes[2 * plane + i] * scaleOut).roundToInt().coerceIn(0, 255)
                genArr[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
            val genImg = BufferedImage(modelSize, modelSize, BufferedImage.TYPE_INT_ARGB)
            genImg.setRGB(0, 0, modelSize, modelSize, genArr, 0, modelSize)
            val restoredImg = scaleImage(genImg, cw, ch)
            val restored = IntArray(cw * ch)
            restoredImg.getRGB(0, 0, cw, ch, restored, 0, cw)

            for (y in 0 until ch) {
                val py = win.top + y
                for (x in 0 until cw) {
                    val px = win.left + x
                    val alpha = maskAlpha(mask, w, h, px, py)
                    if (alpha <= 0f) continue
                    out[py * w + px] = if (alpha >= 0.99f) restored[y * cw + x]
                    else blendArgb(out[py * w + px], restored[y * cw + x], alpha)
                }
            }
            profInpPostNs += (System.nanoTime() - postT0)
        }
        val resultImg = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
        resultImg.setRGB(0, 0, w, h, out, 0, w)
        return DesktopInpaintOutcome(image = resultImg, applied = true, modelIdUsed = spec.id, fallbackNote = null)
    }

    private var reusableOcrPx = IntArray(0)
    private var reusableOcrBuf: FloatBuffer? = null
    private var reusableInpaintPx = IntArray(0)
    private var reusableInpaintScale = IntArray(0)
    private var reusableInpaintBuf: FloatBuffer? = null
    private var reusableMarianScratch = ArrayList<FloatBuffer>(16)

    private fun directFloatInto(arr: FloatArray, existing: FloatBuffer?): FloatBuffer {
        val buf = if (existing != null && existing.capacity() >= arr.size) {
            existing.clear()
            existing
        } else {
            ByteBuffer.allocateDirect(arr.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        }
        buf.put(arr)
        buf.flip()
        return buf
    }

    private fun obtainScratchFloatBuf(slot: Int, floatCount: Int): FloatBuffer {
        while (reusableMarianScratch.size <= slot) {
            reusableMarianScratch.add(ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder()).asFloatBuffer())
        }
        val cur = reusableMarianScratch[slot]
        if (cur.capacity() >= floatCount) {
            cur.clear()
            cur.limit(floatCount)
            return cur
        }
        val grown = ByteBuffer.allocateDirect(floatCount.coerceAtLeast(1) * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        reusableMarianScratch[slot] = grown
        return grown
    }

    override fun closeAll() {
        runCatching { detSession?.close() }; detSession = null; detKey = ""
        runCatching { mangaEncSession?.close() }; mangaEncSession = null
        runCatching { mangaKvSession?.close() }; mangaKvSession = null
        runCatching { mangaDecSession?.close() }; mangaDecSession = null
        mangaOcrKey = ""; mangaVocab = emptyList()
        runCatching { paddleSession?.close() }; paddleSession = null; paddleKey = ""; paddleDict = emptyList()
        runCatching { mtEncSession?.close() }; mtEncSession = null
        runCatching { mtDecSession?.close() }; mtDecSession = null
        mtKey = ""
        runCatching { inpaintSession?.close() }; inpaintSession = null; inpaintKey = ""
    }

    // ==================== DETECTOR ====================

    private fun ensureDetSession(spec: SharedTranslationModelSpec, file: File, threads: Int): OrtSession {
        val key = "${spec.id}|${file.absolutePath}|${threads.coerceIn(1, 6)}"
        detSession?.takeIf { detKey == key }?.let { return it }
        val t0 = System.nanoTime()
        runCatching { detSession?.close() }
        val (sess, epUsed) = createSessionWithCpuFallbackAndProvider(file.absolutePath, threads, preferDml = true)
        profInitNs += (System.nanoTime() - t0)
        detSession = sess
        detKey = key
        detEp = epUsed
        return sess
    }

    private data class RawDet(val label: Int, val score: Float, val box: DesktopNormalizedBox)

    private fun detectRtDetr(img: BufferedImage, sess: OrtSession, inputSize: Int): List<DesktopDetectedRegion> {
        val w = img.width
        val h = img.height
        val aspect = h.toFloat() / w.toFloat().coerceAtLeast(1f)
        if (aspect <= 2.1f) {
            val raw = runRtDetrSlice(img, sess, inputSize)
            return pairBubblesAndTexts(nms(raw.filter { it.label == 0 }, 0.45f), nms(raw.filter { it.label != 0 }, 0.45f))
        }
        val sliceH = (w * 1.45f).roundToInt().coerceAtLeast(min(h, 640))
        val stepH = (sliceH * 0.78f).roundToInt().coerceAtLeast(1)
        val bubbles = mutableListOf<RawDet>()
        val texts = mutableListOf<RawDet>()
        var topPx = 0
        var count = 0
        while (topPx < h && count < 24) {
            val bottomPx = min(h, topPx + sliceH)
            val actualTop = if (bottomPx - topPx < sliceH / 2 && topPx > 0) max(0, h - sliceH) else topPx
            val slice = img.getSubimage(0, actualTop, w, bottomPx - actualTop)
            val topNorm = actualTop.toFloat() / h
            val spanNorm = (bottomPx - actualTop).toFloat() / h
            for (d in runRtDetrSlice(slice, sess, inputSize)) {
                val mapped = DesktopNormalizedBox(
                    left = d.box.left,
                    top = (topNorm + d.box.top * spanNorm).coerceIn(0f, 1f),
                    right = d.box.right,
                    bottom = (topNorm + d.box.bottom * spanNorm).coerceIn(0f, 1f)
                )
                if (d.label == 0) bubbles.add(RawDet(0, d.score, mapped))
                else texts.add(RawDet(d.label, d.score, mapped))
            }
            if (bottomPx >= h) break
            topPx += stepH
            count++
        }
        return pairBubblesAndTexts(nms(bubbles, 0.45f), nms(texts, 0.45f))
    }

    private fun runRtDetrSlice(img: BufferedImage, sess: OrtSession, inputSize: Int): List<RawDet> {
        val preT0 = System.nanoTime()
        val scaled = scaleImage(img, inputSize, inputSize)
        val px = IntArray(inputSize * inputSize)
        scaled.getRGB(0, 0, inputSize, inputSize, px, 0, inputSize)
        val plane = inputSize * inputSize
        val buf = ByteBuffer.allocateDirect(3 * plane * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        for (i in 0 until plane) {
            val p = px[i]
            buf.put(i, ((p ushr 16) and 0xFF) / 255f)
            buf.put(plane + i, ((p ushr 8) and 0xFF) / 255f)
            buf.put(2 * plane + i, (p and 0xFF) / 255f)
        }
        buf.rewind()
        val env = OrtEnvironment.getEnvironment()
        val imgName = sess.inputNames.firstOrNull { it.contains("image") } ?: "images"
        val szName = sess.inputNames.firstOrNull { it.contains("size") } ?: "orig_target_sizes"
        val szArr = longArrayOf(1000L, 1000L)
        profDetPreNs += (System.nanoTime() - preT0)
        return OnnxTensor.createTensor(env, buf, longArrayOf(1L, 3L, inputSize.toLong(), inputSize.toLong())).use { tImg ->
            OnnxTensor.createTensor(env, directLong(szArr), longArrayOf(1L, 2L)).use { tSz ->
                val infT0 = System.nanoTime()
                sess.run(mapOf(imgName to tImg, szName to tSz)).use { res ->
                    profDetInferNs += (System.nanoTime() - infT0)
                    val postT0 = System.nanoTime()
                    val labels = ((res.get("labels").orElse(res.get(0)).value) as? Array<*>)?.firstOrNull() as? LongArray ?: run { profDetPostNs += (System.nanoTime() - postT0); return@use emptyList() }
                    val boxes = ((res.get("boxes").orElse(res.get(1)).value) as? Array<*>)?.firstOrNull() as? Array<*> ?: run { profDetPostNs += (System.nanoTime() - postT0); return@use emptyList() }
                    val scores = ((res.get("scores").orElse(res.get(2)).value) as? Array<*>)?.firstOrNull() as? FloatArray ?: run { profDetPostNs += (System.nanoTime() - postT0); return@use emptyList() }
                    val out = ArrayList<RawDet>()
                    for (i in scores.indices) {
                        val s = scores[i]
                        val lbl = labels.getOrNull(i)?.toInt() ?: continue
                        if (s < if (lbl == 0) 0.35f else 0.32f) continue
                        val c = boxes.getOrNull(i) as? FloatArray ?: continue
                        if (c.size < 4) continue
                        val sc = if (max(c[2], c[3]) <= 1.5f) 1f else 1000f
                        val l = (c[0] / sc).coerceIn(0f, 1f)
                        val t = (c[1] / sc).coerceIn(0f, 1f)
                        val r = (c[2] / sc).coerceIn(0f, 1f)
                        val b = (c[3] / sc).coerceIn(0f, 1f)
                        if (r - l > 0.008f && b - t > 0.008f) out.add(RawDet(lbl, s, DesktopNormalizedBox(l, t, r, b)))
                    }
                    profDetPostNs += (System.nanoTime() - postT0)
                    out
                }
            }
        }
    }

    private fun detectDbNet(img: BufferedImage, sess: OrtSession, maxSide: Int): List<DesktopDetectedRegion> {
        val ratio = maxSide.toFloat() / max(img.width, img.height).coerceAtLeast(1)
        val tw = ((((img.width * ratio).roundToInt() + 31) / 32) * 32).coerceIn(64, maxSide)
        val th = ((((img.height * ratio).roundToInt() + 31) / 32) * 32).coerceIn(64, maxSide)
        val scaled = scaleImage(img, tw, th)
        val px = IntArray(tw * th)
        scaled.getRGB(0, 0, tw, th, px, 0, tw)
        val plane = tw * th
        val mean = floatArrayOf(0.485f, 0.456f, 0.406f)
        val std = floatArrayOf(0.229f, 0.224f, 0.225f)
        val buf = ByteBuffer.allocateDirect(3 * plane * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        for (i in 0 until plane) {
            val p = px[i]
            buf.put(i, (((p ushr 16) and 0xFF) / 255f - mean[0]) / std[0])
            buf.put(plane + i, (((p ushr 8) and 0xFF) / 255f - mean[1]) / std[1])
            buf.put(2 * plane + i, ((p and 0xFF) / 255f - mean[2]) / std[2])
        }
        buf.rewind()
        val env = OrtEnvironment.getEnvironment()
        val inName = sess.inputNames.first()
        val probMap: FloatArray
        val outH: Int
        val outW: Int
        OnnxTensor.createTensor(env, buf, longArrayOf(1L, 3L, th.toLong(), tw.toLong())).use { tIn ->
            sess.run(mapOf(inName to tIn)).use { res ->
                val ot = res[0] as OnnxTensor
                val sh = ot.info.shape
                outH = sh[sh.size - 2].toInt()
                outW = sh[sh.size - 1].toInt()
                val fb = ot.floatBuffer
                probMap = FloatArray(fb.remaining()).also { fb.get(it) }
            }
        }
        // Simple connected-component bounding boxes on thresholded probability map
        val visited = BooleanArray(outW * outH)
        val boxes = mutableListOf<RawDet>()
        val stack = IntArray(outW * outH)
        for (y in 0 until outH) {
            for (x in 0 until outW) {
                val idx = y * outW + x
                if (visited[idx] || probMap[idx] < 0.30f) continue
                var sp = 0
                stack[sp++] = idx
                visited[idx] = true
                var minX = x; var maxX = x; var minY = y; var maxY = y; var count = 0
                while (sp > 0) {
                    val cur = stack[--sp]
                    val cy = cur / outW
                    val cx = cur - cy * outW
                    count++
                    if (cx < minX) minX = cx; if (cx > maxX) maxX = cx
                    if (cy < minY) minY = cy; if (cy > maxY) maxY = cy
                    if (cx > 0 && !visited[cur - 1] && probMap[cur - 1] >= 0.30f) { visited[cur - 1] = true; stack[sp++] = cur - 1 }
                    if (cx + 1 < outW && !visited[cur + 1] && probMap[cur + 1] >= 0.30f) { visited[cur + 1] = true; stack[sp++] = cur + 1 }
                    if (cy > 0 && !visited[cur - outW] && probMap[cur - outW] >= 0.30f) { visited[cur - outW] = true; stack[sp++] = cur - outW }
                    if (cy + 1 < outH && !visited[cur + outW] && probMap[cur + outW] >= 0.30f) { visited[cur + outW] = true; stack[sp++] = cur + outW }
                }
                if (count < 16) continue
                val padX = ((maxX - minX) * 0.12f).coerceAtLeast(2f)
                val padY = ((maxY - minY) * 0.18f).coerceAtLeast(2f)
                val box = DesktopNormalizedBox(
                    left = ((minX - padX) / outW).coerceIn(0f, 1f),
                    top = ((minY - padY) / outH).coerceIn(0f, 1f),
                    right = ((maxX + padX) / outW).coerceIn(0f, 1f),
                    bottom = ((maxY + padY) / outH).coerceIn(0f, 1f)
                )
                if (box.width > 0.012f && box.height > 0.010f) boxes.add(RawDet(1, 0.8f, box))
            }
        }
        return nms(boxes, 0.45f).mapIndexed { i, d ->
            DesktopDetectedRegion(
                index = i,
                bubbleBox = d.box,
                textBoxes = listOf(d.box),
                isBubble = false,
                isVerticalHint = d.box.height > d.box.width * 1.15f,
                confidence = d.score
            )
        }
    }

    private fun pairBubblesAndTexts(bubbles: List<RawDet>, texts: List<RawDet>): List<DesktopDetectedRegion> {
        val out = mutableListOf<DesktopDetectedRegion>()
        val used = BooleanArray(texts.size)
        for (b in bubbles) {
            val inner = mutableListOf<RawDet>()
            for (i in texts.indices) {
                if (!used[i] && containment(texts[i].box, b.box) >= 0.45f) {
                    used[i] = true
                    inner.add(texts[i])
                }
            }
            if (inner.isEmpty() && b.score < 0.48f) continue
            val tBoxes = inner.map { it.box }
            val th = if (tBoxes.isNotEmpty()) tBoxes.maxOf { it.height } else b.box.height
            val tw = if (tBoxes.isNotEmpty()) tBoxes.maxOf { it.width } else b.box.width
            out.add(
                DesktopDetectedRegion(
                    index = out.size,
                    bubbleBox = b.box,
                    textBoxes = tBoxes.ifEmpty { listOf(shrinkBox(b.box, 0.14f)) },
                    isBubble = true,
                    isVerticalHint = th > tw * 1.12f,
                    confidence = inner.maxOfOrNull { it.score } ?: b.score
                )
            )
        }
        for (i in texts.indices) {
            if (!used[i]) {
                val t = texts[i]
                out.add(
                    DesktopDetectedRegion(
                        index = out.size,
                        bubbleBox = t.box,
                        textBoxes = listOf(t.box),
                        isBubble = false,
                        isVerticalHint = t.box.height > t.box.width * 1.15f,
                        confidence = t.score
                    )
                )
            }
        }
        return out
    }

    // ==================== MANGA-OCR (JA) ====================

    private fun ensureMangaOcr(spec: SharedTranslationModelSpec, files: Map<String, File>, threads: Int) {
        val key = "${spec.id}|$threads"
        if (mangaOcrKey == key && mangaEncSession != null && mangaKvSession != null && mangaDecSession != null) return
        val t0 = System.nanoTime()
        runCatching { mangaEncSession?.close() }
        runCatching { mangaKvSession?.close() }
        runCatching { mangaDecSession?.close() }
        val (encSess, encEp) = createSessionWithCpuFallbackAndProvider(files.getValue("encoder").absolutePath, threads, preferDml = true)
        mangaEncSession = encSess
        ocrEp = encEp
        val cpuOpts = createOpts(threads, preferDml = false)
        try {
            val env = OrtEnvironment.getEnvironment()
            mangaKvSession = env.createSession(files.getValue("cross_kv").absolutePath, cpuOpts)
            mangaDecSession = env.createSession(files.getValue("decoder_step").absolutePath, cpuOpts)
            mangaVocab = files.getValue("vocab").readLines(Charsets.UTF_8)
            mangaOcrKey = key
        } finally {
            runCatching { cpuOpts.close() }
            profInitNs += (System.nanoTime() - t0)
        }
    }

    private fun runMangaOcr(crop: BufferedImage, spec: SharedTranslationModelSpec, files: Map<String, File>, threads: Int): Pair<String, Float> {
        ensureMangaOcr(spec, files, threads)
        val env = OrtEnvironment.getEnvironment()
        val preT0 = System.nanoTime()
        val size = 224
        val resized = scaleImage(crop, size, size)
        val plane = size * size
        if (reusableOcrPx.size != plane) reusableOcrPx = IntArray(plane)
        val px = reusableOcrPx
        resized.getRGB(0, 0, size, size, px, 0, size)
        val buf = reusableOcrBuf?.takeIf { it.capacity() >= 3 * plane }
            ?: ByteBuffer.allocateDirect(3 * plane * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().also { reusableOcrBuf = it }
        buf.clear()
        val inv1275 = 1f / 127.5f
        for (i in 0 until plane) {
            val p = px[i]
            buf.put(i, ((p ushr 16) and 0xFF) * inv1275 - 1f)
            buf.put(plane + i, ((p ushr 8) and 0xFF) * inv1275 - 1f)
            buf.put(2 * plane + i, (p and 0xFF) * inv1275 - 1f)
        }
        buf.limit(3 * plane)
        buf.position(0)
        profOcrPreNs += (System.nanoTime() - preT0)

        val encSess = mangaEncSession!!
        val kvSess = mangaKvSession!!
        val decSess = mangaDecSession!!

        val encHidden: FloatArray
        val encShape: LongArray
        OnnxTensor.createTensor(env, buf, longArrayOf(1L, 3L, 224L, 224L)).use { tPix ->
            val infT0 = System.nanoTime()
            encSess.run(mapOf(encSess.inputNames.first() to tPix)).use { res ->
                profOcrInferNs += (System.nanoTime() - infT0)
                val ot = res[0] as OnnxTensor
                encShape = ot.info.shape
                val fb = ot.floatBuffer
                encHidden = FloatArray(fb.remaining()).also { fb.get(it) }
            }
        }
        val crossKv: FloatArray
        val crossKvShape: LongArray
        OnnxTensor.createTensor(env, directFloat(encHidden), encShape).use { tEnc ->
            val infT0 = System.nanoTime()
            kvSess.run(mapOf(kvSess.inputNames.first() to tEnc)).use { res ->
                profOcrInferNs += (System.nanoTime() - infT0)
                val ot = res[0] as OnnxTensor
                crossKvShape = ot.info.shape
                val fb = ot.floatBuffer
                crossKv = FloatArray(fb.remaining()).also { fb.get(it) }
            }
        }

        val ids = mutableListOf(spec.decoderStartTokenId.toInt())
        val probs = mutableListOf<Float>()
        var selfKv = FloatArray(0)
        var selfKvShape = longArrayOf(1L, 2L, 2L, 12L, 0L, 64L)
        val eosId = spec.eosTokenId.toInt()
        val stepIdArr = LongArray(1)
        val stepIdBuf = ByteBuffer.allocateDirect(8).order(ByteOrder.nativeOrder()).asLongBuffer()
        var selfKvScratch: FloatBuffer? = null
        OnnxTensor.createTensor(env, directFloat(crossKv), crossKvShape).use { tCross ->
            for (step in 0 until 96) {
                stepIdArr[0] = ids.last().toLong()
                stepIdBuf.clear(); stepIdBuf.put(stepIdArr); stepIdBuf.flip()
                val banned = forbiddenTrigramNextTokens(ids)
                var nextId = eosId
                var nextProb = 0f
                val tSelfBuf = directFloatInto(selfKv, selfKvScratch).also { selfKvScratch = it }
                OnnxTensor.createTensor(env, stepIdBuf, longArrayOf(1L, 1L)).use { tIds ->
                    OnnxTensor.createTensor(env, tSelfBuf, selfKvShape).use { tSelf ->
                        val infT0 = System.nanoTime()
                        decSess.run(mapOf("input_ids" to tIds, "self_kv" to tSelf, "cross_kv" to tCross)).use { res ->
                            profOcrInferNs += (System.nanoTime() - infT0)
                            val postT0 = System.nanoTime()
                            val lt = res.get("logits").orElse(res.get(0)) as OnnxTensor
                            val kvt = res.get("present_self_kv").orElse(res.get(1)) as OnnxTensor
                            val lb = lt.floatBuffer
                            val pair = argmaxWithBanBuffer(lb, 0, lb.remaining(), banned, skipZero = true)
                            nextId = pair.first
                            nextProb = pair.second
                            val kb = kvt.floatBuffer
                            val kRem = kb.remaining()
                            if (selfKv.size != kRem) selfKv = FloatArray(kRem)
                            kb.get(selfKv)
                            selfKvShape = kvt.info.shape
                            profOcrPostNs += (System.nanoTime() - postT0)
                        }
                    }
                }
                if (nextId == eosId || nextId == spec.padTokenId.toInt()) break
                ids.add(nextId)
                probs.add(nextProb)
            }
        }
        profOcrTokens += (ids.size - 1).coerceAtLeast(0)
        val sb = StringBuilder()
        for (i in 1 until ids.size) {
            val tok = mangaVocab.getOrNull(ids[i]) ?: continue
            if (tok.startsWith("[") && tok.endsWith("]")) continue
            sb.append(tok.removePrefix("##"))
        }
        val conf = if (probs.isEmpty()) 0f else probs.average().toFloat().coerceIn(0f, 1f)
        return sb.toString() to conf
    }

    // ==================== PADDLEOCR PP-OCRv5 CTC ====================

    private fun ensurePaddle(spec: SharedTranslationModelSpec, files: Map<String, File>, threads: Int) {
        val key = "${spec.id}|$threads"
        if (paddleKey == key && paddleSession != null) return
        runCatching { paddleSession?.close() }
        paddleSession = createSessionWithCpuFallback(files.getValue("rec").absolutePath, threads, preferDml = false)
        paddleDict = files.getValue("dict").readLines(Charsets.UTF_8).filter { it.isNotEmpty() }
        paddleKey = key
    }

    private fun runPaddleOcr(crop: BufferedImage, isVerticalHint: Boolean, spec: SharedTranslationModelSpec, files: Map<String, File>, threads: Int): Pair<String, Float> {
        ensurePaddle(spec, files, threads)
        val env = OrtEnvironment.getEnvironment()
        val sess = paddleSession!!
        val dict = paddleDict
        val work = if (isVerticalHint || crop.height > crop.width * 1.35f) rotate90CCW(crop) else crop
        val targetH = 48
        val aspect = work.width.toFloat() / work.height.toFloat().coerceAtLeast(1f)
        val scaledW = max(8, (targetH * aspect).roundToInt()).coerceAtMost(960)
        val padW = (((scaledW + 7) / 8) * 8).coerceAtLeast(32)
        val resized = scaleImage(work, scaledW, targetH)
        val px = IntArray(scaledW * targetH)
        resized.getRGB(0, 0, scaledW, targetH, px, 0, scaledW)
        val plane = targetH * padW
        val buf = ByteBuffer.allocateDirect(3 * plane * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        for (y in 0 until targetH) {
            for (x in 0 until scaledW) {
                val p = px[y * scaledW + x]
                val pos = y * padW + x
                buf.put(pos, ((p and 0xFF) / 255f - 0.5f) / 0.5f)
                buf.put(plane + pos, (((p ushr 8) and 0xFF) / 255f - 0.5f) / 0.5f)
                buf.put(2 * plane + pos, (((p ushr 16) and 0xFF) / 255f - 0.5f) / 0.5f)
            }
        }
        buf.rewind()
        return OnnxTensor.createTensor(env, buf, longArrayOf(1L, 3L, targetH.toLong(), padW.toLong())).use { tIn ->
            sess.run(mapOf(sess.inputNames.first() to tIn)).use { res ->
                val raw = ((res[0].value) as? Array<*>)?.firstOrNull() as? Array<*> ?: return@use "" to 0f
                val seq = Array(raw.size) { t -> (raw[t] as? FloatArray) ?: FloatArray(0) }
                decodeCtc(seq, dict)
            }
        }
    }

    private fun decodeCtc(steps: Array<FloatArray>, dict: List<String>): Pair<String, Float> {
        val sb = StringBuilder()
        val probs = mutableListOf<Float>()
        var prev = -1
        for (row in steps) {
            if (row.isEmpty()) continue
            var bi = 0
            var bv = row[0]
            for (i in 1 until row.size) if (row[i] > bv) { bv = row[i]; bi = i }
            if (bi != 0 && bi != prev) {
                val ch = when {
                    bi - 1 in dict.indices -> dict[bi - 1]
                    bi == dict.size + 1 -> " "
                    else -> ""
                }
                if (ch.isNotEmpty()) {
                    sb.append(ch)
                    val cf = if (bv in 0f..1f) bv else {
                        val s = row.sumOf { exp((it - bv).coerceIn(-20f, 0f).toDouble()) }
                        (1.0 / s.coerceAtLeast(1.0)).toFloat()
                    }
                    probs.add(cf)
                }
            }
            prev = bi
        }
        return sb.toString() to (if (probs.isEmpty()) 0f else probs.average().toFloat())
    }

    // ==================== OPUS-MT MARIAN INT8 ====================

    private fun ensureMtSessions(spec: SharedTranslationModelSpec, files: Map<String, File>, threads: Int) {
        val key = "${spec.id}|$threads"
        if (mtKey == key && mtEncSession != null && mtDecSession != null) return
        val t0 = System.nanoTime()
        runCatching { mtEncSession?.close() }
        runCatching { mtDecSession?.close() }
        val env = OrtEnvironment.getEnvironment()
        val opts = createOpts(threads)
        try {
            mtEncSession = env.createSession(files.getValue("encoder").absolutePath, opts)
            mtDecSession = env.createSession(files.getValue("decoder").absolutePath, opts)
            mtKey = key
            mtEp = "CPUExecutionProvider"
        } finally {
            runCatching { opts.close() }
            profInitNs += (System.nanoTime() - t0)
        }
    }

    private fun runSingleMarian(
        enc: OrtSession,
        dec: OrtSession,
        tok: DesktopSentencePieceTokenizer,
        spec: SharedTranslationModelSpec,
        text: String
    ): String {
        val env = OrtEnvironment.getEnvironment()
        val preT0 = System.nanoTime()
        val inputIds = tok.encode(text, maxTokens = 160)
        val encLen = inputIds.size
        val attnMask = LongArray(encLen) { 1L }
        profTrPreNs += (System.nanoTime() - preT0)
        val encHidden: FloatArray
        val encShape: LongArray
        OnnxTensor.createTensor(env, directLong(inputIds), longArrayOf(1L, encLen.toLong())).use { tIds ->
            OnnxTensor.createTensor(env, directLong(attnMask), longArrayOf(1L, encLen.toLong())).use { tMask ->
                val infT0 = System.nanoTime()
                enc.run(mapOf("input_ids" to tIds, "attention_mask" to tMask)).use { res ->
                    profTrInferNs += (System.nanoTime() - infT0)
                    val ot = res.get("last_hidden_state").orElse(res.get(0)) as OnnxTensor
                    encShape = ot.info.shape
                    val fb = ot.floatBuffer
                    encHidden = FloatArray(fb.remaining()).also { fb.get(it) }
                }
            }
        }
        val eosId = spec.eosTokenId.toInt()
        val padId = spec.padTokenId.toInt()
        val startId = spec.decoderStartTokenId.toInt()
        val generated = mutableListOf(startId)
        val numLayers = dec.inputNames.mapNotNull { Regex("past_key_values\\.(\\d+)\\.").find(it)?.groupValues?.get(1)?.toIntOrNull() }.maxOrNull()?.plus(1) ?: 6
        val numHeads = 8L
        val headDim = 64L
        val empty = FloatArray(0)
        val pastDK = Array(numLayers) { empty to longArrayOf(1L, numHeads, 0L, headDim) }
        val pastDV = Array(numLayers) { empty to longArrayOf(1L, numHeads, 0L, headDim) }
        val encKvSize = (numHeads * encLen * headDim).toInt()
        val encKvShape = longArrayOf(1L, numHeads, encLen.toLong(), headDim)
        val cachedEK = arrayOfNulls<OnnxTensor>(numLayers)
        val cachedEV = arrayOfNulls<OnnxTensor>(numLayers)
        val maxOut = min(128, (encLen * 2 + 24).coerceAtLeast(32))

        val tUseCacheFalse = OnnxTensor.createTensor(
            env,
            ByteBuffer.allocateDirect(1).apply { put(0); rewind() },
            longArrayOf(1L),
            OnnxJavaType.BOOL
        )
        val tUseCacheTrue = OnnxTensor.createTensor(
            env,
            ByteBuffer.allocateDirect(1).apply { put(1); rewind() },
            longArrayOf(1L),
            OnnxJavaType.BOOL
        )
        val stepIdArr = LongArray(1)
        val stepIdBuf = ByteBuffer.allocateDirect(8).order(ByteOrder.nativeOrder()).asLongBuffer()
        val emptyEncBuf = obtainScratchFloatBuf(numLayers * 2, encKvSize).also {
            for (z in 0 until encKvSize) it.put(z, 0f)
            it.limit(encKvSize)
            it.position(0)
        }
        val extraSkipIds = setOf(padId, startId)

        try {
            OnnxTensor.createTensor(env, directLong(attnMask), longArrayOf(1L, encLen.toLong())).use { tEncMask ->
                OnnxTensor.createTensor(env, directFloat(encHidden), encShape).use { tEncHidden ->
                    for (step in 0 until maxOut) {
                        val useCache = step > 0
                        val stepTensors = mutableListOf<OnnxTensor>()
                        try {
                            val feed = LinkedHashMap<String, OnnxTensor>()
                            feed["encoder_attention_mask"] = tEncMask
                            feed["encoder_hidden_states"] = tEncHidden
                            stepIdArr[0] = generated.last().toLong()
                            stepIdBuf.clear(); stepIdBuf.put(stepIdArr); stepIdBuf.flip()
                            feed["input_ids"] = OnnxTensor.createTensor(env, stepIdBuf, longArrayOf(1L, 1L)).also(stepTensors::add)
                            feed["use_cache_branch"] = if (useCache) tUseCacheTrue else tUseCacheFalse
                            for (layer in 0 until numLayers) {
                                val (dk, dks) = pastDK[layer]
                                val (dv, dvs) = pastDV[layer]
                                val dkBuf = obtainScratchFloatBuf(layer * 2, dk.size).also { it.put(dk); it.flip() }
                                val dvBuf = obtainScratchFloatBuf(layer * 2 + 1, dv.size).also { it.put(dv); it.flip() }
                                feed["past_key_values.$layer.decoder.key"] = OnnxTensor.createTensor(env, dkBuf, dks).also(stepTensors::add)
                                feed["past_key_values.$layer.decoder.value"] = OnnxTensor.createTensor(env, dvBuf, dvs).also(stepTensors::add)
                                val tEk = if (useCache && cachedEK[layer] != null) {
                                    cachedEK[layer]!!
                                } else {
                                    emptyEncBuf.position(0)
                                    OnnxTensor.createTensor(env, emptyEncBuf, encKvShape).also(stepTensors::add)
                                }
                                val tEv = if (useCache && cachedEV[layer] != null) {
                                    cachedEV[layer]!!
                                } else {
                                    emptyEncBuf.position(0)
                                    OnnxTensor.createTensor(env, emptyEncBuf, encKvShape).also(stepTensors::add)
                                }
                                feed["past_key_values.$layer.encoder.key"] = tEk
                                feed["past_key_values.$layer.encoder.value"] = tEv
                            }
                            var picked = eosId
                            val decInfT0 = System.nanoTime()
                            dec.run(feed).use { res ->
                                profTrInferNs += (System.nanoTime() - decInfT0)
                                val postT0 = System.nanoTime()
                                val lt = res.get("logits").orElse(res.get(0)) as OnnxTensor
                                val lb = lt.floatBuffer
                                val total = lb.remaining()
                                val vLen = (lt.info as? TensorInfo)?.shape?.lastOrNull()?.toInt() ?: total
                                val off = (total - vLen).coerceAtLeast(0)
                                picked = argmaxWithBanBuffer(lb, off, vLen, forbiddenTrigramNextTokens(generated), skipZero = false, extraSkip = extraSkipIds).first
                                for (layer in 0 until numLayers) {
                                    (res.get("present.$layer.decoder.key").orElse(null) as? OnnxTensor)?.let { pastDK[layer] = tensorToArray(it) }
                                    (res.get("present.$layer.decoder.value").orElse(null) as? OnnxTensor)?.let { pastDV[layer] = tensorToArray(it) }
                                    if (!useCache) {
                                        (res.get("present.$layer.encoder.key").orElse(null) as? OnnxTensor)?.let { ekT ->
                                            val ekFb = ekT.floatBuffer
                                            val ekDir = ByteBuffer.allocateDirect(ekFb.remaining() * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
                                            ekDir.put(ekFb); ekDir.flip()
                                            cachedEK[layer] = OnnxTensor.createTensor(env, ekDir, ekT.info.shape)
                                        }
                                        (res.get("present.$layer.encoder.value").orElse(null) as? OnnxTensor)?.let { evT ->
                                            val evFb = evT.floatBuffer
                                            val evDir = ByteBuffer.allocateDirect(evFb.remaining() * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
                                            evDir.put(evFb); evDir.flip()
                                            cachedEV[layer] = OnnxTensor.createTensor(env, evDir, evT.info.shape)
                                        }
                                    }
                                }
                                profTrPostNs += (System.nanoTime() - postT0)
                            }
                            if (picked == eosId || picked == padId) break
                            generated.add(picked)
                        } finally {
                            stepTensors.forEach { runCatching { it.close() } }
                        }
                    }
                }
            }
        } finally {
            runCatching { tUseCacheFalse.close() }
            runCatching { tUseCacheTrue.close() }
            for (l in 0 until numLayers) {
                runCatching { cachedEK[l]?.close() }
                runCatching { cachedEV[l]?.close() }
            }
        }
        val decPostT0 = System.nanoTime()
        val decoded = tok.decode(generated, padId, startId)
        profTrPostNs += (System.nanoTime() - decPostT0)
        return decoded
    }

    // ==================== INPAINTER ====================

    private fun ensureInpaintSession(spec: SharedTranslationModelSpec, file: File, threads: Int): OrtSession {
        val key = "${spec.id}|${file.absolutePath}|$threads"
        inpaintSession?.takeIf { inpaintKey == key }?.let { return it }
        val t0 = System.nanoTime()
        runCatching { inpaintSession?.close() }
        // LaMa Fourier FFT convolutions fail DirectML custom kernel init (80070057); stay on tuned CPU Arena directly.
        val preferDml = !spec.id.contains("lama", ignoreCase = true)
        val (sess, epUsed) = createSessionWithCpuFallbackAndProvider(file.absolutePath, threads, preferDml = preferDml)
        profInitNs += (System.nanoTime() - t0)
        inpaintSession = sess
        inpaintKey = key
        inpEp = epUsed
        return sess
    }

    private data class PatchWin(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val width: Int get() = right - left
        val height: Int get() = bottom - top
    }

    private fun buildTextMask(w: Int, h: Int, regions: List<DesktopDetectedRegion>): ByteArray {
        val mask = ByteArray(w * h)
        val dilate = (max(w, h) / 360).coerceIn(2, 6)
        for (reg in regions) {
            val pL = if (reg.isBubble) (reg.bubbleBox.left * w).roundToInt() + 4 else 0
            val pT = if (reg.isBubble) (reg.bubbleBox.top * h).roundToInt() + 4 else 0
            val pR = if (reg.isBubble) (reg.bubbleBox.right * w).roundToInt() - 4 else w
            val pB = if (reg.isBubble) (reg.bubbleBox.bottom * h).roundToInt() - 4 else h
            for (tb in reg.textBoxes) {
                var x1 = (tb.left * w).roundToInt() - dilate
                var y1 = (tb.top * h).roundToInt() - dilate
                var x2 = (tb.right * w).roundToInt() + dilate
                var y2 = (tb.bottom * h).roundToInt() + dilate
                if (reg.isBubble && pR - pL > 16 && pB - pT > 16) {
                    x1 = max(x1, pL); y1 = max(y1, pT); x2 = min(x2, pR); y2 = min(y2, pB)
                } else {
                    x1 = max(0, x1); y1 = max(0, y1); x2 = min(w, x2); y2 = min(h, y2)
                }
                for (y in y1 until y2) {
                    val row = y * w
                    for (x in x1 until x2) mask[row + x] = 1
                }
            }
        }
        return mask
    }

    private fun buildPatchWindows(w: Int, h: Int, regions: List<DesktopDetectedRegion>): List<PatchWin> {
        val pad = (max(w, h) / 14).coerceIn(40, 128)
        val raw = regions.map { reg ->
            val b = reg.tightTextBox
            PatchWin(
                left = max(0, (b.left * w).roundToInt() - pad),
                top = max(0, (b.top * h).roundToInt() - pad),
                right = min(w, (b.right * w).roundToInt() + pad),
                bottom = min(h, (b.bottom * h).roundToInt() + pad)
            )
        }.toMutableList()
        var merged = true
        while (merged) {
            merged = false
            outer@ for (i in raw.indices) {
                for (j in i + 1 until raw.size) {
                    val a = raw[i]; val b = raw[j]
                    val overlap = a.left < b.right && a.right > b.left && a.top < b.bottom && a.bottom > b.top
                    if (overlap) {
                        val u = PatchWin(min(a.left, b.left), min(a.top, b.top), max(a.right, b.right), max(a.bottom, b.bottom))
                        if (u.width <= 768 && u.height <= 768) {
                            raw[i] = u
                            raw.removeAt(j)
                            merged = true
                            break@outer
                        }
                    }
                }
            }
        }
        return raw
    }

    // ==================== HELPERS ====================

    private fun createOpts(threads: Int, preferDml: Boolean = false): OrtSession.SessionOptions =
        OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(threads.coerceIn(1, 6))
            setInterOpNumThreads(1)
            setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            runCatching { setCPUArenaAllocator(!preferDml) }
            if (!preferDml) {
                runCatching { setMemoryPatternOptimization(true) }
            }
            if (preferDml) {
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
        }

    private fun createSessionWithCpuFallback(modelPath: String, threads: Int, preferDml: Boolean): OrtSession =
        createSessionWithCpuFallbackAndProvider(modelPath, threads, preferDml).first

    private fun createSessionWithCpuFallbackAndProvider(modelPath: String, threads: Int, preferDml: Boolean): Pair<OrtSession, String> {
        val env = OrtEnvironment.getEnvironment()
        val tryDml = preferDml && !com.margacis2.kotatsu.companion.core.BackendFailureTracker.isMarkedUnsafe(
            modelPath,
            com.margacis2.kotatsu.companion.core.AiBackendType.DIRECTML
        )
        val opts = createOpts(threads, tryDml)
        return try {
            env.createSession(modelPath, opts) to (if (tryDml) "DirectMLExecutionProvider" else "CPUExecutionProvider")
        } catch (t: Throwable) {
            if (!tryDml) throw t
            com.margacis2.kotatsu.companion.core.BackendFailureTracker.recordFailure(
                modelPath,
                com.margacis2.kotatsu.companion.core.AiBackendType.DIRECTML
            )
            runCatching { opts.close() }
            val cpuOpts = createOpts(threads, preferDml = false)
            try {
                env.createSession(modelPath, cpuOpts) to "CPUExecutionProvider"
            } finally {
                runCatching { cpuOpts.close() }
            }
        } finally {
            runCatching { opts.close() }
        }
    }

    private fun scaleImage(src: BufferedImage, w: Int, h: Int): BufferedImage {
        if (src.width == w && src.height == h) return src
        val out = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
        val g: Graphics2D = out.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
        g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
        g.drawImage(src, 0, 0, w, h, null)
        g.dispose()
        return out
    }

    private fun rotate90CCW(src: BufferedImage): BufferedImage {
        val out = BufferedImage(src.height, src.width, BufferedImage.TYPE_INT_ARGB)
        val g = out.createGraphics()
        val at = AffineTransform()
        at.translate(0.0, src.width.toDouble())
        at.rotate(-Math.PI / 2.0)
        g.drawImage(src, at, null)
        g.dispose()
        return out
    }

    private fun directFloat(arr: FloatArray): FloatBuffer =
        ByteBuffer.allocateDirect(arr.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(arr); rewind() }

    private fun directLong(arr: LongArray): LongBuffer =
        ByteBuffer.allocateDirect(arr.size * 8).order(ByteOrder.nativeOrder()).asLongBuffer().apply { put(arr); rewind() }

    private fun tensorToArray(t: OnnxTensor): Pair<FloatArray, LongArray> {
        val fb = t.floatBuffer
        return FloatArray(fb.remaining()).also { fb.get(it) } to t.info.shape
    }

    private fun forbiddenTrigramNextTokens(seq: List<Int>): Set<Int> {
        if (seq.size < 3) return emptySet()
        val a = seq[seq.size - 2]
        val b = seq[seq.size - 1]
        val out = HashSet<Int>()
        for (i in 0 until seq.size - 2) {
            if (seq[i] == a && seq[i + 1] == b) out.add(seq[i + 2])
        }
        return out
    }

    private fun argmaxWithBanBuffer(
        logits: FloatBuffer,
        offset: Int,
        len: Int,
        banned: Set<Int>,
        skipZero: Boolean,
        extraSkip: Set<Int> = emptySet()
    ): Pair<Int, Float> {
        var bestIdx = 0
        var bestVal = Float.NEGATIVE_INFINITY
        for (i in 0 until len) {
            if (skipZero && i == 0) continue
            if (i in extraSkip || i in banned) continue
            val v = logits.get(offset + i)
            if (v > bestVal) { bestVal = v; bestIdx = i }
        }
        var denom = 0.0
        for (i in 0 until len) {
            val d = logits.get(offset + i) - bestVal
            if (d > -12f) {
                denom += exp(d.coerceAtMost(0f).toDouble())
            }
        }
        return bestIdx to (1.0 / denom.coerceAtLeast(1.0)).toFloat()
    }

    private fun nms(items: List<RawDet>, iouThresh: Float): List<RawDet> {
        val sorted = items.sortedByDescending { it.score }
        val kept = mutableListOf<RawDet>()
        for (cand in sorted) {
            if (kept.none { iou(it.box, cand.box) > iouThresh }) kept.add(cand)
        }
        return kept
    }

    private fun iou(a: DesktopNormalizedBox, b: DesktopNormalizedBox): Float {
        val ix = max(0f, min(a.right, b.right) - max(a.left, b.left))
        val iy = max(0f, min(a.bottom, b.bottom) - max(a.top, b.top))
        val inter = ix * iy
        return inter / (a.area + b.area - inter).coerceAtLeast(1e-6f)
    }

    private fun containment(inner: DesktopNormalizedBox, outer: DesktopNormalizedBox): Float {
        val ix = max(0f, min(inner.right, outer.right) - max(inner.left, outer.left))
        val iy = max(0f, min(inner.bottom, outer.bottom) - max(inner.top, outer.top))
        return (ix * iy) / inner.area.coerceAtLeast(1e-6f)
    }

    private fun shrinkBox(b: DesktopNormalizedBox, frac: Float): DesktopNormalizedBox {
        val dx = b.width * frac
        val dy = b.height * frac
        return DesktopNormalizedBox(b.left + dx, b.top + dy, b.right - dx, b.bottom - dy)
    }

    private fun sortReadingOrder(regions: List<DesktopDetectedRegion>, dir: DesktopReadingDirection): List<DesktopDetectedRegion> =
        regions.sortedWith { a, b ->
            val dy = a.bubbleBox.centerY - b.bubbleBox.centerY
            if (kotlin.math.abs(dy) > 0.08f) dy.compareTo(0f)
            else when (dir) {
                DesktopReadingDirection.RTL -> (b.bubbleBox.centerX - a.bubbleBox.centerX).compareTo(0f)
                else -> (a.bubbleBox.centerX - b.bubbleBox.centerX).compareTo(0f)
            }
        }.mapIndexed { idx, r -> r.copy(index = idx) }

    private fun maskAlpha(mask: ByteArray, w: Int, h: Int, x: Int, y: Int): Float {
        if (mask[y * w + x] != 0.toByte()) return 1f
        var hits = 0
        for (dy in -2..2) {
            val ny = y + dy
            if (ny !in 0 until h) continue
            for (dx in -2..2) {
                val nx = x + dx
                if (nx in 0 until w && mask[ny * w + nx] != 0.toByte()) hits++
            }
        }
        return (hits / 12f).coerceIn(0f, 0.85f)
    }

    private fun blendArgb(dst: Int, src: Int, alpha: Float): Int {
        val inv = 1f - alpha
        val r = (((dst ushr 16) and 0xFF) * inv + ((src ushr 16) and 0xFF) * alpha).roundToInt().coerceIn(0, 255)
        val g = (((dst ushr 8) and 0xFF) * inv + ((src ushr 8) and 0xFF) * alpha).roundToInt().coerceIn(0, 255)
        val b = ((dst and 0xFF) * inv + (src and 0xFF) * alpha).roundToInt().coerceIn(0, 255)
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }
}
