package com.margacis2.kotatsu.android.core.ai

import android.content.Context
import android.os.StatFs
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.margacis2.kotatsu.android.core.common.FormatUtils
import com.margacis2.kotatsu.android.core.database.KotatsuAndroidDatabase
import com.margacis2.kotatsu.android.core.network.AndroidNetworkStack
import com.margacis2.kotatsu.companion.core.translation.SharedTranslationCatalog
import com.margacis2.kotatsu.companion.core.translation.SharedTranslationComponentFile
import com.margacis2.kotatsu.companion.core.translation.SharedTranslationModelSpec
import com.margacis2.kotatsu.companion.core.translation.SharedTranslationPurpose
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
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
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Manages on-demand downloading, pause/resume (HTTP Range), cancellation, SHA-256 verification,
 * disk validation, and deletion for Manga Translation ONNX models (Detection, OCR, NMT, Inpainting).
 */
class TranslationModelManager(
    private val context: Context,
    private val db: KotatsuAndroidDatabase
) {
    private val modelsDir = File(db.appFilesDir, "translation/models").apply { mkdirs() }
    private val httpClient = AndroidNetworkStack.sharedPoolClient.newBuilder()
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .retryOnConnectionFailure(true)
        .build()

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val downloadMutexes = ConcurrentHashMap<String, Mutex>()
    private val pauseRequested = ConcurrentHashMap.newKeySet<String>()
    private val cancelRequested = ConcurrentHashMap.newKeySet<String>()
    private val unloadHooks = mutableListOf<(String) -> Unit>()

    val availableModels: List<SharedTranslationModelSpec> = SharedTranslationCatalog.models

    private val _modelStates = MutableStateFlow<Map<String, AndroidModelDownloadState>>(
        availableModels.associate { it.id to AndroidModelDownloadState.NotInstalled }
    )
    val modelStates: StateFlow<Map<String, AndroidModelDownloadState>> = _modelStates.asStateFlow()

    init {
        ioScope.launch {
            _modelStates.value = availableModels.associate { spec -> spec.id to initialDiskState(spec) }
        }
    }

    fun registerUnloadHook(hook: (modelId: String) -> Unit) {
        synchronized(unloadHooks) { unloadHooks.add(hook) }
    }

    private fun initialDiskState(spec: SharedTranslationModelSpec): AndroidModelDownloadState {
        if (isSpecReadyOnDisk(spec)) return AndroidModelDownloadState.Installed(spec.expectedSizeBytes)
        val hasPart = spec.components.any { componentPartFile(spec, it).let { f -> f.exists() && f.length() > 0L } }
        return if (hasPart) {
            AndroidModelDownloadState.Paused(computeDownloadedBytes(spec), spec.expectedSizeBytes)
        } else {
            AndroidModelDownloadState.NotInstalled
        }
    }

    private fun updateState(modelId: String, state: AndroidModelDownloadState) {
        _modelStates.value = _modelStates.value.toMutableMap().apply { put(modelId, state) }
    }

    fun modelDir(spec: SharedTranslationModelSpec): File =
        File(modelsDir, spec.modelSubdir).apply { mkdirs() }

    fun componentFile(spec: SharedTranslationModelSpec, role: String): File? {
        val comp = spec.components.firstOrNull { it.role == role } ?: return null
        return componentFile(spec, comp)
    }

    private fun componentFile(spec: SharedTranslationModelSpec, comp: SharedTranslationComponentFile): File =
        File(modelDir(spec), comp.fileName)

    private fun componentPartFile(spec: SharedTranslationModelSpec, comp: SharedTranslationComponentFile): File =
        File(modelDir(spec), "${comp.fileName}.part")

    fun isModelReady(modelId: String): Boolean {
        val spec = SharedTranslationCatalog.getSpec(modelId) ?: return false
        return isSpecReadyOnDisk(spec)
    }

    fun isSpecReadyOnDisk(spec: SharedTranslationModelSpec): Boolean =
        spec.components.all { comp ->
            val f = componentFile(spec, comp)
            val minLen = minOf(512L, (comp.expectedSizeBytes * 0.5).toLong().coerceAtLeast(64L))
            f.exists() && f.length() >= minLen
        }

    fun validateInstalledModelFiles(modelId: String): Result<SharedTranslationModelSpec> = runCatching {
        val spec = SharedTranslationCatalog.getSpec(modelId)
            ?: error("Unknown translation model '$modelId'")
        for (comp in spec.components) {
            val f = componentFile(spec, comp)
            require(f.exists() && f.length() > 0L) {
                "Missing model component ${comp.fileName} for ${spec.name}."
            }
            if (comp.expectedSizeBytes > 0L && f.length() < (comp.expectedSizeBytes * 0.90).toLong()) {
                error("Truncated model file ${comp.fileName} (${f.length()} bytes). Re-download required.")
            }
        }
        spec
    }

    fun computeDownloadedBytes(spec: SharedTranslationModelSpec): Long =
        spec.components.sumOf { comp ->
            val f = componentFile(spec, comp)
            if (f.exists() && f.length() > 0L) f.length()
            else componentPartFile(spec, comp).let { p -> if (p.exists()) p.length() else 0L }
        }

    fun installedSizeBytes(): Long =
        modelsDir.walkTopDown().filter { it.isFile && !it.name.endsWith(".part") }.sumOf { it.length() }

    fun freeStorageBytes(): Long = StatFs(modelsDir.absolutePath).availableBytes

    fun modelsForPurpose(purpose: SharedTranslationPurpose): List<SharedTranslationModelSpec> =
        SharedTranslationCatalog.byPurpose(purpose)

    fun startOrResumeDownload(modelId: String) {
        val spec = SharedTranslationCatalog.getSpec(modelId) ?: return
        pauseRequested.remove(modelId)
        cancelRequested.remove(modelId)

        val remaining = (spec.expectedSizeBytes - computeDownloadedBytes(spec)).coerceAtLeast(0L)
        val free = freeStorageBytes()
        if (free < remaining + 32L * 1024 * 1024L) {
            updateState(
                modelId,
                AndroidModelDownloadState.Error(
                    "Need ${FormatUtils.formatSizeBytes(remaining)} free (${FormatUtils.formatSizeBytes(free)} available)."
                )
            )
            return
        }

        val req = OneTimeWorkRequestBuilder<TranslationModelDownloadWorker>()
            .setInputData(workDataOf(TranslationModelDownloadWorker.KEY_MODEL_ID to modelId))
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            "kotatsu_tr_dl_$modelId",
            ExistingWorkPolicy.KEEP,
            req
        )
        updateState(
            modelId,
            AndroidModelDownloadState.Downloading(
                downloadedBytes = computeDownloadedBytes(spec),
                totalBytes = spec.expectedSizeBytes
            )
        )
    }

    suspend fun performDownloadSync(
        modelId: String,
        onProgress: ((downloaded: Long, total: Long) -> Unit)? = null
    ): Boolean = withContext(Dispatchers.IO) {
        val spec = SharedTranslationCatalog.getSpec(modelId) ?: return@withContext false
        val mutex = downloadMutexes.getOrPut(modelId) { Mutex() }
        mutex.withLock {
            try {
                for (comp in spec.components) {
                    currentCoroutineContext().ensureActive()
                    val dest = componentFile(spec, comp)
                    val part = componentPartFile(spec, comp)
                    if (dest.exists() && dest.length() >= (comp.expectedSizeBytes * 0.95).toLong()) {
                        continue
                    }

                    var attempt = 0
                    var done = false
                    while (!done && attempt < 3) {
                        attempt++
                        currentCoroutineContext().ensureActive()
                        if (pauseRequested.contains(modelId)) {
                            updateState(
                                modelId,
                                AndroidModelDownloadState.Paused(computeDownloadedBytes(spec), spec.expectedSizeBytes)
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
                                    if (part.exists() && (comp.sha256.isBlank() ||
                                            computeSha256(part).equals(comp.sha256, ignoreCase = true))
                                    ) {
                                        done = true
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
                                var lastUi = 0L
                                body.byteStream().use { input ->
                                    FileOutputStream(part, append).use { fos ->
                                        val buf = ByteArray(32 * 1024)
                                        while (true) {
                                            currentCoroutineContext().ensureActive()
                                            if (pauseRequested.contains(modelId)) {
                                                updateState(
                                                    modelId,
                                                    AndroidModelDownloadState.Paused(computeDownloadedBytes(spec), spec.expectedSizeBytes)
                                                )
                                                return@withLock false
                                            }
                                            if (cancelRequested.contains(modelId)) throw CancellationException("Cancelled")
                                            val n = input.read(buf)
                                            if (n <= 0) break
                                            fos.write(buf, 0, n)
                                            speedWindowBytes += n
                                            val now = System.currentTimeMillis()
                                            if (now - lastUi >= 320L) {
                                                val elapsed = ((now - speedWindowStart).coerceAtLeast(1L)) / 1000.0
                                                val speed = (speedWindowBytes / elapsed).toLong()
                                                if (elapsed >= 2.5) {
                                                    speedWindowStart = now
                                                    speedWindowBytes = 0L
                                                }
                                                lastUi = now
                                                val totalNow = computeDownloadedBytes(spec)
                                                val eta = if (speed > 1024L && spec.expectedSizeBytes > totalNow) {
                                                    (spec.expectedSizeBytes - totalNow) / speed
                                                } else -1L
                                                updateState(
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
                                done = true
                            }
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (io: IOException) {
                            if (attempt >= 3) throw io
                            delay(1000L * attempt)
                        }
                    }

                    if (!done || !part.exists() || part.length() == 0L) {
                        error("Incomplete download for ${comp.fileName}. Please retry.")
                    }
                    if (comp.sha256.isNotBlank()) {
                        val sha = computeSha256(part)
                        if (!sha.equals(comp.sha256, ignoreCase = true)) {
                            part.delete()
                            error("SHA-256 checksum mismatch for ${comp.fileName}. Corrupted file removed.")
                        }
                    }
                    if (dest.exists()) dest.delete()
                    if (!part.renameTo(dest)) {
                        part.copyTo(dest, overwrite = true)
                        part.delete()
                    }
                }
                updateState(modelId, AndroidModelDownloadState.Installed(spec.expectedSizeBytes))
                true
            } catch (ce: CancellationException) {
                if (pauseRequested.contains(modelId)) {
                    updateState(modelId, AndroidModelDownloadState.Paused(computeDownloadedBytes(spec), spec.expectedSizeBytes))
                } else if (cancelRequested.contains(modelId)) {
                    spec.components.forEach { componentPartFile(spec, it).delete() }
                    updateState(modelId, AndroidModelDownloadState.NotInstalled)
                }
                throw ce
            } catch (t: Throwable) {
                updateState(modelId, AndroidModelDownloadState.Error(t.message ?: "Download failed"))
                false
            }
        }
    }

    fun pauseDownload(modelId: String) {
        pauseRequested.add(modelId)
        WorkManager.getInstance(context).cancelUniqueWork("kotatsu_tr_dl_$modelId")
        val spec = SharedTranslationCatalog.getSpec(modelId) ?: return
        updateState(modelId, AndroidModelDownloadState.Paused(computeDownloadedBytes(spec), spec.expectedSizeBytes))
    }

    fun cancelDownload(modelId: String) {
        cancelRequested.add(modelId)
        pauseRequested.remove(modelId)
        WorkManager.getInstance(context).cancelUniqueWork("kotatsu_tr_dl_$modelId")
        val spec = SharedTranslationCatalog.getSpec(modelId) ?: return
        spec.components.forEach { componentPartFile(spec, it).delete() }
        updateState(
            modelId,
            if (isSpecReadyOnDisk(spec)) AndroidModelDownloadState.Installed(spec.expectedSizeBytes)
            else AndroidModelDownloadState.NotInstalled
        )
    }

    suspend fun verifyModelIntegrity(modelId: String): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val spec = SharedTranslationCatalog.getSpec(modelId) ?: error("Unknown model")
            require(isSpecReadyOnDisk(spec)) { "${spec.name} is not installed." }
            var totalDisk = 0L
            for (comp in spec.components) {
                val f = componentFile(spec, comp)
                require(f.exists() && f.length() > 0L) { "Missing component: ${comp.fileName}" }
                totalDisk += f.length()
                if (comp.sha256.isNotBlank()) {
                    val actual = computeSha256(f)
                    require(actual.equals(comp.sha256, ignoreCase = true)) {
                        "SHA-256 verification failed for ${comp.fileName}. Delete and re-download."
                    }
                }
            }
            val shaBadge = if (spec.components.any { it.sha256.isNotBlank() }) "SHA-256 OK" else "Files Verified (${spec.components.size})"
            "Verified ${spec.name} (${FormatUtils.formatSizeBytes(totalDisk)}) — $shaBadge"
        }
    }

    fun deleteModel(modelId: String) {
        cancelRequested.add(modelId)
        pauseRequested.remove(modelId)
        WorkManager.getInstance(context).cancelUniqueWork("kotatsu_tr_dl_$modelId")
        synchronized(unloadHooks) { unloadHooks.forEach { runCatching { it(modelId) } } }
        val spec = SharedTranslationCatalog.getSpec(modelId) ?: return
        spec.components.forEach { comp ->
            componentFile(spec, comp).delete()
            componentPartFile(spec, comp).delete()
        }
        val dir = modelDir(spec)
        if (dir.listFiles().isNullOrEmpty()) dir.delete()
        updateState(modelId, AndroidModelDownloadState.NotInstalled)
    }

    private fun computeSha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buf = ByteArray(32 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    companion object {
        @Volatile
        private var instance: TranslationModelManager? = null

        fun getInstance(context: Context): TranslationModelManager {
            val appCtx = context.applicationContext
            return instance ?: synchronized(this) {
                instance ?: TranslationModelManager(appCtx, KotatsuAndroidDatabase.getInstance(appCtx)).also {
                    instance = it
                }
            }
        }
    }
}
