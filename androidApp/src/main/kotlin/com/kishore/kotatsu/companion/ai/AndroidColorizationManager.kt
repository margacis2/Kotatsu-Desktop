package com.kishore.kotatsu.companion.ai

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.app.ActivityManager
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.os.StatFs
import android.provider.MediaStore
import com.kishore.kotatsu.companion.core.colorization.*
import com.kishore.kotatsu.companion.data.AndroidColorizedPageRecord
import com.kishore.kotatsu.companion.data.AndroidExecutionPreference
import com.kishore.kotatsu.companion.data.CompanionDatabase
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.security.MessageDigest
import java.util.EnumSet
import java.util.concurrent.TimeUnit
import kotlin.math.max

sealed interface AndroidModelDownloadState {
    data object NotDownloaded : AndroidModelDownloadState
    data class Downloading(val downloadedBytes: Long, val totalBytes: Long) : AndroidModelDownloadState
    data class Paused(val downloadedBytes: Long, val totalBytes: Long) : AndroidModelDownloadState
    data object Verifying : AndroidModelDownloadState
    data object Ready : AndroidModelDownloadState
    data class Error(val message: String) : AndroidModelDownloadState
}

data class AndroidChapterColorProgress(
    val completed: Int,
    val total: Int,
    val isRunning: Boolean,
    val lastInferenceMs: Long = 0L,
    val errorMessage: String? = null
)

data class DeviceHardwareCapability(
    val totalRamMb: Long,
    val availRamMb: Long,
    val cpuCores: Int,
    val supportsNnapi: Boolean,
    val thermalStatusLabel: String
)

class AndroidColorizationManager(
    private val context: Context,
    private val db: CompanionDatabase
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inferenceSemaphore = Semaphore(1)

    private val modelsDir = File(db.appFilesDir, "colorization_models").apply { mkdirs() }
    private val cacheDir = File(db.appFilesDir, "colorization_cache").apply { mkdirs() }

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    val availableModels: List<SharedModelSpec> = SharedColorizationCatalog.models

    private val _modelStates = MutableStateFlow<Map<String, AndroidModelDownloadState>>(
        availableModels.associate { spec ->
            val ready = isSpecReadyOnDisk(spec)
            val dlSoFar = computeDownloadedOrPartialBytes(spec)
            val hasPart = spec.allFiles().any { c ->
                val p = componentPartFile(spec, c)
                p.exists() && p.length() > 0L
            } || (!ready && dlSoFar > 0L)
            val st = when {
                ready -> AndroidModelDownloadState.Ready
                hasPart -> AndroidModelDownloadState.Paused(dlSoFar, spec.expectedSizeBytes)
                else -> AndroidModelDownloadState.NotDownloaded
            }
            spec.id to st
        }
    )
    val modelStates: StateFlow<Map<String, AndroidModelDownloadState>> = _modelStates.asStateFlow()

    private val _chapterProgress = MutableStateFlow<Map<Long, AndroidChapterColorProgress>>(emptyMap())
    val chapterProgress: StateFlow<Map<Long, AndroidChapterColorProgress>> = _chapterProgress.asStateFlow()

    private val _lastDiagnostics = MutableStateFlow<SharedColorizationDiagnostics?>(null)
    val lastDiagnostics: StateFlow<SharedColorizationDiagnostics?> = _lastDiagnostics.asStateFlow()

    private val _lastProviderNote = MutableStateFlow<String?>(null)
    val lastProviderNote: StateFlow<String?> = _lastProviderNote.asStateFlow()

    private val activeDownloads = mutableMapOf<String, Job>()
    private val pausedDownloads = mutableSetOf<String>()
    private val activeChapterJobs = mutableMapOf<Long, Job>()

    private var ortSession: OrtSession? = null
    private var cachedSessionKey: String? = null
    private var activeProviderLabel: String = "CPUExecutionProvider"

    fun inspectDeviceHardware(): DeviceHardwareCapability {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val mi = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(mi)
        val totalRamMb = mi.totalMem / (1024L * 1024L)
        val availRamMb = mi.availMem / (1024L * 1024L)
        val thermalLabel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            when (pm?.currentThermalStatus) {
                PowerManager.THERMAL_STATUS_NONE -> "Cool"
                PowerManager.THERMAL_STATUS_LIGHT -> "Warm"
                PowerManager.THERMAL_STATUS_MODERATE -> "Moderate"
                PowerManager.THERMAL_STATUS_SEVERE, PowerManager.THERMAL_STATUS_CRITICAL -> "Hot (Throttling active)"
                else -> "Normal"
            }
        } else "Normal"
        return DeviceHardwareCapability(
            totalRamMb = totalRamMb,
            availRamMb = availRamMb,
            cpuCores = Runtime.getRuntime().availableProcessors(),
            supportsNnapi = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1,
            thermalStatusLabel = thermalLabel
        )
    }

    fun isModelReady(modelId: String): Boolean = isSpecReadyOnDisk(SharedColorizationCatalog.getSpec(modelId))

    fun modelDir(spec: SharedModelSpec): File =
        if (spec.modelSubdir.isNotBlank()) File(modelsDir, spec.modelSubdir).apply { mkdirs() } else modelsDir

    fun modelFile(spec: SharedModelSpec): File = File(modelDir(spec), spec.fileName)
    private fun componentFile(spec: SharedModelSpec, comp: SharedModelComponentFile): File = File(modelDir(spec), comp.fileName)
    private fun componentPartFile(spec: SharedModelSpec, comp: SharedModelComponentFile): File = File(modelDir(spec), "${comp.fileName}.part")

    private fun isSpecReadyOnDisk(spec: SharedModelSpec): Boolean =
        spec.allFiles().all { comp ->
            val f = componentFile(spec, comp)
            f.exists() && f.length() == comp.expectedSizeBytes
        }

    private fun computeDownloadedOrPartialBytes(spec: SharedModelSpec): Long =
        spec.allFiles().sumOf { comp ->
            val f = componentFile(spec, comp)
            if (f.exists() && f.length() == comp.expectedSizeBytes) comp.expectedSizeBytes
            else {
                val p = componentPartFile(spec, comp)
                if (p.exists()) p.length() else 0L
            }
        }

    fun freeStorageBytes(): Long = StatFs(modelsDir.absolutePath).availableBytes

    fun totalCacheBytes(): Long =
        cacheDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }

    fun totalModelsBytes(): Long =
        modelsDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }

    fun startOrResumeDownload(modelId: String) {
        val spec = SharedColorizationCatalog.getSpec(modelId)
        if (isModelReady(modelId)) {
            _modelStates.value = _modelStates.value + (modelId to AndroidModelDownloadState.Ready)
            return
        }
        val remainingNeeded = (spec.expectedSizeBytes - computeDownloadedOrPartialBytes(spec)).coerceAtLeast(0L)
        val free = freeStorageBytes()
        if (free < remainingNeeded + 50L * 1024L * 1024L) {
            _modelStates.value = _modelStates.value + (modelId to AndroidModelDownloadState.Error(
                "Need ${remainingNeeded / (1024 * 1024)} MB (+50 MB headroom), only ${free / (1024 * 1024)} MB free."
            ))
            return
        }
        pausedDownloads.remove(modelId)
        activeDownloads[modelId]?.cancel()
        activeDownloads[modelId] = scope.launch {
            try {
                modelDir(spec).mkdirs()
                val components = spec.allFiles()
                var completedOffset = 0L

                for (comp in components) {
                    val dest = componentFile(spec, comp)
                    val part = componentPartFile(spec, comp)
                    if (dest.exists() && dest.length() == comp.expectedSizeBytes) {
                        if (computeSha256(dest).equals(comp.sha256, ignoreCase = true)) {
                            completedOffset += comp.expectedSizeBytes
                            _modelStates.value = _modelStates.value + (
                                modelId to AndroidModelDownloadState.Downloading(completedOffset, spec.expectedSizeBytes)
                            )
                            continue
                        }
                        dest.delete()
                    }

                    var existing = if (part.exists()) part.length() else 0L
                    val reqBuilder = Request.Builder().url(comp.downloadUrl)
                    if (existing > 0L) reqBuilder.header("Range", "bytes=$existing-")
                    httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                        if (resp.code == 416) {
                            part.delete()
                            existing = 0L
                        } else if (!resp.isSuccessful && resp.code != 206) {
                            error("HTTP ${resp.code}")
                        }
                        val body = resp.body
                        val append = resp.code == 206 && existing > 0L
                        if (!append) {
                            existing = 0L
                            part.delete()
                        }
                        RandomAccessFile(part, "rw").use { raf ->
                            raf.seek(existing)
                            body.byteStream().use { input ->
                                val buf = ByteArray(32 * 1024)
                                var dl = existing
                                while (true) {
                                    if (modelId in pausedDownloads) {
                                        _modelStates.value = _modelStates.value + (
                                            modelId to AndroidModelDownloadState.Paused(
                                                (completedOffset + dl).coerceAtMost(spec.expectedSizeBytes),
                                                spec.expectedSizeBytes
                                            )
                                        )
                                        return@launch
                                    }
                                    ensureActive()
                                    val n = input.read(buf)
                                    if (n == -1) break
                                    raf.write(buf, 0, n)
                                    dl += n
                                    _modelStates.value = _modelStates.value + (
                                        modelId to AndroidModelDownloadState.Downloading(
                                            (completedOffset + dl).coerceAtMost(spec.expectedSizeBytes),
                                            spec.expectedSizeBytes
                                        )
                                    )
                                }
                            }
                        }
                    }
                    _modelStates.value = _modelStates.value + (modelId to AndroidModelDownloadState.Verifying)
                    val sha = computeSha256(part)
                    if (!sha.equals(comp.sha256, ignoreCase = true)) {
                        part.delete()
                        error("SHA-256 verification failed for ${comp.fileName}.")
                    }
                    if (dest.exists()) dest.delete()
                    if (!part.renameTo(dest)) {
                        part.copyTo(dest, overwrite = true)
                        part.delete()
                    }
                    completedOffset += comp.expectedSizeBytes
                }
                _modelStates.value = _modelStates.value + (modelId to AndroidModelDownloadState.Ready)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _modelStates.value = _modelStates.value + (modelId to AndroidModelDownloadState.Error(e.message ?: "Download failed"))
            } finally {
                activeDownloads.remove(modelId)
            }
        }
    }

    fun pauseDownload(modelId: String) {
        pausedDownloads.add(modelId)
        activeDownloads[modelId]?.cancel()
        val spec = SharedColorizationCatalog.getSpec(modelId)
        _modelStates.value = _modelStates.value + (modelId to AndroidModelDownloadState.Paused(
            computeDownloadedOrPartialBytes(spec), spec.expectedSizeBytes
        ))
    }

    fun deleteModel(modelId: String) {
        pausedDownloads.add(modelId)
        activeDownloads[modelId]?.cancel()
        val spec = SharedColorizationCatalog.getSpec(modelId)
        if (cachedSessionKey?.startsWith(modelFile(spec).absolutePath) == true) {
            runCatching { ortSession?.close() }
            ortSession = null
            cachedSessionKey = null
        }
        val protectedPaths = availableModels
            .filter { it.id != modelId && isSpecReadyOnDisk(it) }
            .flatMap { other -> other.allFiles().map { componentFile(other, it).absolutePath } }
            .toSet()
        spec.allFiles().forEach { comp ->
            val target = componentFile(spec, comp)
            if (target.absolutePath !in protectedPaths) {
                target.delete()
            }
            componentPartFile(spec, comp).delete()
        }
        if (spec.modelSubdir.isNotBlank()) {
            val dir = modelDir(spec)
            if (dir.listFiles().isNullOrEmpty()) dir.delete()
        }
        _modelStates.value = _modelStates.value + (modelId to AndroidModelDownloadState.NotDownloaded)
    }

    fun getCachedColorizedFile(
        pageKey: String,
        modelId: String = db.settings.value.activeColorModelId,
        presetName: String = db.settings.value.colorPresetName,
        styleName: String = db.settings.value.colorStyleName
    ): File? {
        val dirKey = "${modelId}_${presetName}_$styleName"
        val hash = sha256Short(pageKey)
        val f = File(File(cacheDir, dirKey), "$hash.png")
        return f.takeIf { it.exists() && it.length() > 0L }
    }

    suspend fun colorizePage(
        pageKey: String,
        imageBytes: ByteArray,
        forceReprocess: Boolean = false
    ): Result<Pair<File, SharedColorizationDiagnostics>> = withContext(Dispatchers.IO) {
        runCatching {
            val s = db.settings.value
            val spec = SharedColorizationCatalog.getSpec(s.activeColorModelId)
            require(isModelReady(spec.id)) { "Model '${spec.name}' is not downloaded yet." }

            val preset = runCatching { SharedContentPreset.valueOf(s.colorPresetName) }.getOrDefault(SharedContentPreset.AUTO)
            val resolvedPreset = if (preset == SharedContentPreset.AUTO) SharedContentPreset.MANGA else preset
            val style = runCatching { SharedColorStyle.valueOf(s.colorStyleName) }.getOrDefault(SharedColorStyle.NATURAL_ANIME)
            val execPref = runCatching { AndroidExecutionPreference.valueOf(s.executionPref) }.getOrDefault(AndroidExecutionPreference.AUTO)

            val outFile = File(File(cacheDir, "${spec.id}_${s.colorPresetName}_${s.colorStyleName}"), "${sha256Short(pageKey)}.png")
            val sourceBitmap = decodeBoundedBitmap(imageBytes, maxSide = 1600)
                ?: error("Unable to decode manga page image")

            try {
                val origW = sourceBitmap.width
                val origH = sourceBitmap.height
                val origPixels = IntArray(origW * origH)
                sourceBitmap.getPixels(origPixels, 0, origW, 0, 0, origW, origH)
                val pageAnalysis = ColorizationPixelCore.analyzeSourcePage(origPixels, origW, origH)

                if (!forceReprocess && outFile.exists() && outFile.length() > 0L) {
                    val cachedBmp = BitmapFactory.decodeFile(outFile.absolutePath)
                    if (cachedBmp != null) {
                        val genPixels = IntArray(cachedBmp.width * cachedBmp.height)
                        val scaledGen = if (cachedBmp.width != origW || cachedBmp.height != origH) {
                            Bitmap.createScaledBitmap(cachedBmp, origW, origH, true)
                        } else cachedBmp
                        scaledGen.getPixels(genPixels, 0, origW, 0, 0, origW, origH)
                        val diag = ColorizationPixelCore.computeDiagnostics(
                            origArgb = origPixels, genArgb = genPixels, w = origW, h = origH,
                            modelName = spec.name, styleName = style.label, presetName = resolvedPreset.label,
                            executionProvider = if (pageAnalysis.isBlankOrUniform) "Blank Page (Preserved)" else "Cached",
                            processedW = cachedBmp.width, processedH = cachedBmp.height,
                            inputShape = longArrayOf(), outputShape = longArrayOf(), inferenceMs = 0L
                        )
                        if (scaledGen !== cachedBmp) scaledGen.recycle()
                        cachedBmp.recycle()
                        _lastDiagnostics.value = diag
                        return@runCatching outFile to diag
                    }
                }

                if (pageAnalysis.isBlankOrUniform) {
                    val diag = ColorizationPixelCore.computeDiagnostics(
                        origArgb = origPixels, genArgb = origPixels, w = origW, h = origH,
                        modelName = spec.name, styleName = style.label, presetName = resolvedPreset.label,
                        executionProvider = "Blank Page (Preserved)",
                        processedW = origW, processedH = origH,
                        inputShape = longArrayOf(), outputShape = longArrayOf(), inferenceMs = 0L
                    )
                    _lastDiagnostics.value = diag
                    outFile.parentFile?.mkdirs()
                    val tmp = File(outFile.parentFile, "${outFile.name}.tmp")
                    FileOutputStream(tmp).buffered(32 * 1024).use { fos ->
                        sourceBitmap.compress(Bitmap.CompressFormat.PNG, 100, fos)
                    }
                    if (outFile.exists()) outFile.delete()
                    if (!tmp.renameTo(outFile)) {
                        tmp.copyTo(outFile, overwrite = true)
                        tmp.delete()
                    }
                    return@runCatching outFile to diag
                }

                inferenceSemaphore.withPermit {
                    ensureActive()
                    val hw = inspectDeviceHardware()
                    if (spec.minRamGb >= 6 && hw.availRamMb < 1100L) {
                        error("Available RAM (${hw.availRamMb} MB) is too low for ${spec.name}. Choose a Lightweight or Balanced model.")
                    }
                    // Memory-aware resolution clamp on lower-RAM phones
                    val safeLongSide = when {
                        hw.totalRamMb <= 3500L -> minOf(s.colorLongSide, 448)
                        hw.totalRamMb <= 6000L -> minOf(s.colorLongSide, 576)
                        else -> s.colorLongSide.coerceIn(256, 768)
                    }

                    val prepared = ColorizationPixelCore.prepareInputs(
                        argbPixels = origPixels,
                        origW = origW,
                        origH = origH,
                        spec = spec,
                        longSide = safeLongSide,
                        style = style,
                        customPalette = SharedCustomPalette(),
                        preset = resolvedPreset
                    )

                    val t0 = System.currentTimeMillis()
                    val (outFloats, outShape) = runOnnxInference(
                        modelFile = modelFile(spec),
                        spec = spec,
                        inputData = prepared.mainTensor,
                        inputShape = prepared.mainShape,
                        smallData = prepared.smallTensor,
                        origPixels = origPixels,
                        origW = origW,
                        origH = origH,
                        threads = s.cpuThreads.coerceIn(1, max(1, hw.cpuCores)),
                        execPref = execPref
                    )
                    val infMs = System.currentTimeMillis() - t0

                    val coloredPixels = ColorizationPixelCore.decodeAndRestoreInk(
                        output = outFloats,
                        prepared = prepared,
                        spec = spec,
                        origArgb = origPixels,
                        origW = origW,
                        origH = origH,
                        preserveLineArt = s.colorPreserveLineArt,
                        style = style,
                        customPalette = SharedCustomPalette(),
                        preset = resolvedPreset
                    )

                    val diag = ColorizationPixelCore.computeDiagnostics(
                        origArgb = origPixels,
                        genArgb = coloredPixels,
                        w = origW,
                        h = origH,
                        modelName = spec.name,
                        styleName = style.label,
                        presetName = resolvedPreset.label,
                        executionProvider = activeProviderLabel,
                        processedW = prepared.contentW,
                        processedH = prepared.contentH,
                        inputShape = prepared.mainShape,
                        outputShape = outShape,
                        inferenceMs = infMs
                    )
                    _lastDiagnostics.value = diag

                    if (!pageAnalysis.isAlreadyColored && diag.coloredPixelPercent < 0.5f && diag.changedPixelPercent < 1.0f) {
                        error("No meaningful color change detected (${String.format("%.1f", diag.coloredPixelPercent)}%). Try another model.")
                    }

                    val finalPixels = if (pageAnalysis.isAlreadyColored && diag.changedPixelPercent < 1.0f) origPixels else coloredPixels
                    val outBmp = Bitmap.createBitmap(origW, origH, Bitmap.Config.ARGB_8888)
                    outBmp.setPixels(finalPixels, 0, origW, 0, 0, origW, origH)
                    outFile.parentFile?.mkdirs()
                    val tmp = File(outFile.parentFile, "${outFile.name}.tmp")
                    FileOutputStream(tmp).buffered(32 * 1024).use { fos ->
                        outBmp.compress(Bitmap.CompressFormat.PNG, 100, fos)
                    }
                    outBmp.recycle()
                    if (outFile.exists()) outFile.delete()
                    if (!tmp.renameTo(outFile)) {
                        tmp.copyTo(outFile, overwrite = true)
                        tmp.delete()
                    }
                    db.saveColorizedPageRecord(
                        AndroidColorizedPageRecord(
                            id = "${sha256Short(pageKey)}_${spec.id}_${style.name}",
                            pageKey = pageKey,
                            modelId = spec.id,
                            presetName = resolvedPreset.name,
                            styleName = style.name,
                            outputPath = outFile.absolutePath,
                            createdAt = System.currentTimeMillis()
                        )
                    )
                    outFile to diag
                }
            } finally {
                sourceBitmap.recycle()
            }
        }
    }

    fun startChapterColorization(
        chapterId: Long,
        pages: List<Pair<String, suspend () -> ByteArray>>,
        onPageReady: (String, File) -> Unit = { _, _ -> }
    ) {
        if (pages.isEmpty()) return
        activeChapterJobs[chapterId]?.cancel()
        _chapterProgress.value = _chapterProgress.value + (
            chapterId to AndroidChapterColorProgress(0, pages.size, isRunning = true)
        )
        activeChapterJobs[chapterId] = scope.launch {
            var skippedPages = 0
            var lastSkipReason: String? = null
            var lastMs = 0L
            try {
                pages.forEachIndexed { idx, (key, loader) ->
                    ensureActive()
                    // Thermal throttle yield on warm devices
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
                        val status = pm?.currentThermalStatus ?: PowerManager.THERMAL_STATUS_NONE
                        if (status >= PowerManager.THERMAL_STATUS_SEVERE) {
                            delay(1200L)
                        }
                    }

                    val cached = getCachedColorizedFile(key)
                    if (cached != null) {
                        onPageReady(key, cached)
                    } else {
                        try {
                            val bytes = loader()
                            val res = colorizePage(key, bytes)
                            res.onSuccess { (file, diag) ->
                                lastMs = diag.inferenceMs
                                onPageReady(key, file)
                            }.onFailure { err ->
                                if (err is CancellationException) throw err
                                skippedPages++
                                lastSkipReason = "Page ${idx + 1}: ${err.message ?: "failed"}"
                            }
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (t: Throwable) {
                            skippedPages++
                            lastSkipReason = "Page ${idx + 1}: ${t.message ?: "failed"}"
                        }
                    }
                    _chapterProgress.value = _chapterProgress.value + (
                        chapterId to AndroidChapterColorProgress(idx + 1, pages.size, isRunning = true, lastInferenceMs = lastMs)
                    )
                }
                val summaryErr = when {
                    skippedPages >= pages.size -> lastSkipReason ?: "No pages could be colorized"
                    skippedPages > 0 -> "Skipped $skippedPages page(s): ${lastSkipReason.orEmpty()}"
                    else -> null
                }
                _chapterProgress.value = _chapterProgress.value + (
                    chapterId to AndroidChapterColorProgress(pages.size, pages.size, isRunning = false, lastInferenceMs = lastMs, errorMessage = summaryErr)
                )
            } catch (e: CancellationException) {
                _chapterProgress.value = _chapterProgress.value - chapterId
                throw e
            } catch (e: Exception) {
                _chapterProgress.value = _chapterProgress.value + (
                    chapterId to AndroidChapterColorProgress(
                        completed = _chapterProgress.value[chapterId]?.completed ?: 0,
                        total = pages.size,
                        isRunning = false,
                        errorMessage = e.message ?: "Batch colorization failed"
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

    fun exportPageToGallery(sourceFile: File, displayTitle: String): Result<String> = runCatching {
        require(sourceFile.exists()) { "Colorized page file not found." }
        val fileName = "${displayTitle.replace(Regex("[^a-zA-Z0-9._-]"), "_").take(50)}_${System.currentTimeMillis()}.png"
        val resolver = context.contentResolver
        val cv = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/KotatsuCompanion")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv)
            ?: error("Could not allocate MediaStore image entry.")
        resolver.openOutputStream(uri)?.use { out ->
            sourceFile.inputStream().use { input -> input.copyTo(out) }
        } ?: error("Cannot write image output stream.")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            cv.clear()
            cv.put(MediaStore.Images.Media.IS_PENDING, 0)
            resolver.update(uri, cv, null, null)
        }
        "Pictures/KotatsuCompanion/$fileName"
    }

    @Synchronized
    private fun getOrCreateOrtSession(
        modelFile: File,
        threads: Int,
        execPref: AndroidExecutionPreference
    ): OrtSession {
        val key = "${modelFile.absolutePath}|$threads|${execPref.name}"
        val existing = ortSession
        if (existing != null && cachedSessionKey == key) return existing
        runCatching { existing?.close() }
        ortSession = null

        val env = OrtEnvironment.getEnvironment()
        fun buildOpts(mode: AndroidExecutionPreference): OrtSession.SessionOptions =
            OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(threads)
                setInterOpNumThreads(1)
                setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL)
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                when (mode) {
                    AndroidExecutionPreference.NNAPI -> {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                            addNnapi()
                        }
                    }
                    AndroidExecutionPreference.XNNPACK -> {
                        runCatching {
                            addXnnpack(mapOf("intra_op_num_threads" to threads.toString()))
                        }
                    }
                    AndroidExecutionPreference.AUTO -> {
                        val nnapiOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                            runCatching { addNnapi() }.isSuccess
                        } else false
                        if (!nnapiOk) {
                            runCatching { addXnnpack(mapOf("intra_op_num_threads" to threads.toString())) }
                        }
                    }
                    AndroidExecutionPreference.CPU_ONLY -> Unit
                }
            }

        // Try preferred hardware provider first; verify cleanly and fall back to CPU if unsupported operators exist
        var fallbackNote: String? = null
        val created: OrtSession = if (execPref != AndroidExecutionPreference.CPU_ONLY) {
            runCatching {
                val opts = buildOpts(execPref)
                activeProviderLabel = when (execPref) {
                    AndroidExecutionPreference.NNAPI, AndroidExecutionPreference.AUTO -> "NNAPI/XNNPACK"
                    AndroidExecutionPreference.XNNPACK -> "XNNPACK"
                    AndroidExecutionPreference.CPU_ONLY -> "CPU"
                }
                env.createSession(modelFile.absolutePath, opts)
            }.getOrElse { hwErr ->
                fallbackNote = "Fell back to CPU (${hwErr.message?.take(60) ?: "operator unsupported on NPU/GPU"})"
                activeProviderLabel = "CPUExecutionProvider"
                val cpuOpts = buildOpts(AndroidExecutionPreference.CPU_ONLY)
                env.createSession(modelFile.absolutePath, cpuOpts)
            }
        } else {
            activeProviderLabel = "CPUExecutionProvider"
            env.createSession(modelFile.absolutePath, buildOpts(AndroidExecutionPreference.CPU_ONLY))
        }

        _lastProviderNote.value = fallbackNote
        ortSession = created
        cachedSessionKey = key
        return created
    }

    private fun runOnnxInference(
        modelFile: File,
        spec: SharedModelSpec,
        inputData: FloatArray,
        inputShape: LongArray,
        smallData: FloatArray?,
        origPixels: IntArray? = null,
        origW: Int = 0,
        origH: Int = 0,
        threads: Int,
        execPref: AndroidExecutionPreference
    ): Pair<FloatArray, LongArray> {
        val env = OrtEnvironment.getEnvironment()
        val session = try {
            getOrCreateOrtSession(modelFile, threads, execPref)
        } catch (err: Exception) {
            // Emergency CPU retry if cached/chosen EP rejected at creation
            activeProviderLabel = "CPUExecutionProvider"
            getOrCreateOrtSession(modelFile, threads, AndroidExecutionPreference.CPU_ONLY)
        }

        val resolvedIn = if (session.inputNames.contains(spec.inputName)) spec.inputName else session.inputNames.first()
        val tensors = mutableListOf<OnnxTensor>()
        try {
            val feed = linkedMapOf<String, OnnxTensor>()
            feed[resolvedIn] = createTypedTensor(env, session, resolvedIn, inputData, inputShape, tensors)

            if (smallData != null && session.inputNames.contains("small")) {
                feed["small"] = createTypedTensor(env, session, "small", smallData, longArrayOf(1L, 1L, 256L, 256L), tensors)
            }
            if (session.inputNames.contains("tokens")) {
                val nullFile = File(modelDir(spec), "null-tokens.bin")
                val tokData = if (nullFile.exists() && nullFile.length() >= 16384L * 4L) {
                    val bytes = nullFile.readBytes()
                    val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
                    FloatArray(16384) { bb.float }
                } else {
                    FloatArray(64 * 256)
                }
                feed["tokens"] = createTypedTensor(env, session, "tokens", tokData, longArrayOf(1L, 64L, 256L), tensors)
            }
            if (session.inputNames.contains("brake")) {
                feed["brake"] = createTypedTensor(env, session, "brake", floatArrayOf(1.0f), longArrayOf(1L), tensors)
            }
            if (spec.adapterType == SharedAdapterType.MANGA_LIGHT_V6_SAM && origPixels != null && origW > 0 && origH > 0) {
                val samFile = File(modelDir(spec), "manga-light-v6-sam-encoder.onnx")
                if (samFile.exists()) {
                    val samOpts = OrtSession.SessionOptions().apply { setIntraOpNumThreads(threads.coerceIn(1, 8)) }
                    try {
                        val samRgb = ColorizationPixelCore.prepareMangaLightSamInput(origPixels, origW, origH)
                        env.createSession(samFile.absolutePath, samOpts).use { samSess ->
                            val rgbName = if (samSess.inputNames.contains("rgb_input")) "rgb_input" else samSess.inputNames.first()
                            createTypedTensor(env, samSess, rgbName, samRgb, longArrayOf(1L, 3L, 1024L, 1024L), tensors).let { samIn ->
                                samSess.run(mapOf(rgbName to samIn)).use { samRes ->
                                    val s0 = (if (samSess.outputNames.contains("sam_level0")) samRes.get("sam_level0").get() else samRes.get(0)) as OnnxTensor
                                    val s1 = (if (samSess.outputNames.contains("sam_level1")) samRes.get("sam_level1").get() else samRes.get(1)) as OnnxTensor
                                    val f0 = s0.floatBuffer.let { fb -> FloatArray(fb.remaining()).also { fb.get(it) } }
                                    val f1 = s1.floatBuffer.let { fb -> FloatArray(fb.remaining()).also { fb.get(it) } }
                                    feed["sam_level0"] = createTypedTensor(env, session, "sam_level0", f0, s0.info.shape, tensors)
                                    feed["sam_level1"] = createTypedTensor(env, session, "sam_level1", f1, s1.info.shape, tensors)
                                }
                            }
                        }
                        activeProviderLabel = "$activeProviderLabel + SAM2.1"
                    } finally {
                        runCatching { samOpts.close() }
                    }
                }
            }
            if (!feed.containsKey("sam_level0") && session.inputNames.contains("sam_level0") && inputShape.size >= 4) {
                val h = inputShape[2].toInt().coerceAtLeast(32)
                val w = inputShape[3].toInt().coerceAtLeast(32)
                val shape = longArrayOf(1L, 256L, (h / 16).toLong().coerceAtLeast(1L), (w / 16).toLong().coerceAtLeast(1L))
                feed["sam_level0"] = createTypedTensor(env, session, "sam_level0", FloatArray((256 * shape[2] * shape[3]).toInt()), shape, tensors)
            }
            if (!feed.containsKey("sam_level1") && session.inputNames.contains("sam_level1") && inputShape.size >= 4) {
                val h = inputShape[2].toInt().coerceAtLeast(32)
                val w = inputShape[3].toInt().coerceAtLeast(32)
                val shape = longArrayOf(1L, 256L, (h / 32).toLong().coerceAtLeast(1L), (w / 32).toLong().coerceAtLeast(1L))
                feed["sam_level1"] = createTypedTensor(env, session, "sam_level1", FloatArray((256 * shape[2] * shape[3]).toInt()), shape, tensors)
            }
            if (session.inputNames.contains("wd14_embedding")) {
                feed["wd14_embedding"] = createTypedTensor(env, session, "wd14_embedding", FloatArray(1024), longArrayOf(1L, 1024L), tensors)
            }

            session.run(feed).use { res ->
                val outVal = if (session.outputNames.contains(spec.outputName)) res.get(spec.outputName).get() else res.get(0)
                val outTensor = outVal as OnnxTensor
                val outShape = outTensor.info.shape
                val floats = if (outTensor.info.type == OnnxJavaType.FLOAT16) {
                    val sb = outTensor.shortBuffer
                    FloatArray(sb.remaining()) { float16ToFloat(sb.get()) }
                } else {
                    val fb = outTensor.floatBuffer
                    FloatArray(fb.remaining()).also { fb.get(it) }
                }
                return floats to outShape
            }
        } finally {
            tensors.forEach { runCatching { it.close() } }
        }
    }

    private fun createTypedTensor(
        env: OrtEnvironment,
        session: OrtSession,
        name: String,
        data: FloatArray,
        shape: LongArray,
        tracker: MutableList<OnnxTensor>
    ): OnnxTensor {
        val info = session.inputInfo[name]?.info as? TensorInfo
        val t = if (info?.type == OnnxJavaType.FLOAT16) {
            val sb = ByteBuffer.allocateDirect(data.size * 2).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            for (v in data) sb.put(floatToFloat16(v))
            sb.rewind()
            OnnxTensor.createTensor(env, sb, shape, OnnxJavaType.FLOAT16)
        } else {
            OnnxTensor.createTensor(env, FloatBuffer.wrap(data), shape)
        }
        tracker.add(t)
        return t
    }

    private fun decodeBoundedBitmap(bytes: ByteArray, maxSide: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (max(bounds.outWidth / sample, bounds.outHeight / sample) > maxSide) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    }

    private fun sha256Short(key: String): String =
        MessageDigest.getInstance("SHA-256").digest(key.toByteArray()).joinToString("") { "%02x".format(it) }.take(32)

    private fun computeSha256(file: File): String {
        val d = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered(32 * 1024).use { input ->
            val buf = ByteArray(32 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                d.update(buf, 0, n)
            }
        }
        return d.digest().joinToString("") { "%02x".format(it) }
    }

    private fun floatToFloat16(value: Float): Short {
        val bits = java.lang.Float.floatToIntBits(value)
        val sign = (bits ushr 16) and 0x8000
        var valBits = (bits and 0x7FFFFFFF) + 0x1000
        if (valBits >= 0x47800000) {
            return if ((bits and 0x7FFFFFFF) >= 0x47800000) {
                if (valBits < 0x7F800000) (sign or 0x7C00).toShort()
                else (sign or 0x7C00 or ((bits and 0x007FFFFF) ushr 13)).toShort()
            } else (sign or 0x7BFF).toShort()
        }
        if (valBits >= 0x38800000) return (sign or ((valBits - 0x38800000) ushr 13)).toShort()
        if (valBits < 0x33000000) return sign.toShort()
        valBits = (bits and 0x7FFFFFFF) ushr 23
        return (sign or (((bits and 0x7FFFFF) or 0x800000) + (0x800000 ushr (valBits - 102)) ushr (126 - valBits))).toShort()
    }

    private fun float16ToFloat(h: Short): Float {
        val hBits = h.toInt() and 0xFFFF
        val sign = (hBits and 0x8000) shl 16
        val exp = (hBits ushr 10) and 0x1F
        val mant = hBits and 0x03FF
        val fBits = when (exp) {
            0 -> if (mant == 0) sign else {
                var m = mant; var e = -1
                do { e++; m = m shl 1 } while ((m and 0x0400) == 0)
                sign or ((127 - 15 - e) shl 23) or ((m and 0x03FF) shl 13)
            }
            31 -> sign or 0x7F800000 or (mant shl 13)
            else -> sign or ((exp + 112) shl 23) or (mant shl 13)
        }
        return java.lang.Float.intBitsToFloat(fBits)
    }
}
