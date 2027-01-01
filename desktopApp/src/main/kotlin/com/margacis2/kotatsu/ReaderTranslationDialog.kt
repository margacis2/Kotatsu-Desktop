package com.margacis2.kotatsu

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil3.compose.AsyncImage
import coil3.compose.LocalPlatformContext
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import coil3.request.ImageRequest
import coil3.size.Size
import com.margacis2.kotatsu.ai.translation.*
import com.margacis2.kotatsu.companion.core.translation.SharedTranslationPurpose
import kotlinx.coroutines.launch
import java.io.File

private enum class TranslationPreviewTab(val label: String) {
    SIDE_BY_SIDE("Side-by-Side"),
    ORIGINAL("Original"),
    TRANSLATED("Translated")
}

private enum class TranslationSidebarTab(val label: String) {
    TRANSLATE("Translate"),
    DIALOGUE("Dialogue"),
    MODELS("Models"),
    API("Online / Ollama")
}

@Composable
internal fun ReaderTranslationDialog(
    translationService: DesktopTranslationService,
    appSettings: AppSettings,
    onSettingsChanged: (AppSettings) -> Unit,
    originalImageData: Any?,
    originalRefererUrl: String,
    cachedResult: DesktopTranslationResult?,
    isTranslatingPage: Boolean,
    translatedDisplayEnabled: Boolean,
    onSetTranslatedDisplayEnabled: (Boolean) -> Unit,
    chapterProgress: DesktopChapterTranslateProgress?,
    statusMessage: String?,
    errorMessage: String?,
    onTranslateCurrentPage: (force: Boolean) -> Unit,
    onTranslateChapter: () -> Unit,
    onCancelChapter: () -> Unit,
    onSaveTranslatedPage: () -> Unit,
    onRemoveTranslatedPage: () -> Unit,
    onExportTranslatedCbz: ((includeColors: Boolean) -> Unit)? = null,
    selectedDisplayMode: String? = null,
    onSelectDisplayMode: ((String) -> Unit)? = null,
    onDismiss: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val modelStates by translationService.modelManager.states.collectAsState()
    val serviceStatus by translationService.statusMessage.collectAsState()
    val platformContext = LocalPlatformContext.current

    val currentMode = remember(appSettings.translationMode) {
        runCatching { DesktopTranslationMode.valueOf(appSettings.translationMode) }
            .getOrDefault(DesktopTranslationMode.HYBRID)
    }

    var previewTab by remember(cachedResult != null) {
        mutableStateOf(if (cachedResult != null) TranslationPreviewTab.SIDE_BY_SIDE else TranslationPreviewTab.ORIGINAL)
    }
    var sidebarTab by remember { mutableStateOf(TranslationSidebarTab.TRANSLATE) }
    var endpointDraft by remember(appSettings.translationOnlineEndpoint) { mutableStateOf(appSettings.translationOnlineEndpoint) }
    var modelDraft by remember(appSettings.translationOnlineModel) { mutableStateOf(appSettings.translationOnlineModel) }
    var keyDraft by remember(appSettings.translationOnlineApiKey) { mutableStateOf(appSettings.translationOnlineApiKey) }
    var showKey by remember { mutableStateOf(false) }
    var apiTestStatus by remember { mutableStateOf<String?>(null) }
    var isTestingApi by remember { mutableStateOf(false) }
    var modelNote by remember { mutableStateOf<String?>(null) }

    val origReq = remember(originalImageData, originalRefererUrl, platformContext) {
        originalImageData?.let { data ->
            ImageRequest.Builder(platformContext)
                .data(data)
                .size(Size.ORIGINAL)
                .apply {
                    if (originalRefererUrl.isNotBlank()) {
                        httpHeaders(NetworkHeaders.Builder().set("Referer", originalRefererUrl).build())
                    }
                }
                .build()
        }
    }
    val transFile = cachedResult?.translatedFile?.takeIf { it.exists() }
    val transReq = remember(transFile?.absolutePath, transFile?.lastModified(), platformContext) {
        transFile?.let { f ->
            ImageRequest.Builder(platformContext)
                .data(f)
                .size(Size.ORIGINAL)
                .build()
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            color = androidx.compose.ui.graphics.Color(0xFF14161A),
            contentColor = androidx.compose.ui.graphics.Color(0xFFF1F4F8),
            shape = RoundedCornerShape(12.dp),
            border = BorderStroke(1.dp, androidx.compose.ui.graphics.Color(0xFF2D333E)),
            modifier = Modifier
                .fillMaxWidth(0.92f)
                .fillMaxHeight(0.90f)
                .onPreviewKeyEvent { ev ->
                    if (ev.type == KeyEventType.KeyDown && ev.key == Key.Escape) {
                        onDismiss(); true
                    } else false
                }
        ) {
            Column(Modifier.fillMaxSize()) {
                // Header
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(androidx.compose.ui.graphics.Color(0xFF1B1F27))
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Icon(Icons.Rounded.Translate, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        Column {
                            Text("AI Manga Translator (${appSettings.translationTargetLanguage.uppercase()})", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            Text(
                                "Local ONNX detection, OCR, Marian MT & LaMa inpainting — or OpenAI-compatible / Ollama API",
                                style = MaterialTheme.typography.bodySmall,
                                color = androidx.compose.ui.graphics.Color(0xFF9BA5B4)
                            )
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (onSelectDisplayMode != null && selectedDisplayMode != null) {
                            listOf(
                                "ORIGINAL" to "Original",
                                "ORIGINAL_COLOR" to "Orig + Color",
                                "TRANSLATED" to "Translated",
                                "TRANSLATED_COLOR" to "Trans + Color"
                            ).forEach { (id, label) ->
                                FilterChip(
                                    selected = selectedDisplayMode == id,
                                    onClick = { onSelectDisplayMode(id) },
                                    label = { Text(label, maxLines = 1) }
                                )
                            }
                        } else if (cachedResult != null) {
                            FilterChip(
                                selected = translatedDisplayEnabled,
                                onClick = { onSetTranslatedDisplayEnabled(!translatedDisplayEnabled) },
                                label = { Text(if (translatedDisplayEnabled) "Showing: Translated" else "Showing: Original") }
                            )
                        }
                        TextButton(onClick = onDismiss) { Text("Done") }
                        IconButton(onClick = onDismiss) { Icon(Icons.Rounded.Close, contentDescription = "Close") }
                    }
                }

                HorizontalDivider(color = androidx.compose.ui.graphics.Color(0xFF2D333E))

                Row(Modifier.weight(1f).fillMaxWidth()) {
                    // Left preview area
                    Column(Modifier.weight(1.35f).fillMaxHeight().padding(14.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            TranslationPreviewTab.entries.forEach { tab ->
                                FilterChip(
                                    selected = previewTab == tab,
                                    onClick = { previewTab = tab },
                                    label = { Text(tab.label) }
                                )
                            }
                            Spacer(Modifier.weight(1f))
                            cachedResult?.let { res ->
                                Surface(
                                    color = androidx.compose.ui.graphics.Color(0xFF243044),
                                    shape = RoundedCornerShape(6.dp)
                                ) {
                                    Text(
                                        "${res.meta.detectedLanguage.uppercase()} → EN · ${res.meta.translationProviderId}",
                                        style = MaterialTheme.typography.labelSmall,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }

                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .background(androidx.compose.ui.graphics.Color(0xFF0D0F13)),
                            contentAlignment = Alignment.Center
                        ) {
                            when (previewTab) {
                                TranslationPreviewTab.ORIGINAL -> {
                                    if (origReq != null) {
                                        AsyncImage(model = origReq, contentDescription = "Original", contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
                                    } else Text("Original image unavailable")
                                }
                                TranslationPreviewTab.TRANSLATED -> {
                                    if (transReq != null) {
                                        AsyncImage(model = transReq, contentDescription = "Translated", contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
                                    } else Text("Not translated yet. Click Translate Page.", color = androidx.compose.ui.graphics.Color(0xFF9BA5B4))
                                }
                                TranslationPreviewTab.SIDE_BY_SIDE -> {
                                    Row(Modifier.fillMaxSize().padding(6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Column(Modifier.weight(1f).fillMaxHeight(), horizontalAlignment = Alignment.CenterHorizontally) {
                                            Text("Original", style = MaterialTheme.typography.labelSmall, color = androidx.compose.ui.graphics.Color(0xFF9BA5B4))
                                            Spacer(Modifier.height(4.dp))
                                            if (origReq != null) {
                                                AsyncImage(model = origReq, contentDescription = "Original", contentScale = ContentScale.Fit, modifier = Modifier.weight(1f).fillMaxWidth())
                                            }
                                        }
                                        Column(Modifier.weight(1f).fillMaxHeight(), horizontalAlignment = Alignment.CenterHorizontally) {
                                            Text("Translated (English)", style = MaterialTheme.typography.labelSmall, color = androidx.compose.ui.graphics.Color(0xFF9BA5B4))
                                            Spacer(Modifier.height(4.dp))
                                            if (transReq != null) {
                                                AsyncImage(model = transReq, contentDescription = "Translated", contentScale = ContentScale.Fit, modifier = Modifier.weight(1f).fillMaxWidth())
                                            } else {
                                                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                                                    Text("Click Translate Page", style = MaterialTheme.typography.bodySmall, color = androidx.compose.ui.graphics.Color(0xFF7D8898))
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                            if (isTranslatingPage) {
                                Surface(
                                    color = androidx.compose.ui.graphics.Color(0xD914161A),
                                    shape = RoundedCornerShape(10.dp)
                                ) {
                                    Row(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                                        Text(serviceStatus ?: statusMessage ?: "Translating...", style = MaterialTheme.typography.bodySmall)
                                    }
                                }
                            }
                        }

                        // Action bar
                        Spacer(Modifier.height(10.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Button(
                                enabled = !isTranslatingPage,
                                onClick = { onTranslateCurrentPage(false) }
                            ) {
                                Icon(Icons.Rounded.Translate, null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(if (cachedResult == null) "Translate Page" else "Open Cached / Retry")
                            }
                            if (cachedResult != null) {
                                OutlinedButton(enabled = !isTranslatingPage, onClick = { onTranslateCurrentPage(true) }) {
                                    Text("Re-translate")
                                }
                                OutlinedButton(onClick = onSaveTranslatedPage) {
                                    Icon(Icons.Rounded.Download, null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("Save PNG")
                                }
                                OutlinedButton(onClick = onRemoveTranslatedPage) {
                                    Icon(Icons.Rounded.DeleteOutline, null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("Remove")
                                }
                            }
                            if (chapterProgress != null && chapterProgress.currentStage != "DONE" && chapterProgress.currentStage != "CANCELLED") {
                                OutlinedButton(onClick = onCancelChapter) {
                                    Text("Cancel (${chapterProgress.completed}/${chapterProgress.total})")
                                }
                            } else {
                                OutlinedButton(enabled = !isTranslatingPage, onClick = onTranslateChapter) {
                                    Text("Translate Chapter")
                                }
                            }
                            if (onExportTranslatedCbz != null) {
                                OutlinedButton(enabled = !isTranslatingPage, onClick = { onExportTranslatedCbz(false) }) {
                                    Icon(Icons.Rounded.Archive, null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("Export Translated CBZ")
                                }
                                OutlinedButton(enabled = !isTranslatingPage, onClick = { onExportTranslatedCbz(true) }) {
                                    Icon(Icons.Rounded.Palette, null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("Export Trans+Color CBZ")
                                }
                            }
                        }

                        val bannerErr = errorMessage ?: chapterProgress?.lastError
                        if (!bannerErr.isNullOrBlank()) {
                            Spacer(Modifier.height(8.dp))
                            Surface(color = androidx.compose.ui.graphics.Color(0xFF422024), shape = RoundedCornerShape(6.dp), modifier = Modifier.fillMaxWidth()) {
                                Text(bannerErr, color = androidx.compose.ui.graphics.Color(0xFFFFB4AB), style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(10.dp))
                            }
                        } else if (chapterProgress != null) {
                            Spacer(Modifier.height(8.dp))
                            Text(
                                "Chapter batch: ${chapterProgress.currentStage} · ${chapterProgress.completed}/${chapterProgress.total} done" +
                                    if (chapterProgress.failed > 0) " (${chapterProgress.failed} failed)" else "",
                                style = MaterialTheme.typography.bodySmall,
                                color = androidx.compose.ui.graphics.Color(0xFF9BA5B4)
                            )
                        } else if (!statusMessage.isNullOrBlank()) {
                            Spacer(Modifier.height(8.dp))
                            Text(statusMessage, style = MaterialTheme.typography.bodySmall, color = androidx.compose.ui.graphics.Color(0xFF8CC5FF))
                        }
                    }

                    VerticalDivider(color = androidx.compose.ui.graphics.Color(0xFF2D333E))

                    // Right sidebar
                    Column(Modifier.weight(1f).fillMaxHeight().padding(14.dp)) {
                        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            TranslationSidebarTab.entries.forEach { tab ->
                                FilterChip(
                                    selected = sidebarTab == tab,
                                    onClick = { sidebarTab = tab },
                                    label = { Text(tab.label) }
                                )
                            }
                        }
                        Spacer(Modifier.height(10.dp))

                        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            when (sidebarTab) {
                                TranslationSidebarTab.TRANSLATE -> {
                                    Text("Translation Mode", style = MaterialTheme.typography.labelLarge)
                                    DesktopTranslationMode.entries.forEach { mode ->
                                        Surface(
                                            shape = RoundedCornerShape(8.dp),
                                            border = BorderStroke(
                                                1.dp,
                                                if (currentMode == mode) MaterialTheme.colorScheme.primary else androidx.compose.ui.graphics.Color(0xFF2D333E)
                                            ),
                                            color = if (currentMode == mode) androidx.compose.ui.graphics.Color(0xFF1F2A3C) else androidx.compose.ui.graphics.Color(0xFF1A1E25),
                                            modifier = Modifier.fillMaxWidth().clickable {
                                                onSettingsChanged(appSettings.copy(translationMode = mode.name))
                                            }
                                        ) {
                                            Column(Modifier.padding(10.dp)) {
                                                Text(mode.label, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                                                Text(mode.subtitle, style = MaterialTheme.typography.bodySmall, color = androidx.compose.ui.graphics.Color(0xFF9BA5B4))
                                            }
                                        }
                                    }

                                    Spacer(Modifier.height(6.dp))
                                    Text("Source Language Hint", style = MaterialTheme.typography.labelLarge)
                                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        listOf("auto" to "Auto", "ja" to "Japanese", "ko" to "Korean", "zh" to "Chinese").forEach { (code, label) ->
                                            FilterChip(
                                                selected = appSettings.translationSourceLang == code,
                                                onClick = { onSettingsChanged(appSettings.copy(translationSourceLang = code)) },
                                                label = { Text(label) }
                                            )
                                        }
                                    }

                                    Spacer(Modifier.height(6.dp))
                                    Text("Target Language", style = MaterialTheme.typography.labelLarge)
                                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        listOf(
                                            "en" to "English",
                                            "id" to "Indonesian",
                                            "es" to "Spanish",
                                            "pt" to "Portuguese",
                                            "fr" to "French",
                                            "vi" to "Vietnamese",
                                            "ar" to "Arabic",
                                            "tr" to "Turkish",
                                            "ru" to "Russian",
                                            "th" to "Thai"
                                        ).forEach { (code, label) ->
                                            FilterChip(
                                                selected = appSettings.translationTargetLanguage == code,
                                                onClick = { onSettingsChanged(appSettings.copy(translationTargetLanguage = code)) },
                                                label = { Text("$label ($code)") }
                                            )
                                        }
                                    }
                                    Text(
                                        com.margacis2.kotatsu.companion.core.translation.SharedTranslationCatalog.targetLanguageCoverageSummary(appSettings.translationTargetLanguage),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary
                                    )

                                    cachedResult?.meta?.inpaintingFallbackNote?.let { note ->
                                        Surface(color = androidx.compose.ui.graphics.Color(0xFF2B261A), shape = RoundedCornerShape(8.dp), modifier = Modifier.fillMaxWidth()) {
                                            Text(note, style = MaterialTheme.typography.bodySmall, color = androidx.compose.ui.graphics.Color(0xFFEBD08A), modifier = Modifier.padding(10.dp))
                                        }
                                    }

                                    val readyCount = modelStates.values.count { it is TranslationModelState.Ready }
                                    Surface(color = androidx.compose.ui.graphics.Color(0xFF1A1E25), shape = RoundedCornerShape(8.dp), modifier = Modifier.fillMaxWidth()) {
                                        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                            Text("Installed Models: $readyCount / ${modelStates.size}", style = MaterialTheme.typography.labelMedium)
                                            Text(
                                                "For offline translation download: 1 Detector (RT-DETR v4-S, 11.1 MB), 1 OCR (Manga-OCR / Korean / CJK), 1 Translator (OPUS-MT), and optionally LaMa Inpainting (59.8 MB).",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = androidx.compose.ui.graphics.Color(0xFF9BA5B4)
                                            )
                                            if (cachedResult != null) {
                                                Spacer(Modifier.height(4.dp))
                                                OutlinedButton(onClick = {
                                                    onRemoveTranslatedPage()
                                                    modelNote = "Removed translated output for this page."
                                                }) {
                                                    Text("Remove / Clear Page Translation")
                                                }
                                            }
                                        }
                                    }
                                }

                                TranslationSidebarTab.DIALOGUE -> {
                                    val regs = cachedResult?.meta?.regions.orEmpty()
                                    if (regs.isEmpty()) {
                                        Text("No translated dialogue for this page yet.", style = MaterialTheme.typography.bodySmall, color = androidx.compose.ui.graphics.Color(0xFF9BA5B4))
                                    } else {
                                        regs.forEachIndexed { idx, r ->
                                            Surface(color = androidx.compose.ui.graphics.Color(0xFF1B1F27), shape = RoundedCornerShape(8.dp), modifier = Modifier.fillMaxWidth()) {
                                                Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                                    Text("#${idx + 1} · ${r.sourceLanguage.uppercase()} · ${r.translationProviderId}", style = MaterialTheme.typography.labelSmall, color = androidx.compose.ui.graphics.Color(0xFF8CC5FF))
                                                    Text(r.sourceText, style = MaterialTheme.typography.bodySmall, color = androidx.compose.ui.graphics.Color(0xFFAEB7C4))
                                                    Text(r.translatedText, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                                                }
                                            }
                                        }
                                    }
                                }

                                TranslationSidebarTab.MODELS -> {
                                    if (!modelNote.isNullOrBlank()) {
                                        Text(modelNote!!, style = MaterialTheme.typography.bodySmall, color = androidx.compose.ui.graphics.Color(0xFF8CC5FF))
                                    }
                                    val freeGb = translationService.modelManager.freeDiskSpaceBytes() / (1024.0 * 1024.0 * 1024.0)
                                    Text("Free disk: ${"%.1f".format(freeGb)} GB · Folder: ~/.kotatsu-desktop.fork/models/translation", style = MaterialTheme.typography.labelSmall, color = androidx.compose.ui.graphics.Color(0xFF9BA5B4))
                                    SharedTranslationPurpose.entries.forEach { purpose ->
                                        Text(purpose.label, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 6.dp))
                                        translationService.modelManager.modelsForPurpose(purpose).forEach { spec ->
                                            val st = modelStates[spec.id] ?: TranslationModelState.NotInstalled
                                            val sizeMb = "%.1f MB".format(spec.expectedSizeBytes / (1024.0 * 1024.0))
                                            Surface(
                                                color = androidx.compose.ui.graphics.Color(0xFF1A1E25),
                                                shape = RoundedCornerShape(8.dp),
                                                border = BorderStroke(1.dp, androidx.compose.ui.graphics.Color(0xFF2D333E)),
                                                modifier = Modifier.fillMaxWidth()
                                            ) {
                                                Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                                                        Column(Modifier.weight(1f)) {
                                                            Text(spec.name, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                                                            Text("${spec.tier.label} · $sizeMb · ${spec.supportedLanguages}", style = MaterialTheme.typography.labelSmall, color = androidx.compose.ui.graphics.Color(0xFF9BA5B4))
                                                        }
                                                        Spacer(Modifier.width(8.dp))
                                                        when (st) {
                                                            is TranslationModelState.Ready -> {
                                                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                                                    Icon(Icons.Rounded.CheckCircle, null, tint = androidx.compose.ui.graphics.Color(0xFF5AD488), modifier = Modifier.size(18.dp))
                                                                    TextButton(onClick = { translationService.modelManager.deleteModel(spec.id) }) { Text("Delete") }
                                                                }
                                                            }
                                                            is TranslationModelState.Downloading -> {
                                                                Text("${(st.progress * 100).toInt()}%", style = MaterialTheme.typography.labelSmall)
                                                            }
                                                            is TranslationModelState.Verifying -> {
                                                                Text("SHA-256...", style = MaterialTheme.typography.labelSmall)
                                                            }
                                                            else -> {
                                                                Button(onClick = {
                                                                    scope.launch {
                                                                        modelNote = "Downloading ${spec.name}..."
                                                                        val r = translationService.modelManager.downloadModel(spec.id)
                                                                        modelNote = r.fold(
                                                                            onSuccess = { "${spec.name} ready (SHA-256 verified)." },
                                                                            onFailure = { "Error: ${it.message}" }
                                                                        )
                                                                    }
                                                                }) { Text("Download") }
                                                            }
                                                        }
                                                    }
                                                    if (st is TranslationModelState.Downloading) {
                                                        LinearProgressIndicator(progress = { st.progress }, modifier = Modifier.fillMaxWidth())
                                                    } else if (st is TranslationModelState.Error) {
                                                        Text(st.message, style = MaterialTheme.typography.labelSmall, color = androidx.compose.ui.graphics.Color(0xFFFFB4AB))
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }

                                TranslationSidebarTab.API -> {
                                    Text("OpenAI-Compatible or Local Ollama Endpoint", style = MaterialTheme.typography.labelLarge)
                                    Surface(
                                        color = androidx.compose.ui.graphics.Color(0xFF1A1E25),
                                        shape = RoundedCornerShape(8.dp),
                                        border = BorderStroke(1.dp, androidx.compose.ui.graphics.Color(0xFF2D333E)),
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                                                Column(Modifier.weight(1f)) {
                                                    Text("Free Online OCR Translator (No API Key)", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                                                    Text("Translates locally extracted OCR text using free public endpoints", style = MaterialTheme.typography.labelSmall, color = androidx.compose.ui.graphics.Color(0xFF9BA5B4))
                                                }
                                                Switch(
                                                    checked = appSettings.freeOnlineTranslateEnabled,
                                                    onCheckedChange = { onSettingsChanged(appSettings.copy(freeOnlineTranslateEnabled = it)) }
                                                )
                                            }
                                            if (appSettings.freeOnlineTranslateEnabled) {
                                                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                                    com.margacis2.kotatsu.companion.core.translation.FreeOnlineProvider.entries.forEach { p ->
                                                        FilterChip(
                                                            selected = appSettings.freeOnlineTranslateProvider == p.id,
                                                            onClick = { onSettingsChanged(appSettings.copy(freeOnlineTranslateProvider = p.id)) },
                                                            label = { Text(p.label) }
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }
                                    Text(
                                        "Examples: https://api.openai.com/v1/chat/completions or http://127.0.0.1:11434/v1/chat/completions (Ollama). Keys are stored locally in your Kotatsu settings and never logged.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = androidx.compose.ui.graphics.Color(0xFF9BA5B4)
                                    )
                                    OutlinedTextField(
                                        value = endpointDraft,
                                        onValueChange = { endpointDraft = it },
                                        label = { Text("Endpoint URL") },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                    OutlinedTextField(
                                        value = modelDraft,
                                        onValueChange = { modelDraft = it },
                                        label = { Text("Model name") },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                    OutlinedTextField(
                                        value = keyDraft,
                                        onValueChange = { keyDraft = it },
                                        label = { Text("API Key (optional for local Ollama)") },
                                        singleLine = true,
                                        visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
                                        trailingIcon = {
                                            IconButton(onClick = { showKey = !showKey }) {
                                                Icon(if (showKey) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility, contentDescription = null)
                                            }
                                        },
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Checkbox(
                                            checked = appSettings.translationAllowOfflineFallback,
                                            onCheckedChange = { onSettingsChanged(appSettings.copy(translationAllowOfflineFallback = it)) }
                                        )
                                        Text("Allow offline OPUS-MT fallback if Online API fails", style = MaterialTheme.typography.bodySmall)
                                    }
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Button(onClick = {
                                            onSettingsChanged(
                                                appSettings.copy(
                                                    translationOnlineEndpoint = endpointDraft.trim(),
                                                    translationOnlineModel = modelDraft.trim().ifEmpty { "gpt-4o-mini" },
                                                    translationOnlineApiKey = keyDraft.trim()
                                                )
                                            )
                                            apiTestStatus = "Saved API settings."
                                        }) { Text("Save") }
                                        OutlinedButton(enabled = !isTestingApi, onClick = {
                                            scope.launch {
                                                isTestingApi = true
                                                apiTestStatus = "Testing endpoint..."
                                                val res = DesktopOnlineApiTranslator.testConnection(endpointDraft, modelDraft, keyDraft)
                                                apiTestStatus = if (res.ok) res.message else "Error: ${res.message}"
                                                isTestingApi = false
                                            }
                                        }) { Text(if (isTestingApi) "Testing..." else "Test API") }
                                    }
                                    if (!apiTestStatus.isNullOrBlank()) {
                                        Text(
                                            apiTestStatus!!,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = if (apiTestStatus!!.startsWith("Error")) androidx.compose.ui.graphics.Color(0xFFFFB4AB) else androidx.compose.ui.graphics.Color(0xFF5AD488)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
