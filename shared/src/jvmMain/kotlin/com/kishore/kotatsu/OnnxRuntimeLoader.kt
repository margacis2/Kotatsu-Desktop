package com.kishore.kotatsu

import com.kishore.kotatsu.ai.colorization.ColorizationEngine
import com.kishore.kotatsu.ai.enhancement.EnhancementEngine
import com.kishore.kotatsu.ai.translation.DesktopTranslationEngine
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
    private const val ORT_VERSION = "1.32.0"
    private const val JAR_NAME = "onnxruntime-$ORT_VERSION-slim.jar"
    private const val MAVEN_URL =
        "https://repo1.maven.org/maven2/com/microsoft/onnxruntime/onnxruntime/$ORT_VERSION/onnxruntime-$ORT_VERSION.jar"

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

    private val runtimeDir: File by lazy {
        File(System.getProperty("user.home"), ".kotatsu-desktop.fork/runtime").apply { mkdirs() }
    }

    val jarFile: File get() = File(runtimeDir, JAR_NAME)

    fun isInstalled(): Boolean = jarFile.exists() && jarFile.length() > 5L * 1024 * 1024

    private val _runtimeStatus = MutableStateFlow<RuntimeDownloadStatus>(
        if (isInstalled()) RuntimeDownloadStatus.Ready else RuntimeDownloadStatus.NotInstalled
    )
    val runtimeStatus = _runtimeStatus.asStateFlow()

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
                    val implClass = bridgeLoader.loadClass("com.kishore.kotatsu.OnnxRuntimeEngineImpl")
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
                    val implClass = bridgeLoader.loadClass("com.kishore.kotatsu.ai.colorization.OnnxColorizationEngineImpl")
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
                    val implClass = bridgeLoader.loadClass("com.kishore.kotatsu.ai.enhancement.OnnxEnhancementEngineImpl")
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
                    val implClass = bridgeLoader.loadClass("com.kishore.kotatsu.ai.translation.OnnxTranslationEngineImpl")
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
                if (name.startsWith("com.kishore.kotatsu.OnnxRuntimeEngineImpl") ||
                    name.startsWith("com.kishore.kotatsu.ai.colorization.OnnxColorizationEngineImpl") ||
                    name.startsWith("com.kishore.kotatsu.ai.enhancement.OnnxEnhancementEngineImpl") ||
                    name.startsWith("com.kishore.kotatsu.ai.translation.OnnxTranslationEngineImpl")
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

            // Keep only Java classes + native libraries for the user's current OS
            val keepPrefix = currentPlatformNativePrefix()
            ZipInputStream(rawTemp.inputStream().buffered()).use { zin ->
                ZipOutputStream(slimTemp.outputStream().buffered()).use { zout ->
                    var entry = zin.nextEntry
                    while (entry != null) {
                        val entryName = entry.name
                        val isOtherOsNative = entryName.startsWith("ai/onnxruntime/native/") &&
                                !entryName.startsWith(keepPrefix)
                        if (!isOtherOsNative) {
                            zout.putNextEntry(ZipEntry(entryName))
                            if (!entry.isDirectory) zin.copyTo(zout)
                            zout.closeEntry()
                        }
                        zin.closeEntry()
                        entry = zin.nextEntry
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
}
