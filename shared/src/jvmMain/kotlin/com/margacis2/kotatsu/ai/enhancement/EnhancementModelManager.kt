package com.margacis2.kotatsu.ai.enhancement

import com.margacis2.kotatsu.ai.colorization.ModelDownloadState
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * Manages optional local ONNX super-resolution, JPEG cleanup, and B&W manga denoise models
 * with pause/resume `.part` downloads and SHA-256 verification.
 */
class EnhancementModelManager(
    appRootDir: File = File(System.getProperty("user.home"), ".kotatsu-desktop.fork")
) {
    private val modelsDir = File(appRootDir, "enhancement_models").apply { mkdirs() }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeJobs = ConcurrentHashMap<String, Job>()

    val availableModels: List<EnhancementModelSpec> = listOf(
        EnhancementModelSpec(
            id = "realesrgan_anime_4x",
            name = "Real-ESRGAN AnimeVideo v3 (4× Fast)",
            category = EnhancementCategory.UPSCALE_4X,
            repoUrl = "https://huggingface.co/skillsafe-ai/realesr-animevideov3",
            downloadUrl = "https://huggingface.co/skillsafe-ai/realesr-animevideov3/resolve/main/model.onnx",
            fileName = "realesrgan-animevideov3-4x.onnx",
            expectedSizeBytes = 2_492_908L,
            sha256 = "78baa685a1a92cac6e14ab2af2a8ad0ef56fa48629563b1414e3a7acc54d86e2",
            scaleFactor = 4,
            tileSize = 256,
            tileOverlap = 16,
            license = "BSD-3-Clause (xinntao / Real-ESRGAN)",
            description = "Ultra-fast 2.4 MB SRVGGNetCompact 4x upscaler specifically trained for clean anime/manga line art and flat shading."
        ),
        EnhancementModelSpec(
            id = "span_anime_2x",
            name = "SPAN Swift Anime / Manga (2×)",
            category = EnhancementCategory.UPSCALE_2X,
            repoUrl = "https://huggingface.co/notaneimu/onnx-image-models",
            downloadUrl = "https://huggingface.co/notaneimu/onnx-image-models/resolve/main/2x-spanx2-ch48.onnx",
            fileName = "2x-spanx2-ch48.onnx",
            expectedSizeBytes = 1_659_067L,
            sha256 = "7856a5386629b8e46cbf8a75b3446ed1ba20338c91d92d2ec961b0414b8d2d3a",
            scaleFactor = 2,
            tileSize = 256,
            tileOverlap = 16,
            license = "OpenModelDB / Spandrel (notaneimu ONNX)",
            description = "1.6 MB high-speed 2x SPAN architecture ideal for doubling mid-res webtoons & manga spreads with crisp edges."
        ),
        EnhancementModelSpec(
            id = "upscayl_lite_4x",
            name = "Upscayl Lite 4× (High Detail)",
            category = EnhancementCategory.UPSCALE_4X,
            repoUrl = "https://huggingface.co/notaneimu/onnx-image-models",
            downloadUrl = "https://huggingface.co/notaneimu/onnx-image-models/resolve/main/upscayl-lite-4x.onnx",
            fileName = "upscayl-lite-4x.onnx",
            expectedSizeBytes = 4_868_758L,
            sha256 = "b5c3a495c002ed4828d96fbe2f31ab7542d3738298a2f2aac6dd181d514cd30f",
            scaleFactor = 4,
            tileSize = 256,
            tileOverlap = 16,
            license = "Apache-2.0 (Upscayl / OpenModelDB)",
            description = "4.6 MB compact 4x ESRGAN variant restoring textures and soft gradients on blurry scans."
        ),
        EnhancementModelSpec(
            id = "bw_denoise_1x",
            name = "BW Manga Denoise (1× Fast)",
            category = EnhancementCategory.DENOISE_1X,
            repoUrl = "https://huggingface.co/notaneimu/onnx-image-models",
            downloadUrl = "https://huggingface.co/notaneimu/onnx-image-models/resolve/main/1x-BW-Denoise.onnx",
            fileName = "1x-BW-Denoise.onnx",
            expectedSizeBytes = 609_678L,
            sha256 = "b551e0e94e3e22c5464406ab2155b2c9fc06c6830c2efe70c97ca9262a02e17f",
            scaleFactor = 1,
            tileSize = 256,
            tileOverlap = 16,
            license = "CC-BY-NC-SA-4.0 (loganavter / OpenModelDB)",
            description = "Tiny 595 KB 1x noise & grain cleaner tuned for black-and-white manga line art and speech bubble clarity."
        ),
        EnhancementModelSpec(
            id = "kim2091_dejpeg_1x",
            name = "Kim2091 DeJPEG Artifact Cleaner (1×)",
            category = EnhancementCategory.DENOISE_1X,
            repoUrl = "https://huggingface.co/notaneimu/onnx-image-models",
            downloadUrl = "https://huggingface.co/notaneimu/onnx-image-models/resolve/main/1x-Kim2091-DeJpeg-v0.onnx",
            fileName = "1x-Kim2091-DeJpeg-v0.onnx",
            expectedSizeBytes = 9_234_496L,
            sha256 = "e83f0d7b18079a395ac01847ff0825fc1a9d2bce632c25c9fe4c8389fe83632d",
            scaleFactor = 1,
            tileSize = 256,
            tileOverlap = 16,
            license = "CC-BY-NC-SA-4.0 (kim2091 / OpenModelDB)",
            description = "8.8 MB 1x JPEG block & ringing artifact remover — great before AI colorization on heavily compressed raw scans."
        )
    )

    private val _states = MutableStateFlow<Map<String, ModelDownloadState>>(
        availableModels.associate { spec ->
            val f = modelFile(spec)
            val part = partFile(spec)
            spec.id to when {
                f.exists() && f.length() == spec.expectedSizeBytes -> ModelDownloadState.Ready
                part.exists() && part.length() > 0L -> ModelDownloadState.Paused(part.length(), spec.expectedSizeBytes)
                else -> ModelDownloadState.NotDownloaded
            }
        }
    )
    val states: StateFlow<Map<String, ModelDownloadState>> = _states.asStateFlow()

    fun modelFile(spec: EnhancementModelSpec): File = File(modelsDir, spec.fileName)
    private fun partFile(spec: EnhancementModelSpec): File = File(modelsDir, "${spec.fileName}.part")

    fun getSpec(modelId: String): EnhancementModelSpec =
        availableModels.find { it.id == modelId } ?: availableModels.first()

    fun isModelReady(modelId: String): Boolean {
        val spec = getSpec(modelId)
        val f = modelFile(spec)
        return f.exists() && f.length() == spec.expectedSizeBytes
    }

    fun startDownload(modelId: String) {
        val spec = getSpec(modelId)
        if (isModelReady(modelId)) {
            _states.value = _states.value + (modelId to ModelDownloadState.Ready)
            return
        }
        if (activeJobs[modelId]?.isActive == true) return
        val part = partFile(spec)
        val target = modelFile(spec)
        val existingBytes = if (part.exists()) part.length() else 0L
        _states.value = _states.value + (modelId to ModelDownloadState.Downloading(existingBytes, spec.expectedSizeBytes))

        activeJobs[modelId] = scope.launch {
            try {
                var resumed = existingBytes
                val conn = (URI(spec.downloadUrl).toURL().openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = true
                    connectTimeout = 20_000
                    readTimeout = 60_000
                    setRequestProperty("User-Agent", "Kotatsu-Redo-Fork")
                    if (resumed > 0L) setRequestProperty("Range", "bytes=$resumed-")
                }
                val code = conn.responseCode
                if (code == 200) {
                    part.delete()
                    resumed = 0L
                } else if (code !in 200..299 && code != 206) {
                    error("HTTP $code downloading ${spec.name}")
                }
                RandomAccessFile(part, "rw").use { raf ->
                    raf.seek(resumed)
                    conn.inputStream.use { input ->
                        val buf = ByteArray(64 * 1024)
                        var downloaded = resumed
                        var lastUiMs = 0L
                        while (true) {
                            ensureActive()
                            val n = input.read(buf)
                            if (n <= 0) break
                            raf.write(buf, 0, n)
                            downloaded += n
                            val now = System.currentTimeMillis()
                            if (now - lastUiMs >= 180L) {
                                lastUiMs = now
                                _states.value = _states.value + (modelId to ModelDownloadState.Downloading(downloaded, spec.expectedSizeBytes))
                            }
                        }
                    }
                }
                _states.value = _states.value + (modelId to ModelDownloadState.Verifying)
                val actualSha = computeSha256(part)
                if (!actualSha.equals(spec.sha256, ignoreCase = true)) {
                    part.delete()
                    error("SHA-256 verification failed for ${spec.name}")
                }
                if (target.exists()) target.delete()
                if (!part.renameTo(target)) {
                    part.copyTo(target, overwrite = true)
                    part.delete()
                }
                _states.value = _states.value + (modelId to ModelDownloadState.Ready)
            } catch (_: CancellationException) {
                val pBytes = if (part.exists()) part.length() else 0L
                _states.value = _states.value + (modelId to if (pBytes > 0L) ModelDownloadState.Paused(pBytes, spec.expectedSizeBytes) else ModelDownloadState.NotDownloaded)
            } catch (t: Throwable) {
                _states.value = _states.value + (modelId to ModelDownloadState.Error(t.message ?: "Download failed"))
            } finally {
                activeJobs.remove(modelId)
            }
        }
    }

    fun pauseDownload(modelId: String) {
        activeJobs[modelId]?.cancel()
    }

    fun deleteModel(modelId: String) {
        activeJobs[modelId]?.cancel()
        val spec = getSpec(modelId)
        modelFile(spec).delete()
        partFile(spec).delete()
        _states.value = _states.value + (modelId to ModelDownloadState.NotDownloaded)
    }

    suspend fun verifyModelIntegrity(modelId: String): Boolean = withContext(Dispatchers.IO) {
        val spec = getSpec(modelId)
        val f = modelFile(spec)
        if (!f.exists() || f.length() != spec.expectedSizeBytes) return@withContext false
        computeSha256(f).equals(spec.sha256, ignoreCase = true)
    }

    private fun computeSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).buffered(64 * 1024).use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
