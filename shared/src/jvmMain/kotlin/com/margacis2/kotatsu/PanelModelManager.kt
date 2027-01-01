package com.margacis2.kotatsu

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Tiny stderr logger shared by the panel-detection files. */
internal fun panelLog(message: String) {
    System.err.println("[PanelDetector] $message")
}

enum class PanelModelVariant(
    val id: String,
    val displayName: String,
    val sizeLabel: String,
    val description: String,
    val fileName: String,
    val downloadUrl: String,
    val inputSize: Int
) {
    FAST_10MB(
        id = "FAST_10MB",
        displayName = "Standard (Fast)",
        sizeLabel = "~10.1 MB",
        description = "Lightweight YOLO model. Fast on CPU and quick to download.",
        fileName = "manga_panel_yolo26n_1024.onnx",
        downloadUrl = "https://huggingface.co/mednasserallah/manga-panel-detector-yolo26n-onnx/resolve/main/manga_panel_detector_fp32_1024.onnx?download=true",
        inputSize = 1024
    ),
    HIGH_PRECISION_121MB(
        id = "HIGH_PRECISION_121MB",
        displayName = "High Precision",
        sizeLabel = "~121 MB",
        description = "RF-DETR model. Better accuracy on overlapping or complex panels.",
        fileName = "manga_panel_rfdetr_576.onnx",
        downloadUrl = "https://huggingface.co/forkger/manga-panel-rfdetr/resolve/main/manga-panel-rfdetr-med-576.onnx?download=true",
        inputSize = 576
    )
}

enum class PanelModelArchitecture(val label: String) {
    YOLO("YOLO (YOLOv8 / v11 / v26)"),
    DETR("RF-DETR / DETR")
}

data class PanelModelSpec(
    val id: String,
    val displayName: String,
    val fileName: String,
    val architecture: PanelModelArchitecture,
    val fallbackInputSize: Int,
    val isCustom: Boolean
)

fun PanelModelVariant.toSpec(): PanelModelSpec = PanelModelSpec(
    id = id,
    displayName = displayName,
    fileName = fileName,
    architecture = if (this == PanelModelVariant.FAST_10MB) PanelModelArchitecture.YOLO else PanelModelArchitecture.DETR,
    fallbackInputSize = inputSize,
    isCustom = false
)

fun CustomPanelModel.toSpec(): PanelModelSpec = PanelModelSpec(
    id = id,
    displayName = displayName,
    fileName = "custom/$fileName",
    architecture = runCatching { PanelModelArchitecture.valueOf(architecture) }.getOrDefault(PanelModelArchitecture.YOLO),
    fallbackInputSize = fallbackInputSize,
    isCustom = true
)

sealed interface ModelDownloadStatus {
    data object NotInstalled : ModelDownloadStatus
    data class Downloading(val progress: Float) : ModelDownloadStatus
    data class Installed(val actualSizeMb: Float) : ModelDownloadStatus
    data class Error(val message: String) : ModelDownloadStatus
}

class PanelModelManager(appDataDir: File) {

    private companion object {
        /** Anything smaller than this is an error page / truncated file, not a model. */
        const val MIN_VALID_BYTES = 1L * 1024 * 1024
    }

    private val modelsDir = File(appDataDir, "models").apply { mkdirs() }
    private val customModelsDir = File(modelsDir, "custom").apply { mkdirs() }
    private val mutex = Mutex()
    private val downloading = mutableSetOf<PanelModelVariant>()

    private fun fileFor(spec: PanelModelSpec) = File(modelsDir, spec.fileName)
    private fun fileFor(variant: PanelModelVariant) = File(modelsDir, variant.fileName)

    init {
        // Remove leftovers from interrupted downloads.
        modelsDir.listFiles { f -> f.name.endsWith(".tmp") }?.forEach { it.delete() }
    }

    private val _statuses = MutableStateFlow(scanDiskStatuses())
    val statuses = _statuses.asStateFlow()

    private fun scanDiskStatuses(): Map<PanelModelVariant, ModelDownloadStatus> =
        PanelModelVariant.entries.associateWith { variant -> diskStatus(variant) }

    private fun diskStatus(variant: PanelModelVariant): ModelDownloadStatus =
        if (isInstalled(variant)) {
            ModelDownloadStatus.Installed(fileFor(variant).length() / (1024f * 1024f))
        } else {
            ModelDownloadStatus.NotInstalled
        }

    fun isInstalled(spec: PanelModelSpec): Boolean {
        val file = fileFor(spec)
        return file.exists() && file.length() >= MIN_VALID_BYTES
    }

    fun isInstalled(variant: PanelModelVariant): Boolean = isInstalled(variant.toSpec())

    fun modelFileIfInstalled(spec: PanelModelSpec): File? =
        fileFor(spec).takeIf { isInstalled(spec) }

    fun resolveActiveSpec(selectedId: String, customModels: List<CustomPanelModel>): PanelModelSpec? {
        val allSpecs = PanelModelVariant.entries.map { it.toSpec() } + customModels.map { it.toSpec() }
        return allSpecs.firstOrNull { it.id == selectedId && isInstalled(it) }
            ?: allSpecs.firstOrNull { isInstalled(it) }
    }

    fun installedVariants(): List<PanelModelVariant> =
        PanelModelVariant.entries.filter { isInstalled(it) }

    /**
     * Serializes engine inference against model deletion/replacement so native memory-mapped
     * files are never closed mid-inference.
     */
    suspend fun <T> withEngineLock(block: () -> T): T = withContext(Dispatchers.IO) {
        mutex.withLock { block() }
    }

    suspend fun downloadModel(variant: PanelModelVariant) = withContext(Dispatchers.IO) {
        synchronized(downloading) {
            if (!downloading.add(variant)) return@withContext
        }

        val targetFile = fileFor(variant)
        val tempFile = File(modelsDir, "${variant.fileName}.tmp")
        var connection: HttpURLConnection? = null

        try {
            updateStatus(variant, ModelDownloadStatus.Downloading(0f))
            if (tempFile.exists()) tempFile.delete()

            // 1. Ensure the ONNX Runtime engine JAR is downloaded on demand first (0%..30% of progress)
            val needsRuntime = !OnnxRuntimeLoader.isInstalled()
            val engine = OnnxRuntimeLoader.getOrInstallEngine { rtProgress ->
                if (needsRuntime) {
                    updateStatus(variant, ModelDownloadStatus.Downloading((rtProgress * 0.30f).coerceIn(0f, 0.30f)))
                }
            }.getOrThrow()

            val progressOffset = if (needsRuntime) 0.30f else 0f
            val progressScale = 1f - progressOffset

            // 2. Download the .onnx model weights
            connection = (URI(variant.downloadUrl).toURL().openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = 15_000
                readTimeout = 60_000
                setRequestProperty("User-Agent", "KotatsuDesktop/0.2")
            }

            val code = connection.responseCode
            if (code !in 200..299) throw IOException("Server returned HTTP $code")

            val expected = connection.contentLengthLong
            var downloaded = 0L
            var lastPercent = -1

            connection.inputStream.use { input ->
                tempFile.outputStream().buffered(64 * 1024).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        currentCoroutineContext().ensureActive()
                        output.write(buffer, 0, read)
                        downloaded += read
                        if (expected > 0) {
                            val percent = (downloaded * 100 / expected).toInt()
                            if (percent != lastPercent) {
                                lastPercent = percent
                                val modelFrac = (downloaded.toFloat() / expected).coerceIn(0f, 1f)
                                updateStatus(
                                    variant,
                                    ModelDownloadStatus.Downloading(progressOffset + modelFrac * progressScale)
                                )
                            }
                        }
                    }
                }
            }

            if (expected > 0 && downloaded != expected) {
                throw IOException("Incomplete download ($downloaded of $expected bytes)")
            }
            if (downloaded < MIN_VALID_BYTES) {
                throw IOException("Downloaded file is too small to be a model ($downloaded bytes)")
            }

            // 3. Validate model via the isolated ONNX engine before declaring it installed
            engine.inspectAndValidateModel(tempFile, variant.inputSize)

            mutex.withLock {
                // Close active native session so Windows releases file locks before replacing
                engine.closeSession()
                try {
                    Files.move(
                        tempFile.toPath(), targetFile.toPath(),
                        StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE
                    )
                } catch (_: Exception) {
                    Files.move(tempFile.toPath(), targetFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
            }
            updateStatus(variant, ModelDownloadStatus.Installed(targetFile.length() / (1024f * 1024f)))
        } catch (e: CancellationException) {
            tempFile.delete()
            updateStatus(variant, diskStatus(variant))
            throw e
        } catch (e: Exception) {
            tempFile.delete()
            panelLog("Download of ${variant.id} failed: $e")
            updateStatus(variant, ModelDownloadStatus.Error(e.message ?: "Download failed"))
        } finally {
            connection?.disconnect()
            synchronized(downloading) { downloading.remove(variant) }
        }
    }

    suspend fun deleteModel(variant: PanelModelVariant) = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (OnnxRuntimeLoader.isInstalled()) {
                OnnxRuntimeLoader.getOrInstallEngine().getOrNull()?.closeSession()
            }
            File(modelsDir, "${variant.fileName}.tmp").delete()
            fileFor(variant).delete()
            updateStatus(variant, ModelDownloadStatus.NotInstalled)
        }
    }

    /** Call on app exit to release native resources. */
    suspend fun close() = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (OnnxRuntimeLoader.isInstalled()) {
                OnnxRuntimeLoader.getOrInstallEngine().getOrNull()?.closeSession()
            }
        }
    }

    private fun updateStatus(variant: PanelModelVariant, status: ModelDownloadStatus) {
        _statuses.update { it + (variant to status) }
    }

    /**
     * Ensures ONNX Runtime is installed, validates [sourceFile] with ONNX Runtime,
     * auto-detects its static input resolution, copies it into ~/.kotatsu-desktop.fork/models/custom/,
     * and returns the saved [CustomPanelModel].
     */
    suspend fun importCustomModel(
        sourceFile: File,
        displayName: String,
        architecture: PanelModelArchitecture,
        fallbackInputSize: Int = 640
    ): Result<CustomPanelModel> = withContext(Dispatchers.IO) {
        runCatching {
            require(sourceFile.exists() && sourceFile.isFile) { "Selected file does not exist." }
            require(sourceFile.length() >= MIN_VALID_BYTES) { "File is too small to be a valid ONNX model." }

            val engine = OnnxRuntimeLoader.getOrInstallEngine().getOrThrow()
            val detectedSize = engine.inspectAndValidateModel(sourceFile, fallbackInputSize)
            panelLog("Verified custom model '$displayName': resolved input size=${detectedSize}px")

            val id = "CUSTOM_${System.currentTimeMillis()}"
            val safeFileName = "${id}.onnx"
            val destFile = File(customModelsDir, safeFileName)

            Files.copy(sourceFile.toPath(), destFile.toPath(), StandardCopyOption.REPLACE_EXISTING)

            CustomPanelModel(
                id = id,
                displayName = displayName.trim().ifBlank { sourceFile.nameWithoutExtension },
                fileName = safeFileName,
                architecture = architecture.name,
                fallbackInputSize = detectedSize
            )
        }
    }

    suspend fun deleteCustomModel(model: CustomPanelModel) = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (OnnxRuntimeLoader.isInstalled()) {
                OnnxRuntimeLoader.getOrInstallEngine().getOrNull()?.closeSession()
            }
            File(customModelsDir, model.fileName).delete()
        }
    }
}
