package com.kishore.kotatsu

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.lang.management.ManagementFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Real-time host hardware telemetry snapshot for Windows / Desktop UI & LAN Companion status.
 */
data class DesktopHardwareSnapshot(
    val cpuName: String,
    val cpuCores: Int,
    val cpuLoadPercent: Int,
    val processCpuLoadPercent: Int,
    val totalRamMb: Long,
    val usedRamMb: Long,
    val jvmUsedMb: Long,
    val jvmMaxMb: Long,
    val gpuName: String,
    val gpuVramMb: Long,
    val gpuUsedVramMb: Long = -1L,
    val gpuLoadPercent: Int = -1,
    val directMlAvailable: Boolean = false,
    val osName: String,
    val arch: String,
    val cudaAvailable: Boolean = false,
    val vulkanAvailable: Boolean = false,
    val openClAvailable: Boolean = false,
    val onnxProviders: List<String> = emptyList(),
    val availableStorageMb: Long = 0L,
    val totalStorageMb: Long = 0L,
    val screenWidthPx: Int = 1920,
    val screenHeightPx: Int = 1080,
    val refreshRateHz: Float = 60f,
    val isPowerSaveMode: Boolean = false,
    val thermalStatusLabel: String = "Nominal"
)

private data class StaticHostHardware(
    val cpuName: String,
    val gpuName: String,
    val gpuVramMb: Long
)

object DesktopHardwareMonitor {
    private val cachedStatic = AtomicReference<StaticHostHardware?>(null)
    private val cachedLiveGpu = AtomicReference<Pair<Long, Quadruple<String, Int, Long, Long>>?>(null)
    private val gpuRefreshInFlight = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile
    private var nvidiaSmiAvailable: Boolean? = null

    private fun refreshLiveGpuCacheAsync() {
        val prev = cachedLiveGpu.get()
        val now = System.currentTimeMillis()
        if (prev != null && now - prev.first < 1800L) return
        if (!gpuRefreshInFlight.compareAndSet(false, true)) return
        val t = Thread {
            try {
                val live = queryLiveNvidiaMetrics() ?: queryWindowsGenericGpuMetrics()
                if (live != null) {
                    cachedLiveGpu.set(System.currentTimeMillis() to live)
                }
            } finally {
                gpuRefreshInFlight.set(false)
            }
        }
        t.isDaemon = true
        t.name = "kotatsu-gpu-telemetry"
        t.start()
    }

    suspend fun sampleSnapshot(preferGpu: Boolean = true): DesktopHardwareSnapshot = withContext(Dispatchers.IO) {
        val base = sampleSnapshotBlocking(preferGpu)
        val gpuMetrics = queryLiveNvidiaMetrics() ?: queryWindowsGenericGpuMetrics()
        if (gpuMetrics != null) {
            cachedLiveGpu.set(System.currentTimeMillis() to gpuMetrics)
        }
        val effectiveGpuName = gpuMetrics?.first?.takeIf { it.isNotBlank() } ?: base.gpuName
        val effectiveGpuVramMb = gpuMetrics?.third?.takeIf { it > 0L } ?: base.gpuVramMb
        val gpuLoadPct = gpuMetrics?.second ?: base.gpuLoadPercent
        val gpuUsedVram = gpuMetrics?.fourth ?: base.gpuUsedVramMb
        val dmlReady = preferGpu && OnnxRuntimeLoader.isDirectMlSupported() &&
            effectiveGpuName.isNotBlank() && !effectiveGpuName.contains("Microsoft Basic", ignoreCase = true)

        base.copy(
            gpuName = effectiveGpuName,
            gpuVramMb = effectiveGpuVramMb,
            gpuUsedVramMb = gpuUsedVram,
            gpuLoadPercent = gpuLoadPct,
            directMlAvailable = dmlReady,
            onnxProviders = OnnxRuntimeLoader.queryAvailableProviders()
        )
    }

    fun toUniversalCapabilities(
        preferGpu: Boolean = true,
        snapshot: DesktopHardwareSnapshot = sampleSnapshotBlocking(preferGpu)
    ): com.kishore.kotatsu.companion.core.UniversalHardwareCapabilities {
        val osLow = snapshot.osName.lowercase()
        val platform = if ("win" in osLow) com.kishore.kotatsu.companion.core.DevicePlatform.WINDOWS
        else com.kishore.kotatsu.companion.core.DevicePlatform.DESKTOP_OTHER
        val vendor = com.kishore.kotatsu.companion.core.CapabilityProfileClassifier.inferGpuVendor(snapshot.gpuName)
        return com.kishore.kotatsu.companion.core.UniversalHardwareCapabilities(
            platform = platform,
            cpuModel = snapshot.cpuName,
            cpuArchitecture = snapshot.arch,
            cpuCores = snapshot.cpuCores,
            cpuThreads = snapshot.cpuCores,
            totalRamMb = snapshot.totalRamMb,
            availableRamMb = (snapshot.totalRamMb - snapshot.usedRamMb).coerceAtLeast(128L),
            totalStorageMb = snapshot.totalStorageMb,
            availableStorageMb = snapshot.availableStorageMb,
            osVersionName = snapshot.osName,
            screenWidthPx = snapshot.screenWidthPx,
            screenHeightPx = snapshot.screenHeightPx,
            refreshRateHz = snapshot.refreshRateHz,
            gpuVendor = vendor,
            gpuName = snapshot.gpuName,
            gpuVramMb = snapshot.gpuVramMb,
            vulkanSupported = snapshot.vulkanAvailable,
            directMlSupported = snapshot.directMlAvailable,
            cudaSupported = snapshot.cudaAvailable && snapshot.onnxProviders.any { it.contains("CUDA", true) },
            openClSupported = snapshot.openClAvailable,
            hardwareAccelerationAvailable = vendor != com.kishore.kotatsu.companion.core.GpuVendor.SOFTWARE_CPU,
            onnxProviders = snapshot.onnxProviders,
            thermalState = if (snapshot.thermalStatusLabel.contains("Hot", true)) com.kishore.kotatsu.companion.core.ThermalState.SEVERE
            else com.kishore.kotatsu.companion.core.ThermalState.NOMINAL,
            isPowerSaveMode = snapshot.isPowerSaveMode,
            supportedImageFormats = listOf("PNG", "JPEG", "WEBP")
        )
    }

    fun buildExecutionPlan(
        profileOverride: String? = "AUTO",
        preferGpu: Boolean = true,
        requestedColorLongSide: Int = 576
    ): com.kishore.kotatsu.companion.core.AdaptiveExecutionPlan {
        val caps = toUniversalCapabilities(preferGpu)
        return com.kishore.kotatsu.companion.core.AdaptivePerformanceEngine.buildExecutionPlan(
            caps = caps,
            profileOverride = profileOverride,
            preferGpuAcceleration = preferGpu,
            requestedColorLongSide = requestedColorLongSide
        )
    }

    /** Non-suspending best-effort snapshot for synchronous endpoints & Compose initial state. */
    fun sampleSnapshotBlocking(preferGpu: Boolean = true): DesktopHardwareSnapshot {
        val osBean = ManagementFactory.getOperatingSystemMXBean()
        val staticHw = cachedStatic.get() ?: queryStaticHardware().also { cachedStatic.compareAndSet(null, it) }
        val cpuCores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)

        val rawSysCpu = readOsDoubleMetric(osBean, "getCpuLoad", "getSystemCpuLoad")
            ?: (osBean.systemLoadAverage.takeIf { it >= 0.0 }?.div(cpuCores))
            ?: 0.0
        val rawProcCpu = readOsDoubleMetric(osBean, "getProcessCpuLoad") ?: 0.0

        val rt = Runtime.getRuntime()
        val totalRamBytes = readOsLongMetric(osBean, "getTotalMemorySize", "getTotalPhysicalMemorySize")
            ?.takeIf { it > 0L } ?: rt.totalMemory()
        val freeRamBytes = readOsLongMetric(osBean, "getFreeMemorySize", "getFreePhysicalMemorySize")
            ?.takeIf { it >= 0L } ?: rt.freeMemory()
        val totalRamMb = (totalRamBytes / (1024L * 1024L)).coerceAtLeast(1L)
        val usedRamMb = ((totalRamBytes - freeRamBytes).coerceAtLeast(0L) / (1024L * 1024L)).coerceIn(0L, totalRamMb)

        val dmlReady = preferGpu && OnnxRuntimeLoader.isDirectMlSupported() &&
            staticHw.gpuName.isNotBlank() && !staticHw.gpuName.contains("Microsoft Basic", ignoreCase = true)
        val homeDir = runCatching { File(System.getProperty("user.home")) }.getOrNull()
        val availStorageMb = (homeDir?.usableSpace ?: 0L) / (1024L * 1024L)
        val totalStorageMb = (homeDir?.totalSpace ?: 0L) / (1024L * 1024L)
        val (scrW, scrH, hz) = runCatching {
            val dm = java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment().defaultScreenDevice.displayMode
            Triple(dm.width.coerceAtLeast(800), dm.height.coerceAtLeast(600), dm.refreshRate.takeIf { it > 0 }?.toFloat() ?: 60f)
        }.getOrDefault(Triple(1920, 1080, 60f))
        val isWin = System.getProperty("os.name").orEmpty().contains("win", ignoreCase = true)
        val vulkanAvail = isWin && File("C:\\Windows\\System32\\vulkan-1.dll").exists()
        val openClAvail = isWin && File("C:\\Windows\\System32\\OpenCL.dll").exists()
        val cudaAvail = isWin && (File("C:\\Windows\\System32\\nvcuda.dll").exists() || findNvidiaSmiExecutable() != null)

        refreshLiveGpuCacheAsync()
        val cachedGpu = cachedLiveGpu.get()?.takeIf { System.currentTimeMillis() - it.first < 15_000L }?.second
        val effectiveGpuName = cachedGpu?.first?.takeIf { it.isNotBlank() } ?: staticHw.gpuName
        val effectiveGpuVramMb = cachedGpu?.third?.takeIf { it > 0L } ?: staticHw.gpuVramMb
        val effectiveGpuLoad = cachedGpu?.second ?: -1
        val effectiveGpuUsedVram = cachedGpu?.fourth ?: -1L

        return DesktopHardwareSnapshot(
            cpuName = staticHw.cpuName,
            cpuCores = cpuCores,
            cpuLoadPercent = (rawSysCpu * 100.0).toInt().coerceIn(0, 100),
            processCpuLoadPercent = (rawProcCpu * 100.0).toInt().coerceIn(0, 100),
            totalRamMb = totalRamMb,
            usedRamMb = usedRamMb,
            jvmUsedMb = ((rt.totalMemory() - rt.freeMemory()).coerceAtLeast(0L)) / (1024L * 1024L),
            jvmMaxMb = (rt.maxMemory().takeIf { it > 0L && it != Long.MAX_VALUE } ?: rt.totalMemory()) / (1024L * 1024L),
            gpuName = effectiveGpuName,
            gpuVramMb = effectiveGpuVramMb,
            gpuUsedVramMb = effectiveGpuUsedVram,
            gpuLoadPercent = effectiveGpuLoad,
            directMlAvailable = dmlReady,
            osName = System.getProperty("os.name").orEmpty().ifBlank { "Windows" },
            arch = System.getProperty("os.arch").orEmpty().ifBlank { "amd64" },
            cudaAvailable = cudaAvail,
            vulkanAvailable = vulkanAvail,
            openClAvailable = openClAvail,
            onnxProviders = OnnxRuntimeLoader.queryAvailableProviders(),
            availableStorageMb = availStorageMb,
            totalStorageMb = totalStorageMb,
            screenWidthPx = scrW,
            screenHeightPx = scrH,
            refreshRateHz = hz
        )
    }

    private fun readOsDoubleMetric(bean: Any, vararg methodNames: String): Double? {
        for (name in methodNames) {
            val v = runCatching {
                bean.javaClass.getMethod(name).invoke(bean) as? Double
            }.getOrNull()
            if (v != null && v >= 0.0 && !v.isNaN()) return v
        }
        return null
    }

    private fun readOsLongMetric(bean: Any, vararg methodNames: String): Long? {
        for (name in methodNames) {
            val v = runCatching {
                bean.javaClass.getMethod(name).invoke(bean) as? Long
            }.getOrNull()
            if (v != null && v >= 0L) return v
        }
        return null
    }

    private fun queryStaticHardware(): StaticHostHardware {
        val isWin = System.getProperty("os.name").orEmpty().contains("win", ignoreCase = true)
        if (!isWin) {
            return StaticHostHardware(
                cpuName = System.getenv("PROCESSOR_IDENTIFIER") ?: "${System.getProperty("os.arch")} CPU",
                gpuName = "Host GPU",
                gpuVramMb = 0L
            )
        }

        val cpuName = runRegQuery(
            "HKLM\\HARDWARE\\DESCRIPTION\\System\\CentralProcessor\\0",
            "/v",
            "ProcessorNameString"
        )?.lineSequence()
            ?.firstOrNull { it.contains("ProcessorNameString") }
            ?.substringAfter("REG_SZ")
            ?.trim()
            ?.replace(Regex("\\s+"), " ")
            ?.takeIf { it.isNotBlank() }
            ?: System.getenv("PROCESSOR_IDENTIFIER").orEmpty().ifBlank { "Windows x64 CPU" }

        val descOutput = runRegQuery(
            "HKLM\\SYSTEM\\ControlSet001\\Control\\Class\\{4d36e968-e325-11ce-bfc1-08002be10318}",
            "/s",
            "/v",
            "DriverDesc"
        ).orEmpty()
        val memOutput = runRegQuery(
            "HKLM\\SYSTEM\\ControlSet001\\Control\\Class\\{4d36e968-e325-11ce-bfc1-08002be10318}",
            "/s",
            "/v",
            "HardwareInformation.qwMemorySize"
        ).orEmpty()

        val adapters = parseDisplayRegistryAdapters(descOutput, memOutput)
        val bestAdapter = adapters
            .sortedWith(
                compareByDescending<Pair<String, Long>> { (name, _) ->
                    when {
                        name.contains("NVIDIA", true) || name.contains("GeForce", true) || name.contains("RTX", true) || name.contains("Radeon RX", true) -> 3
                        name.contains("AMD", true) || name.contains("Intel", true) -> 2
                        name.contains("Microsoft Basic", true) -> 0
                        else -> 1
                    }
                }.thenByDescending { it.second }
            )
            .firstOrNull()

        return StaticHostHardware(
            cpuName = cpuName,
            gpuName = bestAdapter?.first ?: "Integrated Display Adapter",
            gpuVramMb = bestAdapter?.second ?: 0L
        )
    }

    private fun parseDisplayRegistryAdapters(descOutput: String, memOutput: String): List<Pair<String, Long>> {
        val descByKey = linkedMapOf<String, String>()
        var currentKey = ""
        descOutput.lineSequence().forEach { line ->
            val trimmed = line.trim()
            if (trimmed.startsWith("HKEY_")) {
                currentKey = trimmed
            } else if (currentKey.isNotBlank() && trimmed.contains("DriverDesc")) {
                val value = trimmed.substringAfter("REG_SZ", "").trim()
                if (value.isNotBlank()) descByKey[currentKey] = value
            }
        }
        val vramByKey = linkedMapOf<String, Long>()
        currentKey = ""
        memOutput.lineSequence().forEach { line ->
            val trimmed = line.trim()
            if (trimmed.startsWith("HKEY_")) {
                currentKey = trimmed
            } else if (currentKey.isNotBlank() && trimmed.contains("HardwareInformation.qwMemorySize")) {
                val raw = trimmed.substringAfterLast(" ", "").trim()
                val bytes = when {
                    raw.startsWith("0x", ignoreCase = true) -> raw.drop(2).toLongOrNull(16)
                    else -> raw.toLongOrNull()
                }
                if (bytes != null && bytes > 0L) {
                    vramByKey[currentKey] = bytes / (1024L * 1024L)
                }
            }
        }
        return descByKey.entries.map { (k, name) -> name to (vramByKey[k] ?: 0L) }
    }

    private fun runRegQuery(vararg args: String): String? = runCatching {
        val proc = ProcessBuilder(listOf("reg", "query") + args)
            .redirectErrorStream(true)
            .start()
        val text = proc.inputStream.bufferedReader().readText()
        proc.waitFor(750, TimeUnit.MILLISECONDS)
        if (proc.isAlive) proc.destroyForcibly()
        text
    }.getOrNull()

    /**
     * Optional real-time NVIDIA GPU telemetry (`nvidia-smi`), returns:
     * (name, utilPercent, totalVramMb, usedVramMb) or null if unavailable.
     */
    private fun queryLiveNvidiaMetrics(): Quadruple<String, Int, Long, Long>? {
        val cachedAvail = nvidiaSmiAvailable
        if (cachedAvail == false) return null
        val exe = findNvidiaSmiExecutable() ?: run {
            nvidiaSmiAvailable = false
            return null
        }
        nvidiaSmiAvailable = true
        return runCatching {
            val proc = ProcessBuilder(
                exe,
                "--query-gpu=name,utilization.gpu,memory.total,memory.used",
                "--format=csv,noheader,nounits"
            ).redirectErrorStream(true).start()
            val out = proc.inputStream.bufferedReader().readText().trim()
            val finished = proc.waitFor(850, TimeUnit.MILLISECONDS)
            if (!finished) {
                proc.destroyForcibly()
                return null
            }
            if (proc.exitValue() != 0 || out.isBlank()) return null
            val firstLine = out.lineSequence().firstOrNull { it.contains(",") } ?: return null
            val parts = firstLine.split(",").map { it.trim() }
            if (parts.size < 4) return null
            val name = parts[0]
            val util = parts[1].toFloatOrNull()?.toInt()?.coerceIn(0, 100) ?: -1
            val totalMb = parts[2].toFloatOrNull()?.toLong() ?: 0L
            val usedMb = parts[3].toFloatOrNull()?.toLong() ?: -1L
            Quadruple(name, util, totalMb, usedMb)
        }.getOrNull()
    }

    private fun findNvidiaSmiExecutable(): String? {
        val candidates = listOf(
            File("C:\\Windows\\System32\\nvidia-smi.exe"),
            File("C:\\Program Files\\NVIDIA Corporation\\NVSMI\\nvidia-smi.exe")
        )
        return candidates.firstOrNull { it.isFile }?.absolutePath
    }

    private fun queryWindowsGenericGpuMetrics(): Quadruple<String, Int, Long, Long>? {
        if (!System.getProperty("os.name").orEmpty().contains("win", ignoreCase = true)) return null
        return runCatching {
            val proc = ProcessBuilder(
                "typeperf.exe",
                "-sc",
                "1",
                "\\GPU Engine(*)\\Utilization Percentage"
            ).redirectErrorStream(true).start()
            val out = proc.inputStream.bufferedReader().readText()
            val finished = proc.waitFor(1400, TimeUnit.MILLISECONDS)
            if (!finished) {
                proc.destroyForcibly()
                return null
            }
            if (proc.exitValue() != 0 || out.isBlank()) return null
            val dataLine = out.lineSequence()
                .map { it.trim() }
                .firstOrNull { it.startsWith("\"") && !it.contains("PDH-CSV", ignoreCase = true) && it.contains(",") }
                ?: return null
            val vals = dataLine.split(",").drop(1).mapNotNull { token ->
                token.trim().trim('"').toDoubleOrNull()?.takeIf { !it.isNaN() && it >= 0.0 }
            }
            if (vals.isEmpty()) return null
            val totalLoad = vals.sum().toInt().coerceIn(0, 100)
            Quadruple("", totalLoad, 0L, -1L)
        }.getOrNull()
    }

    private data class Quadruple<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)
}
