package com.margacis2.kotatsu.android.feature.ai

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.margacis2.kotatsu.android.core.ai.*
import com.margacis2.kotatsu.android.core.common.*
import com.margacis2.kotatsu.android.core.database.KotatsuAndroidDatabase
import com.margacis2.kotatsu.android.core.design.AppIcons
import com.margacis2.kotatsu.android.core.design.EditorialCard
import com.margacis2.kotatsu.android.core.reader.ReaderPageSource
import com.kishore.kotatsu.companion.core.translation.SharedTranslationModelSpec
import com.kishore.kotatsu.companion.core.translation.SharedTranslationPurpose
import kotlinx.coroutines.launch
import java.io.File

@Composable
internal fun TranslationStudioTab(
    db: KotatsuAndroidDatabase,
    translationManager: MangaTranslationManager,
    activePageSource: ReaderPageSource?,
    selectedPair: Pair<AndroidMangaEntity, AndroidChapterEntity>?,
    pageIndex: Int,
    pageCount: Int,
    onPageIndexChange: (Int) -> Unit,
    visibleChapters: List<AndroidChapterEntity> = emptyList(),
    selectedChapterId: Long = 0L,
    onSelectChapter: (Long) -> Unit = {},
    onRemoveChapter: (Long) -> Unit = {},
    hiddenCount: Int = 0,
    onRestoreHidden: () -> Unit = {}
) {
    val scope = rememberCoroutineScope()
    val settings by db.settings.collectAsState()
    val modelStates by translationManager.modelManager.modelStates.collectAsState()
    val pageStates by translationManager.pageStates.collectAsState()
    val chapterProgressMap by translationManager.chapterProgress.collectAsState()
    val completionEpoch by translationManager.completionEpoch.collectAsState()

    var showModelsOnly by remember { mutableStateOf(true) }
    var statusBanner by remember { mutableStateOf<String?>(null) }
    var origBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var transBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var runningPage by remember { mutableStateOf(false) }

    val pageKey = activePageSource?.takeIf { pageIndex in 0 until it.pageCount }?.pageStableKey(pageIndex).orEmpty()
    val meta = remember(pageKey, pageStates[pageKey], completionEpoch) {
        pageStates[pageKey]?.metadata ?: if (pageKey.isNotBlank()) translationManager.getMetadataForPage(pageKey) else null
    }

    LaunchedEffect(activePageSource, pageIndex, completionEpoch, settings.translationModeName) {
        val src = activePageSource ?: return@LaunchedEffect
        if (pageIndex !in 0 until src.pageCount) return@LaunchedEffect
        origBitmap = src.loadPageBitmap(pageIndex, colorizedOverrideFile = null, maxDimension = 1280)
        val trFile = translationManager.resolveBestTranslatedFile(src.pageStableKey(pageIndex))
        transBitmap = trFile?.let { BitmapFactory.decodeFile(it.absolutePath) }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        if (statusBanner != null) {
            item {
                EditorialCard {
                    Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text(statusBanner.orEmpty(), style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                        TextButton(onClick = { statusBanner = null }) { Text("OK") }
                    }
                }
            }
        }

        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = showModelsOnly,
                    onClick = { showModelsOnly = true },
                    label = { Text("Models (${translationManager.modelManager.availableModels.size})") }
                )
                FilterChip(
                    selected = !showModelsOnly,
                    onClick = { showModelsOnly = false },
                    label = { Text("Test & Compare") }
                )
            }
        }

        if (showModelsOnly) {
            item {
                val installedModelsBytes = remember(modelStates) { translationManager.modelManager.installedSizeBytes() }
                val cacheBytes = remember(completionEpoch) { translationManager.totalCacheBytes() }
                val freeBytes = remember { translationManager.modelManager.freeStorageBytes() }
                EditorialCard {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Hybrid Translation Pipeline Storage", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "Models: ${FormatUtils.formatSizeBytes(installedModelsBytes)} • Translation Cache: ${FormatUtils.formatSizeBytes(cacheBytes)} • Free: ${FormatUtils.formatSizeBytes(freeBytes)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text("Mode & Profile", style = MaterialTheme.typography.labelMedium)
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            items(AndroidTranslationMode.entries) { m ->
                                FilterChip(
                                    selected = settings.translationMode == m,
                                    onClick = { db.updateSettings(settings.copy(translationModeName = m.name)) },
                                    label = { Text(m.label, maxLines = 1) }
                                )
                            }
                        }
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            items(AndroidAiPerformanceProfile.entries) { prof ->
                                FilterChip(
                                    selected = settings.translationProfile == prof,
                                    onClick = { db.updateSettings(settings.copy(translationProfileName = prof.name)) },
                                    label = { Text(prof.label, maxLines = 1) }
                                )
                            }
                        }
                        OutlinedButton(onClick = {
                            scope.launch {
                                translationManager.clearAllTranslationCache()
                                transBitmap = null
                                statusBanner = "Cleared translation cache (models & downloads kept)."
                            }
                        }) { Text("Clear Translation Cache") }
                        HorizontalDivider()
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("Free Online OCR Translator (No API Key)", style = MaterialTheme.typography.titleSmall)
                                Text("Translates locally extracted OCR text via free online providers", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Switch(
                                checked = settings.freeOnlineTranslateEnabled,
                                onCheckedChange = { db.updateSettings(settings.copy(freeOnlineTranslateEnabled = it)) }
                            )
                        }
                        if (settings.freeOnlineTranslateEnabled) {
                            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                items(AndroidFreeOnlineTranslator.entries) { p ->
                                    FilterChip(
                                        selected = settings.freeOnlineTranslator == p,
                                        onClick = { db.updateSettings(settings.copy(freeOnlineTranslateProvider = p.name)) },
                                        label = { Text(p.label, maxLines = 1) }
                                    )
                                }
                            }
                        }
                    }
                }
            }

            SharedTranslationPurpose.entries.forEach { purpose ->
                val list = translationManager.modelManager.modelsForPurpose(purpose)
                item(key = "hdr_${purpose.name}") {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(purpose.label, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        Text(purpose.subtitle, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                items(list, key = { it.id }) { spec ->
                    val st = modelStates[spec.id] ?: AndroidModelDownloadState.NotInstalled
                    val isSelected = isModelSelectedForSettings(spec, settings)
                    TranslationModelCard(
                        spec = spec,
                        state = st,
                        isSelected = isSelected,
                        onSelect = { applyModelSelection(db, settings, spec) },
                        onDownload = { translationManager.modelManager.startOrResumeDownload(spec.id) },
                        onPause = { translationManager.modelManager.pauseDownload(spec.id) },
                        onCancel = { translationManager.modelManager.cancelDownload(spec.id) },
                        onVerify = {
                            scope.launch {
                                translationManager.modelManager.verifyModelIntegrity(spec.id)
                                    .onSuccess { statusBanner = it }
                                    .onFailure { statusBanner = it.message }
                            }
                        },
                        onDelete = { translationManager.modelManager.deleteModel(spec.id) }
                    )
                }
            }
        } else {
            item {
                EditorialCard {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                selectedPair?.let { "${it.first.title} — ${it.second.title}" }
                                    ?: "Download, import, or restore a chapter to test page translation",
                                style = MaterialTheme.typography.titleSmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            if (selectedPair != null) {
                                IconButton(
                                    onClick = {
                                        onRemoveChapter(selectedPair.second.chapterId)
                                        statusBanner = "Removed '${selectedPair.first.title}' from Translator Test & Compare."
                                    },
                                    modifier = Modifier.size(32.dp)
                                ) {
                                    Icon(AppIcons.Close, contentDescription = "Remove from Test & Compare", modifier = Modifier.size(18.dp))
                                }
                            }
                        }
                        if (visibleChapters.isNotEmpty() || hiddenCount > 0) {
                            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                items(visibleChapters, key = { it.chapterId }) { ch ->
                                    InputChip(
                                        selected = ch.chapterId == selectedChapterId,
                                        onClick = { onSelectChapter(ch.chapterId) },
                                        label = { Text(ch.title.take(18)) },
                                        trailingIcon = {
                                            Icon(
                                                AppIcons.Close,
                                                contentDescription = "Remove chapter",
                                                modifier = Modifier.size(16.dp).clickable {
                                                    onRemoveChapter(ch.chapterId)
                                                    statusBanner = "Removed '${ch.title}' from Test & Compare."
                                                }
                                            )
                                        }
                                    )
                                }
                                if (hiddenCount > 0) {
                                    item {
                                        AssistChip(
                                            onClick = onRestoreHidden,
                                            label = { Text("Restore ($hiddenCount)") }
                                        )
                                    }
                                }
                            }
                        }
                        if (pageCount > 0) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                OutlinedButton(enabled = pageIndex > 0, onClick = { onPageIndexChange(pageIndex - 1) }) { Text("Prev") }
                                Text("Page ${pageIndex + 1} / $pageCount", style = MaterialTheme.typography.labelLarge)
                                OutlinedButton(enabled = pageIndex < pageCount - 1, onClick = { onPageIndexChange(pageIndex + 1) }) { Text("Next") }
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth().height(300.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Box(Modifier.weight(1f).fillMaxHeight()) {
                                origBitmap?.let { Image(it.asImageBitmap(), "Original", contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize()) }
                                Text("Original", style = MaterialTheme.typography.labelSmall, modifier = Modifier.align(Alignment.TopStart).padding(4.dp))
                            }
                            Box(Modifier.weight(1f).fillMaxHeight()) {
                                (transBitmap ?: origBitmap)?.let { Image(it.asImageBitmap(), "Translated", contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize()) }
                                Text(
                                    if (transBitmap != null) "Translated (EN)" else "Not Rendered",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.align(Alignment.TopStart).padding(4.dp)
                                )
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                enabled = !runningPage && activePageSource != null,
                                onClick = {
                                    val src = activePageSource ?: return@Button
                                    val manga = selectedPair?.first ?: return@Button
                                    scope.launch {
                                        runningPage = true
                                        val (bytes, sha) = src.loadPageBytesWithHash(pageIndex)
                                        val hint = LanguageScriptDetector.defaultLanguageForSource(manga.sourceName, manga.tags)
                                        translationManager.translatePage(
                                            mangaId = manga.mangaId,
                                            chapter = src.chapter,
                                            pageIndex = pageIndex,
                                            pageKey = src.pageStableKey(pageIndex),
                                            imageBytes = bytes,
                                            contentSha256 = sha,
                                            sourceLangHint = hint,
                                            readingDirection = if (hint == "ja") AndroidReadingDirection.RTL else AndroidReadingDirection.LTR,
                                            forceReprocess = true
                                        ).onSuccess { st ->
                                            transBitmap = st.translatedImagePath?.let { BitmapFactory.decodeFile(it) }
                                            statusBanner = st.statusDetail
                                        }.onFailure { err ->
                                            statusBanner = err.message
                                        }
                                        runningPage = false
                                    }
                                },
                                modifier = Modifier.weight(1f)
                            ) { Text(if (runningPage) "Translating..." else "Translate Page") }

                            val chProg = selectedPair?.second?.chapterId?.let { chapterProgressMap[it] }
                            OutlinedButton(
                                enabled = selectedPair != null && activePageSource != null,
                                onClick = {
                                    val pair = selectedPair ?: return@OutlinedButton
                                    if (chProg?.isRunning == true) {
                                        translationManager.cancelChapterTranslation(pair.second.chapterId)
                                    } else {
                                        val hint = LanguageScriptDetector.defaultLanguageForSource(pair.first.sourceName, pair.first.tags)
                                        translationManager.startBackgroundChapterTranslation(pair.first.mangaId, pair.second, hint)
                                        statusBanner = "Background chapter translation started."
                                    }
                                },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text(if (chProg?.isRunning == true) "Stop (${chProg.completedPages}/${chProg.totalPages})" else "Translate Chapter")
                            }
                        }
                    }
                }
            }

            if (meta != null && meta.regions.isNotEmpty()) {
                item { Text("Extracted Regions (${meta.regions.size} • ${meta.detectedLanguage.uppercase()} → EN)", style = MaterialTheme.typography.titleSmall) }
                items(meta.regions, key = { it.index }) { reg ->
                    EditorialCard {
                        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text("#${reg.index + 1} (${(reg.ocrConfidence * 100).toInt()}%)", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                            Text("OCR: ${reg.sourceText}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text("EN: ${reg.effectiveEnglishText}", style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TranslationModelCard(
    spec: SharedTranslationModelSpec,
    state: AndroidModelDownloadState,
    isSelected: Boolean,
    onSelect: () -> Unit,
    onDownload: () -> Unit,
    onPause: () -> Unit,
    onCancel: () -> Unit,
    onVerify: () -> Unit,
    onDelete: () -> Unit
) {
    EditorialCard {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(spec.name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    Text(
                        "${spec.tier.label} • ${spec.formatLabel} • ${FormatUtils.formatSizeBytes(spec.expectedSizeBytes)} • ${spec.license}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                if (isSelected && state is AndroidModelDownloadState.Installed) {
                    Badge { Text("Active") }
                }
            }
            Text("Languages: ${spec.supportedLanguages}", style = MaterialTheme.typography.labelSmall)
            Text("Limitations: ${spec.limitationsNote}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

            when (state) {
                is AndroidModelDownloadState.Downloading -> {
                    val pct = if (state.totalBytes > 0L) (state.downloadedBytes.toFloat() / state.totalBytes).coerceIn(0f, 1f) else 0f
                    LinearProgressIndicator(progress = { pct }, modifier = Modifier.fillMaxWidth())
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        val sp = if (state.speedBytesPerSec > 0L) " • ${FormatUtils.formatSizeBytes(state.speedBytesPerSec)}/s" else ""
                        Text("${FormatUtils.formatSizeBytes(state.downloadedBytes)} / ${FormatUtils.formatSizeBytes(state.totalBytes)}$sp", style = MaterialTheme.typography.labelSmall)
                        Row {
                            TextButton(onClick = onPause) { Text("Pause") }
                            TextButton(onClick = onCancel) { Text("Cancel") }
                        }
                    }
                }
                is AndroidModelDownloadState.Paused -> {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = onDownload) { Text("Resume") }
                        OutlinedButton(onClick = onCancel) { Text("Cancel") }
                    }
                }
                is AndroidModelDownloadState.Installed -> {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (spec.purpose != SharedTranslationPurpose.TRANSLATION) {
                            Button(onClick = onSelect) { Text(if (isSelected) "Active" else "Select") }
                        }
                        OutlinedButton(onClick = onVerify) { Text("Verify") }
                        OutlinedButton(onClick = onDelete) { Text("Delete") }
                    }
                }
                is AndroidModelDownloadState.Error -> {
                    Text(state.message, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = onDownload) { Text("Retry") }
                        OutlinedButton(onClick = onCancel) { Text("Clear") }
                    }
                }
                AndroidModelDownloadState.NotInstalled -> {
                    Button(onClick = onDownload) {
                        Icon(AppIcons.Download, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Download (${FormatUtils.formatSizeBytes(spec.expectedSizeBytes)})")
                    }
                }
            }
        }
    }
}

private fun isModelSelectedForSettings(spec: SharedTranslationModelSpec, s: AndroidSettings): Boolean = when (spec.purpose) {
    SharedTranslationPurpose.TEXT_DETECTION -> s.activeTextDetectorModelId == spec.id
    SharedTranslationPurpose.OCR -> spec.id == s.preferredJaOcrModelId || spec.id == s.preferredKoOcrModelId || spec.id == s.preferredZhOcrModelId
    SharedTranslationPurpose.TRANSLATION -> true
    SharedTranslationPurpose.INPAINTING -> s.activeInpaintModelId == spec.id
}

private fun applyModelSelection(db: KotatsuAndroidDatabase, s: AndroidSettings, spec: SharedTranslationModelSpec) {
    val updated = when (spec.purpose) {
        SharedTranslationPurpose.TEXT_DETECTION -> s.copy(activeTextDetectorModelId = spec.id)
        SharedTranslationPurpose.OCR -> when (spec.id) {
            "ppocr_v5_korean_mobile" -> s.copy(preferredKoOcrModelId = spec.id)
            "ppocr_v5_cjk_server" -> s.copy(preferredZhOcrModelId = spec.id)
            else -> s.copy(preferredJaOcrModelId = spec.id)
        }
        SharedTranslationPurpose.INPAINTING -> s.copy(activeInpaintModelId = spec.id)
        SharedTranslationPurpose.TRANSLATION -> s
    }
    db.updateSettings(updated)
}
