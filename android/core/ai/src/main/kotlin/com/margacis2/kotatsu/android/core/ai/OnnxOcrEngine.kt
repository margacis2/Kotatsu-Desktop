package com.margacis2.kotatsu.android.core.ai

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.graphics.Bitmap
import android.graphics.Matrix
import com.margacis2.kotatsu.android.core.common.AndroidSettings
import com.margacis2.kotatsu.companion.core.translation.SharedTranslationAdapterType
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
import java.nio.LongBuffer
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Modular ONNX OCR engine supporting:
 * - Japanese Manga-OCR Base INT8 + KV-cache (ViT encoder + cached BERT decoder, vertical & horizontal + furigana)
 * - PaddleOCR PP-OCRv5 Korean Mobile (height=48 CTC + vertical line split & rotation)
 * - PaddleOCR PP-OCRv5 CJK Server (Chinese Simplified/Traditional + Japanese + English)
 * - PaddleOCR PP-OCRv5 English Mobile
 */
class OnnxOcrEngine(
    private val modelManager: TranslationModelManager,
    private val textDetector: OnnxTextDetector
) : OcrEngine {

    private val mutex = Mutex()

    private var activePaddleKey: String = ""
    private var activePaddleSession: OrtSession? = null
    private var activePaddleDict: List<String> = emptyList()

    @Volatile
    internal var lastStageProfile: OrtStageProfileSnapshot = OrtStageProfileSnapshot()
        private set

    private var ocrInitNs: Long = 0L
    private var ocrExtractNs: Long = 0L
    private var ocrPreNs: Long = 0L
    private var ocrInferNs: Long = 0L
    private var ocrPostNs: Long = 0L
    private var ocrTokenTotal: Int = 0

    private var mangaOcrLoadedKey: String = ""
    private var mangaEncSession: OrtSession? = null
    private var mangaCrossKvSession: OrtSession? = null
    private var mangaDecStepSession: OrtSession? = null
    private var mangaVocab: List<String> = emptyList()
    private var ocrCropBmp: Bitmap? = null
    private var ocrCropPixels: IntArray? = null
    private var ocrPixFloats: FloatArray? = null
    private var ocrPixBuf: java.nio.FloatBuffer? = null
    private var ocrEncOutBuf: java.nio.FloatBuffer? = null
    private var ocrCrossKvBuf: java.nio.FloatBuffer? = null
    private var ocrSelfKvBuf: java.nio.FloatBuffer? = null
    private var ocrCurIdBuf: java.nio.LongBuffer? = null
    private val ocrScalePaint = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG)

    init {
        modelManager.registerUnloadHook { modelId ->
            if (activePaddleKey.startsWith("$modelId|") || mangaOcrLoadedKey.startsWith("$modelId|")) {
                closeSessions()
            }
        }
    }

    override suspend fun recognizeAll(
        bitmap: Bitmap,
        regions: List<DetectedTextRegion>,
        preferredLanguageHint: String,
        settings: AndroidSettings,
        threads: Int
    ): Result<List<RecognizedTextRegion>> = withContext(Dispatchers.IO) {
        runCatching {
            val selectedModelId = resolveBestAvailableOcrModel(preferredLanguageHint, settings)
                ?: error("No OCR model is downloaded yet. Open AI Studio -> Translation Models to download Manga-OCR (Japanese), Korean OCR, or CJK OCR.")
            val spec = modelManager.validateInstalledModelFiles(selectedModelId).getOrThrow()

            val results = mutableListOf<RecognizedTextRegion>()
            mutex.withLock {
                ocrInitNs = 0L
                ocrExtractNs = 0L
                ocrPreNs = 0L
                ocrInferNs = 0L
                ocrPostNs = 0L
                ocrTokenTotal = 0
                for (region in regions) {
                    currentCoroutineContext().ensureActive()
                    val cropT0 = System.nanoTime()
                    val crop = cropRegionBitmap(bitmap, region)
                    ocrExtractNs += (System.nanoTime() - cropT0)
                    if (crop == null) continue
                    try {
                        val (rawText, conf) = when (spec.adapterType) {
                            SharedTranslationAdapterType.MANGA_OCR_VIT_KV ->
                                runMangaOcrBubble(crop, spec, threads)
                            SharedTranslationAdapterType.PPOCR_CTC_REC ->
                                runPaddleRecRegion(crop, region.isVerticalHint, spec, threads)
                            else -> error("Unsupported OCR adapter: ${spec.adapterType}")
                        }
                        val postT0 = System.nanoTime()
                        val cleaned = LanguageScriptDetector.cleanOcrText(rawText)
                        if (cleaned.isNotBlank()) {
                            val lang = LanguageScriptDetector.detectLanguageFromText(cleaned, preferredLanguageHint)
                            results.add(
                                RecognizedTextRegion(
                                    index = region.index,
                                    region = region,
                                    rawText = rawText,
                                    cleanedText = cleaned,
                                    detectedLanguage = lang,
                                    confidence = conf,
                                    ocrModelId = spec.id
                                )
                            )
                        }
                        ocrPostNs += (System.nanoTime() - postT0)
                    } finally {
                        crop.recycle()
                    }
                }
                lastStageProfile = OrtStageProfileSnapshot(
                    modelId = spec.id,
                    modelVersion = spec.expectedSizeBytes.toString(),
                    executionProvider = "CPUExecutionProvider",
                    initMs = ocrInitNs / 1_000_000.0,
                    extractMs = ocrExtractNs / 1_000_000.0,
                    preprocessMs = ocrPreNs / 1_000_000.0,
                    inferMs = ocrInferNs / 1_000_000.0,
                    postprocessMs = ocrPostNs / 1_000_000.0,
                    count = results.size,
                    tokensOrUnits = ocrTokenTotal
                )
            }
            results
        }
    }

    fun resolveBestAvailableOcrModel(hint: String, settings: AndroidSettings): String? {
        val norm = LanguageScriptDetector.normalizeLang(hint)
        val disabled = settings.disabledTranslationModelIds
        val primary = when (norm) {
            "ko" -> settings.preferredKoOcrModelId
            "zh" -> settings.preferredZhOcrModelId
            "en" -> settings.preferredEnOcrModelId
            else -> settings.preferredJaOcrModelId
        }
        val fallbackOrder = when (norm) {
            "ko" -> listOf(primary, "ppocr_v5_korean_mobile", "ppocr_v5_cjk_server", "manga_ocr_kv_int8", "ppocr_v5_english_mobile")
            "zh" -> listOf(primary, "ppocr_v5_cjk_server", "manga_ocr_kv_int8", "ppocr_v5_korean_mobile", "ppocr_v5_english_mobile")
            "en" -> listOf(primary, "ppocr_v5_english_mobile", "ppocr_v5_cjk_server", "ppocr_v5_korean_mobile", "manga_ocr_kv_int8")
            else -> listOf(primary, "manga_ocr_kv_int8", "ppocr_v5_cjk_server", "ppocr_v5_korean_mobile", "ppocr_v5_english_mobile")
        }
        return fallbackOrder
            .filter { it.isNotBlank() && it !in disabled }
            .firstOrNull { modelManager.isModelReady(it) }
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
        runCatching { activePaddleSession?.close() }
        activePaddleSession = null
        activePaddleKey = ""
        activePaddleDict = emptyList()

        runCatching { mangaEncSession?.close() }
        runCatching { mangaCrossKvSession?.close() }
        runCatching { mangaDecStepSession?.close() }
        mangaEncSession = null
        mangaCrossKvSession = null
        mangaDecStepSession = null
        mangaOcrLoadedKey = ""
        mangaVocab = emptyList()
        runCatching { ocrCropBmp?.let { if (!it.isRecycled) it.recycle() } }
        ocrCropBmp = null
        ocrCropPixels = null
        ocrPixFloats = null
        ocrPixBuf = null
        ocrEncOutBuf = null
        ocrCrossKvBuf = null
        ocrSelfKvBuf = null
        ocrCurIdBuf = null
    }

    // ==================== 1. MANGA-OCR KV-CACHE (JAPANESE) ====================

    private fun ensureMangaOcrLoaded(spec: SharedTranslationModelSpec, threads: Int) {
        val key = "${spec.id}|$threads"
        if (mangaOcrLoadedKey == key && mangaEncSession != null && mangaCrossKvSession != null && mangaDecStepSession != null) {
            return
        }
        val t0 = System.nanoTime()
        closeSessionsLocked()
        val encFile = modelManager.componentFile(spec, "encoder") ?: error("Missing Manga-OCR encoder")
        val kvFile = modelManager.componentFile(spec, "cross_kv") ?: error("Missing Manga-OCR cross_kv")
        val decFile = modelManager.componentFile(spec, "decoder_step") ?: error("Missing Manga-OCR decoder_step")
        val vocabFile = modelManager.componentFile(spec, "vocab") ?: error("Missing Manga-OCR vocab.txt")

        val env = OrtEnvironment.getEnvironment()
        val opts = buildOpts(threads)
        try {
            mangaEncSession = env.createSession(encFile.absolutePath, opts)
            mangaCrossKvSession = env.createSession(kvFile.absolutePath, opts)
            mangaDecStepSession = env.createSession(decFile.absolutePath, opts)
            mangaVocab = vocabFile.readLines(Charsets.UTF_8)
            mangaOcrLoadedKey = key
        } finally {
            runCatching { opts.close() }
            ocrInitNs += (System.nanoTime() - t0)
        }
    }

    private fun runMangaOcrBubble(
        crop: Bitmap,
        spec: SharedTranslationModelSpec,
        threads: Int
    ): Pair<String, Float> {
        ensureMangaOcrLoaded(spec, threads)
        val env = OrtEnvironment.getEnvironment()
        val encSess = mangaEncSession!!
        val kvSess = mangaCrossKvSession!!
        val decSess = mangaDecStepSession!!

        val preT0 = System.nanoTime()
        val size = 224
        val plane = size * size
        if (ocrCropBmp == null || ocrCropBmp?.isRecycled == true) {
            ocrCropBmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            ocrCropPixels = IntArray(plane)
            ocrPixFloats = FloatArray(3 * plane)
        }
        val dstBmp = ocrCropBmp!!
        android.graphics.Canvas(dstBmp).drawBitmap(
            crop,
            android.graphics.Rect(0, 0, crop.width, crop.height),
            android.graphics.Rect(0, 0, size, size),
            ocrScalePaint
        )
        val pixels = ocrCropPixels!!
        dstBmp.getPixels(pixels, 0, size, 0, 0, size, size)

        val floats = ocrPixFloats!!
        val plane2 = plane shl 1
        val scale = 2f / 255f
        for (i in 0 until plane) {
            val px = pixels[i]
            floats[i] = ((px ushr 16) and 0xFF) * scale - 1f
            floats[plane + i] = ((px ushr 8) and 0xFF) * scale - 1f
            floats[plane2 + i] = (px and 0xFF) * scale - 1f
        }
        val pixBuf = OrtTranslationSupport.obtainReusableFloatBuffer(ocrPixBuf, 3 * plane).also {
            ocrPixBuf = it
            it.put(floats, 0, 3 * plane)
            it.rewind()
        }
        ocrPreNs += (System.nanoTime() - preT0)

        val encInName = encSess.inputNames.first()
        var encShape: LongArray
        val encBuf: java.nio.FloatBuffer
        OnnxTensor.createTensor(env, pixBuf, longArrayOf(1L, 3L, 224L, 224L)).use { tPix ->
            val infT0 = System.nanoTime()
            encSess.run(mapOf(encInName to tPix)).use { res ->
                ocrInferNs += (System.nanoTime() - infT0)
                val outT = res[0] as OnnxTensor
                encShape = outT.info.shape
                val fb = outT.floatBuffer
                encBuf = OrtTranslationSupport.obtainReusableFloatBuffer(ocrEncOutBuf, fb.remaining()).also {
                    ocrEncOutBuf = it
                    it.put(fb)
                    it.rewind()
                }
            }
        }

        val kvInName = kvSess.inputNames.first()
        var crossKvShape: LongArray
        val crossBuf: java.nio.FloatBuffer
        OnnxTensor.createTensor(env, encBuf, encShape).use { tEnc ->
            val infT0 = System.nanoTime()
            kvSess.run(mapOf(kvInName to tEnc)).use { res ->
                ocrInferNs += (System.nanoTime() - infT0)
                val outT = res[0] as OnnxTensor
                crossKvShape = outT.info.shape
                val fb = outT.floatBuffer
                crossBuf = OrtTranslationSupport.obtainReusableFloatBuffer(ocrCrossKvBuf, fb.remaining()).also {
                    ocrCrossKvBuf = it
                    it.put(fb)
                    it.rewind()
                }
            }
        }

        val generatedIds = mutableListOf(spec.decoderStartTokenId.toInt())
        val tokenProbs = mutableListOf<Float>()
        var selfLen = 0
        var selfKvShape = longArrayOf(1L, 2L, 2L, 12L, 0L, 64L)
        val eosId = spec.eosTokenId.toInt()
        val maxSteps = 96
        val curIdBuf = OrtTranslationSupport.obtainReusableLongBuffer(ocrCurIdBuf, 1).also { ocrCurIdBuf = it }

        OnnxTensor.createTensor(env, crossBuf, crossKvShape).use { tCross ->
            for (step in 0 until maxSteps) {
                val curId = generatedIds.last().toLong()
                val banned = forbiddenTrigramNextTokens(generatedIds)
                var nextId = eosId
                var nextProb = 0f

                curIdBuf.clear()
                curIdBuf.put(0, curId)
                curIdBuf.limit(1)
                val selfBuf = OrtTranslationSupport.obtainReusableFloatBuffer(ocrSelfKvBuf, selfLen).also {
                    ocrSelfKvBuf = it
                    it.rewind()
                }

                OnnxTensor.createTensor(env, curIdBuf, longArrayOf(1L, 1L)).use { tIds ->
                    OnnxTensor.createTensor(env, selfBuf, selfKvShape).use { tSelf ->
                        val infT0 = System.nanoTime()
                        decSess.run(
                            mapOf("input_ids" to tIds, "self_kv" to tSelf, "cross_kv" to tCross)
                        ).use { res ->
                            ocrInferNs += (System.nanoTime() - infT0)
                            val postT0 = System.nanoTime()
                            val logitsT = res.get("logits").orElse(res.get(0)) as OnnxTensor
                            val kvOutT = res.get("present_self_kv").orElse(res.get(1)) as OnnxTensor
                            val (picked, prob) = argmaxWithBanBuffer(logitsT.floatBuffer, banned, skipSpecialZero = true)
                            nextId = picked
                            nextProb = prob
                            val kb = kvOutT.floatBuffer
                            val nextBuf = OrtTranslationSupport.obtainReusableFloatBuffer(ocrSelfKvBuf, kb.remaining()).also {
                                ocrSelfKvBuf = it
                                it.put(kb)
                                it.rewind()
                            }
                            selfLen = nextBuf.remaining()
                            selfKvShape = kvOutT.info.shape
                            ocrPostNs += (System.nanoTime() - postT0)
                        }
                    }
                }

                if (nextId == eosId || nextId == spec.padTokenId.toInt()) break
                generatedIds.add(nextId)
                tokenProbs.add(nextProb)
            }
        }
        ocrTokenTotal += (generatedIds.size - 1).coerceAtLeast(0)

        val sb = StringBuilder()
        for (i in 1 until generatedIds.size) {
            val tok = mangaVocab.getOrNull(generatedIds[i]) ?: continue
            if (tok.startsWith("[") && tok.endsWith("]")) continue
            sb.append(tok.removePrefix("##"))
        }
        val avgConf = if (tokenProbs.isEmpty()) 0f else tokenProbs.average().toFloat().coerceIn(0f, 1f)
        return sb.toString() to avgConf
    }

    // ==================== 2. PADDLEOCR PP-OCRv5 CTC (KO / ZH / JA / EN) ====================

    private fun ensurePaddleLoaded(spec: SharedTranslationModelSpec, threads: Int) {
        val key = "${spec.id}|$threads"
        if (activePaddleKey == key && activePaddleSession != null) return
        closeSessionsLocked()
        val recFile = modelManager.componentFile(spec, "rec") ?: error("Missing ${spec.name} rec.onnx")
        val dictFile = modelManager.componentFile(spec, "dict") ?: error("Missing ${spec.name} dict.txt")
        val env = OrtEnvironment.getEnvironment()
        val opts = buildOpts(threads)
        try {
            activePaddleSession = env.createSession(recFile.absolutePath, opts)
            activePaddleDict = dictFile.readLines(Charsets.UTF_8).filter { it.isNotEmpty() }
            activePaddleKey = key
        } finally {
            runCatching { opts.close() }
        }
    }

    private suspend fun runPaddleRecRegion(
        crop: Bitmap,
        isVerticalHint: Boolean,
        spec: SharedTranslationModelSpec,
        threads: Int
    ): Pair<String, Float> {
        ensurePaddleLoaded(spec, threads)
        val sess = activePaddleSession!!
        val dict = activePaddleDict
        val env = OrtEnvironment.getEnvironment()

        // Split bubble into clean reading lines via DBNet or projection
        val lineBoxes = textDetector.detectLinesWithinBitmap(crop, isVerticalHint, threads)
        val pieces = mutableListOf<String>()
        val confs = mutableListOf<Float>()

        for (lb in lineBoxes) {
            val x1 = (lb.left * crop.width).roundToInt().coerceIn(0, crop.width - 1)
            val y1 = (lb.top * crop.height).roundToInt().coerceIn(0, crop.height - 1)
            val x2 = (lb.right * crop.width).roundToInt().coerceIn(x1 + 1, crop.width)
            val y2 = (lb.bottom * crop.height).roundToInt().coerceIn(y1 + 1, crop.height)
            var strip = Bitmap.createBitmap(crop, x1, y1, x2 - x1, y2 - y1)
            try {
                // Vertical East-Asian line strips must be rotated 90deg CCW for horizontal height=48 CTC rec
                if (strip.height > strip.width * 1.35f) {
                    val m = Matrix().apply { postRotate(-90f) }
                    val rot = Bitmap.createBitmap(strip, 0, 0, strip.width, strip.height, m, true)
                    strip.recycle()
                    strip = rot
                }
                val (txt, cf) = runSinglePaddleLine(env, sess, dict, strip)
                if (txt.isNotBlank()) {
                    pieces.add(txt)
                    confs.add(cf)
                }
            } finally {
                strip.recycle()
            }
        }
        val joined = pieces.joinToString(if (spec.id.contains("korean") || spec.id.contains("english")) " " else "")
        val avg = if (confs.isEmpty()) 0f else confs.average().toFloat()
        return joined to avg
    }

    private fun runSinglePaddleLine(
        env: OrtEnvironment,
        session: OrtSession,
        dict: List<String>,
        lineBmp: Bitmap
    ): Pair<String, Float> {
        val targetH = 48
        val aspect = lineBmp.width.toFloat() / lineBmp.height.toFloat().coerceAtLeast(1f)
        val scaledW = max(8, (targetH * aspect).roundToInt()).coerceAtMost(960)
        val padW = (((scaledW + 7) / 8) * 8).coerceAtLeast(32)

        val resized = Bitmap.createScaledBitmap(lineBmp, scaledW, targetH, true)
        val pixels = IntArray(scaledW * targetH)
        resized.getPixels(pixels, 0, scaledW, 0, 0, scaledW, targetH)
        if (resized !== lineBmp) resized.recycle()

        val plane = targetH * padW
        val buf = ByteBuffer.allocateDirect(3 * plane * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        for (y in 0 until targetH) {
            for (x in 0 until scaledW) {
                val px = pixels[y * scaledW + x]
                val b = (((px) and 0xFF) / 255f - 0.5f) / 0.5f
                val g = (((px ushr 8) and 0xFF) / 255f - 0.5f) / 0.5f
                val r = (((px ushr 16) and 0xFF) / 255f - 0.5f) / 0.5f
                val pos = y * padW + x
                buf.put(pos, b)
                buf.put(plane + pos, g)
                buf.put(2 * plane + pos, r)
            }
        }
        buf.rewind()

        val inName = session.inputNames.first()
        return OnnxTensor.createTensor(env, buf, longArrayOf(1L, 3L, targetH.toLong(), padW.toLong())).use { tIn ->
            session.run(mapOf(inName to tIn)).use { res ->
                val raw = ((res[0].value) as? Array<*>)?.firstOrNull() as? Array<*> ?: return@use "" to 0f
                val seq = Array(raw.size) { t -> (raw[t] as? FloatArray) ?: FloatArray(0) }
                decodePaddleCtc(seq, dict)
            }
        }
    }

    private fun buildOpts(threads: Int): OrtSession.SessionOptions =
        OrtTranslationSupport.createCpuSessionOptions(threads, preferXnnpack = false)

    companion object {
        internal fun decodePaddleCtc(timesteps: Array<FloatArray>, dict: List<String>): Pair<String, Float> {
            val sb = StringBuilder()
            val probs = mutableListOf<Float>()
            var prevIdx = -1
            for (row in timesteps) {
                if (row.isEmpty()) continue
                var bestIdx = 0
                var bestVal = row[0]
                for (i in 1 until row.size) {
                    if (row[i] > bestVal) {
                        bestVal = row[i]
                        bestIdx = i
                    }
                }
                if (bestIdx != 0 && bestIdx != prevIdx) {
                    val ch = when {
                        bestIdx - 1 in dict.indices -> dict[bestIdx - 1]
                        bestIdx == dict.size + 1 -> " "
                        else -> ""
                    }
                    if (ch.isNotEmpty()) {
                        sb.append(ch)
                        val conf = if (bestVal in 0f..1f) bestVal else {
                            // Apply stable local softmax margin when raw logits are returned
                            val sumExp = row.sumOf { kotlin.math.exp((it - bestVal).coerceIn(-20f, 0f).toDouble()) }
                            (1.0 / sumExp.coerceAtLeast(1.0)).toFloat()
                        }
                        probs.add(conf)
                    }
                }
                prevIdx = bestIdx
            }
            val avg = if (probs.isEmpty()) 0f else probs.average().toFloat()
            return sb.toString() to avg
        }

        internal fun forbiddenTrigramNextTokens(history: List<Int>): Set<Int> {
            if (history.size < 3) return emptySet()
            val p1 = history[history.size - 2]
            val p2 = history[history.size - 1]
            val banned = HashSet<Int>()
            for (i in 0..history.size - 3) {
                if (history[i] == p1 && history[i + 1] == p2) {
                    banned.add(history[i + 2])
                }
            }
            return banned
        }

        private fun argmaxWithBanBuffer(
            lb: java.nio.FloatBuffer,
            banned: Set<Int>,
            skipSpecialZero: Boolean
        ): Pair<Int, Float> {
            val total = lb.remaining()
            var bestIdx = 0
            var bestVal = Float.NEGATIVE_INFINITY
            val hasBanned = banned.isNotEmpty()
            for (i in 0 until total) {
                if (skipSpecialZero && i == 0) continue
                if (hasBanned && i in banned) continue
                val v = lb.get(i)
                if (v > bestVal) {
                    bestVal = v
                    bestIdx = i
                }
            }
            var sumExp = 0.0
            val cutoff = bestVal - 12.0f
            for (i in 0 until total) {
                val v = lb.get(i)
                if (v >= cutoff) {
                    sumExp += exp((v - bestVal).toDouble())
                }
            }
            val prob = (1.0 / sumExp.coerceAtLeast(1.0)).toFloat()
            return bestIdx to prob
        }

        private fun argmaxWithBan(
            logits: FloatArray,
            banned: Set<Int>,
            skipSpecialZero: Boolean
        ): Pair<Int, Float> {
            var bestIdx = 0
            var bestVal = Float.NEGATIVE_INFINITY
            for (i in logits.indices) {
                if (skipSpecialZero && i == 0) continue
                if (i in banned) continue
                val v = logits[i]
                if (v > bestVal) {
                    bestVal = v
                    bestIdx = i
                }
            }
            var sumExp = 0.0
            for (v in logits) {
                sumExp += exp((v - bestVal).coerceIn(-20f, 0f).toDouble())
            }
            val prob = (1.0 / sumExp.coerceAtLeast(1.0)).toFloat()
            return bestIdx to prob
        }

        private fun cropRegionBitmap(bitmap: Bitmap, region: DetectedTextRegion): Bitmap? {
            val box = region.tightTextBox
            val padX = box.width * 0.08f
            val padY = box.height * 0.08f
            val l = ((box.left - padX).coerceIn(0f, 1f) * bitmap.width).toInt().coerceIn(0, max(0, bitmap.width - 2))
            val t = ((box.top - padY).coerceIn(0f, 1f) * bitmap.height).toInt().coerceIn(0, max(0, bitmap.height - 2))
            val r = ((box.right + padX).coerceIn(0f, 1f) * bitmap.width).toInt().coerceIn(l + 2, bitmap.width)
            val b = ((box.bottom + padY).coerceIn(0f, 1f) * bitmap.height).toInt().coerceIn(t + 2, bitmap.height)
            if (r - l < 4 || b - t < 4) return null
            return Bitmap.createBitmap(bitmap, l, t, r - l, b - t)
        }
    }
}
