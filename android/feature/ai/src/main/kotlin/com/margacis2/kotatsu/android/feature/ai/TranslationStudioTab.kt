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
import com.margacis2.kotatsu.companion.core.translation.SharedTranslationModelSpec
import com.margacis2.kotatsu.companion.core.translation.SharedTranslationPurpose
import kotlinx.coroutines.launch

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
    onRestoreHidden: () -> Unit = {},
    onOpenTranslationModelsTab: () -> Unit = {}
) {
    val scope = rememberCoroutineScope()
    val settings by db.settings.collectAsState()
    val modelStates by translationManager.modelManager.modelStates.collectAsState()
    val pageStates by translationManager.pageStates.collectAsState()
    val chapterProgressMap by translationManager.chapterProgress.collectAsState()
    val completionEpoch by translationManager.completionEpoch.collectAsState()

    var statusBanner by remember { mutableStateOf<String?>(null) }
    var origBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var transBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var runningPage by remember { mutableStateOf(false) }

    val pageKey = activePageSource?.takeIf { pageIndex in 0 until it.pageCount }?.pageStableKey(pageIndex).orEmpty()
    val meta = remember(pageKey, pageStates[pageKey], completionEpoch) {
        pageStates[pageKey]?.metadata ?: if (pageKey.isNotBlank()) translationManager.getMetadataForPage(pageKey) else null
    }
    val installedTrCount = translationManager.modelManager.availableModels.count { modelStates[it.id] is AndroidModelDownloadState.Installed }

    LaunchedEffect(activePageSource, pageIndex, completionEpoch, settings.translationModeName) {
        val src = activePageSource ?: return@LaunchedEffect
        if (pageIndex !in 0 until src.pageCount) return@LaunchedEffect
        origBitmap = src.loadPageBitmap(pageIndex, colorizedOverrideFile = null, maxDimension = 1280)
        val trFile = translationManager.resolveBestTranslatedFile(src.pageStableKey(pageIndex))
        transBitmap = trFile?.let { BitmapFactory.decodeFile(it.absolutePath) }
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val isLandscapePane = maxWidth >= 680.dp || (maxWidth > maxHeight && maxHeight < 520.dp)
        val previewH = if (isLandscapePane) (maxHeight - 125.dp).coerceIn(170.dp, 300.dp) else 300.dp

        val headerAndChapterCard: @Composable () -> Unit = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (statusBanner != null) {
                    EditorialCard {
                        Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text(statusBanner.orEmpty(), style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                            TextButton(onClick = { statusBanner = null }) { Text("OK") }
                        }
                    }
                }

                EditorialCard {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("Translate Test & Compare", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                                Text(
                                    "Mode: ${settings.translationMode.label} • $installedTrCount models installed",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            TextButton(onClick = onOpenTranslationModelsTab) {
                                Text("Models")
                            }
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                selectedPair?.let { "${it.first.title} — ${it.second.title}" }
                                    ?: "Download, import, or restore a chapter to test translation",
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            if (selectedPair != null) {
                                IconButton(
                                    onClick = {
                                        onRemoveChapter(selectedPair.second.chapterId)
                                        statusBanner = "Removed '${selectedPair.first.title}' from AI Studio."
                                    },
                                    modifier = Modifier.size(30.dp)
                                ) {
                                    Icon(AppIcons.Close, contentDescription = "Remove chapter", modifier = Modifier.size(16.dp))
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
                                                    statusBanner = "Removed '${ch.title}' from AI Studio."
                                                }
                                            )
                                        }
                                    )
                                }
                                if (hiddenCount > 0) {
                                    item {
                                        AssistChip(onClick = onRestoreHidden, label = { Text("Restore ($hiddenCount)") })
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
                            ) { Text(if (runningPage) "Translating..." else "Translate Page", maxLines = 1) }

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
                                Text(if (chProg?.isRunning == true) "Stop (${chProg.completedPages}/${chProg.totalPages})" else "Translate Chapter", maxLines = 1)
                            }
                        }
                    }
                }
            }
        }

        val previewCompareCard: @Composable () -> Unit = {
            EditorialCard {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth().height(previewH),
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
                }
            }
        }

        if (isLandscapePane) {
            Row(
                modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                LazyColumn(
                    modifier = Modifier.weight(1.05f).fillMaxHeight(),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    item { previewCompareCard() }
                }
                LazyColumn(
                    modifier = Modifier.weight(0.95f).fillMaxHeight(),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    item { headerAndChapterCard() }
                    if (meta != null && meta.regions.isNotEmpty()) {
                        item { Text("Extracted Regions (${meta.regions.size} • ${meta.detectedLanguage.uppercase()} -> EN)", style = MaterialTheme.typography.titleSmall) }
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
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                item { headerAndChapterCard() }
                item { previewCompareCard() }
                if (meta != null && meta.regions.isNotEmpty()) {
                    item { Text("Extracted Regions (${meta.regions.size} • ${meta.detectedLanguage.uppercase()} -> EN)", style = MaterialTheme.typography.titleSmall) }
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
}

internal fun isTranslationModelActive(spec: SharedTranslationModelSpec, s: AndroidSettings): Boolean {
    if (spec.id in s.disabledTranslationModelIds) return false
    return when (spec.purpose) {
        SharedTranslationPurpose.TEXT_DETECTION -> s.activeTextDetectorModelId == spec.id
        SharedTranslationPurpose.OCR -> when (spec.id) {
            "ppocr_v5_korean_mobile" -> s.preferredKoOcrModelId == spec.id
            "ppocr_v5_cjk_server" -> s.preferredZhOcrModelId == spec.id
            "ppocr_v5_english_mobile" -> s.preferredEnOcrModelId == spec.id
            else -> s.preferredJaOcrModelId == spec.id
        }
        SharedTranslationPurpose.TRANSLATION -> true
        SharedTranslationPurpose.INPAINTING -> s.activeInpaintModelId == spec.id
    }
}

internal fun activateTranslationModel(db: KotatsuAndroidDatabase, s: AndroidSettings, spec: SharedTranslationModelSpec) {
    val nextDisabled = s.disabledTranslationModelIds - spec.id
    val updated = when (spec.purpose) {
        SharedTranslationPurpose.TEXT_DETECTION -> s.copy(activeTextDetectorModelId = spec.id, disabledTranslationModelIds = nextDisabled)
        SharedTranslationPurpose.OCR -> when (spec.id) {
            "ppocr_v5_korean_mobile" -> s.copy(preferredKoOcrModelId = spec.id, disabledTranslationModelIds = nextDisabled)
            "ppocr_v5_cjk_server" -> s.copy(preferredZhOcrModelId = spec.id, disabledTranslationModelIds = nextDisabled)
            "ppocr_v5_english_mobile" -> s.copy(preferredEnOcrModelId = spec.id, disabledTranslationModelIds = nextDisabled)
            else -> s.copy(preferredJaOcrModelId = spec.id, disabledTranslationModelIds = nextDisabled)
        }
        SharedTranslationPurpose.INPAINTING -> s.copy(activeInpaintModelId = spec.id, disabledTranslationModelIds = nextDisabled)
        SharedTranslationPurpose.TRANSLATION -> s.copy(disabledTranslationModelIds = nextDisabled)
    }
    db.updateSettings(updated)
}

internal fun deactivateTranslationModel(db: KotatsuAndroidDatabase, s: AndroidSettings, spec: SharedTranslationModelSpec) {
    val nextDisabled = s.disabledTranslationModelIds + spec.id
    val updated = when (spec.purpose) {
        SharedTranslationPurpose.TEXT_DETECTION -> s.copy(
            activeTextDetectorModelId = if (s.activeTextDetectorModelId == spec.id) "" else s.activeTextDetectorModelId,
            disabledTranslationModelIds = nextDisabled
        )
        SharedTranslationPurpose.OCR -> when (spec.id) {
            "ppocr_v5_korean_mobile" -> s.copy(preferredKoOcrModelId = if (s.preferredKoOcrModelId == spec.id) "" else s.preferredKoOcrModelId, disabledTranslationModelIds = nextDisabled)
            "ppocr_v5_cjk_server" -> s.copy(preferredZhOcrModelId = if (s.preferredZhOcrModelId == spec.id) "" else s.preferredZhOcrModelId, disabledTranslationModelIds = nextDisabled)
            "ppocr_v5_english_mobile" -> s.copy(preferredEnOcrModelId = if (s.preferredEnOcrModelId == spec.id) "" else s.preferredEnOcrModelId, disabledTranslationModelIds = nextDisabled)
            else -> s.copy(preferredJaOcrModelId = if (s.preferredJaOcrModelId == spec.id) "" else s.preferredJaOcrModelId, disabledTranslationModelIds = nextDisabled)
        }
        SharedTranslationPurpose.INPAINTING -> s.copy(
            activeInpaintModelId = if (s.activeInpaintModelId == spec.id) "" else s.activeInpaintModelId,
            disabledTranslationModelIds = nextDisabled
        )
        SharedTranslationPurpose.TRANSLATION -> s.copy(disabledTranslationModelIds = nextDisabled)
    }
    db.updateSettings(updated)
}
