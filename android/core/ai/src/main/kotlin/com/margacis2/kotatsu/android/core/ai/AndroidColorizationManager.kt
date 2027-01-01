package com.margacis2.kotatsu.android.core.ai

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
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.os.StatFs
import android.provider.MediaStore
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.margacis2.kotatsu.android.core.common.AndroidAiPerformanceProfile
import com.margacis2.kotatsu.android.core.common.AndroidChapterEntity
import com.margacis2.kotatsu.android.core.common.AndroidColorizedPageRecord
import com.margacis2.kotatsu.android.core.common.AndroidExecutionPreference
import com.margacis2.kotatsu.android.core.common.AndroidHardwareDetector
import com.margacis2.kotatsu.android.core.common.AndroidMangaEntity
import com.margacis2.kotatsu.android.core.common.AndroidPcAiOffloadMode
import com.margacis2.kotatsu.android.core.common.AndroidSettings
import com.margacis2.kotatsu.android.core.common.FormatUtils
import com.margacis2.kotatsu.android.core.database.KotatsuAndroidDatabase
import com.margacis2.kotatsu.android.core.network.AndroidNetworkStack
import com.margacis2.kotatsu.android.core.sync.CompanionApiClient
import com.margacis2.kotatsu.companion.core.*
import com.margacis2.kotatsu.companion.core.colorization.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

data class ColorizationTaskIdentity(
    val mangaId: Long,
    val chapterId: Long,
    val archiveSha256: String,
    val pageIndex: Int,
    val pageContentSha256: String,
    val modelId: String,
    val modelVersion: String,
    val presetName: String,
    val styleName: String,
    val qualityScale: Float,
    val preserveLineArt: Boolean,
    val descreen: Boolean,
    val sourceVariant: String = SOURCE_ORIGINAL
) {
    fun configDirKey(): String {
        val base = "${modelId}_${modelVersion}_${presetName}_${styleName}_q${(qualityScale * 100).toInt()}_ink${preserveLineArt}_ds$descreen"
        return if (sourceVariant == SOURCE_ORIGINAL) base else "${base}_src$sourceVariant"
    }

    fun pageBindingSeed(): String =
        if (sourceVariant == SOURCE_ORIGINAL) {
            "$mangaId:$chapterId:$archiveSha256:$pageIndex:${pageContentSha256.take(32)}"
        } else {
            "$sourceVariant:$mangaId:$chapterId:$archiveSha256:$pageIndex:${pageContentSha256.take(32)}"
        }

    fun taskKey(): String = "${configDirKey()}|${pageBindingSeed()}"

    companion object {
        const val SOURCE_ORIGINAL = "ORIGINAL"
        const val SOURCE_TRANSLATED = "TRANSLATED"
    }
}

data class AutoColorQueueState(
    val chapterId: Long = 0L,
    val activePageIndex: Int = -1,
    val queuedPages: List<Int> = emptyList(),
    val completedCount: Int = 0,
    val totalCount: Int = 0,
    val isRunning: Boolean = false,
    val pausedReason: String? = null
)

data class AiExecutionBudget(
    val longSide: Int,
    val threads: Int,
    val queueDepth: Int,
    val pauseBackgroundQueue: Boolean,
    val statusNote: String? = null
)

sealed interface AndroidModelDownloadState {
    data object NotInstalled : AndroidModelDownloadState
    data class Downloading(
        val downloadedBytes: Long,
        val totalBytes: Long,
        val speedBytesPerSec: Long = 0L,
        val etaSeconds: Long = -1L
    ) : AndroidModelDownloadState
    data class Paused(val downloadedBytes: Long, val totalBytes: Long) : AndroidModelDownloadState
    data class Installed(val sizeBytes: Long) : AndroidModelDownloadState
    data class Error(val message: String) : AndroidModelDownloadState
}

data class AndroidChapterColorProgress(
    val completed: Int,
    val total: Int,
    val isRunning: Boolean,
    val isBackgroundWorker: Boolean = false,
    val lastInferenceMs: Long = 0L,
    val errorMessage: String? = null
)

data class TranslateAndColorProgress(
    val chapterId: Long,
    val completed: Int,
    val failed: Int,
    val total: Int,
    val currentPage: Int,
    val isRunning: Boolean,
    val currentStage: String = "",
    val failedPageIndices: Set<Int> = emptySet(),
    val errorMessage: String? = null
)

data class ChapterExportProgress(
    val chapterId: Long,
    val completed: Int,
    val total: Int,
    val isRunning: Boolean,
    val stage: String = "",
    val errorMessage: String? = null
)

enum class ChapterExportMode(val label: String, val fileSuffix: String) {
    COLORIZED("AI Colorized", "AI_Colored"),
    TRANSLATED("Translated", "Translated"),
    TRANSLATED_AND_COLORIZED("Translated + Colorized", "Translated_Colored")
}

data class ChapterExportReadiness(
    val totalPages: Int,
    val translatedAndColoredCount: Int,
    val coloredOnlyCount: Int,
    val translatedOnlyCount: Int,
    val missingPages: List<Int> // 1-based page numbers
)

data class FairAiBenchmarkSample(
    val usageCategory: String, // "Colorize", "Panel", "Translate"
    val modelId: String,
    val modelLabel: String,
    val targetDevice: String, // "Phone" or PC name
    val isPcTarget: Boolean,
    val executionProvider: String,
    val inferenceMs: Long,
    val totalWallMs: Long,
    val resolutionLabel: String,
    val detailNote: String
)

data class DeviceHardwareCapability(
    val totalRamMb: Long,
    val availRamMb: Long,
    val cpuCores: Int,
    val supportsNnapi: Boolean,
    val thermalStatusLabel: String,
    val batteryPercent: Int = 100,
    val isCharging: Boolean = true,
    val isPowerSaveMode: Boolean = false,
    val recommendedProfile: AndroidAiPerformanceProfile = AndroidAiPerformanceProfile.BALANCED
)

class AndroidColorizationManager(
    private val context: Context,
    private val db: KotatsuAndroidDatabase
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val httpClient = AndroidNetworkStack.sharedPoolClient.newBuilder()
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .retryOnConnectionFailure(true)
        .build()

    private val modelsDir = File(db.appFilesDir, "colorization/models").apply { mkdirs() }
    private val cacheDir = File(db.appFilesDir, "colorization/cache").apply { mkdirs() }
    private val pcSyncedCacheDir = File(cacheDir, "pc_synced").apply { mkdirs() }
    private val companionApi by lazy {
        CompanionApiClient.getInstance(
            context.applicationContext,
            db,
            AndroidNetworkStack.getInstance(context.applicationContext, db)
        )
    }

    interface ChapterPageAccessor : java.io.Closeable {
        val pageCount: Int
        fun pageStableKey(pageIndex: Int): String
        suspend fun loadPageBytesWithHash(pageIndex: Int): Pair<ByteArray, String>
    }

    @Volatile
    private var chapterAccessorFactory: (suspend (AndroidChapterEntity) -> Result<ChapterPageAccessor>)? = null

    fun setChapterAccessorFactory(factory: suspend (AndroidChapterEntity) -> Result<ChapterPageAccessor>) {
        chapterAccessorFactory = factory
    }

    private val downloadJobs = ConcurrentHashMap<String, Job>()
    private val pauseRequested = ConcurrentHashMap.newKeySet<String>()
    private val cancelRequested = ConcurrentHashMap.newKeySet<String>()
    private val chapterJobs = ConcurrentHashMap<Long, Job>()
    private val inferenceMutex = Mutex()
    private val downloadMutexes = ConcurrentHashMap<String, Mutex>()
    private val nnapiUnsafeModels = ConcurrentHashMap.newKeySet<String>()
    private var autoQueueJob: Job? = null
    @Volatile
    private var activeAutoChapterId: Long = 0L
    private val cacheEpochCounter = AtomicLong(0L)

    @Volatile
    private var ortSessionKey: String = ""
    @Volatile
    private var ortSession: OrtSession? = null
    @Volatile
    private var auxSessionKey: String = ""
    @Volatile
    private var auxSession: OrtSession? = null
    @Volatile
    private var cachedRefTokens: Pair<String, QuadTensor>? = null
    @Volatile
    private var cachedOrtProviders: List<String>? = null
    @Volatile
    private var activeProviderLabel: String = "CPU"

    val availableModels: List<SharedModelSpec> = SharedColorizationCatalog.models

    private val _modelStates = MutableStateFlow<Map<String, AndroidModelDownloadState>>(
        availableModels.associate { it.id to AndroidModelDownloadState.NotInstalled }
    )
    val modelStates: StateFlow<Map<String, AndroidModelDownloadState>> = _modelStates.asStateFlow()

    init {
        scope.launch(Dispatchers.IO) {
            refreshModelStatesFromDisk()
        }
    }

    fun refreshModelStatesFromDisk() {
        _modelStates.value = availableModels.associate { spec ->
            val ready = isSpecReadyOnDisk(spec)
            val dlSoFar = if (ready) spec.expectedSizeBytes else computeDownloadedOrPartialBytes(spec)
            val hasPart = !ready && spec.allFiles().any { c ->
                val p = componentPartFile(spec, c)
                p.exists() && p.length() > 0L
            }
            val st = when {
                ready -> AndroidModelDownloadState.Installed(spec.expectedSizeBytes)
                hasPart -> AndroidModelDownloadState.Paused(dlSoFar, spec.expectedSizeBytes)
                else -> AndroidModelDownloadState.NotInstalled
            }
            spec.id to st
        }
    }

    private val _chapterProgress = MutableStateFlow<Map<Long, AndroidChapterColorProgress>>(emptyMap())
    val chapterProgress: StateFlow<Map<Long, AndroidChapterColorProgress>> = _chapterProgress.asStateFlow()

    private val _translateColorProgress = MutableStateFlow<Map<Long, TranslateAndColorProgress>>(emptyMap())
    val translateColorProgress: StateFlow<Map<Long, TranslateAndColorProgress>> = _translateColorProgress.asStateFlow()

    private val _exportProgress = MutableStateFlow<Map<Long, ChapterExportProgress>>(emptyMap())
    val exportProgress: StateFlow<Map<Long, ChapterExportProgress>> = _exportProgress.asStateFlow()

    private val translateColorJobs = ConcurrentHashMap<Long, Job>()
    private val exportJobs = ConcurrentHashMap<Long, Job>()
    private val colorizeInFlight = InFlightDeduplicator<String, Result<File>>()

    private val _autoQueueState = MutableStateFlow(AutoColorQueueState())
    val autoQueueState: StateFlow<AutoColorQueueState> = _autoQueueState.asStateFlow()

    private val _completionEpoch = MutableStateFlow(0L)
    val completionEpoch: StateFlow<Long> = _completionEpoch.asStateFlow()

    private val _lastDiagnostics = MutableStateFlow<SharedColorizationDiagnostics?>(null)
    val lastDiagnostics: StateFlow<SharedColorizationDiagnostics?> = _lastDiagnostics.asStateFlow()

    private val _lastProviderNote = MutableStateFlow<String?>(null)
    val lastProviderNote: StateFlow<String?> = _lastProviderNote.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    private val _pcCapabilities = MutableStateFlow<PcAiCapabilitiesDto?>(null)
    val pcCapabilities: StateFlow<PcAiCapabilitiesDto?> = _pcCapabilities.asStateFlow()

    private val _pcConnected = MutableStateFlow(false)
    val pcConnected: StateFlow<Boolean> = _pcConnected.asStateFlow()

    private val _pcStatusError = MutableStateFlow<String?>(null)
    val pcStatusError: StateFlow<String?> = _pcStatusError.asStateFlow()

    private val _activePcJobStatus = MutableStateFlow<PcRemoteAiJobStatusDto?>(null)
    val activePcJobStatus: StateFlow<PcRemoteAiJobStatusDto?> = _activePcJobStatus.asStateFlow()

    @Volatile
    private var lastPcCapCheckedAtMs: Long = 0L

    suspend fun refreshPcCapabilities(force: Boolean = false): PcAiCapabilitiesDto? {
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

    private fun updateModelState(id: String, state: AndroidModelDownloadState) {
        _modelStates.value = _modelStates.value.toMutableMap().apply { put(id, state) }
    }

    private fun updateChapterProgress(chapterId: Long, progress: AndroidChapterColorProgress) {
        _chapterProgress.value = _chapterProgress.value.toMutableMap().apply { put(chapterId, progress) }
    }

    fun availableOrtProviderNames(): List<String> {
        cachedOrtProviders?.let { return it }
        return runCatching {
            OrtEnvironment.getAvailableProviders().map { it.name }.also { cachedOrtProviders = it }
        }.getOrDefault(emptyList())
    }

    fun inspectHardwareCapabilities(): UniversalHardwareCapabilities =
        AndroidHardwareDetector.inspect(context, availableOrtProviderNames())

    fun buildExecutionPlan(s: AndroidSettings = db.settings.value): AdaptiveExecutionPlan =
        AndroidHardwareDetector.buildExecutionPlan(context, s, availableOrtProviderNames())

    fun inspectDeviceHardware(): DeviceHardwareCapability {
        val caps = inspectHardwareCapabilities()
        val plan = buildExecutionPlan()
        val legacyRec = when (plan.detectedProfile) {
            CapabilityProfile.LOW_RESOURCE, CapabilityProfile.ENTRY_LEVEL -> AndroidAiPerformanceProfile.BATTERY_SAVER
            CapabilityProfile.HIGH_PERFORMANCE, CapabilityProfile.WORKSTATION_CLASS -> AndroidAiPerformanceProfile.PERFORMANCE
            CapabilityProfile.BALANCED -> AndroidAiPerformanceProfile.BALANCED
        }
        return DeviceHardwareCapability(
            totalRamMb = caps.totalRamMb,
            availRamMb = caps.availableRamMb,
            cpuCores = caps.cpuCores,
            supportsNnapi = caps.nnapiSupported,
            thermalStatusLabel = caps.thermalState.label,
            batteryPercent = caps.batteryPercent,
            isCharging = caps.isCharging,
            isPowerSaveMode = caps.isPowerSaveMode,
            recommendedProfile = legacyRec
        )
    }

    fun resolveEffectiveAiBudget(s: AndroidSettings = db.settings.value): AiExecutionBudget {
        val plan = buildExecutionPlan(s)
        val pauseNote = when {
            !s.backgroundAiEnabled -> "Background AI disabled"
            !plan.allowBackgroundWork && plan.adaptationReasons.isNotEmpty() -> plan.adaptationReasons.first()
            else -> null
        }
        return AiExecutionBudget(
            longSide = plan.aiColorLongSide,
            threads = plan.aiThreads,
            queueDepth = s.autoColorizeQueueDepth.coerceIn(1, plan.maxConcurrentAiJobs + 2),
            pauseBackgroundQueue = pauseNote != null,
            statusNote = pauseNote ?: plan.adaptationReasons.firstOrNull()
        )
    }

    fun releaseIdleMemory() {
        val acquired = inferenceMutex.tryLock()
        try {
            if (acquired) {
                runCatching { ortSession?.close() }
                ortSession = null
                ortSessionKey = ""
                runCatching { auxSession?.close() }
                auxSession = null
                auxSessionKey = ""
                cachedRefTokens = null
            }
        } finally {
            if (acquired) inferenceMutex.unlock()
        }
    }

    private fun getOrCreateAuxSession(env: OrtEnvironment, modelFile: File, threads: Int): OrtSession {
        val key = "${modelFile.absolutePath}|${threads.coerceIn(1, 4)}"
        val existing = auxSession
        if (existing != null && auxSessionKey == key) return existing
        runCatching { existing?.close() }
        auxSession = null
        auxSessionKey = ""
        val opts = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(threads.coerceIn(1, 4))
            runCatching { setCPUArenaAllocator(false) }
            runCatching { setMemoryPatternOptimization(false) }
        }
        return try {
            env.createSession(modelFile.absolutePath, opts).also {
                auxSession = it
                auxSessionKey = key
            }
        } finally {
            runCatching { opts.close() }
        }
    }

    fun isModelReady(modelId: String): Boolean = isSpecReadyOnDisk(SharedColorizationCatalog.getSpec(modelId))

    fun modelDir(spec: SharedModelSpec): File =
        if (spec.modelSubdir.isNotBlank()) File(modelsDir, spec.modelSubdir).apply { mkdirs() } else modelsDir

    fun modelFile(spec: SharedModelSpec): File = File(modelDir(spec), spec.fileName)

    private fun componentFile(spec: SharedModelSpec, comp: SharedModelComponentFile): File =
        File(modelDir(spec), comp.fileName)

    private fun componentPartFile(spec: SharedModelSpec, comp: SharedModelComponentFile): File =
        File(modelDir(spec), "${comp.fileName}.part")

    private fun isSpecReadyOnDisk(spec: SharedModelSpec): Boolean =
        spec.allFiles().all { comp ->
            val f = componentFile(spec, comp)
            f.exists() && f.length() > 1024L
        }

    private fun computeDownloadedOrPartialBytes(spec: SharedModelSpec): Long =
        spec.allFiles().sumOf { comp ->
            val f = componentFile(spec, comp)
            if (f.exists() && f.length() > 1024L) {
                f.length()
            } else {
                val p = componentPartFile(spec, comp)
                if (p.exists()) p.length() else 0L
            }
        }

    fun freeStorageBytes(): Long = StatFs(modelsDir.absolutePath).availableBytes

    fun totalCacheBytes(): Long =
        cacheDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }

    fun totalModelsBytes(): Long =
        modelsDir.walkTopDown().filter { it.isFile && !it.name.endsWith(".part") }.sumOf { it.length() }

    fun startOrResumeDownload(modelId: String) {
        val spec = SharedColorizationCatalog.getSpec(modelId)
        if (downloadJobs[modelId]?.isActive == true) return
        pauseRequested.remove(modelId)
        cancelRequested.remove(modelId)

        val remainingNeeded = (spec.expectedSizeBytes - computeDownloadedOrPartialBytes(spec)).coerceAtLeast(0L)
        val free = freeStorageBytes()
        if (free < remainingNeeded + 32L * 1024 * 1024) {
            updateModelState(
                modelId,
                AndroidModelDownloadState.Error("Need ${remainingNeeded / (1024 * 1024)} MB free (${free / (1024 * 1024)} MB available).")
            )
            return
        }

        val req = OneTimeWorkRequestBuilder<ModelDownloadWorker>()
            .setInputData(workDataOf(ModelDownloadWorker.KEY_MODEL_ID to modelId))
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            "kotatsu_ai_dl_$modelId",
            ExistingWorkPolicy.KEEP,
            req
        )

        updateModelState(
            modelId,
            AndroidModelDownloadState.Downloading(
                downloadedBytes = computeDownloadedOrPartialBytes(spec),
                totalBytes = spec.expectedSizeBytes,
                speedBytesPerSec = 0L,
                etaSeconds = -1L
            )
        )
    }

    suspend fun performModelDownloadSync(
        modelId: String,
        onProgress: ((downloaded: Long, total: Long) -> Unit)? = null
    ): Boolean = withContext(Dispatchers.IO) {
        val spec = SharedColorizationCatalog.getSpec(modelId)
        val mutex = downloadMutexes.getOrPut(modelId) { Mutex() }
        mutex.withLock {
            val components = spec.allFiles()
            try {
                for (comp in components) {
                    currentCoroutineContext().ensureActive()
                    val dest = componentFile(spec, comp)
                    val part = componentPartFile(spec, comp)
                    if (dest.exists() && dest.length() >= (comp.expectedSizeBytes * 0.9).toLong()) continue

                    var attempt = 0
                    var compDone = false
                    while (!compDone && attempt < 3) {
                        attempt++
                        currentCoroutineContext().ensureActive()
                        if (pauseRequested.contains(modelId)) {
                            updateModelState(
                                modelId,
                                AndroidModelDownloadState.Paused(computeDownloadedOrPartialBytes(spec), spec.expectedSizeBytes)
                            )
                            return@withLock false
                        }
                        if (cancelRequested.contains(modelId)) throw CancellationException("Cancelled")

                        val existing = if (part.exists()) part.length() else 0L
                        val reqBuilder = Request.Builder().url(comp.downloadUrl)
                        if (existing > 0L) reqBuilder.header("Range", "bytes=$existing-")

                        try {
                            httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                                if (resp.code == 416) {
                                    // Existing part is >= remote size (e.g. finished right before rename or mismatched partial)
                                    if (part.exists() && comp.sha256.isNotBlank() &&
                                        computeSha256(part).equals(comp.sha256, ignoreCase = true)
                                    ) {
                                        compDone = true
                                        return@use
                                    }
                                    part.delete()
                                    return@use
                                }
                                if (!resp.isSuccessful && resp.code != 206) {
                                    error("Model server returned HTTP ${resp.code}")
                                }
                                val append = resp.code == 206 && existing > 0L
                                if (!append && part.exists()) part.delete()

                                val body = resp.body
                                var speedWindowBytes = 0L
                                var speedWindowStart = System.currentTimeMillis()
                                var lastUiUpdate = 0L

                                body.byteStream().use { input ->
                                    FileOutputStream(part, append).use { fos ->
                                        val buf = ByteArray(32 * 1024)
                                        while (true) {
                                            currentCoroutineContext().ensureActive()
                                            if (pauseRequested.contains(modelId)) {
                                                updateModelState(
                                                    modelId,
                                                    AndroidModelDownloadState.Paused(computeDownloadedOrPartialBytes(spec), spec.expectedSizeBytes)
                                                )
                                                return@withLock false
                                            }
                                            if (cancelRequested.contains(modelId)) throw CancellationException("Cancelled")

                                            val n = input.read(buf)
                                            if (n <= 0) break
                                            fos.write(buf, 0, n)
                                            speedWindowBytes += n
                                            val now = System.currentTimeMillis()
                                            if (now - lastUiUpdate >= 350L) {
                                                val elapsedSec = ((now - speedWindowStart).coerceAtLeast(1L)) / 1000.0
                                                val speed = (speedWindowBytes / elapsedSec).toLong()
                                                if (elapsedSec >= 2.5) {
                                                    speedWindowStart = now
                                                    speedWindowBytes = 0L
                                                }
                                                lastUiUpdate = now
                                                val totalNow = computeDownloadedOrPartialBytes(spec)
                                                val eta = if (speed > 1024L && spec.expectedSizeBytes > totalNow) {
                                                    (spec.expectedSizeBytes - totalNow) / speed
                                                } else -1L
                                                updateModelState(
                                                    modelId,
                                                    AndroidModelDownloadState.Downloading(
                                                        downloadedBytes = totalNow,
                                                        totalBytes = spec.expectedSizeBytes,
                                                        speedBytesPerSec = speed,
                                                        etaSeconds = eta
                                                    )
                                                )
                                                onProgress?.invoke(totalNow, spec.expectedSizeBytes)
                                            }
                                        }
                                    }
                                }
                                compDone = true
                            }
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (io: IOException) {
                            if (attempt >= 3) throw io
                            delay(1200L * attempt)
                        }
                    }

                    if (!compDone || !part.exists() || part.length() < 1024L) {
                        error("Incomplete download for ${comp.fileName}. Retry download.")
                    }
                    if (comp.sha256.isNotBlank()) {
                        val sha = computeSha256(part)
                        if (!sha.equals(comp.sha256, ignoreCase = true)) {
                            part.delete()
                            error("SHA-256 verification failed for ${comp.fileName}. File corrupted; deleted safely.")
                        }
                    }
                    if (dest.exists()) dest.delete()
                    if (!part.renameTo(dest)) {
                        part.copyTo(dest, overwrite = true)
                        part.delete()
                    }
                }
                updateModelState(modelId, AndroidModelDownloadState.Installed(spec.expectedSizeBytes))
                true
            } catch (ce: CancellationException) {
                if (pauseRequested.contains(modelId)) {
                    updateModelState(
                        modelId,
                        AndroidModelDownloadState.Paused(computeDownloadedOrPartialBytes(spec), spec.expectedSizeBytes)
                    )
                } else if (cancelRequested.contains(modelId)) {
                    spec.allFiles().forEach { componentPartFile(spec, it).delete() }
                    updateModelState(modelId, AndroidModelDownloadState.NotInstalled)
                }
                throw ce
            } catch (t: Throwable) {
                updateModelState(modelId, AndroidModelDownloadState.Error(t.message ?: "Download failed"))
                false
            }
        }
    }

    fun pauseDownload(modelId: String) {
        pauseRequested.add(modelId)
        downloadJobs[modelId]?.cancel()
        WorkManager.getInstance(context).cancelUniqueWork("kotatsu_ai_dl_$modelId")
        val spec = SharedColorizationCatalog.getSpec(modelId)
        updateModelState(
            modelId,
            AndroidModelDownloadState.Paused(computeDownloadedOrPartialBytes(spec), spec.expectedSizeBytes)
        )
    }

    fun cancelDownload(modelId: String) {
        cancelRequested.add(modelId)
        pauseRequested.remove(modelId)
        downloadJobs[modelId]?.cancel()
        WorkManager.getInstance(context).cancelUniqueWork("kotatsu_ai_dl_$modelId")
        val spec = SharedColorizationCatalog.getSpec(modelId)
        spec.allFiles().forEach { componentPartFile(spec, it).delete() }
        updateModelState(
            modelId,
            if (isSpecReadyOnDisk(spec)) AndroidModelDownloadState.Installed(spec.expectedSizeBytes)
            else AndroidModelDownloadState.NotInstalled
        )
    }

    suspend fun verifyModelIntegrity(modelId: String): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val spec = SharedColorizationCatalog.getSpec(modelId)
            require(isSpecReadyOnDisk(spec)) { "${spec.name} is not installed." }
            var totalDiskBytes = 0L
            for (comp in spec.allFiles()) {
                val f = componentFile(spec, comp)
                require(f.exists() && f.length() > 1024L) { "Missing or empty component: ${comp.fileName}" }
                totalDiskBytes += f.length()
                if (comp.sha256.isNotBlank()) {
                    val actual = computeSha256(f)
                    require(actual.equals(comp.sha256, ignoreCase = true)) {
                        "SHA-256 mismatch for ${comp.fileName}. Delete and re-download."
                    }
                }
            }
            "Verified ${spec.name} (${FormatUtils.formatSizeBytes(totalDiskBytes)}) — ${if (spec.allFiles().any { it.sha256.isNotBlank() }) "SHA-256 OK" else "Files Verified (${spec.allFiles().size})"} • ONNX Ready"
        }
    }

    fun deleteModel(modelId: String) {
        downloadJobs[modelId]?.cancel()
        WorkManager.getInstance(context).cancelUniqueWork("kotatsu_ai_dl_$modelId")
        pauseRequested.remove(modelId)
        cancelRequested.remove(modelId)
        val spec = SharedColorizationCatalog.getSpec(modelId)
        if (ortSessionKey.contains(spec.fileName)) {
            runCatching { ortSession?.close() }
            ortSession = null
            ortSessionKey = ""
        }
        val protectedPaths = availableModels
            .filter { it.id != modelId && isSpecReadyOnDisk(it) }
            .flatMap { other -> other.allFiles().map { componentFile(other, it).canonicalPath } }
            .toSet()

        spec.allFiles().forEach { comp ->
            val target = componentFile(spec, comp)
            if (target.exists() && target.canonicalPath !in protectedPaths) {
                target.delete()
            }
            componentPartFile(spec, comp).delete()
        }
        if (spec.modelSubdir.isNotBlank()) {
            val dir = modelDir(spec)
            if (dir.listFiles().isNullOrEmpty()) dir.delete()
        }
        updateModelState(modelId, AndroidModelDownloadState.NotInstalled)
    }

    fun isModelInstalledOnPhone(modelId: String): Boolean =
        isSpecReadyOnDisk(SharedColorizationCatalog.getSpec(modelId))

    /**
     * Executes a genuine, uncached single-page colorization run for fair Phone vs PC benchmarking
     * without mutating user settings or overwriting cached reader outputs.
     */
    suspend fun benchmarkColorModel(
        mangaId: Long,
        chapter: AndroidChapterEntity,
        pageIndex: Int,
        pageKey: String,
        imageBytes: ByteArray,
        contentSha256: String,
        modelId: String,
        onPc: Boolean
    ): Result<FairAiBenchmarkSample> = withContext(Dispatchers.IO) {
        runCatching {
            currentCoroutineContext().ensureActive()
            ImageSecurityValidator.validateImageBytes(imageBytes)
            val s = db.settings.value
            val spec = SharedColorizationCatalog.getSpec(modelId)
            val style = runCatching { SharedColorStyle.valueOf(s.colorStyleName) }.getOrDefault(SharedColorStyle.NATURAL_ANIME)
            val preset = runCatching { SharedContentPreset.valueOf(s.colorPresetName) }.getOrDefault(SharedContentPreset.AUTO)
                .let { if (it == SharedContentPreset.AUTO) SharedContentPreset.MANGA else it }
            val execPref = runCatching { AndroidExecutionPreference.valueOf(s.executionPref) }.getOrDefault(AndroidExecutionPreference.AUTO)
            val budget = resolveEffectiveAiBudget(s)
            val sourceBitmap = decodeBoundedBitmap(imageBytes, maxSide = (budget.longSide * 3).coerceIn(1024, 1600))
                ?: error("Unable to decode benchmark manga page.")
            val origW = sourceBitmap.width
            val origH = sourceBitmap.height
            try {
                if (onPc) {
                    val activePc = db.pairedPcs.value.firstOrNull { it.isActive }
                        ?: error("No active paired Windows PC connected.")
                    val pcCap = refreshPcCapabilities(force = true)
                        ?: error(_pcStatusError.value ?: "Paired PC (${activePc.pcName}) unreachable.")
                    if (!pcCap.colorizationReady) {
                        error("PC (${pcCap.pcName}) has no AI colorization model installed.")
                    }
                    val transferBytes = if (imageBytes.size > 4 * 1024 * 1024) {
                        val baos = java.io.ByteArrayOutputStream()
                        sourceBitmap.compress(Bitmap.CompressFormat.JPEG, 92, baos)
                        baos.toByteArray()
                    } else imageBytes
                    val reqDto = PcColorizePageRequest(
                        mangaId = mangaId,
                        chapterId = chapter.chapterId,
                        pageIndex = pageIndex,
                        pageSha256 = contentSha256,
                        modelId = spec.id,
                        presetName = s.colorPresetName,
                        styleName = s.colorStyleName,
                        longSideResolution = budget.longSide.coerceIn(384, 768),
                        preserveLineArt = s.colorPreserveLineArt,
                        descreenBeforeColorize = s.descreenBeforeColorize,
                        sourceVariant = ColorizationTaskIdentity.SOURCE_ORIGINAL,
                        imageWidth = origW,
                        imageHeight = origH,
                        imageBase64 = android.util.Base64.encodeToString(transferBytes, android.util.Base64.NO_WRAP),
                        jobId = "bench_col_${System.currentTimeMillis()}"
                    )
                    val wallT0 = System.currentTimeMillis()
                    val resp = companionApi.remoteColorizePage(activePc, reqDto).getOrThrow()
                    val totalWall = (System.currentTimeMillis() - wallT0).coerceAtLeast(1L)
                    val pcInf = resp.processingMs.coerceAtLeast(1L)
                    FairAiBenchmarkSample(
                        usageCategory = "Colorize",
                        modelId = resp.modelUsed.ifBlank { spec.id },
                        modelLabel = "${spec.name} (${pcCap.pcName})",
                        targetDevice = pcCap.pcName,
                        isPcTarget = true,
                        executionProvider = resp.executionProvider.ifBlank { "PC GPU/CPU" },
                        inferenceMs = pcInf,
                        totalWallMs = totalWall,
                        resolutionLabel = "${budget.longSide.coerceIn(384, 768)}px (${origW}x${origH})",
                        detailNote = "PC compute ${pcInf}ms • Wi-Fi round-trip ${totalWall}ms"
                    )
                } else {
                    if (!isSpecReadyOnDisk(spec)) {
                        error("${spec.name} is not downloaded on phone.")
                    }
                    val rawOrigPixels = IntArray(origW * origH)
                    sourceBitmap.getPixels(rawOrigPixels, 0, origW, 0, 0, origW, origH)
                    val prepared = ColorizationPixelCore.prepareInputs(
                        argbPixels = rawOrigPixels,
                        origW = origW,
                        origH = origH,
                        spec = spec,
                        longSide = budget.longSide,
                        style = style,
                        customPalette = SharedCustomPalette(),
                        referenceColors = emptyList(),
                        preset = preset
                    )
                    val wallT0 = System.currentTimeMillis()
                    val infMs: Long
                    val providerUsed: String
                    val outPair = inferenceMutex.withLock {
                        currentCoroutineContext().ensureActive()
                        val infT0 = System.currentTimeMillis()
                        val out = runOnnxInferenceWithFallback(
                            spec = spec,
                            prepared = prepared,
                            origPixels = rawOrigPixels,
                            origW = origW,
                            origH = origH,
                            execPref = execPref,
                            threads = budget.threads,
                            pageKey = "$pageKey|bench",
                            style = style,
                            preset = preset,
                            mangaId = mangaId
                        )
                        infMs = (System.currentTimeMillis() - infT0).coerceAtLeast(1L)
                        providerUsed = activeProviderLabel
                        out
                    }
                    ColorizationPixelCore.decodeAndRestoreInk(
                        output = outPair.first,
                        prepared = prepared,
                        spec = spec,
                        origArgb = rawOrigPixels,
                        origW = origW,
                        origH = origH,
                        preserveLineArt = s.colorPreserveLineArt,
                        style = style,
                        customPalette = SharedCustomPalette(),
                        preset = preset
                    )
                    val totalWall = (System.currentTimeMillis() - wallT0).coerceAtLeast(1L)
                    FairAiBenchmarkSample(
                        usageCategory = "Colorize",
                        modelId = spec.id,
                        modelLabel = "${spec.name} (Phone)",
                        targetDevice = "Phone",
                        isPcTarget = false,
                        executionProvider = providerUsed,
                        inferenceMs = infMs,
                        totalWallMs = totalWall,
                        resolutionLabel = "${prepared.contentW}x${prepared.contentH} -> ${origW}x${origH}",
                        detailNote = "ONNX ${infMs}ms • Pre/Post ${totalWall - infMs}ms"
                    )
                }
            } finally {
                sourceBitmap.recycle()
            }
        }
    }

    fun unloadActiveModelSession() {
        runCatching { ortSession?.close() }
        ortSession = null
        ortSessionKey = ""
    }

    fun buildTaskIdentity(
        mangaId: Long,
        chapter: AndroidChapterEntity,
        pageIndex: Int,
        pageContentSha256: String,
        s: AndroidSettings = db.settings.value,
        sourceVariant: String = ColorizationTaskIdentity.SOURCE_ORIGINAL
    ): ColorizationTaskIdentity {
        val deactivated = s.activeColorModelId.isBlank()
        val spec = SharedColorizationCatalog.getSpec(s.activeColorModelId)
        return ColorizationTaskIdentity(
            mangaId = mangaId,
            chapterId = chapter.chapterId,
            archiveSha256 = chapter.archiveSha256,
            pageIndex = pageIndex,
            pageContentSha256 = pageContentSha256,
            modelId = if (deactivated) "deactivated" else spec.id,
            modelVersion = if (deactivated) "off" else spec.formatLabel,
            presetName = s.colorPresetName,
            styleName = s.colorStyleName,
            qualityScale = s.colorizeQualityScale,
            preserveLineArt = s.colorPreserveLineArt,
            descreen = s.descreenBeforeColorize,
            sourceVariant = sourceVariant
        )
    }

    private fun isValidColorImageFile(file: File): Boolean {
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

    private fun saveBitmapPngAtomically(bmp: Bitmap, dest: File) {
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
            check(ok && isValidColorImageFile(tmp)) { "Failed to write complete PNG image." }
            if (dest.exists()) dest.delete()
            check(tmp.renameTo(dest)) { "Failed to commit PNG file ${dest.name}" }
            enforceAiCacheLimitLocked()
        } finally {
            if (tmp.exists()) runCatching { tmp.delete() }
        }
    }

    private fun enforceAiCacheLimitLocked() {
        val maxMb = db.settings.value.aiCacheMaxSizeMb
        if (maxMb <= 0) return
        val maxBytes = maxMb.toLong() * 1024L * 1024L
        val roots = listOf(
            File(db.appFilesDir, "colorization/cache"),
            File(db.appFilesDir, "translation/cache"),
            File(db.appFilesDir, "panel_cache")
        )
        val files = roots.filter { it.exists() }.flatMap { it.walkTopDown().filter { f -> f.isFile }.toList() }
        var total = files.sumOf { it.length() }
        if (total <= maxBytes) return
        for (f in files.sortedBy { it.lastModified() }) {
            if (total <= maxBytes) break
            val len = f.length()
            if (runCatching { f.delete() }.getOrDefault(false)) total -= len
        }
    }

    fun getCachedColorizedFile(
        pageKey: String,
        modelId: String = db.settings.value.activeColorModelId,
        presetName: String = db.settings.value.colorPresetName,
        styleName: String = db.settings.value.colorStyleName,
        identity: ColorizationTaskIdentity? = null
    ): File? {
        if (identity != null) {
            val strictDir = File(cacheDir, identity.configDirKey())
            val strictName = "${sha256Short(identity.pageBindingSeed())}.png"
            val strictFile = File(strictDir, strictName)
            if (isValidColorImageFile(strictFile)) return strictFile
            // Never fall back to original legacy cache for a non-ORIGINAL sourceVariant!
            if (identity.sourceVariant != ColorizationTaskIdentity.SOURCE_ORIGINAL) return null
        }
        val legacyDirKey = "${modelId}_${presetName}_$styleName"
        val hash = sha256Short(pageKey)
        val f = File(File(cacheDir, legacyDirKey), "$hash.png")
        return if (isValidColorImageFile(f)) f else null
    }

    fun listLocalProcessedArtifacts(chapterIdFilter: Long? = null): List<ProcessedArtifactDescriptorDto> {
        val byPage = db.colorizedPages.value
        val mangaById = db.mangaList.value.associateBy { it.mangaId }
        val chaptersById = db.chaptersByManga.value.values.flatten().associateBy { it.chapterId }
        val devId = db.settings.value.deviceId.ifBlank { "android" }
        val out = mutableListOf<ProcessedArtifactDescriptorDto>()

        for ((pageKey, recs) in byPage) {
            val latest = recs.maxByOrNull { it.createdAt } ?: continue
            val f = File(latest.outputPath)
            if (!f.exists() || f.length() <= 128L) continue
            val parts = pageKey.split(':')
            val chId = parts.firstNotNullOfOrNull { it.toLongOrNull()?.takeIf { id -> id in chaptersById } } ?: 0L
            if (chapterIdFilter != null && chId != chapterIdFilter) continue
            val ch = chaptersById[chId]
            val mangaId = ch?.mangaId ?: 0L
            val manga = mangaById[mangaId]
            val idxPart = parts.getOrNull(parts.lastIndex - 1)?.toIntOrNull() ?: 0
            val sha = runCatching {
                val md = MessageDigest.getInstance("SHA-256")
                FileInputStream(f).use { inp ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = inp.read(buf)
                        if (n <= 0) break
                        md.update(buf, 0, n)
                    }
                }
                md.digest().joinToString("") { "%02x".format(it) }
            }.getOrDefault("")
            if (sha.isBlank()) continue
            val variant = if (pageKey.endsWith("|${ColorizationTaskIdentity.SOURCE_TRANSLATED}")) {
                ProcessedArtifactVariant.TRANSLATED_COLOR
            } else {
                ProcessedArtifactVariant.ORIGINAL_COLOR
            }
            val seriesKey = manga?.seriesKey ?: "manga_$mangaId"
            out.add(
                ProcessedArtifactDescriptorDto(
                    artifactId = ProcessedArtifactSyncPlanner.buildStableArtifactId(
                        seriesKey = seriesKey,
                        chapterId = chId,
                        pageIndex = idxPart,
                        pageContentSha256 = "",
                        variant = variant,
                        targetLanguage = db.settings.value.translationTargetLang
                    ),
                    seriesKey = seriesKey,
                    mangaId = mangaId,
                    chapterId = chId,
                    pageIndex = idxPart,
                    pageContentSha256 = "",
                    variant = variant,
                    targetLanguage = db.settings.value.translationTargetLang,
                    modelId = latest.modelId,
                    presetName = latest.presetName,
                    styleName = latest.styleName,
                    artifactSha256 = sha,
                    sizeBytes = f.length(),
                    updatedAt = latest.createdAt,
                    sourceDeviceId = devId
                )
            )
        }
        return out
    }

    fun installSyncedColorizedArtifact(
        desc: ProcessedArtifactDescriptorDto,
        bytes: ByteArray,
        pageKey: String
    ): Result<File> = runCatching {
        ImageSecurityValidator.validateImageBytes(bytes)
        val actualSha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        require(CompanionCrypto.constantTimeEquals(actualSha.lowercase(), desc.artifactSha256.lowercase())) {
            "Synced colorized artifact failed SHA-256 verification"
        }
        val dir = pcSyncedDirForChapter(desc.chapterId).apply { mkdirs() }
        val suffix = if (desc.variant == ProcessedArtifactVariant.TRANSLATED_COLOR) "_tr" else ""
        val dest = File(dir, "p_${desc.pageIndex.toString().padStart(4, '0')}$suffix.png")
        val existingLatest = db.colorizedPages.value[pageKey]?.maxByOrNull { it.createdAt }
        if (existingLatest != null && existingLatest.createdAt > desc.updatedAt && File(existingLatest.outputPath).exists()) {
            return@runCatching File(existingLatest.outputPath)
        }
        val tmp = File(dir, "${dest.name}.${System.nanoTime()}.tmp")
        tmp.writeBytes(bytes)
        if (dest.exists()) dest.delete()
        if (!tmp.renameTo(dest)) {
            tmp.copyTo(dest, overwrite = true)
            tmp.delete()
        }
        db.saveColorizedPageRecord(
            AndroidColorizedPageRecord(
                id = sha256Short("synced:${desc.artifactId}"),
                pageKey = pageKey,
                modelId = desc.modelId.ifBlank { "pc_synced" },
                presetName = desc.presetName.ifBlank { "PC_SYNCED" },
                styleName = desc.styleName.ifBlank { "PC_SYNCED" },
                outputPath = dest.absolutePath,
                createdAt = desc.updatedAt
            )
        )
        db.markChapterHasColorizedLayer(desc.mangaId, desc.chapterId, true)
        _completionEpoch.value = cacheEpochCounter.incrementAndGet()
        dest
    }

    fun pcSyncedDirForChapter(chapterId: Long): File =
        File(pcSyncedCacheDir, chapterId.toString())

    fun importPcSyncedColorizedPages(
        mangaId: Long,
        chapterId: Long,
        pageFilesByIndex: Map<Int, File>,
        pageKeyProvider: (Int) -> String
    ): Int {
        if (pageFilesByIndex.isEmpty()) return 0
        val dir = pcSyncedDirForChapter(chapterId).apply { mkdirs() }
        var count = 0
        pageFilesByIndex.forEach { (idx, srcFile) ->
            if (idx >= 0 && srcFile.exists() && srcFile.length() > 128L) {
                val dest = File(dir, "p_${idx.toString().padStart(4, '0')}.png")
                srcFile.copyTo(dest, overwrite = true)
                db.saveColorizedPageRecord(
                    AndroidColorizedPageRecord(
                        id = sha256Short("pc_sync:$mangaId:$chapterId:$idx"),
                        pageKey = pageKeyProvider(idx),
                        modelId = "pc_synced",
                        presetName = "PC_SYNCED",
                        styleName = "PC_SYNCED",
                        outputPath = dest.absolutePath,
                        createdAt = System.currentTimeMillis()
                    )
                )
                count++
            }
        }
        if (count > 0) {
            db.markChapterHasColorizedLayer(mangaId, chapterId, true)
            _completionEpoch.value = cacheEpochCounter.incrementAndGet()
        }
        return count
    }

    fun resolveBestColorizedFile(
        chapter: AndroidChapterEntity,
        pageIndex: Int,
        pageKey: String,
        identity: ColorizationTaskIdentity? = null,
        fallbackToAnyModel: Boolean = false
    ): File? {
        // 1. Exact current model/style/preset/sourceVariant output takes top priority
        getCachedColorizedFile(pageKey, identity = identity)?.let { return it }
        if (identity != null && identity.sourceVariant != ColorizationTaskIdentity.SOURCE_ORIGINAL) {
            val pcTr = File(pcSyncedDirForChapter(chapter.chapterId), "p_${pageIndex.toString().padStart(4, '0')}_tr.png")
            if (pcTr.exists() && pcTr.length() > 256L) return pcTr
            return null
        }
        // 2. Check PC-synced colorized chapter page bundle for this chapter (ORIGINAL variant)
        val pcFile = File(pcSyncedDirForChapter(chapter.chapterId), "p_${pageIndex.toString().padStart(4, '0')}.png")
        if (pcFile.exists() && pcFile.length() > 256L) return pcFile
        // 3. Optional fallback for chapter-wide CBZ export/sharing across models
        if (fallbackToAnyModel) {
            val rec = db.colorizedPages.value[pageKey]?.firstOrNull { File(it.outputPath).let { f -> f.exists() && f.length() > 128L } }
            if (rec != null) return File(rec.outputPath)
        }
        return null
    }

    fun hasAnyColorizedPagesForChapter(chapter: AndroidChapterEntity): Boolean {
        if (chapter.hasColorizedLayer) return true
        val pcFiles = pcSyncedDirForChapter(chapter.chapterId).listFiles()
        if (pcFiles != null && pcFiles.any { it.isFile && it.length() > 128L }) return true
        return false
    }

    suspend fun clearColorizedCache() = withContext(Dispatchers.IO) {
        cacheDir.deleteRecursively()
        cacheDir.mkdirs()
        pcSyncedCacheDir.mkdirs()
        _completionEpoch.value = cacheEpochCounter.incrementAndGet()
    }

    suspend fun colorizePage(
        pageKey: String,
        imageBytes: ByteArray,
        forceReprocess: Boolean = false,
        identity: ColorizationTaskIdentity? = null
    ): Result<File> {
        val sSnap = db.settings.value
        val dedupKey = "${pageKey}|${identity?.configDirKey() ?: "${sSnap.activeColorModelId}_${sSnap.colorPresetName}_${sSnap.colorStyleName}"}|$forceReprocess"
        return colorizeInFlight.runOrJoin(dedupKey) {
            colorizePageInternal(pageKey, imageBytes, forceReprocess, identity)
        }
    }

    private suspend fun colorizePageInternal(
        pageKey: String,
        imageBytes: ByteArray,
        forceReprocess: Boolean = false,
        identity: ColorizationTaskIdentity? = null
    ): Result<File> = withContext(Dispatchers.IO) {
        _lastError.value = null
        runCatching {
            currentCoroutineContext().ensureActive()
            ImageSecurityValidator.validateImageBytes(imageBytes)
            val s = db.settings.value
            val isColorModelDeactivated = s.activeColorModelId.isBlank()
            val spec = SharedColorizationCatalog.getSpec(s.activeColorModelId)
            val offloadMode = s.pcAiOffloadMode
            val activePc = db.pairedPcs.value.firstOrNull { it.isActive }
            if (isColorModelDeactivated && (offloadMode == AndroidPcAiOffloadMode.PHONE_ONLY || activePc == null)) {
                error("AI colorization model is deactivated. Tap Activate in AI Studio -> Color Models.")
            }

            val preset = runCatching { SharedContentPreset.valueOf(s.colorPresetName) }.getOrDefault(SharedContentPreset.AUTO)
            val resolvedPreset = if (preset == SharedContentPreset.AUTO) SharedContentPreset.MANGA else preset
            val style = runCatching { SharedColorStyle.valueOf(s.colorStyleName) }.getOrDefault(SharedColorStyle.NATURAL_ANIME)
            val execPref = runCatching { AndroidExecutionPreference.valueOf(s.executionPref) }.getOrDefault(AndroidExecutionPreference.AUTO)
            val budget = resolveEffectiveAiBudget(s)

            val contentSha = identity?.pageContentSha256?.takeIf { it.isNotBlank() }
                ?: MessageDigest.getInstance("SHA-256").digest(imageBytes).joinToString("") { "%02x".format(it) }

            val outFile = if (identity != null) {
                val idWithHash = if (identity.pageContentSha256.isBlank()) identity.copy(pageContentSha256 = contentSha) else identity
                File(File(cacheDir, idWithHash.configDirKey()), "${sha256Short(idWithHash.pageBindingSeed())}.png")
            } else {
                File(File(cacheDir, "${spec.id}_${s.colorPresetName}_${s.colorStyleName}"), "${sha256Short("$pageKey|$contentSha")}.png")
            }

            val totalT0Ns = System.nanoTime()
            val decodeT0Ns = System.nanoTime()
            val sourceBitmap = decodeBoundedBitmap(imageBytes, maxSide = (budget.longSide * 3).coerceIn(1024, 1600))
                ?: error("Unable to decode manga page image.")
            val decodeMs = (System.nanoTime() - decodeT0Ns) / 1_000_000.0

            try {
                currentCoroutineContext().ensureActive()
                val origW = sourceBitmap.width
                val origH = sourceBitmap.height
                val preReadT0Ns = System.nanoTime()
                val rawOrigPixels = IntArray(origW * origH)
                sourceBitmap.getPixels(rawOrigPixels, 0, origW, 0, 0, origW, origH)
                val modelInputPixels = if (s.descreenBeforeColorize) {
                    AndroidHalftoneDescreener.descreenPreservingInk(rawOrigPixels, origW, origH)
                } else {
                    rawOrigPixels
                }
                val pageAnalysis = ColorizationPixelCore.analyzeSourcePage(rawOrigPixels, origW, origH)
                val preAnalysisMs = (System.nanoTime() - preReadT0Ns) / 1_000_000.0

                if (!forceReprocess && isValidColorImageFile(outFile)) {
                    val cachedBmp = BitmapFactory.decodeFile(outFile.absolutePath)
                    if (cachedBmp != null) {
                        val genPixels = IntArray(cachedBmp.width * cachedBmp.height)
                        cachedBmp.getPixels(genPixels, 0, cachedBmp.width, 0, 0, cachedBmp.width, cachedBmp.height)
                        val scaledGen = if (cachedBmp.width != origW || cachedBmp.height != origH) {
                            ColorizationPixelCore.resizeBilinearArgb(genPixels, cachedBmp.width, cachedBmp.height, origW, origH)
                        } else genPixels
                        val diag = ColorizationPixelCore.computeDiagnostics(
                            origArgb = rawOrigPixels,
                            genArgb = scaledGen,
                            w = origW,
                            h = origH,
                            modelName = spec.name,
                            styleName = style.label,
                            presetName = resolvedPreset.label,
                            executionProvider = "Cached",
                            processedW = cachedBmp.width,
                            processedH = cachedBmp.height,
                            inputShape = longArrayOf(1, 3, origH.toLong(), origW.toLong()),
                            outputShape = longArrayOf(1, 3, cachedBmp.height.toLong(), cachedBmp.width.toLong()),
                            inferenceMs = 0L
                        )
                        cachedBmp.recycle()
                        _lastDiagnostics.value = diag
                        _completionEpoch.value = cacheEpochCounter.incrementAndGet()
                        return@runCatching outFile
                    }
                }

                if (pageAnalysis.isBlankOrUniform) {
                    val diag = ColorizationPixelCore.computeDiagnostics(
                        origArgb = rawOrigPixels,
                        genArgb = rawOrigPixels,
                        w = origW,
                        h = origH,
                        modelName = spec.name,
                        styleName = style.label,
                        presetName = resolvedPreset.label,
                        executionProvider = "Skipped Blank Page",
                        processedW = origW,
                        processedH = origH,
                        inputShape = longArrayOf(0),
                        outputShape = longArrayOf(0),
                        inferenceMs = 0L
                    )
                    withContext(NonCancellable) {
                        saveBitmapPngAtomically(sourceBitmap, outFile)
                        val recordKey = if (identity != null && identity.sourceVariant != ColorizationTaskIdentity.SOURCE_ORIGINAL) {
                            "$pageKey|${identity.sourceVariant}"
                        } else {
                            pageKey
                        }
                        db.saveColorizedPageRecord(
                            AndroidColorizedPageRecord(
                                id = sha256Short("${outFile.absolutePath}|$contentSha"),
                                pageKey = recordKey,
                                modelId = spec.id,
                                presetName = s.colorPresetName,
                                styleName = s.colorStyleName,
                                outputPath = outFile.absolutePath,
                                createdAt = System.currentTimeMillis()
                            )
                        )
                    }
                    _lastDiagnostics.value = diag
                    _completionEpoch.value = cacheEpochCounter.incrementAndGet()
                    return@runCatching outFile
                }

                _lastProviderNote.value = budget.statusNote

                // Seamless LAN / Hotspot PC Hardware Offloading when paired PC is reachable
                if (offloadMode != AndroidPcAiOffloadMode.PHONE_ONLY && activePc != null) {
                    val pcCap = refreshPcCapabilities(force = offloadMode == AndroidPcAiOffloadMode.PC_ONLY)
                    if (pcCap == null) {
                        if (offloadMode == AndroidPcAiOffloadMode.PC_ONLY) {
                            error(_pcStatusError.value ?: "Paired Windows PC (${activePc.pcName}) is unreachable.")
                        }
                    } else if (!pcCap.colorizationReady) {
                        if (offloadMode == AndroidPcAiOffloadMode.PC_ONLY) {
                            error("Windows PC (${pcCap.pcName}) has no AI colorization model installed.")
                        }
                    } else {
                        val transferBytes = if (imageBytes.size > 4 * 1024 * 1024) {
                            val baos = java.io.ByteArrayOutputStream()
                            sourceBitmap.compress(Bitmap.CompressFormat.JPEG, 92, baos)
                            baos.toByteArray()
                        } else {
                            imageBytes
                        }
                        val remoteJobId = "col_${identity?.chapterId ?: 0L}_${identity?.pageIndex ?: 0}_${System.currentTimeMillis()}"
                        _activePcJobStatus.value = PcRemoteAiJobStatusDto(
                            jobId = remoteJobId,
                            kind = "COLORIZE",
                            state = "RUNNING",
                            stage = "Sending page to ${pcCap.pcName}...",
                            modelId = pcCap.activeColorModelId.ifBlank { s.activeColorModelId },
                            deviceName = pcCap.pcName,
                            progress = 0.15f
                        )
                        val pollJob = scope.launch {
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                delay(600)
                                companionApi.fetchAiJobStatus(activePc, remoteJobId).onSuccess { st ->
                                    _activePcJobStatus.value = st
                                    _lastProviderNote.value = "${pcCap.pcName}: ${st.stage}"
                                }
                            }
                        }
                        val reqDto = PcColorizePageRequest(
                            mangaId = identity?.mangaId ?: 0L,
                            chapterId = identity?.chapterId ?: 0L,
                            pageIndex = identity?.pageIndex ?: 0,
                            pageSha256 = contentSha,
                            modelId = s.activeColorModelId,
                            presetName = s.colorPresetName,
                            styleName = s.colorStyleName,
                            longSideResolution = budget.longSide.coerceIn(384, 768),
                            preserveLineArt = s.colorPreserveLineArt,
                            descreenBeforeColorize = s.descreenBeforeColorize,
                            sourceVariant = identity?.sourceVariant ?: ColorizationTaskIdentity.SOURCE_ORIGINAL,
                            imageWidth = origW,
                            imageHeight = origH,
                            imageBase64 = android.util.Base64.encodeToString(transferBytes, android.util.Base64.NO_WRAP),
                            jobId = remoteJobId
                        )
                        val pcRes = try {
                            companionApi.remoteColorizePage(activePc, reqDto)
                        } finally {
                            pollJob.cancel()
                        }
                        if (pcRes.isSuccess) {
                            val resp = pcRes.getOrThrow()
                            val coloredBytes = android.util.Base64.decode(resp.colorizedImageBase64, android.util.Base64.DEFAULT)
                            val coloredBmp = BitmapFactory.decodeByteArray(coloredBytes, 0, coloredBytes.size)
                            if (coloredBmp != null) {
                                val genPixels = IntArray(coloredBmp.width * coloredBmp.height)
                                coloredBmp.getPixels(genPixels, 0, coloredBmp.width, 0, 0, coloredBmp.width, coloredBmp.height)
                                val scaledGen = if (coloredBmp.width != origW || coloredBmp.height != origH) {
                                    ColorizationPixelCore.resizeBilinearArgb(genPixels, coloredBmp.width, coloredBmp.height, origW, origH)
                                } else genPixels
                                try {
                                    withContext(NonCancellable) {
                                        saveBitmapPngAtomically(coloredBmp, outFile)
                                    }
                                } finally {
                                    coloredBmp.recycle()
                                }

                                val diag = ColorizationPixelCore.computeDiagnostics(
                                    origArgb = rawOrigPixels,
                                    genArgb = scaledGen,
                                    w = origW,
                                    h = origH,
                                    modelName = resp.modelUsed.ifBlank { spec.name },
                                    styleName = style.label,
                                    presetName = resolvedPreset.label,
                                    executionProvider = "PC Hardware (${activePc.pcName} • ${resp.executionProvider})",
                                    processedW = origW,
                                    processedH = origH,
                                    inputShape = longArrayOf(1, 3, origH.toLong(), origW.toLong()),
                                    outputShape = longArrayOf(1, 3, origH.toLong(), origW.toLong()),
                                    inferenceMs = resp.processingMs
                                )
                                _lastDiagnostics.value = diag
                                _lastProviderNote.value = "Colorized on ${activePc.pcName} (${resp.executionProvider})"
                                _activePcJobStatus.value = PcRemoteAiJobStatusDto(
                                    jobId = remoteJobId,
                                    kind = "COLORIZE",
                                    state = "COMPLETED",
                                    stage = "Completed (${resp.executionProvider})",
                                    modelId = resp.modelUsed,
                                    executionProvider = resp.executionProvider,
                                    deviceName = pcCap.pcName,
                                    progress = 1f
                                )
                                val recordKey = if (identity != null && identity.sourceVariant != ColorizationTaskIdentity.SOURCE_ORIGINAL) {
                                    "$pageKey|${identity.sourceVariant}"
                                } else {
                                    pageKey
                                }
                                db.saveColorizedPageRecord(
                                    AndroidColorizedPageRecord(
                                        id = sha256Short("${outFile.absolutePath}|$contentSha"),
                                        pageKey = recordKey,
                                        modelId = resp.modelUsed.ifBlank { spec.id },
                                        presetName = s.colorPresetName,
                                        styleName = s.colorStyleName,
                                        outputPath = outFile.absolutePath,
                                        createdAt = System.currentTimeMillis()
                                    )
                                )
                                _completionEpoch.value = cacheEpochCounter.incrementAndGet()
                                return@runCatching outFile
                            }
                        } else {
                            val pcErr = pcRes.exceptionOrNull()?.message ?: "unreachable"
                            _activePcJobStatus.value = PcRemoteAiJobStatusDto(
                                jobId = remoteJobId,
                                kind = "COLORIZE",
                                state = "FAILED",
                                stage = "Failed",
                                deviceName = pcCap.pcName,
                                errorMessage = pcErr
                            )
                            if (offloadMode == AndroidPcAiOffloadMode.PC_ONLY || !isSpecReadyOnDisk(spec)) {
                                error("PC Colorization failed (${activePc.pcName}): $pcErr")
                            }
                        }
                    }
                } else if (offloadMode == AndroidPcAiOffloadMode.PC_ONLY) {
                    error("No active paired PC connected. Pair on Wi-Fi / Hotspot or switch to Auto / Phone mode.")
                }

                if (s.activeColorModelId.isBlank()) {
                    error("AI colorization model is deactivated on phone. Tap Activate in AI Studio -> Color Models.")
                }
                if (!isSpecReadyOnDisk(spec)) {
                    val pcHint = _pcStatusError.value?.let { " (PC status: $it)" } ?: ""
                    error("${spec.name} is not downloaded on phone$pcHint.")
                }

                val prepT0Ns = System.nanoTime()
                val prepared = ColorizationPixelCore.prepareInputs(
                    argbPixels = modelInputPixels,
                    origW = origW,
                    origH = origH,
                    spec = spec,
                    longSide = budget.longSide,
                    style = style,
                    customPalette = SharedCustomPalette(),
                    referenceColors = emptyList(),
                    preset = resolvedPreset
                )
                val prepMs = preAnalysisMs + (System.nanoTime() - prepT0Ns) / 1_000_000.0

                inferenceMutex.withLock {
                    currentCoroutineContext().ensureActive()
                    lastColorInitNs = 0L
                    lastColorPureInferNs = 0L
                    val t0 = System.currentTimeMillis()
                    val (outFloats, outShape) = runOnnxInferenceWithFallback(
                        spec = spec,
                        prepared = prepared,
                        origPixels = modelInputPixels,
                        origW = origW,
                        origH = origH,
                        execPref = execPref,
                        threads = budget.threads,
                        pageKey = pageKey,
                        style = style,
                        preset = resolvedPreset,
                        mangaId = identity?.mangaId
                    )
                    val infMs = System.currentTimeMillis() - t0
                    currentCoroutineContext().ensureActive()

                    val postT0Ns = System.nanoTime()
                    val coloredPixels = ColorizationPixelCore.decodeAndRestoreInk(
                        output = outFloats,
                        prepared = prepared,
                        spec = spec,
                        origArgb = rawOrigPixels,
                        origW = origW,
                        origH = origH,
                        preserveLineArt = s.colorPreserveLineArt,
                        style = style,
                        customPalette = SharedCustomPalette(),
                        preset = resolvedPreset
                    )

                    val diag = ColorizationPixelCore.computeDiagnostics(
                        origArgb = rawOrigPixels,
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
                    val postMs = (System.nanoTime() - postT0Ns) / 1_000_000.0
                    _lastDiagnostics.value = diag

                    if (!pageAnalysis.isAlreadyColored && diag.changedPixelPercent < 0.05f && diag.coloredPixelPercent < 0.05f) {
                        error("${spec.name} produced no visible color change (${diag.coloredPixelPercent}% colored). Try another model.")
                    }

                    currentCoroutineContext().ensureActive()
                    val finalPixels = if (pageAnalysis.isAlreadyColored && diag.changedPixelPercent < 1.0f) rawOrigPixels else coloredPixels
                    val encT0Ns = System.nanoTime()
                    val outBmp = Bitmap.createBitmap(origW, origH, Bitmap.Config.ARGB_8888)
                    outBmp.setPixels(finalPixels, 0, origW, 0, 0, origW, origH)
                    try {
                        withContext(NonCancellable) {
                            saveBitmapPngAtomically(outBmp, outFile)
                        }
                    } finally {
                        outBmp.recycle()
                    }
                    val encodeMs = (System.nanoTime() - encT0Ns) / 1_000_000.0

                    val cacheT0Ns = System.nanoTime()
                    val recordKey = if (identity != null && identity.sourceVariant != ColorizationTaskIdentity.SOURCE_ORIGINAL) {
                        "$pageKey|${identity.sourceVariant}"
                    } else {
                        pageKey
                    }
                    db.saveColorizedPageRecord(
                        AndroidColorizedPageRecord(
                            id = sha256Short("${outFile.absolutePath}|$contentSha"),
                            pageKey = recordKey,
                            modelId = spec.id,
                            presetName = s.colorPresetName,
                            styleName = s.colorStyleName,
                            outputPath = outFile.absolutePath,
                            createdAt = System.currentTimeMillis()
                        )
                    )
                    val cacheOpsMs = (System.nanoTime() - cacheT0Ns) / 1_000_000.0
                    val stageProfile = com.margacis2.kotatsu.companion.core.AiPipelineStageProfile(
                        kind = "COLORIZE",
                        platform = "ANDROID",
                        modelId = spec.id,
                        modelVersion = spec.expectedSizeBytes.toString(),
                        executionProvider = activeProviderLabel,
                        inputDimensions = "${origW}x${origH}->${prepared.paddedW}x${prepared.paddedH}",
                        batchSize = 1,
                        cpuThreads = budget.threads,
                        modelInitMs = lastColorInitNs / 1_000_000.0,
                        decodeMs = decodeMs,
                        preprocessMs = prepMs,
                        colorInferMs = lastColorPureInferNs / 1_000_000.0,
                        colorPostMs = postMs,
                        encodingMs = encodeMs,
                        cacheOpsMs = cacheOpsMs,
                        inferenceTotalMs = lastColorPureInferNs / 1_000_000.0,
                        totalMs = (System.nanoTime() - totalT0Ns) / 1_000_000.0,
                        heapUsedMb = com.margacis2.kotatsu.companion.core.PerformanceBenchmarkRunner.currentUsedHeapMb(),
                        nativeHeapMb = android.os.Debug.getNativeHeapAllocatedSize() / (1024L * 1024L)
                    )
                    lastColorizationProfile.value = stageProfile
                    android.util.Log.i("KotatsuAiProfile", stageProfile.formatStructuredLog())
                    _completionEpoch.value = cacheEpochCounter.incrementAndGet()
                    outFile
                }
            } finally {
                if (!sourceBitmap.isRecycled) sourceBitmap.recycle()
            }
        }
    }

    fun cancelAutoQueue() {
        autoQueueJob?.cancel()
        autoQueueJob = null
        activeAutoChapterId = 0L
        _autoQueueState.value = AutoColorQueueState()
    }

    fun isPcOffloadAvailable(s: AndroidSettings = db.settings.value): Boolean =
        s.pcAiOffloadMode != AndroidPcAiOffloadMode.PHONE_ONLY && db.pairedPcs.value.any { it.isActive }

    fun enqueueReaderWindow(
        mangaId: Long,
        chapter: AndroidChapterEntity,
        centerPage: Int,
        totalPages: Int,
        pageKeyProvider: (Int) -> String,
        pageHashAndBytesLoader: suspend (Int) -> Pair<ByteArray, String>
    ) {
        val s = db.settings.value
        val modelActive = s.activeColorModelId.isNotBlank()
        val spec = SharedColorizationCatalog.getSpec(s.activeColorModelId)
        val hasLocalOrPc = (modelActive && isSpecReadyOnDisk(spec)) || isPcOffloadAvailable(s)
        if (!s.autoColorizeEnabled || !hasLocalOrPc || totalPages <= 0) {
            if (!s.autoColorizeEnabled || !hasLocalOrPc) cancelAutoQueue()
            return
        }
        val budget = resolveEffectiveAiBudget(s)
        if (budget.pauseBackgroundQueue) {
            _autoQueueState.value = AutoColorQueueState(
                chapterId = chapter.chapterId,
                activePageIndex = -1,
                queuedPages = emptyList(),
                completedCount = 0,
                totalCount = totalPages,
                isRunning = false,
                pausedReason = budget.statusNote
            )
            return
        }

        val window = buildList {
            if (centerPage in 0 until totalPages) add(centerPage)
            for (d in 1..budget.queueDepth) {
                val next = centerPage + d
                if (next in 0 until totalPages) add(next)
            }
            val prev = centerPage - 1
            if (prev in 0 until totalPages) add(prev)
        }.distinct()

        autoQueueJob?.cancel()
        activeAutoChapterId = chapter.chapterId
        autoQueueJob = scope.launch {
            var doneInWindow = 0
            try {
                for (pIdx in window) {
                    currentCoroutineContext().ensureActive()
                    if (activeAutoChapterId != chapter.chapterId) break
                    val (bytes, hash) = pageHashAndBytesLoader(pIdx)
                    if (bytes.isEmpty()) continue
                    val id = buildTaskIdentity(mangaId, chapter, pIdx, hash, db.settings.value)
                    val baseKey = pageKeyProvider(pIdx)
                    if (getCachedColorizedFile(baseKey, identity = id) != null) {
                        doneInWindow++
                        continue
                    }
                    _autoQueueState.value = AutoColorQueueState(
                        chapterId = chapter.chapterId,
                        activePageIndex = pIdx,
                        queuedPages = window.dropWhile { it != pIdx },
                        completedCount = doneInWindow,
                        totalCount = window.size,
                        isRunning = true,
                        pausedReason = null
                    )
                    runCatching {
                        colorizePage(
                            pageKey = baseKey,
                            imageBytes = bytes,
                            forceReprocess = false,
                            identity = id
                        ).getOrThrow()
                    }
                    doneInWindow++
                }
                _autoQueueState.value = AutoColorQueueState(
                    chapterId = chapter.chapterId,
                    activePageIndex = -1,
                    queuedPages = emptyList(),
                    completedCount = doneInWindow,
                    totalCount = window.size,
                    isRunning = false,
                    pausedReason = null
                )
            } catch (_: CancellationException) {
                _autoQueueState.value = _autoQueueState.value.copy(isRunning = false)
            }
        }
    }

    fun startChapterColorization(
        chapterId: Long,
        totalPages: Int,
        pageKeyProvider: (Int) -> String,
        pageBytesLoader: suspend (Int) -> ByteArray,
        identityProvider: (suspend (Int, ByteArray) -> ColorizationTaskIdentity)? = null,
        onPageCompleted: (suspend (Int, File, ColorizationTaskIdentity?) -> Unit)? = null
    ) {
        if (chapterJobs[chapterId]?.isActive == true) return
        val s = db.settings.value
        val spec = SharedColorizationCatalog.getSpec(s.activeColorModelId)
        if (s.activeColorModelId.isBlank() && !isPcOffloadAvailable()) {
            updateChapterProgress(
                chapterId,
                AndroidChapterColorProgress(
                    completed = 0,
                    total = totalPages,
                    isRunning = false,
                    errorMessage = "AI colorization model is deactivated. Tap Activate in AI Studio -> Color Models."
                )
            )
            return
        }
        if ((s.activeColorModelId.isBlank() || !isSpecReadyOnDisk(spec)) && !isPcOffloadAvailable()) {
            updateChapterProgress(
                chapterId,
                AndroidChapterColorProgress(
                    completed = 0,
                    total = totalPages,
                    isRunning = false,
                    errorMessage = "${spec.name} is not downloaded yet and no paired PC is connected."
                )
            )
            return
        }
        val job = scope.launch {
            runChapterBatchLoop(
                chapterId = chapterId,
                totalPages = totalPages,
                isBackgroundWorker = false,
                pageKeyProvider = pageKeyProvider,
                pageBytesLoader = pageBytesLoader,
                identityProvider = identityProvider,
                onPageCompleted = onPageCompleted
            )
        }
        chapterJobs[chapterId] = job
    }

    fun startBackgroundChapterColorization(
        mangaId: Long,
        chapter: AndroidChapterEntity
    ): Boolean {
        val s = db.settings.value
        val spec = SharedColorizationCatalog.getSpec(s.activeColorModelId)
        if ((s.activeColorModelId.isBlank() || !isSpecReadyOnDisk(spec)) && !isPcOffloadAvailable()) {
            updateChapterProgress(
                chapter.chapterId,
                AndroidChapterColorProgress(
                    completed = 0,
                    total = chapter.pageCount.coerceAtLeast(1),
                    isRunning = false,
                    isBackgroundWorker = true,
                    errorMessage = if (s.activeColorModelId.isBlank()) {
                        "AI colorization model is deactivated. Tap Activate in AI Studio -> Color Models."
                    } else {
                        "${spec.name} is not downloaded yet and no paired PC is connected."
                    }
                )
            )
            return false
        }
        chapterJobs[chapter.chapterId]?.cancel()
        val req = OneTimeWorkRequestBuilder<ChapterColorizeWorker>()
            .setInputData(
                workDataOf(
                    ChapterColorizeWorker.KEY_MANGA_ID to mangaId,
                    ChapterColorizeWorker.KEY_CHAPTER_ID to chapter.chapterId,
                    ChapterColorizeWorker.KEY_CHAPTER_TITLE to chapter.title
                )
            )
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            "kotatsu_ai_chapter_${chapter.chapterId}",
            ExistingWorkPolicy.REPLACE,
            req
        )
        updateChapterProgress(
            chapter.chapterId,
            AndroidChapterColorProgress(
                completed = 0,
                total = chapter.pageCount.coerceAtLeast(1),
                isRunning = true,
                isBackgroundWorker = true
            )
        )
        return true
    }

    suspend fun performBackgroundChapterColorization(
        mangaId: Long,
        chapterId: Long,
        onProgress: suspend (completed: Int, total: Int, status: String) -> Unit
    ): Boolean = withContext(Dispatchers.IO) {
        val chapter = db.chaptersByManga.value[mangaId]?.firstOrNull { it.chapterId == chapterId }
            ?: return@withContext false
        val factory = chapterAccessorFactory ?: return@withContext false
        val accessor = factory(chapter).getOrNull() ?: return@withContext false
        accessor.use { src ->
            runChapterBatchLoop(
                chapterId = chapterId,
                totalPages = src.pageCount,
                isBackgroundWorker = true,
                pageKeyProvider = { idx -> src.pageStableKey(idx) },
                pageBytesLoader = { idx -> src.loadPageBytesWithHash(idx).first },
                identityProvider = { idx, _ ->
                    val hash = src.loadPageBytesWithHash(idx).second
                    buildTaskIdentity(mangaId, chapter, idx, hash, db.settings.value)
                },
                onProgressCallback = onProgress
            )
        }
        val st = _chapterProgress.value[chapterId]
        st != null && st.completed > 0
    }

    fun markBackgroundChapterCancelled(chapterId: Long) {
        val prev = _chapterProgress.value[chapterId] ?: return
        updateChapterProgress(chapterId, prev.copy(isRunning = false, errorMessage = "Stopped"))
    }

    private suspend fun runChapterBatchLoop(
        chapterId: Long,
        totalPages: Int,
        isBackgroundWorker: Boolean,
        pageKeyProvider: (Int) -> String,
        pageBytesLoader: suspend (Int) -> ByteArray,
        identityProvider: (suspend (Int, ByteArray) -> ColorizationTaskIdentity)?,
        onProgressCallback: (suspend (Int, Int, String) -> Unit)? = null,
        onPageCompleted: (suspend (Int, File, ColorizationTaskIdentity?) -> Unit)? = null
    ) {
        var completed = 0
        var failures = 0
        var lastError: String? = null
        var lastInf = 0L
        updateChapterProgress(chapterId, AndroidChapterColorProgress(0, totalPages, true, isBackgroundWorker))
        try {
            for (i in 0 until totalPages) {
                currentCoroutineContext().ensureActive()
                val key = pageKeyProvider(i)
                val bytes = runCatching { pageBytesLoader(i) }.getOrDefault(ByteArray(0))
                if (bytes.isEmpty()) {
                    failures++
                    if (lastError == null) lastError = "Page ${i + 1} failed to load"
                    continue
                }
                val id = if (identityProvider != null) runCatching { identityProvider(i, bytes) }.getOrNull() else null
                val cached = getCachedColorizedFile(key, identity = id)
                if (cached != null) {
                    runCatching { onPageCompleted?.invoke(i, cached, id) }
                    completed++
                } else {
                    runCatching {
                        colorizePage(key, bytes, identity = id).getOrThrow()
                    }.onSuccess { outFile ->
                        runCatching { onPageCompleted?.invoke(i, outFile, id) }
                        completed++
                        lastInf = _lastDiagnostics.value?.inferenceMs ?: lastInf
                    }.onFailure { err ->
                        if (err is CancellationException) throw err
                        failures++
                        if (lastError == null) lastError = "p.${i + 1}: ${err.message ?: "error"}"
                    }
                }
                updateChapterProgress(
                    chapterId,
                    AndroidChapterColorProgress(completed, totalPages, true, isBackgroundWorker, lastInf, lastError)
                )
                onProgressCallback?.invoke(
                    completed,
                    totalPages,
                    "Page $completed / $totalPages (${lastInf}ms/pg)"
                )
            }
            val summaryErr = when {
                failures == 0 -> null
                completed > 0 -> "$completed/$totalPages colorized ($failures skipped: ${lastError ?: "error"})"
                else -> lastError ?: "Chapter colorization failed"
            }
            updateChapterProgress(
                chapterId,
                AndroidChapterColorProgress(completed, totalPages, false, isBackgroundWorker, lastInf, summaryErr)
            )
        } catch (ce: CancellationException) {
            updateChapterProgress(
                chapterId,
                AndroidChapterColorProgress(completed, totalPages, false, isBackgroundWorker, lastInf, "Stopped")
            )
            throw ce
        } catch (t: Throwable) {
            updateChapterProgress(
                chapterId,
                AndroidChapterColorProgress(completed, totalPages, false, isBackgroundWorker, lastInf, t.message ?: "Error")
            )
        }
    }

    fun cancelChapterColorization(chapterId: Long) {
        chapterJobs[chapterId]?.cancel()
        WorkManager.getInstance(context).cancelUniqueWork("kotatsu_ai_chapter_$chapterId")
        val prev = _chapterProgress.value[chapterId] ?: return
        updateChapterProgress(chapterId, prev.copy(isRunning = false, errorMessage = "Stopped"))
    }

    fun cancelChapterTranslateAndColor(chapterId: Long) {
        translateColorJobs[chapterId]?.cancel()
        val prev = _translateColorProgress.value[chapterId] ?: return
        _translateColorProgress.value = _translateColorProgress.value.toMutableMap().apply {
            put(chapterId, prev.copy(isRunning = false, currentStage = "Cancelled", errorMessage = "Cancelled"))
        }
    }

    /**
     * Unified, resumable Translate + Color chapter pipeline:
     * For every page in reading order:
     * 1. Loads original page (immutable).
     * 2. Translates text + generates inpainted text-free layer (reusing valid cache).
     * 3. Reuses existing SOURCE_ORIGINAL colorized artwork if already on disk; otherwise colorizes
     *    the inpainted artwork via PC / Auto / Phone mode.
     * 4. Composites erased text-boxes + crisp English text into translated_colorized_<configKey>.png.
     */
    fun startChapterTranslateAndColor(
        mangaId: Long,
        chapter: AndroidChapterEntity,
        totalPages: Int,
        sourceLangHint: String,
        readingDirection: com.margacis2.kotatsu.android.core.common.AndroidReadingDirection,
        translationManager: MangaTranslationManager,
        pageKeyProvider: (Int) -> String,
        pageBytesAndHashLoader: suspend (Int) -> Pair<ByteArray, String>,
        retryFailedOnly: Boolean = false,
        onPageCompleted: (suspend (Int, File) -> Unit)? = null
    ) {
        val chId = chapter.chapterId
        if (translateColorJobs[chId]?.isActive == true) return
        val prevFailed = _translateColorProgress.value[chId]?.failedPageIndices.orEmpty()
        val job = scope.launch {
            var completed = 0
            val failedSet = linkedSetOf<Int>()
            var lastErr: String? = null
            val contextLines = ArrayDeque<String>(6)

            fun emitProg(pageIdx: Int, running: Boolean, stage: String, err: String? = lastErr) {
                _translateColorProgress.value = _translateColorProgress.value.toMutableMap().apply {
                    put(
                        chId,
                        TranslateAndColorProgress(
                            chapterId = chId,
                            completed = completed,
                            failed = failedSet.size,
                            total = totalPages,
                            currentPage = pageIdx,
                            isRunning = running,
                            currentStage = stage,
                            failedPageIndices = failedSet.toSet(),
                            errorMessage = err
                        )
                    )
                }
            }

            emitProg(0, true, "Starting Translate + Color...")
            try {
                for (i in 0 until totalPages) {
                    currentCoroutineContext().ensureActive()
                    if (retryFailedOnly && prevFailed.isNotEmpty() && i !in prevFailed) {
                        completed++
                        continue
                    }
                    val s = db.settings.value
                    val pageKey = pageKeyProvider(i)
                    val (origBytes, origSha) = runCatching { pageBytesAndHashLoader(i) }.getOrDefault(ByteArray(0) to "")
                    if (origBytes.isEmpty()) {
                        failedSet.add(i)
                        if (lastErr == null) lastErr = "Page ${i + 1}: failed to load image"
                        emitProg(i, true, "Page ${i + 1} load failed")
                        continue
                    }

                    val origColorId = buildTaskIdentity(
                        mangaId, chapter, i, origSha, s,
                        sourceVariant = ColorizationTaskIdentity.SOURCE_ORIGINAL
                    )
                    val existingOrigColor = resolveBestColorizedFile(
                        chapter,
                        i,
                        pageKey,
                        identity = origColorId,
                        fallbackToAnyModel = true
                    )

                    // Check if final Translated + Colorized page already exists on disk (resume support)
                    if (!retryFailedOnly) {
                        val existingTrSrc = translationManager.resolveTranslatedColorizeSource(pageKey)
                        val trCfgKey = if (existingOrigColor != null) {
                            origColorId.configDirKey()
                        } else if (existingTrSrc != null) {
                            val bSha = translationManager.cachedFileSha256Hex(existingTrSrc.first)
                            buildTaskIdentity(mangaId, chapter, i, bSha, s, sourceVariant = ColorizationTaskIdentity.SOURCE_TRANSLATED).configDirKey()
                        } else null
                        if (trCfgKey != null && translationManager.resolveCachedTranslatedColorizedFile(pageKey, trCfgKey) != null) {
                            completed++
                            emitProg(i, true, "Page ${i + 1} cached")
                            continue
                        }
                    }

                    emitProg(i, true, "Translating page ${i + 1}/$totalPages...")
                    val trRes = translationManager.translatePage(
                        mangaId = mangaId,
                        chapter = chapter,
                        pageIndex = i,
                        pageKey = pageKey,
                        imageBytes = origBytes,
                        contentSha256 = origSha,
                        sourceLangHint = sourceLangHint,
                        readingDirection = readingDirection,
                        chapterContext = contextLines.toList(),
                        forceReprocess = retryFailedOnly && i in prevFailed
                    )
                    if (trRes.isFailure) {
                        val err = trRes.exceptionOrNull()
                        if (err is CancellationException) throw err
                        failedSet.add(i)
                        if (lastErr == null) lastErr = "p.${i + 1} translate: ${err?.message ?: "error"}"
                        emitProg(i, true, "Page ${i + 1} translation failed")
                        continue
                    }
                    trRes.getOrNull()?.metadata?.regions?.takeLast(4)?.forEach { r ->
                        if (r.sourceText.isNotBlank()) {
                            if (contextLines.size >= 6) contextLines.removeFirst()
                            contextLines.addLast(r.sourceText)
                        }
                    }

                    // Reuse existing colorized artwork if present; otherwise colorize inpainted/original
                    val trSrc = translationManager.resolveTranslatedColorizeSource(pageKey)
                    val inpaintedFile = translationManager.resolveInpaintedArtworkFile(pageKey)
                    val finalResult: Result<File> = if (existingOrigColor != null) {
                        emitProg(i, true, "Compositing English onto colorized page ${i + 1}/$totalPages...")
                        if (translationManager.getMetadataForPage(pageKey) != null) {
                            translationManager.compositeTranslatedTextOntoColorizedFile(
                                pageKey = pageKey,
                                colorizedBaseFile = existingOrigColor,
                                colorConfigKey = origColorId.configDirKey(),
                                settings = s,
                                inpaintedArtworkFile = inpaintedFile
                            )
                        } else {
                            Result.success(existingOrigColor)
                        }
                    } else {
                        emitProg(i, true, "Colorizing page ${i + 1}/$totalPages...")
                        val baseFile = trSrc?.first
                        val baseBytes = baseFile?.takeIf { it.exists() }?.readBytes() ?: origBytes
                        val baseSha = if (baseFile != null && baseFile.exists()) {
                            translationManager.cachedFileSha256Hex(baseFile)
                        } else origSha
                        val trColorId = buildTaskIdentity(
                            mangaId, chapter, i, baseSha, s,
                            sourceVariant = ColorizationTaskIdentity.SOURCE_TRANSLATED
                        )
                        colorizePage(
                            pageKey = pageKey,
                            imageBytes = baseBytes,
                            forceReprocess = retryFailedOnly && i in prevFailed,
                            identity = trColorId
                        ).mapCatching { coloredBase ->
                            if (translationManager.getMetadataForPage(pageKey) != null) {
                                translationManager.compositeTranslatedTextOntoColorizedFile(
                                    pageKey = pageKey,
                                    colorizedBaseFile = coloredBase,
                                    colorConfigKey = trColorId.configDirKey(),
                                    settings = s,
                                    inpaintedArtworkFile = null
                                ).getOrThrow()
                            } else coloredBase
                        }
                    }

                    finalResult.onSuccess { outFile ->
                        completed++
                        runCatching { onPageCompleted?.invoke(i, outFile) }
                        emitProg(i, true, "Completed page ${i + 1}/$totalPages")
                    }.onFailure { err ->
                        if (err is CancellationException) throw err
                        failedSet.add(i)
                        if (lastErr == null) lastErr = "p.${i + 1} colorize: ${err.message ?: "error"}"
                        emitProg(i, true, "Page ${i + 1} colorization failed")
                    }
                }
                val summary = when {
                    failedSet.isEmpty() -> null
                    completed > 0 -> "$completed/$totalPages ready (${failedSet.size} failed: ${lastErr ?: "error"})"
                    else -> lastErr ?: "Translate + Color failed"
                }
                emitProg(totalPages - 1, false, if (failedSet.isEmpty()) "Completed" else "Finished with errors", summary)
            } catch (ce: CancellationException) {
                emitProg(-1, false, "Cancelled", "Cancelled")
                throw ce
            } catch (t: Throwable) {
                emitProg(-1, false, "Failed", t.message ?: "Translate + Color failed")
            }
        }
        translateColorJobs[chId] = job
    }

    fun exportPageToGallery(sourceFile: File, displayTitle: String): Result<String> = runCatching {
        require(sourceFile.exists()) { "Colorized file not found." }
        val fileName = "${displayTitle.replace(Regex("[^a-zA-Z0-9._-]"), "_").take(50)}_${System.currentTimeMillis()}.png"
        val resolver = context.contentResolver
        val cv = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/Kotatsu")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv)
            ?: error("Could not create MediaStore gallery entry.")
        resolver.openOutputStream(uri)?.use { out ->
            FileInputStream(sourceFile).use { input -> input.copyTo(out) }
        } ?: error("Cannot write gallery output stream.")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            cv.clear()
            cv.put(MediaStore.Images.Media.IS_PENDING, 0)
            resolver.update(uri, cv, null, null)
        }
        fileName
    }

    suspend fun exportColorizedChapterToCbzUri(
        manga: AndroidMangaEntity,
        chapter: AndroidChapterEntity,
        totalPages: Int,
        targetUri: Uri,
        pageKeyProvider: (Int) -> String,
        pageBytesLoader: suspend (Int) -> ByteArray,
        identityProvider: (suspend (Int, ByteArray) -> ColorizationTaskIdentity)? = null
    ): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            val tmpFile = File(context.cacheDir, "color_export_${chapter.chapterId}_${System.currentTimeMillis()}.cbz")
            try {
                val colorCount = buildColorizedCbzArchive(
                    manga = manga,
                    chapter = chapter,
                    totalPages = totalPages,
                    outCbz = tmpFile,
                    pageKeyProvider = pageKeyProvider,
                    pageBytesLoader = pageBytesLoader,
                    identityProvider = identityProvider
                )
                context.contentResolver.openOutputStream(targetUri)?.use { out ->
                    FileInputStream(tmpFile).use { it.copyTo(out) }
                } ?: error("Cannot write CBZ to selected URI.")
                colorCount
            } finally {
                tmpFile.delete()
            }
        }
    }

    fun cancelChapterExport(chapterId: Long) {
        exportJobs[chapterId]?.cancel()
        _exportProgress.value = _exportProgress.value.toMutableMap().apply {
            remove(chapterId)
        }
    }

    /**
     * Checks which pages have final Translated+Colorized / Colorized / Translated files on disk
     * before exporting CBZ so incomplete chapters can be flagged cleanly.
     */
    suspend fun inspectChapterExportReadiness(
        chapter: AndroidChapterEntity,
        totalPages: Int,
        translationManager: MangaTranslationManager?,
        preferTranslatedAndColorized: Boolean = true,
        pageKeyProvider: (Int) -> String,
        pageShaProvider: suspend (Int) -> String,
        exportMode: ChapterExportMode = if (preferTranslatedAndColorized) {
            ChapterExportMode.TRANSLATED_AND_COLORIZED
        } else {
            ChapterExportMode.COLORIZED
        }
    ): ChapterExportReadiness = withContext(Dispatchers.IO) {
        val s = db.settings.value
        var trColCount = 0
        var colOnlyCount = 0
        var trOnlyCount = 0
        val missing = mutableListOf<Int>()
        for (i in 0 until totalPages) {
            val key = pageKeyProvider(i)
            val origSha = runCatching { pageShaProvider(i) }.getOrDefault("")
            val origId = if (origSha.isNotBlank()) buildTaskIdentity(chapter.mangaId, chapter, i, origSha, s, sourceVariant = ColorizationTaskIdentity.SOURCE_ORIGINAL) else null
            val origColor = resolveBestColorizedFile(chapter, i, key, identity = origId, fallbackToAnyModel = true)
            val trSrc = translationManager?.resolveTranslatedColorizeSource(key)
            val trColorId = trSrc?.let { (bf, _) ->
                val bSha = translationManager.cachedFileSha256Hex(bf)
                buildTaskIdentity(chapter.mangaId, chapter, i, bSha, s, sourceVariant = ColorizationTaskIdentity.SOURCE_TRANSLATED)
            }
            val trColor = when {
                translationManager != null && origId != null && translationManager.resolveCachedTranslatedColorizedFile(key, origId.configDirKey()) != null ->
                    translationManager.resolveCachedTranslatedColorizedFile(key, origId.configDirKey())
                translationManager != null && trColorId != null && translationManager.resolveCachedTranslatedColorizedFile(key, trColorId.configDirKey()) != null ->
                    translationManager.resolveCachedTranslatedColorizedFile(key, trColorId.configDirKey())
                trColorId != null -> resolveBestColorizedFile(chapter, i, key, identity = trColorId, fallbackToAnyModel = false)
                else -> null
            }
            val trOnly = translationManager?.resolveBestTranslatedFile(key)
            if (trColor != null || (origColor != null && trOnly != null)) trColCount++
            if (origColor != null) colOnlyCount++
            if (trOnly != null) trOnlyCount++

            val readyForMode = when (exportMode) {
                ChapterExportMode.COLORIZED -> origColor != null
                ChapterExportMode.TRANSLATED -> trOnly != null
                ChapterExportMode.TRANSLATED_AND_COLORIZED -> trColor != null || (origColor != null && trOnly != null)
            }
            if (!readyForMode) missing.add(i + 1)
        }
        ChapterExportReadiness(
            totalPages = totalPages,
            translatedAndColoredCount = trColCount,
            coloredOnlyCount = colOnlyCount,
            translatedOnlyCount = trOnlyCount,
            missingPages = missing
        )
    }

    suspend fun buildFinishedChapterShareCbz(
        manga: AndroidMangaEntity,
        chapter: AndroidChapterEntity,
        totalPages: Int,
        translationManager: MangaTranslationManager?,
        preferTranslatedAndColorized: Boolean = true,
        pageKeyProvider: (Int) -> String,
        pageBytesLoader: suspend (Int) -> ByteArray,
        identityProvider: (suspend (Int, ByteArray) -> ColorizationTaskIdentity)? = null,
        exportMode: ChapterExportMode = if (preferTranslatedAndColorized) {
            ChapterExportMode.TRANSLATED_AND_COLORIZED
        } else {
            ChapterExportMode.COLORIZED
        }
    ): Result<Pair<File, Int>> = withContext(Dispatchers.IO) {
        val chId = chapter.chapterId
        val deferred = kotlinx.coroutines.CompletableDeferred<Result<Pair<File, Int>>>()
        val job = scope.launch {
            val res = runCatching {
                val shareDir = File(context.cacheDir, "shared_cbz").apply { mkdirs() }
                // Clean old temporary share CBZs older than 24h
                val cutoff = System.currentTimeMillis() - 24L * 3600L * 1000L
                shareDir.listFiles()?.filter { it.isFile && it.lastModified() < cutoff }?.forEach { runCatching { it.delete() } }

                val safeManga = manga.title.replace(Regex("[^a-zA-Z0-9._-]"), "_").take(36).ifBlank { "manga" }
                val safeCh = chapter.title.replace(Regex("[^a-zA-Z0-9._-]"), "_").take(28).ifBlank { "ch_${chapter.chapterId}" }
                val suffix = exportMode.fileSuffix
                val outCbz = CompanionCbzArchive.resolveSafeDestFile(shareDir, "${safeManga}_${safeCh}_$suffix.cbz")

                val exportDir = File(context.cacheDir, "cbz_export_${chapter.chapterId}_${System.currentTimeMillis()}").apply { mkdirs() }
                val s = db.settings.value
                var processedCount = 0
                try {
                    for (i in 0 until totalPages) {
                        currentCoroutineContext().ensureActive()
                        _exportProgress.value = _exportProgress.value.toMutableMap().apply {
                            put(chId, ChapterExportProgress(chId, i, totalPages, true, "Packing page ${i + 1}/$totalPages..."))
                        }
                        val key = pageKeyProvider(i)
                        val orig = runCatching { pageBytesLoader(i) }.getOrDefault(ByteArray(0))
                        val origId = if (identityProvider != null && orig.isNotEmpty()) identityProvider(i, orig) else null
                        val origColor = resolveBestColorizedFile(chapter, i, key, identity = origId, fallbackToAnyModel = true)

                        var chosenFile: File? = when (exportMode) {
                            ChapterExportMode.COLORIZED -> origColor
                            ChapterExportMode.TRANSLATED -> translationManager?.resolveBestTranslatedFile(key)
                            ChapterExportMode.TRANSLATED_AND_COLORIZED -> {
                                if (translationManager != null) {
                                    val trSrc = translationManager.resolveTranslatedColorizeSource(key)
                                    val trColorId = trSrc?.let { (bf, _) ->
                                        val bSha = translationManager.cachedFileSha256Hex(bf)
                                        buildTaskIdentity(manga.mangaId, chapter, i, bSha, s, sourceVariant = ColorizationTaskIdentity.SOURCE_TRANSLATED)
                                    }
                                    var combined = listOfNotNull(
                                        origId?.let { translationManager.resolveCachedTranslatedColorizedFile(key, it.configDirKey()) },
                                        trColorId?.let { translationManager.resolveCachedTranslatedColorizedFile(key, it.configDirKey()) },
                                        trColorId?.let { resolveBestColorizedFile(chapter, i, key, identity = it, fallbackToAnyModel = false) }
                                    ).firstOrNull { it.exists() && it.length() > 256L }

                                    if (combined == null && origColor != null && origId != null && translationManager.getMetadataForPage(key) != null) {
                                        combined = translationManager.compositeTranslatedTextOntoColorizedFile(
                                            pageKey = key,
                                            colorizedBaseFile = origColor,
                                            colorConfigKey = origId.configDirKey(),
                                            settings = s,
                                            inpaintedArtworkFile = translationManager.resolveInpaintedArtworkFile(key)
                                        ).getOrNull()
                                    }
                                    combined ?: origColor ?: translationManager.resolveBestTranslatedFile(key)
                                } else {
                                    origColor
                                }
                            }
                        }

                        val padded = (i + 1).toString().padStart(4, '0')
                        if (chosenFile != null && chosenFile.exists() && chosenFile.length() > 256L) {
                            chosenFile.copyTo(File(exportDir, "$padded.png"), overwrite = true)
                            processedCount++
                        } else if (orig.isNotEmpty()) {
                            File(exportDir, "$padded.jpg").writeBytes(orig)
                        }
                    }
                    _exportProgress.value = _exportProgress.value.toMutableMap().apply {
                        put(chId, ChapterExportProgress(chId, totalPages, totalPages, true, "Writing CBZ archive..."))
                    }
                    val meta = CbzPackageMeta(
                        manga = CompanionMangaMetaDto(
                            mangaId = manga.mangaId,
                            title = manga.title,
                            authors = manga.authors,
                            sourceName = manga.sourceName,
                            url = manga.url,
                            publicUrl = manga.publicUrl
                        ),
                        chapter = CompanionChapterMetaDto(
                            chapterId = chapter.chapterId,
                            title = "${chapter.title} [${exportMode.label}]",
                            number = chapter.number,
                            pageCount = totalPages,
                            sourceName = chapter.sourceName
                        )
                    )
                    CompanionCbzArchive.buildNormalizedCbz(exportDir, outCbz, meta)
                    outCbz to processedCount
                } finally {
                    runCatching { exportDir.deleteRecursively() }
                    _exportProgress.value = _exportProgress.value.toMutableMap().apply { remove(chId) }
                }
            }
            deferred.complete(res)
        }
        exportJobs[chId] = job
        deferred.await()
    }

    suspend fun buildColorizedChapterShareCbz(
        manga: AndroidMangaEntity,
        chapter: AndroidChapterEntity,
        totalPages: Int,
        pageKeyProvider: (Int) -> String,
        pageBytesLoader: suspend (Int) -> ByteArray,
        identityProvider: (suspend (Int, ByteArray) -> ColorizationTaskIdentity)? = null
    ): Result<Pair<File, Int>> = withContext(Dispatchers.IO) {
        runCatching {
            val shareDir = File(context.cacheDir, "shared_cbz").apply { mkdirs() }
            val safeManga = manga.title.replace(Regex("[^a-zA-Z0-9._-]"), "_").take(36).ifBlank { "manga" }
            val safeCh = chapter.title.replace(Regex("[^a-zA-Z0-9._-]"), "_").take(28).ifBlank { "ch_${chapter.chapterId}" }
            val outCbz = File(shareDir, "${safeManga}_${safeCh}_AI_Colored.cbz")
            val coloredCount = buildColorizedCbzArchive(
                manga = manga,
                chapter = chapter,
                totalPages = totalPages,
                outCbz = outCbz,
                pageKeyProvider = pageKeyProvider,
                pageBytesLoader = pageBytesLoader,
                identityProvider = identityProvider
            )
            outCbz to coloredCount
        }
    }

    private suspend fun buildColorizedCbzArchive(
        manga: AndroidMangaEntity,
        chapter: AndroidChapterEntity,
        totalPages: Int,
        outCbz: File,
        pageKeyProvider: (Int) -> String,
        pageBytesLoader: suspend (Int) -> ByteArray,
        identityProvider: (suspend (Int, ByteArray) -> ColorizationTaskIdentity)?
    ): Int {
        val exportDir = File(context.cacheDir, "color_build_${chapter.chapterId}_${System.currentTimeMillis()}").apply { mkdirs() }
        var colorCount = 0
        try {
            for (i in 0 until totalPages) {
                val key = pageKeyProvider(i)
                val orig = runCatching { pageBytesLoader(i) }.getOrDefault(ByteArray(0))
                val id = if (identityProvider != null && orig.isNotEmpty()) identityProvider(i, orig) else null
                val colorizedFile = resolveBestColorizedFile(
                    chapter = chapter,
                    pageIndex = i,
                    pageKey = key,
                    identity = id,
                    fallbackToAnyModel = true
                )
                val padded = (i + 1).toString().padStart(4, '0')
                if (colorizedFile != null && colorizedFile.exists()) {
                    colorizedFile.copyTo(File(exportDir, "$padded.png"), overwrite = true)
                    colorCount++
                } else if (orig.isNotEmpty()) {
                    File(exportDir, "$padded.jpg").writeBytes(orig)
                }
            }
            val meta = CbzPackageMeta(
                manga = CompanionMangaMetaDto(
                    mangaId = manga.mangaId,
                    title = manga.title,
                    authors = manga.authors,
                    sourceName = manga.sourceName,
                    url = manga.url,
                    publicUrl = manga.publicUrl
                ),
                chapter = CompanionChapterMetaDto(
                    chapterId = chapter.chapterId,
                    title = "${chapter.title} [AI Colorized]",
                    number = chapter.number,
                    pageCount = totalPages,
                    sourceName = chapter.sourceName
                )
            )
            CompanionCbzArchive.buildNormalizedCbz(exportDir, outCbz, meta)
            return colorCount
        } finally {
            exportDir.deleteRecursively()
        }
    }

    private fun buildSessionOptionsFor(
        mode: AndroidExecutionPreference,
        threads: Int,
        disableMemArena: Boolean
    ): Pair<OrtSession.SessionOptions, String> {
        var label = "CPU"
        val effThreads = com.margacis2.kotatsu.android.core.common.AndroidHardwareDetector.effectiveInferenceThreads(threads).coerceIn(1, 6)
        val opts = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(effThreads)
            setInterOpNumThreads(1)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            if (disableMemArena) {
                runCatching { setCPUArenaAllocator(false) }
                runCatching { setMemoryPatternOptimization(false) }
            }
            when (mode) {
                AndroidExecutionPreference.NNAPI -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                        addNnapi()
                        label = "NNAPI"
                    }
                }
                AndroidExecutionPreference.XNNPACK -> {
                    runCatching { addConfigEntry("session.intra_op.allow_spinning", "0") }
                    if (runCatching { addXnnpack(mapOf("intra_op_num_threads" to effThreads.toString())) }.isSuccess) {
                        label = "XNNPACK"
                    }
                }
                AndroidExecutionPreference.AUTO -> {
                    runCatching { addConfigEntry("session.intra_op.allow_spinning", "0") }
                    if (runCatching { addXnnpack(mapOf("intra_op_num_threads" to effThreads.toString())) }.isSuccess) {
                        label = "XNNPACK"
                    } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1 && runCatching { addNnapi() }.isSuccess) {
                        label = "NNAPI"
                    }
                }
                AndroidExecutionPreference.CPU_ONLY -> Unit
            }
        }
        return opts to label
    }

    private fun getOrCreateSessionForFile(
        spec: SharedModelSpec,
        targetFile: File,
        execPref: AndroidExecutionPreference,
        threads: Int,
        forceSafeCpu: Boolean
    ): OrtSession {
        val heavyModel = spec.expectedSizeBytes > 100L * 1024 * 1024
        val effectivePref = when {
            forceSafeCpu -> AndroidExecutionPreference.CPU_ONLY
            execPref == AndroidExecutionPreference.NNAPI && nnapiUnsafeModels.contains(spec.id) -> AndroidExecutionPreference.XNNPACK
            else -> execPref
        }
        val key = "${targetFile.absolutePath}|$threads|${effectivePref.name}|$forceSafeCpu"
        val existing = ortSession
        if (existing != null && ortSessionKey == key) return existing

        runCatching { existing?.close() }
        ortSession = null
        ortSessionKey = ""
        val env = OrtEnvironment.getEnvironment()

        val caps = inspectHardwareCapabilities()
        val plan = buildExecutionPlan()
        val availProviders = availableOrtProviderNames()
        val tryOrder = when {
            forceSafeCpu -> listOf(AndroidExecutionPreference.CPU_ONLY)
            effectivePref == AndroidExecutionPreference.CPU_ONLY -> listOf(AndroidExecutionPreference.CPU_ONLY)
            effectivePref == AndroidExecutionPreference.NNAPI -> listOf(
                AndroidExecutionPreference.NNAPI,
                AndroidExecutionPreference.XNNPACK,
                AndroidExecutionPreference.CPU_ONLY
            )
            else -> buildList {
                val compat = AdaptivePerformanceEngine.evaluateColorModelCompatibility(spec, caps, plan)
                for (b in compat.fallbackBackends) {
                    when (b) {
                        AiBackendType.XNNPACK -> add(AndroidExecutionPreference.XNNPACK)
                        AiBackendType.NNAPI -> add(AndroidExecutionPreference.NNAPI)
                        AiBackendType.CPU -> add(AndroidExecutionPreference.CPU_ONLY)
                        else -> Unit
                    }
                }
                if (AndroidExecutionPreference.XNNPACK !in this && availProviders.any { it.contains("XNNPACK", true) }) {
                    add(AndroidExecutionPreference.XNNPACK)
                }
                if (AndroidExecutionPreference.CPU_ONLY !in this) add(AndroidExecutionPreference.CPU_ONLY)
            }
        }

        var lastErr: Throwable? = null
        val availRamMb = com.margacis2.kotatsu.android.core.common.AndroidHardwareDetector.liveAvailableRamMb(context)
        val useArena = forceSafeCpu.not() && (spec.expectedSizeBytes <= 200L * 1024 * 1024 || availRamMb >= 1800L)
        for (mode in tryOrder) {
            val backendType = when (mode) {
                AndroidExecutionPreference.NNAPI -> AiBackendType.NNAPI
                AndroidExecutionPreference.XNNPACK -> AiBackendType.XNNPACK
                else -> AiBackendType.CPU
            }
            if (!forceSafeCpu && BackendFailureTracker.isMarkedUnsafe(spec.id, backendType)) continue
            val (opts, label) = buildSessionOptionsFor(mode, threads, disableMemArena = !useArena)
            try {
                val initT0Ns = System.nanoTime()
                val created = env.createSession(targetFile.absolutePath, opts)
                lastColorInitNs += (System.nanoTime() - initT0Ns)
                activeProviderLabel = label
                ortSession = created
                ortSessionKey = key
                return created
            } catch (t: Throwable) {
                lastErr = t
                if (mode == AndroidExecutionPreference.NNAPI) nnapiUnsafeModels.add(spec.id)
                BackendFailureTracker.recordFailure(spec.id, backendType)
            } finally {
                runCatching { opts.close() }
            }
        }
        val classified = AiErrorClassifier.classify(lastErr, contextHint = "colorize model load ${spec.id}")
        _lastError.value = classified.userMessage
        throw (lastErr ?: IllegalStateException(classified.userMessage))
    }

    private fun runOnnxInferenceWithFallback(
        spec: SharedModelSpec,
        prepared: ColorizationPixelCore.PreparedPixelInputs,
        origPixels: IntArray,
        origW: Int,
        origH: Int,
        execPref: AndroidExecutionPreference,
        threads: Int,
        pageKey: String,
        style: SharedColorStyle,
        preset: SharedContentPreset,
        mangaId: Long? = null
    ): Pair<FloatArray, LongArray> {
        return try {
            runOnnxInferenceCore(
                spec = spec,
                prepared = prepared,
                origPixels = origPixels,
                origW = origW,
                origH = origH,
                execPref = execPref,
                threads = threads,
                forceSafeCpu = false,
                pageKey = pageKey,
                style = style,
                preset = preset,
                mangaId = mangaId
            )
        } catch (err: Throwable) {
            if (err is CancellationException) throw err
            // Evict any broken NNAPI/XNNPACK session cleanly, record circuit-breaker failure & retry on CPU
            nnapiUnsafeModels.add(spec.id)
            val failedBackend = when {
                activeProviderLabel.contains("NNAPI", true) -> AiBackendType.NNAPI
                activeProviderLabel.contains("XNNPACK", true) -> AiBackendType.XNNPACK
                else -> AiBackendType.CPU
            }
            BackendFailureTracker.recordFailure(spec.id, failedBackend)
            runCatching { ortSession?.close() }
            ortSession = null
            ortSessionKey = ""
            val classified = AiErrorClassifier.classify(err, contextHint = "${spec.id} $failedBackend")
            _lastProviderNote.value = "Switched ${spec.name} to safe CPU inference (${classified.category.title})."
            runOnnxInferenceCore(
                spec = spec,
                prepared = prepared,
                origPixels = origPixels,
                origW = origW,
                origH = origH,
                execPref = AndroidExecutionPreference.CPU_ONLY,
                threads = threads.coerceAtMost(2),
                forceSafeCpu = true,
                pageKey = pageKey,
                style = style,
                preset = preset,
                mangaId = mangaId
            )
        }
    }

    private fun runOnnxInferenceCore(
        spec: SharedModelSpec,
        prepared: ColorizationPixelCore.PreparedPixelInputs,
        origPixels: IntArray,
        origW: Int,
        origH: Int,
        execPref: AndroidExecutionPreference,
        threads: Int,
        forceSafeCpu: Boolean,
        pageKey: String,
        style: SharedColorStyle,
        preset: SharedContentPreset,
        mangaId: Long?
    ): Pair<FloatArray, LongArray> {
        if (spec.adapterType == SharedAdapterType.SANA_DIFFUSION_INT8) {
            return runSanaDiffusionAndroid(spec, prepared, pageKey, style, preset, threads)
        }

        val env = OrtEnvironment.getEnvironment()
        val session = getOrCreateSessionForFile(spec, modelFile(spec), execPref, threads, forceSafeCpu)

        val candidates = listOf(spec.inputName, "input", "sketch_and_hints", "L_bw", "gray", "L", "bw")
        val resolvedIn = candidates.firstOrNull { session.inputNames.contains(it) } ?: session.inputNames.first()
        val tensors = mutableListOf<OnnxTensor>()
        try {
            val feed = linkedMapOf<String, OnnxTensor>()
            feed[resolvedIn] = createTypedTensor(env, session, resolvedIn, prepared.mainTensor, prepared.mainShape, tensors)

            if (prepared.smallTensor != null && session.inputNames.contains("small")) {
                feed["small"] = createTypedTensor(env, session, "small", prepared.smallTensor!!, longArrayOf(1L, 1L, 256L, 256L), tensors)
            }
            if (session.inputNames.contains("tokens")) {
                val (tokData, tokShape, brkData, brkShape) = resolveColorUnetReferenceTokens(spec, env, threads, mangaId)
                feed["tokens"] = createTypedTensor(env, session, "tokens", tokData, tokShape, tensors)
                if (session.inputNames.contains("brake")) {
                    feed["brake"] = createTypedTensor(env, session, "brake", brkData, brkShape, tensors)
                }
            } else if (session.inputNames.contains("brake")) {
                feed["brake"] = createTypedTensor(env, session, "brake", floatArrayOf(1.0f), longArrayOf(1L), tensors)
            }

            if (spec.adapterType == SharedAdapterType.MANGA_LIGHT_V6_SAM &&
                session.inputNames.contains("sam_level0") &&
                session.inputNames.contains("sam_level1")
            ) {
                val samFile = File(modelDir(spec), "manga-light-v6-sam-encoder.onnx")
                if (samFile.exists() && samFile.length() > 1024L) {
                    val samRgb = ColorizationPixelCore.prepareMangaLightSamInput(origPixels, origW, origH)
                    val samSess = getOrCreateAuxSession(env, samFile, threads)
                    val rgbName = if (samSess.inputNames.contains("rgb_input")) "rgb_input" else samSess.inputNames.first()
                    createTypedTensor(env, samSess, rgbName, samRgb, longArrayOf(1L, 3L, 1024L, 1024L), tensors).let { samIn ->
                        samSess.run(mapOf(rgbName to samIn)).use { samRes ->
                            val s0 = (if (samSess.outputNames.contains("sam_level0")) samRes.get("sam_level0").get() else samRes.get(0)) as OnnxTensor
                            val s1 = (if (samSess.outputNames.contains("sam_level1")) samRes.get("sam_level1").get() else samRes.get(1)) as OnnxTensor
                            val f0 = extractFloatArray(s0)
                            val f1 = extractFloatArray(s1)
                            feed["sam_level0"] = createTypedTensor(env, session, "sam_level0", f0, s0.info.shape, tensors)
                            feed["sam_level1"] = createTypedTensor(env, session, "sam_level1", f1, s1.info.shape, tensors)
                        }
                    }
                    activeProviderLabel = "$activeProviderLabel + SAM2.1"
                }
            }

            if (session.inputNames.contains("sam_level0") && !feed.containsKey("sam_level0")) {
                val h = prepared.mainShape[2].toInt().coerceAtLeast(32)
                val w = prepared.mainShape[3].toInt().coerceAtLeast(32)
                val shape = longArrayOf(1L, 256L, (h / 16).toLong().coerceAtLeast(1L), (w / 16).toLong().coerceAtLeast(1L))
                feed["sam_level0"] = createTypedTensor(env, session, "sam_level0", FloatArray(shape.fold(1L) { a, b -> a * b }.toInt()), shape, tensors)
            }
            if (session.inputNames.contains("sam_level1") && !feed.containsKey("sam_level1")) {
                val h = prepared.mainShape[2].toInt().coerceAtLeast(32)
                val w = prepared.mainShape[3].toInt().coerceAtLeast(32)
                val shape = longArrayOf(1L, 256L, (h / 32).toLong().coerceAtLeast(1L), (w / 32).toLong().coerceAtLeast(1L))
                feed["sam_level1"] = createTypedTensor(env, session, "sam_level1", FloatArray(shape.fold(1L) { a, b -> a * b }.toInt()), shape, tensors)
            }
            if (session.inputNames.contains("wd14_embedding")) {
                feed["wd14_embedding"] = createTypedTensor(env, session, "wd14_embedding", FloatArray(1024), longArrayOf(1L, 1024L), tensors)
            }

            val infT0Ns = System.nanoTime()
            session.run(feed).use { res ->
                lastColorPureInferNs += (System.nanoTime() - infT0Ns)
                val outVal = if (session.outputNames.contains(spec.outputName)) res.get(spec.outputName).get() else res.get(0)
                val outTensor = outVal as OnnxTensor
                return extractFloatArray(outTensor) to outTensor.info.shape
            }
        } finally {
            tensors.forEach { runCatching { it.close() } }
        }
    }

    private fun resolveColorUnetReferenceTokens(
        spec: SharedModelSpec,
        env: OrtEnvironment,
        threads: Int,
        mangaId: Long?
    ): QuadTensor {
        val dir = modelDir(spec)
        val coverFile = mangaId?.let { id ->
            db.mangaList.value.firstOrNull { it.mangaId == id }?.coverPath
        }?.takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.exists() && it.length() > 128L }
        val encFile = File(dir, "ref-encoder-fp16.onnx")
        if (coverFile != null && encFile.exists() && encFile.length() > 1024L) {
            val cacheKey = "${coverFile.absolutePath}:${coverFile.lastModified()}:${coverFile.length()}:${encFile.absolutePath}"
            cachedRefTokens?.takeIf { it.first == cacheKey }?.let { return it.second }
            val coverBmp = BitmapFactory.decodeFile(coverFile.absolutePath)
            if (coverBmp != null) {
                try {
                    val pixels = IntArray(coverBmp.width * coverBmp.height)
                    coverBmp.getPixels(pixels, 0, coverBmp.width, 0, 0, coverBmp.width, coverBmp.height)
                    val isColorful = ColorizationPixelCore.extractReferenceColorsFromArgb(pixels, coverBmp.width, coverBmp.height).isNotEmpty()
                    val refTensor = if (isColorful) {
                        ColorizationPixelCore.prepareColorUNetReferenceTensorFromArgb(pixels, coverBmp.width, coverBmp.height)
                    } else null
                    if (refTensor != null) {
                        val encTrack = mutableListOf<OnnxTensor>()
                        try {
                            val encSess = getOrCreateAuxSession(env, encFile, threads)
                            val refInName = if (encSess.inputNames.contains("ref")) "ref" else encSess.inputNames.first()
                            encSess.run(
                                mapOf(refInName to createTypedTensor(env, encSess, refInName, refTensor, longArrayOf(1L, 3L, 256L, 256L), encTrack))
                            ).use { res ->
                                val tokT = (if (encSess.outputNames.contains("tokens")) res.get("tokens").get() else res.get(0)) as OnnxTensor
                                val brkT = (if (encSess.outputNames.contains("brake")) res.get("brake").get() else res.get(1)) as OnnxTensor
                                return QuadTensor(
                                    tokens = extractFloatArray(tokT),
                                    tokensShape = tokT.info.shape,
                                    brake = extractFloatArray(brkT),
                                    brakeShape = brkT.info.shape
                                ).also { cachedRefTokens = cacheKey to it }
                            }
                        } catch (_: Throwable) {
                            // Fall through to null-tokens.bin cleanly if ref encoder cannot run
                        } finally {
                            encTrack.forEach { runCatching { it.close() } }
                        }
                    }
                } finally {
                    if (!coverBmp.isRecycled) coverBmp.recycle()
                }
            }
        }
        val nullFile = File(dir, "null-tokens.bin")
        val tokArr = if (nullFile.exists() && nullFile.length() >= 16384L * 4L) {
            val bb = ByteBuffer.wrap(nullFile.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
            FloatArray(16384) { bb.float }
        } else {
            FloatArray(64 * 256)
        }
        return QuadTensor(tokArr, longArrayOf(1L, 64L, 256L), floatArrayOf(1.0f), longArrayOf(1L))
    }

    private fun runSanaDiffusionAndroid(
        spec: SharedModelSpec,
        prepared: ColorizationPixelCore.PreparedPixelInputs,
        pageKey: String,
        style: SharedColorStyle,
        preset: SharedContentPreset,
        threads: Int
    ): Pair<FloatArray, LongArray> {
        // Evict other cached sessions before loading multi-stage 600M DiT weights
        runCatching { ortSession?.close() }
        ortSession = null
        ortSessionKey = ""

        val hw = inspectDeviceHardware()
        require(hw.totalRamMb >= 5500L) {
            "${spec.name} requires at least 6 GB RAM (~2.5 GiB weights). Please select a Lightweight or Balanced model on ${hw.totalRamMb / 1024}GB devices."
        }

        val dir = modelDir(spec)
        val env = OrtEnvironment.getEnvironment()
        fun sanaOpts(): OrtSession.SessionOptions = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(threads.coerceIn(1, 4))
            setInterOpNumThreads(1)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            runCatching { setCPUArenaAllocator(false) }
            runCatching { setMemoryPatternOptimization(false) }
        }

        val bwShape = prepared.mainShape
        val bwTensor = prepared.mainTensor
        val tagIds = ColorizationPixelCore.sanaTagIdsFor(style, preset, SharedCustomPalette())
        val seed = pageKey.hashCode().toLong() and 0x7FFFFFFFL

        var zBw: FloatArray; var zBwShape: LongArray
        var feat: FloatArray; var featShape: LongArray
        sanaOpts().use { opts ->
            env.createSession(File(dir, "encode.onnx").absolutePath, opts).use { encSess ->
                val encTrack = mutableListOf<OnnxTensor>()
                try {
                    encSess.run(mapOf("bw" to createTypedTensor(env, encSess, "bw", bwTensor, bwShape, encTrack))).use { res ->
                        val t0 = (if (encSess.outputNames.contains("z_bw")) res.get("z_bw").get() else res.get(0)) as OnnxTensor
                        val t1 = (if (encSess.outputNames.contains("feat")) res.get("feat").get() else res.get(1)) as OnnxTensor
                        zBw = extractFloatArray(t0); zBwShape = t0.info.shape
                        feat = extractFloatArray(t1); featShape = t1.info.shape
                    }
                } finally {
                    encTrack.forEach { runCatching { it.close() } }
                }
            }
        }

        val zBw2 = FloatArray(zBw.size * 2).also {
            System.arraycopy(zBw, 0, it, 0, zBw.size)
            System.arraycopy(zBw, 0, it, zBw.size, zBw.size)
        }
        val zBw2Shape = zBwShape.clone().also { it[0] = it[0] * 2L }
        val feat2 = FloatArray(feat.size * 2).also {
            System.arraycopy(feat, 0, it, 0, feat.size)
            System.arraycopy(feat, 0, it, feat.size, feat.size)
        }
        val feat2Shape = featShape.clone().also { it[0] = it[0] * 2L }
        val tagIds2 = LongArray(10) { idx -> if (idx < 5) tagIds.getOrElse(idx) { 0L } else 0L }

        val hLat = (bwShape[2] / 32L).toInt().coerceAtLeast(1)
        val wLat = (bwShape[3] / 32L).toInt().coerceAtLeast(1)
        val zShape = longArrayOf(1L, 32L, hLat.toLong(), wLat.toLong())
        val rng = java.util.Random(seed)
        val z = FloatArray(32 * hLat * wLat) { rng.nextGaussian().toFloat() }
        val steps = 20
        fun shifted(s: Float): Float = 3.0f * s / (1f + 2.0f * s)
        val end = shifted(1f / 1000f)
        val sigmas = FloatArray(steps + 1) { idx ->
            if (idx == steps) 0f else shifted(1f - (idx.toFloat() / (steps - 1).toFloat()) * (1f - end))
        }

        val headFile = File(dir, "head.onnx").absolutePath
        val blocksFile = File(dir, "blocks.onnx").absolutePath
        val outFile = File(dir, "out.onnx").absolutePath

        sanaOpts().use { opts ->
            env.createSession(headFile, opts).use { headSess ->
                env.createSession(blocksFile, opts).use { blocksSess ->
                    env.createSession(outFile, opts).use { outSess ->
                        var lastR0: FloatArray? = null
                        var tail: FloatArray? = null
                        var inARow = 0
                        for (i in 0 until steps) {
                            val stepT = floatArrayOf(sigmas[i] * 1000f, sigmas[i] * 1000f)
                            val z2 = FloatArray(z.size * 2).also {
                                System.arraycopy(z, 0, it, 0, z.size)
                                System.arraycopy(z, 0, it, z.size, z.size)
                            }
                            val z2Shape = zShape.clone().also { it[0] = 2L }

                            var h0: FloatArray; var h0Shape: LongArray
                            var r0: FloatArray
                            var encOut: FloatArray; var encShape: LongArray
                            var temb: FloatArray; var tembShape: LongArray
                            var embT: FloatArray; var embTShape: LongArray
                            val headTrack = mutableListOf<OnnxTensor>()
                            try {
                                val tagT = OnnxTensor.createTensor(env, LongBuffer.wrap(tagIds2), longArrayOf(2L, 5L)).also { headTrack.add(it) }
                                headSess.run(
                                    mapOf(
                                        "z_t" to createTypedTensor(env, headSess, "z_t", z2, z2Shape, headTrack),
                                        "z_bw" to createTypedTensor(env, headSess, "z_bw", zBw2, zBw2Shape, headTrack),
                                        "feat" to createTypedTensor(env, headSess, "feat", feat2, feat2Shape, headTrack),
                                        "t" to createTypedTensor(env, headSess, "t", stepT, longArrayOf(2L), headTrack),
                                        "tag_ids" to tagT
                                    )
                                ).use { res ->
                                    val th0 = res.get("h0").orElse(res.get(0)) as OnnxTensor
                                    val tr0 = res.get("r0").orElse(res.get(1)) as OnnxTensor
                                    val tenc = res.get("enc").orElse(res.get(2)) as OnnxTensor
                                    val ttemb = res.get("temb").orElse(res.get(3)) as OnnxTensor
                                    val tembT = res.get("emb_t").orElse(res.get(4)) as OnnxTensor
                                    h0 = extractFloatArray(th0); h0Shape = th0.info.shape
                                    r0 = extractFloatArray(tr0)
                                    encOut = extractFloatArray(tenc); encShape = tenc.info.shape
                                    temb = extractFloatArray(ttemb); tembShape = ttemb.info.shape
                                    embT = extractFloatArray(tembT); embTShape = tembT.info.shape
                                }
                            } finally {
                                headTrack.forEach { runCatching { it.close() } }
                            }

                            val prevR0 = lastR0
                            val prevTail = tail
                            val canSkip = prevTail != null && prevR0 != null && inARow < 2 && run {
                                var num = 0.0; var den = 0.0
                                for (k in 0 until minOf(r0.size, prevR0.size)) {
                                    num += kotlin.math.abs(r0[k] - prevR0[k])
                                    den += kotlin.math.abs(prevR0[k])
                                }
                                (num / den.coerceAtLeast(1e-8)) < 0.15
                            }
                            val hn: FloatArray
                            val hnShape: LongArray
                            if (canSkip && prevTail != null) {
                                hn = FloatArray(h0.size) { k -> h0[k] + prevTail[k] }
                                hnShape = h0Shape
                                inARow++
                            } else {
                                val blkTrack = mutableListOf<OnnxTensor>()
                                try {
                                    blocksSess.run(
                                        mapOf(
                                            "h0" to createTypedTensor(env, blocksSess, "h0", h0, h0Shape, blkTrack),
                                            "feat" to createTypedTensor(env, blocksSess, "feat", feat2, feat2Shape, blkTrack),
                                            "enc" to createTypedTensor(env, blocksSess, "enc", encOut, encShape, blkTrack),
                                            "temb" to createTypedTensor(env, blocksSess, "temb", temb, tembShape, blkTrack)
                                        )
                                    ).use { res ->
                                        val thn = res.get("hn").orElse(res.get(0)) as OnnxTensor
                                        hn = extractFloatArray(thn); hnShape = thn.info.shape
                                    }
                                } finally {
                                    blkTrack.forEach { runCatching { it.close() } }
                                }
                                lastR0 = r0
                                tail = FloatArray(hn.size) { k -> hn[k] - h0[k] }
                                inARow = 0
                            }

                            var v: FloatArray
                            val outTrack = mutableListOf<OnnxTensor>()
                            try {
                                outSess.run(
                                    mapOf(
                                        "hn" to createTypedTensor(env, outSess, "hn", hn, hnShape, outTrack),
                                        "emb_t" to createTypedTensor(env, outSess, "emb_t", embT, embTShape, outTrack),
                                        "feat" to createTypedTensor(env, outSess, "feat", feat2, feat2Shape, outTrack)
                                    )
                                ).use { res ->
                                    v = extractFloatArray(res.get("v").orElse(res.get(0)) as OnnxTensor)
                                }
                            } finally {
                                outTrack.forEach { runCatching { it.close() } }
                            }

                            val dt = sigmas[i + 1] - sigmas[i]
                            val half = z.size
                            for (k in 0 until half) {
                                val vc = v[k]
                                val vu = v[half + k]
                                z[k] += dt * (vu + 2.0f * (vc - vu))
                            }
                        }
                    }
                }
            }
        }

        activeProviderLabel = "CPU (Sana TeaCache INT8)"
        sanaOpts().use { opts ->
            env.createSession(File(dir, "decode.onnx").absolutePath, opts).use { decSess ->
                val decTrack = mutableListOf<OnnxTensor>()
                try {
                    decSess.run(
                        mapOf(
                            "z" to createTypedTensor(env, decSess, "z", z, zShape, decTrack),
                            "bw" to createTypedTensor(env, decSess, "bw", bwTensor, bwShape, decTrack),
                            "ink" to createTypedTensor(env, decSess, "ink", floatArrayOf(1.0f), longArrayOf(1L), decTrack)
                        )
                    ).use { res ->
                        val rgbT = res.get("rgb").orElse(res.get(0)) as OnnxTensor
                        return extractFloatArray(rgbT) to rgbT.info.shape
                    }
                } finally {
                    decTrack.forEach { runCatching { it.close() } }
                }
            }
        }
    }

    private data class QuadTensor(
        val tokens: FloatArray,
        val tokensShape: LongArray,
        val brake: FloatArray,
        val brakeShape: LongArray
    )

    private fun extractFloatArray(tensor: OnnxTensor): FloatArray =
        if (tensor.info.type == OnnxJavaType.FLOAT16) {
            val sb = tensor.shortBuffer
            FloatArray(sb.remaining()) { ColorizationPixelCore.float16ToFloat(sb.get()) }
        } else {
            val fb = tensor.floatBuffer
            FloatArray(fb.remaining()).also { fb.get(it) }
        }

    private fun createTypedTensor(
        env: OrtEnvironment,
        session: OrtSession,
        name: String,
        data: FloatArray,
        shape: LongArray,
        registry: MutableList<OnnxTensor>
    ): OnnxTensor {
        val info = session.inputInfo[name]?.info as? TensorInfo
        val t = if (info?.type == OnnxJavaType.FLOAT16) {
            val sb = ByteBuffer.allocateDirect(data.size * 2).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            for (v in data) sb.put(ColorizationPixelCore.floatToFloat16(v))
            sb.rewind()
            OnnxTensor.createTensor(env, sb, shape, OnnxJavaType.FLOAT16)
        } else {
            OnnxTensor.createTensor(env, FloatBuffer.wrap(data), shape)
        }
        registry.add(t)
        return t
    }

    private fun decodeBoundedBitmap(bytes: ByteArray, maxSide: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth / sample, bounds.outHeight / sample) > maxSide * 2) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    }

    private fun computeSha256(file: File): String {
        val d = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buf = ByteArray(32 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                d.update(buf, 0, n)
            }
        }
        return d.digest().joinToString("") { "%02x".format(it) }
    }

    private fun sha256Short(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }.take(24)

    @Volatile
    private var lastColorInitNs: Long = 0L

    @Volatile
    private var lastColorPureInferNs: Long = 0L

    val lastColorizationProfile = MutableStateFlow<com.margacis2.kotatsu.companion.core.AiPipelineStageProfile?>(null)

    companion object {
        @Volatile
        private var instance: AndroidColorizationManager? = null

        fun getInstance(context: Context): AndroidColorizationManager {
            val appCtx = context.applicationContext
            return instance ?: synchronized(this) {
                instance ?: AndroidColorizationManager(appCtx, KotatsuAndroidDatabase.getInstance(appCtx)).also {
                    instance = it
                }
            }
        }
    }
}
