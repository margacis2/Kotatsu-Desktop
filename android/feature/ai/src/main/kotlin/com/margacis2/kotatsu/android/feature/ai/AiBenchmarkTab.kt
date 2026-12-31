package com.margacis2.kotatsu.android.feature.ai

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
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
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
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
import com.kishore.kotatsu.companion.core.PcAiCapabilitiesDto
import com.kishore.kotatsu.companion.core.colorization.SharedColorizationCatalog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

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

private fun loadBenchmarkHistory(filesDir: File): List<BenchmarkHistoryRecord> = runCatching {
    val f = File(filesDir, "ai_benchmark_history.json")
    if (!f.exists()) return emptyList()
    benchmarkJson.decodeFromString<List<BenchmarkHistoryRecord>>(f.readText(Charsets.UTF_8))
}.getOrDefault(emptyList())

private fun saveBenchmarkHistory(filesDir: File, list: List<BenchmarkHistoryRecord>) {
    runCatching {
        val f = File(filesDir, "ai_benchmark_history.json")
        f.writeText(benchmarkJson.encodeToString(list.take(100)), Charsets.UTF_8)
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
    var pageThumb by remember { mutableStateOf<Bitmap?>(null) }
    var results by remember { mutableStateOf<List<FairAiBenchmarkSample>>(emptyList()) }
    var skippedNotes by remember { mutableStateOf<List<String>>(emptyList()) }
    var selectedSampleKey by remember { mutableStateOf<String?>(null) }
    var chartMetricUseTotalWall by remember { mutableStateOf(true) }
    var historyRecords by remember { mutableStateOf<List<BenchmarkHistoryRecord>>(emptyList()) }

    LaunchedEffect(Unit) {
        historyRecords = withContext(Dispatchers.IO) { loadBenchmarkHistory(context.filesDir) }
    }

    LaunchedEffect(activePageSource, pageIndex) {
        val src = activePageSource
        pageThumb = if (src != null && pageIndex in 0 until src.pageCount) {
            src.loadPageBitmap(pageIndex, maxDimension = 360)
        } else null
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
                    val merged = (newEntries + historyRecords).take(100)
                    historyRecords = merged
                    withContext(Dispatchers.IO) { saveBenchmarkHistory(context.filesDir, merged) }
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
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                        pageThumb?.let { bmp ->
                            Image(
                                bmp.asImageBitmap(),
                                contentDescription = "Benchmark Page",
                                contentScale = ContentScale.Crop,
                                modifier = Modifier
                                    .size(width = 56.dp, height = 78.dp)
                                    .clip(RoundedCornerShape(8.dp))
                            )
                        }
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text("AI Performance Benchmark", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                            Text(
                                selectedPair?.let { "${it.first.title} • Page ${pageIndex + 1}/$pageCount" }
                                    ?: "Select or download a chapter first",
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
                    }

                    if (sampleChapters.size > 1 && onSelectChapter != null) {
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            items(sampleChapters, key = { it.chapterId }) { ch ->
                                val mName = mangaList.firstOrNull { it.mangaId == ch.mangaId }?.title.orEmpty()
                                val label = if (mName.isNotBlank()) "${mName.take(12)} • ${ch.title.take(10)}" else ch.title.take(18)
                                FilterChip(
                                    selected = ch.chapterId == selectedPair?.second?.chapterId,
                                    onClick = { if (!isRunning) onSelectChapter(ch.chapterId) },
                                    label = { Text(label, maxLines = 1) }
                                )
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

                if (historyRecords.isNotEmpty()) {
                    EditorialCard {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    "Benchmark History (${historyRecords.size})",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold
                                )
                                TextButton(
                                    onClick = {
                                        historyRecords = emptyList()
                                        scope.launch(Dispatchers.IO) {
                                            saveBenchmarkHistory(context.filesDir, emptyList())
                                        }
                                    },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                                ) {
                                    Text("Clear All", color = MaterialTheme.colorScheme.error)
                                }
                            }
                            historyRecords.take(30).forEach { rec ->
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
                                            "${rec.mangaTitle} • ${rec.pageLabel} • ${rec.usageCategory} • Total ${FormatUtils.formatDurationShortMs(rec.totalWallMs)} (Compute ${FormatUtils.formatDurationShortMs(rec.inferenceMs)})",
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
}

private fun FormatUtils.formatDurationShortMs(ms: Long): String = when {
    ms < 1000L -> "${ms}ms"
    else -> "${"%.2f".format(ms / 1000.0)}s"
}
