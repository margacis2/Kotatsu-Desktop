package com.margacis2.kotatsu.ai.translation

import com.margacis2.kotatsu.OnnxRuntimeLoader
import com.margacis2.kotatsu.companion.core.translation.SharedTranslationCatalog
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

    private val _lastStageProfile = MutableStateFlow<com.margacis2.kotatsu.companion.core.AiPipelineStageProfile?>(null)
    val lastStageProfile: StateFlow<com.margacis2.kotatsu.companion.core.AiPipelineStageProfile?> = _lastStageProfile.asStateFlow()

    fun pageDir(pageKey: String): File {
        val hash = sha256String(pageKey)
        return File(cacheRoot, hash)
    }

    fun getCachedResult(pageKey: String, expectedTargetLanguage: String = "en"): DesktopTranslationResult? {
        val dir = pageDir(pageKey)
        val transFile = File(dir, "translated.png")
        val metaFile = File(dir, "meta.json")
        if (!transFile.exists() || !metaFile.exists()) return null
        val meta = runCatching { json.decodeFromString<DesktopPageTranslationMeta>(metaFile.readText(Charsets.UTF_8)) }.getOrNull()
            ?: return null
        val normExpected = expectedTargetLanguage.trim().lowercase().ifBlank { "en" }
        if (meta.targetLanguage.trim().lowercase().ifBlank { "en" } != normExpected) return null
        val inpainted = File(dir, "inpainted.png").takeIf { it.exists() && it.length() > 100L }
        val now = System.currentTimeMillis()
        runCatching {
            transFile.setLastModified(now)
            inpainted?.setLastModified(now)
        }
        return DesktopTranslationResult(
            pageKey = pageKey,
            translatedFile = transFile,
            inpaintedFile = inpainted,
            meta = meta,
            fromCache = true
        )
    }

    fun resolvePageStage(
        pageKey: String,
        hasOriginalColorized: Boolean,
        hasTranslatedAndColorized: Boolean,
        expectedTargetLanguage: String = "en"
    ): DesktopPageProcessingStage {
        if (hasTranslatedAndColorized) return DesktopPageProcessingStage.TRANSLATED_AND_COLORIZED
        val hasTrans = getCachedResult(pageKey, expectedTargetLanguage) != null
        return when {
            hasTrans && hasOriginalColorized -> DesktopPageProcessingStage.TRANSLATED_AND_COLORIZED
            hasTrans -> DesktopPageProcessingStage.TRANSLATED
            hasOriginalColorized -> DesktopPageProcessingStage.COLORIZED
            else -> DesktopPageProcessingStage.ORIGINAL
        }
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
        val targetLang = settings.targetLanguage.trim().lowercase().ifBlank { "en" }
        if (!forceRetranslate) {
            getCachedResult(pageKey, targetLang)?.let { return@withContext Result.success(it) }
        }
        val t0 = System.currentTimeMillis()
        val totalT0Ns = System.nanoTime()
        runCatching {
            val decodeT0Ns = System.nanoTime()
            val origImg = ImageIO.read(ByteArrayInputStream(imageBytes))
                ?: error("Could not decode manga page image.")
            val contentSha = sha256Bytes(imageBytes)
            val decodeMs = (System.nanoTime() - decodeT0Ns) / 1_000_000.0

            _statusMessage.value = "Loading ONNX Runtime..."
            val initLoaderT0Ns = System.nanoTime()
            val engine = OnnxRuntimeLoader.getOrInstallTranslationEngine().getOrThrow()
            engine.resetStageTimings()
            val loaderInitMs = (System.nanoTime() - initLoaderT0Ns) / 1_000_000.0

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
                    targetLang = targetLang,
                    regions = emptyList(),
                    processingMs = System.currentTimeMillis() - t0,
                    executionProvider = engine.stageTimings().executionProvider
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
            var extractNs = 0L
            var cleanSegNs = 0L
            engineMutex.withLock {
                for (reg in detected) {
                    currentCoroutineContext().ensureActive()
                    val exT0 = System.nanoTime()
                    val crop = cropRegion(origImg, reg)
                    extractNs += (System.nanoTime() - exT0)
                    if (crop == null) continue
                    val (rawText, conf) = engine.recognizeRegion(crop, reg.isVerticalHint, ocrSpec, ocrFiles, settings.cpuThreads)
                    val clT0 = System.nanoTime()
                    val cleaned = DesktopLanguageDetector.cleanOcrText(rawText)
                    if (cleaned.isNotBlank()) {
                        recognized.add(reg to (cleaned to conf))
                    }
                    cleanSegNs += (System.nanoTime() - clT0)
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
                    targetLang = targetLang,
                    regions = emptyList(),
                    processingMs = System.currentTimeMillis() - t0,
                    executionProvider = engine.stageTimings().executionProvider
                )
            }

            val langT0 = System.nanoTime()
            val joinedSample = recognized.joinToString(" ") { it.second.first }
            val detectedLang = DesktopLanguageDetector.detectFromText(joinedSample, ocrHint)
            cleanSegNs += (System.nanoTime() - langT0)

            // 3. Translate (Online/Ollama/Free or Offline OPUS-MT)
            _statusMessage.value = "Translating ${recognized.size} line(s) ($detectedLang → $targetLang)..."
            val indexedLines = recognized.map { (r, pair) -> r.index to pair.first }
            val (providerId, translatedMap) = translateLines(indexedLines, detectedLang, targetLang, settings, engine)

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
            val tsT0Ns = System.nanoTime()
            val renderedImg = DesktopTypesetter.renderTranslatedPage(
                baseImage = inpaintedImg ?: origImg,
                regions = finalRegions,
                inpaintingApplied = inpaintingApplied
            )
            val typesetMs = (System.nanoTime() - tsT0Ns) / 1_000_000.0
            val engineTiming = engine.stageTimings()

            val encodeT0Ns = System.nanoTime()
            val outResult = persistResult(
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
                targetLang = targetLang,
                regions = finalRegions,
                processingMs = System.currentTimeMillis() - t0,
                executionProvider = engineTiming.executionProvider
            )
            val encodeMs = (System.nanoTime() - encodeT0Ns) / 1_000_000.0
            val stageProfile = com.margacis2.kotatsu.companion.core.AiPipelineStageProfile(
                kind = "TRANSLATE",
                platform = "DESKTOP",
                modelId = "${detSpec.id}+${ocrSpec.id}+$providerId+$inpaintUsed",
                modelVersion = detSpec.expectedSizeBytes.toString(),
                executionProvider = engineTiming.executionProvider,
                inputDimensions = "${origImg.width}x${origImg.height}",
                detectedBubbles = finalRegions.size,
                ocrTokens = engineTiming.ocrTokens,
                translationRequests = indexedLines.size,
                batchSize = 1,
                cpuThreads = settings.cpuThreads,
                modelInitMs = loaderInitMs + engineTiming.initMs,
                decodeMs = decodeMs,
                preprocessMs = engineTiming.detectPreMs + engineTiming.ocrPreMs + engineTiming.trPreMs + engineTiming.inpaintPreMs,
                detectMs = engineTiming.detectInferMs + engineTiming.detectPostMs,
                regionExtractMs = extractNs / 1_000_000.0,
                ocrInferMs = engineTiming.ocrInferMs,
                ocrPostMs = engineTiming.ocrPostMs,
                textCleanSegMs = cleanSegNs / 1_000_000.0,
                translationInferMs = engineTiming.trInferMs,
                inpaintMs = engineTiming.inpaintInferMs + engineTiming.inpaintPostMs,
                typesettingMs = typesetMs,
                encodingMs = encodeMs,
                inferenceTotalMs = engineTiming.detectInferMs + engineTiming.ocrInferMs + engineTiming.trInferMs + engineTiming.inpaintInferMs,
                totalMs = (System.nanoTime() - totalT0Ns) / 1_000_000.0,
                heapUsedMb = com.margacis2.kotatsu.companion.core.PerformanceBenchmarkRunner.currentUsedHeapMb()
            )
            _lastStageProfile.value = stageProfile
            println(stageProfile.formatStructuredLog())
            outResult
        }.also {
            _statusMessage.value = null
        }
    }

    /**
     * Composites cached translated dialogue onto an AI-colorized image so Translated + Colorized
     * stays razor-sharp without recoloring letters or erasing prior colors.
     *
     * When [isFromOriginalColorized] is true (Order: Original -> Colorize -> Translate), original
     * text boxes are cleanly erased using [DesktopTranslationResult.inpaintedFile] (or sampled
     * bubble fill fallback) without touching surrounding colorized artwork.
     */
    suspend fun compositeTextOntoColorized(
        pageKey: String,
        colorizedArtworkFile: File,
        targetFile: File,
        isFromOriginalColorized: Boolean = false,
        expectedTargetLanguage: String = "en"
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val cached = getCachedResult(pageKey, expectedTargetLanguage)
                ?: error("No translated metadata found for page ($expectedTargetLanguage).")
            val art = ImageIO.read(colorizedArtworkFile) ?: error("Cannot decode colorized artwork image.")
            val inpImg = if (isFromOriginalColorized) {
                cached.inpaintedFile?.takeIf { it.exists() }?.let { runCatching { ImageIO.read(it) }.getOrNull() }
            } else null
            val preparedBase = if (isFromOriginalColorized && inpImg != null && cached.meta.regions.isNotEmpty()) {
                patchTextBoxesFromInpainted(art, inpImg, cached.meta.regions)
            } else {
                art
            }
            val effectiveInpaintingApplied = if (isFromOriginalColorized && inpImg == null) {
                false
            } else {
                cached.meta.inpaintingApplied
            }
            val composited = DesktopTypesetter.renderTranslatedPage(
                baseImage = preparedBase,
                regions = cached.meta.regions,
                inpaintingApplied = effectiveInpaintingApplied
            )
            targetFile.parentFile?.mkdirs()
            val tmp = File(targetFile.parentFile, "${targetFile.name}.tmp")
            ImageIO.write(composited, "png", tmp)
            if (targetFile.exists()) targetFile.delete()
            if (!tmp.renameTo(targetFile)) {
                tmp.copyTo(targetFile, overwrite = true)
                tmp.delete()
            }
            targetFile
        }
    }

    /**
     * Erases original source glyphs inside detected text boxes onto an already-colorized
     * [colorizedImg] using healed luminance from [inpaintedImg]. Speech bubbles copy healed
     * paper pixels directly; non-bubble SFX preserves existing Cb/Cr color chrominance so
     * colored backgrounds/skin remain intact. Never mutates [colorizedImg].
     */
    internal fun patchTextBoxesFromInpainted(
        colorizedImg: BufferedImage,
        inpaintedImg: BufferedImage,
        regions: List<DesktopTranslatedRegion>
    ): BufferedImage {
        val w = colorizedImg.width
        val h = colorizedImg.height
        val scaledInp = if (inpaintedImg.width == w && inpaintedImg.height == h) {
            inpaintedImg
        } else {
            val tmp = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
            val g2 = tmp.createGraphics()
            try {
                g2.drawImage(inpaintedImg, 0, 0, w, h, null)
            } finally {
                g2.dispose()
            }
            tmp
        }
        val out = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
        val g = out.createGraphics()
        try {
            g.drawImage(colorizedImg, 0, 0, null)
        } finally {
            g.dispose()
        }
        val dilate = (maxOf(w, h) / 360).coerceIn(2, 6)
        for (reg in regions) {
            val pL = if (reg.isBubble) (reg.bubbleBox.left * w).toInt() + 3 else 0
            val pT = if (reg.isBubble) (reg.bubbleBox.top * h).toInt() + 3 else 0
            val pR = if (reg.isBubble) (reg.bubbleBox.right * w).toInt() - 3 else w
            val pB = if (reg.isBubble) (reg.bubbleBox.bottom * h).toInt() - 3 else h
            val boxes = if (reg.textBoxes.isNotEmpty()) reg.textBoxes else listOf(reg.bubbleBox)
            for (tb in boxes) {
                var x1 = (tb.left * w).toInt() - dilate
                var y1 = (tb.top * h).toInt() - dilate
                var x2 = (tb.right * w).toInt() + dilate
                var y2 = (tb.bottom * h).toInt() + dilate
                if (reg.isBubble && pR - pL > 12 && pB - pT > 12) {
                    x1 = maxOf(x1, pL); y1 = maxOf(y1, pT); x2 = minOf(x2, pR); y2 = minOf(y2, pB)
                } else {
                    x1 = maxOf(0, x1); y1 = maxOf(0, y1); x2 = minOf(w, x2); y2 = minOf(h, y2)
                }
                if (x2 <= x1 || y2 <= y1) continue
                for (py in y1 until y2) {
                    for (px in x1 until x2) {
                        val inpRgb = scaledInp.getRGB(px, py)
                        if (reg.isBubble) {
                            out.setRGB(px, py, inpRgb)
                        } else {
                            // Preserve existing chroma (U/V) of colored artwork while taking healed luma (Y)
                            val colRgb = out.getRGB(px, py)
                            val rC = (colRgb ushr 16) and 0xFF
                            val gC = (colRgb ushr 8) and 0xFF
                            val bC = colRgb and 0xFF
                            val yC = (0.299f * rC + 0.587f * gC + 0.114f * bC)

                            val rI = (inpRgb ushr 16) and 0xFF
                            val gI = (inpRgb ushr 8) and 0xFF
                            val bI = inpRgb and 0xFF
                            val yI = (0.299f * rI + 0.587f * gI + 0.114f * bI)

                            val rNew = (yI + (rC - yC)).toInt().coerceIn(0, 255)
                            val gNew = (yI + (gC - yC)).toInt().coerceIn(0, 255)
                            val bNew = (yI + (bC - yC)).toInt().coerceIn(0, 255)
                            out.setRGB(px, py, (0xFF shl 24) or (rNew shl 16) or (gNew shl 8) or bNew)
                        }
                    }
                }
            }
        }
        return out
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

    suspend fun exportProcessedChapterAsCbz(
        mangaTitle: String,
        chapterTitle: String,
        chapterNumber: Float,
        sourceName: String,
        pages: List<Pair<String, suspend () -> ByteArray>>,
        targetCbzFile: File,
        modeLabel: String,
        expectedTargetLanguage: String = "en",
        pageFileResolver: suspend (pageKey: String) -> File?
    ): Result<Pair<File, Int>> = withContext(Dispatchers.IO) {
        runCatching {
            val safeTarget = com.margacis2.kotatsu.companion.core.CompanionCbzArchive.resolveSafeDestFile(
                targetCbzFile.parentFile ?: cacheRoot,
                targetCbzFile.name
            )
            val tmpFile = File(safeTarget.parentFile, "${safeTarget.name}.tmp")
            safeTarget.parentFile?.mkdirs()
            var processedCount = 0
            try {
                java.util.zip.ZipOutputStream(java.io.BufferedOutputStream(java.io.FileOutputStream(tmpFile))).use { zos ->
                    fun esc(s: String): String =
                        s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                    val xml = buildString {
                        appendLine("<?xml version=\"1.0\" encoding=\"utf-8\"?>")
                        appendLine("<ComicInfo>")
                        appendLine("  <Series>${esc(mangaTitle)}</Series>")
                        appendLine("  <Title>${esc("$chapterTitle [$modeLabel]")}</Title>")
                        if (chapterNumber >= 0f) appendLine("  <Number>$chapterNumber</Number>")
                        appendLine("  <PageCount>${pages.size}</PageCount>")
                        appendLine("  <LanguageISO>${esc(expectedTargetLanguage)}</LanguageISO>")
                        appendLine("  <Web>${esc(sourceName)}</Web>")
                        appendLine("</ComicInfo>")
                    }
                    zos.putNextEntry(java.util.zip.ZipEntry("ComicInfo.xml"))
                    zos.write(xml.toByteArray(Charsets.UTF_8))
                    zos.closeEntry()

                    pages.forEachIndexed { idx, (key, fallbackLoader) ->
                        currentCoroutineContext().ensureActive()
                        val padded = (idx + 1).toString().padStart(4, '0')
                        val chosen = pageFileResolver(key)?.takeIf { it.exists() && it.length() > 128L }
                        if (chosen != null) {
                            zos.putNextEntry(java.util.zip.ZipEntry("$padded.png"))
                            chosen.inputStream().use { it.copyTo(zos) }
                            zos.closeEntry()
                            processedCount++
                        } else {
                            val origBytes = fallbackLoader()
                            zos.putNextEntry(java.util.zip.ZipEntry("$padded.jpg"))
                            zos.write(origBytes)
                            zos.closeEntry()
                        }
                    }
                }
                if (safeTarget.exists()) safeTarget.delete()
                if (!tmpFile.renameTo(safeTarget)) {
                    tmpFile.copyTo(safeTarget, overwrite = true)
                    tmpFile.delete()
                }
                safeTarget to processedCount
            } catch (t: Throwable) {
                tmpFile.delete()
                throw t
            }
        }
    }

    fun clearChapterProgress() {
        _chapterProgress.value = null
    }

    private suspend fun translateLines(
        items: List<Pair<Int, String>>,
        detectedLang: String,
        targetLanguage: String,
        settings: DesktopTranslationSettings,
        engine: DesktopTranslationEngine
    ): Pair<String, Map<Int, String>> {
        if (detectedLang == targetLanguage) {
            return "passthrough_$targetLanguage" to items.associate { it.first to it.second }
        }
        val hasOnline = settings.onlineEndpoint.isNotBlank()

        suspend fun runOnline(): Pair<String, Map<Int, String>> {
            if (settings.freeOnlineEnabled && settings.onlineEndpoint.isBlank()) {
                val (pId, map) = com.margacis2.kotatsu.companion.core.translation.FreeOnlineTranslator.translateBatch(
                    items = items,
                    sourceLanguage = detectedLang,
                    targetLanguage = targetLanguage,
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
                        apiKey = settings.onlineApiKey,
                        targetLanguage = targetLanguage
                    ).getOrThrow()
                }
                if (paidRes.isSuccess) return "online:${settings.onlineModel.ifBlank { "api" }}" to paidRes.getOrThrow()
                val (pId, map) = com.margacis2.kotatsu.companion.core.translation.FreeOnlineTranslator.translateBatch(
                    items = items,
                    sourceLanguage = detectedLang,
                    targetLanguage = targetLanguage,
                    preferredProviderId = settings.freeOnlineProviderId
                ).getOrThrow()
                return pId to map
            }
            val map = DesktopOnlineApiTranslator.translateBatch(
                items = items,
                sourceLanguage = detectedLang,
                endpoint = settings.onlineEndpoint,
                model = settings.onlineModel,
                apiKey = settings.onlineApiKey,
                targetLanguage = targetLanguage
            ).getOrThrow()
            return "online:${settings.onlineModel.ifBlank { "api" }}" to map
        }

        fun runOffline(): Pair<String, Map<Int, String>> {
            if (targetLanguage != "en") {
                error("Offline OPUS-MT models only support English ('en') output. Enable Online / Free Translator for '$targetLanguage'.")
            }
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
        targetLang: String = "en",
        regions: List<DesktopTranslatedRegion>,
        processingMs: Long,
        executionProvider: String = "CPUExecutionProvider"
    ): DesktopTranslationResult {
        val dir = pageDir(pageKey).apply { mkdirs() }
        val transFile = File(dir, "translated.png")
        val tmpTrans = File(dir, "translated.png.tmp")
        ImageIO.write(renderedImg, "png", tmpTrans)
        if (transFile.exists()) transFile.delete()
        if (!tmpTrans.renameTo(transFile)) {
            tmpTrans.copyTo(transFile, overwrite = true)
            tmpTrans.delete()
        }

        var inpFile: File? = null
        if (inpaintedImg != null) {
            inpFile = File(dir, "inpainted.png")
            val tmpInp = File(dir, "inpainted.png.tmp")
            ImageIO.write(inpaintedImg, "png", tmpInp)
            if (inpFile.exists()) inpFile.delete()
            if (!tmpInp.renameTo(inpFile)) {
                tmpInp.copyTo(inpFile, overwrite = true)
                tmpInp.delete()
            }
        }

        val meta = DesktopPageTranslationMeta(
            pageKey = pageKey,
            contentSha256 = contentSha,
            imageWidth = origImg.width,
            imageHeight = origImg.height,
            detectedLanguage = detectedLang,
            targetLanguage = targetLang,
            detectorModelId = detId,
            ocrModelId = ocrId,
            translationProviderId = providerId,
            inpaintModelId = inpaintId,
            inpaintingApplied = inpaintingApplied,
            inpaintingFallbackNote = inpaintingNote,
            processingMs = processingMs,
            regions = regions,
            executionProvider = executionProvider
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
