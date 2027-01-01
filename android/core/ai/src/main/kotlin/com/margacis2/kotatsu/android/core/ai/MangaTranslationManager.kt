package com.margacis2.kotatsu.android.core.ai

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import android.util.Log
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.margacis2.kotatsu.android.core.common.AndroidAiPerformanceProfile
import com.margacis2.kotatsu.android.core.common.AndroidChapterEntity
import com.margacis2.kotatsu.android.core.common.AndroidPcAiOffloadMode
import com.margacis2.kotatsu.android.core.common.AndroidReadingDirection
import com.margacis2.kotatsu.android.core.common.AndroidSettings
import com.margacis2.kotatsu.android.core.common.AndroidTranslatedPageRecord
import com.margacis2.kotatsu.android.core.common.AndroidTranslationMode
import com.margacis2.kotatsu.android.core.common.AndroidTranslationStage
import com.margacis2.kotatsu.android.core.database.KotatsuAndroidDatabase
import com.margacis2.kotatsu.android.core.network.AndroidNetworkStack
import com.margacis2.kotatsu.android.core.sync.CompanionApiClient
import com.margacis2.kotatsu.companion.core.translation.PcTranslatePageRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

enum class PageProcessingStage(val label: String) {
    ORIGINAL("Original"),
    COLORIZED("Colorized"),
    TRANSLATED("Translated"),
    TRANSLATED_AND_COLORIZED("Translated + Colorized")
}

/**
 * Coordinates the modular Hybrid AI Manga Translation pipeline:
 * Detect Text Regions -> OCR -> Language Detection & Cleanup -> Translate (Offline/Hybrid/Online/PC)
 * -> Surgical LaMa Inpainting -> Typeset English -> Persistent Multi-Stage Cache.
 */
class MangaTranslationManager(
    private val context: Context,
    private val db: KotatsuAndroidDatabase
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val modelManager = TranslationModelManager.getInstance(context)
    val textDetector = OnnxTextDetector(modelManager)
    val ocrEngine = OnnxOcrEngine(modelManager, textDetector)
    val opusTranslator = OpusMtOnnxTranslator(modelManager)
    val onlineTranslator = OnlineApiTranslator(db)
    val pcClient = PcServerTranslationClient(db)
    private val companionApi by lazy {
        CompanionApiClient.getInstance(
            context.applicationContext,
            db,
            AndroidNetworkStack.getInstance(context.applicationContext, db)
        )
    }
    val translatorRouter: TranslatorEngine = HybridTranslatorRouter(opusTranslator, onlineTranslator, pcClient)
    val inpainter: InpainterEngine = MangaInpainter(modelManager)
    val typesetter: TypesetterEngine = MangaTypesetter()

    private val cacheRoot = File(db.appFilesDir, "translation/cache").apply { mkdirs() }
    private val epochCounter = AtomicLong(0L)

    @Volatile
    private var chapterAccessorFactory: (suspend (AndroidChapterEntity) -> Result<AndroidColorizationManager.ChapterPageAccessor>)? = null

    fun setChapterAccessorFactory(factory: suspend (AndroidChapterEntity) -> Result<AndroidColorizationManager.ChapterPageAccessor>) {
        chapterAccessorFactory = factory
    }

    private val inFlightDeduplicator = InFlightDeduplicator<String, Result<PageTranslationUiState>>()
    private val compositeDeduplicator = InFlightDeduplicator<String, Result<File>>()
    private val pauseChapterFlags = ConcurrentHashMap.newKeySet<Long>()
    private val cancelChapterFlags = ConcurrentHashMap.newKeySet<Long>()
    private val failedPagesByChapter = ConcurrentHashMap<Long, MutableSet<Int>>()
    private val chapterCoroutines = ConcurrentHashMap<Long, Job>()
    private val pipelineMutex = Mutex()

    private val _pageStates = MutableStateFlow<Map<String, PageTranslationUiState>>(emptyMap())
    val pageStates: StateFlow<Map<String, PageTranslationUiState>> = _pageStates.asStateFlow()

    private val _chapterProgress = MutableStateFlow<Map<Long, ChapterTranslationProgress>>(emptyMap())
    val chapterProgress: StateFlow<Map<Long, ChapterTranslationProgress>> = _chapterProgress.asStateFlow()

    private val _completionEpoch = MutableStateFlow(0L)
    val completionEpoch: StateFlow<Long> = _completionEpoch.asStateFlow()

    private val _pcCapabilities = MutableStateFlow<com.margacis2.kotatsu.companion.core.PcAiCapabilitiesDto?>(null)
    val pcCapabilities: StateFlow<com.margacis2.kotatsu.companion.core.PcAiCapabilitiesDto?> = _pcCapabilities.asStateFlow()

    private val _pcConnected = MutableStateFlow(false)
    val pcConnected: StateFlow<Boolean> = _pcConnected.asStateFlow()

    private val _pcStatusError = MutableStateFlow<String?>(null)
    val pcStatusError: StateFlow<String?> = _pcStatusError.asStateFlow()

    private val _activePcJobStatus = MutableStateFlow<com.margacis2.kotatsu.companion.core.PcRemoteAiJobStatusDto?>(null)
    val activePcJobStatus: StateFlow<com.margacis2.kotatsu.companion.core.PcRemoteAiJobStatusDto?> = _activePcJobStatus.asStateFlow()

    @Volatile
    private var lastPcCapCheckedAtMs: Long = 0L

    suspend fun refreshPcCapabilities(force: Boolean = false): com.margacis2.kotatsu.companion.core.PcAiCapabilitiesDto? {
        val activePc = db.pairedPcs.value.firstOrNull { it.isActive }
        if (activePc == null) {
            _pcConnected.value = false
            _pcCapabilities.value = null
            _pcStatusError.value = "No paired Windows PC connected"
            return null
        }
        val now = System.currentTimeMillis()
        if (!force && now - lastPcCapCheckedAtMs < 5000L && _pcCapabilities.value != null) {
            return _pcCapabilities.value
        }
        val res = companionApi.fetchPcAiCapabilities(activePc)
        lastPcCapCheckedAtMs = System.currentTimeMillis()
        return res.onSuccess { cap ->
            _pcCapabilities.value = cap
            _pcConnected.value = true
            _pcStatusError.value = null
        }.onFailure { err ->
            _pcConnected.value = false
            _pcStatusError.value = err.message ?: "PC unreachable"
        }.getOrNull()
    }

    suspend fun cancelActivePcJob() {
        val activePc = db.pairedPcs.value.firstOrNull { it.isActive } ?: return
        val jobId = _activePcJobStatus.value?.jobId?.takeIf { it.isNotBlank() } ?: return
        companionApi.cancelAiJob(activePc, jobId)
        _activePcJobStatus.value = _activePcJobStatus.value?.copy(state = "CANCELLED", stage = "Cancelled")
    }

    private fun updatePageState(pageKey: String, state: PageTranslationUiState) {
        _pageStates.value = _pageStates.value.toMutableMap().apply { put(pageKey, state) }
    }

    private fun updateChapterProgress(chapterId: Long, prog: ChapterTranslationProgress) {
        _chapterProgress.value = _chapterProgress.value.toMutableMap().apply { put(chapterId, prog) }
    }

    fun releaseIdleMemory() {
        textDetector.closeSessions()
        ocrEngine.closeSessions()
        translatorRouter.closeSessions()
        inpainter.closeSessions()
    }

    fun resolveCachedPageState(
        pageKey: String,
        identity: TranslationTaskIdentity
    ): PageTranslationUiState? {
        val dbRec = db.translatedPages.value[pageKey]
        if (dbRec != null &&
            dbRec.contentSha256.equals(identity.contentSha256, ignoreCase = true) &&
            dbRec.ocrModelId == identity.ocrModelId &&
            dbRec.targetLanguage == identity.targetLang
        ) {
            val metaFile = File(dbRec.metadataJsonPath)
            val meta = if (metaFile.exists()) {
                runCatching { json.decodeFromString<PageTranslationMetadata>(metaFile.readText()) }.getOrNull()
            } else null
            val outPath = dbRec.translatedPath.takeIf { it.isNotBlank() && File(it).let { f -> f.exists() && f.length() > 128L } }
            if (meta != null && (outPath != null || !meta.inpaintingApplied)) {
                return PageTranslationUiState(
                    pageKey = pageKey,
                    stage = AndroidTranslationStage.COMPLETED,
                    isRunning = false,
                    statusDetail = if (outPath != null) "Cached (${meta.detectedLanguage.uppercase()} -> EN)" else meta.inpaintingFallbackNote.orEmpty(),
                    metadata = meta,
                    translatedImagePath = outPath
                )
            }
        }
        val finalDir = pageCacheDir(identity)
        val metaFile = File(finalDir, "page.json")
        if (metaFile.exists()) {
            val meta = runCatching { json.decodeFromString<PageTranslationMetadata>(metaFile.readText()) }.getOrNull()
            val outFile = File(finalDir, "translated.png").takeIf { it.exists() && it.length() > 128L }
            if (meta != null && meta.contentSha256.equals(identity.contentSha256, ignoreCase = true)) {
                return PageTranslationUiState(
                    pageKey = pageKey,
                    stage = AndroidTranslationStage.COMPLETED,
                    isRunning = false,
                    statusDetail = "Cached (${meta.detectedLanguage.uppercase()} -> EN)",
                    metadata = meta,
                    translatedImagePath = outFile?.absolutePath
                )
            }
        }
        return null
    }

    fun resolveBestTranslatedFile(
        pageKey: String,
        identity: TranslationTaskIdentity? = null
    ): File? {
        val dbRec = db.translatedPages.value[pageKey]
        if (dbRec != null && dbRec.translatedPath.isNotBlank()) {
            val f = File(dbRec.translatedPath)
            if (isValidImageFile(f)) return f
        }
        if (identity != null) {
            val f = File(pageCacheDir(identity), "translated.png")
            if (isValidImageFile(f)) return f
        }
        return null
    }

    /**
     * Returns the clean text-erased (LaMa-inpainted) artwork file for a translated page if present.
     * Colorizing this intermediate artwork and compositing English dialogue on top keeps translated
     * letters razor-sharp and never recolored or distorted by the colorization model.
     */
    fun resolveInpaintedArtworkFile(pageKey: String): File? {
        val dbRec = db.translatedPages.value[pageKey]
        if (dbRec != null && dbRec.inpaintedPath.isNotBlank()) {
            val f = File(dbRec.inpaintedPath)
            if (isValidImageFile(f)) return f
        }
        return null
    }

    /**
     * Builds the isolated composite cache file path for `Translated + Colorized` mode.
     * Keyed by both the colorization config and the translation metadata timestamp so edits to
     * either pipeline invalidate only the derived composite without touching Original or Translated.
     */
    fun translatedColorizedFile(
        pageKey: String,
        colorConfigKey: String,
        metaCreatedAt: Long
    ): File {
        val dir = File(cacheRoot, "trans_color/${sha256Short(colorConfigKey)}")
        return File(dir, "${sha256Short(pageKey)}_$metaCreatedAt.png")
    }

    fun resolveCachedTranslatedColorizedFile(
        pageKey: String,
        colorConfigKey: String
    ): File? {
        val meta = getMetadataForPage(pageKey) ?: return null
        val f = translatedColorizedFile(pageKey, colorConfigKey, meta.createdAt)
        return if (isValidImageFile(f)) f else null
    }

    private val fileHashCache = ConcurrentHashMap<String, String>()

    fun cachedFileSha256Hex(file: File): String {
        val cacheKey = "${file.absolutePath}|${file.length()}|${file.lastModified()}"
        fileHashCache[cacheKey]?.let { return it }
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { inp ->
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = inp.read(buf)
                if (n <= 0) break
                digest.update(buf, 0, n)
            }
        }
        val hex = digest.digest().joinToString("") { "%02x".format(it) }
        fileHashCache[cacheKey] = hex
        return hex
    }

    /**
     * Resolves the cached input bytes + hash for colorizing a translated page cleanly.
     * Prefers the text-free LaMa-inpainted artwork (`inpainted.png`) so English dialogue can be
     * composited razor-sharp after colorization without recoloring/distorting letters.
     */
    fun resolveTranslatedColorizeSource(pageKey: String): Pair<File, Boolean>? {
        resolveInpaintedArtworkFile(pageKey)?.let { return it to true }
        resolveBestTranslatedFile(pageKey)?.let { return it to false }
        return null
    }

    fun resolvePageProcessingStage(
        pageKey: String,
        hasOriginalColor: Boolean,
        colorConfigKey: String
    ): PageProcessingStage {
        if (resolveCachedTranslatedColorizedFile(pageKey, colorConfigKey) != null) {
            return PageProcessingStage.TRANSLATED_AND_COLORIZED
        }
        val hasTrans = resolveBestTranslatedFile(pageKey) != null || getMetadataForPage(pageKey) != null
        return when {
            hasTrans && hasOriginalColor -> PageProcessingStage.TRANSLATED_AND_COLORIZED
            hasTrans -> PageProcessingStage.TRANSLATED
            hasOriginalColor -> PageProcessingStage.COLORIZED
            else -> PageProcessingStage.ORIGINAL
        }
    }

    /**
     * Composites crisp English dialogue from [PageTranslationMetadata] over a colorized base
     * image. When [inpaintedArtworkFile] is provided (e.g. when reusing an existing
     * SOURCE_ORIGINAL colorized image that still has Japanese text inside bubbles), it patches
     * only the text-box pixels from [inpaintedArtworkFile] before rendering English text so
     * surrounding colors stay 100% intact. Never modifies the original page, translated.png,
     * or the base colorized artwork file.
     */
    suspend fun compositeTranslatedTextOntoColorizedFile(
        pageKey: String,
        colorizedBaseFile: File,
        colorConfigKey: String,
        settings: AndroidSettings,
        inpaintedArtworkFile: File? = null,
        forceReprocess: Boolean = false
    ): Result<File> {
        val dedupKey = "${pageKey}|$colorConfigKey|${colorizedBaseFile.absolutePath}|$forceReprocess"
        return compositeDeduplicator.runOrJoin(dedupKey) {
            withContext(NonCancellable + Dispatchers.IO) {
                runCatching {
                    val meta = getMetadataForPage(pageKey) ?: error("No translation metadata available for page.")
                    val outFile = translatedColorizedFile(pageKey, colorConfigKey, meta.createdAt)
                    if (!forceReprocess && isValidImageFile(outFile)) return@runCatching outFile
                    if (outFile.exists() && !isValidImageFile(outFile)) {
                        runCatching { outFile.delete() }
                    }
                    val baseBmp = BitmapFactory.decodeFile(colorizedBaseFile.absolutePath)
                        ?: error("Unable to decode colorized base image.")
                    try {
                        val preparedBase = if (inpaintedArtworkFile != null && isValidImageFile(inpaintedArtworkFile) && meta.regions.isNotEmpty()) {
                            patchTextBoxesFromInpainted(baseBmp, inpaintedArtworkFile, meta.regions)
                        } else {
                            baseBmp
                        }
                        val needBubbleFill = !meta.inpaintingApplied || (inpaintedArtworkFile == null && !colorizedBaseFile.absolutePath.contains("srcTRANSLATED"))
                        try {
                            val rendered = typesetter.renderTranslatedPage(
                                baseBitmap = preparedBase,
                                regions = meta.regions,
                                fontScale = settings.translationFontScale,
                                marginDp = settings.translationTextMarginDp,
                                drawBubbleBackgroundIfUnpainted = needBubbleFill
                            ).getOrThrow()
                            try {
                                savePngAtomically(rendered, outFile)
                            } finally {
                                if (!rendered.isRecycled) rendered.recycle()
                            }
                        } finally {
                            if (preparedBase !== baseBmp && !preparedBase.isRecycled) preparedBase.recycle()
                        }
                    } finally {
                        if (!baseBmp.isRecycled) baseBmp.recycle()
                    }
                    _completionEpoch.value = epochCounter.incrementAndGet()
                    outFile
                }
            }
        }
    }

    private fun patchTextBoxesFromInpainted(
        colorizedBmp: Bitmap,
        inpaintedFile: File,
        regions: List<TranslatedTextRegion>
    ): Bitmap {
        val rawInp = BitmapFactory.decodeFile(inpaintedFile.absolutePath) ?: return colorizedBmp
        val scaledInp = if (rawInp.width != colorizedBmp.width || rawInp.height != colorizedBmp.height) {
            Bitmap.createScaledBitmap(rawInp, colorizedBmp.width, colorizedBmp.height, true).also {
                if (it !== rawInp && !rawInp.isRecycled) rawInp.recycle()
            }
        } else rawInp
        val out = colorizedBmp.copy(Bitmap.Config.ARGB_8888, true)
        try {
            val w = out.width
            val h = out.height
            val canvas = android.graphics.Canvas(out)
            val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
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
                    if (reg.isBubble) {
                        val r = android.graphics.Rect(x1, y1, x2, y2)
                        canvas.drawBitmap(scaledInp, r, r, paint)
                    } else {
                        // Preserve existing chroma (U/V) of colored artwork behind free SFX text
                        val rw = x2 - x1
                        val rh = y2 - y1
                        val colPx = IntArray(rw * rh)
                        val inpPx = IntArray(rw * rh)
                        out.getPixels(colPx, 0, rw, x1, y1, rw, rh)
                        scaledInp.getPixels(inpPx, 0, rw, x1, y1, rw, rh)
                        for (idx in colPx.indices) {
                            val c = colPx[idx]
                            val rC = (c ushr 16) and 0xFF
                            val gC = (c ushr 8) and 0xFF
                            val bC = c and 0xFF
                            val yC = 0.299f * rC + 0.587f * gC + 0.114f * bC

                            val iPx = inpPx[idx]
                            val rI = (iPx ushr 16) and 0xFF
                            val gI = (iPx ushr 8) and 0xFF
                            val bI = iPx and 0xFF
                            val yI = 0.299f * rI + 0.587f * gI + 0.114f * bI

                            val rN = (yI + (rC - yC)).toInt().coerceIn(0, 255)
                            val gN = (yI + (gC - yC)).toInt().coerceIn(0, 255)
                            val bN = (yI + (bC - yC)).toInt().coerceIn(0, 255)
                            colPx[idx] = (0xFF shl 24) or (rN shl 16) or (gN shl 8) or bN
                        }
                        out.setPixels(colPx, 0, rw, x1, y1, rw, rh)
                    }
                }
            }
        } finally {
            if (!scaledInp.isRecycled) scaledInp.recycle()
        }
        return out
    }

    fun getMetadataForPage(pageKey: String, identity: TranslationTaskIdentity? = null): PageTranslationMetadata? {
        _pageStates.value[pageKey]?.metadata?.let { return it }
        val dbRec = db.translatedPages.value[pageKey]
        if (dbRec != null && dbRec.metadataJsonPath.isNotBlank()) {
            val f = File(dbRec.metadataJsonPath)
            if (f.exists()) {
                runCatching { json.decodeFromString<PageTranslationMetadata>(f.readText()) }.getOrNull()?.let { return it }
            }
        }
        if (identity != null) {
            val f = File(pageCacheDir(identity), "page.json")
            if (f.exists()) {
                return runCatching { json.decodeFromString<PageTranslationMetadata>(f.readText()) }.getOrNull()
            }
        }
        return null
    }

    suspend fun translatePage(
        mangaId: Long,
        chapter: AndroidChapterEntity,
        pageIndex: Int,
        pageKey: String,
        imageBytes: ByteArray,
        contentSha256: String,
        sourceLangHint: String,
        readingDirection: AndroidReadingDirection,
        chapterContext: List<String> = emptyList(),
        forceReprocess: Boolean = false,
        forceOffloadOverride: AndroidPcAiOffloadMode? = null
    ): Result<PageTranslationUiState> = withContext(Dispatchers.IO) {
        val rawSettings = db.settings.value
        val settings = if (forceOffloadOverride != null) {
            rawSettings.copy(pcAiOffloadModeName = forceOffloadOverride.name)
        } else {
            rawSettings
        }
        val normHint = LanguageScriptDetector.normalizeLang(sourceLangHint)
        val identity = TranslationTaskIdentity.from(mangaId, chapter.chapterId, pageIndex, contentSha256, settings, normHint)

        if (!forceReprocess) {
            resolveCachedPageState(pageKey, identity)?.let { cached ->
                updatePageState(pageKey, cached)
                _completionEpoch.value = epochCounter.incrementAndGet()
                return@withContext Result.success(cached)
            }
        }

        val inflightKey = "${pageKey}|${identity.finalConfigKey()}|${forceOffloadOverride?.name.orEmpty()}"
        inFlightDeduplicator.runOrJoin(inflightKey) {
            executePagePipelineInternal(
                mangaId = mangaId,
                chapter = chapter,
                pageIndex = pageIndex,
                pageKey = pageKey,
                imageBytes = imageBytes,
                contentSha256 = contentSha256,
                sourceLangHint = normHint,
                readingDirection = readingDirection,
                chapterContext = chapterContext,
                settings = settings,
                identity = identity,
                forceReprocess = forceReprocess
            )
        }
    }

    private suspend fun executePagePipelineInternal(
        mangaId: Long,
        chapter: AndroidChapterEntity,
        pageIndex: Int,
        pageKey: String,
        imageBytes: ByteArray,
        contentSha256: String,
        sourceLangHint: String,
        readingDirection: AndroidReadingDirection,
        chapterContext: List<String>,
        settings: AndroidSettings,
        identity: TranslationTaskIdentity,
        forceReprocess: Boolean
    ): Result<PageTranslationUiState> = pipelineMutex.withLock {
        val startedMs = System.currentTimeMillis()
        val hwCaps = com.margacis2.kotatsu.android.core.common.AndroidHardwareDetector.inspect(context)
        val plan = com.margacis2.kotatsu.companion.core.AdaptivePerformanceEngine.buildExecutionPlan(
            caps = hwCaps,
            profileOverride = settings.capabilityProfileOverride.takeUnless { it.equals("AUTO", true) }
                ?: settings.translationProfileName,
            preferGpuAcceleration = true
        )
        val profile = when (plan.effectiveProfile) {
            com.margacis2.kotatsu.companion.core.CapabilityProfile.LOW_RESOURCE,
            com.margacis2.kotatsu.companion.core.CapabilityProfile.ENTRY_LEVEL -> AndroidAiPerformanceProfile.BATTERY_SAVER
            com.margacis2.kotatsu.companion.core.CapabilityProfile.HIGH_PERFORMANCE,
            com.margacis2.kotatsu.companion.core.CapabilityProfile.WORKSTATION_CLASS -> AndroidAiPerformanceProfile.PERFORMANCE
            com.margacis2.kotatsu.companion.core.CapabilityProfile.BALANCED -> AndroidAiPerformanceProfile.BALANCED
        }
        val maxDecodeDim = minOf(plan.maxImageDecodeLongSidePx, 2048).coerceAtLeast(1024)
        val threads = plan.aiThreads.coerceIn(1, 4)

        val totalT0Ns = System.nanoTime()
        val decodeT0Ns = System.nanoTime()
        val pageBitmap = decodeBoundedBitmap(imageBytes, maxDecodeDim)
            ?: return@withLock failPage(pageKey, AndroidTranslationStage.DETECTING_TEXT, "Unable to decode manga page image.")
        val decodeMs = (System.nanoTime() - decodeT0Ns) / 1_000_000.0
        var cleanSegMs = 0.0
        var cacheOpsMs = 0.0
        var encodeMs = 0.0
        var typesetMs = 0.0

        val finalDir = pageCacheDir(identity).apply { mkdirs() }
        val inpaintStageFile = File(stageInpaintDir(identity).apply { mkdirs() }, "inpainted.png")
        val ocrStageFile = File(stageOcrDir(identity).apply { mkdirs() }, "ocr.json")

        try {
            // Optional PC full-page remote pipeline via paired Companion HTTPS (Wi-Fi/Hotspot) OR standalone PC endpoint
            val activePc = db.pairedPcs.value.firstOrNull { it.isActive }
            val offloadMode = settings.pcAiOffloadMode
            val wantPcOffload = when {
                settings.translationMode == AndroidTranslationMode.PC_SERVER -> true
                offloadMode == AndroidPcAiOffloadMode.PC_ONLY -> true
                offloadMode == AndroidPcAiOffloadMode.AUTO && activePc != null -> true
                else -> false
            }
            var pcFallbackNote: String? = null
            if (wantPcOffload && (activePc != null || pcClient.isConfigured(settings))) {
                val pcCap = if (activePc != null) refreshPcCapabilities(force = offloadMode == AndroidPcAiOffloadMode.PC_ONLY) else null
                val shouldSkipPairedAttempt = activePc != null && !pcClient.isConfigured(settings) && (pcCap == null || !pcCap.translationReady)
                if (shouldSkipPairedAttempt) {
                    val reason = if (pcCap == null) {
                        _pcStatusError.value ?: "Paired PC (${activePc!!.pcName}) is unreachable."
                    } else {
                        "Windows PC (${pcCap.pcName}) has no translation models installed."
                    }
                    if (offloadMode == AndroidPcAiOffloadMode.PC_ONLY) {
                        return@withLock failPage(pageKey, AndroidTranslationStage.TRANSLATING, reason)
                    }
                    pcFallbackNote = reason
                } else {
                    val remoteJobId = "tr_${chapter.chapterId}_${pageIndex}_${System.currentTimeMillis()}"
                    _activePcJobStatus.value = com.margacis2.kotatsu.companion.core.PcRemoteAiJobStatusDto(
                        jobId = remoteJobId,
                        kind = "TRANSLATE",
                        state = "RUNNING",
                        stage = activePc?.let { "Sending page to ${it.pcName}..." } ?: "Sending page to PC backend...",
                        deviceName = activePc?.pcName ?: "PC Backend",
                        progress = 0.15f
                    )
                    updatePageState(
                        pageKey,
                        PageTranslationUiState(
                            pageKey,
                            AndroidTranslationStage.TRANSLATING,
                            true,
                            activePc?.let { "Translating on ${it.pcName} (LAN)..." } ?: "Sending page to PC backend..."
                        )
                    )
                    val baos = ByteArrayOutputStream()
                    pageBitmap.compress(Bitmap.CompressFormat.JPEG, 92, baos)
                    val reqDto = PcTranslatePageRequest(
                        mangaId = mangaId,
                        chapterId = chapter.chapterId,
                        pageIndex = pageIndex,
                        pageSha256 = contentSha256,
                        targetLanguage = settings.translationTargetLang,
                        sourceLanguageHint = sourceLangHint,
                        imageBase64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP),
                        imageWidth = pageBitmap.width,
                        imageHeight = pageBitmap.height,
                        contextLines = chapterContext.takeLast(4),
                        performInpainting = true,
                        jobId = remoteJobId
                    )
                    val pollJob = if (activePc != null) {
                        scope.launch {
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                kotlinx.coroutines.delay(600)
                                companionApi.fetchAiJobStatus(activePc, remoteJobId).onSuccess { st ->
                                    _activePcJobStatus.value = st
                                    updatePageState(
                                        pageKey,
                                        PageTranslationUiState(
                                            pageKey,
                                            AndroidTranslationStage.TRANSLATING,
                                            true,
                                            "${activePc.pcName}: ${st.stage}"
                                        )
                                    )
                                }
                            }
                        }
                    } else null
                    val pcRes = try {
                        when {
                            activePc != null -> {
                                val pairedRes = companionApi.remoteTranslatePage(activePc, reqDto)
                                if (pairedRes.isSuccess || !pcClient.isConfigured(settings)) pairedRes
                                else pcClient.translatePageRemote(reqDto, settings)
                            }
                            else -> pcClient.translatePageRemote(reqDto, settings)
                        }
                    } finally {
                        pollJob?.cancel()
                    }
                    if (pcRes.isSuccess) {
                        val resp = pcRes.getOrThrow()
                        val backendTag = resp.executionProvider.takeIf { it.isNotBlank() }?.let { " • $it" } ?: ""
                        _activePcJobStatus.value = com.margacis2.kotatsu.companion.core.PcRemoteAiJobStatusDto(
                            jobId = remoteJobId,
                            kind = "TRANSLATE",
                            state = "COMPLETED",
                            stage = "Completed (${resp.blocks.size} blocks)",
                            modelId = resp.providerName,
                            executionProvider = resp.executionProvider,
                            deviceName = activePc?.pcName ?: "PC Backend",
                            progress = 1f
                        )
                        val mappedRegions = resp.blocks.map { b ->
                            TranslatedTextRegion(
                                index = b.index,
                                bubbleBox = NormalizedBox(b.left, b.top, b.right, b.bottom),
                                textBoxes = listOf(NormalizedBox(b.left, b.top, b.right, b.bottom)),
                                isBubble = b.isBubble,
                                isVerticalSource = b.isVertical,
                                sourceLanguage = b.sourceLanguage,
                                sourceText = b.sourceText,
                                translatedText = b.translatedText,
                                ocrConfidence = b.confidence,
                                ocrModelId = "pc_server",
                                translationProviderId = resp.providerName
                            )
                        }
                        val outFile = File(finalDir, "translated.png")
                        val imgBytes = resp.translatedImageBase64?.let { runCatching { Base64.decode(it, Base64.DEFAULT) }.getOrNull() }
                        if (imgBytes != null && imgBytes.size > 128) {
                            outFile.writeBytes(imgBytes)
                        }
                        val inpaintBytes = resp.inpaintedImageBase64?.let { runCatching { Base64.decode(it, Base64.DEFAULT) }.getOrNull() }
                        if (inpaintBytes != null && inpaintBytes.size > 128) {
                            inpaintStageFile.writeBytes(inpaintBytes)
                        }
                        val meta = PageTranslationMetadata(
                            mangaId = mangaId,
                            chapterId = chapter.chapterId,
                            pageIndex = pageIndex,
                            contentSha256 = contentSha256,
                            imageWidth = pageBitmap.width,
                            imageHeight = pageBitmap.height,
                            detectedLanguage = resp.detectedLanguage,
                            targetLanguage = settings.translationTargetLang,
                            detectorModelId = "pc_server",
                            ocrModelId = "pc_server",
                            translationProviderId = resp.providerName,
                            inpaintModelId = "pc_server",
                            inpaintingApplied = resp.inpaintingApplied,
                            processingMs = System.currentTimeMillis() - startedMs,
                            regions = mappedRegions
                        )
                        val metaFile = File(finalDir, "page.json")
                        metaFile.writeText(json.encodeToString(meta))
                        persistDbRecord(pageKey, meta, outFile.takeIf { it.exists() }, inpaintStageFile.takeIf { it.exists() }, metaFile)
                        val doneState = PageTranslationUiState(
                            pageKey = pageKey,
                            stage = AndroidTranslationStage.COMPLETED,
                            isRunning = false,
                            statusDetail = "PC Translated (${mappedRegions.size} regions • ${activePc?.pcName ?: "Server"}$backendTag)",
                            metadata = meta,
                            translatedImagePath = outFile.takeIf { it.exists() }?.absolutePath
                        )
                        updatePageState(pageKey, doneState)
                        _completionEpoch.value = epochCounter.incrementAndGet()
                        return@withLock Result.success(doneState)
                    } else {
                        val pcErr = pcRes.exceptionOrNull()?.message ?: "Paired PC translation failed or PC not reachable on Wi-Fi/Hotspot."
                        _activePcJobStatus.value = com.margacis2.kotatsu.companion.core.PcRemoteAiJobStatusDto(
                            jobId = remoteJobId,
                            kind = "TRANSLATE",
                            state = "FAILED",
                            stage = "Failed",
                            deviceName = activePc?.pcName ?: "PC Backend",
                            errorMessage = pcErr
                        )
                        if (offloadMode == AndroidPcAiOffloadMode.PC_ONLY || settings.translationMode == AndroidTranslationMode.PC_SERVER) {
                            if (!settings.pcTranslateAllowOfflineFallback) {
                                return@withLock failPage(pageKey, AndroidTranslationStage.TRANSLATING, pcErr)
                            }
                        } else {
                            pcFallbackNote = pcErr
                        }
                    }
                }
            } else if (offloadMode == AndroidPcAiOffloadMode.PC_ONLY) {
                return@withLock failPage(
                    pageKey,
                    AndroidTranslationStage.TRANSLATING,
                    "PC Hardware Only selected, but no active paired PC is connected."
                )
            }

            if (pcFallbackNote != null && !modelManager.isModelReady(settings.activeTextDetectorModelId)) {
                return@withLock failPage(
                    pageKey,
                    AndroidTranslationStage.TRANSLATING,
                    "$pcFallbackNote (and no local translation models are installed on phone)"
                )
            }

            // 1. Stage-reuse check for OCR & Text Detection
            var recognized: List<RecognizedTextRegion> = if (!forceReprocess && ocrStageFile.exists()) {
                runCatching { json.decodeFromString<List<RecognizedTextRegion>>(ocrStageFile.readText()) }.getOrDefault(emptyList())
            } else emptyList()

            if (recognized.isEmpty()) {
                // Stage A: Text & Bubble Detection
                currentCoroutineContext().ensureActive()
                Log.i("KotatsuTranslate", "page=$pageIndex stage=DETECTING_TEXT model=${settings.activeTextDetectorModelId} size=${pageBitmap.width}x${pageBitmap.height}")
                updatePageState(pageKey, PageTranslationUiState(pageKey, AndroidTranslationStage.DETECTING_TEXT, true, "Detecting speech bubbles & text..."))
                val detected = textDetector.detect(
                    bitmap = pageBitmap,
                    modelId = settings.activeTextDetectorModelId,
                    readingDirection = readingDirection,
                    profile = profile,
                    threads = threads
                ).getOrElse { err ->
                    Log.w("KotatsuTranslate", "page=$pageIndex stage=DETECTING_TEXT failed=${err.message}")
                    return@withLock failPage(pageKey, AndroidTranslationStage.DETECTING_TEXT, err.message ?: "Text detection failed")
                }
                Log.i("KotatsuTranslate", "page=$pageIndex stage=DETECT_DONE regions=${detected.size}")

                if (detected.isEmpty()) {
                    val emptyMeta = PageTranslationMetadata(
                        mangaId = mangaId,
                        chapterId = chapter.chapterId,
                        pageIndex = pageIndex,
                        contentSha256 = contentSha256,
                        imageWidth = pageBitmap.width,
                        imageHeight = pageBitmap.height,
                        detectedLanguage = sourceLangHint,
                        targetLanguage = settings.translationTargetLang,
                        detectorModelId = settings.activeTextDetectorModelId,
                        ocrModelId = identity.ocrModelId,
                        translationProviderId = "none",
                        inpaintModelId = "none",
                        inpaintingApplied = false,
                        inpaintingFallbackNote = "No speech bubbles or text detected on this page.",
                        processingMs = System.currentTimeMillis() - startedMs,
                        regions = emptyList()
                    )
                    val metaFile = File(finalDir, "page.json")
                    metaFile.writeText(json.encodeToString(emptyMeta))
                    persistDbRecord(pageKey, emptyMeta, null, null, metaFile)
                    val doneEmpty = PageTranslationUiState(
                        pageKey = pageKey,
                        stage = AndroidTranslationStage.COMPLETED,
                        isRunning = false,
                        statusDetail = "No text regions detected",
                        metadata = emptyMeta
                    )
                    updatePageState(pageKey, doneEmpty)
                    _completionEpoch.value = epochCounter.incrementAndGet()
                    return@withLock Result.success(doneEmpty)
                }

                // Free detector weights only under real memory pressure (avoid 3-6s/page session thrashing)
                val liveAvailAfterDet = com.margacis2.kotatsu.android.core.common.AndroidHardwareDetector.liveAvailableRamMb(context)
                if (profile == AndroidAiPerformanceProfile.BATTERY_SAVER || liveAvailAfterDet < 1100L) {
                    textDetector.closeSessions()
                }

                // Stage B: OCR Recognition
                currentCoroutineContext().ensureActive()
                Log.i("KotatsuTranslate", "page=$pageIndex stage=OCR_START regions=${detected.size}")
                updatePageState(pageKey, PageTranslationUiState(pageKey, AndroidTranslationStage.RECOGNIZING_TEXT, true, "Recognizing text (${detected.size} regions)..."))
                recognized = ocrEngine.recognizeAll(
                    bitmap = pageBitmap,
                    regions = detected,
                    preferredLanguageHint = sourceLangHint,
                    settings = settings,
                    threads = threads
                ).getOrElse { err ->
                    Log.w("KotatsuTranslate", "page=$pageIndex stage=OCR_FAILED err=${err.message}")
                    return@withLock failPage(pageKey, AndroidTranslationStage.RECOGNIZING_TEXT, err.message ?: "OCR recognition failed")
                }
                Log.i("KotatsuTranslate", "page=$pageIndex stage=OCR_DONE nonBlank=${recognized.size}")
                if (recognized.isNotEmpty()) {
                    val cacheT0Ns = System.nanoTime()
                    ocrStageFile.writeText(json.encodeToString(recognized))
                    cacheOpsMs += (System.nanoTime() - cacheT0Ns) / 1_000_000.0
                }
            }

            if (recognized.isEmpty()) {
                return@withLock failPage(pageKey, AndroidTranslationStage.RECOGNIZING_TEXT, "Detected regions contained no legible text.")
            }

            val cleanSegT0Ns = System.nanoTime()
            val pageLang = LanguageScriptDetector.detectLanguageFromText(
                recognized.joinToString(" ") { it.cleanedText },
                sourceLangHint
            )
            cleanSegMs += (System.nanoTime() - cleanSegT0Ns) / 1_000_000.0

            // Keep OCR sessions warm when RAM allows; only evict on Battery Saver or low free RAM
            val liveAvailAfterOcr = com.margacis2.kotatsu.android.core.common.AndroidHardwareDetector.liveAvailableRamMb(context)
            if (profile == AndroidAiPerformanceProfile.BATTERY_SAVER || liveAvailAfterOcr < 1100L) {
                ocrEngine.closeSessions()
            }

            // Stage C: Language Translation -> English
            currentCoroutineContext().ensureActive()
            Log.i("KotatsuTranslate", "page=$pageIndex stage=TR_START lang=$pageLang count=${recognized.size}")
            updatePageState(
                pageKey,
                PageTranslationUiState(
                    pageKey = pageKey,
                    stage = AndroidTranslationStage.TRANSLATING,
                    isRunning = true,
                    statusDetail = "Translating ${recognized.size} regions (${pageLang.uppercase()} -> EN)..."
                )
            )
            val inputs = recognized.map { TranslationInputItem(it.index, it.cleanedText, it.detectedLanguage) }
            val trOut = translatorRouter.translateBatch(
                items = inputs,
                sourceLanguage = pageLang,
                targetLanguage = settings.translationTargetLang,
                chapterContextHistory = chapterContext,
                settings = settings,
                threads = threads
            ).getOrElse { err ->
                val partial = recognized.map { rec ->
                    TranslatedTextRegion(
                        index = rec.index,
                        bubbleBox = rec.region.bubbleBox,
                        textBoxes = rec.region.textBoxes,
                        isBubble = rec.region.isBubble,
                        isVerticalSource = rec.region.isVerticalHint,
                        sourceLanguage = rec.detectedLanguage,
                        sourceText = rec.cleanedText,
                        translatedText = "",
                        ocrConfidence = rec.confidence,
                        ocrModelId = rec.ocrModelId,
                        translationProviderId = "failed"
                    )
                }
                return@withLock failPage(
                    pageKey,
                    AndroidTranslationStage.TRANSLATING,
                    err.message ?: "Translation failed",
                    partialRegions = partial
                )
            }

            val translatedRegions = recognized.map { rec ->
                TranslatedTextRegion(
                    index = rec.index,
                    bubbleBox = rec.region.bubbleBox,
                    textBoxes = rec.region.textBoxes,
                    isBubble = rec.region.isBubble,
                    isVerticalSource = rec.region.isVerticalHint,
                    sourceLanguage = rec.detectedLanguage,
                    sourceText = rec.cleanedText,
                    translatedText = trOut.translatedByIndex[rec.index].orEmpty(),
                    ocrConfidence = rec.confidence,
                    ocrModelId = rec.ocrModelId,
                    translationProviderId = trOut.providerId
                )
            }

            val liveAvailAfterMt = com.margacis2.kotatsu.android.core.common.AndroidHardwareDetector.liveAvailableRamMb(context)
            val willRunHeavyInpaint = settings.activeInpaintModelId.contains("fp16", ignoreCase = true) &&
                (forceReprocess || !inpaintStageFile.exists() || inpaintStageFile.length() <= 128L)
            if (profile == AndroidAiPerformanceProfile.BATTERY_SAVER || liveAvailAfterMt < 1400L) {
                translatorRouter.closeSessions()
            }
            if (willRunHeavyInpaint && liveAvailAfterMt < 2600L) {
                // Release detector/OCR/MT before loading 108 MB FP16 LaMa so all 4 ONNX workspaces
                // do not overlap at peak PSS under Android LMK.
                textDetector.closeSessions()
                ocrEngine.closeSessions()
                translatorRouter.closeSessions()
            }

            // Stage D: Surgical Inpainting (reuses inpaint cache if available!)
            currentCoroutineContext().ensureActive()
            Log.i("KotatsuTranslate", "page=$pageIndex stage=INPAINT_START regions=${recognized.size}")
            updatePageState(pageKey, PageTranslationUiState(pageKey, AndroidTranslationStage.REMOVING_TEXT, true, "Removing original text..."))
            var inpaintedBmp: Bitmap? = null
            var inpaintApplied = false
            var inpaintFallbackNote: String? = null
            var usedInpaintModelId = settings.activeInpaintModelId

            if (!forceReprocess && inpaintStageFile.exists() && inpaintStageFile.length() > 128L) {
                val decT0Ns = System.nanoTime()
                inpaintedBmp = BitmapFactory.decodeFile(inpaintStageFile.absolutePath)
                cacheOpsMs += (System.nanoTime() - decT0Ns) / 1_000_000.0
                if (inpaintedBmp != null) inpaintApplied = true
            }
            if (inpaintedBmp == null) {
                val out = inpainter.inpaintRegions(
                    originalBitmap = pageBitmap,
                    regions = recognized.map { it.region },
                    modelId = settings.activeInpaintModelId,
                    threads = threads
                ).getOrThrow()
                inpaintedBmp = out.bitmap
                inpaintApplied = out.inpaintingApplied
                inpaintFallbackNote = out.fallbackNote
                usedInpaintModelId = out.modelIdUsed
                Log.i("KotatsuTranslate", "page=$pageIndex stage=INPAINT_DONE applied=$inpaintApplied model=$usedInpaintModelId")
                if (inpaintApplied && inpaintedBmp != null) {
                    val encT0Ns = System.nanoTime()
                    savePngAtomically(inpaintedBmp, inpaintStageFile)
                    encodeMs += (System.nanoTime() - encT0Ns) / 1_000_000.0
                }
            }

            // Evict heavy (>80 MB) inpainter workspace after page completion when free RAM < 3.2 GB so LMK never kills multi-page runs
            val liveAvailAfterInp = com.margacis2.kotatsu.android.core.common.AndroidHardwareDetector.liveAvailableRamMb(context)
            val isHeavyInpainter = usedInpaintModelId.contains("fp16", ignoreCase = true)
            if (profile == AndroidAiPerformanceProfile.BATTERY_SAVER || liveAvailAfterInp < 1400L || (isHeavyInpainter && liveAvailAfterInp < 2800L)) {
                inpainter.closeSessions()
            }

            // Stage E: Typesetting (only write translated.png if inpainting removed original text; otherwise keep original intact & expose text sheet!)
            currentCoroutineContext().ensureActive()
            val outFile = File(finalDir, "translated.png")
            var renderedFile: File? = null
            if (inpaintApplied && inpaintedBmp != null) {
                updatePageState(pageKey, PageTranslationUiState(pageKey, AndroidTranslationStage.RENDERING, true, "Rendering English dialogue..."))
                val tsT0Ns = System.nanoTime()
                val finalBmp = typesetter.renderTranslatedPage(
                    baseBitmap = inpaintedBmp,
                    regions = translatedRegions,
                    fontScale = settings.translationFontScale,
                    marginDp = settings.translationTextMarginDp,
                    drawBubbleBackgroundIfUnpainted = false
                ).getOrElse { err ->
                    return@withLock failPage(pageKey, AndroidTranslationStage.RENDERING, err.message ?: "Typesetting failed", translatedRegions)
                }
                typesetMs += (System.nanoTime() - tsT0Ns) / 1_000_000.0
                try {
                    val encT0Ns = System.nanoTime()
                    savePngAtomically(finalBmp, outFile)
                    encodeMs += (System.nanoTime() - encT0Ns) / 1_000_000.0
                    renderedFile = outFile
                } finally {
                    if (!finalBmp.isRecycled) finalBmp.recycle()
                }
            }
            if (inpaintedBmp != null && !inpaintedBmp.isRecycled) inpaintedBmp.recycle()

            val cacheWriteT0Ns = System.nanoTime()
            val meta = PageTranslationMetadata(
                mangaId = mangaId,
                chapterId = chapter.chapterId,
                pageIndex = pageIndex,
                contentSha256 = contentSha256,
                imageWidth = pageBitmap.width,
                imageHeight = pageBitmap.height,
                detectedLanguage = pageLang,
                targetLanguage = settings.translationTargetLang,
                detectorModelId = settings.activeTextDetectorModelId,
                ocrModelId = recognized.first().ocrModelId,
                translationProviderId = trOut.providerId,
                inpaintModelId = usedInpaintModelId,
                inpaintingApplied = inpaintApplied,
                inpaintingFallbackNote = inpaintFallbackNote,
                processingMs = System.currentTimeMillis() - startedMs,
                regions = translatedRegions
            )
            val metaFile = File(finalDir, "page.json")
            metaFile.writeText(json.encodeToString(meta))
            persistDbRecord(pageKey, meta, renderedFile, inpaintStageFile.takeIf { inpaintApplied && it.exists() }, metaFile)
            cacheOpsMs += (System.nanoTime() - cacheWriteT0Ns) / 1_000_000.0

            val detSnap = (textDetector as? OnnxTextDetector)?.lastStageProfile ?: OrtStageProfileSnapshot()
            val ocrSnap = (ocrEngine as? OnnxOcrEngine)?.lastStageProfile ?: OrtStageProfileSnapshot()
            val offlineTr = (translatorRouter as? HybridTranslatorRouter)?.offlineTranslator
            val trSnap = if (offlineTr != null && trOut.providerId == offlineTr.lastStageProfile.modelId) {
                offlineTr.lastStageProfile
            } else {
                OrtStageProfileSnapshot(modelId = trOut.providerId, count = inputs.size)
            }
            val inpSnap = (inpainter as? MangaInpainter)?.lastStageProfile ?: OrtStageProfileSnapshot(modelId = usedInpaintModelId)
            val totalElapsedMs = (System.nanoTime() - totalT0Ns) / 1_000_000.0
            val nativeHeapMb = android.os.Debug.getNativeHeapAllocatedSize() / (1024L * 1024L)
            val heapMb = com.margacis2.kotatsu.companion.core.PerformanceBenchmarkRunner.currentUsedHeapMb()
            val stageProfile = com.margacis2.kotatsu.companion.core.AiPipelineStageProfile(
                kind = "TRANSLATE",
                platform = "ANDROID",
                modelId = "${settings.activeTextDetectorModelId}+${recognized.first().ocrModelId}+${trOut.providerId}+$usedInpaintModelId",
                modelVersion = "${detSnap.modelVersion}|${ocrSnap.modelVersion}|${trSnap.modelVersion}",
                executionProvider = listOf(detSnap.executionProvider, ocrSnap.executionProvider, trSnap.executionProvider, inpSnap.executionProvider)
                    .filter { it.isNotBlank() }
                    .distinct()
                    .joinToString("+"),
                inputDimensions = "${pageBitmap.width}x${pageBitmap.height}",
                detectedBubbles = recognized.size,
                ocrTokens = ocrSnap.tokensOrUnits,
                translationRequests = trSnap.count.takeIf { it > 0 } ?: inputs.size,
                batchSize = 1,
                cpuThreads = threads,
                modelInitMs = detSnap.initMs + ocrSnap.initMs + trSnap.initMs + inpSnap.initMs,
                decodeMs = decodeMs,
                preprocessMs = detSnap.preprocessMs + ocrSnap.preprocessMs + trSnap.preprocessMs + inpSnap.preprocessMs,
                detectMs = detSnap.inferMs + detSnap.postprocessMs,
                regionExtractMs = ocrSnap.extractMs,
                ocrInferMs = ocrSnap.inferMs,
                ocrPostMs = ocrSnap.postprocessMs,
                textCleanSegMs = cleanSegMs,
                translationInferMs = trSnap.inferMs,
                inpaintMs = inpSnap.inferMs + inpSnap.postprocessMs,
                typesettingMs = typesetMs,
                encodingMs = encodeMs,
                cacheOpsMs = cacheOpsMs,
                inferenceTotalMs = detSnap.inferMs + ocrSnap.inferMs + trSnap.inferMs + inpSnap.inferMs,
                totalMs = totalElapsedMs,
                heapUsedMb = heapMb,
                nativeHeapMb = nativeHeapMb
            )
            lastTranslationProfile.value = stageProfile
            Log.i("KotatsuAiProfile", stageProfile.formatStructuredLog())

            val doneState = PageTranslationUiState(
                pageKey = pageKey,
                stage = AndroidTranslationStage.COMPLETED,
                isRunning = false,
                statusDetail = if (inpaintApplied) {
                    "${translatedRegions.size} bubbles (${pageLang.uppercase()} -> EN • ${meta.processingMs}ms)"
                } else {
                    inpaintFallbackNote ?: "Text translated (${translatedRegions.size} bubbles — open Translation sheet)"
                },
                metadata = meta,
                translatedImagePath = renderedFile?.absolutePath
            )
            updatePageState(pageKey, doneState)
            _completionEpoch.value = epochCounter.incrementAndGet()
            Log.i("KotatsuTranslate", "page=$pageIndex stage=COMPLETED lang=$pageLang regions=${translatedRegions.size} totalMs=${meta.processingMs}")
            Result.success(doneState)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            failPage(pageKey, AndroidTranslationStage.FAILED, t.message ?: "Translation failed")
        } finally {
            if (!pageBitmap.isRecycled) pageBitmap.recycle()
        }
    }

    /**
     * Allows manual correction of OCR text (with optional re-translation) or English translated
     * text, regenerating translated.png immediately using cached inpainted artwork when present.
     */
    suspend fun updateRegionsAndRegenerate(
        pageKey: String,
        chapter: AndroidChapterEntity,
        imageBytes: ByteArray,
        contentSha256: String,
        updatedRegions: List<TranslatedTextRegion>,
        retranslateSourceLang: String? = null
    ): Result<PageTranslationUiState> = withContext(Dispatchers.IO) {
        pipelineMutex.withLock {
            runCatching {
                val settings = db.settings.value
                val baseMeta = getMetadataForPage(pageKey)
                    ?: error("No translation metadata found for this page.")
                val identity = TranslationTaskIdentity.from(
                    baseMeta.mangaId, chapter.chapterId, baseMeta.pageIndex, contentSha256, settings,
                    retranslateSourceLang ?: baseMeta.detectedLanguage
                )

                val finalRegions = if (retranslateSourceLang != null) {
                    val inputs = updatedRegions.map { TranslationInputItem(it.index, it.sourceText, retranslateSourceLang) }
                    val trOut = translatorRouter.translateBatch(
                        items = inputs,
                        sourceLanguage = retranslateSourceLang,
                        targetLanguage = settings.translationTargetLang,
                        chapterContextHistory = emptyList(),
                        settings = settings,
                        threads = 3
                    ).getOrThrow()
                    updatedRegions.map { r ->
                        r.copy(
                            translatedText = trOut.translatedByIndex[r.index] ?: r.translatedText,
                            manualOverrideText = null,
                            translationProviderId = trOut.providerId
                        )
                    }
                } else {
                    updatedRegions
                }

                val inpaintStageFile = File(stageInpaintDir(identity), "inpainted.png")
                val origBmp = decodeBoundedBitmap(imageBytes, 1800) ?: error("Unable to decode page")
                val baseForRender = if (inpaintStageFile.exists() && inpaintStageFile.length() > 128L) {
                    BitmapFactory.decodeFile(inpaintStageFile.absolutePath) ?: origBmp
                } else origBmp

                val finalDir = pageCacheDir(identity).apply { mkdirs() }
                val outFile = File(finalDir, "translated.png")
                try {
                    val rendered = typesetter.renderTranslatedPage(
                        baseBitmap = baseForRender,
                        regions = finalRegions,
                        fontScale = settings.translationFontScale,
                        marginDp = settings.translationTextMarginDp,
                        drawBubbleBackgroundIfUnpainted = (baseForRender === origBmp)
                    ).getOrThrow()
                    try {
                        savePngAtomically(rendered, outFile)
                    } finally {
                        if (!rendered.isRecycled) rendered.recycle()
                    }
                } finally {
                    if (baseForRender !== origBmp && !baseForRender.isRecycled) baseForRender.recycle()
                    if (!origBmp.isRecycled) origBmp.recycle()
                }

                val updatedMeta = baseMeta.copy(regions = finalRegions, createdAt = System.currentTimeMillis())
                val metaFile = File(finalDir, "page.json")
                metaFile.writeText(json.encodeToString(updatedMeta))
                persistDbRecord(pageKey, updatedMeta, outFile, inpaintStageFile.takeIf { it.exists() }, metaFile)

                val state = PageTranslationUiState(
                    pageKey = pageKey,
                    stage = AndroidTranslationStage.COMPLETED,
                    isRunning = false,
                    statusDetail = "Updated ${finalRegions.size} region(s)",
                    metadata = updatedMeta,
                    translatedImagePath = outFile.absolutePath
                )
                updatePageState(pageKey, state)
                _completionEpoch.value = epochCounter.incrementAndGet()
                state
            }
        }
    }

    // ==================== CHAPTER BATCH PROCESSING & WORKMANAGER ====================

    fun startBackgroundChapterTranslation(
        mangaId: Long,
        chapter: AndroidChapterEntity,
        sourceLangHint: String,
        retryFailedOnly: Boolean = false
    ) {
        val chId = chapter.chapterId
        if (_chapterProgress.value[chId]?.isRunning == true) return
        pauseChapterFlags.remove(chId)
        cancelChapterFlags.remove(chId)

        val req = OneTimeWorkRequestBuilder<ChapterTranslateWorker>()
            .setInputData(
                workDataOf(
                    ChapterTranslateWorker.KEY_MANGA_ID to mangaId,
                    ChapterTranslateWorker.KEY_CHAPTER_ID to chId,
                    ChapterTranslateWorker.KEY_CHAPTER_TITLE to chapter.title,
                    ChapterTranslateWorker.KEY_LANG_HINT to sourceLangHint,
                    ChapterTranslateWorker.KEY_RETRY_FAILED_ONLY to retryFailedOnly
                )
            )
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            "kotatsu_tr_ch_$chId",
            ExistingWorkPolicy.REPLACE,
            req
        )
        updateChapterProgress(
            chId,
            ChapterTranslationProgress(
                chapterId = chId,
                mangaId = mangaId,
                completedPages = 0,
                failedPages = 0,
                totalPages = chapter.pageCount.coerceAtLeast(1),
                currentStage = AndroidTranslationStage.DETECTING_TEXT,
                isRunning = true,
                isBackgroundWorker = true
            )
        )
    }

    fun pauseChapterTranslation(chapterId: Long) {
        pauseChapterFlags.add(chapterId)
        WorkManager.getInstance(context).cancelUniqueWork("kotatsu_tr_ch_$chapterId")
        markChapterPausedOrCancelled(chapterId, isPause = true)
    }

    fun cancelChapterTranslation(chapterId: Long) {
        cancelChapterFlags.add(chapterId)
        pauseChapterFlags.remove(chapterId)
        chapterCoroutines[chapterId]?.cancel()
        WorkManager.getInstance(context).cancelUniqueWork("kotatsu_tr_ch_$chapterId")
        markChapterPausedOrCancelled(chapterId, isPause = false)
    }

    fun markChapterPausedOrCancelled(chapterId: Long, isPause: Boolean) {
        val prev = _chapterProgress.value[chapterId] ?: return
        updateChapterProgress(
            chapterId,
            prev.copy(
                isRunning = false,
                isPaused = isPause,
                lastError = if (isPause) "Paused — tap Resume to continue" else "Cancelled"
            )
        )
    }

    suspend fun performBackgroundChapterTranslation(
        mangaId: Long,
        chapterId: Long,
        chapterTitle: String,
        sourceLangHint: String,
        retryFailedOnly: Boolean,
        onProgress: suspend (ChapterTranslationProgress) -> Unit
    ): Boolean = withContext(Dispatchers.IO) {
        val chapter = db.chaptersByManga.value[mangaId]?.firstOrNull { it.chapterId == chapterId }
            ?: AndroidChapterEntity(chapterId, mangaId, "ch_$chapterId", chapterTitle)
        val prefDir = db.perMangaPrefs.value[mangaId]?.directionName?.let {
            runCatching { AndroidReadingDirection.valueOf(it) }.getOrNull()
        }
        val effectiveDir = prefDir ?: if (LanguageScriptDetector.normalizeLang(sourceLangHint) == "ja") {
            AndroidReadingDirection.RTL
        } else {
            runCatching { AndroidReadingDirection.valueOf(db.settings.value.defaultDirection) }
                .getOrDefault(AndroidReadingDirection.LTR)
        }
        val factory = chapterAccessorFactory ?: return@withContext false
        val accessor = factory(chapter).getOrNull() ?: return@withContext false

        accessor.use { src ->
            val total = src.pageCount
            val retrySet = if (retryFailedOnly) failedPagesByChapter[chapterId]?.toSet().orEmpty() else emptySet()
            var completed = 0
            var failed = 0
            var lastError: String? = null
            val contextLines = ArrayDeque<String>(8)

            try {
                for (i in 0 until total) {
                    currentCoroutineContext().ensureActive()
                    if (pauseChapterFlags.contains(chapterId)) {
                        markChapterPausedOrCancelled(chapterId, isPause = true)
                        return@use false
                    }
                    if (cancelChapterFlags.contains(chapterId)) {
                        markChapterPausedOrCancelled(chapterId, isPause = false)
                        return@use false
                    }

                    if (retryFailedOnly && retrySet.isNotEmpty() && i !in retrySet) {
                        val key = src.pageStableKey(i)
                        if (resolveBestTranslatedFile(key) != null || getMetadataForPage(key) != null) {
                            completed++
                            continue
                        }
                    }

                    val (bytes, sha) = src.loadPageBytesWithHash(i)
                    if (bytes.isEmpty()) {
                        failed++
                        failedPagesByChapter.getOrPut(chapterId) { ConcurrentHashMap.newKeySet() }.add(i)
                        lastError = "Page ${i + 1} image failed to load"
                        val p = ChapterTranslationProgress(chapterId, mangaId, completed, failed, total, i, AndroidTranslationStage.FAILED, true, false, true, 0L, lastError)
                        updateChapterProgress(chapterId, p)
                        onProgress(p)
                        continue
                    }

                    val key = src.pageStableKey(i)
                    val res = translatePage(
                        mangaId = mangaId,
                        chapter = chapter,
                        pageIndex = i,
                        pageKey = key,
                        imageBytes = bytes,
                        contentSha256 = sha,
                        sourceLangHint = sourceLangHint,
                        readingDirection = effectiveDir,
                        chapterContext = contextLines.toList(),
                        forceReprocess = retryFailedOnly && i in retrySet
                    )
                    res.onSuccess { st ->
                        completed++
                        failedPagesByChapter[chapterId]?.remove(i)
                        st.metadata?.regions?.takeLast(4)?.forEach { r ->
                            if (r.sourceText.isNotBlank()) {
                                if (contextLines.size >= 6) contextLines.removeFirst()
                                contextLines.addLast(r.sourceText)
                            }
                        }
                    }.onFailure { err ->
                        if (err is CancellationException) throw err
                        failed++
                        failedPagesByChapter.getOrPut(chapterId) { ConcurrentHashMap.newKeySet() }.add(i)
                        lastError = "p.${i + 1}: ${err.message ?: "error"}"
                    }

                    val lastMs = res.getOrNull()?.metadata?.processingMs ?: 0L
                    val p = ChapterTranslationProgress(
                        chapterId = chapterId,
                        mangaId = mangaId,
                        completedPages = completed,
                        failedPages = failed,
                        totalPages = total,
                        currentPageIndex = i,
                        currentStage = if (res.isSuccess) AndroidTranslationStage.COMPLETED else AndroidTranslationStage.FAILED,
                        isRunning = true,
                        isPaused = false,
                        isBackgroundWorker = true,
                        lastPageMs = lastMs,
                        lastError = lastError
                    )
                    updateChapterProgress(chapterId, p)
                    onProgress(p)
                }

                val doneProg = ChapterTranslationProgress(
                    chapterId = chapterId,
                    mangaId = mangaId,
                    completedPages = completed,
                    failedPages = failed,
                    totalPages = total,
                    currentPageIndex = (total - 1).coerceAtLeast(0),
                    currentStage = if (failed == 0) AndroidTranslationStage.COMPLETED else AndroidTranslationStage.FAILED,
                    isRunning = false,
                    isPaused = false,
                    isBackgroundWorker = true,
                    lastError = lastError
                )
                updateChapterProgress(chapterId, doneProg)
                completed > 0
            } finally {
                if (db.settings.value.translationProfile == AndroidAiPerformanceProfile.BATTERY_SAVER) {
                    releaseIdleMemory()
                }
            }
        }
    }

    // ==================== CACHE MANAGEMENT ====================

    fun totalCacheBytes(): Long =
        cacheRoot.walkTopDown().filter { it.isFile }.sumOf { it.length() }

    fun deleteChapterTranslation(chapterId: Long) {
        cancelChapterTranslation(chapterId)
        db.deleteTranslatedChapterRecords(chapterId)
        _pageStates.value = _pageStates.value.filterValues { it.metadata?.chapterId != chapterId }
        _chapterProgress.value = _chapterProgress.value - chapterId
        _completionEpoch.value = epochCounter.incrementAndGet()
    }

    suspend fun clearAllTranslationCache() = withContext(Dispatchers.IO) {
        db.clearTranslatedPageRecords()
        cacheRoot.deleteRecursively()
        cacheRoot.mkdirs()
        _pageStates.value = emptyMap()
        _completionEpoch.value = epochCounter.incrementAndGet()
    }

    // ==================== HELPERS ====================

    fun listLocalTranslatedArtifacts(chapterIdFilter: Long? = null): List<com.margacis2.kotatsu.companion.core.ProcessedArtifactDescriptorDto> {
        val devId = db.settings.value.deviceId.ifBlank { "android" }
        val mangaById = db.mangaList.value.associateBy { it.mangaId }
        val out = mutableListOf<com.margacis2.kotatsu.companion.core.ProcessedArtifactDescriptorDto>()
        for ((pageKey, rec) in db.translatedPages.value) {
            if (chapterIdFilter != null && rec.chapterId != chapterIdFilter) continue
            val f = File(rec.translatedPath)
            if (!f.exists() || f.length() <= 128L) continue
            val bytes = runCatching { f.readBytes() }.getOrNull() ?: continue
            val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            val manga = mangaById[rec.mangaId]
            val seriesKey = manga?.seriesKey ?: "manga_${rec.mangaId}"
            val metaJsonStr = rec.metadataJsonPath.takeIf { it.isNotBlank() }?.let { path ->
                runCatching { File(path).takeIf { it.exists() }?.readText() }.getOrNull()
            }
            out.add(
                com.margacis2.kotatsu.companion.core.ProcessedArtifactDescriptorDto(
                    artifactId = com.margacis2.kotatsu.companion.core.ProcessedArtifactSyncPlanner.buildStableArtifactId(
                        seriesKey = seriesKey,
                        chapterId = rec.chapterId,
                        pageIndex = rec.pageIndex,
                        pageContentSha256 = rec.contentSha256,
                        variant = com.margacis2.kotatsu.companion.core.ProcessedArtifactVariant.TRANSLATED,
                        targetLanguage = rec.targetLanguage
                    ),
                    seriesKey = seriesKey,
                    mangaId = rec.mangaId,
                    chapterId = rec.chapterId,
                    pageIndex = rec.pageIndex,
                    pageContentSha256 = rec.contentSha256,
                    variant = com.margacis2.kotatsu.companion.core.ProcessedArtifactVariant.TRANSLATED,
                    targetLanguage = rec.targetLanguage,
                    modelId = rec.translationProviderId,
                    artifactSha256 = sha,
                    sizeBytes = bytes.size.toLong(),
                    updatedAt = rec.createdAt,
                    sourceDeviceId = devId,
                    metadataJson = metaJsonStr
                )
            )
        }
        return out
    }

    fun installSyncedTranslatedArtifact(
        desc: com.margacis2.kotatsu.companion.core.ProcessedArtifactDescriptorDto,
        imageBytes: ByteArray,
        pageKey: String
    ): Result<File> = runCatching {
        com.margacis2.kotatsu.companion.core.ImageSecurityValidator.validateImageBytes(imageBytes)
        val actualSha = MessageDigest.getInstance("SHA-256").digest(imageBytes).joinToString("") { "%02x".format(it) }
        require(com.margacis2.kotatsu.companion.core.CompanionCrypto.constantTimeEquals(actualSha.lowercase(), desc.artifactSha256.lowercase())) {
            "Synced translated artifact failed SHA-256 verification"
        }
        val existing = db.translatedPages.value[pageKey]
        if (existing != null && existing.createdAt > desc.updatedAt && File(existing.translatedPath).exists()) {
            return@runCatching File(existing.translatedPath)
        }
        val syncDir = File(cacheRoot, "pc_synced/${desc.chapterId}/${desc.targetLanguage.ifBlank { "en" }}").apply { mkdirs() }
        val destImg = File(syncDir, "p_${desc.pageIndex.toString().padStart(4, '0')}.png")
        val tmpImg = File(syncDir, "${destImg.name}.tmp")
        tmpImg.writeBytes(imageBytes)
        if (destImg.exists()) destImg.delete()
        if (!tmpImg.renameTo(destImg)) {
            tmpImg.copyTo(destImg, overwrite = true)
            tmpImg.delete()
        }
        val metaFile = File(syncDir, "p_${desc.pageIndex.toString().padStart(4, '0')}.json")
        val parsedMeta = desc.metadataJson?.takeIf { it.isNotBlank() }?.let { raw ->
            runCatching { json.decodeFromString<PageTranslationMetadata>(raw) }.getOrNull()
        } ?: PageTranslationMetadata(
            mangaId = desc.mangaId,
            chapterId = desc.chapterId,
            pageIndex = desc.pageIndex,
            contentSha256 = desc.pageContentSha256,
            imageWidth = 0,
            imageHeight = 0,
            detectedLanguage = "auto",
            targetLanguage = desc.targetLanguage.ifBlank { "en" },
            detectorModelId = "synced",
            ocrModelId = "synced",
            translationProviderId = desc.modelId.ifBlank { "synced" },
            inpaintModelId = "synced",
            inpaintingApplied = true,
            processingMs = 0L,
            regions = emptyList(),
            createdAt = desc.updatedAt
        )
        metaFile.writeText(json.encodeToString(parsedMeta))
        persistDbRecord(pageKey, parsedMeta, destImg, null, metaFile)
        updatePageState(
            pageKey,
            PageTranslationUiState(
                pageKey = pageKey,
                stage = AndroidTranslationStage.COMPLETED,
                isRunning = false,
                statusDetail = "Synced (${parsedMeta.targetLanguage.uppercase()})",
                metadata = parsedMeta,
                translatedImagePath = destImg.absolutePath
            )
        )
        _completionEpoch.value = epochCounter.incrementAndGet()
        destImg
    }

    private fun failPage(
        pageKey: String,
        stage: AndroidTranslationStage,
        message: String,
        partialRegions: List<TranslatedTextRegion> = emptyList()
    ): Result<PageTranslationUiState> {
        val classified = com.margacis2.kotatsu.companion.core.AiErrorClassifier.classify(rawMessage = message, contextHint = stage.label)
        val friendly = "${classified.category.title}: ${classified.userMessage}"
        val failure = TranslationStageFailure(stage, friendly, partialRegions)
        val st = PageTranslationUiState(
            pageKey = pageKey,
            stage = AndroidTranslationStage.FAILED,
            isRunning = false,
            statusDetail = friendly,
            error = failure
        )
        updatePageState(pageKey, st)
        return Result.failure(IllegalStateException(friendly))
    }

    private fun persistDbRecord(
        pageKey: String,
        meta: PageTranslationMetadata,
        renderedFile: File?,
        inpaintFile: File?,
        metaFile: File
    ) {
        db.saveTranslatedPageRecord(
            AndroidTranslatedPageRecord(
                id = sha256Short("${pageKey}|${meta.contentSha256}"),
                pageKey = pageKey,
                mangaId = meta.mangaId,
                chapterId = meta.chapterId,
                pageIndex = meta.pageIndex,
                contentSha256 = meta.contentSha256,
                detectedLanguage = meta.detectedLanguage,
                targetLanguage = meta.targetLanguage,
                ocrModelId = meta.ocrModelId,
                translationProviderId = meta.translationProviderId,
                inpaintModelId = meta.inpaintModelId,
                inpaintingApplied = meta.inpaintingApplied,
                translatedPath = renderedFile?.absolutePath.orEmpty(),
                inpaintedPath = inpaintFile?.absolutePath.orEmpty(),
                metadataJsonPath = metaFile.absolutePath,
                blockCount = meta.regions.size,
                processingMs = meta.processingMs,
                createdAt = meta.createdAt
            )
        )
    }

    private fun pageCacheDir(id: TranslationTaskIdentity): File =
        File(cacheRoot, "pages/${sha256Short(id.finalConfigKey())}/${sha256Short(id.pageKey())}")

    private fun stageOcrDir(id: TranslationTaskIdentity): File =
        File(cacheRoot, "stages_ocr/${sha256Short(id.ocrKey())}/${sha256Short(id.pageKey())}")

    private fun stageInpaintDir(id: TranslationTaskIdentity): File =
        File(cacheRoot, "stages_inpaint/${sha256Short(id.inpaintKey())}/${sha256Short(id.pageKey())}")

    private fun isValidImageFile(file: File): Boolean {
        if (!file.exists() || !file.isFile || file.length() <= 256L) return false
        return runCatching {
            RandomAccessFile(file, "r").use { raf ->
                val len = raf.length()
                if (len < 32L) return false
                val hdr = ByteArray(8)
                raf.readFully(hdr)
                val isPng = hdr[0] == 0x89.toByte() && hdr[1] == 0x50.toByte() &&
                    hdr[2] == 0x4E.toByte() && hdr[3] == 0x47.toByte() &&
                    hdr[4] == 0x0D.toByte() && hdr[5] == 0x0A.toByte() &&
                    hdr[6] == 0x1A.toByte() && hdr[7] == 0x0A.toByte()
                if (isPng) {
                    if (len < 44L) return false
                    raf.seek(len - 12L)
                    val iend = ByteArray(12)
                    raf.readFully(iend)
                    // Complete PNGs must end with the 12-byte IEND chunk so truncated PNGs never decode half-black
                    return iend[0] == 0x00.toByte() && iend[1] == 0x00.toByte() &&
                        iend[2] == 0x00.toByte() && iend[3] == 0x00.toByte() &&
                        iend[4] == 0x49.toByte() && iend[5] == 0x45.toByte() &&
                        iend[6] == 0x4E.toByte() && iend[7] == 0x44.toByte() &&
                        iend[8] == 0xAE.toByte() && iend[9] == 0x42.toByte() &&
                        iend[10] == 0x60.toByte() && iend[11] == 0x82.toByte()
                }
                true
            }
        }.getOrDefault(false)
    }

    private fun savePngAtomically(bmp: Bitmap, dest: File) {
        dest.parentFile?.mkdirs()
        val tmp = File(dest.parentFile, "${dest.name}.${System.nanoTime()}.${Thread.currentThread().id}.tmp")
        try {
            val ok = FileOutputStream(tmp).use { fos ->
                val written = bmp.compress(Bitmap.CompressFormat.PNG, 95, fos)
                if (written) {
                    fos.flush()
                    runCatching { fos.fd.sync() }
                }
                written
            }
            check(ok && isValidImageFile(tmp)) { "Failed to write complete PNG image." }
            if (dest.exists()) dest.delete()
            check(tmp.renameTo(dest)) { "Failed to commit PNG file ${dest.name}" }
            enforceTranslationCacheLimitLocked()
        } finally {
            if (tmp.exists()) runCatching { tmp.delete() }
        }
    }

    private fun enforceTranslationCacheLimitLocked() {
        val maxMb = db.settings.value.aiCacheMaxSizeMb
        if (maxMb <= 0) return
        val maxBytes = maxMb.toLong() * 1024L * 1024L
        val dirs = listOf(
            File(db.appFilesDir, "translation/cache"),
            File(db.appFilesDir, "colorization/cache"),
            File(db.appFilesDir, "panel_cache")
        )
        val files = dirs.filter { it.exists() }.flatMap { it.walkTopDown().filter { f -> f.isFile }.toList() }
        var total = files.sumOf { it.length() }
        if (total <= maxBytes) return
        for (f in files.sortedBy { it.lastModified() }) {
            if (total <= maxBytes) break
            val len = f.length()
            if (runCatching { f.delete() }.getOrDefault(false)) total -= len
        }
    }

    private fun decodeBoundedBitmap(bytes: ByteArray, maxDim: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        val isTall = bounds.outHeight > bounds.outWidth * 2.4f
        val maxBytes = maxDim.toLong() * maxDim.toLong() * 4L
        if (isTall) {
            val maxW = maxDim.coerceAtMost(1440)
            while ((bounds.outWidth / sample) > maxW || ((bounds.outWidth / sample).toLong() * (bounds.outHeight / sample).toLong() * 4L) > maxBytes) {
                sample *= 2
            }
        } else {
            while (maxOf(bounds.outWidth / sample, bounds.outHeight / sample) > maxDim) sample *= 2
        }
        return BitmapFactory.decodeByteArray(
            bytes,
            0,
            bytes.size,
            BitmapFactory.Options().apply {
                inSampleSize = sample.coerceAtLeast(1)
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
        )
    }

    private fun sha256Short(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }.take(24)

    val lastTranslationProfile = MutableStateFlow<com.margacis2.kotatsu.companion.core.AiPipelineStageProfile?>(null)

    companion object {
        @Volatile
        private var instance: MangaTranslationManager? = null

        fun getInstance(context: Context): MangaTranslationManager {
            val appCtx = context.applicationContext
            return instance ?: synchronized(this) {
                instance ?: MangaTranslationManager(appCtx, KotatsuAndroidDatabase.getInstance(appCtx)).also {
                    instance = it
                }
            }
        }
    }
}
