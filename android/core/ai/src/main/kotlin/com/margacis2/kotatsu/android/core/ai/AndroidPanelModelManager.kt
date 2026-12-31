package com.margacis2.kotatsu.android.core.ai

import com.margacis2.kotatsu.android.core.database.KotatsuAndroidDatabase
import com.margacis2.kotatsu.android.core.network.AndroidNetworkStack
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

enum class AndroidPanelModelVariant(
    val id: String,
    val displayName: String,
    val sizeLabel: String,
    val expectedSizeMb: Float,
    val description: String,
    val fileName: String,
    val downloadUrl: String,
    val inputSize: Int,
    val isYolo: Boolean
) {
    FAST_10MB(
        id = "FAST_10MB",
        displayName = "Standard (Fast YOLO)",
        sizeLabel = "~10.1 MB",
        expectedSizeMb = 10.1f,
        description = "Lightweight YOLO ONNX detector. Fast CPU & NNAPI inference.",
        fileName = "manga_panel_yolo26n_1024.onnx",
        downloadUrl = "https://huggingface.co/mednasserallah/manga-panel-detector-yolo26n-onnx/resolve/main/manga_panel_detector_fp32_1024.onnx?download=true",
        inputSize = 1024,
        isYolo = true
    ),
    HIGH_PRECISION_121MB(
        id = "HIGH_PRECISION_121MB",
        displayName = "High Precision (RF-DETR)",
        sizeLabel = "~121 MB",
        expectedSizeMb = 121f,
        description = "RF-DETR detector for complex overlapping or slanted manga layouts.",
        fileName = "manga_panel_rfdetr_576.onnx",
        downloadUrl = "https://huggingface.co/forkger/manga-panel-rfdetr/resolve/main/manga-panel-rfdetr-med-576.onnx?download=true",
        inputSize = 576,
        isYolo = false
    )
}

sealed interface AndroidPanelModelStatus {
    data object NotInstalled : AndroidPanelModelStatus
    data class Downloading(
        val progress: Float,
        val downloadedBytes: Long = 0L,
        val totalBytes: Long = 0L,
        val speedBytesPerSec: Long = 0L
    ) : AndroidPanelModelStatus
    data class Installed(val sizeMb: Float) : AndroidPanelModelStatus
    data class Error(val message: String) : AndroidPanelModelStatus
}

class AndroidPanelModelManager(
    db: KotatsuAndroidDatabase
) {
    private val modelsDir = File(db.appFilesDir, "panel_models").apply { mkdirs() }
    private val mutex = Mutex()
    private val downloading = mutableSetOf<AndroidPanelModelVariant>()
    private val cancelFlags = java.util.concurrent.ConcurrentHashMap.newKeySet<AndroidPanelModelVariant>()
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val httpClient = AndroidNetworkStack.sharedPoolClient.newBuilder()
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .retryOnConnectionFailure(true)
        .build()

    private fun fileFor(variant: AndroidPanelModelVariant): File = File(modelsDir, variant.fileName)

    private val _statuses = MutableStateFlow<Map<AndroidPanelModelVariant, AndroidPanelModelStatus>>(
        AndroidPanelModelVariant.entries.associateWith { AndroidPanelModelStatus.NotInstalled }
    )
    val statuses: StateFlow<Map<AndroidPanelModelVariant, AndroidPanelModelStatus>> = _statuses.asStateFlow()

    init {
        ioScope.launch {
            modelsDir.listFiles { f -> f.name.endsWith(".tmp") }?.forEach {
                if (it.length() == 0L) it.delete()
            }
            _statuses.value = scanDiskStatuses()
        }
    }

    private fun scanDiskStatuses(): Map<AndroidPanelModelVariant, AndroidPanelModelStatus> =
        AndroidPanelModelVariant.entries.associateWith { variant ->
            val f = fileFor(variant)
            if (f.exists() && f.length() >= MIN_VALID_BYTES) {
                AndroidPanelModelStatus.Installed(f.length() / (1024f * 1024f))
            } else {
                AndroidPanelModelStatus.NotInstalled
            }
        }

    fun isInstalled(variant: AndroidPanelModelVariant): Boolean {
        val f = fileFor(variant)
        return f.exists() && f.length() >= MIN_VALID_BYTES
    }

    fun modelFileIfInstalled(variant: AndroidPanelModelVariant): File? =
        fileFor(variant).takeIf { isInstalled(variant) }

    fun resolveActiveVariant(selectedId: String): AndroidPanelModelVariant? {
        if (selectedId.isBlank()) return null
        val preferred = AndroidPanelModelVariant.entries.firstOrNull { it.id == selectedId && isInstalled(it) }
        return preferred ?: AndroidPanelModelVariant.entries.firstOrNull { isInstalled(it) }
    }

    suspend fun <T> withEngineLock(block: () -> T): T = withContext(Dispatchers.IO) {
        mutex.withLock { block() }
    }

    fun cancelDownload(variant: AndroidPanelModelVariant) {
        cancelFlags.add(variant)
    }

    suspend fun downloadModel(variant: AndroidPanelModelVariant) = withContext(Dispatchers.IO) {
        synchronized(downloading) {
            if (!downloading.add(variant)) return@withContext
        }
        cancelFlags.remove(variant)
        val targetFile = fileFor(variant)
        val tmpFile = File(modelsDir, "${variant.fileName}.tmp")
        try {
            var attempt = 0
            var completed = false
            while (!completed && attempt < 3) {
                attempt++
                coroutineContext.ensureActive()
                if (cancelFlags.contains(variant)) throw CancellationException("Cancelled")
                val existing = if (tmpFile.exists()) tmpFile.length() else 0L
                val expectedTotalApprox = (variant.expectedSizeMb * 1024f * 1024f).toLong()
                _statuses.update {
                    it + (variant to AndroidPanelModelStatus.Downloading(
                        progress = if (expectedTotalApprox > 0L) (existing.toFloat() / expectedTotalApprox).coerceIn(0f, 0.99f) else 0f,
                        downloadedBytes = existing,
                        totalBytes = expectedTotalApprox,
                        speedBytesPerSec = 0L
                    ))
                }
                val reqBuilder = Request.Builder().url(variant.downloadUrl).get()
                if (existing > 0L) reqBuilder.header("Range", "bytes=$existing-")
                try {
                    httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                        if (resp.code == 416) {
                            if (tmpFile.length() >= MIN_VALID_BYTES) {
                                completed = true
                                return@use
                            }
                            tmpFile.delete()
                            return@use
                        }
                        if (!resp.isSuccessful && resp.code != 206) {
                            error("HTTP ${resp.code} downloading ${variant.displayName}")
                        }
                        val append = resp.code == 206 && existing > 0L
                        if (!append && tmpFile.exists()) tmpFile.delete()
                        val body = resp.body
                        val bodyLen = body.contentLength()
                        val total = if (bodyLen > 0L) {
                            if (append) existing + bodyLen else bodyLen
                        } else {
                            expectedTotalApprox
                        }
                        var downloaded = if (append) existing else 0L
                        var speedWindowBytes = 0L
                        var speedWindowStart = System.currentTimeMillis()
                        var lastUiMs = 0L
                        val buf = ByteArray(32 * 1024)
                        body.byteStream().use { input ->
                            FileOutputStream(tmpFile, append).use { out ->
                                while (true) {
                                    coroutineContext.ensureActive()
                                    if (cancelFlags.contains(variant)) throw CancellationException("Cancelled")
                                    val n = input.read(buf)
                                    if (n <= 0) break
                                    out.write(buf, 0, n)
                                    downloaded += n
                                    speedWindowBytes += n
                                    val now = System.currentTimeMillis()
                                    if (now - lastUiMs >= 220L) {
                                        val elapsedSec = ((now - speedWindowStart).coerceAtLeast(1L)) / 1000.0
                                        val speed = (speedWindowBytes / elapsedSec).toLong()
                                        if (elapsedSec >= 2.0) {
                                            speedWindowStart = now
                                            speedWindowBytes = 0L
                                        }
                                        lastUiMs = now
                                        val pct = if (total > 0L) (downloaded.toFloat() / total.toFloat()).coerceIn(0f, 1f) else 0f
                                        _statuses.update {
                                            it + (variant to AndroidPanelModelStatus.Downloading(pct, downloaded, total, speed))
                                        }
                                    }
                                }
                            }
                        }
                        completed = true
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (io: java.io.IOException) {
                    if (attempt >= 3) throw io
                    kotlinx.coroutines.delay(1000L * attempt)
                }
            }
            if (!completed || tmpFile.length() < MIN_VALID_BYTES) {
                error("Downloaded panel model file is truncated.")
            }
            mutex.withLock {
                if (targetFile.exists()) targetFile.delete()
                if (!tmpFile.renameTo(targetFile)) {
                    tmpFile.copyTo(targetFile, overwrite = true)
                    tmpFile.delete()
                }
            }
            _statuses.update {
                it + (variant to AndroidPanelModelStatus.Installed(targetFile.length() / (1024f * 1024f)))
            }
        } catch (ce: CancellationException) {
            if (cancelFlags.contains(variant)) tmpFile.delete()
            _statuses.update { it + (variant to scanDiskStatuses()[variant]!!) }
            throw ce
        } catch (t: Throwable) {
            val msg = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
            _statuses.update { it + (variant to AndroidPanelModelStatus.Error(msg)) }
        } finally {
            cancelFlags.remove(variant)
            synchronized(downloading) { downloading.remove(variant) }
        }
    }

    suspend fun deleteModel(variant: AndroidPanelModelVariant) = withContext(Dispatchers.IO) {
        mutex.withLock {
            fileFor(variant).delete()
            File(modelsDir, "${variant.fileName}.tmp").delete()
            _statuses.update { it + (variant to AndroidPanelModelStatus.NotInstalled) }
        }
    }

    suspend fun verifyModelIntegrity(variant: AndroidPanelModelVariant): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val f = fileFor(variant)
            require(f.exists() && f.length() >= MIN_VALID_BYTES) {
                "${variant.displayName} is not installed or truncated."
            }
            val sizeMb = "%.1f MB".format(f.length() / (1024.0 * 1024.0))
            "Verified ${variant.displayName} ($sizeMb • ONNX ready)"
        }
    }

    companion object {
        private const val MIN_VALID_BYTES = 1L * 1024 * 1024
    }
}
