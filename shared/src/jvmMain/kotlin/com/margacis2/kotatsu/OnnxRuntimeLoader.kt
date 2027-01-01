package com.margacis2.kotatsu

import com.margacis2.kotatsu.ai.colorization.ColorizationEngine
import com.margacis2.kotatsu.ai.enhancement.EnhancementEngine
import com.margacis2.kotatsu.ai.translation.DesktopTranslationEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

sealed interface RuntimeDownloadStatus {
    data object NotInstalled : RuntimeDownloadStatus
    data class Downloading(val progress: Float, val stage: String) : RuntimeDownloadStatus
    data object Ready : RuntimeDownloadStatus
    data class Error(val message: String) : RuntimeDownloadStatus
}

object OnnxRuntimeLoader {
    private const val ORT_VERSION = "1.24.3"
    private const val JAR_NAME = "onnxruntime-$ORT_VERSION-dml-slim.jar"
    private const val MAVEN_URL =
        "https://repo1.maven.org/maven2/com/microsoft/onnxruntime/onnxruntime/$ORT_VERSION/onnxruntime-$ORT_VERSION.jar"
    private const val DML_NUGET_URL =
        "https://api.nuget.org/v3-flatcontainer/microsoft.ml.onnxruntime.directml/$ORT_VERSION/microsoft.ml.onnxruntime.directml.$ORT_VERSION.nupkg"

    private val mutex = Mutex()

    @Volatile
    private var cachedEngine: PanelDetectorEngine? = null

    @Volatile
    private var cachedColorizationEngine: ColorizationEngine? = null

    @Volatile
    private var cachedEnhancementEngine: EnhancementEngine? = null

    @Volatile
    private var cachedTranslationEngine: DesktopTranslationEngine? = null

    @Volatile
    private var sharedBridgeLoader: IsolatedOrtClassLoader? = null

    @Volatile
    private var cachedOrtProviders: List<String>? = null

    private val runtimeDir: File by lazy {
        File(System.getProperty("user.home"), ".kotatsu-desktop.fork/runtime").apply { mkdirs() }
    }

    val jarFile: File get() = File(runtimeDir, JAR_NAME)

    fun isInstalled(): Boolean = jarFile.exists() && jarFile.length() > 5L * 1024 * 1024

    private val _runtimeStatus = MutableStateFlow<RuntimeDownloadStatus>(
        if (isInstalled()) RuntimeDownloadStatus.Ready else RuntimeDownloadStatus.NotInstalled
    )
    val runtimeStatus = _runtimeStatus.asStateFlow()

    fun queryAvailableProviders(): List<String> {
        cachedOrtProviders?.let { return it }
        val bridge = sharedBridgeLoader ?: return emptyList()
        return runCatching {
            val envCls = bridge.loadClass("ai.onnxruntime.OrtEnvironment")
            val avail = envCls.getMethod("getAvailableProviders").invoke(null) as? Iterable<*>
            avail?.map { it?.toString().orEmpty() }?.filter { it.isNotBlank() }.orEmpty()
                .also { cachedOrtProviders = it }
        }.getOrDefault(emptyList())
    }

    fun isDirectMlSupported(): Boolean {
        if (!System.getProperty("os.name").orEmpty().lowercase().contains("win")) return false
        val providers = queryAvailableProviders()
        if (providers.any { it.contains("DIRECT_ML", ignoreCase = true) || it.contains("DML", ignoreCase = true) }) {
            return true
        }
        return jarFile.exists() && jarFile.name.contains("-dml")
    }

    fun releaseColorizationMemory() {
        runCatching { cachedColorizationEngine?.closeSession() }
    }

    fun releaseTranslationMemory() {
        runCatching { cachedTranslationEngine?.closeAll() }
    }

    fun releaseIdleAiMemory(keepColorization: Boolean = false, keepTranslation: Boolean = false) {
        if (!keepColorization) releaseColorizationMemory()
        if (!keepTranslation) releaseTranslationMemory()
        if (!keepColorization || !keepTranslation) {
            runCatching { cachedEngine?.closeSession() }
        }
    }

    /**
     * Ensures the ONNX Runtime JAR is downloaded and returns the ready [PanelDetectorEngine].
     */
    suspend fun getOrInstallEngine(onProgress: (Float) -> Unit = {}): Result<PanelDetectorEngine> =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                cachedEngine?.let {
                    _runtimeStatus.value = RuntimeDownloadStatus.Ready
                    return@withContext Result.success(it)
                }

                runCatching {
                    if (!isInstalled()) {
                        _runtimeStatus.value = RuntimeDownloadStatus.Downloading(0f, "Downloading ONNX Runtime engine...")
                        downloadAndSlimJar { p ->
                            _runtimeStatus.value = RuntimeDownloadStatus.Downloading(
                                progress = p * 0.9f,
                                stage = if (p < 0.99f) "Downloading ONNX Runtime (${(p * 100).toInt()}%)..."
                                else "Extracting native runtime..."
                            )
                            onProgress(p)
                        }
                    }
                    val bridgeLoader = sharedBridgeLoader ?: IsolatedOrtClassLoader(
                        urls = arrayOf(jarFile.toURI().toURL()),
                        parent = OnnxRuntimeLoader::class.java.classLoader
                    ).also { sharedBridgeLoader = it }
                    val implClass = bridgeLoader.loadClass("com.margacis2.kotatsu.OnnxRuntimeEngineImpl")
                    val instance = implClass.getDeclaredConstructor().newInstance() as PanelDetectorEngine
                    cachedEngine = instance
                    val ortSource = instance.javaClass.classLoader
                        .loadClass("ai.onnxruntime.OrtEnvironment")
                        .protectionDomain?.codeSource?.location
                    panelLog("ONNX Runtime loaded from: $ortSource | expected jarFile=${jarFile.absolutePath} (exists=${jarFile.exists()})")

                    _runtimeStatus.value = RuntimeDownloadStatus.Ready
                    instance
                }.onFailure { err ->
                    _runtimeStatus.value = RuntimeDownloadStatus.Error(err.message ?: "Runtime download failed")
                }
            }
        }

    suspend fun getOrInstallColorizationEngine(onProgress: (Float) -> Unit = {}): Result<ColorizationEngine> =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                cachedColorizationEngine?.let {
                    _runtimeStatus.value = RuntimeDownloadStatus.Ready
                    return@withContext Result.success(it)
                }

                runCatching {
                    if (!isInstalled()) {
                        _runtimeStatus.value = RuntimeDownloadStatus.Downloading(0f, "Downloading ONNX Runtime engine...")
                        downloadAndSlimJar { p ->
                            _runtimeStatus.value = RuntimeDownloadStatus.Downloading(
                                progress = p * 0.9f,
                                stage = if (p < 0.99f) "Downloading ONNX Runtime (${(p * 100).toInt()}%)..."
                                else "Extracting native runtime..."
                            )
                            onProgress(p)
                        }
                    }
                    val bridgeLoader = sharedBridgeLoader ?: IsolatedOrtClassLoader(
                        urls = arrayOf(jarFile.toURI().toURL()),
                        parent = OnnxRuntimeLoader::class.java.classLoader
                    ).also { sharedBridgeLoader = it }
                    val implClass = bridgeLoader.loadClass("com.margacis2.kotatsu.ai.colorization.OnnxColorizationEngineImpl")
                    val instance = implClass.getDeclaredConstructor().newInstance() as ColorizationEngine
                    cachedColorizationEngine = instance
                    _runtimeStatus.value = RuntimeDownloadStatus.Ready
                    instance
                }.onFailure { err ->
                    _runtimeStatus.value = RuntimeDownloadStatus.Error(err.message ?: "Runtime download failed")
                }
            }
        }

    suspend fun getOrInstallEnhancementEngine(onProgress: (Float) -> Unit = {}): Result<EnhancementEngine> =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                cachedEnhancementEngine?.let {
                    _runtimeStatus.value = RuntimeDownloadStatus.Ready
                    return@withContext Result.success(it)
                }

                runCatching {
                    if (!isInstalled()) {
                        _runtimeStatus.value = RuntimeDownloadStatus.Downloading(0f, "Downloading ONNX Runtime engine...")
                        downloadAndSlimJar { p ->
                            _runtimeStatus.value = RuntimeDownloadStatus.Downloading(
                                progress = p * 0.9f,
                                stage = if (p < 0.99f) "Downloading ONNX Runtime (${(p * 100).toInt()}%)..."
                                else "Extracting native runtime..."
                            )
                            onProgress(p)
                        }
                    }
                    val bridgeLoader = sharedBridgeLoader ?: IsolatedOrtClassLoader(
                        urls = arrayOf(jarFile.toURI().toURL()),
                        parent = OnnxRuntimeLoader::class.java.classLoader
                    ).also { sharedBridgeLoader = it }
                    val implClass = bridgeLoader.loadClass("com.margacis2.kotatsu.ai.enhancement.OnnxEnhancementEngineImpl")
                    val instance = implClass.getDeclaredConstructor().newInstance() as EnhancementEngine
                    cachedEnhancementEngine = instance
                    _runtimeStatus.value = RuntimeDownloadStatus.Ready
                    instance
                }.onFailure { err ->
                    _runtimeStatus.value = RuntimeDownloadStatus.Error(err.message ?: "Runtime download failed")
                }
            }
        }

    suspend fun getOrInstallTranslationEngine(onProgress: (Float) -> Unit = {}): Result<DesktopTranslationEngine> =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                cachedTranslationEngine?.let {
                    _runtimeStatus.value = RuntimeDownloadStatus.Ready
                    return@withContext Result.success(it)
                }

                runCatching {
                    if (!isInstalled()) {
                        _runtimeStatus.value = RuntimeDownloadStatus.Downloading(0f, "Downloading ONNX Runtime engine...")
                        downloadAndSlimJar { p ->
                            _runtimeStatus.value = RuntimeDownloadStatus.Downloading(
                                progress = p * 0.9f,
                                stage = if (p < 0.99f) "Downloading ONNX Runtime (${(p * 100).toInt()}%)..."
                                else "Extracting native runtime..."
                            )
                            onProgress(p)
                        }
                    }
                    val bridgeLoader = sharedBridgeLoader ?: IsolatedOrtClassLoader(
                        urls = arrayOf(jarFile.toURI().toURL()),
                        parent = OnnxRuntimeLoader::class.java.classLoader
                    ).also { sharedBridgeLoader = it }
                    val implClass = bridgeLoader.loadClass("com.margacis2.kotatsu.ai.translation.OnnxTranslationEngineImpl")
                    val instance = implClass.getDeclaredConstructor().newInstance() as DesktopTranslationEngine
                    cachedTranslationEngine = instance
                    _runtimeStatus.value = RuntimeDownloadStatus.Ready
                    instance
                }.onFailure { err ->
                    _runtimeStatus.value = RuntimeDownloadStatus.Error(err.message ?: "Runtime download failed")
                }
            }
        }

    private class IsolatedOrtClassLoader(
        urls: Array<URL>,
        parent: ClassLoader
    ) : URLClassLoader(urls, parent) {
        override fun loadClass(name: String, resolve: Boolean): Class<*> {
            synchronized(getClassLoadingLock(name)) {
                findLoadedClass(name)?.let { return it }

                // 1. Define engine implementation classes directly inside this loader
                //    by reading their .class resource bytes from the parent loader
                if (name.startsWith("com.margacis2.kotatsu.OnnxRuntimeEngineImpl") ||
                    name.startsWith("com.margacis2.kotatsu.ai.colorization.OnnxColorizationEngineImpl") ||
                    name.startsWith("com.margacis2.kotatsu.ai.enhancement.OnnxEnhancementEngineImpl") ||
                    name.startsWith("com.margacis2.kotatsu.ai.translation.OnnxTranslationEngineImpl")
                ) {
                    val path = name.replace('.', '/') + ".class"
                    val bytes = parent.getResourceAsStream(path)?.use { it.readBytes() }
                        ?: throw ClassNotFoundException(name)
                    val c = defineClass(name, bytes, 0, bytes.size)
                    if (resolve) resolveClass(c)
                    return c
                }

                // 2. Load all ai.onnxruntime.* classes from the downloaded slim JAR
                if (name.startsWith("ai.onnxruntime.")) {
                    val c = findClass(name)
                    if (resolve) resolveClass(c)
                    return c
                }

                // 3. Delegate PanelDetectorEngine, NormalizedPanelRect, Kotlin stdlib, etc. to parent
                return super.loadClass(name, resolve)
            }
        }
    }

    private fun currentPlatformNativePrefix(): String {
        val os = System.getProperty("os.name").lowercase()
        val arch = System.getProperty("os.arch").lowercase()
        val isArm = arch.contains("aarch64") || arch.contains("arm64")
        return when {
            os.contains("win") -> if (isArm) "ai/onnxruntime/native/win-arm64/" else "ai/onnxruntime/native/win-x64/"
            os.contains("mac") || os.contains("darwin") -> if (isArm) "ai/onnxruntime/native/osx-arm64/" else "ai/onnxruntime/native/osx-x64/"
            else -> if (isArm) "ai/onnxruntime/native/linux-aarch64/" else "ai/onnxruntime/native/linux-x64/"
        }
    }

    private fun downloadAndSlimJar(onProgress: (Float) -> Unit) {
        val rawTemp = File(runtimeDir, "$JAR_NAME.raw.tmp")
        val slimTemp = File(runtimeDir, "$JAR_NAME.slim.tmp")
        rawTemp.delete()
        slimTemp.delete()

        val conn = (URI(MAVEN_URL).toURL().openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 15_000
            readTimeout = 60_000
            setRequestProperty("User-Agent", "KotatsuDesktop")
        }

        try {
            if (conn.responseCode !in 200..299) {
                throw IOException("Failed to download ONNX Runtime: HTTP ${conn.responseCode}")
            }
            val total = conn.contentLengthLong
            var downloaded = 0L
            var lastPct = -1

            conn.inputStream.use { input ->
                rawTemp.outputStream().buffered(64 * 1024).use { output ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buf)
                        if (read == -1) break
                        output.write(buf, 0, read)
                        downloaded += read
                        if (total > 0) {
                            val pct = (downloaded * 100 / total).toInt()
                            if (pct != lastPct) {
                                lastPct = pct
                                onProgress((downloaded.toFloat() / total).coerceIn(0f, 1f))
                            }
                        }
                    }
                }
            }

            if (total > 0 && downloaded != total) {
                throw IOException("Incomplete runtime download ($downloaded / $total bytes)")
            }

            // On Windows, overlay Microsoft.ML.OnnxRuntime.DirectML native DLLs so GPU offload works out of the box
            val keepPrefix = currentPlatformNativePrefix()
            val dmlOverrides = if (keepPrefix.startsWith("ai/onnxruntime/native/win-")) {
                fetchWindowsDirectMlNatives(keepPrefix) { p ->
                    onProgress((0.55f + p * 0.25f).coerceIn(0f, 1f))
                }
            } else emptyMap()

            // Remove stale legacy runtime jars once the new runtime is ready
            runtimeDir.listFiles { f ->
                f.isFile && f.name.startsWith("onnxruntime-") && f.name.endsWith(".jar") && f.name != JAR_NAME
            }?.forEach { runCatching { it.delete() } }

            // Keep only Java classes + native libraries for the user's current OS
            ZipInputStream(rawTemp.inputStream().buffered()).use { zin ->
                ZipOutputStream(slimTemp.outputStream().buffered()).use { zout ->
                    var entry = zin.nextEntry
                    while (entry != null) {
                        val entryName = entry.name
                        val isOtherOsNative = entryName.startsWith("ai/onnxruntime/native/") &&
                                !entryName.startsWith(keepPrefix)
                        if (!isOtherOsNative) {
                            zout.putNextEntry(ZipEntry(entryName))
                            if (!entry.isDirectory) {
                                val overrideBytes = dmlOverrides[entryName]
                                if (overrideBytes != null) {
                                    zout.write(overrideBytes)
                                } else {
                                    zin.copyTo(zout)
                                }
                            }
                            zout.closeEntry()
                        }
                        zin.closeEntry()
                        entry = zin.nextEntry
                    }
                    // Include any extra DirectML native binaries not present in base Maven jar
                    dmlOverrides.forEach { (entryName, bytes) ->
                        if (!entryName.endsWith("onnxruntime.dll") && !entryName.endsWith("onnxruntime_providers_shared.dll")) {
                            runCatching {
                                zout.putNextEntry(ZipEntry(entryName))
                                zout.write(bytes)
                                zout.closeEntry()
                            }
                        }
                    }
                }
            }

            rawTemp.delete()
            if (slimTemp.length() <= 5L * 1024 * 1024) {
                throw IOException("Downloaded file is not a valid ONNX Runtime JAR")
            }
            Files.move(slimTemp.toPath(), jarFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } catch (e: Exception) {
            rawTemp.delete()
            slimTemp.delete()
            throw e
        } finally {
            conn.disconnect()
        }
    }

    private fun fetchWindowsDirectMlNatives(
        keepPrefix: String,
        onProgress: (Float) -> Unit
    ): Map<String, ByteArray> {
        val archFolder = if (keepPrefix.contains("arm64")) "win-arm64" else "win-x64"
        val nupkgTemp = File(runtimeDir, "dml-$ORT_VERSION.nupkg.tmp")
        nupkgTemp.delete()
        return try {
            val conn = (URI(DML_NUGET_URL).toURL().openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = 15_000
                readTimeout = 60_000
                setRequestProperty("User-Agent", "KotatsuDesktop")
            }
            try {
                if (conn.responseCode !in 200..299) return emptyMap()
                val total = conn.contentLengthLong
                var dl = 0L
                conn.inputStream.use { input ->
                    nupkgTemp.outputStream().buffered(64 * 1024).use { output ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val r = input.read(buf)
                            if (r == -1) break
                            output.write(buf, 0, r)
                            dl += r
                            if (total > 0L) onProgress((dl.toFloat() / total).coerceIn(0f, 1f))
                        }
                    }
                }
            } finally {
                conn.disconnect()
            }
            val prefix = "runtimes/$archFolder/native/"
            val result = linkedMapOf<String, ByteArray>()
            ZipInputStream(nupkgTemp.inputStream().buffered()).use { zin ->
                var entry = zin.nextEntry
                while (entry != null) {
                    val name = entry.name
                    if (!entry.isDirectory && name.startsWith(prefix) && name.endsWith(".dll", ignoreCase = true)) {
                        val fileName = name.substringAfterLast('/')
                        result["$keepPrefix$fileName"] = zin.readBytes()
                    }
                    zin.closeEntry()
                    entry = zin.nextEntry
                }
            }
            result
        } catch (_: Throwable) {
            emptyMap()
        } finally {
            nupkgTemp.delete()
        }
    }
}
