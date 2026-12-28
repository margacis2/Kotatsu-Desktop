package com.kishore.kotatsu.ai.translation

import com.kishore.kotatsu.OnnxRuntimeLoader
import com.kishore.kotatsu.companion.core.translation.SharedTranslationCatalog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.File
import java.security.MessageDigest
import javax.imageio.ImageIO

/**
 * Orchestrates Desktop manga translation:
 * Original -> Detection -> OCR -> Language Detection -> Translate (Online/Ollama or Offline OPUS-MT)
 *          -> Optional LaMa Inpainting -> Crisp Java2D Typesetting -> Disk Cache.
 *
 * Stores `inpainted.png`, `translated.png`, and `meta.json` separately per page under
 * `~/.kotatsu-desktop.fork/cache/translation/<sha256(pageKey)>/` so original pages are never
 * overwritten and AI colorization can run cleanly on text-free artwork.
 */
class DesktopTranslationService(
    val modelManager: DesktopTranslationModelManager = DesktopTranslationModelManager(),
    cacheRootDir: File = File(System.getProperty("user.home"), ".kotatsu-desktop.fork/cache/translation")
) {
    val cacheRoot: File = cacheRootDir.apply { mkdirs() }

    private val json = Json { prettyPrint = false; ignoreUnknownKeys = true }
    private val engineMutex = Mutex()
    private val tokenizerCache = HashMap<String, DesktopSentencePieceTokenizer>()

    private val _statusMessage = MutableStateFlow<String?>(null)
    val statusMessage: StateFlow<String?> = _statusMessage.asStateFlow()

    private val _chapterProgress = MutableStateFlow<DesktopChapterTranslateProgress?>(null)
    val chapterProgress: StateFlow<DesktopChapterTranslateProgress?> = _chapterProgress.asStateFlow()

    fun pageDir(pageKey: String): File {
        val hash = sha256String(pageKey)
        return File(cacheRoot, hash)
    }

    fun getCachedResult(pageKey: String): DesktopTranslationResult? {
        val dir = pageDir(pageKey)
        val transFile = File(dir, "translated.png")
        val metaFile = File(dir, "meta.json")
        if (!transFile.exists() || !metaFile.exists()) return null
        val meta = runCatching { json.decodeFromString<DesktopPageTranslationMeta>(metaFile.readText(Charsets.UTF_8)) }.getOrNull()
            ?: return null
        val inpainted = File(dir, "inpainted.png").takeIf { it.exists() && it.length() > 100L }
        return DesktopTranslationResult(
            pageKey = pageKey,
            translatedFile = transFile,
            inpaintedFile = inpainted,
            meta = meta,
            fromCache = true
        )
    }

    fun removeCachedTranslation(pageKey: String) {
        val dir = pageDir(pageKey)
        if (dir.exists()) runCatching { dir.deleteRecursively() }
    }

    suspend fun translatePageBytes(
        pageKey: String,
        imageBytes: ByteArray,
        settings: DesktopTranslationSettings,
        forceRetranslate: Boolean = false
    ): Result<DesktopTranslationResult> = withContext(Dispatchers.IO) {
        if (!forceRetranslate) {
            getCachedResult(pageKey)?.let { return@withContext Result.success(it) }
        }
        val t0 = System.currentTimeMillis()
        runCatching {
            val origImg = ImageIO.read(ByteArrayInputStream(imageBytes))
                ?: error("Could not decode manga page image.")
            val contentSha = sha256Bytes(imageBytes)

            _statusMessage.value = "Loading ONNX Runtime..."
            val engine = OnnxRuntimeLoader.getOrInstallTranslationEngine().getOrThrow()

            // 1. Text & speech bubble detection
            val detId = resolveDetectorModel(settings.detectorModelId)
                ?: error("No text detector model is installed. Open AI Translate -> Models and download Comic Bubble & Text Detector v4-S (11.1 MB).")
            val detSpec = modelManager.validateInstalled(detId).getOrThrow()
            val detFile = modelManager.componentFile(detSpec, "detector")
                ?: error("Detector ONNX missing for ${detSpec.name}")

            _statusMessage.value = "Detecting speech bubbles & text..."
            val detected = engineMutex.withLock {
                engine.detectRegions(origImg, detSpec, detFile, settings.readingDirection, settings.cpuThreads)
            }
            if (detected.isEmpty()) {
                return@runCatching persistResult(
                    pageKey = pageKey,
                    contentSha = contentSha,
                    origImg = origImg,
                    renderedImg = origImg,
                    inpaintedImg = null,
                    detId = detSpec.id,
                    ocrId = "none",
                    providerId = "no_text_detected",
                    inpaintId = "none",
                    inpaintingApplied = false,
                    inpaintingNote = null,
                    detectedLang = DesktopLanguageDetector.normalize(settings.sourceLanguageHint).takeIf { it != "auto" } ?: "ja",
                    regions = emptyList(),
                    processingMs = System.currentTimeMillis() - t0
                )
            }

            // 2. OCR
            val ocrHint = DesktopLanguageDetector.normalize(settings.sourceLanguageHint)
            val ocrId = resolveOcrModel(ocrHint, settings)
                ?: error("No OCR model is installed. Download Manga-OCR (Japanese), Korean OCR, or CJK OCR in AI Translate -> Models.")
            val ocrSpec = modelManager.validateInstalled(ocrId).getOrThrow()
            val ocrFiles = modelManager.componentFilesMap(ocrSpec)

            _statusMessage.value = "Reading ${detected.size} text region(s) (${ocrSpec.name})..."
            val recognized = ArrayList<Pair<DesktopDetectedRegion, Pair<String, Float>>>(detected.size)
            engineMutex.withLock {
                for (reg in detected) {
                    currentCoroutineContext().ensureActive()
                    val crop = cropRegion(origImg, reg) ?: continue
                    val (rawText, conf) = engine.recognizeRegion(crop, reg.isVerticalHint, ocrSpec, ocrFiles, settings.cpuThreads)
                    val cleaned = DesktopLanguageDetector.cleanOcrText(rawText)
                    if (cleaned.isNotBlank()) {
                        recognized.add(reg to (cleaned to conf))
                    }
                }
            }
            if (recognized.isEmpty()) {
                return@runCatching persistResult(
                    pageKey = pageKey,
                    contentSha = contentSha,
                    origImg = origImg,
                    renderedImg = origImg,
                    inpaintedImg = null,
                    detId = detSpec.id,
                    ocrId = ocrSpec.id,
                    providerId = "no_readable_text",
                    inpaintId = "none",
                    inpaintingApplied = false,
                    inpaintingNote = null,
                    detectedLang = ocrHint.takeIf { it != "auto" } ?: "ja",
                    regions = emptyList(),
                    processingMs = System.currentTimeMillis() - t0
                )
            }

            val joinedSample = recognized.joinToString(" ") { it.second.first }
            val detectedLang = DesktopLanguageDetector.detectFromText(joinedSample, ocrHint)

            // 3. Translate (Online/Ollama or Offline OPUS-MT)
            _statusMessage.value = "Translating ${recognized.size} line(s) ($detectedLang → en)..."
            val indexedLines = recognized.map { (r, pair) -> r.index to pair.first }
            val (providerId, translatedMap) = translateLines(indexedLines, detectedLang, settings, engine)

            val finalRegions = recognized.map { (reg, pair) ->
                val srcText = pair.first
                DesktopTranslatedRegion(
                    index = reg.index,
                    bubbleBox = reg.bubbleBox,
                    textBoxes = reg.textBoxes,
                    isBubble = reg.isBubble,
                    isVerticalSource = reg.isVerticalHint,
                    sourceLanguage = DesktopLanguageDetector.detectFromText(srcText, detectedLang),
                    sourceText = srcText,
                    translatedText = translatedMap[reg.index] ?: srcText,
                    ocrConfidence = pair.second,
                    ocrModelId = ocrSpec.id,
                    translationProviderId = providerId
                )
            }

            // 4. Optional LaMa inpainting
            var inpaintedImg: BufferedImage? = null
            var inpaintingApplied = false
            var inpaintUsed = "none"
            var inpaintNote: String? = null
            val inpaintId = resolveInpaintModel(settings.inpaintModelId)
            if (inpaintId != null) {
                val inpSpec = modelManager.validateInstalled(inpaintId).getOrNull()
                val inpFile = inpSpec?.let { modelManager.componentFile(it, "inpainter") }
                if (inpSpec != null && inpFile != null && inpFile.exists()) {
                    _statusMessage.value = "Erasing original text with LaMa..."
                    val outcome = runCatching {
                        engineMutex.withLock {
                            engine.inpaintRegions(origImg, recognized.map { it.first }, inpSpec, inpFile, settings.cpuThreads)
                        }
                    }.getOrNull()
                    if (outcome != null && outcome.applied && outcome.image != null) {
                        inpaintedImg = outcome.image
                        inpaintingApplied = true
                        inpaintUsed = outcome.modelIdUsed
                    } else {
                        inpaintNote = outcome?.fallbackNote ?: "Inpainting failed — clean speech-bubble overlay applied instead."
                    }
                }
            } else {
                inpaintNote = "LaMa inpainter not installed — clean speech-bubble overlay applied. Download LaMa Manga INT8 (59.8 MB) for seamless artwork restoration."
            }

            // 5. Crisp Java2D English typesetting
            _statusMessage.value = "Typesetting translated English..."
            val renderedImg = DesktopTypesetter.renderTranslatedPage(
                baseImage = inpaintedImg ?: origImg,
                regions = finalRegions,
                inpaintingApplied = inpaintingApplied
            )

            persistResult(
                pageKey = pageKey,
                contentSha = contentSha,
                origImg = origImg,
                renderedImg = renderedImg,
                inpaintedImg = inpaintedImg,
                detId = detSpec.id,
                ocrId = ocrSpec.id,
                providerId = providerId,
                inpaintId = inpaintUsed,
                inpaintingApplied = inpaintingApplied,
                inpaintingNote = inpaintNote,
                detectedLang = detectedLang,
                regions = finalRegions,
                processingMs = System.currentTimeMillis() - t0
            )
        }.also {
            _statusMessage.value = null
        }
    }

    /**
     * Composites cached English dialogue onto an AI-colorized text-free image so
     * Translated + Colorized stays razor-sharp without recoloring the English letters.
     */
    suspend fun compositeTextOntoColorized(
        pageKey: String,
        colorizedArtworkFile: File,
        targetFile: File
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val cached = getCachedResult(pageKey) ?: error("No translated metadata found for page.")
            val art = ImageIO.read(colorizedArtworkFile) ?: error("Cannot decode colorized artwork image.")
            val composited = DesktopTypesetter.renderTranslatedPage(
                baseImage = art,
                regions = cached.meta.regions,
                inpaintingApplied = cached.meta.inpaintingApplied
            )
            targetFile.parentFile?.mkdirs()
            ImageIO.write(composited, "png", targetFile)
            targetFile
        }
    }

    suspend fun translateChapterBatch(
        chapterId: Long,
        pages: List<Pair<String, suspend () -> ByteArray>>,
        settings: DesktopTranslationSettings,
        onPageReady: (String, DesktopTranslationResult) -> Unit
    ): DesktopChapterTranslateProgress = withContext(Dispatchers.IO) {
        var done = 0
        var failed = 0
        var lastErr: String? = null
        var cancelled = false
        val total = pages.size
        _chapterProgress.value = DesktopChapterTranslateProgress(chapterId, 0, total, 0, "STARTING")

        for ((idx, entry) in pages.withIndex()) {
            try {
                currentCoroutineContext().ensureActive()
            } catch (_: CancellationException) {
                cancelled = true
                break
            }
            val (key, loader) = entry
            _chapterProgress.value = DesktopChapterTranslateProgress(
                chapterId = chapterId,
                completed = done,
                total = total,
                failed = failed,
                currentStage = "Page ${idx + 1} / $total",
                lastError = lastErr
            )
            val res = runCatching {
                val bytes = loader()
                translatePageBytes(key, bytes, settings).getOrThrow()
            }
            res.onSuccess { tr ->
                done++
                onPageReady(key, tr)
            }.onFailure { err ->
                if (err is CancellationException) {
                    cancelled = true
                } else {
                    failed++
                    lastErr = err.message ?: "Page ${idx + 1} failed"
                }
            }
            if (cancelled) break
        }

        val finalState = DesktopChapterTranslateProgress(
            chapterId = chapterId,
            completed = done,
            total = total,
            failed = failed,
            currentStage = if (cancelled) "CANCELLED" else "DONE",
            lastError = lastErr,
            cancelled = cancelled
        )
        _chapterProgress.value = finalState
        finalState
    }

    fun clearChapterProgress() {
        _chapterProgress.value = null
    }

    private suspend fun translateLines(
        items: List<Pair<Int, String>>,
        detectedLang: String,
        settings: DesktopTranslationSettings,
        engine: DesktopTranslationEngine
    ): Pair<String, Map<Int, String>> {
        if (detectedLang == "en") {
            return "passthrough_en" to items.associate { it.first to it.second }
        }
        val hasOnline = settings.onlineEndpoint.isNotBlank()

        suspend fun runOnline(): Pair<String, Map<Int, String>> {
            if (settings.freeOnlineEnabled && settings.onlineEndpoint.isBlank()) {
                val (pId, map) = com.kishore.kotatsu.companion.core.translation.FreeOnlineTranslator.translateBatch(
                    items = items,
                    sourceLanguage = detectedLang,
                    targetLanguage = "en",
                    preferredProviderId = settings.freeOnlineProviderId
                ).getOrThrow()
                return pId to map
            }
            if (settings.freeOnlineEnabled && settings.onlineEndpoint.isNotBlank()) {
                val paidRes = runCatching {
                    DesktopOnlineApiTranslator.translateBatch(
                        items = items,
                        sourceLanguage = detectedLang,
                        endpoint = settings.onlineEndpoint,
                        model = settings.onlineModel,
                        apiKey = settings.onlineApiKey
                    ).getOrThrow()
                }
                if (paidRes.isSuccess) return "online:${settings.onlineModel.ifBlank { "api" }}" to paidRes.getOrThrow()
                val (pId, map) = com.kishore.kotatsu.companion.core.translation.FreeOnlineTranslator.translateBatch(
                    items = items,
                    sourceLanguage = detectedLang,
                    targetLanguage = "en",
                    preferredProviderId = settings.freeOnlineProviderId
                ).getOrThrow()
                return pId to map
            }
            val map = DesktopOnlineApiTranslator.translateBatch(
                items = items,
                sourceLanguage = detectedLang,
                endpoint = settings.onlineEndpoint,
                model = settings.onlineModel,
                apiKey = settings.onlineApiKey
            ).getOrThrow()
            return "online:${settings.onlineModel.ifBlank { "api" }}" to map
        }

        fun runOffline(): Pair<String, Map<Int, String>> {
            val mtId = resolveMtModel(detectedLang, settings)
                ?: error("No offline translator model installed for '$detectedLang'. Download OPUS-MT in AI Translate -> Models, or configure an Online/Ollama endpoint.")
            val spec = modelManager.validateInstalled(mtId).getOrThrow()
            val files = modelManager.componentFilesMap(spec)
            val tok = synchronized(tokenizerCache) {
                tokenizerCache.getOrPut(spec.id) {
                    DesktopSentencePieceTokenizer.load(
                        sourceSpmFile = files.getValue("source_spm"),
                        targetSpmFile = files["target_spm"],
                        vocabJsonFile = files.getValue("vocab")
                    )
                }
            }
            val translated = engine.translateTextsOffline(items.map { it.second }, spec, files, tok, settings.cpuThreads)
            val map = LinkedHashMap<Int, String>()
            items.forEachIndexed { idx, (regIdx, orig) ->
                map[regIdx] = translated.getOrNull(idx)?.takeIf { it.isNotBlank() } ?: orig
            }
            return spec.id to map
        }

        return when (settings.mode) {
            DesktopTranslationMode.ONLINE_API -> {
                if (!hasOnline && !settings.freeOnlineEnabled) {
                    if (settings.allowOfflineFallback) {
                        val (id, m) = runOffline()
                        "offline_fallback($id)" to m
                    } else {
                        error("Online mode selected, but API endpoint URL is empty and Free Online Translator is off.")
                    }
                } else {
                    try {
                        runOnline()
                    } catch (e: Exception) {
                        if (settings.allowOfflineFallback) {
                            val (id, m) = runOffline()
                            "offline_fallback($id)" to m
                        } else throw e
                    }
                }
            }
            DesktopTranslationMode.OFFLINE_ONLY -> engineMutex.withLock { runOffline() }
            DesktopTranslationMode.HYBRID -> {
                if (hasOnline || settings.freeOnlineEnabled) {
                    try {
                        runOnline()
                    } catch (e: Exception) {
                        if (resolveMtModel(detectedLang, settings) != null) {
                            val (id, m) = engineMutex.withLock { runOffline() }
                            "offline_fallback($id)" to m
                        } else throw e
                    }
                } else {
                    engineMutex.withLock { runOffline() }
                }
            }
        }
    }

    private fun persistResult(
        pageKey: String,
        contentSha: String,
        origImg: BufferedImage,
        renderedImg: BufferedImage,
        inpaintedImg: BufferedImage?,
        detId: String,
        ocrId: String,
        providerId: String,
        inpaintId: String,
        inpaintingApplied: Boolean,
        inpaintingNote: String?,
        detectedLang: String,
        regions: List<DesktopTranslatedRegion>,
        processingMs: Long
    ): DesktopTranslationResult {
        val dir = pageDir(pageKey).apply { mkdirs() }
        val transFile = File(dir, "translated.png")
        ImageIO.write(renderedImg, "png", transFile)

        var inpFile: File? = null
        if (inpaintedImg != null) {
            inpFile = File(dir, "inpainted.png")
            ImageIO.write(inpaintedImg, "png", inpFile)
        }

        val meta = DesktopPageTranslationMeta(
            pageKey = pageKey,
            contentSha256 = contentSha,
            imageWidth = origImg.width,
            imageHeight = origImg.height,
            detectedLanguage = detectedLang,
            targetLanguage = "en",
            detectorModelId = detId,
            ocrModelId = ocrId,
            translationProviderId = providerId,
            inpaintModelId = inpaintId,
            inpaintingApplied = inpaintingApplied,
            inpaintingFallbackNote = inpaintingNote,
            processingMs = processingMs,
            regions = regions
        )
        File(dir, "meta.json").writeText(json.encodeToString(meta), Charsets.UTF_8)
        return DesktopTranslationResult(pageKey, transFile, inpFile, meta, fromCache = false)
    }

    private fun cropRegion(img: BufferedImage, reg: DesktopDetectedRegion): BufferedImage? {
        val b = reg.tightTextBox
        val padX = (b.width * img.width * 0.08f).toInt().coerceIn(2, 14)
        val padY = (b.height * img.height * 0.08f).toInt().coerceIn(2, 14)
        val x1 = ((b.left * img.width).toInt() - padX).coerceIn(0, img.width - 1)
        val y1 = ((b.top * img.height).toInt() - padY).coerceIn(0, img.height - 1)
        val x2 = ((b.right * img.width).toInt() + padX).coerceIn(x1 + 1, img.width)
        val y2 = ((b.bottom * img.height).toInt() + padY).coerceIn(y1 + 1, img.height)
        val cw = x2 - x1
        val ch = y2 - y1
        if (cw < 4 || ch < 4) return null
        return img.getSubimage(x1, y1, cw, ch)
    }

    private fun resolveDetectorModel(preferred: String): String? =
        listOf(preferred, "rtdetr_bubble_v4_small_int8", "rtdetr_bubble_v2_int8", "ppocr_v3_mobile_det")
            .firstOrNull { modelManager.isModelReady(it) }

    private fun resolveOcrModel(hint: String, s: DesktopTranslationSettings): String? {
        val list = when (hint) {
            "ko" -> listOf(s.koOcrModelId, "ppocr_v5_korean_mobile", "ppocr_v5_cjk_server", "manga_ocr_kv_int8")
            "zh" -> listOf(s.zhOcrModelId, "ppocr_v5_cjk_server", "manga_ocr_kv_int8", "ppocr_v5_korean_mobile")
            else -> listOf(s.jaOcrModelId, "manga_ocr_kv_int8", "ppocr_v5_cjk_server", "ppocr_v5_korean_mobile")
        }
        return list.firstOrNull { modelManager.isModelReady(it) }
    }

    private fun resolveMtModel(lang: String, s: DesktopTranslationSettings): String? {
        val preferred = when (lang) {
            "ko" -> s.koMtModelId
            "zh" -> s.zhMtModelId
            else -> s.jaMtModelId
        }
        return listOf(preferred, SharedTranslationCatalog.resolveTranslatorIdForLanguage(lang))
            .filterNotNull()
            .firstOrNull { modelManager.isModelReady(it) }
    }

    private fun resolveInpaintModel(preferred: String): String? =
        listOf(preferred, "lama_manga_int8", "lama_manga_fp16").firstOrNull { modelManager.isModelReady(it) }

    companion object {
        fun sha256String(s: String): String = sha256Bytes(s.toByteArray(Charsets.UTF_8))

        fun sha256Bytes(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}
