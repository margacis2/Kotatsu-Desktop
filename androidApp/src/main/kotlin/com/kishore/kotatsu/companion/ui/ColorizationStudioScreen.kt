package com.kishore.kotatsu.companion.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.kishore.kotatsu.companion.ai.AndroidColorizationManager
import com.kishore.kotatsu.companion.ai.AndroidModelDownloadState
import com.kishore.kotatsu.companion.core.colorization.*
import com.kishore.kotatsu.companion.data.AndroidChapterEntity
import com.kishore.kotatsu.companion.data.AndroidExecutionPreference
import com.kishore.kotatsu.companion.data.CompanionDatabase
import com.kishore.kotatsu.companion.reader.AndroidCbzPageSource
import kotlinx.coroutines.launch
import java.io.File

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ColorizationStudioScreen(
    db: CompanionDatabase,
    colorManager: AndroidColorizationManager,
    preselectedChapter: AndroidChapterEntity? = null,
    activePageKey: String? = null,
    activePageBytesLoader: (suspend () -> ByteArray)? = null
) {
    val settings by db.settings.collectAsState()
    val modelStates by colorManager.modelStates.collectAsState()
    val lastDiag by colorManager.lastDiagnostics.collectAsState()
    val providerNote by colorManager.lastProviderNote.collectAsState()
    val chapterProgressMap by colorManager.chapterProgress.collectAsState()
    val chaptersMap by db.chaptersByManga.collectAsState()
    val mangaList by db.mangaList.collectAsState()

    val hw = remember { colorManager.inspectDeviceHardware() }
    val scope = rememberCoroutineScope()
    val activeModelState = modelStates[settings.activeColorModelId]
    val activeModelReady = activeModelState is AndroidModelDownloadState.Ready ||
        colorManager.isModelReady(settings.activeColorModelId)

    val fallbackChapter = remember(preselectedChapter, chaptersMap) {
        preselectedChapter ?: chaptersMap.values.flatten().firstOrNull()
    }
    var selectedChapter by remember(fallbackChapter) { mutableStateOf(fallbackChapter) }
    var samplePageIdx by remember(selectedChapter?.chapterId) { mutableIntStateOf(0) }
    var originalBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var colorizedBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var lastOutputFile by remember { mutableStateOf<File?>(null) }
    var isRunning by remember { mutableStateOf(false) }
    var statusBanner by remember { mutableStateOf<String?>(null) }
    var compareSliderMode by remember { mutableStateOf(false) }
    var splitFraction by remember { mutableFloatStateOf(0.5f) }

    val effectivePageKey = remember(activePageKey, selectedChapter, samplePageIdx) {
        activePageKey ?: selectedChapter?.let { "${it.syncKey}:p$samplePageIdx" }
    }

    // Load preview original + existing cached colorized image
    LaunchedEffect(effectivePageKey, settings.activeColorModelId, settings.colorStyleName, settings.colorPresetName) {
        val ch = selectedChapter
        val key = effectivePageKey
        if (key != null) {
            if (activePageBytesLoader != null && key == activePageKey) {
                val bytes = runCatching { activePageBytesLoader() }.getOrNull()
                if (bytes != null && bytes.isNotEmpty()) {
                    originalBitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                }
            } else if (ch != null && File(ch.cbzPath).exists()) {
                val src = AndroidCbzPageSource(File(ch.cbzPath))
                try {
                    originalBitmap = src.loadPageBitmap(samplePageIdx, maxDimensionPx = 1200)
                } finally {
                    src.close()
                }
            }
            val cachedFile = colorManager.getCachedColorizedFile(key)
            lastOutputFile = cachedFile
            colorizedBitmap = cachedFile?.let { BitmapFactory.decodeFile(it.absolutePath) }
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item {
            Column {
                Text("AI Manga Colorization", style = MaterialTheme.typography.headlineMedium)
                Text(
                    "Local ONNX inference • RAM ${hw.totalRamMb} MB (${hw.availRamMb} MB free) • ${hw.cpuCores} cores • Thermal: ${hw.thermalStatusLabel}",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        statusBanner?.let { msg ->
            item {
                Surface(color = MaterialTheme.colorScheme.secondaryContainer, shape = RoundedCornerShape(10.dp)) {
                    Row(Modifier.fillMaxWidth().padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(msg, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                        TextButton(onClick = { statusBanner = null }) { Text("OK") }
                    }
                }
            }
        }

        providerNote?.let { note ->
            item {
                Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, shape = RoundedCornerShape(10.dp)) {
                    Text(note, style = MaterialTheme.typography.labelSmall, modifier = Modifier.fillMaxWidth().padding(10.dp))
                }
            }
        }

        // Comparison & Page Test Card
        item {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceContainer,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
            ) {
                Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("Original vs AI Colorized Preview", fontWeight = FontWeight.SemiBold)
                        FilterChip(
                            selected = compareSliderMode,
                            onClick = { compareSliderMode = !compareSliderMode },
                            label = { Text(if (compareSliderMode) "Slider" else "Side-by-Side") }
                        )
                    }

                    if (selectedChapter == null && activePageBytesLoader == null) {
                        Text(
                            "Import a CBZ chapter or pull one from your PC first to preview colorization.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        if (activePageBytesLoader == null && selectedChapter != null) {
                            val ch = selectedChapter!!
                            val mTitle = mangaList.firstOrNull { it.mangaId == ch.mangaId }?.title.orEmpty()
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                Text("$mTitle • ${ch.title} (P.${samplePageIdx + 1}/${ch.pageCount})", style = MaterialTheme.typography.labelSmall, modifier = Modifier.weight(1f))
                                Row {
                                    TextButton(enabled = samplePageIdx > 0, onClick = { samplePageIdx-- }) { Text("Prev") }
                                    TextButton(enabled = samplePageIdx + 1 < ch.pageCount, onClick = { samplePageIdx++ }) { Text("Next") }
                                }
                            }
                        }

                        val orig = originalBitmap
                        val gen = colorizedBitmap
                        if (orig != null) {
                            if (compareSliderMode && gen != null) {
                                Box(modifier = Modifier.fillMaxWidth().height(270.dp).clip(RoundedCornerShape(12.dp)).background(Color.Black)) {
                                    Image(
                                        bitmap = gen.asImageBitmap(),
                                        contentDescription = "Colorized",
                                        contentScale = ContentScale.Fit,
                                        modifier = Modifier.fillMaxSize()
                                    )
                                    Box(
                                        modifier = Modifier.fillMaxWidth(splitFraction).fillMaxHeight().clip(RoundedCornerShape(0.dp))
                                    ) {
                                        Image(
                                            bitmap = orig.asImageBitmap(),
                                            contentDescription = "Original",
                                            contentScale = ContentScale.Fit,
                                            modifier = Modifier.fillMaxSize()
                                        )
                                    }
                                }
                                Slider(value = splitFraction, onValueChange = { splitFraction = it }, valueRange = 0.05f..0.95f)
                            } else {
                                Row(Modifier.fillMaxWidth().height(250.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Box(Modifier.weight(1f).fillMaxHeight().clip(RoundedCornerShape(10.dp)).background(Color.Black), contentAlignment = Alignment.Center) {
                                        Image(bitmap = orig.asImageBitmap(), contentDescription = "Original", contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
                                    }
                                    Box(Modifier.weight(1f).fillMaxHeight().clip(RoundedCornerShape(10.dp)).background(Color.Black), contentAlignment = Alignment.Center) {
                                        if (gen != null) {
                                            Image(bitmap = gen.asImageBitmap(), contentDescription = "Colorized", contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
                                        } else {
                                            Text("Tap Colorize Page", color = Color.White.copy(alpha = 0.7f), style = MaterialTheme.typography.labelMedium)
                                        }
                                    }
                                }
                            }
                        }

                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Button(
                                enabled = !isRunning && effectivePageKey != null && activeModelReady,
                                onClick = {
                                    val key = effectivePageKey ?: return@Button
                                    isRunning = true
                                    scope.launch {
                                        val bytes = when {
                                            activePageBytesLoader != null && key == activePageKey -> activePageBytesLoader()
                                            selectedChapter != null -> {
                                                val src = AndroidCbzPageSource(File(selectedChapter!!.cbzPath))
                                                try { src.loadPageBytes(samplePageIdx) } finally { src.close() }
                                            }
                                            else -> ByteArray(0)
                                        }
                                        if (bytes.isEmpty()) {
                                            statusBanner = "Could not load page bytes."
                                        } else {
                                            colorManager.colorizePage(key, bytes, forceReprocess = true)
                                                .onSuccess { (file, diag) ->
                                                    lastOutputFile = file
                                                    colorizedBitmap = BitmapFactory.decodeFile(file.absolutePath)
                                                    statusBanner = "Colorized in ${diag.inferenceMs}ms via ${diag.executionProvider} (${String.format("%.1f", diag.coloredPixelPercent)}% colored)"
                                                }
                                                .onFailure { err ->
                                                    statusBanner = err.message ?: "Colorization failed"
                                                }
                                        }
                                        isRunning = false
                                    }
                                }
                            ) {
                                Text(if (isRunning) "Colorizing..." else "Colorize Page", maxLines = 1, softWrap = false)
                            }

                            selectedChapter?.let { ch ->
                                val batch = chapterProgressMap[ch.chapterId]
                                if (batch?.isRunning == true) {
                                    OutlinedButton(onClick = { colorManager.cancelChapterColorization(ch.chapterId) }) {
                                        Text("Cancel (${batch.completed}/${batch.total})", maxLines = 1, softWrap = false)
                                    }
                                } else {
                                    OutlinedButton(
                                        enabled = activeModelReady && File(ch.cbzPath).exists(),
                                        onClick = {
                                            val f = File(ch.cbzPath)
                                            val items = (0 until ch.pageCount).map { idx ->
                                                "${ch.syncKey}:p$idx" to suspend {
                                                    val s = AndroidCbzPageSource(f)
                                                    try { s.loadPageBytes(idx) } finally { s.close() }
                                                }
                                            }
                                            colorManager.startChapterColorization(ch.chapterId, items)
                                            statusBanner = "Started background chapter colorization (${ch.pageCount} pages)."
                                        }
                                    ) {
                                        Text("Colorize Chapter", maxLines = 1, softWrap = false)
                                    }
                                }
                            }

                            lastOutputFile?.let { file ->
                                OutlinedButton(onClick = {
                                    colorManager.exportPageToGallery(file, selectedChapter?.title ?: "manga_page")
                                        .onSuccess { path -> statusBanner = "Saved to $path" }
                                        .onFailure { err -> statusBanner = "Export failed: ${err.message}" }
                                }) {
                                    Text("Export PNG", maxLines = 1, softWrap = false)
                                }
                            }
                        }

                        lastDiag?.let { d ->
                            Text(
                                "Model: ${d.modelName} | EP: ${d.executionProvider} | Time: ${d.inferenceMs}ms | Changed: ${"%.1f".format(d.changedPixelPercent)}% | Colored: ${"%.1f".format(d.coloredPixelPercent)}%",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.secondary
                            )
                        }
                    }
                }
            }
        }

        // Execution Provider & Style Settings Card
        item {
            Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainerLow) {
                Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Acceleration & Styles", fontWeight = FontWeight.SemiBold)

                    Text("Execution Provider", style = MaterialTheme.typography.labelMedium)
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(AndroidExecutionPreference.entries) { ep ->
                            FilterChip(
                                selected = settings.executionPref == ep.name,
                                onClick = { db.updateSettings(settings.copy(executionPref = ep.name)) },
                                label = { Text(ep.label) }
                            )
                        }
                    }

                    Text("Color Output Style", style = MaterialTheme.typography.labelMedium)
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(SharedColorStyle.entries) { st ->
                            FilterChip(
                                selected = settings.colorStyleName == st.name,
                                onClick = { db.updateSettings(settings.copy(colorStyleName = st.name)) },
                                label = { Text(st.label) }
                            )
                        }
                    }

                    Text("Content Preset", style = MaterialTheme.typography.labelMedium)
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(SharedContentPreset.entries) { pr ->
                            FilterChip(
                                selected = settings.colorPresetName == pr.name,
                                onClick = { db.updateSettings(settings.copy(colorPresetName = pr.name)) },
                                label = { Text(pr.label) }
                            )
                        }
                    }
                }
            }
        }

        // Model Catalog Grouped by Tier
        item {
            Text(
                "ONNX Model Manager (${formatSizeBytes(colorManager.freeStorageBytes())} free)",
                style = MaterialTheme.typography.titleMedium
            )
        }

        items(colorManager.availableModels, key = { it.id }) { spec ->
            val st = modelStates[spec.id] ?: AndroidModelDownloadState.NotDownloaded
            val isSelected = settings.activeColorModelId == spec.id
            val mb = spec.expectedSizeBytes / (1024.0 * 1024.0)
            val lowRamWarn = hw.totalRamMb < spec.minRamGb * 1024L

            Surface(
                shape = RoundedCornerShape(14.dp),
                color = if (isSelected) MaterialTheme.colorScheme.surfaceContainerHigh else MaterialTheme.colorScheme.surfaceContainerLow,
                border = if (isSelected) BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary) else null
            ) {
                Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(spec.name, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            Text(
                                "${spec.tier.label} • ${"%.1f".format(mb)} MB • Min ${spec.minRamGb}GB RAM • ${spec.license}",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (lowRamWarn) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(spec.androidExecutionNote, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.secondary)
                        }
                    }

                    when (st) {
                        is AndroidModelDownloadState.Downloading -> {
                            val p = if (st.totalBytes > 0L) (st.downloadedBytes.toFloat() / st.totalBytes).coerceIn(0f, 1f) else 0f
                            LinearProgressIndicator(progress = { p }, modifier = Modifier.fillMaxWidth())
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("${formatSizeBytes(st.downloadedBytes)} / ${formatSizeBytes(st.totalBytes)}", style = MaterialTheme.typography.labelSmall, modifier = Modifier.weight(1f))
                                OutlinedButton(onClick = { colorManager.pauseDownload(spec.id) }) { Text("Pause") }
                            }
                        }
                        is AndroidModelDownloadState.Paused -> {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = { colorManager.startOrResumeDownload(spec.id) }) { Text("Resume") }
                                OutlinedButton(onClick = { colorManager.deleteModel(spec.id) }) { Text("Delete") }
                            }
                        }
                        is AndroidModelDownloadState.Verifying -> {
                            Text("Verifying SHA-256 checksum...", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                        }
                        is AndroidModelDownloadState.Ready -> {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(
                                    enabled = !isSelected,
                                    onClick = { db.updateSettings(settings.copy(activeColorModelId = spec.id)) }
                                ) {
                                    Text(if (isSelected) "Active Model" else "Use Model")
                                }
                                OutlinedButton(onClick = { colorManager.deleteModel(spec.id) }) { Text("Delete") }
                            }
                        }
                        is AndroidModelDownloadState.Error -> {
                            Text(st.message, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                            Button(onClick = { colorManager.startOrResumeDownload(spec.id) }) { Text("Retry Download") }
                        }
                        AndroidModelDownloadState.NotDownloaded -> {
                            Button(onClick = { colorManager.startOrResumeDownload(spec.id) }) {
                                Text("Download (${"%.1f".format(mb)} MB)")
                            }
                        }
                    }
                }
            }
        }
    }
}
