package com.margacis2.kotatsu.android.feature.ai

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.margacis2.kotatsu.android.core.ai.*
import com.margacis2.kotatsu.android.core.common.*
import com.margacis2.kotatsu.android.core.database.KotatsuAndroidDatabase
import com.margacis2.kotatsu.android.core.design.*
import com.margacis2.kotatsu.android.core.network.AndroidNetworkStack
import com.margacis2.kotatsu.android.core.parser.AndroidMangaRepository
import com.margacis2.kotatsu.android.core.reader.ReaderPageSource
import com.kishore.kotatsu.companion.core.colorization.*
import kotlinx.coroutines.launch
import java.io.File

private enum class StudioCompareMode(val label: String) {
    SIDE_BY_SIDE("Side by Side"),
    SLIDER("Before / After Slider"),
    COLORIZED("AI Result Only"),
    ORIGINAL("Original B&W")
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ColorizationStudioScreen(
    db: KotatsuAndroidDatabase,
    networkStack: AndroidNetworkStack,
    mangaRepo: AndroidMangaRepository,
    colorManager: AndroidColorizationManager,
    panelDetector: AndroidPanelDetector,
    translationManager: MangaTranslationManager? = null,
    initialTab: Int = 0,
    onBack: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val resolvedTranslationManager = remember(translationManager) {
        translationManager ?: MangaTranslationManager.getInstance(context)
    }
    val scope = rememberCoroutineScope()
    val settings by db.settings.collectAsState()
    val modelStates by colorManager.modelStates.collectAsState()
    val panelStatuses by panelDetector.modelManager.statuses.collectAsState()
    val lastDiag by colorManager.lastDiagnostics.collectAsState()
    val lastProviderNote by colorManager.lastProviderNote.collectAsState()
    val chapterProgressMap by colorManager.chapterProgress.collectAsState()
    val mangaList by db.mangaList.collectAsState()
    val chaptersMap by db.chaptersByManga.collectAsState()

    val hw = remember { colorManager.inspectDeviceHardware() }
    var activeTab by remember(initialTab) { mutableIntStateOf(initialTab.coerceIn(0, 2)) }
    val visibleChapters = remember(chaptersMap, settings.hiddenStudioChapterIds) {
        chaptersMap.values.flatten().filter { it.chapterId !in settings.hiddenStudioChapterIds }.take(25)
    }
    var selectedChapterId by remember {
        val offlineCh = visibleChapters.firstOrNull { it.isLocallyAvailable }
        mutableLongStateOf(offlineCh?.chapterId ?: visibleChapters.firstOrNull()?.chapterId ?: 0L)
    }
    var pageIndex by remember { mutableIntStateOf(0) }
    LaunchedEffect(visibleChapters) {
        if (visibleChapters.none { it.chapterId == selectedChapterId }) {
            selectedChapterId = visibleChapters.firstOrNull { it.isLocallyAvailable }?.chapterId
                ?: visibleChapters.firstOrNull()?.chapterId ?: 0L
            pageIndex = 0
        }
    }
    fun removeChapterFromStudio(chapterId: Long) {
        val nextHidden = settings.hiddenStudioChapterIds + chapterId
        val nextVisible = chaptersMap.values.flatten().filter { it.chapterId !in nextHidden }.take(25)
        db.updateSettings(settings.copy(hiddenStudioChapterIds = nextHidden))
        if (selectedChapterId == chapterId) {
            selectedChapterId = nextVisible.firstOrNull { it.isLocallyAvailable }?.chapterId
                ?: nextVisible.firstOrNull()?.chapterId ?: 0L
            pageIndex = 0
        }
    }
    fun restoreHiddenStudioChapters() {
        db.updateSettings(settings.copy(hiddenStudioChapterIds = emptySet()))
    }
    var compareMode by remember { mutableStateOf(StudioCompareMode.SIDE_BY_SIDE) }
    var sliderSplit by remember { mutableFloatStateOf(0.5f) }
    var colorizeTranslatedVariant by remember { mutableStateOf(false) }

    var origBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var colorBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var pageCount by remember { mutableIntStateOf(0) }
    var currentColorFile by remember { mutableStateOf<File?>(null) }
    var runningPageAi by remember { mutableStateOf(false) }
    var statusBanner by remember { mutableStateOf<String?>(null) }
    var activePageSource by remember { mutableStateOf<ReaderPageSource?>(null) }

    val selectedPair = remember(mangaList, chaptersMap, selectedChapterId) {
        chaptersMap.entries.firstNotNullOfOrNull { (mId, list) ->
            val ch = list.firstOrNull { it.chapterId == selectedChapterId } ?: return@firstNotNullOfOrNull null
            val m = mangaList.firstOrNull { it.mangaId == mId } ?: return@firstNotNullOfOrNull null
            m to ch
        }
    }

    val cbzExportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/x-cbz")
    ) { uri ->
        val pair = selectedPair ?: return@rememberLauncherForActivityResult
        val src = activePageSource ?: return@rememberLauncherForActivityResult
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            colorManager.exportColorizedChapterToCbzUri(
                manga = pair.first,
                chapter = pair.second,
                totalPages = src.pageCount,
                targetUri = uri,
                pageKeyProvider = { idx -> src.pageStableKey(idx) },
                pageBytesLoader = { idx -> src.loadPageBytes(idx) },
                identityProvider = { idx, _ ->
                    val h = src.getOrComputePageContentSha256(idx)
                    colorManager.buildTaskIdentity(pair.first.mangaId, src.chapter, idx, h, settings)
                }
            ).onSuccess { coloredCount ->
                statusBanner = "Exported chapter CBZ ($coloredCount AI-colorized pages included)."
            }.onFailure { err ->
                statusBanner = "CBZ export failed: ${err.message}"
            }
        }
    }

    LaunchedEffect(selectedPair?.second?.chapterId) {
        activePageSource?.close()
        activePageSource = null
        val ch = selectedPair?.second ?: return@LaunchedEffect
        ReaderPageSource.open(context, ch, networkStack, mangaRepo).onSuccess { src ->
            activePageSource = src
            pageCount = src.pageCount
            pageIndex = pageIndex.coerceIn(0, (src.pageCount - 1).coerceAtLeast(0))
        }.onFailure {
            statusBanner = it.message
        }
    }

    DisposableEffect(Unit) {
        onDispose { activePageSource?.close() }
    }

    val completionEpoch by colorManager.completionEpoch.collectAsState()

    val trCompletionEpoch by resolvedTranslationManager.completionEpoch.collectAsState()

    LaunchedEffect(activePageSource, pageIndex, colorizeTranslatedVariant, settings.activeColorModelId, settings.colorPresetName, settings.colorStyleName, settings.aiPerformanceProfileName, completionEpoch, trCompletionEpoch) {
        val src = activePageSource ?: return@LaunchedEffect
        if (pageIndex !in 0 until src.pageCount) return@LaunchedEffect
        val key = src.pageStableKey(pageIndex)
        if (colorizeTranslatedVariant) {
            val transFile = resolvedTranslationManager.resolveBestTranslatedFile(key)
            origBitmap = transFile?.let { BitmapFactory.decodeFile(it.absolutePath) }
                ?: src.loadPageBitmap(pageIndex, colorizedOverrideFile = null, maxDimension = 1400)
            val trSrc = resolvedTranslationManager.resolveTranslatedColorizeSource(key)
            if (trSrc != null) {
                val (baseFile, isTextFree) = trSrc
                val baseSha = resolvedTranslationManager.cachedFileSha256Hex(baseFile)
                val id = colorManager.buildTaskIdentity(
                    src.chapter.mangaId, src.chapter, pageIndex, baseSha, settings,
                    sourceVariant = ColorizationTaskIdentity.SOURCE_TRANSLATED
                )
                val cachedComp = if (isTextFree) resolvedTranslationManager.resolveCachedTranslatedColorizedFile(key, id.configDirKey()) else null
                val cachedBase = colorManager.resolveBestColorizedFile(src.chapter, pageIndex, key, identity = id)
                val resolved = cachedComp ?: if (cachedBase != null && isTextFree) {
                    resolvedTranslationManager.compositeTranslatedTextOntoColorizedFile(key, cachedBase, id.configDirKey(), settings).getOrNull()
                } else cachedBase
                currentColorFile = resolved
                colorBitmap = resolved?.let { BitmapFactory.decodeFile(it.absolutePath) }
            } else {
                currentColorFile = null
                colorBitmap = null
            }
        } else {
            origBitmap = src.loadPageBitmap(pageIndex, colorizedOverrideFile = null, maxDimension = 1400)
            val sha = src.getOrComputePageContentSha256(pageIndex)
            val id = colorManager.buildTaskIdentity(
                src.chapter.mangaId, src.chapter, pageIndex, sha, settings,
                sourceVariant = ColorizationTaskIdentity.SOURCE_ORIGINAL
            )
            val cached = colorManager.resolveBestColorizedFile(src.chapter, pageIndex, key, identity = id)
            currentColorFile = cached
            colorBitmap = cached?.let { BitmapFactory.decodeFile(it.absolutePath) }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("AI Colorization & Panel Studio") },
                navigationIcon = {
                    if (onBack != null) IconButton(onClick = onBack) { Icon(AppIcons.ArrowBack, "Back") }
                }
            )
        }
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            TabRow(selectedTabIndex = activeTab) {
                Tab(selected = activeTab == 0, onClick = { activeTab = 0 }, text = { Text("Color Studio", maxLines = 1) })
                Tab(selected = activeTab == 1, onClick = { activeTab = 1 }, text = { Text("Color Models", maxLines = 1) })
                Tab(selected = activeTab == 2, onClick = { activeTab = 2 }, text = { Text("Translator", maxLines = 1) })
            }

            if (activeTab == 2) {
                TranslationStudioTab(
                    db = db,
                    translationManager = resolvedTranslationManager,
                    activePageSource = activePageSource,
                    selectedPair = selectedPair,
                    pageIndex = pageIndex,
                    pageCount = pageCount,
                    onPageIndexChange = { pageIndex = it },
                    visibleChapters = visibleChapters,
                    selectedChapterId = selectedChapterId,
                    onSelectChapter = { chId -> selectedChapterId = chId; pageIndex = 0 },
                    onRemoveChapter = ::removeChapterFromStudio,
                    hiddenCount = settings.hiddenStudioChapterIds.size,
                    onRestoreHidden = ::restoreHiddenStudioChapters
                )
            } else if (activeTab == 0) {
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
                        EditorialCard {
                            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        selectedPair?.let { "${it.first.title} — ${it.second.title}" }
                                            ?: "Download, import, or restore a chapter to preview AI colorization",
                                        style = MaterialTheme.typography.titleSmall,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f)
                                    )
                                    if (selectedPair != null) {
                                        IconButton(
                                            onClick = {
                                                removeChapterFromStudio(selectedPair.second.chapterId)
                                                statusBanner = "Removed '${selectedPair.first.title}' from AI Studio (library kept intact)."
                                            },
                                            modifier = Modifier.size(32.dp)
                                        ) {
                                            Icon(AppIcons.Close, contentDescription = "Remove from Studio", modifier = Modifier.size(18.dp))
                                        }
                                    }
                                }
                                if (visibleChapters.isNotEmpty() || settings.hiddenStudioChapterIds.isNotEmpty()) {
                                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                        items(visibleChapters, key = { it.chapterId }) { ch ->
                                            InputChip(
                                                selected = ch.chapterId == selectedChapterId,
                                                onClick = { selectedChapterId = ch.chapterId; pageIndex = 0 },
                                                label = { Text(ch.title.take(18)) },
                                                trailingIcon = {
                                                    Icon(
                                                        AppIcons.Close,
                                                        contentDescription = "Remove chapter from Studio",
                                                        modifier = Modifier.size(16.dp).clickable {
                                                            removeChapterFromStudio(ch.chapterId)
                                                            statusBanner = "Removed '${ch.title}' from AI Studio."
                                                        }
                                                    )
                                                }
                                            )
                                        }
                                        if (settings.hiddenStudioChapterIds.isNotEmpty()) {
                                            item {
                                                AssistChip(
                                                    onClick = {
                                                        restoreHiddenStudioChapters()
                                                        statusBanner = "Restored hidden studio chapters."
                                                    },
                                                    label = { Text("Restore (${settings.hiddenStudioChapterIds.size})") }
                                                )
                                            }
                                        }
                                    }
                                }
                                if (pageCount > 0) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        OutlinedButton(enabled = pageIndex > 0, onClick = { pageIndex-- }) { Text("Prev") }
                                        Text("Page ${pageIndex + 1} / $pageCount", style = MaterialTheme.typography.labelLarge)
                                        OutlinedButton(enabled = pageIndex < pageCount - 1, onClick = { pageIndex++ }) { Text("Next") }
                                    }
                                }
                            }
                        }
                    }

                    item {
                        EditorialCard {
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    item {
                                        FilterChip(
                                            selected = !colorizeTranslatedVariant,
                                            onClick = { colorizeTranslatedVariant = false },
                                            label = { Text("Source: Original") }
                                        )
                                    }
                                    item {
                                        FilterChip(
                                            selected = colorizeTranslatedVariant,
                                            onClick = { colorizeTranslatedVariant = true },
                                            label = { Text("Source: Translated") }
                                        )
                                    }
                                }
                                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    items(StudioCompareMode.entries) { mode ->
                                        FilterChip(
                                            selected = compareMode == mode,
                                            onClick = { compareMode = mode },
                                            label = { Text(mode.label) }
                                        )
                                    }
                                }

                                when (compareMode) {
                                    StudioCompareMode.SIDE_BY_SIDE -> {
                                        Row(
                                            modifier = Modifier.fillMaxWidth().height(310.dp),
                                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                                        ) {
                                            Box(Modifier.weight(1f).fillMaxHeight()) {
                                                origBitmap?.let { bmp ->
                                                    Image(bmp.asImageBitmap(), "Original", contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
                                                }
                                                Text("Original", style = MaterialTheme.typography.labelSmall, modifier = Modifier.align(Alignment.TopStart).padding(4.dp))
                                            }
                                            Box(Modifier.weight(1f).fillMaxHeight()) {
                                                val target = colorBitmap ?: origBitmap
                                                target?.let { bmp ->
                                                    Image(bmp.asImageBitmap(), "AI Colorized", contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
                                                }
                                                Text(
                                                    if (colorBitmap != null) "AI Colored" else "Not Generated",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.primary,
                                                    modifier = Modifier.align(Alignment.TopStart).padding(4.dp)
                                                )
                                            }
                                        }
                                    }
                                    StudioCompareMode.SLIDER -> {
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .height(320.dp)
                                                .pointerInput(Unit) {
                                                    detectHorizontalDragGestures { change, dragAmount ->
                                                        change.consume()
                                                        sliderSplit = (sliderSplit + dragAmount / size.width.toFloat()).coerceIn(0.05f, 0.95f)
                                                    }
                                                }
                                        ) {
                                            origBitmap?.let {
                                                Image(it.asImageBitmap(), "Original", contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
                                            }
                                            colorBitmap?.let { colored ->
                                                val rightClipShape = remember(sliderSplit) {
                                                    object : Shape {
                                                        override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline =
                                                            Outline.Rectangle(Rect(size.width * sliderSplit, 0f, size.width, size.height))
                                                    }
                                                }
                                                Image(
                                                    colored.asImageBitmap(),
                                                    "AI Result",
                                                    contentScale = ContentScale.Fit,
                                                    modifier = Modifier
                                                        .fillMaxSize()
                                                        .clip(rightClipShape)
                                                )
                                            }
                                        }
                                        Text("Drag horizontally across image (${(sliderSplit * 100).toInt()}%)", style = MaterialTheme.typography.labelSmall)
                                    }
                                    StudioCompareMode.COLORIZED -> {
                                        Box(Modifier.fillMaxWidth().height(320.dp), contentAlignment = Alignment.Center) {
                                            (colorBitmap ?: origBitmap)?.let {
                                                Image(it.asImageBitmap(), "AI Colored", contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
                                            }
                                        }
                                    }
                                    StudioCompareMode.ORIGINAL -> {
                                        Box(Modifier.fillMaxWidth().height(320.dp), contentAlignment = Alignment.Center) {
                                            origBitmap?.let {
                                                Image(it.asImageBitmap(), "Original", contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
                                            }
                                        }
                                    }
                                }

                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(
                                        enabled = !runningPageAi && activePageSource != null,
                                        onClick = {
                                            val src = activePageSource ?: return@Button
                                            scope.launch {
                                                runningPageAi = true
                                                statusBanner = null
                                                resolvedTranslationManager.releaseIdleMemory()
                                                val key = src.pageStableKey(pageIndex)
                                                val trSrc = if (colorizeTranslatedVariant) resolvedTranslationManager.resolveTranslatedColorizeSource(key) else null
                                                if (colorizeTranslatedVariant && trSrc == null) {
                                                    statusBanner = "Translate this page first in Translator tab before colorizing its translated variant."
                                                    runningPageAi = false
                                                    return@launch
                                                }
                                                if (trSrc != null) {
                                                    val (baseFile, isTextFree) = trSrc
                                                    val bytes = baseFile.readBytes()
                                                    val sha = resolvedTranslationManager.cachedFileSha256Hex(baseFile)
                                                    val id = colorManager.buildTaskIdentity(
                                                        src.chapter.mangaId, src.chapter, pageIndex, sha, settings,
                                                        sourceVariant = ColorizationTaskIdentity.SOURCE_TRANSLATED
                                                    )
                                                    colorManager.colorizePage(key, bytes, forceReprocess = true, identity = id)
                                                        .onSuccess { coloredBase ->
                                                            val finalFile = if (isTextFree) {
                                                                resolvedTranslationManager.compositeTranslatedTextOntoColorizedFile(
                                                                    key, coloredBase, id.configDirKey(), settings
                                                                ).getOrElse { coloredBase }
                                                            } else coloredBase
                                                            currentColorFile = finalFile
                                                            colorBitmap = BitmapFactory.decodeFile(finalFile.absolutePath)
                                                            statusBanner = "Colorized translated page ${pageIndex + 1} (English text preserved)."
                                                        }
                                                        .onFailure { statusBanner = it.message }
                                                } else {
                                                    val (bytes, sha) = src.loadPageBytesWithHash(pageIndex)
                                                    val id = colorManager.buildTaskIdentity(
                                                        src.chapter.mangaId, src.chapter, pageIndex, sha, settings,
                                                        sourceVariant = ColorizationTaskIdentity.SOURCE_ORIGINAL
                                                    )
                                                    colorManager.colorizePage(key, bytes, forceReprocess = true, identity = id)
                                                        .onSuccess { out ->
                                                            currentColorFile = out
                                                            colorBitmap = BitmapFactory.decodeFile(out.absolutePath)
                                                            statusBanner = "Colorized original page ${pageIndex + 1} with ${SharedColorizationCatalog.getSpec(settings.activeColorModelId).name}."
                                                        }
                                                        .onFailure { statusBanner = it.message }
                                                }
                                                runningPageAi = false
                                            }
                                        },
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Text(if (runningPageAi) "Colorizing..." else if (colorizeTranslatedVariant) "Colorize Translated" else "Colorize This Page")
                                    }
                                    val chProgress = chapterProgressMap[selectedChapterId]
                                    OutlinedButton(
                                        enabled = activePageSource != null && selectedPair != null,
                                        onClick = {
                                            val src = activePageSource ?: return@OutlinedButton
                                            val pair = selectedPair ?: return@OutlinedButton
                                            if (chProgress?.isRunning == true) {
                                                colorManager.cancelChapterColorization(selectedChapterId)
                                            } else if (settings.colorizeInBackgroundService) {
                                                val queued = colorManager.startBackgroundChapterColorization(pair.first.mangaId, pair.second)
                                                statusBanner = if (queued) "Batch chapter running in Background Service notification." else "Download an AI model in Models tab first."
                                            } else {
                                                colorManager.startChapterColorization(
                                                    chapterId = selectedChapterId,
                                                    totalPages = src.pageCount,
                                                    pageKeyProvider = { idx -> src.pageStableKey(idx) },
                                                    pageBytesLoader = { idx -> src.loadPageBytes(idx) },
                                                    identityProvider = { idx, _ ->
                                                        val h = src.getOrComputePageContentSha256(idx)
                                                        colorManager.buildTaskIdentity(src.chapter.mangaId, src.chapter, idx, h, settings)
                                                    }
                                                )
                                            }
                                        }
                                    ) {
                                        Text(if (chProgress?.isRunning == true) "Stop (${chProgress.completed}/${chProgress.total})" else "Batch Chapter")
                                    }
                                }
                                chapterProgressMap[selectedChapterId]?.errorMessage?.takeIf { it.isNotBlank() }?.let { err ->
                                    Text(err, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                                }

                                if (currentColorFile != null) {
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        OutlinedButton(
                                            onClick = {
                                                colorManager.exportPageToGallery(currentColorFile!!, "kotatsu_color_p${pageIndex + 1}")
                                                    .onSuccess { statusBanner = "Saved PNG to Pictures/Kotatsu ($it)" }
                                                    .onFailure { statusBanner = it.message }
                                            },
                                            modifier = Modifier.weight(1f)
                                        ) { Text("Save PNG") }
                                        OutlinedButton(
                                            onClick = {
                                                val safeName = (selectedPair?.first?.title ?: "manga")
                                                    .replace(Regex("[^a-zA-Z0-9._-]"), "_") + "_colored.cbz"
                                                cbzExportLauncher.launch(safeName)
                                            },
                                            modifier = Modifier.weight(1f)
                                        ) { Text("Export CBZ") }
                                    }
                                }
                            }
                        }
                    }

                    item {
                        EditorialCard {
                            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("Style, Preset & Preprocessing", style = MaterialTheme.typography.titleMedium)
                                Text("Content Preset", style = MaterialTheme.typography.labelMedium)
                                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    items(SharedContentPreset.entries) { p ->
                                        FilterChip(
                                            selected = settings.colorPresetName == p.name,
                                            onClick = { db.updateSettings(settings.copy(colorPresetName = p.name)) },
                                            label = { Text(p.label) }
                                        )
                                    }
                                }
                                Text("Color Style", style = MaterialTheme.typography.labelMedium)
                                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    items(SharedColorStyle.entries) { st ->
                                        FilterChip(
                                            selected = settings.colorStyleName == st.name,
                                            onClick = { db.updateSettings(settings.copy(colorStyleName = st.name)) },
                                            label = { Text(st.label) }
                                        )
                                    }
                                }
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f)) {
                                        Text("Halftone Screentone Descreen", style = MaterialTheme.typography.bodyMedium)
                                        Text("Smooth dot screentones before inference", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                    Switch(
                                        checked = settings.descreenBeforeColorize,
                                        onCheckedChange = { db.updateSettings(settings.copy(descreenBeforeColorize = it)) }
                                    )
                                }
                                if (lastDiag != null) {
                                    val d = lastDiag!!
                                    Text(
                                        "Last Run: ${d.modelName} • ${d.executionProvider} • ${d.inferenceMs}ms • ${d.coloredPixelPercent}% colored",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.secondary
                                    )
                                }
                                if (lastProviderNote != null) {
                                    Text(lastProviderNote.orEmpty(), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.tertiary)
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
                    item {
                        EditorialCard {
                            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("Device Acceleration & Battery Profile", style = MaterialTheme.typography.titleMedium)
                                Text(
                                    "RAM: ${hw.availRamMb} MB free / ${hw.totalRamMb} MB • CPU Cores: ${hw.cpuCores} • NNAPI: ${if (hw.supportsNnapi) "Supported" else "No"} • Battery: ${hw.batteryPercent}%${if (hw.isCharging) " (Charging)" else ""} • Thermal: ${hw.thermalStatusLabel}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Text(
                                    "Recommended: ${hw.recommendedProfile.label} • Free storage: ${FormatUtils.formatSizeBytes(colorManager.freeStorageBytes())} • Cache: ${FormatUtils.formatSizeBytes(colorManager.totalCacheBytes())}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                Text("Performance Profile", style = MaterialTheme.typography.labelMedium)
                                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    items(AndroidAiPerformanceProfile.entries) { prof ->
                                        FilterChip(
                                            selected = settings.aiPerformanceProfileName == prof.name,
                                            onClick = { db.updateSettings(settings.copy(aiPerformanceProfileName = prof.name)) },
                                            label = { Text(prof.label) }
                                        )
                                    }
                                }
                                Text("Execution Engine", style = MaterialTheme.typography.labelMedium)
                                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    items(AndroidExecutionPreference.entries) { pref ->
                                        FilterChip(
                                            selected = settings.executionPref == pref.name,
                                            onClick = { db.updateSettings(settings.copy(executionPref = pref.name)) },
                                            label = { Text(pref.label) }
                                        )
                                    }
                                }
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f)) {
                                        Text("Run Batch Colorization as Background Service", style = MaterialTheme.typography.bodyMedium)
                                        Text("Continues smoothly when switching apps or locking screen", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                    Switch(
                                        checked = settings.colorizeInBackgroundService,
                                        onCheckedChange = { db.updateSettings(settings.copy(colorizeInBackgroundService = it)) }
                                    )
                                }
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                    Text("Auto-Colorize Ahead in Reader")
                                    Switch(
                                        checked = settings.autoColorizeEnabled,
                                        onCheckedChange = { db.updateSettings(settings.copy(autoColorizeEnabled = it)) }
                                    )
                                }
                                OutlinedButton(onClick = {
                                    scope.launch {
                                        colorManager.clearColorizedCache()
                                        colorBitmap = null
                                        currentColorFile = null
                                        statusBanner = "Cleared AI colorization cache (models kept)."
                                    }
                                }) { Text("Clear AI Image Cache") }
                            }
                        }
                    }

                    item { Text("AI Panel Detection Models", style = MaterialTheme.typography.titleMedium) }
                    items(AndroidPanelModelVariant.entries, key = { it.id }) { variant ->
                        val st = panelStatuses[variant] ?: AndroidPanelModelStatus.NotInstalled
                        val isActive = settings.selectedPanelModelId == variant.id
                        EditorialCard {
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Column(Modifier.weight(1f)) {
                                        Text(variant.displayName, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                                        Text("${variant.sizeLabel} • ${variant.description}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                    if (isActive && st is AndroidPanelModelStatus.Installed) {
                                        Badge { Text("Active") }
                                    }
                                }
                                when (st) {
                                    is AndroidPanelModelStatus.Downloading -> {
                                        LinearProgressIndicator(progress = { st.progress }, modifier = Modifier.fillMaxWidth())
                                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                            Text(
                                                "${FormatUtils.formatSizeBytes(st.downloadedBytes)} / ${FormatUtils.formatSizeBytes(st.totalBytes)}${if (st.speedBytesPerSec > 0) " • ${FormatUtils.formatSizeBytes(st.speedBytesPerSec)}/s" else ""}",
                                                style = MaterialTheme.typography.labelSmall
                                            )
                                            TextButton(onClick = { panelDetector.modelManager.cancelDownload(variant) }) { Text("Cancel") }
                                        }
                                    }
                                    is AndroidPanelModelStatus.Installed -> {
                                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            Button(onClick = { db.updateSettings(settings.copy(selectedPanelModelId = variant.id)) }) {
                                                Text(if (isActive) "Selected" else "Use Model")
                                            }
                                            OutlinedButton(onClick = { scope.launch { panelDetector.modelManager.deleteModel(variant) } }) {
                                                Text("Delete")
                                            }
                                        }
                                    }
                                    is AndroidPanelModelStatus.Error -> {
                                        Text(st.message, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                                        Button(onClick = { scope.launch { panelDetector.modelManager.downloadModel(variant) } }) { Text("Retry") }
                                    }
                                    AndroidPanelModelStatus.NotInstalled -> {
                                        Button(onClick = { scope.launch { panelDetector.modelManager.downloadModel(variant) } }) { Text("Download (${variant.sizeLabel})") }
                                    }
                                }
                            }
                        }
                    }

                    val installedCount = colorManager.availableModels.count { modelStates[it.id] is AndroidModelDownloadState.Installed }
                    item { Text("AI Colorization Models (${colorManager.availableModels.size} • $installedCount installed)", style = MaterialTheme.typography.titleMedium) }
                    items(colorManager.availableModels, key = { it.id }) { spec ->
                        val st = modelStates[spec.id] ?: AndroidModelDownloadState.NotInstalled
                        val isActive = settings.activeColorModelId == spec.id
                        val ramWarn = hw.totalRamMb in 1..6000 && spec.expectedSizeBytes >= 140L * 1024 * 1024
                        EditorialCard {
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f)) {
                                        Text(spec.name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                                        Text(
                                            "${spec.tier.label} • ${spec.formatLabel} • ${FormatUtils.formatSizeBytes(spec.expectedSizeBytes)} • ≥${spec.minRamGb}GB RAM",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.primary
                                        )
                                    }
                                    if (isActive && st is AndroidModelDownloadState.Installed) {
                                        Badge { Text("Active") }
                                    }
                                }
                                Text(spec.description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                if (ramWarn && st !is AndroidModelDownloadState.Installed) {
                                    Text(
                                        "Large model for ${hw.totalRamMb / 1024}GB RAM devices — Balanced lightweight models run faster cleanly.",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.tertiary
                                    )
                                }
                                when (st) {
                                    is AndroidModelDownloadState.Downloading -> {
                                        val pct = if (st.totalBytes > 0L) (st.downloadedBytes.toFloat() / st.totalBytes).coerceIn(0f, 1f) else 0f
                                        LinearProgressIndicator(progress = { pct }, modifier = Modifier.fillMaxWidth())
                                        Row(horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                                            val speedTxt = if (st.speedBytesPerSec > 0L) " • ${FormatUtils.formatSizeBytes(st.speedBytesPerSec)}/s" else ""
                                            val etaTxt = if (st.etaSeconds >= 0L) " • ${st.etaSeconds}s left" else ""
                                            Text("${FormatUtils.formatSizeBytes(st.downloadedBytes)} / ${FormatUtils.formatSizeBytes(st.totalBytes)}$speedTxt$etaTxt", style = MaterialTheme.typography.labelSmall)
                                            Row {
                                                TextButton(onClick = { colorManager.pauseDownload(spec.id) }) { Text("Pause") }
                                                TextButton(onClick = { colorManager.cancelDownload(spec.id) }) { Text("Cancel") }
                                            }
                                        }
                                    }
                                    is AndroidModelDownloadState.Paused -> {
                                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            Button(onClick = { colorManager.startOrResumeDownload(spec.id) }) { Text("Resume") }
                                            OutlinedButton(onClick = { colorManager.cancelDownload(spec.id) }) { Text("Cancel") }
                                        }
                                    }
                                    is AndroidModelDownloadState.Installed -> {
                                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            Button(onClick = { db.updateSettings(settings.copy(activeColorModelId = spec.id)) }) {
                                                Text(if (isActive) "Active Model" else "Select")
                                            }
                                            OutlinedButton(onClick = {
                                                scope.launch {
                                                    colorManager.verifyModelIntegrity(spec.id)
                                                        .onSuccess { statusBanner = it }
                                                        .onFailure { statusBanner = it.message }
                                                }
                                            }) { Text("Verify") }
                                            OutlinedButton(onClick = { colorManager.deleteModel(spec.id) }) { Text("Delete") }
                                        }
                                    }
                                    is AndroidModelDownloadState.Error -> {
                                        Text(st.message, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            Button(onClick = { colorManager.startOrResumeDownload(spec.id) }) { Text("Retry") }
                                            OutlinedButton(onClick = { colorManager.cancelDownload(spec.id) }) { Text("Clear") }
                                        }
                                    }
                                    AndroidModelDownloadState.NotInstalled -> {
                                        Button(onClick = { colorManager.startOrResumeDownload(spec.id) }) {
                                            Icon(AppIcons.Download, null, Modifier.size(16.dp))
                                            Spacer(Modifier.width(6.dp))
                                            Text("Download (${FormatUtils.formatSizeBytes(spec.expectedSizeBytes)})")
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
}
