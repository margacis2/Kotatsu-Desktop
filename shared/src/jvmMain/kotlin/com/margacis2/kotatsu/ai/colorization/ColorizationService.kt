package com.margacis2.kotatsu.ai.colorization

import com.margacis2.kotatsu.OnnxPanelDetector
import com.margacis2.kotatsu.OnnxRuntimeLoader
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.imageio.ImageIO

data class ChapterColorizationProgress(
    val completedPages: Int,
    val totalPages: Int,
    val isRunning: Boolean,
    val lastInferenceMs: Long = 0L,
    val errorMessage: String? = null
)

data class CachedPageVariant(
    val dirKey: String,
    val modelId: String,
    val modelName: String,
    val presetName: String,
    val styleName: String,
    val file: File
)

data class ChapterCbzExportProgress(
    val completedPages: Int,
    val totalPages: Int,
    val phase: String,
    val isRunning: Boolean,
    val outputFile: File? = null,
    val errorMessage: String? = null
)

class ColorizationService(
    val modelManager: ColorizationModelManager,
    appRootDir: File = File(System.getProperty("user.home"), ".kotatsu-desktop.fork")
) {
    private val cacheRoot = File(appRootDir, "colorization_cache").apply { mkdirs() }
    private val inferenceSemaphore = Semaphore(1)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _chapterProgress = MutableStateFlow<Map<Long, ChapterColorizationProgress>>(emptyMap())
    val chapterProgress: StateFlow<Map<Long, ChapterColorizationProgress>> = _chapterProgress.asStateFlow()

    private val _lastDiagnostics = MutableStateFlow<ColorizationDiagnostics?>(null)
    val lastDiagnostics: StateFlow<ColorizationDiagnostics?> = _lastDiagnostics.asStateFlow()

    private val _lastStageProfile = MutableStateFlow<com.margacis2.kotatsu.companion.core.AiPipelineStageProfile?>(null)
    val lastStageProfile: StateFlow<com.margacis2.kotatsu.companion.core.AiPipelineStageProfile?> = _lastStageProfile.asStateFlow()

    private val _cbzExportProgress = MutableStateFlow<Map<Long, ChapterCbzExportProgress>>(emptyMap())
    val cbzExportProgress: StateFlow<Map<Long, ChapterCbzExportProgress>> = _cbzExportProgress.asStateFlow()

    private val activeChapterJobs = mutableMapOf<Long, Job>()
    private val activeCbzJobs = mutableMapOf<Long, Job>()

    private fun styleKey(settings: ColorizationSettings, sourceVariant: String = SOURCE_ORIGINAL): String {
        val refHash = settings.referenceImagePath.takeIf { it.isNotBlank() }?.hashCode() ?: 0
        val preset = settings.resolvedPreset()
        val descrSuffix = if (settings.descreenBeforeColorize) "_descr" else ""
        val variantSuffix = if (sourceVariant == SOURCE_ORIGINAL) "" else "_src$sourceVariant"
        return "${settings.activeModelId}_${preset.name}_${settings.style.name}_$refHash$descrSuffix$variantSuffix"
    }

    private fun pageHash(pageKey: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(pageKey.toByteArray())
            .joinToString("") { "%02x".format(it) }
            .take(32)

    fun listCachedVariantsForPage(pageKey: String): List<CachedPageVariant> {
        val hashName = "${pageHash(pageKey)}.png"
        val dirs = cacheRoot.listFiles { f -> f.isDirectory }.orEmpty()
        return dirs.mapNotNull { dir ->
            val file = File(dir, hashName)
            if (!file.exists() || file.length() <= 0L) return@mapNotNull null
            val dirName = dir.name
            val spec = modelManager.availableModels
                .sortedByDescending { it.id.length }
                .firstOrNull { dirName.startsWith(it.id + "_") }
            val modelId = spec?.id ?: dirName
            val modelName = spec?.name ?: modelId
            val rest = spec?.let { dirName.removePrefix(it.id + "_") }.orEmpty()
            val preset = ColorizationContentPreset.entries.firstOrNull { rest.startsWith(it.name + "_") }
            val afterPreset = preset?.let { rest.removePrefix(it.name + "_") } ?: rest
            val style = ColorizationStyle.entries.firstOrNull { afterPreset.startsWith(it.name) }
            CachedPageVariant(
                dirKey = dirName,
                modelId = modelId,
                modelName = modelName,
                presetName = preset?.label ?: "Standard",
                styleName = style?.label ?: afterPreset.substringBeforeLast("_").ifBlank { "Custom" },
                file = file
            )
        }.sortedByDescending { it.file.lastModified() }
    }

    fun saveImageFileAs(sourceFile: File, targetFile: File): File {
        targetFile.parentFile?.mkdirs()
        val ext = targetFile.extension.lowercase()
        if (ext == "jpg" || ext == "jpeg") {
            val img = ImageIO.read(sourceFile) ?: error("Unable to decode image ${sourceFile.name}")
            val rgb = java.awt.image.BufferedImage(img.width, img.height, java.awt.image.BufferedImage.TYPE_INT_RGB).apply {
                val g = createGraphics()
                g.drawImage(img, 0, 0, null)
                g.dispose()
            }
            ImageIO.write(rgb, "jpg", targetFile)
        } else {
            sourceFile.copyTo(targetFile, overwrite = true)
        }
        return targetFile
    }

    fun getCachedColorizedFile(
        pageUrl: String,
        settings: ColorizationSettings,
        sourceVariant: String = SOURCE_ORIGINAL
    ): File? {
        val out = cacheFileFor(pageUrl, styleKey(settings, sourceVariant))
        return out.takeIf { it.exists() && it.length() > 0L }
    }

    fun removeCachedColorizedPage(
        pageUrl: String,
        settings: ColorizationSettings,
        sourceVariant: String = SOURCE_ORIGINAL
    ) {
        cacheFileFor(pageUrl, styleKey(settings, sourceVariant)).delete()
    }

    fun clearAllCache() {
        cacheRoot.deleteRecursively()
        cacheRoot.mkdirs()
    }

    fun cacheSizeBytes(): Long =
        cacheRoot.walkTopDown().filter { it.isFile }.sumOf { it.length() }

    suspend fun inspectActiveModel(modelId: String): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val spec = modelManager.getSpec(modelId)
            require(modelManager.isModelReady(spec.id)) { "Model '${spec.name}' is not downloaded." }
            val engine = OnnxRuntimeLoader.getOrInstallColorizationEngine().getOrThrow()
            engine.inspectModelSummary(modelManager.modelFile(spec))
        }
    }

    suspend fun colorizePage(
        pageKey: String,
        imageBytes: ByteArray,
        settings: ColorizationSettings,
        forceReprocess: Boolean = false,
        chapterId: Long = 0L,
        pageIndex: Int = -1,
        sourceVariant: String = SOURCE_ORIGINAL
    ): Result<ColorizationResult> = withContext(Dispatchers.IO) {
        val totalT0Ns = System.nanoTime()
        runCatching {
            val spec = modelManager.getSpec(settings.activeModelId)
            val cacheDirKey = styleKey(settings, sourceVariant)
            val cached = cacheFileFor(pageKey, cacheDirKey)
            val decT0Ns = System.nanoTime()
            val rawImg = OnnxPanelDetector.decodeImage(imageBytes)
                ?: error("Unable to decode manga page image")
            val decodeMs = (System.nanoTime() - decT0Ns) / 1_000_000.0
            val sourceImg = if (settings.descreenBeforeColorize) {
                com.margacis2.kotatsu.ai.enhancement.HalftoneDescreener.descreenBufferedImage(rawImg)
            } else {
                rawImg
            }
            val pageAnalysis = ColorizationImageProcessor.analyzeSourcePage(sourceImg)

            if (!forceReprocess && cached.exists() && cached.length() > 0L) {
                val cachedImg = ImageIO.read(cached)
                if (cachedImg != null) {
                    runCatching { cached.setLastModified(System.currentTimeMillis()) }
                    val diag = ColorizationImageProcessor.computeDiagnostics(
                        original = sourceImg,
                        generated = cachedImg,
                        modelName = spec.name,
                        styleName = settings.style.label,
                        presetName = settings.resolvedPreset().label,
                        executionProvider = if (pageAnalysis.isBlankOrUniform) "Blank Page (Preserved)" else "Cached",
                        processedW = cachedImg.width,
                        processedH = cachedImg.height,
                        inputShape = longArrayOf(),
                        outputShape = longArrayOf(),
                        inferenceMs = 0L
                    )
                    _lastDiagnostics.value = diag
                    if (chapterId != 0L && pageIndex >= 0) {
                        recordChapterPageMapping(cacheRoot, chapterId, pageIndex, cached, spec.name, settings.resolvedPreset().label, settings.style.label)
                    }
                    return@runCatching ColorizationResult(cached, diag)
                }
            }

            if (pageAnalysis.isBlankOrUniform) {
                // Blank white/uniform divider pages contain no artwork to colorize; preserve cleanly so batch coloring continues seamlessly
                val diag = ColorizationImageProcessor.computeDiagnostics(
                    original = sourceImg,
                    generated = sourceImg,
                    modelName = spec.name,
                    styleName = settings.style.label,
                    presetName = settings.resolvedPreset().label,
                    executionProvider = "Blank Page (Preserved)",
                    processedW = sourceImg.width,
                    processedH = sourceImg.height,
                    inputShape = longArrayOf(),
                    outputShape = longArrayOf(),
                    inferenceMs = 0L
                )
                _lastDiagnostics.value = diag
                cached.parentFile?.mkdirs()
                val tmp = File(cached.parentFile, "${cached.name}.tmp")
                ImageIO.write(sourceImg, "png", tmp)
                if (cached.exists()) cached.delete()
                if (!tmp.renameTo(cached)) {
                    tmp.copyTo(cached, overwrite = true)
                    tmp.delete()
                }
                if (chapterId != 0L && pageIndex >= 0) {
                    recordChapterPageMapping(cacheRoot, chapterId, pageIndex, cached, spec.name, settings.resolvedPreset().label, settings.style.label)
                }
                return@runCatching ColorizationResult(cached, diag)
            }

            require(modelManager.isModelReady(spec.id)) {
                "Colorization model '${spec.name}' is not downloaded yet."
            }

            val engine = OnnxRuntimeLoader.getOrInstallColorizationEngine().getOrThrow()
            val modelFile = modelManager.modelFile(spec)

            inferenceSemaphore.withPermit {
                ensureActive()
                val refColors = settings.referenceImagePath
                    .takeIf { it.isNotBlank() }
                    ?.let { ColorizationImageProcessor.extractReferenceColors(File(it)) }
                    .orEmpty()

                val prepT0Ns = System.nanoTime()
                val longSide = settings.longSideResolution.coerceIn(384, 768)
                val resolvedPreset = settings.resolvedPreset()
                val prepared = ColorizationImageProcessor.prepareFullPageInputs(
                    source = sourceImg,
                    spec = spec,
                    longSide = longSide,
                    style = settings.style,
                    customPalette = settings.customPalette,
                    referenceColors = refColors,
                    preset = resolvedPreset
                )
                val prepMs = (System.nanoTime() - prepT0Ns) / 1_000_000.0

                val t0 = System.currentTimeMillis()
                val (outputArr, outShape) = when (spec.adapterType) {
                    ColorizationAdapterType.COLORUNET_REF_GUIDED -> {
                        val refFile = settings.referenceImagePath.takeIf { it.isNotBlank() }?.let { File(it) }?.takeIf { it.exists() }
                        val refTensor = refFile?.let { ColorizationImageProcessor.prepareColorUNetReferenceTensor(it) }
                        val refKey = refFile?.let { "${it.absolutePath}:${it.lastModified()}" } ?: "null"
                        val smallBuf = prepared.smallTensor ?: error("Missing small tensor for ColorUNet-Ref")
                        engine.runColorUNetReferenceInference(
                            modelDir = modelManager.modelDir(spec),
                            grayBuffer = prepared.mainTensor,
                            grayShape = prepared.mainShape,
                            smallBuffer = smallBuf,
                            refRgbTensor = refTensor,
                            refKey = refKey,
                            cpuThreads = settings.cpuThreads,
                            preferDirectMl = settings.preferGpuDirectMl
                        )
                    }
                    ColorizationAdapterType.MANGA_LIGHT_V6_SAM -> {
                        val dir = modelManager.modelDir(spec)
                        val samEncoder = File(dir, "manga-light-v6-sam-encoder.onnx")
                        val samRgb = ColorizationImageProcessor.prepareMangaLightSamInput(sourceImg)
                        engine.runMangaLightV6WithSamInference(
                            samEncoderFile = samEncoder,
                            generatorFile = modelFile,
                            lBwBuffer = prepared.mainTensor,
                            lBwShape = prepared.mainShape,
                            samRgbTensor = samRgb,
                            cpuThreads = settings.cpuThreads,
                            preferDirectMl = settings.preferGpuDirectMl
                        )
                    }
                    ColorizationAdapterType.SANA_DIFFUSION_INT8 -> {
                        val tagIds = ColorizationImageProcessor.sanaTagIdsFor(
                            style = settings.style,
                            preset = resolvedPreset,
                            custom = settings.customPalette
                        )
                        val seed = (pageKey.hashCode().toLong() and 0x7FFFFFFFL)
                        val job = currentCoroutineContext()[Job]
                        engine.runSanaDiffusionInference(
                            modelDir = modelManager.modelDir(spec),
                            bwTensor = prepared.mainTensor,
                            bwShape = prepared.mainShape,
                            condTagIds = tagIds,
                            seed = seed,
                            steps = 20,
                            cfgScale = 2.0f,
                            stepCacheThreshold = 0.15f,
                            cpuThreads = settings.cpuThreads,
                            preferDirectMl = false,
                            isCancelled = { job?.isActive == false }
                        )
                    }
                    else -> {
                        engine.runInference(
                            modelFile = modelFile,
                            inputName = spec.inputName,
                            outputName = spec.outputName,
                            inputBuffer = prepared.mainTensor,
                            inputShape = prepared.mainShape,
                            smallBuffer = prepared.smallTensor,
                            cpuThreads = settings.cpuThreads,
                            preferDirectMl = settings.preferGpuDirectMl
                        )
                    }
                }
                val inferenceMs = System.currentTimeMillis() - t0

                val postT0Ns = System.nanoTime()
                val colorizedImg = ColorizationImageProcessor.decodeAndRestoreInk(
                    output = outputArr,
                    prepared = prepared,
                    spec = spec,
                    original = sourceImg,
                    preserveLineArt = settings.preserveLineArt,
                    style = settings.style,
                    customPalette = settings.customPalette,
                    preset = resolvedPreset
                )

                val diag = ColorizationImageProcessor.computeDiagnostics(
                    original = sourceImg,
                    generated = colorizedImg,
                    modelName = spec.name,
                    styleName = settings.style.label,
                    presetName = resolvedPreset.label,
                    executionProvider = engine.activeExecutionProvider(),
                    processedW = prepared.contentW,
                    processedH = prepared.contentH,
                    inputShape = prepared.mainShape,
                    outputShape = outShape,
                    inferenceMs = inferenceMs
                )
                val postMs = (System.nanoTime() - postT0Ns) / 1_000_000.0
                _lastDiagnostics.value = diag

                // Never display false success if a non-blank grayscale artwork produces no meaningful color change
                val outputImg = if (!pageAnalysis.isAlreadyColored && diag.coloredPixelPercent < 0.5f && diag.changedPixelPercent < 1.0f) {
                    error(
                        "No meaningful color change detected (${String.format("%.2f", diag.coloredPixelPercent)}% colored). " +
                            "Try another model or style."
                    )
                } else if (pageAnalysis.isAlreadyColored && diag.changedPixelPercent < 1.0f) {
                    sourceImg
                } else {
                    colorizedImg
                }

                val encT0Ns = System.nanoTime()
                cached.parentFile?.mkdirs()
                val tmp = File(cached.parentFile, "${cached.name}.tmp")
                ImageIO.write(outputImg, "png", tmp)
                if (cached.exists()) cached.delete()
                if (!tmp.renameTo(cached)) {
                    tmp.copyTo(cached, overwrite = true)
                    tmp.delete()
                }
                val encodeMs = (System.nanoTime() - encT0Ns) / 1_000_000.0
                if (chapterId != 0L && pageIndex >= 0) {
                    recordChapterPageMapping(cacheRoot, chapterId, pageIndex, cached, spec.name, resolvedPreset.label, settings.style.label)
                }
                val (initMs, pureInferMs) = engine.lastStageTimings()
                val stageProfile = com.margacis2.kotatsu.companion.core.AiPipelineStageProfile(
                    kind = "COLORIZE",
                    platform = "DESKTOP",
                    modelId = spec.id,
                    modelVersion = spec.expectedSizeBytes.toString(),
                    executionProvider = engine.activeExecutionProvider(),
                    inputDimensions = "${sourceImg.width}x${sourceImg.height}->${prepared.paddedW}x${prepared.paddedH}",
                    batchSize = 1,
                    cpuThreads = settings.cpuThreads,
                    modelInitMs = initMs,
                    decodeMs = decodeMs,
                    preprocessMs = prepMs,
                    colorInferMs = if (pureInferMs > 0.0) pureInferMs else inferenceMs.toDouble(),
                    colorPostMs = postMs,
                    encodingMs = encodeMs,
                    inferenceTotalMs = if (pureInferMs > 0.0) pureInferMs else inferenceMs.toDouble(),
                    totalMs = (System.nanoTime() - totalT0Ns) / 1_000_000.0,
                    heapUsedMb = com.margacis2.kotatsu.companion.core.PerformanceBenchmarkRunner.currentUsedHeapMb()
                )
                _lastStageProfile.value = stageProfile
                println(stageProfile.formatStructuredLog())
                ColorizationResult(cached, diag)
            }
        }
    }

    fun startChapterColorization(
        chapterId: Long,
        pages: List<Pair<String, suspend () -> ByteArray>>,
        settings: ColorizationSettings,
        onPageReady: (String, File) -> Unit = { _, _ -> }
    ) {
        if (pages.isEmpty()) return
        activeChapterJobs[chapterId]?.cancel()
        _chapterProgress.value = _chapterProgress.value + (
            chapterId to ChapterColorizationProgress(0, pages.size, isRunning = true)
        )

        activeChapterJobs[chapterId] = scope.launch {
            var skippedPages = 0
            var lastSkipReason: String? = null
            var lastMs = 0L
            try {
                pages.forEachIndexed { idx, (pageKey, loader) ->
                    ensureActive()
                    val existing = getCachedColorizedFile(pageKey, settings)
                    if (existing != null) {
                        recordChapterPageMapping(
                            cacheRoot,
                            chapterId,
                            idx,
                            existing,
                            modelManager.getSpec(settings.activeModelId).name,
                            settings.resolvedPreset().label,
                            settings.style.label
                        )
                        onPageReady(pageKey, existing)
                    } else {
                        try {
                            val bytes = loader()
                            val res = colorizePage(pageKey, bytes, settings, chapterId = chapterId, pageIndex = idx)
                            res.onSuccess { cr ->
                                lastMs = cr.diagnostics.inferenceMs
                                onPageReady(pageKey, cr.outputFile)
                            }.onFailure { err ->
                                if (err is CancellationException) throw err
                                skippedPages++
                                lastSkipReason = "Page ${idx + 1}: ${err.message?.takeIf { it.isNotBlank() } ?: err.javaClass.simpleName}"
                                System.err.println("[ColorizationService] Skipping $lastSkipReason")
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Throwable) {
                            skippedPages++
                            lastSkipReason = "Page ${idx + 1}: ${e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName}"
                            System.err.println("[ColorizationService] Skipping $lastSkipReason")
                        }
                    }
                    _chapterProgress.value = _chapterProgress.value + (
                        chapterId to ChapterColorizationProgress(idx + 1, pages.size, isRunning = true, lastInferenceMs = lastMs)
                    )
                }
                val summaryErr = when {
                    skippedPages >= pages.size -> lastSkipReason ?: "No pages could be colorized"
                    skippedPages > 0 -> "Skipped $skippedPages page(s): ${lastSkipReason.orEmpty()}"
                    else -> null
                }
                _chapterProgress.value = _chapterProgress.value + (
                    chapterId to ChapterColorizationProgress(
                        completedPages = pages.size,
                        totalPages = pages.size,
                        isRunning = false,
                        lastInferenceMs = lastMs,
                        errorMessage = summaryErr
                    )
                )
            } catch (e: CancellationException) {
                _chapterProgress.value = _chapterProgress.value - chapterId
                throw e
            } catch (e: Exception) {
                _chapterProgress.value = _chapterProgress.value + (
                    chapterId to ChapterColorizationProgress(
                        completedPages = _chapterProgress.value[chapterId]?.completedPages ?: 0,
                        totalPages = pages.size,
                        isRunning = false,
                        errorMessage = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
                    )
                )
            } finally {
                activeChapterJobs.remove(chapterId)
            }
        }
    }

    fun cancelChapterColorization(chapterId: Long) {
        activeChapterJobs[chapterId]?.cancel()
        activeChapterJobs.remove(chapterId)
        _chapterProgress.value = _chapterProgress.value - chapterId
    }

    fun exportColorizedChapterAsCbz(
        chapterId: Long,
        mangaTitle: String,
        chapterTitle: String,
        chapterNumber: Float,
        sourceName: String,
        pages: List<Pair<String, suspend () -> ByteArray>>,
        settings: ColorizationSettings,
        targetCbzFile: File,
        colorizeMissingPages: Boolean = true,
        onPageColorized: (String, File) -> Unit = { _, _ -> },
        onCompleted: (File) -> Unit = {}
    ) {
        if (pages.isEmpty()) return
        activeCbzJobs[chapterId]?.cancel()
        _cbzExportProgress.value = _cbzExportProgress.value + (
            chapterId to ChapterCbzExportProgress(0, pages.size, "Preparing export...", isRunning = true)
        )

        activeCbzJobs[chapterId] = scope.launch {
            val tmpFile = File(targetCbzFile.parentFile ?: cacheRoot, "${targetCbzFile.name}.tmp")
            try {
                targetCbzFile.parentFile?.mkdirs()
                val spec = modelManager.getSpec(settings.activeModelId)
                val resolvedFiles = ArrayList<File?>(pages.size)
                val fallbackBytes = HashMap<Int, ByteArray>()

                pages.forEachIndexed { idx, (pageKey, loader) ->
                    ensureActive()
                    val cached = getCachedColorizedFile(pageKey, settings)
                    if (cached != null) {
                        resolvedFiles.add(cached)
                        _cbzExportProgress.value = _cbzExportProgress.value + (
                            chapterId to ChapterCbzExportProgress(
                                completedPages = idx + 1,
                                totalPages = pages.size,
                                phase = "Using cached page ${idx + 1}/${pages.size}",
                                isRunning = true
                            )
                        )
                    } else if (colorizeMissingPages && modelManager.isModelReady(spec.id)) {
                        _cbzExportProgress.value = _cbzExportProgress.value + (
                            chapterId to ChapterCbzExportProgress(
                                completedPages = idx,
                                totalPages = pages.size,
                                phase = "Colorizing page ${idx + 1}/${pages.size} (${spec.name})...",
                                isRunning = true
                            )
                        )
                        val bytes = loader()
                        val res = colorizePage(pageKey, bytes, settings)
                        val outFile = res.getOrNull()?.outputFile
                        if (outFile != null) {
                            resolvedFiles.add(outFile)
                            onPageColorized(pageKey, outFile)
                            _cbzExportProgress.value = _cbzExportProgress.value + (
                                chapterId to ChapterCbzExportProgress(
                                    completedPages = idx + 1,
                                    totalPages = pages.size,
                                    phase = "Colorized page ${idx + 1}/${pages.size}",
                                    isRunning = true
                                )
                            )
                        } else {
                            val err = res.exceptionOrNull()
                            if (err is CancellationException) throw err
                            resolvedFiles.add(null)
                            fallbackBytes[idx] = bytes
                            _cbzExportProgress.value = _cbzExportProgress.value + (
                                chapterId to ChapterCbzExportProgress(
                                    completedPages = idx + 1,
                                    totalPages = pages.size,
                                    phase = "Preserved original page ${idx + 1}/${pages.size}",
                                    isRunning = true
                                )
                            )
                        }
                    } else {
                        val anyCached = listCachedVariantsForPage(pageKey).firstOrNull()?.file
                        resolvedFiles.add(anyCached)
                        if (anyCached == null) {
                            fallbackBytes[idx] = loader()
                        }
                        _cbzExportProgress.value = _cbzExportProgress.value + (
                            chapterId to ChapterCbzExportProgress(
                                completedPages = idx + 1,
                                totalPages = pages.size,
                                phase = "Prepared page ${idx + 1}/${pages.size}",
                                isRunning = true
                            )
                        )
                    }
                }

                ensureActive()
                _cbzExportProgress.value = _cbzExportProgress.value + (
                    chapterId to ChapterCbzExportProgress(pages.size, pages.size, "Writing CBZ archive...", isRunning = true)
                )

                fun escapeXml(s: String): String =
                    s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

                ZipOutputStream(BufferedOutputStream(FileOutputStream(tmpFile))).use { zos ->
                    val comicInfo = buildString {
                        appendLine("<?xml version=\"1.0\" encoding=\"utf-8\"?>")
                        appendLine("<ComicInfo>")
                        appendLine("  <Series>${escapeXml(mangaTitle)}</Series>")
                        appendLine("  <Title>${escapeXml(chapterTitle)}</Title>")
                        if (chapterNumber >= 0f) appendLine("  <Number>$chapterNumber</Number>")
                        appendLine("  <PageCount>${pages.size}</PageCount>")
                        appendLine("  <Notes>Colorized in Kotatsu-Redo (Fork) using ${escapeXml(spec.name)} (${escapeXml(settings.resolvedPreset().label)} / ${escapeXml(settings.style.label)})</Notes>")
                        appendLine("  <Web>${escapeXml(sourceName)}</Web>")
                        appendLine("</ComicInfo>")
                    }
                    zos.putNextEntry(ZipEntry("ComicInfo.xml"))
                    zos.write(comicInfo.toByteArray(Charsets.UTF_8))
                    zos.closeEntry()

                    pages.indices.forEach { idx ->
                        val padded = (idx + 1).toString().padStart(4, '0')
                        val f = resolvedFiles[idx]
                        val fallback = fallbackBytes[idx]
                        if (f != null && f.exists()) {
                            zos.putNextEntry(ZipEntry("$padded.png"))
                            f.inputStream().use { it.copyTo(zos) }
                            zos.closeEntry()
                        } else if (fallback != null) {
                            zos.putNextEntry(ZipEntry("$padded.jpg"))
                            zos.write(fallback)
                            zos.closeEntry()
                        }
                    }
                }

                if (targetCbzFile.exists()) targetCbzFile.delete()
                if (!tmpFile.renameTo(targetCbzFile)) {
                    tmpFile.copyTo(targetCbzFile, overwrite = true)
                    tmpFile.delete()
                }
                _cbzExportProgress.value = _cbzExportProgress.value + (
                    chapterId to ChapterCbzExportProgress(
                        completedPages = pages.size,
                        totalPages = pages.size,
                        phase = "Exported ${pages.size} pages",
                        isRunning = false,
                        outputFile = targetCbzFile
                    )
                )
                onCompleted(targetCbzFile)
            } catch (e: CancellationException) {
                tmpFile.delete()
                _cbzExportProgress.value = _cbzExportProgress.value - chapterId
                throw e
            } catch (e: Exception) {
                tmpFile.delete()
                _cbzExportProgress.value = _cbzExportProgress.value + (
                    chapterId to ChapterCbzExportProgress(
                        completedPages = 0,
                        totalPages = pages.size,
                        phase = "Export failed",
                        isRunning = false,
                        errorMessage = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
                    )
                )
            } finally {
                activeCbzJobs.remove(chapterId)
            }
        }
    }

    fun cancelChapterCbzExport(chapterId: Long) {
        activeCbzJobs[chapterId]?.cancel()
        activeCbzJobs.remove(chapterId)
        _cbzExportProgress.value = _cbzExportProgress.value - chapterId
    }

    private fun cacheFileFor(pageKey: String, cacheDirKey: String): File {
        val hash = pageHash(pageKey)
        return File(File(cacheRoot, cacheDirKey), "$hash.png")
    }

    data class ChapterColorizedBundle(
        val filesByPageIndex: Map<Int, File>,
        val modelName: String = "",
        val presetName: String = "",
        val styleName: String = ""
    )

    companion object {
        const val SOURCE_ORIGINAL = "ORIGINAL"
        const val SOURCE_TRANSLATED = "TRANSLATED"
        private val indexMutex = Any()

        private fun hashKey(pageKey: String): String =
            MessageDigest.getInstance("SHA-256")
                .digest(pageKey.toByteArray())
                .joinToString("") { "%02x".format(it) }
                .take(32)

        fun recordChapterPageMapping(
            cacheRoot: File,
            chapterId: Long,
            pageIndex: Int,
            outputFile: File,
            modelName: String,
            presetName: String,
            styleName: String
        ) {
            if (chapterId == 0L || pageIndex < 0 || !outputFile.exists()) return
            synchronized(indexMutex) {
                val idxDir = File(cacheRoot, "_chapters").apply { mkdirs() }
                val idxFile = File(idxDir, "$chapterId.tsv")
                val entries = LinkedHashMap<Int, String>()
                if (idxFile.exists()) {
                    runCatching {
                        idxFile.readLines().forEach { line ->
                            val p = line.split('\t')
                            val idx = p.getOrNull(0)?.toIntOrNull()
                            if (idx != null) entries[idx] = line
                        }
                    }
                }
                val cleanModel = modelName.replace('\t', ' ').replace('\n', ' ')
                val cleanPreset = presetName.replace('\t', ' ').replace('\n', ' ')
                val cleanStyle = styleName.replace('\t', ' ').replace('\n', ' ')
                entries[pageIndex] = "$pageIndex\t${outputFile.absolutePath}\t$cleanModel\t$cleanPreset\t$cleanStyle"
                val content = entries.entries.sortedBy { it.key }.joinToString("\n") { it.value }
                idxFile.writeText(content)
            }
        }

        fun resolveCachedPagesForChapter(
            appRootDir: File,
            chapterId: Long,
            sourceName: String = "",
            localPageFiles: List<File> = emptyList()
        ): ChapterColorizedBundle {
            val cacheRoot = File(appRootDir, "colorization_cache")
            if (!cacheRoot.exists()) return ChapterColorizedBundle(emptyMap())
            val map = LinkedHashMap<Int, File>()
            var modelName = ""
            var presetName = ""
            var styleName = ""

            // 1. Check explicit chapter-page TSV index (works for both online & offline PC colorized chapters)
            val idxFile = File(cacheRoot, "_chapters/$chapterId.tsv")
            if (idxFile.exists()) {
                synchronized(indexMutex) {
                    runCatching {
                        idxFile.readLines().forEach { line ->
                            val parts = line.split('\t')
                            val pIdx = parts.getOrNull(0)?.toIntOrNull() ?: return@forEach
                            val f = parts.getOrNull(1)?.let(::File) ?: return@forEach
                            if (f.exists() && f.isFile && f.length() > 128L) {
                                map[pIdx] = f
                                if (modelName.isBlank()) modelName = parts.getOrNull(2).orEmpty()
                                if (presetName.isBlank()) presetName = parts.getOrNull(3).orEmpty()
                                if (styleName.isBlank()) styleName = parts.getOrNull(4).orEmpty()
                            }
                        }
                    }
                }
            }

            // 2. Fallback scan of cacheRoot using local Desktop Reader pageCacheKey formula
            if (localPageFiles.isNotEmpty() && sourceName.isNotBlank()) {
                val styleDirs = cacheRoot.listFiles { f -> f.isDirectory && !f.name.startsWith("_") }
                    ?.sortedByDescending { it.lastModified() }
                    .orEmpty()
                localPageFiles.forEachIndexed { idx, pageFile ->
                    if (map.containsKey(idx)) return@forEachIndexed
                    val pageKey = "${sourceName}:${chapterId}:${chapterId * 10_000L + idx}:${pageFile.toURI()}"
                    val fileName = "${hashKey(pageKey)}.png"
                    val hit = styleDirs.firstNotNullOfOrNull { dir ->
                        File(dir, fileName).takeIf { it.exists() && it.length() > 128L }
                    }
                    if (hit != null) {
                        map[idx] = hit
                    }
                }
            }
            return ChapterColorizedBundle(
                filesByPageIndex = map,
                modelName = modelName,
                presetName = presetName,
                styleName = styleName
            )
        }
    }
}
