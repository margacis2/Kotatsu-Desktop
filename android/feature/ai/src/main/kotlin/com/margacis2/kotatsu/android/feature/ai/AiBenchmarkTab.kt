package com.margacis2.kotatsu.android.feature.ai

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.StatFs
import android.view.WindowManager
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.margacis2.kotatsu.android.core.ai.*
import com.margacis2.kotatsu.android.core.common.*
import com.margacis2.kotatsu.android.core.database.KotatsuAndroidDatabase
import com.margacis2.kotatsu.android.core.design.*
import com.margacis2.kotatsu.android.core.reader.ReaderPageSource
import com.margacis2.kotatsu.android.core.sync.TransferManager
import com.margacis2.kotatsu.companion.core.PcAiCapabilitiesDto
import com.margacis2.kotatsu.companion.core.colorization.SharedColorizationCatalog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Serializable
private data class BenchmarkHistoryRecord(
    val id: String,
    val timestampMs: Long,
    val mangaTitle: String,
    val pageLabel: String,
    val usageCategory: String,
    val modelLabel: String,
    val targetDevice: String,
    val executionProvider: String,
    val inferenceMs: Long,
    val totalWallMs: Long
)

private val benchmarkJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }
private val benchmarkHistoryLock = Any()
private const val BENCHMARK_HISTORY_FILE = "ai_benchmark_history.json"
private const val BENCHMARK_HISTORY_BAK = "ai_benchmark_history.json.bak"
private const val BENCHMARK_HISTORY_MAX = 500

private data class DeviceBenchmarkSnapshot(
    val deviceModel: String,
    val osVersion: String,
    val abiInfo: String,
    val cpuCores: Int,
    val cpuFreqMhz: String,
    val ramSummary: String,
    val heapSummary: String,
    val displaySummary: String,
    val storageSummary: String,
    val batterySummary: String,
    val thermalSummary: String,
    val accelSummary: String
)

private fun readDeviceBenchmarkSnapshot(context: Context): DeviceBenchmarkSnapshot {
    val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
    val memInfo = ActivityManager.MemoryInfo()
    runCatching { am?.getMemoryInfo(memInfo) }
    val totalRamMb = memInfo.totalMem / (1024L * 1024L)
    val availRamMb = memInfo.availMem / (1024L * 1024L)
    val lowMemFlag = if (memInfo.lowMemory) " • LOW MEM" else ""
    val rt = Runtime.getRuntime()
    val heapUsedMb = (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L)
    val heapMaxMb = rt.maxMemory() / (1024L * 1024L)

    val cpuCores = rt.availableProcessors()
    val curFreq = runCatching {
        File("/sys/devices/system/cpu/cpu0/cpufreq/scaling_cur_freq").readText().trim().toLong() / 1000L
    }.getOrNull()
    val maxFreq = runCatching {
        File("/sys/devices/system/cpu/cpu0/cpufreq/cpuinfo_max_freq").readText().trim().toLong() / 1000L
    }.getOrNull()
    val freqLabel = when {
        curFreq != null && maxFreq != null -> "${curFreq} / ${maxFreq} MHz"
        maxFreq != null -> "Max ${maxFreq} MHz"
        curFreq != null -> "${curFreq} MHz"
        else -> "N/A"
    }

    val dm = context.resources.displayMetrics
    @Suppress("DEPRECATION")
    val refreshHz = runCatching {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        wm?.defaultDisplay?.refreshRate ?: 60f
    }.getOrDefault(60f)

    val stat = runCatching { StatFs(context.filesDir.absolutePath) }.getOrNull()
    val freeGb = stat?.let { it.availableBytes / (1024.0 * 1024.0 * 1024.0) } ?: 0.0
    val totalGb = stat?.let { it.totalBytes / (1024.0 * 1024.0 * 1024.0) } ?: 0.0

    val batIntent = runCatching {
        context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
    }.getOrNull()
    val level = batIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
    val scale = batIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
    val pct = if (level >= 0 && scale > 0) (level * 100) / scale else -1
    val status = batIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
    val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
    val tempC = (batIntent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10.0

    val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
    val powerSave = pm?.isPowerSaveMode == true
    val thermal = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && pm != null) {
        when (pm.currentThermalStatus) {
            PowerManager.THERMAL_STATUS_NONE -> "Nominal"
            PowerManager.THERMAL_STATUS_LIGHT -> "Light"
            PowerManager.THERMAL_STATUS_MODERATE -> "Moderate"
            PowerManager.THERMAL_STATUS_SEVERE -> "Severe (Throttling)"
            PowerManager.THERMAL_STATUS_CRITICAL -> "Critical"
            PowerManager.THERMAL_STATUS_EMERGENCY -> "Emergency"
            PowerManager.THERMAL_STATUS_SHUTDOWN -> "Shutdown"
            else -> "Unknown"
        }
    } else "N/A (< API 29)"

    val hasVulkan = context.packageManager.hasSystemFeature(PackageManager.FEATURE_VULKAN_HARDWARE_LEVEL)
    val glVer = am?.deviceConfigurationInfo?.glEsVersion ?: "N/A"
    val hasNnapi = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1

    return DeviceBenchmarkSnapshot(
        deviceModel = "${Build.MANUFACTURER.replaceFirstChar { it.uppercase() }} ${Build.MODEL}",
        osVersion = "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
        abiInfo = Build.SUPPORTED_ABIS.joinToString(", "),
        cpuCores = cpuCores,
        cpuFreqMhz = freqLabel,
        ramSummary = "${availRamMb} MB free / ${totalRamMb} MB total$lowMemFlag",
        heapSummary = "${heapUsedMb} MB / ${heapMaxMb} MB JVM heap",
        displaySummary = "${dm.widthPixels}x${dm.heightPixels} @ ${dm.densityDpi}dpi • ${"%.0f".format(refreshHz)} Hz",
        storageSummary = "${"%.1f".format(freeGb)} GB free / ${"%.1f".format(totalGb)} GB total",
        batterySummary = (if (pct >= 0) "$pct%" else "N/A") +
            (if (charging) " (Charging)" else " (Battery)") +
            " • ${"%.1f".format(tempC)}°C" +
            (if (powerSave) " • Power Save" else ""),
        thermalSummary = thermal,
        accelSummary = "Vulkan: ${if (hasVulkan) "Yes" else "No"} • GL ES $glVer • NNAPI: ${if (hasNnapi) "Available" else "No"}"
    )
}

private fun formatBenchmarkTimestamp(ms: Long): String = runCatching {
    SimpleDateFormat("MMM d, HH:mm:ss", Locale.getDefault()).format(Date(ms))
}.getOrDefault(ms.toString())

private fun loadBenchmarkHistory(filesDir: File): List<BenchmarkHistoryRecord> = synchronized(benchmarkHistoryLock) {
    val primary = File(filesDir, BENCHMARK_HISTORY_FILE)
    val backup = File(filesDir, BENCHMARK_HISTORY_BAK)
    val tryDecode: (File) -> List<BenchmarkHistoryRecord>? = { file ->
        runCatching {
            if (!file.exists() || file.length() == 0L) return@runCatching null
            benchmarkJson.decodeFromString<List<BenchmarkHistoryRecord>>(file.readText(Charsets.UTF_8))
        }.getOrNull()
    }
    tryDecode(primary) ?: tryDecode(backup) ?: emptyList()
}

private fun saveBenchmarkHistory(filesDir: File, list: List<BenchmarkHistoryRecord>) = synchronized(benchmarkHistoryLock) {
    runCatching {
        val trimmed = list.take(BENCHMARK_HISTORY_MAX)
        val jsonText = benchmarkJson.encodeToString(trimmed)
        val primary = File(filesDir, BENCHMARK_HISTORY_FILE)
        val backup = File(filesDir, BENCHMARK_HISTORY_BAK)
        val tmp = File(filesDir, "$BENCHMARK_HISTORY_FILE.tmp")
        tmp.writeText(jsonText, Charsets.UTF_8)
        if (primary.exists() && primary.length() > 0L && trimmed.isNotEmpty()) {
            runCatching { primary.copyTo(backup, overwrite = true) }
        }
        if (primary.exists()) primary.delete()
        if (!tmp.renameTo(primary)) {
            primary.writeText(jsonText, Charsets.UTF_8)
            tmp.delete()
        }
        if (trimmed.isEmpty() && backup.exists()) {
            backup.delete()
        }
    }
}

private enum class BenchmarkScope(val label: String) {
    ALL("All"),
    COLORIZE("Colorize"),
    PANEL("Panel"),
    TRANSLATE("Translate")
}

@Composable
internal fun AiBenchmarkTab(
    db: KotatsuAndroidDatabase,
    colorManager: AndroidColorizationManager,
    panelDetector: AndroidPanelDetector,
    translationManager: MangaTranslationManager,
    transferManager: TransferManager? = null,
    activePageSource: ReaderPageSource?,
    selectedPair: Pair<AndroidMangaEntity, AndroidChapterEntity>?,
    sampleChapters: List<AndroidChapterEntity> = emptyList(),
    mangaList: List<AndroidMangaEntity> = emptyList(),
    onSelectChapter: ((Long) -> Unit)? = null,
    pageIndex: Int,
    pageCount: Int,
    onPageIndexChange: (Int) -> Unit
) {
    val scope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current
    val settings by db.settings.collectAsState()
    val pairedPcs by db.pairedPcs.collectAsState()
    val modelStates by colorManager.modelStates.collectAsState()
    val panelStatuses by panelDetector.modelManager.statuses.collectAsState()

    val activePc = pairedPcs.firstOrNull { it.isActive }
    var pcCap by remember { mutableStateOf<PcAiCapabilitiesDto?>(null) }
    LaunchedEffect(activePc?.pcId, transferManager) {
        if (activePc == null || transferManager == null) {
            pcCap = null
            return@LaunchedEffect
        }
        withContext(Dispatchers.IO) {
            transferManager.api.fetchPcAiCapabilities(activePc).onSuccess { pcCap = it }
        }
    }

    val context = LocalContext.current
    var benchScope by remember { mutableStateOf(BenchmarkScope.ALL) }
    var includePc by remember(activePc?.pcId) { mutableStateOf(activePc != null) }
    var matchSameModelOnly by remember { mutableStateOf(true) }
    var isRunning by remember { mutableStateOf(false) }
    var benchJob by remember { mutableStateOf<Job?>(null) }
    var statusText by remember { mutableStateOf<String?>(null) }
    var mangaSearchQuery by remember { mutableStateOf("") }
    var showClearHistoryDialog by remember { mutableStateOf(false) }
    var deviceSnapshot by remember { mutableStateOf(readDeviceBenchmarkSnapshot(context)) }
    var results by remember { mutableStateOf<List<FairAiBenchmarkSample>>(emptyList()) }
    var skippedNotes by remember { mutableStateOf<List<String>>(emptyList()) }
    var selectedSampleKey by remember { mutableStateOf<String?>(null) }
    var chartMetricUseTotalWall by remember { mutableStateOf(true) }
    var historyRecords by remember { mutableStateOf<List<BenchmarkHistoryRecord>>(emptyList()) }

    LaunchedEffect(Unit) {
        historyRecords = withContext(Dispatchers.IO) { loadBenchmarkHistory(context.filesDir) }
        deviceSnapshot = withContext(Dispatchers.IO) { readDeviceBenchmarkSnapshot(context) }
    }

    fun startFairBenchmark() {
        val src = activePageSource ?: return
        val pair = selectedPair ?: return
        if (isRunning) return
        benchJob?.cancel()
        benchJob = scope.launch {
            isRunning = true
            results = emptyList()
            skippedNotes = emptyList()
            selectedSampleKey = null
            val notes = mutableListOf<String>()
            val collected = mutableListOf<FairAiBenchmarkSample>()
            try {
                statusText = "Loading single source page ${pageIndex + 1}..."
                val (pageBytes, sha) = src.loadPageBytesWithHash(pageIndex)
                val pageKey = src.pageStableKey(pageIndex)

                // 1. Colorization Benchmark (Match identical model on Phone & PC whenever available)
                if (benchScope == BenchmarkScope.ALL || benchScope == BenchmarkScope.COLORIZE) {
                    val freshPcCap = if (includePc && activePc != null) {
                        withContext(Dispatchers.IO) {
                            transferManager?.api?.fetchPcAiCapabilities(activePc)?.getOrNull()
                        } ?: pcCap
                    } else null
                    if (freshPcCap != null) pcCap = freshPcCap

                    val installedPhoneColor = colorManager.availableModels.filter {
                        colorManager.isModelInstalledOnPhone(it.id)
                    }
                    val pcInstalledIds = freshPcCap?.installedColorModels.orEmpty().toSet()
                    val matchedModels = if (includePc && activePc != null) {
                        installedPhoneColor.filter { it.id in pcInstalledIds }
                    } else emptyList()

                    if (installedPhoneColor.isEmpty() && (!includePc || pcInstalledIds.isEmpty())) {
                        notes.add("Colorize: No local or PC colorization models downloaded — skipped.")
                    } else if (includePc && activePc != null) {
                        if (matchedModels.isNotEmpty()) {
                            for (spec in matchedModels) {
                                statusText = "Benchmarking matched '${spec.name}' on Phone..."
                                colorManager.benchmarkColorModel(
                                    mangaId = pair.first.mangaId,
                                    chapter = pair.second,
                                    pageIndex = pageIndex,
                                    pageKey = pageKey,
                                    imageBytes = pageBytes,
                                    contentSha256 = sha,
                                    modelId = spec.id,
                                    onPc = false
                                ).onSuccess { sample ->
                                    collected.add(sample)
                                    results = collected.toList()
                                }.onFailure { err ->
                                    notes.add("${spec.name} (Phone): ${err.message}")
                                }

                                statusText = "Benchmarking matched '${spec.name}' on PC (${activePc.pcName})..."
                                colorManager.benchmarkColorModel(
                                    mangaId = pair.first.mangaId,
                                    chapter = pair.second,
                                    pageIndex = pageIndex,
                                    pageKey = pageKey,
                                    imageBytes = pageBytes,
                                    contentSha256 = sha,
                                    modelId = spec.id,
                                    onPc = true
                                ).onSuccess { sample ->
                                    collected.add(sample)
                                    results = collected.toList()
                                }.onFailure { err ->
                                    notes.add("${spec.name} (${activePc.pcName}): ${err.message}")
                                }
                            }
                            val phoneOnly = installedPhoneColor.filter { it.id !in pcInstalledIds }
                            if (phoneOnly.isNotEmpty()) {
                                if (matchSameModelOnly) {
                                    notes.add(
                                        "Skipped Phone-only (${phoneOnly.joinToString { it.name }}) so PC & Phone compare identical models. Install them on ${activePc.pcName} or toggle off 'Match Same Model'."
                                    )
                                } else {
                                    for (spec in phoneOnly) {
                                        statusText = "Benchmarking ${spec.name} (Phone only)..."
                                        colorManager.benchmarkColorModel(
                                            mangaId = pair.first.mangaId,
                                            chapter = pair.second,
                                            pageIndex = pageIndex,
                                            pageKey = pageKey,
                                            imageBytes = pageBytes,
                                            contentSha256 = sha,
                                            modelId = spec.id,
                                            onPc = false
                                        ).onSuccess { sample ->
                                            collected.add(sample.copy(detailNote = "${sample.detailNote} • Phone-only model"))
                                            results = collected.toList()
                                        }
                                    }
                                }
                            }
                        } else {
                            // Zero overlapping models installed on both Phone and PC
                            for (spec in installedPhoneColor) {
                                statusText = "Benchmarking ${spec.name} on Phone..."
                                colorManager.benchmarkColorModel(
                                    mangaId = pair.first.mangaId,
                                    chapter = pair.second,
                                    pageIndex = pageIndex,
                                    pageKey = pageKey,
                                    imageBytes = pageBytes,
                                    contentSha256 = sha,
                                    modelId = spec.id,
                                    onPc = false
                                ).onSuccess { sample ->
                                    collected.add(sample.copy(detailNote = "${sample.detailNote} • Not installed on PC"))
                                    results = collected.toList()
                                }.onFailure { err ->
                                    notes.add("${spec.name} (Phone): ${err.message}")
                                }
                            }
                            val pcAvailableNames = pcInstalledIds.joinToString { SharedColorizationCatalog.getSpec(it).name }
                            val phoneAvailableNames = installedPhoneColor.joinToString { it.name }
                            if (matchSameModelOnly) {
                                notes.add(
                                    "Skipped PC colorization benchmark to avoid unfair mismatch: Phone has [$phoneAvailableNames] while ${activePc.pcName} has [$pcAvailableNames]. Download the same model on both (or disable 'Match Same Model Only')."
                                )
                            } else {
                                val fallbackPcId = freshPcCap?.activeColorModelId?.takeIf { it in pcInstalledIds }
                                    ?: pcInstalledIds.firstOrNull()
                                    ?: settings.activeColorModelId.ifBlank { colorManager.availableModels.first().id }
                                val pcSpec = SharedColorizationCatalog.getSpec(fallbackPcId)
                                statusText = "Benchmarking ${pcSpec.name} on PC (${activePc.pcName})..."
                                colorManager.benchmarkColorModel(
                                    mangaId = pair.first.mangaId,
                                    chapter = pair.second,
                                    pageIndex = pageIndex,
                                    pageKey = pageKey,
                                    imageBytes = pageBytes,
                                    contentSha256 = sha,
                                    modelId = fallbackPcId,
                                    onPc = true
                                ).onSuccess { sample ->
                                    collected.add(sample.copy(detailNote = "${sample.detailNote} • Differs from Phone model"))
                                    results = collected.toList()
                                }.onFailure { err ->
                                    notes.add("Colorize (${activePc.pcName}): ${err.message}")
                                }
                            }
                        }
                    } else {
                        for (spec in installedPhoneColor) {
                            statusText = "Benchmarking ${spec.name} on Phone..."
                            colorManager.benchmarkColorModel(
                                mangaId = pair.first.mangaId,
                                chapter = pair.second,
                                pageIndex = pageIndex,
                                pageKey = pageKey,
                                imageBytes = pageBytes,
                                contentSha256 = sha,
                                modelId = spec.id,
                                onPc = false
                            ).onSuccess { sample ->
                                collected.add(sample)
                                results = collected.toList()
                            }.onFailure { err ->
                                notes.add("${spec.name} (Phone): ${err.message}")
                            }
                        }
                    }
                }

                // 2. Panel Detection Benchmark (Phone installed models)
                if (benchScope == BenchmarkScope.ALL || benchScope == BenchmarkScope.PANEL) {
                    val installedPanels = AndroidPanelModelVariant.entries.filter {
                        panelDetector.modelManager.isInstalled(it)
                    }
                    if (installedPanels.isEmpty()) {
                        notes.add("Panel (Phone): No local panel detector installed — skipped.")
                    } else {
                        val bmp = BitmapFactory.decodeByteArray(pageBytes, 0, pageBytes.size)
                        if (bmp != null) {
                            try {
                                for (variant in installedPanels) {
                                    statusText = "Benchmarking ${variant.displayName}..."
                                    val t0 = System.currentTimeMillis()
                                    val boxes = panelDetector.detectPanels(bmp, variant, isRightToLeft = true)
                                    val elapsed = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                                    collected.add(
                                        FairAiBenchmarkSample(
                                            usageCategory = "Panel",
                                            modelId = variant.id,
                                            modelLabel = "${variant.displayName} (Phone)",
                                            targetDevice = "Phone",
                                            isPcTarget = false,
                                            executionProvider = "ONNX CPU/NNAPI",
                                            inferenceMs = elapsed,
                                            totalWallMs = elapsed,
                                            resolutionLabel = "${bmp.width}x${bmp.height}",
                                            detailNote = "${boxes.size} panel(s) detected"
                                        )
                                    )
                                    results = collected.toList()
                                }
                            } finally {
                                bmp.recycle()
                            }
                        }
                    }
                }

                // 3. Translation Pipeline Benchmark (Phone + Connected PC on exact same page)
                if (benchScope == BenchmarkScope.ALL || benchScope == BenchmarkScope.TRANSLATE) {
                    val hint = LanguageScriptDetector.defaultLanguageForSource(pair.first.sourceName, pair.first.tags)
                    val dir = if (hint == "ja") AndroidReadingDirection.RTL else AndroidReadingDirection.LTR
                    val detectorReady = settings.activeTextDetectorModelId.isNotBlank() &&
                        translationManager.modelManager.isModelReady(settings.activeTextDetectorModelId)
                    if (!detectorReady) {
                        notes.add("Translate (Phone): Activate & download Text Detector + OCR models to benchmark locally.")
                    } else {
                        statusText = "Benchmarking Translation Pipeline on Phone..."
                        val t0 = System.currentTimeMillis()
                        translationManager.translatePage(
                            mangaId = pair.first.mangaId,
                            chapter = pair.second,
                            pageIndex = pageIndex,
                            pageKey = pageKey,
                            imageBytes = pageBytes,
                            contentSha256 = sha,
                            sourceLangHint = hint,
                            readingDirection = dir,
                            forceReprocess = true,
                            forceOffloadOverride = AndroidPcAiOffloadMode.PHONE_ONLY
                        ).onSuccess { st ->
                            val wall = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                            val proc = st.metadata?.processingMs?.takeIf { it > 0L } ?: wall
                            val regions = st.metadata?.regions?.size ?: 0
                            collected.add(
                                FairAiBenchmarkSample(
                                    usageCategory = "Translate",
                                    modelId = "tr_phone",
                                    modelLabel = "Full OCR+MT+Inpaint (Phone)",
                                    targetDevice = "Phone",
                                    isPcTarget = false,
                                    executionProvider = "Local ONNX Pipeline",
                                    inferenceMs = proc,
                                    totalWallMs = wall,
                                    resolutionLabel = st.metadata?.let { "${it.imageWidth}x${it.imageHeight}" } ?: "Page",
                                    detailNote = "$regions text region(s) processed"
                                )
                            )
                            results = collected.toList()
                        }.onFailure { err ->
                            notes.add("Translate (Phone): ${err.message}")
                        }
                    }

                    if (includePc && activePc != null) {
                        statusText = "Benchmarking Translation on PC (${activePc.pcName})..."
                        val t0 = System.currentTimeMillis()
                        translationManager.translatePage(
                            mangaId = pair.first.mangaId,
                            chapter = pair.second,
                            pageIndex = pageIndex,
                            pageKey = pageKey,
                            imageBytes = pageBytes,
                            contentSha256 = sha,
                            sourceLangHint = hint,
                            readingDirection = dir,
                            forceReprocess = true,
                            forceOffloadOverride = AndroidPcAiOffloadMode.PC_ONLY
                        ).onSuccess { st ->
                            val wall = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                            val proc = st.metadata?.processingMs?.takeIf { it > 0L } ?: wall
                            val regions = st.metadata?.regions?.size ?: 0
                            collected.add(
                                FairAiBenchmarkSample(
                                    usageCategory = "Translate",
                                    modelId = "tr_pc",
                                    modelLabel = "Full OCR+MT+Inpaint (${activePc.pcName})",
                                    targetDevice = activePc.pcName,
                                    isPcTarget = true,
                                    executionProvider = "PC Remote AI",
                                    inferenceMs = proc,
                                    totalWallMs = wall,
                                    resolutionLabel = st.metadata?.let { "${it.imageWidth}x${it.imageHeight}" } ?: "Page",
                                    detailNote = "$regions region(s) • PC ${proc}ms / Total ${wall}ms"
                                )
                            )
                            results = collected.toList()
                        }.onFailure { err ->
                            notes.add("Translate (${activePc.pcName}): ${err.message}")
                        }
                    }
                }

                skippedNotes = notes
                statusText = if (collected.isNotEmpty()) {
                    "Benchmark completed: ${collected.size} real timed run(s) on page ${pageIndex + 1}."
                } else {
                    "No models were ready to benchmark. Install models or connect PC."
                }
                if (collected.isNotEmpty()) {
                    selectedSampleKey = "${collected.first().usageCategory}|${collected.first().modelId}|${collected.first().targetDevice}"
                    val nowTs = System.currentTimeMillis()
                    val newEntries = collected.mapIndexed { idx, s ->
                        BenchmarkHistoryRecord(
                            id = "${nowTs}_${idx}_${s.modelId}",
                            timestampMs = nowTs,
                            mangaTitle = pair.first.title,
                            pageLabel = "Page ${pageIndex + 1}",
                            usageCategory = s.usageCategory,
                            modelLabel = s.modelLabel,
                            targetDevice = s.targetDevice,
                            executionProvider = s.executionProvider,
                            inferenceMs = s.inferenceMs,
                            totalWallMs = s.totalWallMs
                        )
                    }
                    val merged = (newEntries + historyRecords)
                        .distinctBy { it.id }
                        .sortedByDescending { it.timestampMs }
                        .take(BENCHMARK_HISTORY_MAX)
                    historyRecords = merged
                    deviceSnapshot = withContext(Dispatchers.IO) {
                        saveBenchmarkHistory(context.filesDir, merged)
                        readDeviceBenchmarkSnapshot(context)
                    }
                }
            } catch (t: Throwable) {
                if (t !is CancellationException) {
                    statusText = "Benchmark error: ${t.message}"
                }
            } finally {
                isRunning = false
            }
        }
    }

    val filteredResults = remember(results, benchScope) {
        when (benchScope) {
            BenchmarkScope.ALL -> results
            BenchmarkScope.COLORIZE -> results.filter { it.usageCategory == "Colorize" }
            BenchmarkScope.PANEL -> results.filter { it.usageCategory == "Panel" }
            BenchmarkScope.TRANSLATE -> results.filter { it.usageCategory == "Translate" }
        }
    }

    val installedPhoneCount = remember(modelStates, panelStatuses) {
        colorManager.availableModels.count { modelStates[it.id] is AndroidModelDownloadState.Installed } +
            AndroidPanelModelVariant.entries.count { panelStatuses[it] is AndroidPanelModelStatus.Installed }
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val isLandscapePane = maxWidth >= 680.dp || (maxWidth > maxHeight && maxHeight < 520.dp)

        val setupCard: @Composable () -> Unit = {
            EditorialCard {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("AI Performance Benchmark", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        Text(
                            selectedPair?.let { "${it.first.title} • ${it.second.title} • Page ${pageIndex + 1}/$pageCount" }
                                ?: "Search and select a manga chapter below to benchmark",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2
                        )
                        Text(
                            "Installed Phone AI: $installedPhoneCount • PC: ${activePc?.pcName ?: "Not Connected"}",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (activePc != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    if (sampleChapters.isNotEmpty() && onSelectChapter != null) {
                        OutlinedTextField(
                            value = mangaSearchQuery,
                            onValueChange = { mangaSearchQuery = it },
                            placeholder = { Text("Search manga or chapter to benchmark...") },
                            leadingIcon = { Icon(AppIcons.Search, null, Modifier.size(18.dp)) },
                            trailingIcon = {
                                if (mangaSearchQuery.isNotBlank()) {
                                    IconButton(onClick = { mangaSearchQuery = "" }, modifier = Modifier.size(28.dp)) {
                                        Icon(AppIcons.Close, "Clear search", Modifier.size(16.dp))
                                    }
                                }
                            },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        val matchingChapters = remember(sampleChapters, mangaList, mangaSearchQuery) {
                            val q = mangaSearchQuery.trim()
                            if (q.isBlank()) {
                                sampleChapters.take(20)
                            } else {
                                sampleChapters.filter { ch ->
                                    val manga = mangaList.firstOrNull { it.mangaId == ch.mangaId }
                                    (manga?.title?.contains(q, ignoreCase = true) == true) ||
                                        (manga?.sourceName?.contains(q, ignoreCase = true) == true) ||
                                        ch.title.contains(q, ignoreCase = true)
                                }.take(30)
                            }
                        }
                        if (matchingChapters.isEmpty()) {
                            Text(
                                "No manga chapters match \"$mangaSearchQuery\".",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else {
                            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                items(matchingChapters, key = { it.chapterId }) { ch ->
                                    val mName = mangaList.firstOrNull { it.mangaId == ch.mangaId }?.title.orEmpty()
                                    val label = if (mName.isNotBlank()) "${mName.take(18)} • ${ch.title.take(12)}" else ch.title.take(24)
                                    FilterChip(
                                        selected = ch.chapterId == selectedPair?.second?.chapterId,
                                        onClick = { if (!isRunning) onSelectChapter(ch.chapterId) },
                                        label = { Text(label, maxLines = 1) }
                                    )
                                }
                            }
                        }
                    }

                    if (selectedPair != null) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            OutlinedButton(
                                enabled = !isRunning,
                                onClick = {
                                    val chId = selectedPair.second.chapterId
                                    val cur = db.settings.value
                                    db.updateSettings(cur.copy(hiddenStudioChapterIds = cur.hiddenStudioChapterIds + chId))
                                    results = emptyList()
                                    selectedSampleKey = null
                                    statusText = "Removed '${selectedPair.second.title}' from benchmark list."
                                },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                            ) {
                                Icon(AppIcons.Delete, null, Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Remove Page/Chapter", style = MaterialTheme.typography.labelSmall)
                            }
                            if (results.isNotEmpty()) {
                                OutlinedButton(
                                    enabled = !isRunning,
                                    onClick = {
                                        results = emptyList()
                                        skippedNotes = emptyList()
                                        selectedSampleKey = null
                                        statusText = "Cleared current benchmark results."
                                    },
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                                ) {
                                    Text("Clear Results", style = MaterialTheme.typography.labelSmall)
                                }
                            }
                        }
                    }

                    if (pageCount > 0) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            OutlinedButton(enabled = pageIndex > 0 && !isRunning, onClick = { onPageIndexChange(pageIndex - 1) }) { Text("Prev Page") }
                            Text("Page ${pageIndex + 1} / $pageCount", style = MaterialTheme.typography.labelLarge)
                            OutlinedButton(enabled = pageIndex < pageCount - 1 && !isRunning, onClick = { onPageIndexChange(pageIndex + 1) }) { Text("Next Page") }
                        }
                    }

                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(BenchmarkScope.entries) { sc ->
                            FilterChip(
                                selected = benchScope == sc,
                                onClick = { benchScope = sc },
                                label = { Text(sc.label) }
                            )
                        }
                    }

                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            if (activePc != null) "Compare against ${activePc.pcName} (PC)" else "Compare against PC (Connect PC first)",
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f)
                        )
                        Switch(
                            enabled = activePc != null && !isRunning,
                            checked = includePc && activePc != null,
                            onCheckedChange = { includePc = it }
                        )
                    }

                    if (includePc && activePc != null) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("Match Same Model Only (1:1 Fair)", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
                                Text(
                                    "Runs identical models on Phone & PC instead of mismatched tiers.",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Switch(
                                enabled = !isRunning,
                                checked = matchSameModelOnly,
                                onCheckedChange = { matchSameModelOnly = it }
                            )
                        }
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            enabled = activePageSource != null && selectedPair != null && !isRunning,
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                startFairBenchmark()
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(if (isRunning) "Running Benchmark..." else "Run Benchmark")
                        }
                        if (isRunning) {
                            OutlinedButton(onClick = {
                                benchJob?.cancel()
                                isRunning = false
                                statusText = "Benchmark cancelled."
                            }) { Text("Stop") }
                        }
                    }

                    AnimatedVisibility(visible = isRunning || statusText != null) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (isRunning) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                            statusText?.let {
                                Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                            }
                        }
                    }
                }
            }
        }

        val graphAndInspectorCard: @Composable () -> Unit = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                EditorialCard {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("Performance Comparison", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                                Text(
                                    if (chartMetricUseTotalWall) "Total End-to-End Latency • Fastest on top"
                                    else "Core Compute Time • Fastest on top",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            FilterChip(
                                selected = !chartMetricUseTotalWall,
                                onClick = { chartMetricUseTotalWall = !chartMetricUseTotalWall },
                                label = { Text(if (chartMetricUseTotalWall) "Total Time" else "Compute Only", maxLines = 1) }
                            )
                        }

                        if (filteredResults.isEmpty()) {
                            StatePlaceholderCard(
                                title = "No Benchmark Runs Yet",
                                subtitle = "Tap 'Run Benchmark' to measure genuine millisecond latency on this page across installed Phone models and your paired Windows PC."
                            )
                        } else {
                            val fastThemeColor = MaterialTheme.colorScheme.primary
                            val midWarnColor = Color(0xFFF59E0B)
                            val slowRedColor = Color(0xFFEF4444)
                            val gridColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)

                            fun metricValue(s: FairAiBenchmarkSample): Long =
                                if (chartMetricUseTotalWall) s.totalWallMs else s.inferenceMs

                            fun latencySeverityColor(valueMs: Long, groupMin: Long, groupMax: Long): Color {
                                // Combine absolute latency pressure + relative spread so fast outputs use system theme & heavy slow ones glow red
                                val absT = ((valueMs - 700L).toFloat() / 6500f).coerceIn(0f, 1f)
                                val relT = if (groupMax > groupMin) {
                                    ((valueMs - groupMin).toFloat() / (groupMax - groupMin).toFloat()).coerceIn(0f, 1f)
                                } else absT
                                val t = (absT * 0.55f + relT * 0.45f).coerceIn(0f, 1f)
                                return if (t < 0.5f) lerp(fastThemeColor, midWarnColor, t * 2f)
                                else lerp(midWarnColor, slowRedColor, (t - 0.5f) * 2f)
                            }

                            val groupDefs = listOf(
                                "Colorize" to "Colorization",
                                "Panel" to "Panel Detection",
                                "Translate" to "Translation Pipeline"
                            )
                            val grouped = groupDefs.mapNotNull { (catKey, catTitle) ->
                                val list = filteredResults
                                    .filter { it.usageCategory == catKey }
                                    .sortedBy { metricValue(it) }
                                if (list.isEmpty()) null else Triple(catKey, catTitle, list)
                            }

                            // Grouped Benchmark Bars (Fastest model on top within every group)
                            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                                grouped.forEach { (_, groupTitle, groupItems) ->
                                    val gMax = groupItems.maxOf { metricValue(it) }.coerceAtLeast(1L)
                                    val gMin = groupItems.minOf { metricValue(it) }
                                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                            Text(groupTitle, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = fastThemeColor)
                                            Text("${groupItems.size} run(s) • fastest first", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                        groupItems.forEachIndexed { idx, sample ->
                                            val key = "${sample.usageCategory}|${sample.modelId}|${sample.targetDevice}"
                                            val valueMs = metricValue(sample)
                                            val barColor = latencySeverityColor(valueMs, gMin, gMax)
                                            val frac by animateFloatAsState(
                                                targetValue = (valueMs.toFloat() / gMax.toFloat()).coerceIn(0.08f, 1f),
                                                animationSpec = tween(durationMillis = 480, easing = FastOutSlowInEasing),
                                                label = "bar_$key"
                                            )
                                            val isSelected = selectedSampleKey == key
                                            Surface(
                                                shape = RoundedCornerShape(10.dp),
                                                color = if (isSelected) barColor.copy(alpha = 0.14f)
                                                else MaterialTheme.colorScheme.surfaceContainerLow,
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .clickable {
                                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                        selectedSampleKey = key
                                                    }
                                            ) {
                                                Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                                        Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                                            Text(
                                                                "#${idx + 1}",
                                                                style = MaterialTheme.typography.labelSmall,
                                                                fontWeight = FontWeight.Bold,
                                                                color = barColor
                                                            )
                                                            StatusPill(
                                                                text = if (sample.isPcTarget) "PC" else "Phone",
                                                                containerColor = MaterialTheme.colorScheme.secondaryContainer,
                                                                contentColor = MaterialTheme.colorScheme.onSecondaryContainer
                                                            )
                                                            Text(
                                                                sample.modelLabel,
                                                                style = MaterialTheme.typography.labelMedium,
                                                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                                                maxLines = 1,
                                                                overflow = TextOverflow.Ellipsis
                                                            )
                                                        }
                                                        Text(
                                                            FormatUtils.formatDurationShortMs(valueMs),
                                                            style = MaterialTheme.typography.labelLarge,
                                                            fontWeight = FontWeight.Bold,
                                                            color = barColor
                                                        )
                                                    }
                                                    Canvas(
                                                        modifier = Modifier
                                                            .fillMaxWidth()
                                                            .height(14.dp)
                                                    ) {
                                                        drawLine(
                                                            color = gridColor,
                                                            start = Offset(size.width * 0.5f, 0f),
                                                            end = Offset(size.width * 0.5f, size.height),
                                                            strokeWidth = 1.5f
                                                        )
                                                        drawRoundRect(
                                                            color = gridColor.copy(alpha = 0.25f),
                                                            topLeft = Offset.Zero,
                                                            size = Size(size.width, size.height),
                                                            cornerRadius = CornerRadius(8f, 8f)
                                                        )
                                                        drawRoundRect(
                                                            color = barColor,
                                                            topLeft = Offset.Zero,
                                                            size = Size(size.width * frac, size.height),
                                                            cornerRadius = CornerRadius(8f, 8f)
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }

                            // Legend
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                                Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Box(Modifier.size(10.dp).clip(RoundedCornerShape(3.dp)).background(fastThemeColor))
                                    Text("Fast (Theme)", style = MaterialTheme.typography.labelSmall)
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Box(Modifier.size(10.dp).clip(RoundedCornerShape(3.dp)).background(midWarnColor))
                                    Text("Moderate", style = MaterialTheme.typography.labelSmall)
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Box(Modifier.size(10.dp).clip(RoundedCornerShape(3.dp)).background(slowRedColor))
                                    Text("Slow / Heavy", style = MaterialTheme.typography.labelSmall)
                                }
                            }

                            // Interactive Selected Bar Detail Card + Speedup Comparison
                            val selectedSample = filteredResults.firstOrNull {
                                "${it.usageCategory}|${it.modelId}|${it.targetDevice}" == selectedSampleKey
                            } ?: filteredResults.first()

                            val sameModelPeers = filteredResults.filter {
                                it.usageCategory == selectedSample.usageCategory &&
                                    it.isPcTarget != selectedSample.isPcTarget &&
                                    it.modelId == selectedSample.modelId
                            }
                            val peerSameCat = if (sameModelPeers.isNotEmpty()) {
                                sameModelPeers
                            } else {
                                filteredResults.filter {
                                    it.usageCategory == selectedSample.usageCategory && it.isPcTarget != selectedSample.isPcTarget
                                }
                            }
                            val isSameModelComparison = sameModelPeers.isNotEmpty()
                            val fastestPeer = peerSameCat.minByOrNull { it.totalWallMs }

                            HorizontalDivider()
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text("Selected Run Details (Tap any bar to inspect)", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
                                Text("${selectedSample.modelLabel} • ${selectedSample.executionProvider}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                                Text(
                                    "Compute: ${selectedSample.inferenceMs}ms • Total Wall: ${selectedSample.totalWallMs}ms • Size: ${selectedSample.resolutionLabel}",
                                    style = MaterialTheme.typography.labelSmall
                                )
                                Text(selectedSample.detailNote, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

                                if (fastestPeer != null) {
                                    val phoneItem = if (!selectedSample.isPcTarget) selectedSample else fastestPeer
                                    val pcItem = if (selectedSample.isPcTarget) selectedSample else fastestPeer
                                    val ratio = phoneItem.totalWallMs.toFloat() / pcItem.totalWallMs.coerceAtLeast(1L).toFloat()
                                    val compRatio = phoneItem.inferenceMs.toFloat() / pcItem.inferenceMs.coerceAtLeast(1L).toFloat()
                                    val matchTag = if (isSameModelComparison) "Same Model" else "Different Models"
                                    StatusPill(
                                        text = if (ratio >= 1f) {
                                            "$matchTag: PC ${"%.1f".format(ratio)}x faster total (${"%.1f".format(compRatio)}x compute)"
                                        } else {
                                            "$matchTag: Phone ${"%.1f".format(1f / ratio)}x faster end-to-end"
                                        },
                                        containerColor = if (isSameModelComparison) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.secondaryContainer,
                                        contentColor = if (isSameModelComparison) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSecondaryContainer
                                    )
                                }
                            }
                        }
                    }
                }

                if (skippedNotes.isNotEmpty()) {
                    EditorialCard {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("Benchmark Notes", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                            skippedNotes.forEach { n ->
                                Text("• $n", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }

                EditorialCard {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                "Device Parameters & Runtime Report",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold
                            )
                            TextButton(
                                onClick = {
                                    scope.launch {
                                        deviceSnapshot = withContext(Dispatchers.IO) { readDeviceBenchmarkSnapshot(context) }
                                    }
                                },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                            ) { Text("Refresh", style = MaterialTheme.typography.labelSmall) }
                        }
                        @Composable
                        fun specRow(label: String, value: String) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.Top
                            ) {
                                Text(
                                    label,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.width(88.dp)
                                )
                                Text(
                                    value,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Medium,
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }
                        specRow("Device", deviceSnapshot.deviceModel)
                        specRow("OS / API", deviceSnapshot.osVersion)
                        specRow("ABIs", deviceSnapshot.abiInfo)
                        specRow("CPU", "${deviceSnapshot.cpuCores} cores • ${deviceSnapshot.cpuFreqMhz}")
                        specRow("RAM", deviceSnapshot.ramSummary)
                        specRow("JVM Heap", deviceSnapshot.heapSummary)
                        specRow("Display", deviceSnapshot.displaySummary)
                        specRow("Storage", deviceSnapshot.storageSummary)
                        specRow("Battery", deviceSnapshot.batterySummary)
                        specRow("Thermal", deviceSnapshot.thermalSummary)
                        specRow("Accelerators", deviceSnapshot.accelSummary)
                    }
                }

                if (historyRecords.isNotEmpty()) {
                    EditorialCard {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    "Saved Benchmark History (${historyRecords.size})",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold
                                )
                                TextButton(
                                    onClick = { showClearHistoryDialog = true },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                                ) {
                                    Text("Clear All", color = MaterialTheme.colorScheme.error)
                                }
                            }
                            historyRecords.take(50).forEach { rec ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                                        Text(
                                            "${rec.modelLabel} (${rec.targetDevice})",
                                            style = MaterialTheme.typography.bodySmall,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            "${formatBenchmarkTimestamp(rec.timestampMs)} • ${rec.usageCategory} • ${rec.executionProvider}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.primary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            "${rec.mangaTitle} • ${rec.pageLabel} • Total ${FormatUtils.formatDurationShortMs(rec.totalWallMs)} (Compute ${FormatUtils.formatDurationShortMs(rec.inferenceMs)})",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    IconButton(
                                        onClick = {
                                            val next = historyRecords.filterNot { it.id == rec.id }
                                            historyRecords = next
                                            scope.launch(Dispatchers.IO) {
                                                saveBenchmarkHistory(context.filesDir, next)
                                            }
                                        },
                                        modifier = Modifier.size(32.dp)
                                    ) {
                                        Icon(AppIcons.Delete, "Delete History Item", modifier = Modifier.size(18.dp))
                                    }
                                }
                                HorizontalDivider()
                            }
                        }
                    }
                }
            }
        }

        if (isLandscapePane) {
            Row(
                modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                LazyColumn(
                    modifier = Modifier.weight(0.92f).fillMaxHeight(),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    item { setupCard() }
                }
                LazyColumn(
                    modifier = Modifier.weight(1.08f).fillMaxHeight(),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    item { graphAndInspectorCard() }
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                item { setupCard() }
                item { graphAndInspectorCard() }
            }
        }
    }

    if (showClearHistoryDialog) {
        AlertDialog(
            onDismissRequest = { showClearHistoryDialog = false },
            title = { Text("Clear Benchmark History?") },
            text = { Text("This will permanently remove all ${historyRecords.size} saved benchmark runs.") },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    onClick = {
                        showClearHistoryDialog = false
                        historyRecords = emptyList()
                        scope.launch(Dispatchers.IO) {
                            saveBenchmarkHistory(context.filesDir, emptyList())
                        }
                    }
                ) { Text("Clear All") }
            },
            dismissButton = {
                TextButton(onClick = { showClearHistoryDialog = false }) { Text("Cancel") }
            }
        )
    }
}

private fun FormatUtils.formatDurationShortMs(ms: Long): String = when {
    ms < 1000L -> "${ms}ms"
    else -> "${"%.2f".format(ms / 1000.0)}s"
}
