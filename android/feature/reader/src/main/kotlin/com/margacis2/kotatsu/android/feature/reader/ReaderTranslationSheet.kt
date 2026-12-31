package com.margacis2.kotatsu.android.feature.reader

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.margacis2.kotatsu.android.core.ai.LanguageScriptDetector
import com.margacis2.kotatsu.android.core.ai.MangaTranslationManager
import com.margacis2.kotatsu.android.core.ai.PageTranslationUiState
import com.margacis2.kotatsu.android.core.ai.TranslatedTextRegion
import com.margacis2.kotatsu.android.core.common.AndroidReadingDirection
import com.margacis2.kotatsu.android.core.common.AndroidSettings
import com.margacis2.kotatsu.android.core.common.AndroidTranslationStage
import com.margacis2.kotatsu.android.core.database.KotatsuAndroidDatabase
import com.margacis2.kotatsu.android.core.design.AppIcons
import com.margacis2.kotatsu.android.core.design.EditorialCard
import com.margacis2.kotatsu.android.core.reader.ReaderPageSource
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ReaderTranslationSheet(
    mangaId: Long,
    currentPage: Int,
    pageCount: Int,
    sourceLangHint: String,
    readingDirection: AndroidReadingDirection,
    pageSource: ReaderPageSource?,
    db: KotatsuAndroidDatabase,
    settings: AndroidSettings,
    translationManager: MangaTranslationManager,
    useTranslatedOverlay: Boolean,
    useColorizedOverlay: Boolean,
    onSelectDisplayMode: (translated: Boolean, colorized: Boolean) -> Unit,
    onTranslatedUpdated: () -> Unit,
    onShareTranslatedChapter: (() -> Unit)? = null,
    onOpenTranslationModels: () -> Unit,
    onShowTransientStatus: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val pageStates by translationManager.pageStates.collectAsState()
    val chapterProgressMap by translationManager.chapterProgress.collectAsState()
    val modelStates by translationManager.modelManager.modelStates.collectAsState()
    val pageKey = pageSource?.pageStableKey(currentPage).orEmpty()
    val chId = pageSource?.chapter?.chapterId ?: 0L
    val chProgress = chapterProgressMap[chId]
    val liveState = pageStates[pageKey]
    val cachedMeta = remember(pageKey, liveState, translationManager.completionEpoch.collectAsState().value) {
        liveState?.metadata ?: if (pageKey.isNotBlank()) translationManager.getMetadataForPage(pageKey) else null
    }
    val hasTranslatedImage = remember(pageKey, liveState, translationManager.completionEpoch.collectAsState().value) {
        pageKey.isNotBlank() && translationManager.resolveBestTranslatedFile(pageKey) != null
    }

    var editingRegions by remember(pageKey, cachedMeta?.createdAt) {
        mutableStateOf<List<TranslatedTextRegion>>(cachedMeta?.regions.orEmpty())
    }
    var editingIndex by remember(pageKey) { mutableStateOf<Int?>(null) }
    var draftOcr by remember(pageKey) { mutableStateOf("") }
    var draftEn by remember(pageKey) { mutableStateOf("") }
    var editBusy by remember { mutableStateOf(false) }

    val pcConnected by translationManager.pcConnected.collectAsState()
    val pcCaps by translationManager.pcCapabilities.collectAsState()
    val pcStatusErr by translationManager.pcStatusError.collectAsState()
    val pcJob by translationManager.activePcJobStatus.collectAsState()
    val pairedPcs by db.pairedPcs.collectAsState()
    var inlineError by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(settings.pcAiOffloadModeName, pairedPcs) {
        translationManager.refreshPcCapabilities(force = true)
    }

    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    fun closeSmoothly() {
        scope.launch { runCatching { sheetState.hide() } }.invokeOnCompletion { onDismiss() }
    }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Hybrid Manga Translator", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Text(
                        "Page ${currentPage + 1} / $pageCount • ${settings.translationMode.label}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                TextButton(onClick = ::closeSmoothly) { Text("Done") }
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Display Mode", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(
                        selected = !useTranslatedOverlay && !useColorizedOverlay,
                        onClick = { onSelectDisplayMode(false, false) },
                        label = { Text("Original", maxLines = 1) },
                        modifier = Modifier.weight(1f)
                    )
                    FilterChip(
                        selected = !useTranslatedOverlay && useColorizedOverlay,
                        onClick = { onSelectDisplayMode(false, true) },
                        label = { Text("Orig + Color", maxLines = 1) },
                        modifier = Modifier.weight(1f)
                    )
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(
                        selected = useTranslatedOverlay && !useColorizedOverlay,
                        onClick = { onSelectDisplayMode(true, false) },
                        label = { Text("Translated", maxLines = 1) },
                        modifier = Modifier.weight(1f)
                    )
                    FilterChip(
                        selected = useTranslatedOverlay && useColorizedOverlay,
                        onClick = { onSelectDisplayMode(true, true) },
                        label = { Text("Trans + Color", maxLines = 1) },
                        modifier = Modifier.weight(1f)
                    )
                }
            }

            // PC AI Connection & Processing Mode Card
            EditorialCard {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    val hasPairedPc = pairedPcs.any { it.isActive }
                    val localDetReady = translationManager.modelManager.isModelReady(settings.activeTextDetectorModelId)
                    val pcTrReady = pcConnected && (pcCaps?.translationReady == true)
                    val procDevice = when {
                        settings.pcAiOffloadMode == com.margacis2.kotatsu.android.core.common.AndroidPcAiOffloadMode.PHONE_ONLY -> "Phone (Local)"
                        pcTrReady -> "${pcCaps?.pcName ?: "Windows PC"} (Remote)"
                        settings.pcAiOffloadMode == com.margacis2.kotatsu.android.core.common.AndroidPcAiOffloadMode.PC_ONLY -> "PC Required"
                        localDetReady -> "Phone (Local Fallback)"
                        else -> "Not Ready"
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "Processing: $procDevice",
                            style = MaterialTheme.typography.labelLarge,
                            color = if (pcTrReady || localDetReady) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                        )
                        Text(
                            if (pcConnected) "PC Connected" else if (hasPairedPc) "PC Disconnected" else "No PC Paired",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (pcConnected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                        )
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        com.margacis2.kotatsu.android.core.common.AndroidPcAiOffloadMode.entries.forEach { mode ->
                            FilterChip(
                                selected = settings.pcAiOffloadMode == mode,
                                onClick = { db.updateSettings(settings.copy(pcAiOffloadModeName = mode.name)) },
                                label = {
                                    Text(
                                        when (mode) {
                                            com.margacis2.kotatsu.android.core.common.AndroidPcAiOffloadMode.AUTO -> "Auto"
                                            com.margacis2.kotatsu.android.core.common.AndroidPcAiOffloadMode.PC_ONLY -> "PC"
                                            com.margacis2.kotatsu.android.core.common.AndroidPcAiOffloadMode.PHONE_ONLY -> "Phone"
                                        },
                                        maxLines = 1
                                    )
                                },
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                    if (pcConnected && pcCaps != null) {
                        Text(
                            "PC Translation: ${if (pcCaps!!.translationReady) "Ready (${pcCaps!!.installedTranslationModels.size} models)" else "No model"} • Backend: CPUExecutionProvider",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else if (!pcStatusErr.isNullOrBlank() && settings.pcAiOffloadMode != com.margacis2.kotatsu.android.core.common.AndroidPcAiOffloadMode.PHONE_ONLY) {
                        Text(
                            "PC status: $pcStatusErr",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            }

            // Current Page Stage / Error / Inpainting Fallback card
            val stage = liveState?.stage ?: if (cachedMeta != null) AndroidTranslationStage.COMPLETED else AndroidTranslationStage.NOT_TRANSLATED
            EditorialCard {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "Status: ${stage.label}",
                            style = MaterialTheme.typography.labelLarge,
                            color = when (stage) {
                                AndroidTranslationStage.FAILED -> MaterialTheme.colorScheme.error
                                AndroidTranslationStage.COMPLETED -> MaterialTheme.colorScheme.primary
                                else -> MaterialTheme.colorScheme.onSurface
                            }
                        )
                        if (cachedMeta != null) {
                            val providerBadge = when {
                                cachedMeta.translationProviderId.startsWith("offline_fallback(") -> "Fallback → Offline"
                                cachedMeta.translationProviderId.startsWith("online_") -> "Online: ${cachedMeta.translationProviderId.removePrefix("online_")}"
                                cachedMeta.translationProviderId == "pc_server" -> "PC Server"
                                else -> cachedMeta.translationProviderId
                            }
                            Text(
                                "${cachedMeta.detectedLanguage.uppercase()} → EN • $providerBadge",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (cachedMeta.translationProviderId.startsWith("offline_fallback(")) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.secondary
                            )
                        }
                    }

                    val failure = liveState?.error
                    if (liveState?.isRunning == true) {
                        LinearProgressIndicator(
                            progress = { pcJob?.takeIf { it.state == "RUNNING" }?.progress?.coerceIn(0.05f, 1f) ?: 0.5f },
                            modifier = Modifier.fillMaxWidth()
                        )
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text(liveState.statusDetail, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                            if (pcJob?.state == "RUNNING") {
                                TextButton(onClick = { scope.launch { translationManager.cancelActivePcJob() } }) { Text("Cancel") }
                            }
                        }
                    } else if (stage == AndroidTranslationStage.FAILED && failure != null) {
                        Text(
                            failure.message,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    } else if (!inlineError.isNullOrBlank()) {
                        Text(
                            inlineError.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    } else if (cachedMeta != null) {
                        Text(
                            if (hasTranslatedImage) "Rendered page active in Translated view (${cachedMeta.regions.size} text regions, ${cachedMeta.processingMs}ms)."
                            else cachedMeta.inpaintingFallbackNote ?: "Original artwork preserved — read OCR & English translations below.",
                            style = MaterialTheme.typography.bodySmall,
                            color = if (hasTranslatedImage) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.tertiary
                        )
                    } else {
                        val detReady = translationManager.modelManager.isModelReady(settings.activeTextDetectorModelId)
                        val pcTrReady = pcConnected && (pcCaps?.translationReady == true)
                        Text(
                            when {
                                pcTrReady && settings.pcAiOffloadMode != com.margacis2.kotatsu.android.core.common.AndroidPcAiOffloadMode.PHONE_ONLY ->
                                    "Tap Translate This Page or Translate Chapter (runs on ${pcCaps?.pcName ?: "Windows PC"})."
                                settings.pcAiOffloadMode == com.margacis2.kotatsu.android.core.common.AndroidPcAiOffloadMode.PC_ONLY ->
                                    "PC Mode active — ensure Windows PC is connected with translation models installed."
                                detReady -> "Tap Translate This Page or Translate Entire Chapter."
                                else -> "Download Text Detector + OCR + Translator models OR connect paired Windows PC."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            // Quick Free Online OCR Translator toggle (no API key required)
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Free Online OCR Translator (No Key)", style = MaterialTheme.typography.labelLarge)
                    Text(
                        if (settings.freeOnlineTranslateEnabled) "Active: ${settings.freeOnlineTranslator.label}"
                        else "Translate extracted dialogue online for free",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = settings.freeOnlineTranslateEnabled,
                    onCheckedChange = { db.updateSettings(settings.copy(freeOnlineTranslateEnabled = it)) }
                )
            }

            // Target language selector (English + 9 additional languages)
            val activeLang = com.margacis2.kotatsu.android.core.common.AndroidTranslationTargetLanguage.fromCode(settings.translationTargetLang)
            Text(
                "Target Language: ${activeLang.label} (${activeLang.code})",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary
            )
            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                items(com.margacis2.kotatsu.android.core.common.AndroidTranslationTargetLanguage.entries) { lang ->
                    FilterChip(
                        selected = activeLang == lang,
                        onClick = { db.updateSettings(settings.copy(translationTargetLang = lang.code)) },
                        label = { Text(lang.label, maxLines = 1) }
                    )
                }
            }

            // Primary Page & Chapter Actions
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    enabled = pageSource != null && liveState?.isRunning != true,
                    onClick = {
                        val src = pageSource ?: return@Button
                        val pIdx = currentPage
                        scope.launch {
                            onSelectDisplayMode(true, useColorizedOverlay)
                            inlineError = null
                            val (bytes, sha) = src.loadPageBytesWithHash(pIdx)
                            translationManager.translatePage(
                                mangaId = mangaId,
                                chapter = src.chapter,
                                pageIndex = pIdx,
                                pageKey = src.pageStableKey(pIdx),
                                imageBytes = bytes,
                                contentSha256 = sha,
                                sourceLangHint = sourceLangHint,
                                readingDirection = readingDirection,
                                forceReprocess = (stage == AndroidTranslationStage.FAILED || cachedMeta != null)
                            ).onSuccess { st ->
                                onTranslatedUpdated()
                                onShowTransientStatus(st.statusDetail.ifBlank { "Page ${pIdx + 1} translated" })
                            }.onFailure { err ->
                                inlineError = err.message ?: "Translation failed"
                                onShowTransientStatus(err.message ?: "Translation failed")
                            }
                        }
                    },
                    modifier = Modifier.weight(1f)
                ) {
                    Text(
                        when {
                            liveState?.isRunning == true -> liveState.stage.label
                            stage == AndroidTranslationStage.FAILED -> "Retry Failed Page"
                            cachedMeta != null -> "Re-translate Page"
                            else -> "Translate This Page"
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                OutlinedButton(
                    enabled = pageSource != null,
                    onClick = {
                        val src = pageSource ?: return@OutlinedButton
                        if (chProgress?.isRunning == true) {
                            translationManager.cancelChapterTranslation(src.chapter.chapterId)
                            onShowTransientStatus("Chapter translation cancelled")
                        } else {
                            onSelectDisplayMode(true, useColorizedOverlay)
                            translationManager.startBackgroundChapterTranslation(
                                mangaId = mangaId,
                                chapter = src.chapter,
                                sourceLangHint = sourceLangHint,
                                retryFailedOnly = false
                            )
                            onShowTransientStatus("Background chapter translation started")
                        }
                    },
                    modifier = Modifier.weight(1f)
                ) {
                    Text(
                        if (chProgress?.isRunning == true) "Cancel (${chProgress.completedPages}/${chProgress.totalPages})"
                        else "Translate Chapter",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            if (onShareTranslatedChapter != null && pageSource != null) {
                OutlinedButton(
                    onClick = onShareTranslatedChapter,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(AppIcons.Share, null, Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Export & Share Translated Chapter (CBZ)")
                }
            }

            // Active / Paused / Failed Chapter Progress Card
            if (chProgress != null) {
                EditorialCard {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(
                                "Chapter Progress: ${chProgress.completedPages} / ${chProgress.totalPages}",
                                style = MaterialTheme.typography.labelLarge
                            )
                            if (chProgress.failedPages > 0) {
                                Text(
                                    "${chProgress.failedPages} failed",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.error
                                )
                            }
                        }
                        if (chProgress.totalPages > 0) {
                            LinearProgressIndicator(
                                progress = { (chProgress.completedPages.toFloat() / chProgress.totalPages.toFloat()).coerceIn(0f, 1f) },
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                        chProgress.lastError?.takeIf { it.isNotBlank() }?.let { err ->
                            Text(err, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (chProgress.isRunning) {
                                OutlinedButton(onClick = { translationManager.pauseChapterTranslation(chId) }) { Text("Pause") }
                                TextButton(onClick = { translationManager.cancelChapterTranslation(chId) }) { Text("Cancel") }
                            } else if (chProgress.isPaused) {
                                Button(onClick = {
                                    val ch = pageSource?.chapter ?: return@Button
                                    translationManager.startBackgroundChapterTranslation(mangaId, ch, sourceLangHint, retryFailedOnly = false)
                                }) { Text("Resume") }
                            }
                            if (!chProgress.isRunning && chProgress.failedPages > 0) {
                                OutlinedButton(onClick = {
                                    val ch = pageSource?.chapter ?: return@OutlinedButton
                                    translationManager.startBackgroundChapterTranslation(mangaId, ch, sourceLangHint, retryFailedOnly = true)
                                }) { Text("Retry Failed") }
                            }
                            if (!chProgress.isRunning && cachedMeta != null) {
                                TextButton(onClick = {
                                    translationManager.deleteChapterTranslation(chId)
                                    onTranslatedUpdated()
                                    onShowTransientStatus("Cleared chapter translation cache")
                                }) { Text("Clear Ch. Cache") }
                            }
                        }
                    }
                }
            }

            // Detected Speech Bubbles & Manual Edit / Regeneration
            if (editingRegions.isNotEmpty()) {
                Text(
                    "Detected Text & Translations (${editingRegions.size}) — tap Edit to correct & regenerate",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold
                )
                editingRegions.forEachIndexed { listPos, reg ->
                    val isEditing = editingIndex == reg.index
                    EditorialCard {
                        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    "#${reg.index + 1} ${if (reg.isBubble) "Bubble" else "Region"} • ${reg.sourceLanguage.uppercase()} (${(reg.ocrConfidence * 100).toInt()}%)",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                TextButton(onClick = {
                                    if (isEditing) {
                                        editingIndex = null
                                    } else {
                                        editingIndex = reg.index
                                        draftOcr = reg.sourceText
                                        draftEn = reg.effectiveEnglishText
                                    }
                                }, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)) {
                                    Text(if (isEditing) "Close" else "Edit")
                                }
                            }
                            if (!isEditing) {
                                Text("OCR: ${reg.sourceText}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Text(reg.effectiveEnglishText.ifBlank { "(Not translated)" }, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                            } else {
                                OutlinedTextField(
                                    value = draftOcr,
                                    onValueChange = { draftOcr = it },
                                    label = { Text("Source OCR Text") },
                                    modifier = Modifier.fillMaxWidth()
                                )
                                OutlinedTextField(
                                    value = draftEn,
                                    onValueChange = { draftEn = it },
                                    label = { Text("English Translation") },
                                    modifier = Modifier.fillMaxWidth()
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    OutlinedButton(
                                        enabled = !editBusy && pageSource != null,
                                        onClick = {
                                            val src = pageSource ?: return@OutlinedButton
                                            val updatedList = editingRegions.toMutableList()
                                            updatedList[listPos] = reg.copy(sourceText = draftOcr.trim())
                                            editingRegions = updatedList
                                            scope.launch {
                                                editBusy = true
                                                val (bytes, sha) = src.loadPageBytesWithHash(currentPage)
                                                val lang = LanguageScriptDetector.detectLanguageFromText(draftOcr, reg.sourceLanguage)
                                                translationManager.updateRegionsAndRegenerate(
                                                    pageKey = src.pageStableKey(currentPage),
                                                    chapter = src.chapter,
                                                    imageBytes = bytes,
                                                    contentSha256 = sha,
                                                    updatedRegions = updatedList,
                                                    retranslateSourceLang = lang
                                                ).onSuccess { st ->
                                                    editingRegions = st.metadata?.regions ?: updatedList
                                                    editingIndex = null
                                                    onSelectDisplayMode(true, useColorizedOverlay)
                                                    onTranslatedUpdated()
                                                    onShowTransientStatus("Re-translated & regenerated page")
                                                }.onFailure { err ->
                                                    onShowTransientStatus(err.message ?: "Regeneration failed")
                                                }
                                                editBusy = false
                                            }
                                        },
                                        modifier = Modifier.weight(1f)
                                    ) { Text("Re-translate OCR") }

                                    Button(
                                        enabled = !editBusy && pageSource != null,
                                        onClick = {
                                            val src = pageSource ?: return@Button
                                            val updatedList = editingRegions.toMutableList()
                                            updatedList[listPos] = reg.copy(
                                                sourceText = draftOcr.trim(),
                                                manualOverrideText = draftEn.trim()
                                            )
                                            editingRegions = updatedList
                                            scope.launch {
                                                editBusy = true
                                                val (bytes, sha) = src.loadPageBytesWithHash(currentPage)
                                                translationManager.updateRegionsAndRegenerate(
                                                    pageKey = src.pageStableKey(currentPage),
                                                    chapter = src.chapter,
                                                    imageBytes = bytes,
                                                    contentSha256 = sha,
                                                    updatedRegions = updatedList,
                                                    retranslateSourceLang = null
                                                ).onSuccess {
                                                    editingIndex = null
                                                    onSelectDisplayMode(true, useColorizedOverlay)
                                                    onTranslatedUpdated()
                                                    onShowTransientStatus("Updated text & regenerated page")
                                                }.onFailure { err ->
                                                    onShowTransientStatus(err.message ?: "Regeneration failed")
                                                }
                                                editBusy = false
                                            }
                                        },
                                        modifier = Modifier.weight(1f)
                                    ) { Text("Save & Render") }
                                }
                            }
                        }
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(onClick = { scope.launch { runCatching { sheetState.hide() } }.invokeOnCompletion { onDismiss(); onOpenTranslationModels() } }) {
                    Icon(AppIcons.Translate, null, Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    val readyCnt = modelStates.values.count { it is com.margacis2.kotatsu.android.core.ai.AndroidModelDownloadState.Installed }
                    Text("Translation Models ($readyCnt installed)")
                }
                TextButton(onClick = ::closeSmoothly) { Text("Done") }
            }
            Spacer(Modifier.height(12.dp))
        }
    }
}
