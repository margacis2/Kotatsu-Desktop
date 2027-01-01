package com.margacis2.kotatsu.android.core.common

import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES20
import android.os.BatteryManager
import android.os.Build
import android.os.Looper
import android.os.PowerManager
import android.os.StatFs
import android.util.DisplayMetrics
import android.view.WindowManager
import com.margacis2.kotatsu.companion.core.*
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Unified, safe capability detector for Android devices (API 26+).
 * Uses capability and resource inspection rather than hardcoded device names.
 */
object AndroidHardwareDetector {

    private data class GlProbeResult(
        val vendor: String,
        val renderer: String,
        val glVersion: String
    )

    private data class StaticCapabilitiesCache(
        val primaryAbi: String,
        val cpuModel: String,
        val cpuCores: Int,
        val cpuFeatures: List<String>,
        val hasOpenGl3: String,
        val vulkanFeature: Boolean,
        val vulkanVer: String,
        val openClSupported: Boolean,
        val isLowRam: Boolean,
        val bgRestricted: Boolean,
        val formats: List<String>,
        val screenWidthPx: Int,
        val screenHeightPx: Int,
        val densityDpi: Int,
        val refreshRateHz: Float
    )

    private data class CachedSnapshotSample(
        val capturedAtMs: Long,
        val providerKey: String,
        val caps: UniversalHardwareCapabilities
    )

    private val cachedGlProbe = AtomicReference<GlProbeResult?>(null)
    private val glWarmupStarted = AtomicBoolean(false)
    private val cachedStatic = AtomicReference<StaticCapabilitiesCache?>(null)
    private val cachedInspect = AtomicReference<CachedSnapshotSample?>(null)
    private val cachedBigCoreCount = AtomicInteger(-1)
    private val trimMemoryCount = AtomicInteger(0)
    @Volatile
    private var lastTrimGeneration: Int = 0
    @Volatile
    private var appInBackground: Boolean = false

    fun recordTrimMemory(level: Int) {
        if (level >= 10) {
            trimMemoryCount.incrementAndGet()
            lastTrimGeneration++
            cachedInspect.set(null)
        }
    }

    fun setAppInBackground(inBg: Boolean) {
        appInBackground = inBg
    }

    fun isAppInBackground(): Boolean = appInBackground

    private fun readOrBuildStaticCapabilities(appCtx: Context): StaticCapabilitiesCache {
        cachedStatic.get()?.let { return it }
        val am = appCtx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val isLowRam = runCatching { am?.isLowRamDevice == true }.getOrDefault(false)
        val bgRestricted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching { am?.isBackgroundRestricted == true }.getOrDefault(false)
        } else false

        val dm: DisplayMetrics = appCtx.resources.displayMetrics
        val wm = appCtx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        @Suppress("DEPRECATION")
        val refreshRateHz = runCatching { wm?.defaultDisplay?.refreshRate ?: 60f }
            .getOrDefault(60f)
            .takeIf { it in 24f..240f } ?: 60f

        val abis = Build.SUPPORTED_ABIS?.toList().orEmpty()
        val primaryAbi = abis.firstOrNull() ?: System.getProperty("os.arch").orEmpty().ifBlank { "arm64-v8a" }
        val cpuModel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Build.SOC_MODEL.takeIf { it != Build.UNKNOWN && it.isNotBlank() } ?: Build.HARDWARE
        } else {
            Build.HARDWARE
        }.orEmpty().ifBlank { "Android CPU ($primaryAbi)" }

        val pkgMgr = appCtx.packageManager
        val hasOpenGl3 = runCatching {
            val reqGl = pkgMgr?.systemAvailableFeatures?.firstOrNull { it.name == null }?.reqGlEsVersion ?: 0x20000
            "${(reqGl shr 16)}.${reqGl and 0xFFFF}"
        }.getOrDefault("2.0")

        val vulkanFeature = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            runCatching {
                pkgMgr?.hasSystemFeature(PackageManager.FEATURE_VULKAN_HARDWARE_LEVEL) == true
            }.getOrDefault(false)
        } else false

        val vulkanVer = if (vulkanFeature && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            runCatching {
                val verFeat = pkgMgr?.systemAvailableFeatures
                    ?.firstOrNull { it.name == PackageManager.FEATURE_VULKAN_HARDWARE_VERSION }
                val raw = verFeat?.version ?: 0
                if (raw > 0) "${raw shr 22}.${(raw shr 12) and 0x3FF}.${raw and 0xFFF}" else "1.0+"
            }.getOrDefault("1.0+")
        } else ""

        val formats = buildList {
            add("PNG")
            add("JPEG")
            add("WEBP")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) add("HEIF")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) add("AVIF")
        }

        val built = StaticCapabilitiesCache(
            primaryAbi = primaryAbi,
            cpuModel = cpuModel,
            cpuCores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1),
            cpuFeatures = probeCpuFeaturesSafe(primaryAbi),
            hasOpenGl3 = hasOpenGl3,
            vulkanFeature = vulkanFeature,
            vulkanVer = vulkanVer,
            openClSupported = File("/system/vendor/lib64/libOpenCL.so").exists() ||
                File("/system/vendor/lib/libOpenCL.so").exists(),
            isLowRam = isLowRam,
            bgRestricted = bgRestricted,
            formats = formats,
            screenWidthPx = dm.widthPixels.coerceAtLeast(320),
            screenHeightPx = dm.heightPixels.coerceAtLeast(480),
            densityDpi = dm.densityDpi.coerceAtLeast(120),
            refreshRateHz = refreshRateHz
        )
        cachedStatic.compareAndSet(null, built)
        return cachedStatic.get() ?: built
    }

    private fun resolveGlProbeNonBlocking(): GlProbeResult? {
        cachedGlProbe.get()?.let { return it }
        val isMain = runCatching { Looper.myLooper() == Looper.getMainLooper() }.getOrDefault(false)
        if (isMain) {
            if (glWarmupStarted.compareAndSet(false, true)) {
                val t = Thread({
                    probeOpenGlSafe()?.let { result ->
                        cachedGlProbe.compareAndSet(null, result)
                        cachedInspect.set(null)
                    }
                }, "kotatsu-gl-probe")
                t.isDaemon = true
                t.start()
            }
            return null
        }
        return probeOpenGlSafe()?.also { cachedGlProbe.compareAndSet(null, it) }
    }

    fun inspect(
        context: Context,
        onnxProviders: List<String> = emptyList(),
        forceRefresh: Boolean = false
    ): UniversalHardwareCapabilities {
        val providerKey = onnxProviders.joinToString(",")
        val now = System.currentTimeMillis()
        if (!forceRefresh) {
            cachedInspect.get()?.let { cached ->
                if (now - cached.capturedAtMs < 1500L && cached.providerKey == providerKey) {
                    return cached.caps
                }
            }
        }

        val appCtx = context.applicationContext ?: context
        val staticCaps = readOrBuildStaticCapabilities(appCtx)
        val am = appCtx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val mi = ActivityManager.MemoryInfo()
        runCatching { am?.getMemoryInfo(mi) }
        val totalRamMb = (mi.totalMem / (1024L * 1024L)).coerceAtLeast(512L)
        val availRamMb = (mi.availMem / (1024L * 1024L)).coerceAtLeast(64L)

        val statFs = runCatching { StatFs(appCtx.filesDir.absolutePath) }.getOrNull()
        val totalStorageMb = statFs?.let { (it.totalBytes / (1024L * 1024L)).coerceAtLeast(1L) } ?: 8192L
        val availStorageMb = statFs?.let { (it.availableBytes / (1024L * 1024L)).coerceAtLeast(0L) } ?: 1024L

        val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val powerSave = runCatching { pm?.isPowerSaveMode == true }.getOrDefault(false)
        val thermalState = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            when (runCatching { pm?.currentThermalStatus ?: PowerManager.THERMAL_STATUS_NONE }.getOrDefault(0)) {
                PowerManager.THERMAL_STATUS_NONE -> ThermalState.NOMINAL
                PowerManager.THERMAL_STATUS_LIGHT -> ThermalState.LIGHT
                PowerManager.THERMAL_STATUS_MODERATE -> ThermalState.MODERATE
                PowerManager.THERMAL_STATUS_SEVERE -> ThermalState.SEVERE
                PowerManager.THERMAL_STATUS_CRITICAL,
                PowerManager.THERMAL_STATUS_EMERGENCY -> ThermalState.CRITICAL
                else -> ThermalState.UNKNOWN
            }
        } else {
            ThermalState.UNKNOWN
        }

        val bm = appCtx.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val batteryPct = runCatching {
            bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)?.takeIf { it in 0..100 }
        }.getOrNull() ?: 100
        val isCharging = runCatching { bm?.isCharging == true }.getOrDefault(false)

        val glProbe = resolveGlProbeNonBlocking()
        val gpuRenderer = glProbe?.renderer?.takeIf { it.isNotBlank() }
            ?: glProbe?.vendor?.takeIf { it.isNotBlank() }
            ?: "Android GPU"
        val gpuVendor = CapabilityProfileClassifier.inferGpuVendor("${glProbe?.vendor.orEmpty()} $gpuRenderer")

        val caps = UniversalHardwareCapabilities(
            platform = DevicePlatform.ANDROID,
            cpuModel = staticCaps.cpuModel,
            cpuArchitecture = staticCaps.primaryAbi,
            cpuCores = staticCaps.cpuCores,
            cpuThreads = staticCaps.cpuCores,
            cpuFeatures = staticCaps.cpuFeatures,
            totalRamMb = totalRamMb,
            availableRamMb = availRamMb,
            totalStorageMb = totalStorageMb,
            availableStorageMb = availStorageMb,
            osVersionName = "Android ${Build.VERSION.RELEASE ?: Build.VERSION.SDK_INT}",
            apiLevel = Build.VERSION.SDK_INT,
            screenWidthPx = staticCaps.screenWidthPx,
            screenHeightPx = staticCaps.screenHeightPx,
            densityDpi = staticCaps.densityDpi,
            refreshRateHz = staticCaps.refreshRateHz,
            gpuVendor = gpuVendor,
            gpuName = gpuRenderer,
            gpuVramMb = 0L,
            openGlEsVersion = glProbe?.glVersion?.takeIf { it.isNotBlank() } ?: staticCaps.hasOpenGl3,
            vulkanSupported = staticCaps.vulkanFeature,
            vulkanVersion = staticCaps.vulkanVer,
            nnapiSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1 && !staticCaps.isLowRam,
            directMlSupported = false,
            cudaSupported = false,
            openClSupported = staticCaps.openClSupported,
            hardwareAccelerationAvailable = gpuVendor != GpuVendor.SOFTWARE_CPU,
            onnxProviders = onnxProviders,
            thermalState = thermalState,
            batteryPercent = batteryPct,
            isCharging = isCharging,
            isPowerSaveMode = powerSave,
            isBackgroundRestricted = staticCaps.bgRestricted,
            isLowRamDevice = staticCaps.isLowRam,
            supportedImageFormats = staticCaps.formats
        )
        cachedInspect.set(CachedSnapshotSample(now, providerKey, caps))
        return caps
    }

    fun buildExecutionPlan(
        context: Context,
        settings: AndroidSettings,
        onnxProviders: List<String> = emptyList()
    ): AdaptiveExecutionPlan {
        val caps = inspect(context, onnxProviders)
        val override = settings.capabilityProfileOverride.takeUnless { it.equals("AUTO", true) }
            ?: settings.aiPerformanceProfileName.takeUnless { it.isBlank() }
        val pressure = RuntimePressureSignals(
            availableRamMb = caps.availableRamMb,
            totalRamMb = caps.totalRamMb,
            freeStorageMb = caps.availableStorageMb,
            thermalState = caps.thermalState,
            batteryPercent = caps.batteryPercent,
            isCharging = caps.isCharging,
            isPowerSaveMode = caps.isPowerSaveMode,
            isAppInBackground = appInBackground,
            lowMemoryTrimCount = trimMemoryCount.get()
        )
        return AdaptivePerformanceEngine.buildExecutionPlan(
            caps = caps,
            pressure = pressure,
            profileOverride = override,
            preferGpuAcceleration = settings.executionPref != AndroidExecutionPreference.CPU_ONLY.name,
            requestedColorLongSide = (settings.colorLongSide * settings.colorizeQualityScale).toInt().coerceIn(320, 768)
        )
    }

    private fun probeCpuFeaturesSafe(primaryAbi: String): List<String> = runCatching {
        val cpuInfo = File("/proc/cpuinfo")
        if (!cpuInfo.exists() || !cpuInfo.canRead()) {
            return@runCatching if (primaryAbi.contains("arm64")) listOf("NEON", "ASIMD", "64-BIT") else emptyList()
        }
        val text = cpuInfo.bufferedReader().use { r ->
            buildString {
                repeat(40) {
                    val line = r.readLine() ?: return@buildString
                    append(line).append('\n')
                }
            }
        }.lowercase()
        buildList {
            if ("neon" in text || "asimd" in text || primaryAbi.contains("arm64")) add("NEON/ASIMD")
            if ("fphp" in text || "asimdhp" in text) add("FP16")
            if ("asimddp" in text || "dotprod" in text) add("DOTPROD")
            if ("avx2" in text) add("AVX2")
            if ("sse4_2" in text) add("SSE4.2")
        }.distinct()
    }.getOrDefault(emptyList())

    private fun probeOpenGlSafe(): GlProbeResult? = runCatching {
        val dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (dpy == EGL14.EGL_NO_DISPLAY) return@runCatching null
        val vers = IntArray(2)
        if (!EGL14.eglInitialize(dpy, vers, 0, vers, 1)) return@runCatching null
        val cfgAttribs = intArrayOf(
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_NONE
        )
        val cfgs = arrayOfNulls<EGLConfig>(1)
        val numCfg = IntArray(1)
        if (!EGL14.eglChooseConfig(dpy, cfgAttribs, 0, cfgs, 0, 1, numCfg, 0) || numCfg[0] <= 0) {
            EGL14.eglTerminate(dpy)
            return@runCatching null
        }
        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        val ctx = EGL14.eglCreateContext(dpy, cfgs[0], EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
        val surfAttribs = intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE)
        val surf = EGL14.eglCreatePbufferSurface(dpy, cfgs[0], surfAttribs, 0)
        try {
            if (ctx != EGL14.EGL_NO_CONTEXT && surf != EGL14.EGL_NO_SURFACE &&
                EGL14.eglMakeCurrent(dpy, surf, surf, ctx)
            ) {
                val vendor = GLES20.glGetString(GLES20.GL_VENDOR).orEmpty()
                val renderer = GLES20.glGetString(GLES20.GL_RENDERER).orEmpty()
                val version = GLES20.glGetString(GLES20.GL_VERSION).orEmpty()
                GlProbeResult(vendor, renderer, version)
            } else null
        } finally {
            EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (surf != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(dpy, surf)
            if (ctx != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(dpy, ctx)
            EGL14.eglTerminate(dpy)
        }
    }.getOrNull()

    data class MobileLiveUsageSample(
        val cpuClockPercent: Int = -1,
        val cpuAvgFreqMhz: Int = -1,
        val appCpuPercent: Int = -1,
        val appHeapUsedMb: Long = 0L,
        val appHeapMaxMb: Long = 0L
    )

    @Volatile
    private var prevProcCpuMs: Long = -1L
    @Volatile
    private var prevWallMs: Long = -1L

    fun sampleMobileLiveUsage(): MobileLiveUsageSample {
        var coreCount = 0
        var ratioSum = 0.0
        var mhzSum = 0L
        val cores = Runtime.getRuntime().availableProcessors().coerceIn(1, 32)
        for (i in 0 until cores) {
            val curKhz = readLongSysFile("/sys/devices/system/cpu/cpu$i/cpufreq/scaling_cur_freq") ?: continue
            val maxKhz = readLongSysFile("/sys/devices/system/cpu/cpu$i/cpufreq/cpuinfo_max_freq")?.takeIf { it > 0L }
                ?: readLongSysFile("/sys/devices/system/cpu/cpu$i/cpufreq/scaling_max_freq")?.takeIf { it > 0L }
                ?: 2_000_000L
            coreCount++
            ratioSum += (curKhz.toDouble() / maxKhz.toDouble()).coerceIn(0.05, 1.0)
            mhzSum += curKhz / 1000L
        }
        val cpuClockPct = if (coreCount > 0) ((ratioSum / coreCount) * 100.0).toInt().coerceIn(1, 100) else -1
        val avgMhz = if (coreCount > 0) (mhzSum / coreCount).toInt() else -1

        val nowWall = System.currentTimeMillis()
        val nowCpu = runCatching { android.os.Process.getElapsedCpuTime() }.getOrDefault(-1L)
        var appCpuPct = -1
        if (nowCpu >= 0L && prevProcCpuMs >= 0L && prevWallMs > 0L) {
            val dWall = (nowWall - prevWallMs).coerceAtLeast(100L)
            val dCpu = (nowCpu - prevProcCpuMs).coerceAtLeast(0L)
            appCpuPct = ((dCpu.toDouble() / (dWall * cores).toDouble()) * 100.0).toInt().coerceIn(0, 100)
        }
        prevProcCpuMs = nowCpu
        prevWallMs = nowWall

        val rt = Runtime.getRuntime()
        val usedHeap = ((rt.totalMemory() - rt.freeMemory()).coerceAtLeast(0L)) / (1024L * 1024L)
        val maxHeap = (rt.maxMemory().takeIf { it > 0L && it != Long.MAX_VALUE } ?: rt.totalMemory()) / (1024L * 1024L)

        return MobileLiveUsageSample(
            cpuClockPercent = cpuClockPct,
            cpuAvgFreqMhz = avgMhz,
            appCpuPercent = appCpuPct,
            appHeapUsedMb = usedHeap,
            appHeapMaxMb = maxHeap
        )
    }

    /**
     * Detects the count of high-frequency (big/prime) CPU cores via Linux cpufreq sysfs.
     * On asymmetric 2+6 big.LITTLE SoCs, running ONNX thread pools on big cores avoids
     * cross-cluster barrier stalls on little efficiency cores.
     */
    fun detectBigCoreCount(): Int {
        val existing = cachedBigCoreCount.get()
        if (existing > 0) return existing
        val total = Runtime.getRuntime().availableProcessors().coerceIn(1, 32)
        val freqs = LongArray(total) { i ->
            readLongSysFile("/sys/devices/system/cpu/cpu$i/cpufreq/cpuinfo_max_freq")
                ?: readLongSysFile("/sys/devices/system/cpu/cpu$i/cpufreq/scaling_max_freq")
                ?: 0L
        }
        val positive = freqs.filter { it > 0L }
        val maxKhz = positive.maxOrNull() ?: 0L
        val computed = if (maxKhz > 0L && positive.size >= 2) {
            // Keep performance-capable clusters within 82% of peak clock (on e.g. Helio G99
            // 2x 2.20GHz + 6x 2.00GHz, 4 threads across 2+2 vastly outperforms 2 threads; on
            // ultra-asymmetric SoCs with slow 1.4GHz LITTLE cores, 82% isolates the big cluster).
            val threshold = (maxKhz * 82L) / 100L
            freqs.count { it >= threshold }.coerceIn(2.coerceAtMost(total), total)
        } else {
            total
        }
        cachedBigCoreCount.compareAndSet(-1, computed)
        return cachedBigCoreCount.get().takeIf { it > 0 } ?: computed
    }

    fun effectiveInferenceThreads(requestedThreads: Int): Int {
        val bigCores = detectBigCoreCount()
        val req = requestedThreads.coerceIn(1, 8)
        return if (bigCores in 2..3 && Runtime.getRuntime().availableProcessors() >= 6) {
            minOf(req, bigCores)
        } else {
            req
        }
    }

    fun liveAvailableRamMb(context: Context): Long {
        val appCtx = context.applicationContext ?: context
        val am = appCtx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return 1024L
        val mi = ActivityManager.MemoryInfo()
        return runCatching {
            am.getMemoryInfo(mi)
            (mi.availMem / (1024L * 1024L)).coerceAtLeast(64L)
        }.getOrDefault(1024L)
    }

    private fun readLongSysFile(path: String): Long? = runCatching {
        val f = File(path)
        if (f.exists() && f.canRead()) f.readText().trim().toLongOrNull() else null
    }.getOrNull()
}
