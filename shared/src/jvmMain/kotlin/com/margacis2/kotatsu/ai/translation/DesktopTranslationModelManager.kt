package com.margacis2.kotatsu.ai.translation

import com.margacis2.kotatsu.companion.core.translation.SharedTranslationCatalog
import com.margacis2.kotatsu.companion.core.translation.SharedTranslationComponentFile
import com.margacis2.kotatsu.companion.core.translation.SharedTranslationModelSpec
import com.margacis2.kotatsu.companion.core.translation.SharedTranslationPurpose
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/**
 * Downloads, SHA-256 verifies, and manages ONNX manga translation models from
 * [SharedTranslationCatalog] under `~/.kotatsu-desktop.fork/models/translation/`.
 */
class DesktopTranslationModelManager(
    baseDir: File = File(System.getProperty("user.home"), ".kotatsu-desktop.fork/models/translation")
) {
    val modelsRoot: File = baseDir.apply { mkdirs() }

    private val _states = MutableStateFlow<Map<String, TranslationModelState>>(buildInitialStates())
    val states: StateFlow<Map<String, TranslationModelState>> = _states.asStateFlow()

    val catalog: List<SharedTranslationModelSpec> get() = SharedTranslationCatalog.models

    fun getSpec(id: String): SharedTranslationModelSpec? = SharedTranslationCatalog.getSpec(id)

    fun modelsForPurpose(purpose: SharedTranslationPurpose): List<SharedTranslationModelSpec> =
        catalog.filter { it.purpose == purpose }

    fun modelDir(spec: SharedTranslationModelSpec): File =
        File(modelsRoot, spec.modelSubdir).apply { mkdirs() }

    fun componentFile(spec: SharedTranslationModelSpec, role: String): File? {
        val comp = spec.components.firstOrNull { it.role == role } ?: return null
        return File(modelDir(spec), comp.fileName)
    }

    fun componentFilesMap(spec: SharedTranslationModelSpec): Map<String, File> =
        spec.components.associate { it.role to File(modelDir(spec), it.fileName) }

    fun isModelReady(modelId: String): Boolean {
        val spec = getSpec(modelId) ?: return false
        val dir = File(modelsRoot, spec.modelSubdir)
        if (!dir.exists()) return false
        return spec.components.all { comp ->
            val f = File(dir, comp.fileName)
            f.exists() && f.length() > 128L &&
                (comp.expectedSizeBytes <= 0L || f.length() == comp.expectedSizeBytes)
        }
    }

    fun installedSizeBytes(spec: SharedTranslationModelSpec): Long {
        val dir = File(modelsRoot, spec.modelSubdir)
        if (!dir.exists()) return 0L
        return spec.components.sumOf { File(dir, it.fileName).takeIf(File::exists)?.length() ?: 0L }
    }

    fun freeDiskSpaceBytes(): Long = runCatching { modelsRoot.usableSpace }.getOrDefault(0L)

    fun refreshStates() {
        _states.value = buildInitialStates()
    }

    private fun buildInitialStates(): Map<String, TranslationModelState> =
        catalog.associate { spec ->
            spec.id to if (isModelReady(spec.id)) {
                TranslationModelState.Ready(installedSizeBytes(spec))
            } else {
                TranslationModelState.NotInstalled
            }
        }

    private fun setState(modelId: String, state: TranslationModelState) {
        _states.value = _states.value.toMutableMap().apply { put(modelId, state) }
    }

    suspend fun downloadModel(modelId: String): Result<Unit> = withContext(Dispatchers.IO) {
        val spec = getSpec(modelId)
            ?: return@withContext Result.failure(IllegalArgumentException("Unknown translation model: $modelId"))
        val dir = modelDir(spec)
        val totalExpected = spec.components.sumOf { it.expectedSizeBytes.coerceAtLeast(1L) }

        if (freeDiskSpaceBytes() in 1L..(totalExpected + 32L * 1024 * 1024)) {
            val msg = "Insufficient disk space for ${spec.name} (${formatMb(totalExpected)} MB required)."
            setState(modelId, TranslationModelState.Error(msg))
            return@withContext Result.failure(IOException(msg))
        }

        runCatching {
            var completedBefore = 0L
            for (comp in spec.components) {
                val target = File(dir, comp.fileName)
                if (target.exists() && comp.expectedSizeBytes > 0L && target.length() == comp.expectedSizeBytes) {
                    completedBefore += comp.expectedSizeBytes
                    continue
                }
                downloadSingleComponent(modelId, comp, target, completedBefore, totalExpected)
                completedBefore += comp.expectedSizeBytes.coerceAtLeast(target.length())
            }
            setState(modelId, TranslationModelState.Verifying)
            for (comp in spec.components) {
                val target = File(dir, comp.fileName)
                if (!target.exists() || target.length() < 128L) {
                    throw IOException("Downloaded file missing: ${comp.fileName}")
                }
                if (comp.sha256.isNotBlank()) {
                    val actualSha = sha256Hex(target)
                    if (!actualSha.equals(comp.sha256, ignoreCase = true)) {
                        target.delete()
                        throw IOException("SHA-256 mismatch for ${comp.fileName} (expected ${comp.sha256.take(10)}..., got ${actualSha.take(10)}...).")
                    }
                }
            }
            setState(modelId, TranslationModelState.Ready(installedSizeBytes(spec)))
        }.onFailure { err ->
            setState(modelId, TranslationModelState.Error(err.message ?: "Download failed"))
        }
    }

    fun deleteModel(modelId: String) {
        val spec = getSpec(modelId) ?: return
        val dir = File(modelsRoot, spec.modelSubdir)
        runCatching {
            if (dir.exists()) dir.deleteRecursively()
        }
        setState(modelId, TranslationModelState.NotInstalled)
    }

    fun validateInstalled(modelId: String): Result<SharedTranslationModelSpec> {
        val spec = getSpec(modelId)
            ?: return Result.failure(IllegalArgumentException("Unknown translation model: $modelId"))
        val dir = File(modelsRoot, spec.modelSubdir)
        for (comp in spec.components) {
            val f = File(dir, comp.fileName)
            if (!f.exists() || f.length() < 128L) {
                return Result.failure(IOException("Missing ${comp.fileName} for ${spec.name}. Download it in Translation Models."))
            }
        }
        return Result.success(spec)
    }

    private fun downloadSingleComponent(
        modelId: String,
        comp: SharedTranslationComponentFile,
        target: File,
        completedBefore: Long,
        totalExpected: Long
    ) {
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.delete()
        val conn = (URI(comp.downloadUrl).toURL().openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 20_000
            readTimeout = 60_000
            setRequestProperty("User-Agent", "Kotatsu-Redo-Desktop/1.0.5")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IOException("HTTP $code while downloading ${comp.fileName}")
            }
            val fileTotal = conn.contentLengthLong.takeIf { it > 0 } ?: comp.expectedSizeBytes
            var readTotal = 0L
            var lastEmit = 0L
            conn.inputStream.use { input ->
                tmp.outputStream().buffered(64 * 1024).use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n == -1) break
                        out.write(buf, 0, n)
                        readTotal += n
                        val now = System.currentTimeMillis()
                        if (now - lastEmit >= 120L || readTotal == fileTotal) {
                            lastEmit = now
                            val overall = ((completedBefore + readTotal).toFloat() / totalExpected.coerceAtLeast(1L)).coerceIn(0f, 1f)
                            setState(modelId, TranslationModelState.Downloading(overall, completedBefore + readTotal, totalExpected, comp.fileName))
                        }
                    }
                }
            }
            if (comp.expectedSizeBytes > 0L && tmp.length() != comp.expectedSizeBytes) {
                throw IOException("Incomplete download for ${comp.fileName} (${tmp.length()} / ${comp.expectedSizeBytes} bytes)")
            }
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } catch (e: Exception) {
            tmp.delete()
            throw e
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        fun sha256Hex(file: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            file.inputStream().buffered(64 * 1024).use { input ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n == -1) break
                    md.update(buf, 0, n)
                }
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }

        private fun formatMb(bytes: Long): String = "%.1f".format(bytes / (1024.0 * 1024.0))
    }
}
