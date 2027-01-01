package com.margacis2.kotatsu.android.feature.reader

import android.app.Activity
import android.content.Intent
import android.content.pm.ActivityInfo
import android.os.SystemClock
import android.view.WindowManager
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.margacis2.kotatsu.android.core.ai.*
import com.margacis2.kotatsu.android.core.common.*
import com.margacis2.kotatsu.android.core.database.KotatsuAndroidDatabase
import com.margacis2.kotatsu.android.core.design.*
import com.margacis2.kotatsu.android.core.network.AndroidNetworkStack
import com.margacis2.kotatsu.android.core.parser.AndroidComicFormatDetector
import com.margacis2.kotatsu.android.core.parser.AndroidMangaRepository
import com.margacis2.kotatsu.android.core.reader.AndroidReaderGeometry
import com.margacis2.kotatsu.android.core.reader.ReaderPageSource
import com.margacis2.kotatsu.companion.core.CompanionBookmarkDto
import com.margacis2.kotatsu.companion.core.colorization.SharedColorStyle
import com.margacis2.kotatsu.companion.core.colorization.SharedColorizationCatalog
import com.margacis2.kotatsu.companion.core.colorization.SharedContentPreset
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReaderScreen(
    mangaId: Long,
    initialChapterId: Long,
    initialPageIndex: Int,
    db: KotatsuAndroidDatabase,
    networkStack: AndroidNetworkStack,
    mangaRepo: AndroidMangaRepository,
    colorManager: AndroidColorizationManager,
    panelDetector: AndroidPanelDetector,
    translationManager: MangaTranslationManager? = null,
    onOpenTranslationModels: () -> Unit = {},
    onRegisterVolumeKeyHandler: (((Int) -> Boolean)?) -> Unit = {},
    onClose: () -> Unit
) {
    val context = LocalContext.current
    val resolvedTranslationManager = remember(translationManager) {
        translationManager ?: MangaTranslationManager.getInstance(context)
    }
    val activity = context as? Activity
    val scope = rememberCoroutineScope()
    val settings by db.settings.collectAsState()
    val mangaList by db.mangaList.collectAsState()
    val chaptersMap by db.chaptersByManga.collectAsState()
    val perMangaPrefsMap by db.perMangaPrefs.collectAsState()
    val bookmarks by db.bookmarks.collectAsState()
    val modelStates by colorManager.modelStates.collectAsState()
    val pairedPcs by db.pairedPcs.collectAsState()
    val hasActivePc = remember(pairedPcs, settings.pcAiOffloadModeName) {
        settings.pcAiOffloadMode != AndroidPcAiOffloadMode.PHONE_ONLY && pairedPcs.any { it.isActive }
    }
    val lastDiag by colorManager.lastDiagnostics.collectAsState()

    val manga = mangaList.firstOrNull { it.mangaId == mangaId }
    val chapters = remember(chaptersMap, mangaId) {
        chaptersMap[mangaId].orEmpty().sortedWith(compareBy<AndroidChapterEntity> { it.number }.thenBy { it.chapterId })
    }

    var currentChapterId by remember { mutableLongStateOf(initialChapterId) }
    val currentChapter = chapters.firstOrNull { it.chapterId == currentChapterId } ?: chapters.firstOrNull()
    val chapterIdx = chapters.indexOfFirst { it.chapterId == currentChapter?.chapterId }

    val comicFormat = remember(manga) { manga?.let { AndroidComicFormatDetector.detect(it) } }
    val perPrefs = perMangaPrefsMap[mangaId]
    var readerMode by remember(mangaId) {
        mutableStateOf(
            when {
                perPrefs?.isExplicitModeSet == true ->
                    runCatching { AndroidReaderMode.valueOf(perPrefs.readerModeName) }.getOrDefault(AndroidReaderMode.SINGLE_PAGE)
                settings.autoWebtoonForManhwaManhua && comicFormat?.isWebtoonDefault == true -> AndroidReaderMode.WEBTOON
                else -> runCatching { AndroidReaderMode.valueOf(settings.defaultReaderMode) }.getOrDefault(AndroidReaderMode.SINGLE_PAGE)
            }
        )
    }
    var readingDir by remember(mangaId) {
        mutableStateOf(
            runCatching { AndroidReadingDirection.valueOf(perPrefs?.directionName ?: settings.defaultDirection) }
                .getOrDefault(AndroidReadingDirection.LTR)
        )
    }
    var pageScaleMode by remember(mangaId) {
        mutableStateOf(
            runCatching { AndroidPageScaleMode.valueOf(perPrefs?.pageScaleModeName ?: settings.pageScaleModeName) }
                .getOrDefault(AndroidPageScaleMode.FIT_SCREEN)
        )
    }
    var webtoonWidthPct by remember(mangaId) {
        mutableFloatStateOf((perPrefs?.webtoonWidthPercent ?: settings.webtoonWidthPercent).coerceIn(0.5f, 1.0f))
    }
    var isZoomLocked by remember(mangaId) {
        mutableStateOf(perPrefs?.lockedZoomEnabled ?: settings.lockedZoomEnabled)
    }
    var activeZoomScale by remember(mangaId) {
        mutableFloatStateOf(
            if (perPrefs?.lockedZoomEnabled ?: settings.lockedZoomEnabled) {
                (perPrefs?.lockedZoomScale ?: settings.lockedZoomScale).coerceIn(0.45f, 5.0f)
            } else 1f
        )
    }
    var cropBorders by remember(mangaId) { mutableStateOf(perPrefs?.autoCropBorders ?: settings.autoCropBorders) }
    var useColorizedOverlay by remember { mutableStateOf(settings.showColorizedInReader) }
    var chapterHasColorLayer by remember { mutableStateOf(false) }

    // Separated AI Panels state
    var panelModeEnabled by remember { mutableStateOf(settings.panelModeDefault) }
    var showPanelOverlay by remember { mutableStateOf(false) }
    var showPanelIntroDialog by remember { mutableStateOf(false) }

    var orientationLock by remember { mutableStateOf(settings.orientationLock) }
    var brightnessOverride by remember { mutableFloatStateOf(settings.readerBrightness) }
    var autoScrollActive by remember { mutableStateOf(false) }
    var autoPlayPaused by remember { mutableStateOf(false) }

    var pageSource by remember { mutableStateOf<ReaderPageSource?>(null) }
    var isOpeningChapter by remember { mutableStateOf(true) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var pageCount by remember { mutableIntStateOf(0) }
    var currentPage by remember { mutableIntStateOf(initialPageIndex.coerceAtLeast(0)) }
    var scrollRequestTick by remember { mutableIntStateOf(0) }
    var viewportStepRequest by remember { mutableStateOf<Pair<Int, Int>?>(null) } // (tick, delta) for Webtoon scroll

    var controlsVisible by remember { mutableStateOf(false) }
    var showZoomBar by remember { mutableStateOf(false) }
    var showColorSheet by remember { mutableStateOf(false) }
    var showTranslateSheet by remember { mutableStateOf(false) }
    var showSettingsSheet by remember { mutableStateOf(false) }
    var showChaptersSheet by remember { mutableStateOf(false) }

    var useTranslatedOverlay by remember { mutableStateOf(settings.showTranslatedInReader) }
    var translationRefreshTick by remember { mutableIntStateOf(0) }
    val translationPageStates by resolvedTranslationManager.pageStates.collectAsState()
    val translationChapterProgressMap by resolvedTranslationManager.chapterProgress.collectAsState()
    val translationEpoch by resolvedTranslationManager.completionEpoch.collectAsState()
    val translatedPagesDb by db.translatedPages.collectAsState()
    val defaultLangHint = remember(manga) {
        LanguageScriptDetector.defaultLanguageForSource(manga?.sourceName.orEmpty(), manga?.tags.orEmpty())
    }

    val completionEpoch by colorManager.completionEpoch.collectAsState()
    val autoQueueState by colorManager.autoQueueState.collectAsState()
    val chapterProgressMap by colorManager.chapterProgress.collectAsState()
    var wideIndices by remember { mutableStateOf<Set<Int>>(emptySet()) }
    var smartBgColor by remember { mutableStateOf<Color?>(null) }
    var pageStatusMsg by remember { mutableStateOf<String?>(null) }
    var colorizeBusy by remember { mutableStateOf(false) }
    var shareBusy by remember { mutableStateOf(false) }
    var colorRefreshTick by remember { mutableIntStateOf(0) }
    var lastEndChapterPullMs by remember(currentChapter?.chapterId) { mutableLongStateOf(0L) }

    var currentPagePanels by remember { mutableStateOf<List<NormalizedPanelRect>>(emptyList()) }
    var currentPanelIdx by remember { mutableIntStateOf(0) }
    var detectingPanels by remember { mutableStateOf(false) }

    val focusRequester = remember { FocusRequester() }
    val view = LocalView.current

    DisposableEffect(activity, view) {
        val window = activity?.window
        val controller = if (window != null) WindowCompat.getInsetsController(window, view) else null
        controller?.apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.statusBars())
        }
        onDispose {
            controller?.show(WindowInsetsCompat.Type.statusBars())
        }
    }

    fun persistProgress() {
        val m = manga ?: return
        val ch = currentChapter ?: return
        if (pageCount <= 0) return
        db.recordReadingProgress(
            manga = m,
            chapter = ch,
            pageIndex = currentPage.coerceIn(0, pageCount - 1),
            totalPages = pageCount,
            direction = readingDir
        )
    }

    fun savePerMangaMode(
        nextMode: AndroidReaderMode = readerMode,
        nextDir: AndroidReadingDirection = readingDir,
        nextScaleMode: AndroidPageScaleMode = pageScaleMode,
        nextWebtoonWidth: Float = webtoonWidthPct,
        nextCrop: Boolean = cropBorders,
        nextZoomLocked: Boolean = isZoomLocked,
        nextLockedScale: Float = activeZoomScale
    ) {
        db.savePerMangaReaderPrefs(
            PerMangaReaderPrefs(
                mangaId = mangaId,
                readerModeName = nextMode.name,
                directionName = nextDir.name,
                webtoonWidthPercent = nextWebtoonWidth.coerceIn(0.5f, 1.0f),
                pageScaleModeName = nextScaleMode.name,
                autoCropBorders = nextCrop,
                isExplicitModeSet = true,
                lockedZoomEnabled = nextZoomLocked,
                lockedZoomScale = nextLockedScale.coerceIn(0.45f, 5.0f)
            )
        )
    }

    fun showTransientStatus(msg: String) {
        pageStatusMsg = msg
        scope.launch {
            delay(2800L)
            if (pageStatusMsg == msg) pageStatusMsg = null
        }
    }

    fun setZoomLock(enabled: Boolean, scale: Float = activeZoomScale) {
        val clamped = AndroidReaderGeometry.clampZoom(scale, 0.45f, 5.0f)
        isZoomLocked = enabled
        activeZoomScale = clamped
        savePerMangaMode(nextZoomLocked = enabled, nextLockedScale = clamped)
        db.updateSettings(settings.copy(lockedZoomEnabled = enabled, lockedZoomScale = clamped))
        showTransientStatus(
            if (enabled) "Zoom locked at ${"%.2f".format(clamped)}x"
            else "Zoom unlocked"
        )
    }

    fun updateActiveZoom(scale: Float) {
        val clamped = AndroidReaderGeometry.clampZoom(scale, 0.45f, 5.0f)
        activeZoomScale = clamped
        if (isZoomLocked) {
            savePerMangaMode(nextLockedScale = clamped)
            db.updateSettings(settings.copy(lockedZoomScale = clamped))
        }
    }

    fun handleEndBoundaryPull(isWebtoon: Boolean) {
        if (!settings.doubleSwipeNextChapter) return
        if (chapterIdx !in 0 until chapters.lastIndex) {
            showTransientStatus("End of last available chapter")
            return
        }
        val now = SystemClock.uptimeMillis()
        val elapsed = now - lastEndChapterPullMs
        if (lastEndChapterPullMs > 0L && elapsed in 250L..4500L) {
            lastEndChapterPullMs = 0L
            persistProgress()
            currentChapterId = chapters[chapterIdx + 1].chapterId
        } else {
            lastEndChapterPullMs = now
            showTransientStatus(
                if (isWebtoon) "End of chapter — scroll down again for Next Chapter"
                else "Last page — swipe again for Next Chapter"
            )
        }
    }

    var pendingExportReadiness by remember { mutableStateOf<com.margacis2.kotatsu.android.core.ai.ChapterExportReadiness?>(null) }
    var pendingExportMode by remember { mutableStateOf(com.margacis2.kotatsu.android.core.ai.ChapterExportMode.TRANSLATED_AND_COLORIZED) }
    val exportProgressMap by colorManager.exportProgress.collectAsState()
    val translateColorProgressMap by colorManager.translateColorProgress.collectAsState()

    fun launchShareCbzInternal(mode: com.margacis2.kotatsu.android.core.ai.ChapterExportMode) {
        val m = manga ?: return
        val ch = currentChapter ?: return
        val src = pageSource ?: return
        if (shareBusy) return
        scope.launch {
            shareBusy = true
            pageStatusMsg = "Preparing ${mode.label} CBZ..."
            colorManager.buildFinishedChapterShareCbz(
                manga = m,
                chapter = ch,
                totalPages = src.pageCount,
                translationManager = resolvedTranslationManager,
                exportMode = mode,
                pageKeyProvider = { idx -> src.pageStableKey(idx) },
                pageBytesLoader = { idx -> src.loadPageBytes(idx) },
                identityProvider = { idx, _ ->
                    val h = src.getOrComputePageContentSha256(idx)
                    colorManager.buildTaskIdentity(m.mangaId, ch, idx, h, settings)
                }
            ).onSuccess { (outFile, processedCount) ->
                val authority = "${context.packageName}.fileprovider"
                val contentUri = FileProvider.getUriForFile(context, authority, outFile)
                val label = mode.label
                val sendIntent = Intent(Intent.ACTION_SEND).apply {
                    type = "application/x-cbz"
                    putExtra(Intent.EXTRA_STREAM, contentUri)
                    putExtra(Intent.EXTRA_SUBJECT, "${m.title} — ${ch.title}")
                    putExtra(Intent.EXTRA_TEXT, "Sharing ${m.title} (${ch.title}) [$processedCount/${src.pageCount} $label pages]")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                context.startActivity(Intent.createChooser(sendIntent, "Share $label Chapter"))
                pageStatusMsg = null
            }.onFailure { err ->
                if (err !is kotlinx.coroutines.CancellationException) {
                    showTransientStatus("Share failed: ${err.message}")
                }
            }
            shareBusy = false
        }
    }

    fun shareColorizedChapter(
        forceExport: Boolean = false,
        modeOverride: com.margacis2.kotatsu.android.core.ai.ChapterExportMode? = null
    ) {
        val ch = currentChapter ?: return
        val src = pageSource ?: return
        if (shareBusy) return
        val resolvedMode = modeOverride ?: if (useTranslatedOverlay || translatedPagesDb.values.any { it.chapterId == ch.chapterId }) {
            com.margacis2.kotatsu.android.core.ai.ChapterExportMode.TRANSLATED_AND_COLORIZED
        } else {
            com.margacis2.kotatsu.android.core.ai.ChapterExportMode.COLORIZED
        }
        if (forceExport) {
            launchShareCbzInternal(resolvedMode)
            return
        }
        scope.launch {
            shareBusy = true
            val readiness = colorManager.inspectChapterExportReadiness(
                chapter = ch,
                totalPages = src.pageCount,
                translationManager = resolvedTranslationManager,
                exportMode = resolvedMode,
                pageKeyProvider = { idx -> src.pageStableKey(idx) },
                pageShaProvider = { idx -> src.getOrComputePageContentSha256(idx) }
            )
            shareBusy = false
            if (readiness.missingPages.isNotEmpty()) {
                pendingExportMode = resolvedMode
                pendingExportReadiness = readiness
            } else {
                launchShareCbzInternal(resolvedMode)
            }
        }
    }

    LaunchedEffect(currentChapter?.chapterId) {
        val ch = currentChapter ?: return@LaunchedEffect
        colorManager.cancelAutoQueue()
        pageSource?.close()
        pageSource = null
        isOpeningChapter = true
        loadError = null
        wideIndices = emptySet()

        val hasSyncedColor = colorManager.hasAnyColorizedPagesForChapter(ch)
        chapterHasColorLayer = hasSyncedColor
        if (hasSyncedColor) {
            useColorizedOverlay = true
        }

        ReaderPageSource.open(context, ch, networkStack, mangaRepo).onSuccess { src ->
            pageSource = src
            pageCount = src.pageCount
            currentPage = if (ch.chapterId == initialChapterId) {
                initialPageIndex.coerceIn(0, (src.pageCount - 1).coerceAtLeast(0))
            } else 0
            scrollRequestTick++
            val adaptPlan = com.margacis2.kotatsu.android.core.common.AndroidHardwareDetector.buildExecutionPlan(context, settings)
            src.prefetchAround(currentPage, minOf(settings.preloadPagesCount, adaptPlan.prefetchPagesCount))
            if (settings.syncProcessedArtifacts) {
                val activePc = db.pairedPcs.value.firstOrNull { it.isActive }
                if (activePc != null) {
                    scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                        runCatching {
                            val api = com.margacis2.kotatsu.android.core.sync.CompanionApiClient.getInstance(context, db, networkStack)
                            val remoteManifest = api.fetchRemoteArtifactManifest(activePc, src.chapter.chapterId).getOrNull()
                                ?: return@runCatching
                            val localAll = colorManager.listLocalProcessedArtifacts(src.chapter.chapterId) +
                                resolvedTranslationManager.listLocalTranslatedArtifacts(src.chapter.chapterId)
                            val planSync = com.margacis2.kotatsu.companion.core.ProcessedArtifactSyncPlanner.planSync(
                                localArtifacts = localAll,
                                remoteArtifacts = remoteManifest.artifacts
                            )
                            var pulledAny = false
                            for (desc in planSync.pullFromRemote) {
                                if (desc.pageIndex !in 0 until src.pageCount) continue
                                val bytes = api.downloadRemoteArtifactBytes(activePc, desc).getOrNull() ?: continue
                                val baseKey = src.pageStableKey(desc.pageIndex)
                                when (desc.variant) {
                                    com.margacis2.kotatsu.companion.core.ProcessedArtifactVariant.ORIGINAL_COLOR -> {
                                        colorManager.installSyncedColorizedArtifact(desc, bytes, baseKey)
                                        pulledAny = true
                                    }
                                    com.margacis2.kotatsu.companion.core.ProcessedArtifactVariant.TRANSLATED_COLOR -> {
                                        colorManager.installSyncedColorizedArtifact(
                                            desc,
                                            bytes,
                                            "$baseKey|${ColorizationTaskIdentity.SOURCE_TRANSLATED}"
                                        )
                                        pulledAny = true
                                    }
                                    com.margacis2.kotatsu.companion.core.ProcessedArtifactVariant.TRANSLATED -> {
                                        resolvedTranslationManager.installSyncedTranslatedArtifact(desc, bytes, baseKey)
                                        pulledAny = true
                                    }
                                }
                            }
                            for (desc in planSync.pushToRemote) {
                                val baseKey = src.pageStableKey(desc.pageIndex)
                                val fileToSend = when (desc.variant) {
                                    com.margacis2.kotatsu.companion.core.ProcessedArtifactVariant.ORIGINAL_COLOR ->
                                        colorManager.resolveBestColorizedFile(src.chapter, desc.pageIndex, baseKey, fallbackToAnyModel = true)
                                    com.margacis2.kotatsu.companion.core.ProcessedArtifactVariant.TRANSLATED_COLOR ->
                                        db.colorizedPages.value["$baseKey|${ColorizationTaskIdentity.SOURCE_TRANSLATED}"]
                                            ?.maxByOrNull { it.createdAt }?.outputPath?.let { p -> java.io.File(p) }
                                    com.margacis2.kotatsu.companion.core.ProcessedArtifactVariant.TRANSLATED ->
                                        resolvedTranslationManager.resolveBestTranslatedFile(baseKey)
                                } ?: continue
                                if (fileToSend.exists() && fileToSend.length() > 128L) {
                                    api.uploadProcessedArtifact(activePc, desc, fileToSend.readBytes())
                                }
                            }
                            if (pulledAny) {
                                colorRefreshTick++
                                translationRefreshTick++
                            }
                        }
                    }
                }
            }
            if (settings.translationEnabled && settings.autoTranslateChapter) {
                resolvedTranslationManager.startBackgroundChapterTranslation(
                    mangaId = mangaId,
                    chapter = src.chapter,
                    sourceLangHint = defaultLangHint
                )
            }
        }.onFailure { err ->
            loadError = err.message ?: "Unable to open chapter"
        }
        isOpeningChapter = false
    }

    LaunchedEffect(
        pageSource,
        currentPage,
        settings.translationEnabled,
        settings.autoTranslateNewPages,
        useTranslatedOverlay
    ) {
        val src = pageSource ?: return@LaunchedEffect
        if (settings.translationEnabled && settings.autoTranslateNewPages && useTranslatedOverlay && currentPage in 0 until pageCount) {
            val key = src.pageStableKey(currentPage)
            if (resolvedTranslationManager.resolveBestTranslatedFile(key) == null &&
                resolvedTranslationManager.getMetadataForPage(key) == null
            ) {
                val (bytes, sha) = src.loadPageBytesWithHash(currentPage)
                if (bytes.isNotEmpty()) {
                    resolvedTranslationManager.translatePage(
                        mangaId = mangaId,
                        chapter = src.chapter,
                        pageIndex = currentPage,
                        pageKey = key,
                        imageBytes = bytes,
                        contentSha256 = sha,
                        sourceLangHint = defaultLangHint,
                        readingDirection = readingDir
                    )
                }
            }
        }
    }

    LaunchedEffect(
        pageSource,
        currentPage,
        useColorizedOverlay,
        settings.autoColorizeEnabled,
        settings.activeColorModelId,
        settings.colorPresetName,
        settings.colorStyleName,
        settings.aiPerformanceProfileName
    ) {
        val src = pageSource
        if (src != null && useColorizedOverlay && !useTranslatedOverlay && settings.autoColorizeEnabled) {
            colorManager.enqueueReaderWindow(
                mangaId = mangaId,
                chapter = src.chapter,
                centerPage = currentPage,
                totalPages = src.pageCount,
                pageKeyProvider = { idx -> src.pageStableKey(idx) },
                pageHashAndBytesLoader = { idx -> src.loadPageBytesWithHash(idx) }
            )
        } else {
            colorManager.cancelAutoQueue()
        }
    }

    val attemptedAutoTransColor = remember(currentChapter?.chapterId) { mutableStateMapOf<String, Boolean>() }

    // Auto-generate Translated + Colorized when user selects Mode 4 on a translated page
    LaunchedEffect(
        pageSource,
        currentPage,
        useTranslatedOverlay,
        useColorizedOverlay,
        translationEpoch,
        hasActivePc,
        settings.activeColorModelId,
        settings.colorPresetName,
        settings.colorStyleName
    ) {
        if (!useTranslatedOverlay || !useColorizedOverlay) return@LaunchedEffect
        val src = pageSource ?: return@LaunchedEffect
        if (currentPage !in 0 until src.pageCount) return@LaunchedEffect
        if (colorManager.translateColorProgress.value[src.chapter.chapterId]?.isRunning == true) return@LaunchedEffect
        val pIdx = currentPage
        val pageKey = src.pageStableKey(pIdx)
        if (translationPageStates[pageKey]?.isRunning == true) return@LaunchedEffect
        if (resolvedTranslationManager.getMetadataForPage(pageKey) == null) return@LaunchedEffect

        // 1. Check both SOURCE_TRANSLATED and SOURCE_ORIGINAL composites first so we never duplicate work
        val trSrc = resolvedTranslationManager.resolveTranslatedColorizeSource(pageKey)
        val trColorId = trSrc?.let { (baseFile, _) ->
            val baseSha = resolvedTranslationManager.cachedFileSha256Hex(baseFile)
            colorManager.buildTaskIdentity(
                mangaId, src.chapter, pIdx, baseSha, settings,
                sourceVariant = ColorizationTaskIdentity.SOURCE_TRANSLATED
            )
        }
        val cachedTrComp = trColorId?.let { resolvedTranslationManager.resolveCachedTranslatedColorizedFile(pageKey, it.configDirKey()) }

        val origSha = src.getCachedPageContentSha256(pIdx) ?: src.getOrComputePageContentSha256(pIdx)
        val origColorId = colorManager.buildTaskIdentity(
            mangaId, src.chapter, pIdx, origSha, settings,
            sourceVariant = ColorizationTaskIdentity.SOURCE_ORIGINAL
        )
        val cachedCompOrig = resolvedTranslationManager.resolveCachedTranslatedColorizedFile(pageKey, origColorId.configDirKey())
        if (cachedTrComp != null || cachedCompOrig != null) return@LaunchedEffect

        // 2. If SOURCE_TRANSLATED base artwork exists on disk, composite it cleanly
        val cachedTrBase = trColorId?.let { colorManager.resolveBestColorizedFile(src.chapter, pIdx, pageKey, identity = it) }
        if (cachedTrBase != null && trColorId != null) {
            resolvedTranslationManager.compositeTranslatedTextOntoColorizedFile(
                pageKey = pageKey,
                colorizedBaseFile = cachedTrBase,
                colorConfigKey = trColorId.configDirKey(),
                settings = settings
            )
            return@LaunchedEffect
        }

        // 3. Reuse existing SOURCE_ORIGINAL colorized page if already on disk (never reset colors to B&W)
        val existingOrigColor = colorManager.resolveBestColorizedFile(src.chapter, pIdx, pageKey, identity = origColorId)
        if (existingOrigColor != null) {
            resolvedTranslationManager.compositeTranslatedTextOntoColorizedFile(
                pageKey = pageKey,
                colorizedBaseFile = existingOrigColor,
                colorConfigKey = origColorId.configDirKey(),
                settings = settings,
                inpaintedArtworkFile = resolvedTranslationManager.resolveInpaintedArtworkFile(pageKey)
            )
            return@LaunchedEffect
        }

        // 4. Otherwise colorize the clean inpainted artwork via PC / Auto / Phone
        if (trSrc == null || trColorId == null) return@LaunchedEffect
        val (baseFile, _) = trSrc
        val attemptKey = "$pageKey|${trColorId.configDirKey()}"
        if (attemptedAutoTransColor[attemptKey] == true) return@LaunchedEffect

        val activeReady = modelStates[settings.activeColorModelId] is AndroidModelDownloadState.Installed || hasActivePc
        if (!activeReady) {
            showTransientStatus("Download an AI color model or connect PC to use Translated + Color.")
            return@LaunchedEffect
        }
        if (colorizeBusy) return@LaunchedEffect
        attemptedAutoTransColor[attemptKey] = true
        colorizeBusy = true
        try {
            resolvedTranslationManager.releaseIdleMemory()
            val bytes = baseFile.readBytes()
            colorManager.colorizePage(pageKey, bytes, forceReprocess = false, identity = trColorId)
                .onSuccess { coloredBase ->
                    resolvedTranslationManager.compositeTranslatedTextOntoColorizedFile(
                        pageKey = pageKey,
                        colorizedBaseFile = coloredBase,
                        colorConfigKey = trColorId.configDirKey(),
                        settings = settings,
                        forceReprocess = true
                    )
                    showTransientStatus("Translated + Color ready for page ${pIdx + 1}.")
                }
                .onFailure { err ->
                    showTransientStatus("Translated + Color failed: ${err.message ?: "error"}")
                }
        } finally {
            colorizeBusy = false
        }
    }

    LaunchedEffect(currentPage, pageCount, readerMode) {
        val adaptPlan = com.margacis2.kotatsu.android.core.common.AndroidHardwareDetector.buildExecutionPlan(context, settings)
        pageSource?.prefetchAround(currentPage, minOf(settings.preloadPagesCount, adaptPlan.prefetchPagesCount))
        if (pageCount > 0) {
            delay(450L)
            persistProgress()
        }
    }

    LaunchedEffect(currentPage, pageSource, settings.readerBackgroundName) {
        if (settings.readerBackgroundName == AndroidReaderBackground.SMART.name) {
            val bmp = pageSource?.loadPageBitmap(currentPage, maxDimension = 320)
            if (bmp != null) {
                smartBgColor = Color(AndroidReaderGeometry.detectSmartBackgroundFromBitmap(bmp))
            }
        } else {
            smartBgColor = null
        }
    }

    LaunchedEffect(panelModeEnabled, currentPage, pageSource, readingDir) {
        val src = pageSource
        if (!panelModeEnabled || src == null) {
            currentPagePanels = emptyList()
            return@LaunchedEffect
        }
        val activeVariant = panelDetector.modelManager.resolveActiveVariant(settings.selectedPanelModelId)
        if (activeVariant == null) {
            currentPagePanels = emptyList()
            return@LaunchedEffect
        }
        detectingPanels = true
        val bmp = src.loadPageBitmap(currentPage, maxDimension = 1280)
        if (bmp != null) {
            val panels = panelDetector.detectPanels(
                bitmap = bmp,
                variant = activeVariant,
                isRightToLeft = readingDir == AndroidReadingDirection.RTL
            )
            currentPagePanels = panels
            currentPanelIdx = 0
        }
        detectingPanels = false
    }

    val slots = remember(pageCount, wideIndices, settings.spreadStandaloneCover) {
        AndroidReaderGeometry.buildDoublePageSlots(pageCount, wideIndices, settings.spreadStandaloneCover)
    }

    fun jumpToPage(target: Int) {
        val clamped = target.coerceIn(0, (pageCount - 1).coerceAtLeast(0))
        currentPage = clamped
        scrollRequestTick++
        if (!isZoomLocked && pageScaleMode != AndroidPageScaleMode.ORIGINAL) {
            activeZoomScale = 1f
        }
    }

    fun stepPage(delta: Int) {
        if (panelModeEnabled && currentPagePanels.isNotEmpty()) {
            val nextPanel = currentPanelIdx + delta
            if (nextPanel in currentPagePanels.indices) {
                currentPanelIdx = nextPanel
                return
            }
        }
        if (readerMode == AndroidReaderMode.WEBTOON && !panelModeEnabled) {
            viewportStepRequest = ((viewportStepRequest?.first ?: 0) + 1) to delta
            return
        }
        if (readerMode == AndroidReaderMode.TWO_PAGE) {
            val targetIdx = if (delta > 0) {
                AndroidReaderGeometry.nextDoublePageIndex(currentPage, pageCount, wideIndices, settings.spreadStandaloneCover)
            } else {
                AndroidReaderGeometry.prevDoublePageIndex(currentPage, pageCount, wideIndices, settings.spreadStandaloneCover)
            }
            if (targetIdx != null) {
                jumpToPage(targetIdx)
                return
            }
        } else {
            val next = currentPage + delta
            if (next in 0 until pageCount) {
                jumpToPage(next)
                return
            }
        }
        if (delta > 0 && chapterIdx in 0 until chapters.lastIndex) {
            persistProgress()
            currentChapterId = chapters[chapterIdx + 1].chapterId
        } else if (delta < 0 && chapterIdx > 0) {
            persistProgress()
            currentChapterId = chapters[chapterIdx - 1].chapterId
        }
    }

    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    var isAppForeground by remember { mutableStateOf(true) }
    val sessionStartedMs = remember(mangaId, currentChapter?.chapterId) { System.currentTimeMillis() }
    val sessionDayKey = remember(mangaId, currentChapter?.chapterId) {
        com.margacis2.kotatsu.companion.core.ReadingStatsCalculator.toDayKey(java.time.LocalDate.now())
    }
    val sessionId = remember(mangaId, currentChapter?.chapterId) {
        "${mangaId}_${currentChapter?.chapterId ?: 0L}_$sessionStartedMs"
    }
    val seenPagesInSession = remember(mangaId, currentChapter?.chapterId) { mutableSetOf<Int>() }
    var activeReadingDurationMs by remember(mangaId, currentChapter?.chapterId) { mutableLongStateOf(0L) }
    var chapterMarkedCompleted by remember(mangaId, currentChapter?.chapterId) { mutableStateOf(false) }

    fun flushReadingActivity(force: Boolean = false) {
        val m = manga ?: return
        val ch = currentChapter ?: return
        if (!settings.trackReadingActivity || settings.incognitoMode) return
        if (seenPagesInSession.isEmpty() && activeReadingDurationMs < 5_000L && !force) return
        if (pageCount > 0 && currentPage >= pageCount - 1) chapterMarkedCompleted = true
        val isLastMangaCh = chapterIdx >= chapters.lastIndex
        db.upsertReadingActivity(
            com.margacis2.kotatsu.companion.core.ReadingActivityRecord(
                sessionId = sessionId,
                mangaId = m.mangaId,
                mangaTitle = m.title,
                dayKey = sessionDayKey,
                startedAtMs = sessionStartedMs,
                durationMs = activeReadingDurationMs,
                pagesRead = seenPagesInSession.size,
                chaptersCompleted = if (chapterMarkedCompleted) 1 else 0,
                mangaCompleted = if (chapterMarkedCompleted && isLastMangaCh) 1 else 0
            )
        )
        if (chapterMarkedCompleted && settings.autoSyncTrackers) {
            val links = db.trackerLinks.value.filter { it.mangaId == m.mangaId }
            val chNumInt = ch.number.toInt().coerceAtLeast(1)
            if (links.isNotEmpty()) {
                val repo = com.margacis2.kotatsu.android.core.sync.AndroidTrackerRepository(context, db, networkStack)
                scope.launch {
                    links.forEach { link ->
                        if (chNumInt > link.lastSyncedChapter) {
                            repo.syncLink(link, chNumInt, if (isLastMangaCh) "COMPLETED" else link.statusName)
                        }
                    }
                }
            }
        }
    }

    LaunchedEffect(currentPage, pageCount) {
        if (pageCount > 0 && currentPage in 0 until pageCount) {
            seenPagesInSession.add(currentPage)
        }
    }

    LaunchedEffect(mangaId, currentChapter?.chapterId, isAppForeground, isOpeningChapter) {
        var tick = 0L
        while (true) {
            delay(5_000L)
            if (isAppForeground && !isOpeningChapter && pageCount > 0) {
                activeReadingDurationMs += 5_000L
                tick += 5_000L
                if (tick >= 25_000L) {
                    tick = 0L
                    flushReadingActivity()
                }
            }
        }
    }

    DisposableEffect(lifecycleOwner, settings.autoResumeAfterBackground, mangaId, currentChapter?.chapterId) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_PAUSE) {
                isAppForeground = false
                flushReadingActivity()
                if (autoScrollActive) autoPlayPaused = true
            } else if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                isAppForeground = true
                if (autoScrollActive && autoPlayPaused && settings.autoResumeAfterBackground) {
                    autoPlayPaused = false
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            flushReadingActivity(force = true)
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    // Timed Auto-Swipe loop for Single Page and Two-Page Spread modes
    LaunchedEffect(
        autoScrollActive,
        autoPlayPaused,
        readerMode,
        settings.autoSwipeIntervalSec,
        settings.autoBoundaryDelaySec,
        settings.autoAdvanceNextChapter,
        currentChapter?.chapterId,
        pageCount,
        isOpeningChapter
    ) {
        if (!autoScrollActive || autoPlayPaused || isOpeningChapter || pageCount <= 0) return@LaunchedEffect
        if (readerMode != AndroidReaderMode.SINGLE_PAGE && readerMode != AndroidReaderMode.TWO_PAGE) return@LaunchedEffect
        val helper = com.margacis2.kotatsu.companion.core.ReaderAutomationHelper
        while (autoScrollActive && !autoPlayPaused) {
            delay(helper.clampIntervalMillis(settings.autoSwipeIntervalSec))
            if (!autoScrollActive || autoPlayPaused) break
            val nextInside = if (readerMode == AndroidReaderMode.TWO_PAGE) {
                AndroidReaderGeometry.nextDoublePageIndex(currentPage, pageCount, wideIndices, settings.spreadStandaloneCover) != null
            } else {
                currentPage < pageCount - 1
            }
            when (helper.resolveEndOfChapter(nextInside, settings.autoAdvanceNextChapter, chapterIdx in 0 until chapters.lastIndex)) {
                com.margacis2.kotatsu.companion.core.ReaderAutomationHelper.BoundaryOutcome.CONTINUE_SAME_CHAPTER -> {
                    stepPage(1)
                }
                com.margacis2.kotatsu.companion.core.ReaderAutomationHelper.BoundaryOutcome.ADVANCE_NEXT_CHAPTER -> {
                    delay(helper.clampBoundaryDelayMillis(settings.autoBoundaryDelaySec))
                    if (autoScrollActive && !autoPlayPaused && chapterIdx in 0 until chapters.lastIndex) {
                        persistProgress()
                        currentChapterId = chapters[chapterIdx + 1].chapterId
                    }
                    break
                }
                com.margacis2.kotatsu.companion.core.ReaderAutomationHelper.BoundaryOutcome.STOP_AT_END -> {
                    autoScrollActive = false
                    autoPlayPaused = false
                    showTransientStatus("Auto-swipe reached end of chapter")
                    break
                }
            }
        }
    }

    DisposableEffect(activity, settings.keepScreenOn) {
        if (settings.keepScreenOn) activity?.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose {
            persistProgress()
            colorManager.cancelAutoQueue()
            pageSource?.close()
            activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            activity?.window?.attributes = activity?.window?.attributes?.apply { screenBrightness = -1f }
        }
    }

    DisposableEffect(settings.volumeKeyNavigation, readerMode, panelModeEnabled, currentChapter?.chapterId, pageCount) {
        onRegisterVolumeKeyHandler { delta ->
            if (!settings.volumeKeyNavigation) false
            else {
                stepPage(delta)
                true
            }
        }
        onDispose {
            onRegisterVolumeKeyHandler(null)
        }
    }

    LaunchedEffect(brightnessOverride) {
        val target = if (brightnessOverride < 0f) -1f else brightnessOverride.coerceIn(0.03f, 1f)
        val win = activity?.window ?: return@LaunchedEffect
        val cur = win.attributes?.screenBrightness ?: -1f
        if (abs(cur - target) > 0.01f) {
            win.attributes = win.attributes?.apply { screenBrightness = target }
        }
    }

    LaunchedEffect(orientationLock) {
        activity?.requestedOrientation = when (orientationLock) {
            "PORTRAIT" -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            "LANDSCAPE" -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            else -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    LaunchedEffect(Unit) {
        runCatching { focusRequester.requestFocus() }
    }

    val themeExtras = LocalThemeExtras.current
    val bgColor = smartBgColor ?: themeExtras.readerBgColor
    val barSurfaceColor = themeExtras.readerControlsColor

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(bgColor)
            .focusRequester(focusRequester)
            .focusable()
            .onPreviewKeyEvent { evt ->
                if (evt.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (evt.key) {
                    Key.VolumeDown -> if (settings.volumeKeyNavigation) { stepPage(1); true } else false
                    Key.VolumeUp -> if (settings.volumeKeyNavigation) { stepPage(-1); true } else false
                    Key.DirectionRight, Key.PageDown, Key.Spacebar -> {
                        stepPage(if (readingDir == AndroidReadingDirection.RTL && evt.key == Key.DirectionRight) -1 else 1)
                        true
                    }
                    Key.DirectionLeft, Key.PageUp -> {
                        stepPage(if (readingDir == AndroidReadingDirection.RTL && evt.key == Key.DirectionLeft) 1 else -1)
                        true
                    }
                    Key.DirectionDown -> { stepPage(1); true }
                    Key.DirectionUp -> { stepPage(-1); true }
                    else -> false
                }
            }
    ) {
        val isWideTablet = maxWidth >= 720.dp
        when {
            isOpeningChapter -> {
                CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
            }
            loadError != null -> {
                Box(Modifier.align(Alignment.Center).padding(20.dp)) {
                    StatePlaceholderCard(
                        title = "Chapter Load Error",
                        subtitle = loadError.orEmpty(),
                        actionLabel = "Close Reader",
                        onAction = onClose
                    )
                }
            }
            pageSource != null -> {
                val src = pageSource!!
                when (readerMode) {
                    AndroidReaderMode.WEBTOON -> {
                        val listState = rememberLazyListState(
                            initialFirstVisibleItemIndex = currentPage.coerceIn(0, (pageCount - 1).coerceAtLeast(0))
                        )
                        var webtoonViewportSize by remember { mutableStateOf(IntSize.Zero) }
                        var webtoonPanX by remember(currentChapter?.chapterId) { mutableFloatStateOf(0f) }

                        LaunchedEffect(listState) {
                            snapshotFlow { listState.firstVisibleItemIndex }.collect { idx ->
                                if (idx != currentPage && idx in 0 until pageCount) {
                                    currentPage = idx
                                }
                            }
                        }
                        LaunchedEffect(scrollRequestTick) {
                            if (scrollRequestTick > 0 && currentPage in 0 until pageCount && listState.firstVisibleItemIndex != currentPage) {
                                listState.scrollToItem(currentPage)
                            }
                        }
                        LaunchedEffect(viewportStepRequest) {
                            val req = viewportStepRequest ?: return@LaunchedEffect
                            val delta = req.second
                            val stepPx = (webtoonViewportSize.height.takeIf { it > 0 } ?: 1000) * 0.65f
                            if (delta > 0) {
                                if (listState.canScrollForward) {
                                    listState.animateScrollBy(stepPx)
                                } else if (chapterIdx in 0 until chapters.lastIndex) {
                                    persistProgress()
                                    currentChapterId = chapters[chapterIdx + 1].chapterId
                                }
                            } else {
                                if (listState.canScrollBackward) {
                                    listState.animateScrollBy(-stepPx)
                                } else if (chapterIdx > 0) {
                                    persistProgress()
                                    currentChapterId = chapters[chapterIdx - 1].chapterId
                                }
                            }
                        }
                        val webtoonDragged by listState.interactionSource.collectIsDraggedAsState()
                        LaunchedEffect(autoScrollActive, autoPlayPaused, webtoonDragged, settings.autoScrollSpeed, settings.autoBoundaryDelaySec, settings.autoAdvanceNextChapter, currentChapter?.chapterId, pageCount) {
                            if (!autoScrollActive || autoPlayPaused) return@LaunchedEffect
                            val helper = com.margacis2.kotatsu.companion.core.ReaderAutomationHelper
                            var lastFrameMs = withFrameMillis { it }
                            while (autoScrollActive && !autoPlayPaused) {
                                val nowMs = withFrameMillis { it }
                                val dt = (nowMs - lastFrameMs).coerceAtLeast(0L)
                                lastFrameMs = nowMs
                                if (webtoonDragged || listState.isScrollInProgress) {
                                    delay(120L)
                                    lastFrameMs = withFrameMillis { it }
                                    continue
                                }
                                if (listState.canScrollForward) {
                                    val delta = helper.computeFrameScrollDeltaPx(dt, settings.autoScrollSpeed)
                                    if (delta > 0f) listState.scrollBy(delta)
                                } else {
                                    when (helper.resolveEndOfChapter(false, settings.autoAdvanceNextChapter, chapterIdx in 0 until chapters.lastIndex)) {
                                        com.margacis2.kotatsu.companion.core.ReaderAutomationHelper.BoundaryOutcome.ADVANCE_NEXT_CHAPTER -> {
                                            delay(helper.clampBoundaryDelayMillis(settings.autoBoundaryDelaySec))
                                            if (autoScrollActive && !autoPlayPaused && chapterIdx in 0 until chapters.lastIndex) {
                                                persistProgress()
                                                currentChapterId = chapters[chapterIdx + 1].chapterId
                                            }
                                            break
                                        }
                                        else -> {
                                            autoScrollActive = false
                                            autoPlayPaused = false
                                            showTransientStatus("Auto-scroll reached end of chapter")
                                            break
                                        }
                                    }
                                }
                            }
                        }

                        val zoomLockedNow by rememberUpdatedState(isZoomLocked)
                        val doubleSwipeNow by rememberUpdatedState(settings.doubleSwipeNextChapter)

                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .clipToBounds()
                                .onSizeChanged { webtoonViewportSize = it }
                                .detectBoundaryPullGesture(
                                    enabled = doubleSwipeNow,
                                    isVertical = true,
                                    isRtl = false,
                                    canScrollForwardProvider = { listState.canScrollForward },
                                    onPullForwardAtEnd = { handleEndBoundaryPull(isWebtoon = true) }
                                )
                                .pointerInput(settings.tapNavigationEnabled) {
                                    detectTapGestures(
                                        onDoubleTap = {
                                            if (zoomLockedNow) {
                                                showTransientStatus("Zoom locked at ${"%.2f".format(activeZoomScale)}x")
                                            } else {
                                                val next = if (activeZoomScale > 1.15f) 1f else 1.85f
                                                activeZoomScale = next
                                                webtoonPanX = 0f
                                            }
                                        },
                                        onTap = { controlsVisible = !controlsVisible }
                                    )
                                }
                                .pointerInput(Unit) {
                                    awaitEachGesture {
                                        awaitFirstDown(requireUnconsumed = false)
                                        while (true) {
                                            val evt = awaitPointerEvent()
                                            val pressed = evt.changes.filter { it.pressed }
                                            if (pressed.isEmpty()) break
                                            if (pressed.size >= 2) {
                                                val pan = evt.calculatePan()
                                                if (!zoomLockedNow) {
                                                    val zc = evt.calculateZoom()
                                                    val nextZoom = AndroidReaderGeometry.clampZoom(activeZoomScale * zc, 0.45f, 4.0f)
                                                    activeZoomScale = nextZoom
                                                }
                                                val curZ = activeZoomScale
                                                if (curZ > 1.03f) {
                                                    val (maxX, _) = AndroidReaderGeometry.computePanBounds(
                                                        size.width.toFloat(), size.height.toFloat(), curZ
                                                    )
                                                    webtoonPanX = (webtoonPanX + pan.x).coerceIn(-maxX, maxX)
                                                } else {
                                                    webtoonPanX = 0f
                                                }
                                                evt.changes.forEach { it.consume() }
                                            } else if (activeZoomScale > 1.03f) {
                                                val pan = evt.calculatePan()
                                                if (abs(pan.x) > abs(pan.y) * 1.15f && abs(pan.x) > 1.5f) {
                                                    val (maxX, _) = AndroidReaderGeometry.computePanBounds(
                                                        size.width.toFloat(), size.height.toFloat(), activeZoomScale
                                                    )
                                                    val nextX = (webtoonPanX + pan.x).coerceIn(-maxX, maxX)
                                                    if (abs(nextX - webtoonPanX) > 0.2f) {
                                                        webtoonPanX = nextX
                                                        evt.changes.forEach { if (it.positionChanged()) it.consume() }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                                .graphicsLayer {
                                    val z = activeZoomScale.coerceIn(0.45f, 4.0f)
                                    scaleX = z
                                    scaleY = z
                                    translationX = if (z > 1.03f) webtoonPanX else 0f
                                }
                        ) {
                            LazyColumn(
                                state = listState,
                                modifier = Modifier
                                    .fillMaxHeight()
                                    .widthIn(max = if (isWideTablet) 820.dp else Dp.Unspecified)
                                    .fillMaxWidth(webtoonWidthPct)
                                    .align(Alignment.Center),
                                verticalArrangement = Arrangement.spacedBy(settings.webtoonPageGapDp.dp)
                            ) {
                                items(pageCount, key = { idx -> "${src.chapter.chapterId}_$idx" }) { idx ->
                                    ReaderPageImageView(
                                        src = src,
                                        pageIndex = idx,
                                        useColorized = useColorizedOverlay,
                                        useTranslated = settings.translationEnabled && useTranslatedOverlay,
                                        pageScaleMode = pageScaleMode,
                                        colorManager = colorManager,
                                        translationManager = resolvedTranslationManager,
                                        settings = settings,
                                        cropBorders = cropBorders,
                                        colorRefreshTick = colorRefreshTick,
                                        translationRefreshTick = translationRefreshTick,
                                        completionEpoch = completionEpoch + translationEpoch,
                                        fillWidthWebtoon = true,
                                        onRatioKnown = { ratio ->
                                            if (ratio >= AndroidReaderGeometry.WIDE_PAGE_ASPECT_THRESHOLD) {
                                                wideIndices = wideIndices + idx
                                            }
                                        }
                                    )
                                }
                            }
                        }
                    }

                    AndroidReaderMode.TWO_PAGE -> {
                        val initialSlotIdx = remember(currentChapter?.chapterId) {
                            AndroidReaderGeometry.findSpreadSlotIndex(slots, currentPage)
                        }
                        val pagerState = rememberPagerState(
                            initialPage = initialSlotIdx,
                            pageCount = { slots.size.coerceAtLeast(1) }
                        )
                        val latestSlots by rememberUpdatedState(slots)
                        LaunchedEffect(pagerState) {
                            snapshotFlow { pagerState.settledPage }.collect { slotPage ->
                                latestSlots.getOrNull(slotPage)?.indices?.firstOrNull()?.let { firstPage ->
                                    if (firstPage != currentPage) currentPage = firstPage
                                }
                            }
                        }
                        LaunchedEffect(currentPage, slots) {
                            val targetSlot = AndroidReaderGeometry.findSpreadSlotIndex(slots, currentPage)
                            if (pagerState.currentPage != targetSlot && targetSlot in slots.indices) {
                                pagerState.scrollToPage(targetSlot)
                            }
                        }
                        HorizontalPager(
                            state = pagerState,
                            reverseLayout = readingDir == AndroidReadingDirection.RTL,
                            modifier = Modifier
                                .fillMaxSize()
                                .detectBoundaryPullGesture(
                                    enabled = settings.doubleSwipeNextChapter,
                                    isVertical = false,
                                    isRtl = readingDir == AndroidReadingDirection.RTL,
                                    canScrollForwardProvider = { pagerState.canScrollForward },
                                    onPullForwardAtEnd = { handleEndBoundaryPull(isWebtoon = false) }
                                )
                        ) { sIdx ->
                            val slot = slots.getOrNull(sIdx)
                            if (slot != null) {
                                val orderedIndices = if (readingDir == AndroidReadingDirection.RTL && slot.indices.size == 2) {
                                    listOf(slot.indices[1], slot.indices[0])
                                } else slot.indices
                                ZoomablePageContainer(
                                    baseZoom = if (isZoomLocked) activeZoomScale else 1f,
                                    isZoomLocked = isZoomLocked,
                                    onZoomChanged = { z -> updateActiveZoom(z) },
                                    onLockedZoomAttempt = {
                                        showTransientStatus("Zoom locked at ${"%.2f".format(activeZoomScale)}x")
                                    },
                                    onTapLeft = {
                                        if (settings.tapNavigationEnabled) stepPage(if (readingDir == AndroidReadingDirection.RTL) 1 else -1)
                                        else controlsVisible = !controlsVisible
                                    },
                                    onTapCenter = { controlsVisible = !controlsVisible },
                                    onTapRight = {
                                        if (settings.tapNavigationEnabled) stepPage(if (readingDir == AndroidReadingDirection.RTL) -1 else 1)
                                        else controlsVisible = !controlsVisible
                                    }
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxSize(),
                                        horizontalArrangement = Arrangement.Center,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        orderedIndices.forEach { pIdx ->
                                            ReaderPageImageView(
                                                src = src,
                                                pageIndex = pIdx,
                                                useColorized = useColorizedOverlay,
                                                useTranslated = settings.translationEnabled && useTranslatedOverlay,
                                                pageScaleMode = pageScaleMode,
                                                colorManager = colorManager,
                                                translationManager = resolvedTranslationManager,
                                                settings = settings,
                                                cropBorders = cropBorders,
                                                colorRefreshTick = colorRefreshTick,
                                                translationRefreshTick = translationRefreshTick,
                                                completionEpoch = completionEpoch + translationEpoch,
                                                fillWidthWebtoon = false,
                                                onRatioKnown = { r ->
                                                    if (r >= AndroidReaderGeometry.WIDE_PAGE_ASPECT_THRESHOLD) wideIndices = wideIndices + pIdx
                                                },
                                                modifier = Modifier.weight(1f).fillMaxHeight()
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    AndroidReaderMode.HORIZONTAL_STRIP -> {
                        val rowState = rememberLazyListState(
                            initialFirstVisibleItemIndex = currentPage.coerceIn(0, (pageCount - 1).coerceAtLeast(0))
                        )
                        var stripPanY by remember(currentChapter?.chapterId) { mutableFloatStateOf(0f) }

                        LaunchedEffect(rowState) {
                            snapshotFlow { rowState.firstVisibleItemIndex }.collect { idx ->
                                if (idx != currentPage && idx in 0 until pageCount) currentPage = idx
                            }
                        }
                        LaunchedEffect(scrollRequestTick) {
                            if (scrollRequestTick > 0 && currentPage in 0 until pageCount && rowState.firstVisibleItemIndex != currentPage) {
                                rowState.animateScrollToItem(currentPage)
                            }
                        }
                        val stripDragged by rowState.interactionSource.collectIsDraggedAsState()
                        LaunchedEffect(autoScrollActive, autoPlayPaused, stripDragged, settings.autoScrollSpeed, settings.autoBoundaryDelaySec, settings.autoAdvanceNextChapter, currentChapter?.chapterId, pageCount) {
                            if (!autoScrollActive || autoPlayPaused) return@LaunchedEffect
                            val helper = com.margacis2.kotatsu.companion.core.ReaderAutomationHelper
                            var lastFrameMs = withFrameMillis { it }
                            while (autoScrollActive && !autoPlayPaused) {
                                val nowMs = withFrameMillis { it }
                                val dt = (nowMs - lastFrameMs).coerceAtLeast(0L)
                                lastFrameMs = nowMs
                                if (stripDragged || rowState.isScrollInProgress) {
                                    delay(120L)
                                    lastFrameMs = withFrameMillis { it }
                                    continue
                                }
                                if (rowState.canScrollForward) {
                                    val delta = helper.computeFrameScrollDeltaPx(dt, settings.autoScrollSpeed)
                                    if (delta > 0f) rowState.scrollBy(delta)
                                } else {
                                    when (helper.resolveEndOfChapter(false, settings.autoAdvanceNextChapter, chapterIdx in 0 until chapters.lastIndex)) {
                                        com.margacis2.kotatsu.companion.core.ReaderAutomationHelper.BoundaryOutcome.ADVANCE_NEXT_CHAPTER -> {
                                            delay(helper.clampBoundaryDelayMillis(settings.autoBoundaryDelaySec))
                                            if (autoScrollActive && !autoPlayPaused && chapterIdx in 0 until chapters.lastIndex) {
                                                persistProgress()
                                                currentChapterId = chapters[chapterIdx + 1].chapterId
                                            }
                                            break
                                        }
                                        else -> {
                                            autoScrollActive = false
                                            autoPlayPaused = false
                                            showTransientStatus("Auto-scroll reached end of chapter")
                                            break
                                        }
                                    }
                                }
                            }
                        }

                        val zoomLockedStripNow by rememberUpdatedState(isZoomLocked)
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .clipToBounds()
                                .detectBoundaryPullGesture(
                                    enabled = settings.doubleSwipeNextChapter,
                                    isVertical = false,
                                    isRtl = readingDir == AndroidReadingDirection.RTL,
                                    canScrollForwardProvider = { rowState.canScrollForward },
                                    onPullForwardAtEnd = { handleEndBoundaryPull(isWebtoon = false) }
                                )
                                .pointerInput(settings.tapNavigationEnabled) {
                                    detectTapGestures(
                                        onDoubleTap = {
                                            if (zoomLockedStripNow) {
                                                showTransientStatus("Zoom locked at ${"%.2f".format(activeZoomScale)}x")
                                            } else {
                                                val next = if (activeZoomScale > 1.15f) 1f else 2.2f
                                                activeZoomScale = next
                                                stripPanY = 0f
                                            }
                                        },
                                        onTap = { tap ->
                                            val relX = tap.x / size.width.toFloat().coerceAtLeast(1f)
                                            when {
                                                !settings.tapNavigationEnabled -> controlsVisible = !controlsVisible
                                                relX < 0.25f -> stepPage(if (readingDir == AndroidReadingDirection.RTL) 1 else -1)
                                                relX > 0.75f -> stepPage(if (readingDir == AndroidReadingDirection.RTL) -1 else 1)
                                                else -> controlsVisible = !controlsVisible
                                            }
                                        }
                                    )
                                }
                                .pointerInput(Unit) {
                                    awaitEachGesture {
                                        awaitFirstDown(requireUnconsumed = false)
                                        while (true) {
                                            val evt = awaitPointerEvent()
                                            val pressed = evt.changes.filter { it.pressed }
                                            if (pressed.isEmpty()) break
                                            if (pressed.size >= 2) {
                                                val pan = evt.calculatePan()
                                                if (!zoomLockedStripNow) {
                                                    val zc = evt.calculateZoom()
                                                    val nextZoom = AndroidReaderGeometry.clampZoom(activeZoomScale * zc, 0.45f, 4.5f)
                                                    activeZoomScale = nextZoom
                                                }
                                                val curZ = activeZoomScale
                                                if (curZ > 1.03f) {
                                                    val (_, maxY) = AndroidReaderGeometry.computePanBounds(
                                                        size.width.toFloat(), size.height.toFloat(), curZ
                                                    )
                                                    stripPanY = (stripPanY + pan.y).coerceIn(-maxY, maxY)
                                                } else {
                                                    stripPanY = 0f
                                                }
                                                evt.changes.forEach { it.consume() }
                                            } else if (activeZoomScale > 1.03f) {
                                                val pan = evt.calculatePan()
                                                if (abs(pan.y) > abs(pan.x) * 1.15f && abs(pan.y) > 1.5f) {
                                                    val (_, maxY) = AndroidReaderGeometry.computePanBounds(
                                                        size.width.toFloat(), size.height.toFloat(), activeZoomScale
                                                    )
                                                    val nextY = (stripPanY + pan.y).coerceIn(-maxY, maxY)
                                                    if (abs(nextY - stripPanY) > 0.2f) {
                                                        stripPanY = nextY
                                                        evt.changes.forEach { if (it.positionChanged()) it.consume() }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                                .graphicsLayer {
                                    val z = activeZoomScale.coerceIn(0.45f, 4.5f)
                                    scaleX = z
                                    scaleY = z
                                    translationY = if (z > 1.03f) stripPanY else 0f
                                }
                        ) {
                            LazyRow(
                                state = rowState,
                                reverseLayout = readingDir == AndroidReadingDirection.RTL,
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.fillMaxSize()
                            ) {
                                items(pageCount, key = { idx -> "${src.chapter.chapterId}_strip_$idx" }) { idx ->
                                    val pageRatio = remember(src.pageStableKey(idx)) {
                                        (AndroidReaderGeometry.getCachedAspectRatio(src.pageStableKey(idx)) ?: 0.72f).coerceIn(0.25f, 3.0f)
                                    }
                                    Box(Modifier.fillParentMaxHeight().aspectRatio(pageRatio)) {
                                        ReaderPageImageView(
                                            src = src,
                                            pageIndex = idx,
                                            useColorized = useColorizedOverlay,
                                            useTranslated = settings.translationEnabled && useTranslatedOverlay,
                                            pageScaleMode = pageScaleMode,
                                            colorManager = colorManager,
                                            translationManager = resolvedTranslationManager,
                                            settings = settings,
                                            cropBorders = cropBorders,
                                            colorRefreshTick = colorRefreshTick,
                                            translationRefreshTick = translationRefreshTick,
                                            completionEpoch = completionEpoch + translationEpoch,
                                            fillWidthWebtoon = false,
                                            onRatioKnown = {}
                                        )
                                    }
                                }
                            }
                        }
                    }

                    AndroidReaderMode.SINGLE_PAGE -> {
                        val pagerState = rememberPagerState(
                            initialPage = currentPage.coerceIn(0, (pageCount - 1).coerceAtLeast(0)),
                            pageCount = { pageCount.coerceAtLeast(1) }
                        )
                        LaunchedEffect(pagerState) {
                            snapshotFlow { pagerState.settledPage }.collect { idx ->
                                if (idx != currentPage && idx in 0 until pageCount) currentPage = idx
                            }
                        }
                        LaunchedEffect(scrollRequestTick) {
                            if (scrollRequestTick > 0 && pagerState.currentPage != currentPage && currentPage in 0 until pageCount) {
                                pagerState.animateScrollToPage(currentPage)
                            }
                        }
                        HorizontalPager(
                            state = pagerState,
                            reverseLayout = readingDir == AndroidReadingDirection.RTL,
                            modifier = Modifier
                                .fillMaxSize()
                                .detectBoundaryPullGesture(
                                    enabled = settings.doubleSwipeNextChapter,
                                    isVertical = false,
                                    isRtl = readingDir == AndroidReadingDirection.RTL,
                                    canScrollForwardProvider = { pagerState.canScrollForward },
                                    onPullForwardAtEnd = { handleEndBoundaryPull(isWebtoon = false) }
                                )
                        ) { idx ->
                            val focusedPanel = if (panelModeEnabled) currentPagePanels.getOrNull(currentPanelIdx) else null
                            var origScaleMultiplier by remember(src.chapter.chapterId, idx, pageScaleMode) { mutableFloatStateOf(1f) }
                            val effectiveBaseScale = when {
                                isZoomLocked -> activeZoomScale
                                pageScaleMode == AndroidPageScaleMode.ORIGINAL -> origScaleMultiplier
                                else -> 1f
                            }
                            ZoomablePageContainer(
                                baseZoom = effectiveBaseScale,
                                isZoomLocked = isZoomLocked,
                                focusedPanel = focusedPanel,
                                onZoomChanged = { z -> updateActiveZoom(z) },
                                onLockedZoomAttempt = {
                                    showTransientStatus("Zoom locked at ${"%.2f".format(activeZoomScale)}x")
                                },
                                onTapLeft = {
                                    if (settings.tapNavigationEnabled) stepPage(if (readingDir == AndroidReadingDirection.RTL) 1 else -1)
                                    else controlsVisible = !controlsVisible
                                },
                                onTapCenter = { controlsVisible = !controlsVisible },
                                onTapRight = {
                                    if (settings.tapNavigationEnabled) stepPage(if (readingDir == AndroidReadingDirection.RTL) -1 else 1)
                                    else controlsVisible = !controlsVisible
                                },
                                onViewportSized = { viewW, viewH ->
                                    if (pageScaleMode == AndroidPageScaleMode.ORIGINAL && viewW > 0 && viewH > 0) {
                                        scope.launch {
                                            val dims = src.getOriginalPixelDimensions(idx)
                                            if (dims != null) {
                                                origScaleMultiplier = AndroidReaderGeometry.computeOriginalRelativeScale(
                                                    dims.first, dims.second, viewW.toFloat(), viewH.toFloat()
                                                )
                                            }
                                        }
                                    } else {
                                        origScaleMultiplier = 1f
                                    }
                                }
                            ) {
                                Box(Modifier.fillMaxSize()) {
                                    ReaderPageImageView(
                                        src = src,
                                        pageIndex = idx,
                                        useColorized = useColorizedOverlay,
                                        useTranslated = settings.translationEnabled && useTranslatedOverlay,
                                        pageScaleMode = pageScaleMode,
                                        colorManager = colorManager,
                                        translationManager = resolvedTranslationManager,
                                        settings = settings,
                                        cropBorders = cropBorders,
                                        colorRefreshTick = colorRefreshTick,
                                        translationRefreshTick = translationRefreshTick,
                                        completionEpoch = completionEpoch + translationEpoch,
                                        fillWidthWebtoon = false,
                                        onRatioKnown = { r ->
                                            if (r >= AndroidReaderGeometry.WIDE_PAGE_ASPECT_THRESHOLD) wideIndices = wideIndices + idx
                                        }
                                    )
                                    if (panelModeEnabled && showPanelOverlay && currentPagePanels.isNotEmpty() && idx == currentPage) {
                                        Canvas(Modifier.fillMaxSize()) {
                                            currentPagePanels.forEachIndexed { pNum, rect ->
                                                val active = pNum == currentPanelIdx
                                                drawRect(
                                                    color = if (active) Color(0xFFFF6B4A) else Color(0xFF56CCF2),
                                                    topLeft = Offset(rect.left * size.width, rect.top * size.height),
                                                    size = Size(rect.width * size.width, rect.height * size.height),
                                                    style = Stroke(width = if (active) 5f else 2f)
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

        // Floating bottom-start Reader Automation control pill across all modes
        if (autoScrollActive && pageCount > 0) {
            val isContinuous = readerMode == AndroidReaderMode.WEBTOON || readerMode == AndroidReaderMode.HORIZONTAL_STRIP
            Surface(
                color = Color.Black.copy(alpha = 0.78f),
                shape = RoundedCornerShape(20.dp),
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .navigationBarsPadding()
                    .padding(start = 10.dp, bottom = if (controlsVisible) 88.dp else 10.dp)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    TextButton(
                        onClick = { autoPlayPaused = !autoPlayPaused },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                    ) {
                        Text(if (autoPlayPaused) "Resume" else "Pause", style = MaterialTheme.typography.labelSmall, color = Color.White)
                    }
                    TextButton(
                        onClick = {
                            if (isContinuous) {
                                db.updateSettings(settings.copy(autoScrollSpeed = (settings.autoScrollSpeed - 0.875f).coerceAtLeast(1.0f)))
                            } else {
                                db.updateSettings(settings.copy(autoSwipeIntervalSec = (settings.autoSwipeIntervalSec + 2.0f).coerceAtMost(30.0f)))
                            }
                        },
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp)
                    ) {
                        Text("-", style = MaterialTheme.typography.labelMedium, color = Color.White)
                    }
                    Text(
                        text = if (isContinuous) com.margacis2.kotatsu.companion.core.ReaderAutomationHelper.formatSpeedMultiplier(settings.autoScrollSpeed)
                        else "${settings.autoSwipeIntervalSec.toInt()}s",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary
                    )
                    TextButton(
                        onClick = {
                            if (isContinuous) {
                                db.updateSettings(settings.copy(autoScrollSpeed = (settings.autoScrollSpeed + 0.875f).coerceAtMost(14.0f)))
                            } else {
                                db.updateSettings(settings.copy(autoSwipeIntervalSec = (settings.autoSwipeIntervalSec - 2.0f).coerceAtLeast(2.0f)))
                            }
                        },
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp)
                    ) {
                        Text("+", style = MaterialTheme.typography.labelMedium, color = Color.White)
                    }
                    TextButton(
                        onClick = {
                            autoScrollActive = false
                            autoPlayPaused = false
                        },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                    ) {
                        Text("Stop", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }

        // Unobtrusive bottom-right HUD pill when controls are hidden
        val currentChId = currentChapter?.chapterId ?: 0L
        val currentTransProg = translationChapterProgressMap[currentChId]
        val currentPageKey = pageSource?.takeIf { currentPage in 0 until it.pageCount }?.pageStableKey(currentPage).orEmpty()
        val curPageTransState = translationPageStates[currentPageKey]
        val curPageTranslatedReady = currentPageKey.isNotBlank() && (
            resolvedTranslationManager.resolveBestTranslatedFile(currentPageKey) != null ||
                resolvedTranslationManager.getMetadataForPage(currentPageKey) != null
            )
        val curPageTransColorReady = remember(currentPageKey, curPageTranslatedReady, colorRefreshTick, translationRefreshTick, settings.activeColorModelId, settings.colorPresetName, settings.colorStyleName) {
            val src = pageSource
            if (!curPageTranslatedReady || src == null || currentPage !in 0 until src.pageCount) false
            else {
                val trSrc = resolvedTranslationManager.resolveTranslatedColorizeSource(currentPageKey)
                if (trSrc == null) false
                else {
                    val (bf, isFree) = trSrc
                    val sha = resolvedTranslationManager.cachedFileSha256Hex(bf)
                    val id = colorManager.buildTaskIdentity(mangaId, src.chapter, currentPage, sha, settings, sourceVariant = ColorizationTaskIdentity.SOURCE_TRANSLATED)
                    (isFree && resolvedTranslationManager.resolveCachedTranslatedColorizedFile(currentPageKey, id.configDirKey()) != null) ||
                        colorManager.resolveBestColorizedFile(src.chapter, currentPage, currentPageKey, identity = id) != null
                }
            }
        }
        val chHasAnyTranslated = translatedPagesDb.values.any { it.chapterId == currentChId } || curPageTranslatedReady

        if (pageCount > 0 && !controlsVisible) {
            Row(
                modifier = Modifier.align(Alignment.BottomEnd).navigationBarsPadding().padding(10.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (settings.translationEnabled && (chHasAnyTranslated || curPageTransState?.isRunning == true || currentTransProg?.isRunning == true)) {
                    Surface(
                        onClick = {
                            val next = !useTranslatedOverlay
                            useTranslatedOverlay = next
                            db.updateSettings(settings.copy(showTranslatedInReader = next))
                        },
                        color = if (useTranslatedOverlay) Color(0xFF2AA876).copy(alpha = 0.88f) else Color.Black.copy(alpha = 0.56f),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Text(
                            when {
                                colorizeBusy && useTranslatedOverlay && useColorizedOverlay -> "Colorizing Trans..."
                                curPageTransState?.isRunning == true -> curPageTransState.stage.label.substringBefore("...")
                                currentTransProg?.isRunning == true -> "EN ${currentTransProg.completedPages}/${currentTransProg.totalPages}"
                                useTranslatedOverlay && useColorizedOverlay && curPageTransColorReady -> "Trans+Color"
                                useTranslatedOverlay && useColorizedOverlay && curPageTranslatedReady -> "Translated (No Color)"
                                useTranslatedOverlay && curPageTranslatedReady -> "Translated"
                                useTranslatedOverlay -> "Not Trans."
                                else -> "Original"
                            },
                            color = Color.White,
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                }
                if (chapterHasColorLayer || useColorizedOverlay) {
                    Surface(
                        onClick = {
                            val next = !useColorizedOverlay
                            useColorizedOverlay = next
                            db.updateSettings(settings.copy(showColorizedInReader = next))
                        },
                        color = if (useColorizedOverlay) MaterialTheme.colorScheme.primary.copy(alpha = 0.85f) else Color.Black.copy(alpha = 0.56f),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Text(
                            if (useColorizedOverlay) "AI Color" else "Original",
                            color = Color.White,
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                }
                if (settings.showReaderPageCounter) {
                    Surface(
                        color = Color.Black.copy(alpha = 0.56f),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Text(
                            buildString {
                                append("${currentPage + 1} / $pageCount")
                                if (isZoomLocked) append(" • ${"%.1f".format(activeZoomScale)}x")
                                if (panelModeEnabled && currentPagePanels.isNotEmpty()) {
                                    append(" • P${currentPanelIdx + 1}/${currentPagePanels.size}")
                                }
                                if (autoQueueState.isRunning && autoQueueState.chapterId == currentChapter?.chapterId) {
                                    append(" • AI p.${autoQueueState.activePageIndex + 1}")
                                }
                            },
                            color = Color.White,
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                }
            }
        }

        // Transient status toast positioned clearly below top bar
        if (pageStatusMsg != null) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                tonalElevation = 4.dp,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .statusBarsPadding()
                    .padding(
                        top = when {
                            !controlsVisible -> 18.dp
                            isWideTablet -> 76.dp
                            else -> 114.dp
                        },
                        start = 16.dp,
                        end = 16.dp
                    )
            ) {
                Text(
                    pageStatusMsg.orEmpty(),
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                    style = MaterialTheme.typography.labelMedium
                )
            }
        }

        // Simplified Clean Top Bar
        AnimatedVisibility(
            visible = controlsVisible,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.TopCenter)
        ) {
            val isBookmarked = remember(bookmarks, currentChapter, currentPage) {
                currentChapter != null && bookmarks.any { it.chapterId == currentChapter.chapterId && it.pageIndex == currentPage }
            }
            val onTogglePanels: () -> Unit = {
                if (!panelModeEnabled && panelDetector.modelManager.resolveActiveVariant(settings.selectedPanelModelId) == null) {
                    showPanelIntroDialog = true
                } else {
                    panelModeEnabled = !panelModeEnabled
                    if (panelModeEnabled && readerMode == AndroidReaderMode.WEBTOON) {
                        readerMode = AndroidReaderMode.SINGLE_PAGE
                    }
                }
            }
            val onToggleBookmark: () -> Unit = {
                val m = manga
                val ch = currentChapter
                if (m != null && ch != null) {
                    db.toggleBookmark(
                        CompanionBookmarkDto(
                            id = "bm_${m.mangaId}_${ch.chapterId}_$currentPage",
                            syncKey = ch.syncKey,
                            mangaId = m.mangaId,
                            mangaTitle = m.title,
                            sourceName = m.sourceName,
                            chapterId = ch.chapterId,
                            chapterTitle = ch.title,
                            chapterNumber = ch.number,
                            pageIndex = currentPage
                        )
                    )
                }
            }
            Surface(color = barSurfaceColor, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.statusBarsPadding().fillMaxWidth()) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        IconButton(onClick = { persistProgress(); onClose() }) {
                            Icon(AppIcons.ArrowBack, "Close Reader", tint = Color.White)
                        }
                        Column(Modifier.weight(1f).padding(end = 8.dp)) {
                            Text(manga?.title.orEmpty(), color = Color.White, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(currentChapter?.title.orEmpty(), color = Color.White.copy(alpha = 0.72f), style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }

                        // 1. AI Colorization (cleanly separated from AI Panels)
                        FilledTonalButton(
                            onClick = { showColorSheet = true },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                            colors = ButtonDefaults.filledTonalButtonColors(
                                containerColor = if (useColorizedOverlay) MaterialTheme.colorScheme.primary else Color.White.copy(alpha = 0.14f),
                                contentColor = Color.White
                            )
                        ) {
                            Icon(AppIcons.Palette, null, Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(
                                if (chapterProgressMap[currentChapter?.chapterId ?: 0L]?.isRunning == true) "AI..."
                                else if (useColorizedOverlay) "Color" else "AI",
                                maxLines = 1,
                                softWrap = false
                            )
                        }

                        if (isWideTablet) {
                            if (settings.translationEnabled) {
                                IconButton(onClick = { showTranslateSheet = true }) {
                                    Icon(
                                        AppIcons.Translate,
                                        "Translate Manga",
                                        tint = if (useTranslatedOverlay && curPageTranslatedReady) Color(0xFF2AA876) else Color.White
                                    )
                                }
                            }
                            IconButton(onClick = onTogglePanels) {
                                Icon(AppIcons.PanelAuto, "AI Panels", tint = if (panelModeEnabled) Color(0xFFFF6B4A) else Color.White)
                            }
                            IconButton(enabled = !shareBusy && pageSource != null, onClick = { shareColorizedChapter() }) {
                                Icon(AppIcons.Share, "Share Colorized Chapter", tint = Color.White)
                            }
                            IconButton(onClick = onToggleBookmark) {
                                Icon(
                                    if (isBookmarked) AppIcons.BookmarkFilled else AppIcons.BookmarkOutline,
                                    "Bookmark Page",
                                    tint = if (isBookmarked) Color(0xFFFF6B4A) else Color.White
                                )
                            }
                            IconButton(onClick = { showChaptersSheet = true }) {
                                Icon(AppIcons.ListView, "Chapters", tint = Color.White)
                            }
                            IconButton(onClick = { showSettingsSheet = true }) {
                                Icon(AppIcons.Settings, "Reader Settings", tint = Color.White)
                            }
                        }
                    }
                    if (!isWideTablet) {
                        HorizontalDivider(color = Color.White.copy(alpha = 0.08f))
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 2.dp),
                            horizontalArrangement = Arrangement.SpaceEvenly,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (settings.translationEnabled) {
                                CompactReaderTopAction(
                                    icon = AppIcons.Translate,
                                    label = if (currentTransProg?.isRunning == true) "${currentTransProg.completedPages}/${currentTransProg.totalPages}" else "Translate",
                                    tint = if (useTranslatedOverlay && curPageTranslatedReady) Color(0xFF2AA876) else Color.White,
                                    onClick = { showTranslateSheet = true }
                                )
                            }
                            CompactReaderTopAction(
                                icon = AppIcons.PanelAuto,
                                label = "Panels",
                                tint = if (panelModeEnabled) Color(0xFFFF6B4A) else Color.White,
                                onClick = onTogglePanels
                            )
                            CompactReaderTopAction(
                                icon = AppIcons.Share,
                                label = if (shareBusy) "Zip..." else "Share",
                                enabled = !shareBusy && pageSource != null,
                                tint = Color.White,
                                onClick = { shareColorizedChapter() }
                            )
                            CompactReaderTopAction(
                                icon = if (isBookmarked) AppIcons.BookmarkFilled else AppIcons.BookmarkOutline,
                                label = "Mark",
                                tint = if (isBookmarked) Color(0xFFFF6B4A) else Color.White,
                                onClick = onToggleBookmark
                            )
                            CompactReaderTopAction(
                                icon = AppIcons.ListView,
                                label = "Chapters",
                                tint = Color.White,
                                onClick = { showChaptersSheet = true }
                            )
                            CompactReaderTopAction(
                                icon = AppIcons.Settings,
                                label = "Options",
                                tint = Color.White,
                                onClick = { showSettingsSheet = true }
                            )
                        }
                    }
                }
            }
        }

        // Simplified Clean Bottom Bar
        AnimatedVisibility(
            visible = controlsVisible,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.BottomCenter)
        ) {
            Surface(color = barSurfaceColor, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.navigationBarsPadding().padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (showZoomBar) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("Zoom ${"%.2f".format(activeZoomScale)}x", color = Color.White, style = MaterialTheme.typography.labelSmall)
                            Slider(
                                value = activeZoomScale,
                                onValueChange = { z -> updateActiveZoom(z) },
                                valueRange = 0.45f..3.0f,
                                modifier = Modifier.weight(1f)
                            )
                            FilterChip(
                                selected = isZoomLocked,
                                onClick = { setZoomLock(!isZoomLocked, activeZoomScale) },
                                leadingIcon = {
                                    Icon(if (isZoomLocked) AppIcons.Lock else AppIcons.LockOpen, null, Modifier.size(14.dp))
                                },
                                label = { Text("Lock", maxLines = 1) }
                            )
                            TextButton(onClick = { updateActiveZoom(1f) }) { Text("1x", color = Color.White) }
                        }
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            items(AndroidPageScaleMode.entries) { sm ->
                                FilterChip(
                                    selected = pageScaleMode == sm,
                                    onClick = {
                                        pageScaleMode = sm
                                        savePerMangaMode(nextScaleMode = sm)
                                    },
                                    label = { Text(sm.label, maxLines = 1) }
                                )
                            }
                        }
                    }

                    if (pageCount > 1) {
                        Slider(
                            value = currentPage.toFloat(),
                            onValueChange = { jumpToPage(it.toInt()) },
                            valueRange = 0f..(pageCount - 1).coerceAtLeast(1).toFloat(),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        TextButton(
                            enabled = chapterIdx > 0,
                            onClick = { persistProgress(); currentChapterId = chapters[chapterIdx - 1].chapterId }
                        ) { Text("Prev Ch.", color = Color.White) }

                        if (panelModeEnabled) {
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                OutlinedButton(onClick = { stepPage(-1) }, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)) {
                                    Text(if (detectingPanels) "..." else "Prev P", color = Color.White)
                                }
                                Text("${currentPage + 1}/$pageCount", color = Color.White, style = MaterialTheme.typography.labelLarge)
                                OutlinedButton(onClick = { stepPage(1) }, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)) {
                                    Text("Next P", color = Color.White)
                                }
                            }
                        } else {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                TextButton(onClick = { showZoomBar = !showZoomBar }) {
                                    Text(
                                        "${"%.1f".format(activeZoomScale)}x ${if (isZoomLocked) "🔒" else "• Scale"}",
                                        color = Color.White,
                                        style = MaterialTheme.typography.labelMedium
                                    )
                                }
                                Text("${currentPage + 1} / $pageCount", color = Color.White, style = MaterialTheme.typography.titleSmall)
                                TextButton(onClick = {
                                    val modes = AndroidReaderMode.entries
                                    val next = modes[(modes.indexOf(readerMode) + 1) % modes.size]
                                    readerMode = next
                                    savePerMangaMode(nextMode = next)
                                    showTransientStatus("Mode: ${next.label}")
                                }) {
                                    Text(readerMode.label.substringBefore(" "), color = Color(0xFF56CCF2), style = MaterialTheme.typography.labelMedium)
                                }
                            }
                        }

                        TextButton(
                            enabled = chapterIdx in 0 until chapters.lastIndex,
                            onClick = { persistProgress(); currentChapterId = chapters[chapterIdx + 1].chapterId }
                        ) { Text("Next Ch.", color = Color.White) }
                    }
                }
            }
        }
    }

    // Dedicated Separated AI Colorizer Sheet
    if (showColorSheet) {
        val activeSpec = SharedColorizationCatalog.getSpec(settings.activeColorModelId)
        val localModelReady = modelStates[activeSpec.id] is AndroidModelDownloadState.Installed
        val pcConnected by colorManager.pcConnected.collectAsState()
        val pcCaps by colorManager.pcCapabilities.collectAsState()
        val pcStatusErr by colorManager.pcStatusError.collectAsState()
        val pcJob by colorManager.activePcJobStatus.collectAsState()
        val colorLastErr by colorManager.lastError.collectAsState()
        val pcColorReady = pcConnected && (pcCaps?.colorizationReady == true)
        val activeReady = when (settings.pcAiOffloadMode) {
            AndroidPcAiOffloadMode.PC_ONLY -> hasActivePc
            AndroidPcAiOffloadMode.PHONE_ONLY -> localModelReady
            AndroidPcAiOffloadMode.AUTO -> localModelReady || hasActivePc
        }
        var colorInlineError by remember { mutableStateOf<String?>(null) }
        LaunchedEffect(showColorSheet, settings.pcAiOffloadModeName, pairedPcs) {
            colorManager.refreshPcCapabilities(force = true)
        }
        val chId = currentChapter?.chapterId ?: 0L
        val batchState = chapterProgressMap[chId]
        val downloadedModels = remember(modelStates) {
            colorManager.availableModels.filter { modelStates[it.id] is AndroidModelDownloadState.Installed }
        }
        val colorSheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        fun closeColorSheet() {
            scope.launch { runCatching { colorSheetState.hide() } }.invokeOnCompletion { showColorSheet = false }
        }
        fun selectSheetDisplayMode(translated: Boolean, colorized: Boolean) {
            useTranslatedOverlay = translated
            useColorizedOverlay = colorized
            val nextSettings = settings.copy(
                translationEnabled = if (translated) true else settings.translationEnabled,
                showTranslatedInReader = translated,
                showColorizedInReader = colorized
            )
            db.updateSettings(nextSettings)
            if (translated) {
                val src = pageSource
                val pk = src?.takeIf { currentPage in 0 until it.pageCount }?.pageStableKey(currentPage)
                if (pk != null && resolvedTranslationManager.resolveBestTranslatedFile(pk) == null) {
                    showTransientStatus("Page ${currentPage + 1} not translated yet — tap Translate.")
                }
            }
        }
        ModalBottomSheet(onDismissRequest = { showColorSheet = false }, sheetState = colorSheetState) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("AI Colorizer", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Text("Display Mode (each variant is cached independently)", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilterChip(
                            selected = !useTranslatedOverlay && !useColorizedOverlay,
                            onClick = { selectSheetDisplayMode(translated = false, colorized = false) },
                            label = { Text("Original", maxLines = 1) },
                            modifier = Modifier.weight(1f)
                        )
                        FilterChip(
                            selected = !useTranslatedOverlay && useColorizedOverlay,
                            onClick = { selectSheetDisplayMode(translated = false, colorized = true) },
                            label = { Text("Original + Color", maxLines = 1) },
                            modifier = Modifier.weight(1f)
                        )
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilterChip(
                            selected = useTranslatedOverlay && !useColorizedOverlay,
                            onClick = { selectSheetDisplayMode(translated = true, colorized = false) },
                            label = { Text("Translated", maxLines = 1) },
                            modifier = Modifier.weight(1f)
                        )
                        FilterChip(
                            selected = useTranslatedOverlay && useColorizedOverlay,
                            onClick = { selectSheetDisplayMode(translated = true, colorized = true) },
                            label = { Text("Translated + Color", maxLines = 1) },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }

                // PC AI Connection & Processing Mode Card
                EditorialCard {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        val procDevice = when {
                            settings.pcAiOffloadMode == AndroidPcAiOffloadMode.PHONE_ONLY -> "Phone (Local)"
                            pcColorReady -> "${pcCaps?.pcName ?: "Windows PC"} (Remote)"
                            settings.pcAiOffloadMode == AndroidPcAiOffloadMode.PC_ONLY -> "PC Required"
                            localModelReady -> "Phone (Local Fallback)"
                            else -> "Not Ready"
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "Processing: $procDevice",
                                style = MaterialTheme.typography.labelLarge,
                                color = if (pcColorReady || localModelReady) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                            )
                            Text(
                                if (pcConnected) "PC Connected" else if (hasActivePc) "PC Disconnected" else "No PC Paired",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (pcConnected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                            )
                        }
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            items(AndroidPcAiOffloadMode.entries) { mode ->
                                FilterChip(
                                    selected = settings.pcAiOffloadMode == mode,
                                    onClick = { db.updateSettings(settings.copy(pcAiOffloadModeName = mode.name)) },
                                    label = {
                                        Text(
                                            when (mode) {
                                                AndroidPcAiOffloadMode.AUTO -> "Auto"
                                                AndroidPcAiOffloadMode.PC_ONLY -> "PC"
                                                AndroidPcAiOffloadMode.PHONE_ONLY -> "Phone"
                                            },
                                            maxLines = 1
                                        )
                                    }
                                )
                            }
                        }
                        if (pcConnected && pcCaps != null) {
                            val backendLabel = if (pcCaps!!.directMlAvailable) "DirectML GPU / CPU (${pcCaps!!.gpuName.ifBlank { "Windows" }})" else "CPU"
                            Text(
                                "PC Color Models: ${if (pcCaps!!.colorizationReady) "${pcCaps!!.installedColorModels.size} ready (${pcCaps!!.activeColorModelId})" else "None"} • Backend: $backendLabel",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else if (!pcStatusErr.isNullOrBlank() && settings.pcAiOffloadMode != AndroidPcAiOffloadMode.PHONE_ONLY) {
                            Text(
                                "PC status: $pcStatusErr",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                        if (colorizeBusy && pcJob?.state == "RUNNING") {
                            LinearProgressIndicator(progress = { pcJob!!.progress.coerceIn(0.05f, 1f) }, modifier = Modifier.fillMaxWidth())
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                Text(pcJob!!.stage.ifBlank { "Colorizing on PC..." }, style = MaterialTheme.typography.labelSmall)
                                TextButton(onClick = { scope.launch { colorManager.cancelActivePcJob() } }) { Text("Cancel") }
                            }
                        }
                        val errMsg = colorInlineError ?: colorLastErr
                        if (!errMsg.isNullOrBlank()) {
                            Text(errMsg, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                        }
                    }
                }

                // Active Model Selector + Instant Ready/Download Check
                EditorialCard {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            "Model: ${activeSpec.name} (${when {
                                pcColorReady && settings.pcAiOffloadMode != AndroidPcAiOffloadMode.PHONE_ONLY -> "PC Ready"
                                localModelReady -> "Ready on Phone"
                                settings.pcAiOffloadMode == AndroidPcAiOffloadMode.PC_ONLY -> "PC Required"
                                else -> "Not Downloaded"
                            }})",
                            style = MaterialTheme.typography.labelLarge,
                            color = if (activeReady) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                        )
                        if (downloadedModels.isNotEmpty()) {
                            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                items(downloadedModels, key = { it.id }) { m ->
                                    FilterChip(
                                        selected = settings.activeColorModelId == m.id,
                                        onClick = { db.updateSettings(settings.copy(activeColorModelId = m.id)) },
                                        label = { Text(m.name.substringBefore(" ("), maxLines = 1) }
                                    )
                                }
                            }
                        } else if (settings.pcAiOffloadMode != AndroidPcAiOffloadMode.PC_ONLY && !pcColorReady) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                listOf("mini_unet_mobilenet_v3", "manga_colorizer_v2_int8").forEach { quickId ->
                                    val spec = SharedColorizationCatalog.getSpec(quickId)
                                    val st = modelStates[quickId]
                                    OutlinedButton(
                                        onClick = {
                                            colorManager.startOrResumeDownload(quickId)
                                            db.updateSettings(settings.copy(activeColorModelId = quickId))
                                        }
                                    ) {
                                        Text(
                                            when (st) {
                                                is AndroidModelDownloadState.Downloading -> "${spec.name.substringBefore(" ")} ${(st.downloadedBytes * 100 / st.totalBytes.coerceAtLeast(1))}%"
                                                else -> "Download ${spec.name.substringBefore(" ")} (${FormatUtils.formatSizeBytes(spec.expectedSizeBytes)})"
                                            },
                                            maxLines = 1
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // Primary Colorize & Translate+Color Actions
                fun triggerTranslateAndColorCurrentPage(forceColorize: Boolean) {
                    val src = pageSource ?: return
                    val pIdx = currentPage
                    scope.launch {
                        colorizeBusy = true
                        colorInlineError = null
                        try {
                            resolvedTranslationManager.releaseIdleMemory()
                            val pageKey = src.pageStableKey(pIdx)
                            val (origBytes, origHash) = src.loadPageBytesWithHash(pIdx)
                            if (origBytes.isEmpty()) {
                                colorInlineError = "Failed to load page ${pIdx + 1}"
                                return@launch
                            }
                            if (resolvedTranslationManager.getMetadataForPage(pageKey) == null) {
                                val trRes = resolvedTranslationManager.translatePage(
                                    mangaId = mangaId,
                                    chapter = src.chapter,
                                    pageIndex = pIdx,
                                    pageKey = pageKey,
                                    imageBytes = origBytes,
                                    contentSha256 = origHash,
                                    sourceLangHint = defaultLangHint,
                                    readingDirection = readingDir
                                )
                                if (trRes.isFailure) {
                                    val msg = trRes.exceptionOrNull()?.message ?: "Translation failed"
                                    colorInlineError = msg
                                    showTransientStatus(msg)
                                    return@launch
                                }
                            }
                            val trSrc = resolvedTranslationManager.resolveTranslatedColorizeSource(pageKey)
                            val origColorId = colorManager.buildTaskIdentity(
                                mangaId, src.chapter, pIdx, origHash, settings,
                                sourceVariant = ColorizationTaskIdentity.SOURCE_ORIGINAL
                            )
                            val existingOrigColor = if (!forceColorize) {
                                colorManager.resolveBestColorizedFile(src.chapter, pIdx, pageKey, identity = origColorId)
                            } else null

                            if (existingOrigColor != null && resolvedTranslationManager.getMetadataForPage(pageKey) != null) {
                                resolvedTranslationManager.compositeTranslatedTextOntoColorizedFile(
                                    pageKey = pageKey,
                                    colorizedBaseFile = existingOrigColor,
                                    colorConfigKey = origColorId.configDirKey(),
                                    settings = settings,
                                    inpaintedArtworkFile = resolvedTranslationManager.resolveInpaintedArtworkFile(pageKey),
                                    forceReprocess = true
                                ).onSuccess {
                                    useColorizedOverlay = true
                                    useTranslatedOverlay = true
                                    db.updateSettings(settings.copy(translationEnabled = true, showColorizedInReader = true, showTranslatedInReader = true))
                                    translationRefreshTick++
                                    colorRefreshTick++
                                    showTransientStatus("Translated + Color ready for page ${pIdx + 1}")
                                }.onFailure { err ->
                                    colorInlineError = err.message ?: "Composite failed"
                                    showTransientStatus(colorInlineError!!)
                                }
                            } else {
                                val baseFile = trSrc?.first
                                val baseBytes = baseFile?.takeIf { it.exists() }?.readBytes() ?: origBytes
                                val baseSha = if (baseFile != null && baseFile.exists()) {
                                    resolvedTranslationManager.cachedFileSha256Hex(baseFile)
                                } else origHash
                                val id = colorManager.buildTaskIdentity(
                                    mangaId, src.chapter, pIdx, baseSha, settings,
                                    sourceVariant = ColorizationTaskIdentity.SOURCE_TRANSLATED
                                )
                                attemptedAutoTransColor.remove("$pageKey|${id.configDirKey()}")
                                colorManager.colorizePage(pageKey, baseBytes, forceReprocess = forceColorize, identity = id)
                                    .onSuccess { coloredBase ->
                                        val hasMeta = resolvedTranslationManager.getMetadataForPage(pageKey) != null
                                        val finalRes = if (hasMeta) {
                                            resolvedTranslationManager.compositeTranslatedTextOntoColorizedFile(
                                                pageKey = pageKey,
                                                colorizedBaseFile = coloredBase,
                                                colorConfigKey = id.configDirKey(),
                                                settings = settings,
                                                forceReprocess = true
                                            )
                                        } else Result.success(coloredBase)
                                        finalRes.onSuccess {
                                            useColorizedOverlay = true
                                            useTranslatedOverlay = true
                                            db.updateSettings(settings.copy(translationEnabled = true, showColorizedInReader = true, showTranslatedInReader = true))
                                            translationRefreshTick++
                                            colorRefreshTick++
                                            showTransientStatus("Translated + Color page ${pIdx + 1} (${lastDiag?.inferenceMs ?: 0}ms)")
                                        }.onFailure { err ->
                                            colorInlineError = err.message ?: "Text composite failed"
                                            showTransientStatus(colorInlineError!!)
                                        }
                                    }
                                    .onFailure { err ->
                                        colorInlineError = err.message ?: "Colorization failed"
                                        showTransientStatus(colorInlineError!!)
                                    }
                            }
                        } finally {
                            colorizeBusy = false
                        }
                    }
                }

                val hasTrNow = pageSource?.takeIf { currentPage in 0 until it.pageCount }
                    ?.let { resolvedTranslationManager.resolveBestTranslatedFile(it.pageStableKey(currentPage)) != null } == true

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        enabled = !colorizeBusy && pageSource != null && activeReady,
                        onClick = {
                            if (useTranslatedOverlay) {
                                triggerTranslateAndColorCurrentPage(forceColorize = true)
                            } else {
                                val src = pageSource ?: return@Button
                                val pIdx = currentPage
                                scope.launch {
                                    colorizeBusy = true
                                    colorInlineError = null
                                    resolvedTranslationManager.releaseIdleMemory()
                                    val pageKey = src.pageStableKey(pIdx)
                                    val (bytes, hash) = src.loadPageBytesWithHash(pIdx)
                                    val id = colorManager.buildTaskIdentity(
                                        mangaId, src.chapter, pIdx, hash, settings,
                                        sourceVariant = ColorizationTaskIdentity.SOURCE_ORIGINAL
                                    )
                                    colorManager.colorizePage(pageKey, bytes, forceReprocess = true, identity = id)
                                        .onSuccess {
                                            useColorizedOverlay = true
                                            useTranslatedOverlay = false
                                            db.updateSettings(settings.copy(showColorizedInReader = true, showTranslatedInReader = false))
                                            colorRefreshTick++
                                            showTransientStatus("Colorized page ${pIdx + 1} (${lastDiag?.inferenceMs ?: 0}ms)")
                                        }
                                        .onFailure { err ->
                                            colorInlineError = err.message ?: "Colorization failed"
                                            showTransientStatus(colorInlineError!!)
                                        }
                                    colorizeBusy = false
                                }
                            }
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(
                            if (colorizeBusy) "Working..."
                            else if (useTranslatedOverlay && hasTrNow) "Colorize Trans."
                            else "Colorize Page",
                            maxLines = 1
                        )
                    }

                    Button(
                        enabled = !colorizeBusy && pageSource != null && activeReady,
                        onClick = { triggerTranslateAndColorCurrentPage(forceColorize = false) },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(
                            if (colorizeBusy) "Working..." else "Translate + Color",
                            maxLines = 1
                        )
                    }
                }

                val trColorProg = translateColorProgressMap[chId]
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        enabled = pageSource != null && (batchState?.isRunning == true || activeReady),
                        onClick = {
                            val src = pageSource ?: return@OutlinedButton
                            if (batchState?.isRunning == true) {
                                colorManager.cancelChapterColorization(src.chapter.chapterId)
                            } else {
                                useColorizedOverlay = true
                                if (settings.colorizeInBackgroundService && !useTranslatedOverlay) {
                                    colorManager.startBackgroundChapterColorization(mangaId, src.chapter)
                                    showTransientStatus("Background AI chapter colorization started")
                                } else {
                                    val forTranslated = useTranslatedOverlay
                                    colorManager.startChapterColorization(
                                        chapterId = src.chapter.chapterId,
                                        totalPages = src.pageCount,
                                        pageKeyProvider = { idx -> src.pageStableKey(idx) },
                                        pageBytesLoader = { idx ->
                                            val pk = src.pageStableKey(idx)
                                            val tr = if (forTranslated) resolvedTranslationManager.resolveTranslatedColorizeSource(pk) else null
                                            tr?.first?.takeIf { it.exists() }?.readBytes() ?: src.loadPageBytes(idx)
                                        },
                                        identityProvider = { idx, _ ->
                                            val pk = src.pageStableKey(idx)
                                            val tr = if (forTranslated) resolvedTranslationManager.resolveTranslatedColorizeSource(pk) else null
                                            if (tr != null) {
                                                val sha = resolvedTranslationManager.cachedFileSha256Hex(tr.first)
                                                colorManager.buildTaskIdentity(mangaId, src.chapter, idx, sha, settings, sourceVariant = ColorizationTaskIdentity.SOURCE_TRANSLATED)
                                            } else {
                                                val h = src.getOrComputePageContentSha256(idx)
                                                colorManager.buildTaskIdentity(mangaId, src.chapter, idx, h, settings, sourceVariant = ColorizationTaskIdentity.SOURCE_ORIGINAL)
                                            }
                                        },
                                        onPageCompleted = { idx, outFile, id ->
                                            if (id != null && id.sourceVariant == ColorizationTaskIdentity.SOURCE_TRANSLATED) {
                                                val pk = src.pageStableKey(idx)
                                                if (resolvedTranslationManager.getMetadataForPage(pk) != null) {
                                                    resolvedTranslationManager.compositeTranslatedTextOntoColorizedFile(
                                                        pk, outFile, id.configDirKey(), settings, forceReprocess = true
                                                    )
                                                }
                                            }
                                            colorRefreshTick++
                                        }
                                    )
                                }
                            }
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(
                            if (batchState?.isRunning == true) "Stop (${batchState.completed}/${batchState.total})"
                            else "Colorize Chapter",
                            maxLines = 1
                        )
                    }

                    OutlinedButton(
                        enabled = pageSource != null && (trColorProg?.isRunning == true || activeReady),
                        onClick = {
                            val src = pageSource ?: return@OutlinedButton
                            if (trColorProg?.isRunning == true) {
                                colorManager.cancelChapterTranslateAndColor(src.chapter.chapterId)
                            } else {
                                useTranslatedOverlay = true
                                useColorizedOverlay = true
                                db.updateSettings(settings.copy(translationEnabled = true, showTranslatedInReader = true, showColorizedInReader = true))
                                colorManager.startChapterTranslateAndColor(
                                    mangaId = mangaId,
                                    chapter = src.chapter,
                                    totalPages = src.pageCount,
                                    sourceLangHint = defaultLangHint,
                                    readingDirection = readingDir,
                                    translationManager = resolvedTranslationManager,
                                    pageKeyProvider = { idx -> src.pageStableKey(idx) },
                                    pageBytesAndHashLoader = { idx -> src.loadPageBytesWithHash(idx) },
                                    retryFailedOnly = (trColorProg?.failed ?: 0) > 0,
                                    onPageCompleted = { _, _ ->
                                        colorRefreshTick++
                                        translationRefreshTick++
                                    }
                                )
                            }
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(
                            when {
                                trColorProg?.isRunning == true -> "Stop (${trColorProg.completed}/${trColorProg.total})"
                                (trColorProg?.failed ?: 0) > 0 -> "Retry T+C (${trColorProg!!.failed})"
                                else -> "Trans+Color Ch."
                            },
                            maxLines = 1
                        )
                    }
                }
                if (trColorProg != null && (trColorProg.isRunning || !trColorProg.errorMessage.isNullOrBlank())) {
                    if (trColorProg.isRunning && trColorProg.total > 0) {
                        LinearProgressIndicator(
                            progress = { (trColorProg.completed.toFloat() / trColorProg.total.toFloat()).coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    Text(
                        trColorProg.errorMessage ?: trColorProg.currentStage,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (!trColorProg.errorMessage.isNullOrBlank()) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                if (batchState != null && (batchState.isRunning || !batchState.errorMessage.isNullOrBlank())) {
                    if (batchState.isRunning && batchState.total > 0) {
                        LinearProgressIndicator(
                            progress = { (batchState.completed.toFloat() / batchState.total.toFloat()).coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    batchState.errorMessage?.takeIf { it.isNotBlank() }?.let { err ->
                        Text(err, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                    }
                }

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Run Chapter AI in Background Service", style = MaterialTheme.typography.bodyMedium)
                        Text("Keeps coloring with notification if you minimize or lock screen", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(
                        checked = settings.colorizeInBackgroundService,
                        onCheckedChange = { db.updateSettings(settings.copy(colorizeInBackgroundService = it)) }
                    )
                }

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Auto-Colorize Next Pages", style = MaterialTheme.typography.bodyMedium)
                    Switch(
                        checked = settings.autoColorizeEnabled,
                        onCheckedChange = {
                            val nextOverlay = if (it) true else useColorizedOverlay
                            useColorizedOverlay = nextOverlay
                            db.updateSettings(settings.copy(autoColorizeEnabled = it, showColorizedInReader = nextOverlay))
                        }
                    )
                }

                Text("Content Preset & Style", style = MaterialTheme.typography.labelMedium)
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(SharedContentPreset.entries) { p ->
                        FilterChip(
                            selected = settings.colorPresetName == p.name,
                            onClick = { db.updateSettings(settings.copy(colorPresetName = p.name)) },
                            label = { Text(p.label, maxLines = 1) }
                        )
                    }
                }
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(SharedColorStyle.entries) { st ->
                        FilterChip(
                            selected = settings.colorStyleName == st.name,
                            onClick = { db.updateSettings(settings.copy(colorStyleName = st.name)) },
                            label = { Text(st.label, maxLines = 1) }
                        )
                    }
                }

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    OutlinedButton(enabled = !shareBusy && pageSource != null, onClick = {
                        scope.launch { runCatching { colorSheetState.hide() } }.invokeOnCompletion { showColorSheet = false; shareColorizedChapter() }
                    }) {
                        Icon(AppIcons.Share, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Share Colorized Chapter")
                    }
                    TextButton(onClick = ::closeColorSheet) { Text("Done") }
                }
                Spacer(Modifier.height(14.dp))
            }
        }
    }

    if (showSettingsSheet) {
        val readerSettingsSheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        fun closeSettingsSheet() {
            savePerMangaMode(nextWebtoonWidth = webtoonWidthPct)
            scope.launch { runCatching { readerSettingsSheetState.hide() } }.invokeOnCompletion {
                showSettingsSheet = false
            }
        }
        ModalBottomSheet(
            onDismissRequest = {
                savePerMangaMode(nextWebtoonWidth = webtoonWidthPct)
                showSettingsSheet = false
            },
            sheetState = readerSettingsSheetState
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("Reader Settings", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Text("Reading Mode", style = MaterialTheme.typography.labelMedium)
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(AndroidReaderMode.entries) { m ->
                        FilterChip(
                            selected = readerMode == m,
                            onClick = { readerMode = m; savePerMangaMode(nextMode = m) },
                            label = { Text(m.label) }
                        )
                    }
                }
                Text("Reading Direction", style = MaterialTheme.typography.labelMedium)
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(AndroidReadingDirection.entries) { dir ->
                        FilterChip(
                            selected = readingDir == dir,
                            onClick = { readingDir = dir; savePerMangaMode(nextDir = dir) },
                            label = { Text(dir.label) }
                        )
                    }
                }
                Text("Image Scale & Fit", style = MaterialTheme.typography.labelMedium)
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(AndroidPageScaleMode.entries) { sm ->
                        FilterChip(
                            selected = pageScaleMode == sm,
                            onClick = { pageScaleMode = sm; savePerMangaMode(nextScaleMode = sm) },
                            label = { Text(sm.label) }
                        )
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Lock Zoom Level (${"%.2f".format(activeZoomScale)}x)")
                        Text("Holds scale across pages and locks pinch/double-tap", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(
                        checked = isZoomLocked,
                        onCheckedChange = { setZoomLock(it, activeZoomScale) }
                    )
                }
                if (readerMode == AndroidReaderMode.WEBTOON) {
                    Text("Webtoon Column Width (${(webtoonWidthPct * 100).toInt()}%)", style = MaterialTheme.typography.labelMedium)
                    Slider(
                        value = webtoonWidthPct,
                        onValueChange = { webtoonWidthPct = it },
                        onValueChangeFinished = { savePerMangaMode(nextWebtoonWidth = webtoonWidthPct) },
                        valueRange = 0.5f..1.0f
                    )
                }
                val isContinuousAutomation = readerMode == AndroidReaderMode.WEBTOON || readerMode == AndroidReaderMode.HORIZONTAL_STRIP
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(if (isContinuousAutomation) "Auto-Scroll (Continuous)" else "Auto-Swipe (Timed Pages)")
                        Text(
                            when {
                                autoScrollActive && autoPlayPaused -> "Paused"
                                autoScrollActive -> "Running (${if (isContinuousAutomation) com.margacis2.kotatsu.companion.core.ReaderAutomationHelper.formatSpeedMultiplier(settings.autoScrollSpeed) else "${settings.autoSwipeIntervalSec.toInt()}s"})"
                                else -> "Off"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(checked = autoScrollActive, onCheckedChange = { autoScrollActive = it; autoPlayPaused = false })
                }
                if (isContinuousAutomation) {
                    Text(
                        "Scroll Speed (${com.margacis2.kotatsu.companion.core.ReaderAutomationHelper.formatSpeedMultiplier(settings.autoScrollSpeed)})",
                        style = MaterialTheme.typography.labelMedium
                    )
                    Slider(
                        value = settings.autoScrollSpeed,
                        onValueChange = { db.updateSettings(settings.copy(autoScrollSpeed = it)) },
                        valueRange = 1.0f..14.0f
                    )
                } else {
                    Text(
                        "Page Interval (${settings.autoSwipeIntervalSec.toInt()}s)",
                        style = MaterialTheme.typography.labelMedium
                    )
                    Slider(
                        value = settings.autoSwipeIntervalSec,
                        onValueChange = { db.updateSettings(settings.copy(autoSwipeIntervalSec = it)) },
                        valueRange = 2.0f..30.0f
                    )
                }
                Text(
                    "Chapter-End Delay (${settings.autoBoundaryDelaySec.toInt()}s)",
                    style = MaterialTheme.typography.labelMedium
                )
                Slider(
                    value = settings.autoBoundaryDelaySec,
                    onValueChange = { db.updateSettings(settings.copy(autoBoundaryDelaySec = it)) },
                    valueRange = 1.0f..10.0f
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Auto-Advance Next Chapter")
                    Switch(checked = settings.autoAdvanceNextChapter, onCheckedChange = { db.updateSettings(settings.copy(autoAdvanceNextChapter = it)) })
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Resume Automation After Background")
                    Switch(checked = settings.autoResumeAfterBackground, onCheckedChange = { db.updateSettings(settings.copy(autoResumeAfterBackground = it)) })
                }
                Text("Screen Orientation", style = MaterialTheme.typography.labelMedium)
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(listOf("AUTO", "PORTRAIT", "LANDSCAPE")) { ori ->
                        FilterChip(selected = orientationLock == ori, onClick = { orientationLock = ori }, label = { Text(ori) })
                    }
                }
                Text("Screen Brightness (${if (brightnessOverride < 0f) "System" else "${(brightnessOverride * 100).toInt()}%"})", style = MaterialTheme.typography.labelMedium)
                Slider(
                    value = if (brightnessOverride < 0f) 0f else brightnessOverride,
                    onValueChange = { brightnessOverride = if (it <= 0.02f) -1f else it },
                    valueRange = 0f..1f
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Volume Keys Turn Pages")
                    Switch(checked = settings.volumeKeyNavigation, onCheckedChange = { db.updateSettings(settings.copy(volumeKeyNavigation = it)) })
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Double-Swipe / Scroll for Next Chapter")
                        Text("Swipe or pull past the end of chapter twice to continue", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(checked = settings.doubleSwipeNextChapter, onCheckedChange = { db.updateSettings(settings.copy(doubleSwipeNextChapter = it)) })
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Auto-Crop Scanner Borders")
                    Switch(checked = cropBorders, onCheckedChange = { cropBorders = it; savePerMangaMode(nextCrop = it) })
                }
                if (panelModeEnabled) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("Show AI Panel Boxes Overlay")
                        Switch(checked = showPanelOverlay, onCheckedChange = { showPanelOverlay = it })
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = ::closeSettingsSheet) { Text("Done") }
                }
                Spacer(Modifier.height(12.dp))
            }
        }
    }

    if (showChaptersSheet) {
        val chaptersSheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(onDismissRequest = { showChaptersSheet = false }, sheetState = chaptersSheetState) {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Chapters (${chapters.size})", style = MaterialTheme.typography.titleMedium)
                LazyColumn(Modifier.heightIn(max = 380.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(chapters, key = { it.chapterId }) { ch ->
                        EditorialCard(onClick = {
                            persistProgress()
                            currentChapterId = ch.chapterId
                            scope.launch { runCatching { chaptersSheetState.hide() } }.invokeOnCompletion { showChaptersSheet = false }
                        }) {
                            Row(Modifier.fillMaxWidth().padding(12.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text(
                                    ch.title,
                                    fontWeight = if (ch.chapterId == currentChapterId) FontWeight.Bold else FontWeight.Normal,
                                    color = if (ch.chapterId == currentChapterId) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.weight(1f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    if (ch.hasColorizedLayer) Text("AI Color", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                                    if (ch.isLocallyAvailable) Text("Offline", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.secondary)
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))
            }
        }
    }

    if (showTranslateSheet) {
        ReaderTranslationSheet(
            mangaId = mangaId,
            currentPage = currentPage,
            pageCount = pageCount,
            sourceLangHint = defaultLangHint,
            readingDirection = readingDir,
            pageSource = pageSource,
            db = db,
            settings = settings,
            translationManager = resolvedTranslationManager,
            useTranslatedOverlay = useTranslatedOverlay,
            useColorizedOverlay = useColorizedOverlay,
            onSelectDisplayMode = { translated, colorized ->
                useTranslatedOverlay = translated
                useColorizedOverlay = colorized
                db.updateSettings(
                    settings.copy(
                        translationEnabled = if (translated) true else settings.translationEnabled,
                        showTranslatedInReader = translated,
                        showColorizedInReader = colorized
                    )
                )
            },
            onTranslatedUpdated = { translationRefreshTick++ },
            onShareTranslatedChapter = {
                showTranslateSheet = false
                shareColorizedChapter(
                    forceExport = false,
                    modeOverride = if (useColorizedOverlay) {
                        com.margacis2.kotatsu.android.core.ai.ChapterExportMode.TRANSLATED_AND_COLORIZED
                    } else {
                        com.margacis2.kotatsu.android.core.ai.ChapterExportMode.TRANSLATED
                    }
                )
            },
            onOpenTranslationModels = onOpenTranslationModels,
            onShowTransientStatus = ::showTransientStatus,
            onDismiss = { showTranslateSheet = false }
        )
    }

    val activeExportProg = currentChapter?.chapterId?.let { exportProgressMap[it] }
    if (activeExportProg?.isRunning == true) {
        AlertDialog(
            onDismissRequest = {},
            title = { Text("Exporting Chapter CBZ") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(activeExportProg.stage, style = MaterialTheme.typography.bodySmall)
                    if (activeExportProg.total > 0) {
                        LinearProgressIndicator(
                            progress = { (activeExportProg.completed.toFloat() / activeExportProg.total.toFloat()).coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { colorManager.cancelChapterExport(activeExportProg.chapterId) }) {
                    Text("Cancel Export")
                }
            }
        )
    }

    pendingExportReadiness?.let { readiness ->
        val previewPages = readiness.missingPages.take(12).joinToString(", ") +
            if (readiness.missingPages.size > 12) " (+${readiness.missingPages.size - 12} more)" else ""
        val readyCountForMode = when (pendingExportMode) {
            com.margacis2.kotatsu.android.core.ai.ChapterExportMode.COLORIZED -> readiness.coloredOnlyCount
            com.margacis2.kotatsu.android.core.ai.ChapterExportMode.TRANSLATED -> readiness.translatedOnlyCount
            com.margacis2.kotatsu.android.core.ai.ChapterExportMode.TRANSLATED_AND_COLORIZED -> readiness.translatedAndColoredCount
        }
        AlertDialog(
            onDismissRequest = { pendingExportReadiness = null },
            title = { Text("Incomplete Chapter Processing (${pendingExportMode.label})") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        "$readyCountForMode/${readiness.totalPages} pages have completed ${pendingExportMode.label} output.",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    if (readiness.coloredOnlyCount > 0 || readiness.translatedOnlyCount > 0) {
                        Text(
                            "Color only: ${readiness.coloredOnlyCount} • Translated only: ${readiness.translatedOnlyCount}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Text(
                        "Missing / incomplete pages: $previewPages",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            },
            confirmButton = {
                Button(onClick = {
                    pendingExportReadiness = null
                    shareColorizedChapter(forceExport = true, modeOverride = pendingExportMode)
                }) { Text("Export Anyway") }
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    TextButton(onClick = {
                        pendingExportReadiness = null
                        val src = pageSource ?: return@TextButton
                        when (pendingExportMode) {
                            com.margacis2.kotatsu.android.core.ai.ChapterExportMode.TRANSLATED -> {
                                useTranslatedOverlay = true
                                resolvedTranslationManager.startBackgroundChapterTranslation(
                                    mangaId = mangaId,
                                    chapter = src.chapter,
                                    sourceLangHint = defaultLangHint,
                                    retryFailedOnly = false
                                )
                            }
                            com.margacis2.kotatsu.android.core.ai.ChapterExportMode.COLORIZED -> {
                                useColorizedOverlay = true
                                colorManager.startChapterColorization(
                                    chapterId = src.chapter.chapterId,
                                    totalPages = src.pageCount,
                                    pageKeyProvider = { idx -> src.pageStableKey(idx) },
                                    pageBytesLoader = { idx -> src.loadPageBytes(idx) },
                                    identityProvider = { idx, _ ->
                                        val h = src.getOrComputePageContentSha256(idx)
                                        colorManager.buildTaskIdentity(
                                            mangaId,
                                            src.chapter,
                                            idx,
                                            h,
                                            settings,
                                            sourceVariant = ColorizationTaskIdentity.SOURCE_ORIGINAL
                                        )
                                    },
                                    onPageCompleted = { _, _, _ -> colorRefreshTick++ }
                                )
                            }
                            com.margacis2.kotatsu.android.core.ai.ChapterExportMode.TRANSLATED_AND_COLORIZED -> {
                                useTranslatedOverlay = true
                                useColorizedOverlay = true
                                colorManager.startChapterTranslateAndColor(
                                    mangaId = mangaId,
                                    chapter = src.chapter,
                                    totalPages = src.pageCount,
                                    sourceLangHint = defaultLangHint,
                                    readingDirection = readingDir,
                                    translationManager = resolvedTranslationManager,
                                    pageKeyProvider = { idx -> src.pageStableKey(idx) },
                                    pageBytesAndHashLoader = { idx -> src.loadPageBytesWithHash(idx) },
                                    onPageCompleted = { _, _ ->
                                        colorRefreshTick++
                                        translationRefreshTick++
                                    }
                                )
                            }
                        }
                    }) { Text("Process Missing") }
                    TextButton(onClick = { pendingExportReadiness = null }) { Text("Cancel") }
                }
            }
        )
    }

    if (showPanelIntroDialog) {
        AlertDialog(
            onDismissRequest = { showPanelIntroDialog = false },
            title = { Text("AI Panel Reader") },
            text = {
                Text("AI Panel Reader is separate from AI Colorization. It isolates manga speech panels and steps through them in reading order.\n\nDownload a lightweight panel detector (~10 MB) in AI Studio -> Models.")
            },
            confirmButton = {
                Button(onClick = { showPanelIntroDialog = false }) { Text("Got It") }
            }
        )
    }
}

@Composable
private fun ZoomablePageContainer(
    baseZoom: Float = 1f,
    isZoomLocked: Boolean = false,
    focusedPanel: NormalizedPanelRect? = null,
    onZoomChanged: (Float) -> Unit = {},
    onLockedZoomAttempt: () -> Unit = {},
    onTapLeft: () -> Unit,
    onTapCenter: () -> Unit,
    onTapRight: () -> Unit,
    onViewportSized: (Int, Int) -> Unit = { _, _ -> },
    content: @Composable () -> Unit
) {
    var zoom by remember { mutableFloatStateOf(baseZoom) }
    var offsetX by remember { mutableFloatStateOf(0f) }
    var offsetY by remember { mutableFloatStateOf(0f) }
    var viewportSize by remember { mutableStateOf(IntSize.Zero) }
    val lockedNow by rememberUpdatedState(isZoomLocked)
    val onZoomChangedNow by rememberUpdatedState(onZoomChanged)
    val onLockedAttemptNow by rememberUpdatedState(onLockedZoomAttempt)
    val onTapLeftNow by rememberUpdatedState(onTapLeft)
    val onTapCenterNow by rememberUpdatedState(onTapCenter)
    val onTapRightNow by rememberUpdatedState(onTapRight)

    LaunchedEffect(baseZoom, isZoomLocked) {
        if (isZoomLocked || abs(zoom - baseZoom) > 0.01f) {
            zoom = baseZoom
            val (cx, cy) = AndroidReaderGeometry.clampPan(
                offsetX, offsetY, viewportSize.width.toFloat(), viewportSize.height.toFloat(), baseZoom
            )
            offsetX = cx; offsetY = cy
        }
    }

    val panelScale = remember(focusedPanel) {
        if (focusedPanel == null) 1f else (0.9f / maxOf(focusedPanel.width, focusedPanel.height)).coerceIn(1.2f, 3.2f)
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .clipToBounds()
            .onSizeChanged {
                viewportSize = it
                onViewportSized(it.width, it.height)
            }
            .pointerInput(Unit) {
                detectTapGestures(
                    onDoubleTap = {
                        if (lockedNow) {
                            onLockedAttemptNow()
                        } else {
                            val next = if (zoom > 1.15f) 1f else 2.25f
                            zoom = next
                            offsetX = 0f; offsetY = 0f
                            onZoomChangedNow(next)
                        }
                    },
                    onTap = { tapOffset ->
                        if (zoom > 1.15f && !lockedNow) {
                            onTapCenterNow()
                        } else {
                            val relX = tapOffset.x / size.width.toFloat().coerceAtLeast(1f)
                            when {
                                relX < 0.28f -> onTapLeftNow()
                                relX > 0.72f -> onTapRightNow()
                                else -> onTapCenterNow()
                            }
                        }
                    }
                )
            }
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    while (true) {
                        val evt = awaitPointerEvent()
                        val pressed = evt.changes.filter { it.pressed }
                        if (pressed.isEmpty()) break

                        if (pressed.size >= 2) {
                            val pan = evt.calculatePan()
                            val nextZoom = if (lockedNow) {
                                zoom
                            } else {
                                AndroidReaderGeometry.clampZoom(zoom * evt.calculateZoom(), 0.45f, 5.0f).also {
                                    zoom = it
                                    onZoomChangedNow(it)
                                }
                            }
                            val (cx, cy) = AndroidReaderGeometry.clampPan(
                                offsetX + pan.x,
                                offsetY + pan.y,
                                size.width.toFloat(),
                                size.height.toFloat(),
                                nextZoom
                            )
                            offsetX = cx; offsetY = cy
                            evt.changes.forEach { it.consume() }
                        } else if (zoom > 1.03f) {
                            val pan = evt.calculatePan()
                            val (maxX, maxY) = AndroidReaderGeometry.computePanBounds(
                                size.width.toFloat(), size.height.toFloat(), zoom
                            )
                            val candidateX = offsetX + pan.x
                            val candidateY = offsetY + pan.y
                            val clampedX = candidateX.coerceIn(-maxX, maxX)
                            val clampedY = candidateY.coerceIn(-maxY, maxY)

                            val hittingHBoundary = maxX <= 2f || (abs(candidateX) > maxX && abs(pan.x) > abs(pan.y))
                            val movedX = abs(clampedX - offsetX) > 0.4f
                            val movedY = abs(clampedY - offsetY) > 0.4f
                            if (movedX || movedY) {
                                offsetX = clampedX
                                offsetY = clampedY
                                if (!hittingHBoundary || movedY) {
                                    evt.changes.forEach { if (it.positionChanged()) it.consume() }
                                }
                            }
                        }
                        // When zoom <= 1.03f with 1 finger, never consume drags so HorizontalPager swipes seamlessly!
                    }
                }
            }
            .graphicsLayer {
                val effZoom = if (abs(zoom - 1f) > 0.02f) zoom else panelScale
                scaleX = effZoom
                scaleY = effZoom
                if (effZoom > 1.03f && focusedPanel == null) {
                    translationX = offsetX
                    translationY = offsetY
                } else if (focusedPanel != null) {
                    translationX = (0.5f - focusedPanel.centerX) * size.width * effZoom
                    translationY = (0.5f - focusedPanel.centerY) * size.height * effZoom
                }
            }
    ) {
        content()
    }
}

private class TaggedPageBitmap(val tag: String, val bitmap: ImageBitmap) {
    override fun equals(other: Any?): Boolean = other is TaggedPageBitmap && tag == other.tag
    override fun hashCode(): Int = tag.hashCode()
}

private fun pickNewerValidFile(a: java.io.File?, b: java.io.File?): java.io.File? = when {
    a != null && b != null -> if (b.lastModified() >= a.lastModified()) b else a
    else -> a ?: b
}

@Composable
private fun ReaderPageImageView(
    src: ReaderPageSource,
    pageIndex: Int,
    useColorized: Boolean,
    useTranslated: Boolean = false,
    pageScaleMode: AndroidPageScaleMode,
    colorManager: AndroidColorizationManager,
    translationManager: MangaTranslationManager? = null,
    settings: AndroidSettings,
    cropBorders: Boolean,
    colorRefreshTick: Int,
    translationRefreshTick: Int = 0,
    completionEpoch: Long,
    fillWidthWebtoon: Boolean,
    onRatioKnown: (Float) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val animMs = effectiveAnimDuration(settings, context, 160)
    val maxDim = if (pageScaleMode == AndroidPageScaleMode.ORIGINAL) 3200 else 2048
    val pageKey = remember(src.chapter.chapterId, pageIndex) { src.pageStableKey(pageIndex) }

    // Synchronously peek memory cache on initial composition so scrolling never flashes a spinner/blank frame
    val initialCachedPair = remember(
        pageKey,
        useColorized,
        useTranslated,
        cropBorders,
        maxDim,
        colorRefreshTick,
        translationRefreshTick,
        settings.activeColorModelId,
        settings.colorPresetName,
        settings.colorStyleName
    ) {
        val transFile = if (useTranslated) translationManager?.resolveBestTranslatedFile(pageKey) else null
        var candidate: TaggedPageBitmap? = null
        if (useTranslated && useColorized && translationManager != null) {
            val origSha = src.getCachedPageContentSha256(pageIndex)
            val origComp = if (!origSha.isNullOrBlank()) {
                val origColorId = colorManager.buildTaskIdentity(
                    src.chapter.mangaId, src.chapter, pageIndex, origSha, settings,
                    sourceVariant = ColorizationTaskIdentity.SOURCE_ORIGINAL
                )
                translationManager.resolveCachedTranslatedColorizedFile(pageKey, origColorId.configDirKey())
            } else null
            val trSrc = translationManager.resolveTranslatedColorizeSource(pageKey)
            val trComp = if (trSrc != null) {
                val baseSha = translationManager.cachedFileSha256Hex(trSrc.first)
                val trColorId = colorManager.buildTaskIdentity(
                    src.chapter.mangaId, src.chapter, pageIndex, baseSha, settings,
                    sourceVariant = ColorizationTaskIdentity.SOURCE_TRANSLATED
                )
                translationManager.resolveCachedTranslatedColorizedFile(pageKey, trColorId.configDirKey())
                    ?: colorManager.resolveBestColorizedFile(src.chapter, pageIndex, pageKey, identity = trColorId)
            } else null
            val chosen = pickNewerValidFile(origComp, trComp)
            if (chosen != null) {
                src.peekCachedBitmap(pageIndex, chosen, cropBorders, maxDim)?.let { bmp ->
                    candidate = TaggedPageBitmap("trcol_${chosen.lastModified()}_${chosen.length()}", bmp.asImageBitmap())
                }
            }
            if (candidate == null && transFile != null) {
                src.peekCachedBitmap(pageIndex, transFile, cropBorders, maxDim)?.let { bmp ->
                    candidate = TaggedPageBitmap("tr_${transFile.lastModified()}_${transFile.length()}", bmp.asImageBitmap())
                }
            }
        } else if (useTranslated && !useColorized && transFile != null) {
            src.peekCachedBitmap(pageIndex, transFile, cropBorders, maxDim)?.let { bmp ->
                candidate = TaggedPageBitmap("tr_${transFile.lastModified()}_${transFile.length()}", bmp.asImageBitmap())
            }
        } else if (useColorized) {
            val cachedSha = src.getCachedPageContentSha256(pageIndex)
            if (!cachedSha.isNullOrBlank()) {
                val id = colorManager.buildTaskIdentity(
                    src.chapter.mangaId, src.chapter, pageIndex, cachedSha, settings,
                    sourceVariant = ColorizationTaskIdentity.SOURCE_ORIGINAL
                )
                val cf = colorManager.resolveBestColorizedFile(src.chapter, pageIndex, pageKey, identity = id)
                if (cf != null) {
                    src.peekCachedBitmap(pageIndex, cf, cropBorders, maxDim)?.let { bmp ->
                        candidate = TaggedPageBitmap("col_${cf.lastModified()}_${cf.length()}", bmp.asImageBitmap())
                    }
                }
            }
        }
        candidate ?: src.peekCachedBitmap(pageIndex, null, cropBorders, maxDim)?.let { bmp ->
            TaggedPageBitmap("orig", bmp.asImageBitmap())
        }
    }

    var renderedPair by remember(src.chapter.chapterId, pageIndex) {
        mutableStateOf(initialCachedPair)
    }
    var ratio by remember(pageKey) {
        mutableStateOf(AndroidReaderGeometry.getCachedAspectRatio(pageKey) ?: 0.7f)
    }

    LaunchedEffect(
        pageKey,
        useColorized,
        useTranslated,
        cropBorders,
        maxDim,
        colorRefreshTick,
        translationRefreshTick,
        completionEpoch,
        settings.activeColorModelId,
        settings.colorPresetName,
        settings.colorStyleName,
        settings.aiPerformanceProfileName
    ) {
        val transFile = if (useTranslated) translationManager?.resolveBestTranslatedFile(pageKey) else null

        // Mode 4: Translated + Colorized (picks freshest valid composite across SOURCE_TRANSLATED / SOURCE_ORIGINAL)
        if (useTranslated && useColorized && translationManager != null) {
            val trSrc = translationManager.resolveTranslatedColorizeSource(pageKey)
            val trColorId = trSrc?.let { (baseFile, _) ->
                val baseSha = translationManager.cachedFileSha256Hex(baseFile)
                colorManager.buildTaskIdentity(
                    src.chapter.mangaId, src.chapter, pageIndex, baseSha, settings,
                    sourceVariant = ColorizationTaskIdentity.SOURCE_TRANSLATED
                )
            }
            val cachedTrComp = trColorId?.let { translationManager.resolveCachedTranslatedColorizedFile(pageKey, it.configDirKey()) }
            val trColorBase = trColorId?.let { colorManager.resolveBestColorizedFile(src.chapter, pageIndex, pageKey, identity = it) }

            val origSha = src.getCachedPageContentSha256(pageIndex) ?: src.getOrComputePageContentSha256(pageIndex)
            val origColorId = colorManager.buildTaskIdentity(
                src.chapter.mangaId, src.chapter, pageIndex, origSha, settings,
                sourceVariant = ColorizationTaskIdentity.SOURCE_ORIGINAL
            )
            val cachedOrigComp = translationManager.resolveCachedTranslatedColorizedFile(pageKey, origColorId.configDirKey())
            val origColorFile = colorManager.resolveBestColorizedFile(src.chapter, pageIndex, pageKey, identity = origColorId)

            val bestCachedComp = pickNewerValidFile(cachedOrigComp, cachedTrComp)
            val finalFile: java.io.File? = when {
                bestCachedComp != null -> bestCachedComp
                trColorBase != null && trColorId != null -> {
                    if (translationManager.getMetadataForPage(pageKey) != null) {
                        translationManager.compositeTranslatedTextOntoColorizedFile(
                            pageKey, trColorBase, trColorId.configDirKey(), settings
                        ).getOrNull() ?: trColorBase
                    } else trColorBase
                }
                origColorFile != null && translationManager.getMetadataForPage(pageKey) != null -> {
                    translationManager.compositeTranslatedTextOntoColorizedFile(
                        pageKey = pageKey,
                        colorizedBaseFile = origColorFile,
                        colorConfigKey = origColorId.configDirKey(),
                        settings = settings,
                        inpaintedArtworkFile = translationManager.resolveInpaintedArtworkFile(pageKey)
                    ).getOrNull() ?: origColorFile
                }
                else -> null
            }
            if (finalFile != null) {
                val tag = "trcol_${finalFile.lastModified()}_${finalFile.length()}"
                if (renderedPair?.tag == tag) return@LaunchedEffect
                val bmp = src.loadPageBitmap(pageIndex, colorizedOverrideFile = finalFile, cropBorders = cropBorders, maxDimension = maxDim)
                if (bmp != null) {
                    val r = bmp.width.toFloat() / bmp.height.toFloat().coerceAtLeast(1f)
                    ratio = r
                    onRatioKnown(r)
                    renderedPair = TaggedPageBitmap(tag, bmp.asImageBitmap())
                    return@LaunchedEffect
                }
            }
            if (transFile != null) {
                val tag = "tr_${transFile.lastModified()}_${transFile.length()}"
                if (renderedPair?.tag == tag) return@LaunchedEffect
                val transBmp = src.loadPageBitmap(pageIndex, colorizedOverrideFile = transFile, cropBorders = cropBorders, maxDimension = maxDim)
                if (transBmp != null) {
                    val r = transBmp.width.toFloat() / transBmp.height.toFloat().coerceAtLeast(1f)
                    ratio = r
                    onRatioKnown(r)
                    renderedPair = TaggedPageBitmap(tag, transBmp.asImageBitmap())
                    return@LaunchedEffect
                }
            }
        }

        // Mode 3: Translated only (never modified by colorization)
        if (useTranslated && !useColorized && transFile != null) {
            val tag = "tr_${transFile.lastModified()}_${transFile.length()}"
            if (renderedPair?.tag == tag) return@LaunchedEffect
            val transBmp = src.loadPageBitmap(pageIndex, colorizedOverrideFile = transFile, cropBorders = cropBorders, maxDimension = maxDim)
            if (transBmp != null) {
                val r = transBmp.width.toFloat() / transBmp.height.toFloat().coerceAtLeast(1f)
                ratio = r
                onRatioKnown(r)
                renderedPair = TaggedPageBitmap(tag, transBmp.asImageBitmap())
                return@LaunchedEffect
            }
        }

        // Mode 2: Original + Colorized (check cache BEFORE assigning orig to prevent double-flash!)
        if (useColorized && (!useTranslated || transFile == null)) {
            val pageSha = src.getOrComputePageContentSha256(pageIndex)
            val id = colorManager.buildTaskIdentity(
                src.chapter.mangaId, src.chapter, pageIndex, pageSha, settings,
                sourceVariant = ColorizationTaskIdentity.SOURCE_ORIGINAL
            )
            val overrideFile = colorManager.resolveBestColorizedFile(src.chapter, pageIndex, pageKey, identity = id)
            if (overrideFile != null) {
                val tag = "col_${overrideFile.lastModified()}_${overrideFile.length()}"
                if (renderedPair?.tag == tag) return@LaunchedEffect
                val colorBmp = src.loadPageBitmap(pageIndex, colorizedOverrideFile = overrideFile, cropBorders = cropBorders, maxDimension = maxDim)
                if (colorBmp != null) {
                    val r = colorBmp.width.toFloat() / colorBmp.height.toFloat().coerceAtLeast(1f)
                    ratio = r
                    onRatioKnown(r)
                    renderedPair = TaggedPageBitmap(tag, colorBmp.asImageBitmap())
                    return@LaunchedEffect
                }
            }
        }

        // Mode 1: Original baseline (only when target variant isn't active/available yet)
        if (renderedPair?.tag != "orig") {
            val origBmp = src.loadPageBitmap(pageIndex, colorizedOverrideFile = null, cropBorders = cropBorders, maxDimension = maxDim)
            if (origBmp != null) {
                val r = origBmp.width.toFloat() / origBmp.height.toFloat().coerceAtLeast(1f)
                ratio = r
                onRatioKnown(r)
                renderedPair = TaggedPageBitmap("orig", origBmp.asImageBitmap())
            }
        }
    }

    val boxMod = if (fillWidthWebtoon) {
        modifier.fillMaxWidth().aspectRatio(ratio.coerceIn(0.12f, 4f))
    } else {
        modifier.fillMaxSize()
    }

    val resolvedContentScale = when {
        fillWidthWebtoon -> ContentScale.FillWidth
        pageScaleMode == AndroidPageScaleMode.FIT_WIDTH -> ContentScale.FillWidth
        pageScaleMode == AndroidPageScaleMode.FIT_HEIGHT -> ContentScale.FillHeight
        else -> ContentScale.Fit
    }

    Box(boxMod, contentAlignment = Alignment.Center) {
        val current = renderedPair
        if (current != null) {
            if (fillWidthWebtoon || animMs <= 0) {
                Image(
                    bitmap = current.bitmap,
                    contentDescription = "Page ${pageIndex + 1}",
                    contentScale = resolvedContentScale,
                    modifier = Modifier.fillMaxSize()
                )
            } else {
                Crossfade(
                    targetState = current,
                    animationSpec = tween(durationMillis = animMs),
                    label = "ai_page_crossfade"
                ) { state ->
                    Image(
                        bitmap = state.bitmap,
                        contentDescription = "Page ${pageIndex + 1}",
                        contentScale = resolvedContentScale,
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }
        } else {
            CircularProgressIndicator(modifier = Modifier.size(28.dp))
        }
    }
}

@Composable
private fun CompactReaderTopAction(
    icon: ImageVector,
    label: String,
    tint: Color,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    Column(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(
            icon,
            contentDescription = label,
            tint = if (enabled) tint else tint.copy(alpha = 0.4f),
            modifier = Modifier.size(18.dp)
        )
        Text(
            text = label,
            color = if (enabled) tint.copy(alpha = 0.85f) else tint.copy(alpha = 0.35f),
            fontSize = 10.sp,
            maxLines = 1,
            softWrap = false
        )
    }
}

@Composable
private fun Modifier.detectBoundaryPullGesture(
    enabled: Boolean,
    isVertical: Boolean,
    isRtl: Boolean,
    canScrollForwardProvider: () -> Boolean,
    onPullForwardAtEnd: () -> Unit
): Modifier {
    val enabledNow by rememberUpdatedState(enabled)
    val canForwardNow by rememberUpdatedState(canScrollForwardProvider)
    val callbackNow by rememberUpdatedState(onPullForwardAtEnd)

    return this.pointerInput(isVertical, isRtl) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            val startedAtEnd = !canForwardNow()
            var totalDx = 0f
            var totalDy = 0f
            var lastPos = down.position
            var hadMultiTouch = false

            while (true) {
                val evt = awaitPointerEvent(pass = PointerEventPass.Initial)
                val pressed = evt.changes.filter { it.pressed }
                if (pressed.size >= 2) hadMultiTouch = true
                if (pressed.isEmpty()) break
                val track = pressed.firstOrNull { it.id == down.id } ?: pressed.first()
                if (track.id == down.id) {
                    val delta = track.position - lastPos
                    totalDx += delta.x
                    totalDy += delta.y
                    lastPos = track.position
                } else {
                    lastPos = track.position
                }
            }

            if (enabledNow && startedAtEnd && !hadMultiTouch && !canForwardNow()) {
                val triggered = if (isVertical) {
                    totalDy < -48f && abs(totalDy) > abs(totalDx) * 1.1f
                } else {
                    val forwardDx = if (isRtl) totalDx else -totalDx
                    forwardDx > 48f && abs(totalDx) > abs(totalDy) * 1.1f
                }
                if (triggered) {
                    callbackNow()
                }
            }
        }
    }
}
