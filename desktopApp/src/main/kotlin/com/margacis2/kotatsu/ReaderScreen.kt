package com.margacis2.kotatsu

import androidx.compose.ui.window.Tray
import androidx.compose.ui.graphics.asComposeImageBitmap
import org.koitharu.kotatsu.parsers.model.ContentRating
import coil3.disk.DiskCache
import coil3.memory.MemoryCache
import okio.Path.Companion.toOkioPath
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.ui.draw.clipToBounds
import com.margacis2.kotatsu.ai.colorization.ColorizationContentPreset
import androidx.compose.foundation.HorizontalScrollbar
import androidx.compose.foundation.Image
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.foundation.window.WindowDraggableArea
import androidx.compose.runtime.*
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.isBackPressed
import androidx.compose.ui.input.pointer.isForwardPressed
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material.icons.rounded.*
import androidx.compose.material.icons.automirrored.rounded.*
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import androidx.compose.material.icons.automirrored.rounded.ViewList
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.toPainter
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.compose.AsyncImage
import coil3.compose.LocalPlatformContext
import coil3.compose.setSingletonImageLoaderFactory
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.ImageRequest
import coil3.request.maxBitmapSize
import coil3.size.Size
import com.margacis2.kotatsu.ai.colorization.ColorizationService
import com.margacis2.kotatsu.ai.colorization.ColorizationSettings
import com.margacis2.kotatsu.ai.colorization.ColorizationStyle
import com.margacis2.kotatsu.ai.colorization.CustomPaletteConfig
import com.margacis2.kotatsu.ai.enhancement.EnhancementResult
import com.margacis2.kotatsu.ai.enhancement.EnhancementService
import com.margacis2.kotatsu.ai.translation.DesktopReadingDirection
import com.margacis2.kotatsu.ai.translation.DesktopTranslationMode
import com.margacis2.kotatsu.ai.translation.DesktopTranslationResult
import com.margacis2.kotatsu.ai.translation.DesktopTranslationService
import com.margacis2.kotatsu.ai.translation.DesktopTranslationSettings
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.koitharu.kotatsu.parsers.DirectParsersAccess
import org.koitharu.kotatsu.parsers.model.Manga
import org.koitharu.kotatsu.parsers.model.MangaChapter
import org.koitharu.kotatsu.parsers.model.MangaListFilterOptions
import org.koitharu.kotatsu.parsers.model.MangaPage
import org.koitharu.kotatsu.parsers.model.MangaParserSource
import org.koitharu.kotatsu.parsers.model.MangaTag
import org.koitharu.kotatsu.parsers.model.SortOrder
import java.awt.FileDialog
import java.awt.Frame
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.time.LocalDate
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.pow
import kotlin.time.Duration.Companion.milliseconds


@OptIn(ExperimentalComposeUiApi::class, DirectParsersAccess::class)
@Composable
fun MangaReaderScreen(
    manga: Manga,
    chapters: List<MangaChapter>,
    currentChapterIndex: Int,
    initialPageIndex: Int = 0,
    appSettings: AppSettings,
    isFullscreen: Boolean = false,
    onToggleFullscreen: () -> Unit = {},
    source: MangaParserSource,
    service: MangaService,
    downloadManager: ChapterDownloadManager,
    panelModelManager: PanelModelManager, // <-- ADD THIS LINE
    onProgressUpdated: (MangaChapter, Int) -> Unit,
    userStore: UserDataStore,
    onSelectChapterIndex: (Int) -> Unit,
    onBack: () -> Unit,
    onSettingsChanged: (AppSettings) -> Unit,
    onOpenSettings: () -> Unit,
    colorizationService: ColorizationService? = null,
    enhancementService: EnhancementService? = null,
    translationService: DesktopTranslationService? = null,
    backGuard: DesktopNavigationBackGuard = DesktopNavigationBackGuard()
)
 {
     val savedMangaReaderPrefs = remember(manga.id) { userStore.getPerMangaReaderSettings(manga.id) }
     val savedBranch = savedMangaReaderPrefs?.selectedBranch

     val effectiveChapters = remember(chapters, savedBranch) {
         if (savedBranch == null) {
             chapters
         } else {
             chapters.filter { it.branch?.trim() == savedBranch }.ifEmpty { chapters }
         }
     }

     val effectiveChapterIndex = remember(effectiveChapters, chapters, currentChapterIndex) {
         val targetId = chapters.getOrNull(currentChapterIndex)?.id
         effectiveChapters.indexOfFirst { it.id == targetId }.coerceAtLeast(0)
     }

     val currentChapter = effectiveChapters.getOrNull(effectiveChapterIndex) ?: return
    // Detect whether this source's chapter list is ordered newest-first (Ch 100 -> Ch 1) or oldest-first (Ch 1 -> Ch 100)
     val isNewestFirst = remember(effectiveChapters) {
         if (effectiveChapters.size < 2) false
         else {
             val firstNum = extractChapterNumber(effectiveChapters.first().number, effectiveChapters.first().title)
             val lastNum = extractChapterNumber(effectiveChapters.last().number, effectiveChapters.last().title)
             firstNum > lastNum
         }
     }
     val nextChapterIndex = if (isNewestFirst) effectiveChapterIndex - 1 else effectiveChapterIndex + 1
     val prevChapterIndex = if (isNewestFirst) effectiveChapterIndex + 1 else effectiveChapterIndex - 1
     fun selectEffectiveChapter(effIdx: Int) {
         val targetChapter = effectiveChapters.getOrNull(effIdx) ?: return
         val originalIdx = chapters.indexOfFirst { it.id == targetChapter.id }
         if (originalIdx >= 0) {
             onSelectChapterIndex(originalIdx)
         }
     }

     var pages by remember(currentChapter.id) { mutableStateOf<List<MangaPage>>(emptyList()) }
    var isLoading by remember(currentChapter.id) { mutableStateOf(true) }
    var errorMessage by remember(currentChapter.id) { mutableStateOf<String?>(null) }
    val detectedComicFormat = remember(manga.id, source.name) {
        ComicFormatDetector.detect(manga, source)
    }
    val hasExplicitMangaReaderMode = savedMangaReaderPrefs != null &&
        (savedMangaReaderPrefs.isReaderModeExplicitlySet || savedMangaReaderPrefs.selectedBranch == null)
    var readerMode by remember(manga.id) {
        val resolvedMode = when {
            hasExplicitMangaReaderMode -> runCatching {
                ReaderMode.valueOf(savedMangaReaderPrefs!!.readerModeName)
            }.getOrDefault(ReaderMode.SINGLE)
            appSettings.autoWebtoonForManhwaManhua && detectedComicFormat.isWebtoonDefault -> ReaderMode.WEBTOON
            else -> runCatching {
                ReaderMode.valueOf(appSettings.defaultReaderModeName)
            }.getOrDefault(ReaderMode.SINGLE)
        }
        mutableStateOf(resolvedMode)
    }
    var isAutoDetectedWebtoon by remember(manga.id) {
        mutableStateOf(
            !hasExplicitMangaReaderMode &&
                appSettings.autoWebtoonForManhwaManhua &&
                detectedComicFormat.isWebtoonDefault
        )
    }
    var userManuallyChangedModeInSession by remember(manga.id) { mutableStateOf(hasExplicitMangaReaderMode) }
    var isRightToLeft by remember(manga.id) {
        mutableStateOf(savedMangaReaderPrefs?.isRightToLeft ?: appSettings.defaultRtl)
    }

    var currentPageIndex by remember(currentChapter.id) { mutableStateOf(initialPageIndex) }
    val scope = rememberCoroutineScope()
    var showControls by remember { mutableStateOf(true) }
    var hudInteractionTick by remember { mutableStateOf(0) }
    var zoomScale by remember { mutableStateOf(1f) }
    var panOffset by remember { mutableStateOf(Offset.Zero) }
    var readerViewportSize by remember { mutableStateOf(androidx.compose.ui.unit.IntSize.Zero) }
    var lastWheelPageNavMs by remember { mutableStateOf(0L) }
    fun updateZoom(newScale: Float, anchor: Offset? = null) {
        val clamped = newScale.coerceIn(0.25f, 5f)
        if (clamped <= 1f) {
            zoomScale = clamped
            panOffset = Offset.Zero
            return
        }
        if (anchor != null && readerViewportSize.width > 0 && readerViewportSize.height > 0) {
            val center = Offset(readerViewportSize.width / 2f, readerViewportSize.height / 2f)
            val deltaFromCenter = anchor - center
            val ratio = clamped / zoomScale
            panOffset = (panOffset - deltaFromCenter) * ratio + deltaFromCenter
        }
        zoomScale = clamped
    }


    val bgOption = remember(appSettings.readerBackgroundName) {
        runCatching { ReaderBackgroundOption.valueOf(appSettings.readerBackgroundName) }
            .getOrDefault(ReaderBackgroundOption.DARK_GRAY)
    }
    var smartSampledBg by remember(bgOption) { mutableStateOf(bgOption.color) }
    val effectiveReaderBg by animateColorAsState(
        targetValue = if (bgOption == ReaderBackgroundOption.SMART) smartSampledBg else bgOption.color,
        animationSpec = tween(durationMillis = 280),
        label = "ReaderSmartBg"
    )
    val widePageIndices = remember(currentChapter.id) { mutableStateMapOf<Int, Boolean>() }
    var wideSplitSecondHalf by remember(currentChapter.id, currentPageIndex) { mutableStateOf(false) }
     var fitMode by remember(appSettings.readerFitModeName) {
         mutableStateOf(
             runCatching { ReaderFitMode.valueOf(appSettings.readerFitModeName) }
                 .getOrDefault(ReaderFitMode.FIT_SCREEN)
         )
     }
     var rotationDegrees by remember(appSettings.readerRotationDegrees) {
         mutableStateOf(appSettings.readerRotationDegrees)
     }
     var orientationMode by remember { mutableStateOf("AUTO") } // AUTO, PORTRAIT, LANDSCAPE
     var showOrientationMenu by remember { mutableStateOf(false) }
     var showPanelOnboardingDialog by remember { mutableStateOf(false) }
     var showBoundaryOverlay by remember { mutableStateOf(false) }
     var isEditingPanels by remember { mutableStateOf(false) }
     var showColorizationDialog by remember { mutableStateOf(false) }
     var showTranslationDialog by remember { mutableStateOf(false) }
     var showEnhancementDialog by remember { mutableStateOf(false) }
     var translatedDisplayEnabled by remember { mutableStateOf(true) }
     var isTranslatingPage by remember { mutableStateOf(false) }
     var translateStatusMsg by remember { mutableStateOf<String?>(null) }
     var translateErrorMsg by remember { mutableStateOf<String?>(null) }
     var activeChapterTranslateJob by remember { mutableStateOf<Job?>(null) }
     val translatedResults = remember(currentChapter.id) { mutableStateMapOf<Long, DesktopTranslationResult>() }
     val translatedColorizedFiles = remember(
         currentChapter.id,
         appSettings.colorizationModelId,
         appSettings.colorizationContentPreset,
         appSettings.colorizationStyle
     ) { mutableStateMapOf<Long, File>() }
     var displayMode by remember(currentChapter.id) { mutableStateOf("ORIGINAL") }
     val chapterTranslateProgress by (translationService?.chapterProgress?.collectAsState() ?: remember { mutableStateOf(null) })
     var enhancedDisplayEnabled by remember { mutableStateOf(true) }
     var isEnhancingPage by remember { mutableStateOf(false) }
     var enhanceStatusMsg by remember { mutableStateOf<String?>(null) }
     var lastEnhancementResult by remember { mutableStateOf<EnhancementResult?>(null) }
     val resolvedOriginalImageByPage = remember(currentChapter.id) {
         mutableStateMapOf<Long, Any>()
     }
     val resolvedPageUrls = remember(currentChapter.id) {
         mutableStateMapOf<Long, String>()
     }
     var lastHudMoveTickMs by remember { mutableStateOf(0L) }
     var deferredModeScopePrompt by remember { mutableStateOf<PerMangaReaderSettings?>(null) }
     val colorizedFiles = remember(
         currentChapter.id,
         appSettings.colorizationModelId,
         appSettings.colorizationContentPreset,
         appSettings.colorizationStyle,
         appSettings.colorizationReferencePath,
         appSettings.enhancementDescreenEnabled
     ) {
         mutableStateMapOf<Long, File>()
     }
     val enhancedFiles = remember(
         currentChapter.id,
         appSettings.enhancementModelId,
         appSettings.enhancementDescreenEnabled
     ) {
         mutableStateMapOf<Long, File>()
     }
     var colorizedDisplayEnabled by remember { mutableStateOf(true) }
     fun effectiveOverrideForPage(page: MangaPage): File? = when (displayMode) {
         "ORIGINAL" -> if (enhancedDisplayEnabled) enhancedFiles[page.id] else null
         "ORIGINAL_COLOR" -> colorizedFiles[page.id] ?: if (enhancedDisplayEnabled) enhancedFiles[page.id] else null
         "TRANSLATED" -> translatedResults[page.id]?.translatedFile
         "TRANSLATED_COLOR" -> translatedColorizedFiles[page.id] ?: translatedResults[page.id]?.translatedFile
         else -> when {
             translatedDisplayEnabled && translatedResults[page.id] != null -> translatedResults[page.id]?.translatedFile
             colorizedDisplayEnabled && colorizedFiles[page.id] != null -> colorizedFiles[page.id]
             enhancedDisplayEnabled && enhancedFiles[page.id] != null -> enhancedFiles[page.id]
             else -> null
         }
     }
     var isColorizingPage by remember { mutableStateOf(false) }
     var colorizeStatusMsg by remember { mutableStateOf<String?>(null) }
     var cachedVariantsTick by remember { mutableStateOf(0) }
     val chapterColorProgressMap by (colorizationService?.chapterProgress?.collectAsState() ?: remember { mutableStateOf(emptyMap()) })
     val activeChapterColorProgress = chapterColorProgressMap[currentChapter.id]
     val chapterCbzProgressMap by (colorizationService?.cbzExportProgress?.collectAsState() ?: remember { mutableStateOf(emptyMap()) })
     val activeCbzExportProgress = chapterCbzProgressMap[currentChapter.id]

     val detectedContentPreset = detectedComicFormat.contentPreset

     val colorizationSettings = remember(
         appSettings.colorizationModelId,
         appSettings.colorizationStyle,
         appSettings.colorizationContentPreset,
         detectedContentPreset,
         appSettings.colorizationLongSide,
         appSettings.colorizationReferencePath,
         appSettings.colorizationCustomSaturation,
         appSettings.colorizationCustomContrast,
         appSettings.colorizationCustomBrightness,
         appSettings.colorizationCustomTemperature,
         appSettings.colorizationSkinColorHex,
         appSettings.colorizationHairColorHex,
         appSettings.colorizationBgColorHex,
         appSettings.colorizationCpuThreads,
         appSettings.colorizationPreferGpu,
         appSettings.colorizationPreserveLineArt,
         appSettings.enhancementDescreenEnabled,
         appSettings.colorizationAutoDownloaded
     ) {
         ColorizationSettings(
             activeModelId = appSettings.colorizationModelId,
             style = runCatching { ColorizationStyle.valueOf(appSettings.colorizationStyle) }.getOrDefault(ColorizationStyle.NATURAL_ANIME),
             contentPreset = runCatching { ColorizationContentPreset.valueOf(appSettings.colorizationContentPreset) }.getOrDefault(ColorizationContentPreset.AUTO),
             detectedPreset = detectedContentPreset,
             customPalette = CustomPaletteConfig(
                 skinColorHex = appSettings.colorizationSkinColorHex,
                 hairColorHex = appSettings.colorizationHairColorHex,
                 backgroundColorHex = appSettings.colorizationBgColorHex,
                 saturation = appSettings.colorizationCustomSaturation,
                 contrast = appSettings.colorizationCustomContrast,
                 brightness = appSettings.colorizationCustomBrightness,
                 temperature = appSettings.colorizationCustomTemperature
             ),
             referenceImagePath = appSettings.colorizationReferencePath,
             longSideResolution = appSettings.colorizationLongSide,
             cpuThreads = appSettings.colorizationCpuThreads,
             preferGpuDirectMl = appSettings.colorizationPreferGpu,
             preserveLineArt = appSettings.colorizationPreserveLineArt,
             descreenBeforeColorize = appSettings.enhancementDescreenEnabled,
             autoColorizeDownloaded = appSettings.colorizationAutoDownloaded
         )
     }

     fun pageCacheKey(page: MangaPage): String = "${source.name}:${currentChapter.id}:${page.id}:${page.url}"

     suspend fun loadPageBytesForColorization(page: MangaPage): ByteArray = withContext(Dispatchers.IO) {
         val resolved = if (page.url.startsWith("file:", ignoreCase = true)) page.url
         else service.resolvePageImageUrl(source, page)
         if (resolved.startsWith("file:", ignoreCase = true)) {
             File(java.net.URI(resolved)).readBytes()
         } else {
             val req = okhttp3.Request.Builder()
                 .url(resolved)
                 .header("Referer", runCatching { service.getSourceBaseUrl(source) }.getOrDefault(manga.publicUrl))
                 .build()
             service.httpClient.newCall(req).execute().use { resp ->
                 if (!resp.isSuccessful) error("HTTP ${resp.code}")
                 resp.body.bytes()
             }
         }
     }

     fun transColorCacheFile(ts: com.margacis2.kotatsu.ai.translation.DesktopTranslationService, pageKey: String): File {
         val refHash = colorizationSettings.referenceImagePath.takeIf { it.isNotBlank() }?.hashCode() ?: 0
         val preset = colorizationSettings.resolvedPreset().name
         val targetLang = appSettings.translationTargetLanguage.trim().lowercase().ifBlank { "en" }
         val tag = "${colorizationSettings.activeModelId}_${preset}_${colorizationSettings.style.name}_${refHash}_${colorizationSettings.descreenBeforeColorize}_$targetLang"
         return File(ts.pageDir(pageKey), "trans_color_$tag.png")
     }

     LaunchedEffect(pages, currentChapter.id, translationService, colorizationSettings, appSettings.translationTargetLanguage) {
         val ts = translationService ?: return@LaunchedEffect
         val targetLang = appSettings.translationTargetLanguage.trim().lowercase().ifBlank { "en" }
         withContext(Dispatchers.IO) {
             translatedResults.clear()
             translatedColorizedFiles.clear()
             for (p in pages) {
                 val key = "${manga.id}_${currentChapter.id}_${p.id}"
                 ts.getCachedResult(key, targetLang)?.let { res ->
                     translatedResults[p.id] = res
                     val compFile = transColorCacheFile(ts, key)
                     if (compFile.exists() && compFile.length() > 128L) {
                         translatedColorizedFiles[p.id] = compFile
                     }
                 }
             }
         }
     }

     suspend fun ensureTranslatedColorizedForPage(p: MangaPage, force: Boolean): Result<File> {
         val cs = colorizationService ?: return Result.failure(IllegalStateException("Colorization service unavailable"))
         val ts = translationService ?: return Result.failure(IllegalStateException("Translation service unavailable"))
         val tr = translatedResults[p.id] ?: return Result.failure(IllegalStateException("Page is not translated yet"))
         val targetLang = appSettings.translationTargetLanguage.trim().lowercase().ifBlank { "en" }
         val key = "${manga.id}_${currentChapter.id}_${p.id}"
         val compOut = transColorCacheFile(ts, key)
         if (!force && compOut.exists() && compOut.length() > 128L) {
             return Result.success(compOut)
         }
         // Order A: Original -> Colorize -> Translate (reuse existing SOURCE_ORIGINAL colorization without re-colorizing)
         val existingOrigColor = if (!force) {
             colorizedFiles[p.id]?.takeIf { it.exists() }
                 ?: cs.getCachedColorizedFile(key, colorizationSettings, ColorizationService.SOURCE_ORIGINAL)
                 ?: cs.listCachedVariantsForPage(key).firstOrNull { !it.file.name.contains("srcTRANSLATED") && it.file.exists() }?.file
         } else null
         if (existingOrigColor != null) {
             return runCatching {
                 if (tr.meta.regions.isNotEmpty()) {
                     ts.compositeTextOntoColorized(
                         pageKey = key,
                         colorizedArtworkFile = existingOrigColor,
                         targetFile = compOut,
                         isFromOriginalColorized = true,
                         expectedTargetLanguage = targetLang
                     ).getOrThrow()
                 } else {
                     existingOrigColor
                 }
             }
         }
         // Order B: Original -> Translate -> Colorize (colorize text-free inpainted or original artwork, then typeset)
         val baseBytes = withContext(Dispatchers.IO) {
             val inp = tr.inpaintedFile?.takeIf { it.exists() }
             if (inp != null) inp.readBytes() else loadPageBytesForColorization(p)
         }
         val fromOriginalWithoutInpaint = tr.inpaintedFile?.exists() != true
         return runCatching {
             val colored = cs.colorizePage(
                 pageKey = pageCacheKey(p),
                 imageBytes = baseBytes,
                 settings = colorizationSettings,
                 forceReprocess = force,
                 chapterId = currentChapter.id,
                 pageIndex = pages.indexOfFirst { it.id == p.id },
                 sourceVariant = ColorizationService.SOURCE_TRANSLATED
             ).getOrThrow()
             if (tr.meta.regions.isNotEmpty()) {
                 ts.compositeTextOntoColorized(
                     pageKey = key,
                     colorizedArtworkFile = colored.outputFile,
                     targetFile = compOut,
                     isFromOriginalColorized = fromOriginalWithoutInpaint,
                     expectedTargetLanguage = targetLang
                 ).getOrThrow()
             } else {
                 colored.outputFile
             }
         }
     }

     fun applyDesktopDisplayMode(mode: String, targetPage: MangaPage?) {
         displayMode = mode
         when (mode) {
             "ORIGINAL" -> {
                 colorizedDisplayEnabled = false
                 translatedDisplayEnabled = false
             }
             "ORIGINAL_COLOR" -> {
                 colorizedDisplayEnabled = true
                 translatedDisplayEnabled = false
             }
             "TRANSLATED" -> {
                 colorizedDisplayEnabled = false
                 translatedDisplayEnabled = true
                 if (targetPage != null && translatedResults[targetPage.id] == null) {
                     translateStatusMsg = "Page not translated yet — click Translate Page in AI Translate."
                 }
             }
             "TRANSLATED_COLOR" -> {
                 colorizedDisplayEnabled = true
                 translatedDisplayEnabled = true
                 val tr = targetPage?.let { translatedResults[it.id] }
                 if (targetPage != null && tr == null) {
                     translateStatusMsg = "Translate this page first to use Translated + Color."
                     colorizeStatusMsg = "Translate this page first in AI Translate to use Translated + Color."
                 } else if (targetPage != null && translatedColorizedFiles[targetPage.id] == null && colorizationService != null && translationService != null && !isColorizingPage) {
                     scope.launch {
                         isColorizingPage = true
                         colorizeStatusMsg = "Colorizing translated page..."
                         translateStatusMsg = "Colorizing translated page..."
                         ensureTranslatedColorizedForPage(targetPage, force = false)
                             .onSuccess { finalFile ->
                                 translatedColorizedFiles[targetPage.id] = finalFile
                                 cachedVariantsTick++
                                 colorizeStatusMsg = "Translated + Color ready."
                                 translateStatusMsg = "Translated + Color ready."
                             }.onFailure { err ->
                                 val m = "Translated + Color failed: ${err.message ?: "error"}"
                                 colorizeStatusMsg = m
                                 translateErrorMsg = m
                             }
                         isColorizingPage = false
                     }
                 }
             }
         }
     }

     LaunchedEffect(pages, currentChapter.id, colorizationSettings, appSettings.enhancementModelId, appSettings.enhancementDescreenEnabled) {
         val es = enhancementService
         if (es != null) {
             val modelId = appSettings.enhancementModelId.takeIf { es.modelManager.isModelReady(it) }
             pages.forEach { p ->
                 es.getCachedEnhancedFile(pageCacheKey(p), modelId, appSettings.enhancementDescreenEnabled)?.let { f ->
                     enhancedFiles[p.id] = f
                 }
             }
         }
         val cs = colorizationService ?: return@LaunchedEffect
         pages.forEach { p ->
             cs.getCachedColorizedFile(pageCacheKey(p), colorizationSettings)?.let { f ->
                 colorizedFiles[p.id] = f
             }
         }
         val isLocalChapter = downloadManager.isChapterDownloaded(manga.id, currentChapter.id)
         if (appSettings.colorizationAutoDownloaded && isLocalChapter && pages.isNotEmpty() &&
             cs.modelManager.isModelReady(appSettings.colorizationModelId)
         ) {
             cs.startChapterColorization(
                 chapterId = currentChapter.id,
                 pages = pages.map { p -> pageCacheKey(p) to suspend { loadPageBytesForColorization(p) } },
                 settings = colorizationSettings,
                 onPageReady = { key, file ->
                     pages.find { pageCacheKey(it) == key }?.let { colorizedFiles[it.id] = file }
                 }
             )
         }
     }
     val focusRequester = remember { FocusRequester() }
    val platformContext = LocalPlatformContext.current
    val webtoonScrollState = rememberLazyListState()
    val webtoonCurrentIndex by remember {
        derivedStateOf { webtoonScrollState.firstVisibleItemIndex }
    }
    val horizontalStripState = rememberLazyListState()
    val horizontalCurrentIndex by remember {
        derivedStateOf { horizontalStripState.firstVisibleItemIndex }
    }

    val modelStatuses by panelModelManager.statuses.collectAsState()
     val runtimeStatus by OnnxRuntimeLoader.runtimeStatus.collectAsState()
     var isPanelModeActive by remember { mutableStateOf(false) }
    var showPanelModelDownloadDialog by remember { mutableStateOf(false) }

     val panelCache = remember(currentChapter.id, appSettings.selectedPanelModel) {
         mutableStateMapOf<Int, Pair<Float, List<NormalizedPanelRect>>>()
     }
     var activePanelIndex by remember(currentChapter.id) { mutableStateOf(0) }

     val panelLoading = remember(currentChapter.id, appSettings.selectedPanelModel) { mutableStateMapOf<Int, Boolean>() }
     val panelFailed = remember(currentChapter.id, appSettings.selectedPanelModel) { mutableStateMapOf<Int, String>() }
     var panelRetryTick by remember { mutableStateOf(0) }
     val panelResultCache = remember {
         PanelResultCache(File(System.getProperty("user.home"), ".kotatsu-desktop.fork"))
     }



     fun goNextPage() {
         if (pages.isEmpty()) return

         // 1. Panel-by-Panel forward step (Single Page mode)
         if (isPanelModeActive && readerMode == ReaderMode.SINGLE) {
             val currentPanels = panelCache[currentPageIndex]?.second.orEmpty()
             if (activePanelIndex < currentPanels.lastIndex) {
                 activePanelIndex++
                 return
             }
             // Reached the final panel on this page -> reset to first panel of next page
             activePanelIndex = 0
         }

         // 2. Standard page / chapter navigation
         if (readerMode == ReaderMode.HORIZONTAL_STRIP) {
             if (horizontalCurrentIndex < pages.lastIndex) {
                 scope.launch { horizontalStripState.animateScrollToItem(horizontalCurrentIndex + 1) }
             } else if (nextChapterIndex in effectiveChapters.indices) {
                 selectEffectiveChapter(nextChapterIndex)
             }
             return
         }

         if (readerMode == ReaderMode.SINGLE && !isPanelModeActive && appSettings.splitWidePages && widePageIndices[currentPageIndex] == true) {
             if (!wideSplitSecondHalf) {
                 wideSplitSecondHalf = true
                 return
             }
         }

         if (readerMode == ReaderMode.DOUBLE) {
             val next = ReaderGeometry.nextDoublePageIndex(
                 currentPageIndex = currentPageIndex,
                 totalPages = pages.size,
                 widePageIndices = widePageIndices.filterValues { it }.keys,
                 shiftCoverOffset = appSettings.spreadStandaloneCover
             )
             if (next != null) {
                 currentPageIndex = next
             } else if (nextChapterIndex in effectiveChapters.indices) {
                 selectEffectiveChapter(nextChapterIndex)
             }
             return
         }

         val next = currentPageIndex + 1
         if (next <= pages.lastIndex) {
             currentPageIndex = next
         } else if (nextChapterIndex in effectiveChapters.indices) {
             selectEffectiveChapter(nextChapterIndex)
         }
     }

     fun goPrevPage() {
         if (pages.isEmpty()) return

         // 1. Panel-by-Panel backward step (Single Page mode)
         if (isPanelModeActive && readerMode == ReaderMode.SINGLE) {
             if (activePanelIndex > 0) {
                 activePanelIndex--
                 return
             }
             // At panel 0 -> jump to the last panel of the previous page (if cached)
             val prevPageIdx = currentPageIndex - 1
             if (prevPageIdx >= 0) {
                 val prevPanels = panelCache[prevPageIdx]?.second.orEmpty()
                 activePanelIndex = if (prevPanels.isNotEmpty()) prevPanels.lastIndex else 0
                 currentPageIndex = prevPageIdx
                 return
             }
         }

         // 2. Standard page / chapter navigation
         if (readerMode == ReaderMode.HORIZONTAL_STRIP) {
             if (horizontalCurrentIndex > 0) {
                 scope.launch { horizontalStripState.animateScrollToItem(horizontalCurrentIndex - 1) }
             } else if (prevChapterIndex in effectiveChapters.indices) {
                 selectEffectiveChapter(prevChapterIndex)
             }
             return
         }

         if (readerMode == ReaderMode.SINGLE && !isPanelModeActive && appSettings.splitWidePages) {
             if (wideSplitSecondHalf) {
                 wideSplitSecondHalf = false
                 return
             }
             val prevPageIdx = currentPageIndex - 1
             if (prevPageIdx >= 0) {
                 currentPageIndex = prevPageIdx
                 if (widePageIndices[prevPageIdx] == true) {
                     wideSplitSecondHalf = true
                 }
                 return
             }
         }

         if (readerMode == ReaderMode.DOUBLE) {
             val prev = ReaderGeometry.prevDoublePageIndex(
                 currentPageIndex = currentPageIndex,
                 totalPages = pages.size,
                 widePageIndices = widePageIndices.filterValues { it }.keys,
                 shiftCoverOffset = appSettings.spreadStandaloneCover
             )
             if (prev != null) {
                 currentPageIndex = prev
             } else if (currentPageIndex > 0) {
                 currentPageIndex = 0
             } else if (prevChapterIndex in effectiveChapters.indices) {
                 selectEffectiveChapter(prevChapterIndex)
             }
             return
         }

         val prev = currentPageIndex - 1
         if (prev >= 0) {
             currentPageIndex = prev
         } else if (prevChapterIndex in effectiveChapters.indices) {
             selectEffectiveChapter(prevChapterIndex)
         }
     }


     val activeAnchorIndex = when (readerMode) {
        ReaderMode.WEBTOON -> webtoonCurrentIndex
        ReaderMode.HORIZONTAL_STRIP -> horizontalCurrentIndex
        else -> currentPageIndex
    }

    var showChapterDetailsDialog by remember { mutableStateOf(false) }
     var showChapterListDialog by remember { mutableStateOf(false) }
     var showReaderOptionsSheet by remember { mutableStateOf(false) }
    var showColorCorrectionDialog by remember { mutableStateOf(false) }
    var autoScrollEnabled by remember { mutableStateOf(false) }
    var autoPlayPaused by remember { mutableStateOf(false) }
    var autoScrollSpeed by remember(appSettings.readerAutoScrollSpeed) {
        mutableStateOf(appSettings.readerAutoScrollSpeed.coerceIn(1.0f, 14.0f))
    }
    var autoSwipeIntervalSec by remember(appSettings.readerAutoSwipeIntervalSec) {
        mutableStateOf(appSettings.readerAutoSwipeIntervalSec.coerceIn(2.0f, 30.0f))
    }
    var autoBoundaryDelaySec by remember(appSettings.readerAutoBoundaryDelaySec) {
        mutableStateOf(appSettings.readerAutoBoundaryDelaySec.coerceIn(1.0f, 10.0f))
    }

    var webtoonWidthPercent by remember(manga.id) {
        mutableStateOf((savedMangaReaderPrefs?.webtoonWidthPercent ?: appSettings.webtoonWidthPercent).coerceIn(0.20f, 1.0f))
    }
    var pendingReaderScopePrompt by remember { mutableStateOf<PerMangaReaderSettings?>(null) }

    val activeColorFilter = remember(
        appSettings.readerInvertColors,
        appSettings.readerGrayscale,
        appSettings.readerBrightness,
        appSettings.readerContrast,
        appSettings.readerBlueFilter
    ) {
        buildReaderColorFilter(
            invert = appSettings.readerInvertColors,
            grayscale = appSettings.readerGrayscale,
            brightness = appSettings.readerBrightness,
            contrast = appSettings.readerContrast,
            blueFilter = appSettings.readerBlueFilter
        )
    }
    // Pause reader automation when window loses focus; optionally resume on refocus
    val windowInfo = androidx.compose.ui.platform.LocalWindowInfo.current
    LaunchedEffect(windowInfo.isWindowFocused) {
        if (!windowInfo.isWindowFocused && autoScrollEnabled) {
            autoPlayPaused = true
        } else if (windowInfo.isWindowFocused && autoScrollEnabled && autoPlayPaused && appSettings.readerAutoResumeOnFocus) {
            autoPlayPaused = false
        }
    }

    // Coalesced local reading activity session tracker (single session row per chapter open, pauses when unfocused)
    val sessionStartedMs = remember(manga.id, currentChapter.id) { System.currentTimeMillis() }
    val sessionDayKey = remember(manga.id, currentChapter.id) {
        com.margacis2.kotatsu.companion.core.ReadingStatsCalculator.toDayKey(LocalDate.now())
    }
    val sessionId = remember(manga.id, currentChapter.id) { "${manga.id}_${currentChapter.id}_$sessionStartedMs" }
    val seenPagesInSession = remember(manga.id, currentChapter.id) { mutableSetOf<Int>() }
    var activeReadingDurationMs by remember(manga.id, currentChapter.id) { mutableStateOf(0L) }
    var chapterMarkedComplete by remember(manga.id, currentChapter.id) { mutableStateOf(false) }

    fun flushReadingSession(force: Boolean = false) {
        if (!appSettings.trackReadingActivity || appSettings.incognitoMode) return
        if (seenPagesInSession.isEmpty() && activeReadingDurationMs < 5_000L && !force) return
        val atEnd = pages.isNotEmpty() && activeAnchorIndex >= pages.lastIndex
        if (atEnd) chapterMarkedComplete = true
        val isLastMangaChapter = nextChapterIndex !in effectiveChapters.indices
        val mangaDone = if (chapterMarkedComplete && isLastMangaChapter) 1 else 0
        userStore.recordReadingActivity(
            com.margacis2.kotatsu.companion.core.ReadingActivityRecord(
                sessionId = sessionId,
                mangaId = manga.id,
                mangaTitle = manga.title,
                dayKey = sessionDayKey,
                startedAtMs = sessionStartedMs,
                durationMs = activeReadingDurationMs,
                pagesRead = seenPagesInSession.size,
                chaptersCompleted = if (chapterMarkedComplete) 1 else 0,
                mangaCompleted = mangaDone
            )
        )
    }

    LaunchedEffect(activeAnchorIndex, pages.size) {
        if (pages.isNotEmpty() && activeAnchorIndex in pages.indices) {
            seenPagesInSession.add(activeAnchorIndex)
        }
    }

    LaunchedEffect(manga.id, currentChapter.id, windowInfo.isWindowFocused, isLoading) {
        var tickMs = 0L
        while (true) {
            delay(5_000L)
            if (!isLoading && windowInfo.isWindowFocused && pages.isNotEmpty()) {
                activeReadingDurationMs += 5_000L
                tickMs += 5_000L
                if (tickMs >= 25_000L) {
                    tickMs = 0L
                    flushReadingSession()
                }
            }
        }
    }

    DisposableEffect(manga.id, currentChapter.id) {
        onDispose { flushReadingSession(force = true) }
    }

    // Cross-mode Reader Automation (Auto-Scroll for Webtoon/Horizontal Strip, Auto-Swipe for Single/Double)
    LaunchedEffect(autoScrollEnabled, autoPlayPaused, readerMode, isRightToLeft, currentChapter.id, isLoading) {
        if (!autoScrollEnabled || autoPlayPaused || isLoading || pages.isEmpty()) return@LaunchedEffect
        val helper = com.margacis2.kotatsu.companion.core.ReaderAutomationHelper
        when (readerMode) {
            ReaderMode.WEBTOON -> {
                var lastFrameMs = androidx.compose.runtime.withFrameMillis { it }
                while (autoScrollEnabled && !autoPlayPaused && readerMode == ReaderMode.WEBTOON) {
                    val nowMs = androidx.compose.runtime.withFrameMillis { it }
                    val dt = (nowMs - lastFrameMs).coerceAtLeast(0L)
                    lastFrameMs = nowMs
                    if (webtoonScrollState.isScrollInProgress) {
                        delay(120L.milliseconds)
                        lastFrameMs = androidx.compose.runtime.withFrameMillis { it }
                        continue
                    }
                    if (webtoonScrollState.canScrollForward) {
                        val delta = helper.computeFrameScrollDeltaPx(dt, autoScrollSpeed)
                        if (delta > 0f) webtoonScrollState.scrollBy(delta)
                    } else {
                        when (helper.resolveEndOfChapter(false, appSettings.readerAutoNextChapter, nextChapterIndex in effectiveChapters.indices)) {
                            com.margacis2.kotatsu.companion.core.ReaderAutomationHelper.BoundaryOutcome.ADVANCE_NEXT_CHAPTER -> {
                                delay(helper.clampBoundaryDelayMillis(autoBoundaryDelaySec).milliseconds)
                                if (autoScrollEnabled && !autoPlayPaused) selectEffectiveChapter(nextChapterIndex)
                                break
                            }
                            else -> {
                                autoScrollEnabled = false
                                autoPlayPaused = false
                                break
                            }
                        }
                    }
                }
            }
            ReaderMode.HORIZONTAL_STRIP -> {
                var lastFrameMs = androidx.compose.runtime.withFrameMillis { it }
                while (autoScrollEnabled && !autoPlayPaused && readerMode == ReaderMode.HORIZONTAL_STRIP) {
                    val nowMs = androidx.compose.runtime.withFrameMillis { it }
                    val dt = (nowMs - lastFrameMs).coerceAtLeast(0L)
                    lastFrameMs = nowMs
                    if (horizontalStripState.isScrollInProgress) {
                        delay(120L.milliseconds)
                        lastFrameMs = androidx.compose.runtime.withFrameMillis { it }
                        continue
                    }
                    if (horizontalStripState.canScrollForward) {
                        val delta = helper.computeFrameScrollDeltaPx(dt, autoScrollSpeed)
                        if (delta > 0f) horizontalStripState.scrollBy(delta)
                    } else {
                        when (helper.resolveEndOfChapter(false, appSettings.readerAutoNextChapter, nextChapterIndex in effectiveChapters.indices)) {
                            com.margacis2.kotatsu.companion.core.ReaderAutomationHelper.BoundaryOutcome.ADVANCE_NEXT_CHAPTER -> {
                                delay(helper.clampBoundaryDelayMillis(autoBoundaryDelaySec).milliseconds)
                                if (autoScrollEnabled && !autoPlayPaused) selectEffectiveChapter(nextChapterIndex)
                                break
                            }
                            else -> {
                                autoScrollEnabled = false
                                autoPlayPaused = false
                                break
                            }
                        }
                    }
                }
            }
            ReaderMode.SINGLE, ReaderMode.DOUBLE -> {
                while (autoScrollEnabled && !autoPlayPaused && (readerMode == ReaderMode.SINGLE || readerMode == ReaderMode.DOUBLE)) {
                    delay(helper.clampIntervalMillis(autoSwipeIntervalSec).milliseconds)
                    if (!autoScrollEnabled || autoPlayPaused) break
                    val canAdvanceInside = currentPageIndex < pages.lastIndex
                    when (helper.resolveEndOfChapter(canAdvanceInside, appSettings.readerAutoNextChapter, nextChapterIndex in effectiveChapters.indices)) {
                        com.margacis2.kotatsu.companion.core.ReaderAutomationHelper.BoundaryOutcome.CONTINUE_SAME_CHAPTER -> {
                            goNextPage()
                        }
                        com.margacis2.kotatsu.companion.core.ReaderAutomationHelper.BoundaryOutcome.ADVANCE_NEXT_CHAPTER -> {
                            delay(helper.clampBoundaryDelayMillis(autoBoundaryDelaySec).milliseconds)
                            if (autoScrollEnabled && !autoPlayPaused) selectEffectiveChapter(nextChapterIndex)
                            break
                        }
                        com.margacis2.kotatsu.companion.core.ReaderAutomationHelper.BoundaryOutcome.STOP_AT_END -> {
                            autoScrollEnabled = false
                            autoPlayPaused = false
                            break
                        }
                    }
                }
            }
        }
    }



     LaunchedEffect(
         showControls,
         hudInteractionTick,
         isLoading,
         appSettings.hudAutoHideMillis,
         showReaderOptionsSheet,
         showColorCorrectionDialog,
         showChapterDetailsDialog,
         showChapterListDialog
     ) {
         if (
             showControls &&
             !isLoading &&
             pages.isNotEmpty() &&
             appSettings.hudAutoHideMillis > 0L &&
             !showReaderOptionsSheet &&
             !showColorCorrectionDialog &&
             !showChapterDetailsDialog &&
             !showChapterListDialog
         ) {
             delay(appSettings.hudAutoHideMillis.milliseconds)
             showControls = false
         }
     }


    LaunchedEffect(currentChapter.id, readerMode) {
        if (
            !showColorizationDialog &&
            !showTranslationDialog &&
            !showEnhancementDialog &&
            !showChapterListDialog &&
            !showChapterDetailsDialog &&
            !showColorCorrectionDialog &&
            !showReaderOptionsSheet &&
            !showPanelOnboardingDialog &&
            !showPanelModelDownloadDialog &&
            pendingReaderScopePrompt == null
        ) {
            runCatching { focusRequester.requestFocus() }
        }
    }
    // Chapter-scoped parallel preloader: never cancels mid-download when flipping pages rapidly!
    // Chapter-scoped preloader: yields to active visible page first, then gently buffers ahead
    LaunchedEffect(
        pages,
        currentChapter.id,
        currentPageIndex,
        appSettings.preloadPagesCount,
        appSettings.dataSaverEnabled,
        appSettings.reduceOffscreenQuality,
        appSettings.trueColor32Bit
    ) {
        val preloadCount = when {
            appSettings.dataSaverEnabled -> appSettings.preloadPagesCount.coerceAtMost(2).coerceAtLeast(0)
            else -> appSettings.preloadPagesCount
        }
        if (pages.isEmpty() || preloadCount == 0) return@LaunchedEffect

        delay((if (appSettings.dataSaverEnabled) 1200L else 400L).milliseconds)

        val startIndex = (currentPageIndex + 1).coerceIn(0, pages.lastIndex)
        val endIndex = if (preloadCount < 0) {
            pages.lastIndex
        } else {
            (startIndex + preloadCount - 1).coerceAtMost(pages.lastIndex)
        }
        if (startIndex > endIndex) return@LaunchedEffect

        val imageLoader = SingletonImageLoader.get(platformContext)
        val baseReferer = runCatching { service.getSourceBaseUrl(source) }.getOrDefault(manga.publicUrl)
        val parserHeaders = runCatching { service.getParserRequestHeaders(source) }.getOrNull()
        val prefetchHdrBuilder = NetworkHeaders.Builder()
        var prefetchHasReferer = false
        if (parserHeaders != null) {
            for (i in 0 until parserHeaders.size) {
                val name = parserHeaders.name(i)
                if (name.equals("Referer", ignoreCase = true)) prefetchHasReferer = true
                prefetchHdrBuilder.set(name, parserHeaders.value(i))
            }
        }
        if (!prefetchHasReferer && baseReferer.startsWith("http", ignoreCase = true)) {
            prefetchHdrBuilder.set("Referer", baseReferer)
        }
        val prefetchHeaders = prefetchHdrBuilder.build()
        val offscreenSize = if (appSettings.dataSaverEnabled) {
            Size(1080, 1920)
        } else {
            Size.ORIGINAL
        }
        val semaphore = Semaphore(permits = if (appSettings.dataSaverEnabled) 1 else 2)

        coroutineScope {
            (startIndex..endIndex).map { idx ->
                async {
                    semaphore.withPermit {
                        val upcomingPage = pages[idx]
                        if (upcomingPage.url.startsWith("file:", ignoreCase = true)) return@withPermit
                        try {
                            val resolvedUrl = service.resolvePageImageUrl(source, upcomingPage)
                            val prefetchRequest = ImageRequest.Builder(platformContext)
                                .data(resolvedUrl)
                                .size(offscreenSize)
                                .httpHeaders(prefetchHeaders)
                                .build()
                            imageLoader.execute(prefetchRequest)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                        }
                    }
                }
            }.awaitAll()
        }
    }

    LaunchedEffect(currentPageIndex, currentChapter.id) {
        zoomScale = 1f
        panOffset = Offset.Zero
    }
    LaunchedEffect(activeAnchorIndex, currentChapter.id) {
        onProgressUpdated(currentChapter, activeAnchorIndex)
    }
    val latestChapterForSave by rememberUpdatedState(currentChapter)
    val latestPageForSave by rememberUpdatedState(activeAnchorIndex)
    val latestHasPagesForSave by rememberUpdatedState(pages.isNotEmpty())
    DisposableEffect(Unit) {
        onDispose {
            if (!appSettings.incognitoMode && latestHasPagesForSave) {
                onProgressUpdated(latestChapterForSave, latestPageForSave)
            }
        }
    }
    // Auto-sync chapter progress to AniList / MangaBaka on chapter completion
    LaunchedEffect(currentChapter.id, activeAnchorIndex, pages.size) {
        if (pages.isEmpty() || appSettings.incognitoMode) return@LaunchedEffect
        val isChapterCompleted = activeAnchorIndex >= (pages.lastIndex - 1).coerceAtLeast(0)
        if (!isChapterCompleted) return@LaunchedEffect

        val chapterNum = extractChapterNumber(currentChapter.number, currentChapter.title).toInt()
        if (chapterNum <= 0) return@LaunchedEffect

        val bindings = userStore.getTrackedBindings(manga.id)
        bindings.forEach { binding ->
            if (chapterNum > binding.lastSyncedChapter) {
                TrackerSyncService.updateProgress(
                    binding = binding,
                    chapterNumber = chapterNum,
                    appSettings = appSettings,
                    onSaveSettings = onSettingsChanged
                )


                    .onSuccess { updatedBinding ->
                        userStore.saveTrackedBinding(manga.id, updatedBinding)
                    }
            }
        }
    }
    LaunchedEffect(currentChapter.id) {
        isLoading = true
        errorMessage = null
        pages = emptyList()
        showControls = true
        try {
            val localPages = downloadManager.getLocalChapterPages(manga.id, currentChapter.id, source)
            pages = if (!localPages.isNullOrEmpty()) {
                localPages
            } else {
                withTimeoutOrNull(15_000L.milliseconds) {
                    service.getChapterPages(source, currentChapter)
                } ?: throw IllegalStateException("Timed out loading chapter pages from ${source.title}")
            }

            if (currentPageIndex > pages.lastIndex && pages.isNotEmpty()) {
                currentPageIndex = 0
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            errorMessage = "Failed to load pages: ${e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName}"
        } finally {
            isLoading = false
        }
        runCatching { focusRequester.requestFocus() }
    }

     LaunchedEffect(isPanelModeActive, readerMode, currentPageIndex, pages, appSettings.selectedPanelModel, appSettings.panelDirection, panelRetryTick)
     {
         if (!isPanelModeActive || readerMode != ReaderMode.SINGLE || pages.isEmpty()) return@LaunchedEffect

         val spec = panelModelManager.resolveActiveSpec(
             selectedId = appSettings.selectedPanelModel,
             customModels = appSettings.customPanelModels
         ) ?: return@LaunchedEffect

         val panelsRightToLeft = when (appSettings.panelDirection) {
             "RTL" -> true
             "LTR" -> false
             else -> isRightToLeft
         }
         for (targetIdx in currentPageIndex..currentPageIndex + 2) {
             val targetPage = pages.getOrNull(targetIdx) ?: break
             if (targetIdx in panelCache || panelFailed.containsKey(targetIdx)) continue

             // Saved result from an earlier session? Use it, no model run needed.
             val cacheKey = PanelResultCache.keyFor(spec.id, panelsRightToLeft, currentChapter.id, targetIdx, targetPage.url)
             val saved = panelResultCache.get(cacheKey)
             if (saved != null) {
                 panelCache[targetIdx] = saved.first to saved.second.ifEmpty { listOf(OnnxPanelDetector.FULL_PAGE) }
                 continue
             }

             panelLoading[targetIdx] = true
             try {
                 kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                     val resolved = service.resolvePageImageUrl(source, targetPage)
                     val bytes: ByteArray = if (resolved.startsWith("file:", ignoreCase = true)) {
                         File(java.net.URI(resolved)).readBytes()
                     } else {
                         val req = okhttp3.Request.Builder().url(resolved).header("Referer", manga.publicUrl).build()
                         service.httpClient.newCall(req).execute().use { resp ->
                             if (!resp.isSuccessful) error("HTTP ${resp.code}")
                             resp.body?.bytes() ?: error("Empty response")
                         }
                     }
                     val buffered = OnnxPanelDetector.decodeImage(bytes) ?: error("Could not decode page")
                     val detected = OnnxPanelDetector.detectPanels(
                         image = buffered, spec = spec,
                         modelManager = panelModelManager, isRightToLeft = panelsRightToLeft
                     )
                     val aspect = (buffered.width.toFloat() / buffered.height.toFloat()).coerceAtLeast(0.1f)
                     panelResultCache.put(cacheKey, aspect, detected)   // save for next time
                     panelCache[targetIdx] = aspect to detected.ifEmpty { listOf(OnnxPanelDetector.FULL_PAGE) }
                 }
             } catch (e: kotlinx.coroutines.CancellationException) {
                 throw e
             } catch (e: Throwable) {
                 System.err.println("[PanelDetector] page $targetIdx failed: $e")
                 panelFailed[targetIdx] = e.message ?: "Detection failed"
             } finally {
                 panelLoading.remove(targetIdx)
             }
         }
     }
    val isTextInputFocused = LocalIsTextInputFocused.current
    fun performCloseReader() {
        if (!appSettings.incognitoMode && pages.isNotEmpty()) {
            onProgressUpdated(currentChapter, activeAnchorIndex)
        }
        onBack()
    }
    fun dismissReaderOverlayIfAny(): Boolean = when {
        showOrientationMenu -> { showOrientationMenu = false; true }
        pendingReaderScopePrompt != null -> { pendingReaderScopePrompt = null; true }
        showPanelOnboardingDialog -> { showPanelOnboardingDialog = false; true }
        showPanelModelDownloadDialog -> { showPanelModelDownloadDialog = false; true }
        showEnhancementDialog -> { showEnhancementDialog = false; true }
        showColorizationDialog -> { showColorizationDialog = false; true }
        showTranslationDialog -> { showTranslationDialog = false; true }
        showColorCorrectionDialog -> { showColorCorrectionDialog = false; true }
        showChapterDetailsDialog -> { showChapterDetailsDialog = false; true }
        showChapterListDialog -> { showChapterListDialog = false; true }
        showReaderOptionsSheet -> { showReaderOptionsSheet = false; true }
        else -> false
    }
    LaunchedEffect(
        showColorizationDialog,
        showTranslationDialog,
        showEnhancementDialog,
        showChapterListDialog,
        showChapterDetailsDialog,
        showColorCorrectionDialog,
        showReaderOptionsSheet,
        showPanelOnboardingDialog,
        showPanelModelDownloadDialog,
        pendingReaderScopePrompt
    ) {
        if (
            !showColorizationDialog &&
            !showTranslationDialog &&
            !showEnhancementDialog &&
            !showChapterListDialog &&
            !showChapterDetailsDialog &&
            !showColorCorrectionDialog &&
            !showReaderOptionsSheet &&
            !showPanelOnboardingDialog &&
            !showPanelModelDownloadDialog &&
            pendingReaderScopePrompt == null
        ) {
            runCatching { focusRequester.requestFocus() }
        }
    }
     Box(
        modifier = Modifier.fillMaxSize().clipToBounds().background(effectiveReaderBg)
            .onSizeChanged { readerViewportSize = it }
            .focusRequester(focusRequester).focusable()
            .onPreviewKeyEvent { event ->
                val handledNav = backGuard.handleKeyEvent(
                    event = event,
                    isTextInputFocused = isTextInputFocused,
                    onEscape = {
                        when {
                            isFullscreen -> {
                                onToggleFullscreen()
                                true
                            }
                            dismissReaderOverlayIfAny() -> true
                            else -> {
                                performCloseReader()
                                true
                            }
                        }
                    },
                    onBack = {
                        when {
                            dismissReaderOverlayIfAny() -> true
                            else -> {
                                performCloseReader()
                                true
                            }
                        }
                    }
                )
                if (handledNav) {
                    true
                } else if (event.type == KeyEventType.KeyDown) {
                    val altFsKey = if (appSettings.shortcutAltFullscreen.equals("F", ignoreCase = true)) Key.F else Key.Unknown
                    when {
                        event.key == Key.F11 -> {
                            onToggleFullscreen()
                            true
                        }
                        event.key == Key.F && !event.isCtrlPressed -> {
                            if (altFsKey == Key.F) {
                                onToggleFullscreen()
                            } else {
                                fitMode = ReaderFitMode.FIT_SCREEN
                            }
                            true
                        }
                        event.key == Key.W && !event.isCtrlPressed -> {
                            fitMode = ReaderFitMode.FIT_WIDTH
                            true
                        }
                        event.key == Key.G && !event.isCtrlPressed -> {
                            fitMode = ReaderFitMode.FIT_HEIGHT
                            true
                        }
                        event.key == Key.O && !event.isCtrlPressed -> {
                            fitMode = ReaderFitMode.ORIGINAL
                            true
                        }
                        event.key == Key.R && event.isCtrlPressed && event.isShiftPressed -> {
                            rotationDegrees = (rotationDegrees + 270) % 360
                            true
                        }
                        event.key == Key.R && event.isCtrlPressed -> {
                            rotationDegrees = (rotationDegrees + 90) % 360
                            true
                        }
                        event.key == Key.R && !event.isCtrlPressed -> {
                            isRightToLeft = !isRightToLeft
                            true
                        }
                        event.key == Key.B && !event.isCtrlPressed && pages.isNotEmpty() -> {
                            val pageIdx = when (readerMode) {
                                ReaderMode.WEBTOON -> webtoonCurrentIndex
                                ReaderMode.HORIZONTAL_STRIP -> horizontalCurrentIndex
                                else -> currentPageIndex
                            }
                            userStore.toggleBookmark(manga, source, currentChapter, pageIdx)
                            true
                        }
                        event.key == Key.H -> {
                            showControls = !showControls
                            if (showControls) hudInteractionTick++
                            true
                        }
                        event.key == Key.M && !event.isCtrlPressed && !isTextInputFocused -> {
                            onSettingsChanged(appSettings.copy(magnifyingGlassEnabled = !appSettings.magnifyingGlassEnabled))
                            true
                        }
                        event.key == Key.MoveHome && pages.isNotEmpty() -> {
                            if (readerMode == ReaderMode.WEBTOON) {
                                scope.launch { webtoonScrollState.scrollToItem(0) }
                            } else {
                                currentPageIndex = 0
                                zoomScale = 1f
                                panOffset = Offset.Zero
                            }
                            true
                        }
                        event.key == Key.MoveEnd && pages.isNotEmpty() -> {
                            if (readerMode == ReaderMode.WEBTOON) {
                                scope.launch { webtoonScrollState.scrollToItem(pages.lastIndex) }
                            } else {
                                currentPageIndex = pages.lastIndex
                                zoomScale = 1f
                                panOffset = Offset.Zero
                            }
                            true
                        }
                        event.isCtrlPressed && (event.key == Key.Equals || event.key == Key.NumPadAdd) -> {
                            updateZoom(zoomScale + 0.25f)
                            true
                        }
                        event.isCtrlPressed && (event.key == Key.Minus || event.key == Key.NumPadSubtract) -> {
                            updateZoom(zoomScale - 0.25f)
                            true
                        }
                        event.isCtrlPressed && event.key == Key.Zero -> {
                            updateZoom(1f)
                            true
                        }
                        appSettings.shortcutSpaceNext && pages.isNotEmpty() && event.key == Key.Spacebar -> {
                            if (event.isShiftPressed) {
                                if (readerMode == ReaderMode.WEBTOON) {
                                    scope.launch { webtoonScrollState.scrollBy(-420f) }
                                } else {
                                    goPrevPage()
                                }
                            } else {
                                if (readerMode == ReaderMode.WEBTOON) {
                                    scope.launch { webtoonScrollState.scrollBy(420f) }
                                } else {
                                    goNextPage()
                                }
                            }
                            true
                        }
                        readerMode == ReaderMode.WEBTOON && pages.isNotEmpty() && event.key == Key.DirectionDown -> {
                            val stepPx = appSettings.smoothScrollStepPx.coerceIn(100f, 360f)
                            scope.launch { webtoonScrollState.scrollBy(stepPx) }
                            true
                        }
                        readerMode == ReaderMode.WEBTOON && pages.isNotEmpty() && event.key == Key.DirectionUp -> {
                            val stepPx = appSettings.smoothScrollStepPx.coerceIn(100f, 360f)
                            scope.launch { webtoonScrollState.scrollBy(-stepPx) }
                            true
                        }
                        readerMode == ReaderMode.WEBTOON && pages.isNotEmpty() && event.key == Key.PageDown -> {
                            val stepPx = (readerViewportSize.height * 0.82f).coerceAtLeast(420f)
                            scope.launch { webtoonScrollState.scrollBy(stepPx) }
                            true
                        }
                        readerMode == ReaderMode.WEBTOON && pages.isNotEmpty() && event.key == Key.PageUp -> {
                            val stepPx = (readerViewportSize.height * 0.82f).coerceAtLeast(420f)
                            scope.launch { webtoonScrollState.scrollBy(-stepPx) }
                            true
                        }
                        readerMode != ReaderMode.WEBTOON && pages.isNotEmpty() && event.key == Key.DirectionDown -> {
                            if (zoomScale > 1.02f) {
                                panOffset += Offset(0f, -140f)
                            } else {
                                goNextPage()
                            }
                            true
                        }
                        readerMode != ReaderMode.WEBTOON && pages.isNotEmpty() && event.key == Key.DirectionUp -> {
                            if (zoomScale > 1.02f) {
                                panOffset += Offset(0f, 140f)
                            } else {
                                goPrevPage()
                            }
                            true
                        }
                        readerMode != ReaderMode.WEBTOON && pages.isNotEmpty() && (event.key == Key.DirectionRight || event.key == Key.PageDown) -> {
                            if (event.key == Key.PageDown) goNextPage()
                            else if (isRightToLeft) goPrevPage() else goNextPage()
                            true
                        }
                        readerMode != ReaderMode.WEBTOON && pages.isNotEmpty() && (event.key == Key.DirectionLeft || event.key == Key.PageUp) -> {
                            if (event.key == Key.PageUp) goPrevPage()
                            else if (isRightToLeft) goNextPage() else goPrevPage()
                            true
                        }
                        event.key == Key.N && nextChapterIndex in effectiveChapters.indices -> {
                            selectEffectiveChapter(nextChapterIndex)
                            true
                        }
                        event.key == Key.P && prevChapterIndex in effectiveChapters.indices -> {
                            selectEffectiveChapter(prevChapterIndex)
                            true
                        }
                        else -> false
                    }
                } else {
                    false
                }
            }.onPointerEvent(PointerEventType.Move) { event ->
                val y = event.changes.firstOrNull()?.position?.y ?: return@onPointerEvent
                if (y < 60f || y > size.height - 90f) {
                    val now = System.currentTimeMillis()
                    if (!showControls || now - lastHudMoveTickMs >= 450L) {
                        lastHudMoveTickMs = now
                        showControls = true
                        hudInteractionTick++
                    }
                }
            }.onPointerEvent(PointerEventType.Press) { event ->
                if (readerMode != ReaderMode.WEBTOON && pages.isNotEmpty()) {
                    if (event.buttons.isBackPressed) {
                        goPrevPage()
                    } else if (event.buttons.isForwardPressed) {
                        goNextPage()
                    }
                }
            }.onPointerEvent(PointerEventType.Scroll) { event ->
                val change = event.changes.firstOrNull() ?: return@onPointerEvent
                val scrollY = change.scrollDelta.y
                val scrollX = change.scrollDelta.x
                if (event.keyboardModifiers.isCtrlPressed) {
                    if (scrollY < 0f) {
                        updateZoom(zoomScale * 1.15f, anchor = change.position)
                    } else if (scrollY > 0f) {
                        updateZoom(zoomScale * 0.87f, anchor = change.position)
                    }
                } else if (zoomScale > 1.02f) {
                    panOffset += Offset(-scrollX * 48f, -scrollY * 48f)
                } else if (readerMode != ReaderMode.WEBTOON && pages.isNotEmpty()) {
                    val now = System.currentTimeMillis()
                    if (now - lastWheelPageNavMs >= 160L) {
                        val delta = if (kotlin.math.abs(scrollX) > kotlin.math.abs(scrollY)) scrollX else scrollY
                        if (delta > 0.2f) {
                            lastWheelPageNavMs = now
                            if (isRightToLeft && kotlin.math.abs(scrollX) > kotlin.math.abs(scrollY)) goPrevPage() else goNextPage()
                        } else if (delta < -0.2f) {
                            lastWheelPageNavMs = now
                            if (isRightToLeft && kotlin.math.abs(scrollX) > kotlin.math.abs(scrollY)) goNextPage() else goPrevPage()
                        }
                    }
                }
            }.pointerInput(zoomScale) {
                detectDragGestures { change, dragAmount ->
                    if (zoomScale > 1f) {
                        change.consume()
                        panOffset += dragAmount
                    }
                }
            }.pointerInput(readerMode, isRightToLeft, pages, currentChapterIndex) {
                detectTapGestures(onTap = { tapOffset ->
                    val width = size.width.toFloat()
                    if (readerMode != ReaderMode.WEBTOON && pages.isNotEmpty() && width > 0f) {
                        when {
                            tapOffset.x < width * 0.25f -> {
                                if (isRightToLeft) goNextPage() else goPrevPage()
                            }

                            tapOffset.x > width * 0.75f -> {
                                if (isRightToLeft) goPrevPage() else goNextPage()
                            }

                            else -> {
                                showControls = !showControls
                                if (showControls) hudInteractionTick++
                            }
                        }
                    } else {
                        showControls = !showControls
                        if (showControls) hudInteractionTick++
                    }
                }, onDoubleTap = { tapOffset ->
                    if (zoomScale > 1.05f) updateZoom(1f) else updateZoom(2.2f, anchor = tapOffset)
                })
            }
        , contentAlignment = Alignment.Center
    ) {
        val loadError = errorMessage
        when {
            isLoading -> CircularProgressIndicator()
            loadError != null -> Text(loadError, color = MaterialTheme.colorScheme.error)
            pages.isEmpty() -> Text("No pages found for this chapter.", color = Color.White)
            readerMode == ReaderMode.WEBTOON -> {
                val baseWebtoonWidth = when (orientationMode) {
                    "PORTRAIT" -> minOf(webtoonWidthPercent, 0.58f)
                    else -> webtoonWidthPercent
                }
                val effectiveWebtoonWidth = if (zoomScale < 1f) {
                    (baseWebtoonWidth * zoomScale).coerceIn(0.18f, 1.0f)
                } else {
                    baseWebtoonWidth
                }
                val webtoonGraphicsScale = if (zoomScale > 1f) zoomScale else 1f
                Box(modifier = Modifier.fillMaxSize()) {
                    LazyColumn(
                        state = webtoonScrollState,
                        verticalArrangement = Arrangement.spacedBy(appSettings.webtoonPageGapDp.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier.fillMaxSize().graphicsLayer {
                            scaleX = webtoonGraphicsScale
                            scaleY = webtoonGraphicsScale
                            translationX = if (zoomScale > 1f) panOffset.x else 0f
                            translationY = if (zoomScale > 1f) panOffset.y else 0f
                        }
                    ) {
                        items(pages, key = { it.id }) { page ->
                            MangaPageImage(
                                page = page,
                                source = source,
                                refererUrl = manga.publicUrl,
                                service = service,
                                appSettings = appSettings,
                                contentScale = ContentScale.FillWidth,
                                colorFilter = activeColorFilter,
                                overrideImageFile = effectiveOverrideForPage(page),
                                rotationDegrees = rotationDegrees,
                                autoCropBorders = appSettings.autoCropBorders,
                                magnifyingGlassEnabled = appSettings.magnifyingGlassEnabled,
                                magnifyingGlassZoom = appSettings.magnifyingGlassZoom,
                                aspectCacheKey = "${source.name}:${page.id}:${page.url}",
                                initialResolvedUrl = resolvedPageUrls[page.id],
                                onResolvedUrlReady = { resolvedPageUrls[page.id] = it },
                                onResolvedImageReady = { resolvedOriginalImageByPage[page.id] = it },
                                onSmartBackgroundSampled = if (bgOption == ReaderBackgroundOption.SMART) { c -> smartSampledBg = c } else null,
                                modifier = Modifier.fillMaxWidth(effectiveWebtoonWidth)
                            )
                        }

                        item(key = "webtoon_chapter_footer") {
                            val nextChapter = effectiveChapters.getOrNull(nextChapterIndex)
                            val prevChapter = effectiveChapters.getOrNull(prevChapterIndex)
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth(effectiveWebtoonWidth)
                                    .padding(vertical = 32.dp, horizontal = 16.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                HorizontalDivider(color = Color.White.copy(alpha = 0.25f))
                                Text(
                                    text = "Finished: ${currentChapter.title ?: "Chapter ${currentChapter.number}"}",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = Color.White,
                                    fontWeight = FontWeight.Bold
                                )
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    if (prevChapter != null) {
                                        OutlinedButton(onClick = { selectEffectiveChapter(prevChapterIndex) }) {
                                            Text("← Prev Chapter", color = Color.White)
                                        }
                                    }
                                    if (nextChapter != null) {
                                        Button(
                                            onClick = { selectEffectiveChapter(nextChapterIndex) }
                                        ) {
                                            Text("Next: ${nextChapter.title ?: "Chapter ${nextChapter.number}"} →")
                                        }
                                    }
                                    else {
                                        OutlinedButton(onClick = { backGuard.dispatchClick { performCloseReader() } }) {
                                            Text("Latest Chapter Reached • Back to List", color = Color.White)
                                        }
                                    }
                                }
                            }
                        }

                    }

                    if (showControls) {
                        VerticalScrollbar(
                            adapter = rememberScrollbarAdapter(webtoonScrollState),
                            interactionSource = remember { MutableInteractionSource() },
                            modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight()
                        )
                    }
                }
            }


            readerMode == ReaderMode.HORIZONTAL_STRIP -> {
                LazyRow(
                    state = horizontalStripState,
                    reverseLayout = isRightToLeft,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxSize().graphicsLayer {
                        scaleX = zoomScale
                        scaleY = zoomScale
                        translationX = panOffset.x
                        translationY = panOffset.y
                    }
                ) {
                    items(pages, key = { it.id }) { page ->
                        MangaPageImage(
                            page = page,
                            source = source,
                            refererUrl = manga.publicUrl,
                            service = service,
                            appSettings = appSettings,
                            contentScale = ContentScale.Fit,
                            colorFilter = activeColorFilter,
                            overrideImageFile = effectiveOverrideForPage(page),
                            rotationDegrees = rotationDegrees,
                            autoCropBorders = appSettings.autoCropBorders,
                            magnifyingGlassEnabled = appSettings.magnifyingGlassEnabled,
                            magnifyingGlassZoom = appSettings.magnifyingGlassZoom,
                            aspectCacheKey = "${source.name}:${page.id}:${page.url}",
                            initialResolvedUrl = resolvedPageUrls[page.id],
                            onResolvedUrlReady = { resolvedPageUrls[page.id] = it },
                            onResolvedImageReady = { resolvedOriginalImageByPage[page.id] = it },
                            onSmartBackgroundSampled = if (bgOption == ReaderBackgroundOption.SMART) { c -> smartSampledBg = c } else null,
                            modifier = Modifier.fillParentMaxHeight().widthIn(min = 500.dp)
                        )
                    }
                }
            }



            readerMode == ReaderMode.SINGLE || readerMode == ReaderMode.DOUBLE -> {
                val currentPageEntry = panelCache[currentPageIndex]
                val currentPanels = currentPageEntry?.second.orEmpty()
                val pageAspectRatio = currentPageEntry?.first ?: 0.7f
                val activePanel = if (isPanelModeActive && readerMode == ReaderMode.SINGLE) {
                    currentPanels.getOrNull(activePanelIndex)
                } else null

                val targetPanelScale = if (activePanel != null) {
                    val fitByHeight = 0.90f / activePanel.height
                    val fitByWidth = (0.90f * (1.75f / pageAspectRatio)) / activePanel.width
                    minOf(fitByHeight, fitByWidth).coerceIn(1.2f, 4.5f)
                } else {
                    zoomScale
                }
                val animatedPanelScale by androidx.compose.animation.core.animateFloatAsState(
                    targetValue = targetPanelScale,
                    animationSpec = androidx.compose.animation.core.tween(durationMillis = 280),
                    label = "PanelZoomScale"
                )
                val animatedPanelCenterX by androidx.compose.animation.core.animateFloatAsState(
                    targetValue = activePanel?.centerX ?: 0.5f,
                    animationSpec = androidx.compose.animation.core.tween(durationMillis = 280),
                    label = "PanelCenterX"
                )
                val animatedPanelCenterY by androidx.compose.animation.core.animateFloatAsState(
                    targetValue = activePanel?.centerY ?: 0.5f,
                    animationSpec = androidx.compose.animation.core.tween(durationMillis = 280),
                    label = "PanelCenterY"
                )

                val transitionStyle = remember(appSettings.pageTransitionStyle) {
                    runCatching { PageTransitionStyle.valueOf(appSettings.pageTransitionStyle) }
                        .getOrDefault(PageTransitionStyle.SLIDE)
                }

                androidx.compose.animation.AnimatedContent(
                    targetState = currentPageIndex,
                    transitionSpec = {
                        val goingForward = targetState > initialState
                        val dirSign = if (goingForward != isRightToLeft) 1 else -1
                        when (transitionStyle) {
                            PageTransitionStyle.NONE -> {
                                androidx.compose.animation.EnterTransition.None togetherWith
                                        androidx.compose.animation.ExitTransition.None
                            }
                            PageTransitionStyle.FADE -> {
                                fadeIn(androidx.compose.animation.core.tween(200)) togetherWith
                                        fadeOut(androidx.compose.animation.core.tween(200))
                            }
                            PageTransitionStyle.SLIDE -> {
                                (androidx.compose.animation.slideInHorizontally(
                                    animationSpec = androidx.compose.animation.core.tween(240),
                                    initialOffsetX = { fullWidth -> dirSign * fullWidth }
                                ) + fadeIn(androidx.compose.animation.core.tween(180))) togetherWith
                                        (androidx.compose.animation.slideOutHorizontally(
                                            animationSpec = androidx.compose.animation.core.tween(240),
                                            targetOffsetX = { fullWidth -> -dirSign * fullWidth }
                                        ) + fadeOut(androidx.compose.animation.core.tween(180)))
                            }
                            PageTransitionStyle.CURL_DEPTH -> {
                                (androidx.compose.animation.slideInHorizontally(
                                    animationSpec = androidx.compose.animation.core.tween(260),
                                    initialOffsetX = { fullWidth -> dirSign * (fullWidth / 3) }
                                ) + androidx.compose.animation.scaleIn(
                                    initialScale = 0.94f,
                                    animationSpec = androidx.compose.animation.core.tween(260)
                                ) + fadeIn(androidx.compose.animation.core.tween(220))) togetherWith
                                        (androidx.compose.animation.scaleOut(
                                            targetScale = 0.92f,
                                            animationSpec = androidx.compose.animation.core.tween(260)
                                        ) + fadeOut(androidx.compose.animation.core.tween(220)))
                            }
                        }
                    },
                    label = "ReaderPageTransition",
                    modifier = Modifier.fillMaxSize()
                ) { animatedPageIndex ->
                    if (readerMode == ReaderMode.SINGLE) {
                        val activePage = pages.getOrNull(animatedPageIndex)
                        if (activePage != null) {
                            val isCurrentWide = widePageIndices[animatedPageIndex] == true
                            val splitHalfParam: Boolean? = if (appSettings.splitWidePages && !isPanelModeActive && isCurrentWide) {
                                if (animatedPageIndex == currentPageIndex) (isRightToLeft != wideSplitSecondHalf) else isRightToLeft
                            } else null
                            MangaPageImage(
                                page = activePage,
                                source = source,
                                refererUrl = manga.publicUrl,
                                service = service,
                                appSettings = appSettings,
                                contentScale = ContentScale.Fit,
                                colorFilter = activeColorFilter,
                                overrideImageFile = effectiveOverrideForPage(activePage),
                                rotationDegrees = rotationDegrees,
                                autoCropBorders = appSettings.autoCropBorders,
                                splitHalfRight = splitHalfParam,
                                magnifyingGlassEnabled = appSettings.magnifyingGlassEnabled && !isPanelModeActive,
                                magnifyingGlassZoom = appSettings.magnifyingGlassZoom,
                                aspectCacheKey = "${source.name}:${activePage.id}:${activePage.url}",
                                initialResolvedUrl = resolvedPageUrls[activePage.id],
                                onResolvedUrlReady = { resolvedPageUrls[activePage.id] = it },
                                onResolvedImageReady = { resolvedOriginalImageByPage[activePage.id] = it },
                                onSmartBackgroundSampled = if (bgOption == ReaderBackgroundOption.SMART) { c -> smartSampledBg = c } else null,
                                onImageDimensionsMeasured = { w, h ->
                                    if (w > 0 && h > 0 && w > (h * 1.15f)) {
                                        widePageIndices[animatedPageIndex] = true
                                    }
                                    if (!userManuallyChangedModeInSession &&
                                        appSettings.autoWebtoonForManhwaManhua &&
                                        readerMode != ReaderMode.WEBTOON &&
                                        !isPanelModeActive &&
                                        w > 0 && h >= (w * 2.2f)
                                    ) {
                                        isAutoDetectedWebtoon = true
                                        readerMode = ReaderMode.WEBTOON
                                        val anchor = currentPageIndex.coerceIn(0, pages.lastIndex.coerceAtLeast(0))
                                        scope.launch { webtoonScrollState.scrollToItem(anchor) }
                                    }
                                },
                                modifier = Modifier.fillMaxSize().graphicsLayer {
                                    if (isPanelModeActive && !showBoundaryOverlay && !isEditingPanels && activePanel != null && size.width > 0f && size.height > 0f) {
                                        val boxAspect = size.width / size.height
                                        val renderedW: Float
                                        val renderedH: Float
                                        if (pageAspectRatio < boxAspect) {
                                            renderedH = size.height
                                            renderedW = size.height * pageAspectRatio
                                        } else {
                                            renderedW = size.width
                                            renderedH = size.width / pageAspectRatio
                                        }

                                        // Exact scale needed so the panel fills 90% of the limiting screen dimension
                                        val panelPxW = activePanel.width * renderedW
                                        val panelPxH = activePanel.height * renderedH
                                        val exactFillScale = minOf(
                                            (size.width * 0.90f) / panelPxW,
                                            (size.height * 0.90f) / panelPxH
                                        ).coerceIn(1.2f, 4.5f)

                                        // Blend smoothly with animatedPanelScale so page/panel transitions stay fluid
                                        val effectiveScale = if (targetPanelScale > 0f) {
                                            animatedPanelScale * (exactFillScale / targetPanelScale)
                                        } else {
                                            exactFillScale
                                        }

                                        scaleX = effectiveScale
                                        scaleY = effectiveScale
                                        translationX = (0.5f - animatedPanelCenterX) * renderedW * effectiveScale
                                        translationY = (0.5f - animatedPanelCenterY) * renderedH * effectiveScale
                                    } else {
                                        scaleX = zoomScale
                                        scaleY = zoomScale
                                        translationX = panOffset.x
                                        translationY = panOffset.y
                                    }
                                }
                            )
                            if (isPanelModeActive && (showBoundaryOverlay || isEditingPanels)) {
                                PanelOverlayCanvas(
                                    panels = currentPanels,
                                    activePanelIndex = activePanelIndex,
                                    pageAspectRatio = pageAspectRatio,
                                    modifier = Modifier.fillMaxSize()
                                )
                            }
                        }
                    }
                    else {
                        val spreadSlots = remember(
                            pages.size,
                            widePageIndices.toMap(),
                            appSettings.spreadStandaloneCover
                        ) {
                            ReaderGeometry.buildDoublePageSlots(
                                totalPages = pages.size,
                                widePageIndices = widePageIndices.filterValues { it }.keys,
                                shiftCoverOffset = appSettings.spreadStandaloneCover
                            )
                        }
                        val slotIdx = ReaderGeometry.findSpreadSlotIndex(spreadSlots, animatedPageIndex)
                        val slot = spreadSlots.getOrNull(slotIdx)
                        if (slot != null && slot.indices.size == 1) {
                            val soloIdx = slot.indices[0]
                            val soloPage = pages.getOrNull(soloIdx)
                            if (soloPage != null) {
                                MangaPageImage(
                                    page = soloPage,
                                    source = source,
                                    refererUrl = manga.publicUrl,
                                    service = service,
                                    appSettings = appSettings,
                                    contentScale = fitMode.contentScale,
                                    colorFilter = activeColorFilter,
                                    alignment = Alignment.Center,
                                    overrideImageFile = effectiveOverrideForPage(soloPage),
                                    rotationDegrees = rotationDegrees,
                                    autoCropBorders = appSettings.autoCropBorders,
                                    magnifyingGlassEnabled = appSettings.magnifyingGlassEnabled,
                                    magnifyingGlassZoom = appSettings.magnifyingGlassZoom,
                                    aspectCacheKey = "${source.name}:${soloPage.id}:${soloPage.url}",
                                    initialResolvedUrl = resolvedPageUrls[soloPage.id],
                                    onResolvedUrlReady = { resolvedPageUrls[soloPage.id] = it },
                                    onResolvedImageReady = { resolvedOriginalImageByPage[soloPage.id] = it },
                                    onSmartBackgroundSampled = if (bgOption == ReaderBackgroundOption.SMART) { c -> smartSampledBg = c } else null,
                                    onImageDimensionsMeasured = { w, h ->
                                        if (w > 0 && h > 0 && w > (h * 1.15f)) {
                                            widePageIndices[soloIdx] = true
                                        }
                                    },
                                    modifier = Modifier.fillMaxSize().graphicsLayer {
                                        scaleX = zoomScale
                                        scaleY = zoomScale
                                        translationX = panOffset.x
                                        translationY = panOffset.y
                                    }
                                )
                            }
                        } else if (slot != null && slot.indices.size == 2) {
                            val firstIdx = slot.indices[0]
                            val secondIdx = slot.indices[1]
                            val leftIdx = if (isRightToLeft) secondIdx else firstIdx
                            val rightIdx = if (isRightToLeft) firstIdx else secondIdx
                            val leftPage = pages.getOrNull(leftIdx)
                            val rightPage = pages.getOrNull(rightIdx)
                            Row(
                                modifier = Modifier.fillMaxSize().graphicsLayer {
                                    scaleX = zoomScale
                                    scaleY = zoomScale
                                    translationX = panOffset.x
                                    translationY = panOffset.y
                                },
                                horizontalArrangement = Arrangement.spacedBy(
                                    appSettings.spreadGutterDp.dp,
                                    Alignment.CenterHorizontally
                                ),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                if (leftPage != null) {
                                    MangaPageImage(
                                        page = leftPage,
                                        source = source,
                                        refererUrl = manga.publicUrl,
                                        service = service,
                                        appSettings = appSettings,
                                        contentScale = fitMode.contentScale,
                                        colorFilter = activeColorFilter,
                                        alignment = Alignment.CenterEnd,
                                        overrideImageFile = effectiveOverrideForPage(leftPage),
                                        rotationDegrees = rotationDegrees,
                                        autoCropBorders = appSettings.autoCropBorders,
                                        magnifyingGlassEnabled = appSettings.magnifyingGlassEnabled,
                                        magnifyingGlassZoom = appSettings.magnifyingGlassZoom,
                                        aspectCacheKey = "${source.name}:${leftPage.id}:${leftPage.url}",
                                        initialResolvedUrl = resolvedPageUrls[leftPage.id],
                                        onResolvedUrlReady = { resolvedPageUrls[leftPage.id] = it },
                                        onResolvedImageReady = { resolvedOriginalImageByPage[leftPage.id] = it },
                                        onSmartBackgroundSampled = if (bgOption == ReaderBackgroundOption.SMART) { c -> smartSampledBg = c } else null,
                                        onImageDimensionsMeasured = { w, h ->
                                            if (w > 0 && h > 0 && w > (h * 1.15f)) {
                                                widePageIndices[leftIdx] = true
                                            }
                                        },
                                        modifier = Modifier.weight(1f).fillMaxHeight()
                                    )
                                } else {
                                    Spacer(modifier = Modifier.weight(1f))
                                }
                                if (rightPage != null) {
                                    MangaPageImage(
                                        page = rightPage,
                                        source = source,
                                        refererUrl = manga.publicUrl,
                                        service = service,
                                        appSettings = appSettings,
                                        contentScale = fitMode.contentScale,
                                        colorFilter = activeColorFilter,
                                        alignment = Alignment.CenterStart,
                                        overrideImageFile = effectiveOverrideForPage(rightPage),
                                        rotationDegrees = rotationDegrees,
                                        autoCropBorders = appSettings.autoCropBorders,
                                        magnifyingGlassEnabled = appSettings.magnifyingGlassEnabled,
                                        magnifyingGlassZoom = appSettings.magnifyingGlassZoom,
                                        aspectCacheKey = "${source.name}:${rightPage.id}:${rightPage.url}",
                                        initialResolvedUrl = resolvedPageUrls[rightPage.id],
                                        onResolvedUrlReady = { resolvedPageUrls[rightPage.id] = it },
                                        onResolvedImageReady = { resolvedOriginalImageByPage[rightPage.id] = it },
                                        onSmartBackgroundSampled = if (bgOption == ReaderBackgroundOption.SMART) { c -> smartSampledBg = c } else null,
                                        onImageDimensionsMeasured = { w, h ->
                                            if (w > 0 && h > 0 && w > (h * 1.15f)) {
                                                widePageIndices[rightIdx] = true
                                            }
                                        },
                                        modifier = Modifier.weight(1f).fillMaxHeight()
                                    )
                                } else {
                                    Spacer(modifier = Modifier.weight(1f))
                                }
                            }
                        }
                    }
                }
            }

        }
        AnimatedVisibility(
            visible = showControls,
            enter = slideInVertically { -it } + fadeIn(),
            exit = slideOutVertically { -it } + fadeOut(),
            modifier = Modifier.align(Alignment.TopCenter)) {
            Row(
                modifier = Modifier.fillMaxWidth().background(Color(0xD9161616))
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                    OutlinedButton(onClick = { backGuard.dispatchClick { performCloseReader() } }, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)) {
                        Text("← Chapters", color = Color.White, maxLines = 1, softWrap = false)
                    }
                    Column(modifier = Modifier.widthIn(min = 80.dp, max = 260.dp)) {
                    Text(
                        text = manga.title,
                        style = MaterialTheme.typography.titleMedium,
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    val chapterLabel = currentChapter.title ?: "Chapter ${currentChapter.number}"
                    val incognitoSuffix = if (appSettings.incognitoMode) " • 🕶 Incognito" else ""
                    Text(
                        text = "$chapterLabel$incognitoSuffix",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color.LightGray,
                        maxLines = 1
                    )
                }
                Box(modifier = Modifier.weight(1f)) {
                Row(
                    modifier = Modifier.align(Alignment.CenterEnd).horizontalScroll(rememberScrollState()),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                OutlinedButton(
                    onClick = {
                        hudInteractionTick++
                        updateZoom(zoomScale - 0.15f)
                    }, enabled = zoomScale > 0.25f
                ) {
                    Text("-", color = Color.White)
                }
                TextButton(
                    onClick = {
                        hudInteractionTick++
                        updateZoom(1f)
                    }) {
                    Text("${(zoomScale * 100).toInt()}%", color = Color.White)
                }
                OutlinedButton(
                    onClick = {
                        hudInteractionTick++
                        updateZoom(zoomScale + 0.15f)
                    }, enabled = zoomScale < 5f
                ) {
                    Text("+", color = Color.White)
                }
                FilterChip(selected = true, onClick = {
                    hudInteractionTick++
                    userManuallyChangedModeInSession = true
                    isAutoDetectedWebtoon = false
                    val modes = ReaderMode.entries
                    readerMode = modes[(readerMode.ordinal + 1) % modes.size]
                    updateZoom(1f)
                }, label = {
                    val modeBadge = if (isAutoDetectedWebtoon && readerMode == ReaderMode.WEBTOON) {
                        "Webtoon (${detectedComicFormat.category.label})"
                    } else {
                        readerMode.label
                    }
                    Text(modeBadge, maxLines = 1, softWrap = false)
                })
                if (readerMode == ReaderMode.DOUBLE) {
                    FilterChip(selected = isRightToLeft, onClick = {
                        hudInteractionTick++
                        isRightToLeft = !isRightToLeft
                    }, label = { Text(if (isRightToLeft) "RTL" else "LTR", maxLines = 1, softWrap = false) })
                    FilterChip(
                        selected = appSettings.spreadStandaloneCover,
                        onClick = {
                            hudInteractionTick++
                            onSettingsChanged(appSettings.copy(spreadStandaloneCover = !appSettings.spreadStandaloneCover))
                        },
                        label = {
                            Text(
                                if (appSettings.spreadStandaloneCover) "Cover +1: ON" else "Cover +1: OFF",
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    )
                }
                FilterChip(
                    selected = isPanelModeActive,
                    onClick = {
                        hudInteractionTick++
                        if (isPanelModeActive) {
                            isPanelModeActive = false
                            showBoundaryOverlay = false
                            isEditingPanels = false
                        } else if (panelModelManager.resolveActiveSpec(appSettings.selectedPanelModel, appSettings.customPanelModels) != null) {
                            if (readerMode != ReaderMode.SINGLE) {
                                readerMode = ReaderMode.SINGLE
                                updateZoom(1f)
                            }
                            panelFailed.clear()
                            isPanelModeActive = true
                            if (!appSettings.panelOnboardingSeen) {
                                showPanelOnboardingDialog = true
                            }
                        } else {
                            showPanelModelDownloadDialog = true
                        }
                    },
                    label = { Text(if (isPanelModeActive) "Panel View: ON" else "Panel View") }
                )

                val currentHudPage = pages.getOrNull(
                    when (readerMode) {
                        ReaderMode.WEBTOON -> webtoonCurrentIndex
                        ReaderMode.HORIZONTAL_STRIP -> horizontalCurrentIndex
                        else -> currentPageIndex
                    }
                )
                val currentHasColor = currentHudPage != null && colorizedFiles[currentHudPage.id] != null
                val currentHasEnhancement = currentHudPage != null && enhancedFiles[currentHudPage.id] != null

                FilterChip(
                    selected = appSettings.magnifyingGlassEnabled,
                    onClick = {
                        hudInteractionTick++
                        onSettingsChanged(appSettings.copy(magnifyingGlassEnabled = !appSettings.magnifyingGlassEnabled))
                    },
                    label = { Text(if (appSettings.magnifyingGlassEnabled) "Loupe: ON" else "Loupe") }
                )

                if (enhancementService != null) {
                    FilterChip(
                        selected = enhancedFiles.isNotEmpty() && enhancedDisplayEnabled,
                        onClick = {
                            hudInteractionTick++
                            showEnhancementDialog = true
                        },
                        label = {
                            val label = when {
                                isEnhancingPage -> "Enhancing..."
                                currentHasEnhancement && enhancedDisplayEnabled -> "Upscaled"
                                else -> "Enhance"
                            }
                            Text(label)
                        }
                    )
                }

                FilterChip(
                    selected = colorizedFiles.isNotEmpty() && colorizedDisplayEnabled,
                    onClick = {
                        hudInteractionTick++
                        showColorizationDialog = true
                    },
                    label = {
                        val label = when {
                            isColorizingPage -> "Colorizing..."
                            activeChapterColorProgress?.isRunning == true ->
                                "Color ${activeChapterColorProgress.completedPages}/${activeChapterColorProgress.totalPages}"
                            currentHasColor && colorizedDisplayEnabled -> "AI Colorized"
                            else -> "AI Color"
                        }
                        Text(label)
                    }
                )

                val activeHudPageForMode = currentHudPage
                if (colorizationService != null || translationService != null) {
                    listOf(
                        "ORIGINAL" to "Original",
                        "ORIGINAL_COLOR" to "Orig+Color",
                        "TRANSLATED" to "Translated",
                        "TRANSLATED_COLOR" to "Trans+Color"
                    ).forEach { (id, label) ->
                        FilterChip(
                            selected = displayMode == id,
                            onClick = {
                                hudInteractionTick++
                                applyDesktopDisplayMode(id, activeHudPageForMode)
                            },
                            label = { Text(label) }
                        )
                    }
                }

                if (translationService != null) {
                    val currentHasTrans = currentHudPage != null && translatedResults[currentHudPage.id] != null
                    FilterChip(
                        selected = translatedResults.isNotEmpty() && translatedDisplayEnabled,
                        onClick = {
                            hudInteractionTick++
                            showTranslationDialog = true
                        },
                        label = {
                            val label = when {
                                isTranslatingPage -> "Translating..."
                                chapterTranslateProgress != null && chapterTranslateProgress?.currentStage !in listOf("DONE", "CANCELLED") ->
                                    "Trans ${chapterTranslateProgress!!.completed}/${chapterTranslateProgress!!.total}"
                                currentHasTrans && translatedDisplayEnabled -> "AI Translate (EN)"
                                else -> "AI Translate"
                            }
                            Text(label)
                        }
                    )
                }

                val activePageForBm = when (readerMode) {
                    ReaderMode.WEBTOON -> webtoonCurrentIndex
                    ReaderMode.HORIZONTAL_STRIP -> horizontalCurrentIndex
                    else -> currentPageIndex
                }
                var isBookmarked by remember(manga.id, currentChapter.id, activePageForBm) {
                    mutableStateOf(userStore.isPageBookmarked(manga.id, currentChapter.id, activePageForBm))
                }
                IconButton(
                    onClick = {
                        hudInteractionTick++
                        isBookmarked = userStore.toggleBookmark(manga, source, currentChapter, activePageForBm)
                    }
                ) {
                    Icon(
                        imageVector = if (isBookmarked) Icons.Rounded.Bookmark else Icons.Rounded.BookmarkBorder,
                        contentDescription = if (isBookmarked) "Remove Page Bookmark" else "Bookmark This Page",
                        tint = if (isBookmarked) MaterialTheme.colorScheme.primary else Color.White
                    )
                }
                Box {
                    IconButton(
                        onClick = {
                            hudInteractionTick++
                            showOrientationMenu = true
                        }
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.RotateRight,
                            contentDescription = "Orientation & Rotation",
                            tint = if (rotationDegrees != 0 || orientationMode != "AUTO") MaterialTheme.colorScheme.primary else Color.White
                        )
                    }
                    DropdownMenu(
                        expanded = showOrientationMenu,
                        onDismissRequest = { showOrientationMenu = false },
                        modifier = Modifier.width(230.dp)
                    ) {
                        DropdownMenuItem(
                            text = { Text("Auto-Fit Orientation" + if (orientationMode == "AUTO") " ✓" else "") },
                            onClick = {
                                orientationMode = "AUTO"
                                showOrientationMenu = false
                            }
                        )
                        DropdownMenuItem(
                            text = { Text("Portrait Mode" + if (orientationMode == "PORTRAIT") " ✓" else "") },
                            onClick = {
                                orientationMode = "PORTRAIT"
                                if (rotationDegrees % 180 != 0) rotationDegrees = 0
                                showOrientationMenu = false
                            }
                        )
                        DropdownMenuItem(
                            text = { Text("Landscape Mode" + if (orientationMode == "LANDSCAPE") " ✓" else "") },
                            onClick = {
                                orientationMode = "LANDSCAPE"
                                showOrientationMenu = false
                            }
                        )
                        HorizontalDivider()
                        DropdownMenuItem(
                            leadingIcon = { Icon(Icons.Rounded.RotateRight, null) },
                            text = { Text("Rotate Clockwise 90° (Ctrl+R)") },
                            onClick = {
                                rotationDegrees = (rotationDegrees + 90) % 360
                                showOrientationMenu = false
                            }
                        )
                        DropdownMenuItem(
                            leadingIcon = { Icon(Icons.Rounded.RotateLeft, null) },
                            text = { Text("Rotate Counterclockwise 90°") },
                            onClick = {
                                rotationDegrees = (rotationDegrees + 270) % 360
                                showOrientationMenu = false
                            }
                        )
                        DropdownMenuItem(
                            leadingIcon = { Icon(Icons.Rounded.RestartAlt, null) },
                            text = { Text("Reset Rotation (${rotationDegrees}°)") },
                            onClick = {
                                rotationDegrees = 0
                                orientationMode = "AUTO"
                                showOrientationMenu = false
                            }
                        )
                    }
                }
                OutlinedButton(
                    onClick = {
                        hudInteractionTick++
                        onToggleFullscreen()
                    },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                ) {
                    Text(if (isFullscreen) "Exit Fullscreen" else "Fullscreen", color = Color.White, maxLines = 1, softWrap = false)
                }
                OutlinedButton(
                    onClick = { selectEffectiveChapter(prevChapterIndex) },
                    enabled = prevChapterIndex in effectiveChapters.indices,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                ) {
                    Text("Prev Ch", color = Color.White, maxLines = 1, softWrap = false)
                }
                OutlinedButton(
                    onClick = { selectEffectiveChapter(nextChapterIndex) },
                    enabled = nextChapterIndex in effectiveChapters.indices,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                ) {
                    Text("Next Ch", color = Color.White, maxLines = 1, softWrap = false)
                }
                }
                }
            }
        }
        AnimatedVisibility(
            visible = showControls && pages.isNotEmpty(),
            enter = fadeIn() + slideInVertically { it },
            exit = fadeOut() + slideOutVertically { it },
            modifier = Modifier.align(Alignment.BottomCenter)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xDD121212))
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = "${activeAnchorIndex + 1} / ${pages.size}",
                    color = Color.White,
                    style = MaterialTheme.typography.labelLarge
                )
                val currentPagePanels = panelCache[currentPageIndex]?.second.orEmpty()
                if (isPanelModeActive && readerMode == ReaderMode.SINGLE && currentPagePanels.isNotEmpty()) {
                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer,
                        shape = RoundedCornerShape(8.dp)
                    ) {
                        Text(
                            text = "Panel ${(activePanelIndex + 1).coerceIn(1, currentPagePanels.size)} / ${currentPagePanels.size}",
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                        )
                    }
                }
                Slider(
                    value = activeAnchorIndex.toFloat(),
                    onValueChange = { newVal ->
                        hudInteractionTick++
                        val target = newVal.toInt().coerceIn(0, pages.lastIndex)
                        when (readerMode) {
                            ReaderMode.WEBTOON -> {
                                scope.launch { webtoonScrollState.scrollToItem(target) }
                            }
                            ReaderMode.HORIZONTAL_STRIP -> {
                                scope.launch { horizontalStripState.scrollToItem(target) }
                            }
                            else -> {
                                currentPageIndex = target
                                zoomScale = 1f
                                panOffset = Offset.Zero
                            }
                        }
                    },
                    valueRange = 0f..pages.lastIndex.coerceAtLeast(1).toFloat(),
                    modifier = Modifier.weight(1f)
                )

                // Download / Save Current Displayed Page (Colorized if active, else Original)
                IconButton(
                    enabled = activeAnchorIndex in pages.indices,
                    onClick = {
                        hudInteractionTick++
                        val targetPage = pages.getOrNull(activeAnchorIndex) ?: return@IconButton
                        val overrideFile = effectiveOverrideForPage(targetPage)
                        val safeTitle = manga.title.replace(Regex("[^a-zA-Z0-9._-]"), "_")
                        val suffix = when {
                            displayMode == "TRANSLATED_COLOR" && translatedColorizedFiles[targetPage.id] != null -> "trans_colorized"
                            displayMode == "TRANSLATED" && translatedResults[targetPage.id] != null -> "translated"
                            colorizedDisplayEnabled && colorizedFiles[targetPage.id] != null -> "colorized"
                            overrideFile != null -> "enhanced"
                            else -> "page"
                        }
                        val dialog = FileDialog(null as Frame?, "Download Page (PNG or JPG)", FileDialog.SAVE).apply {
                            file = "${safeTitle}_p${activeAnchorIndex + 1}_$suffix.png"
                        }
                        dialog.isVisible = true
                        val d = dialog.directory; val f = dialog.file
                        if (d != null && f != null) {
                            val targetFile = if (f.contains(".")) File(d, f) else File(d, "$f.png")
                            scope.launch {
                                runCatching {
                                    if (overrideFile != null) {
                                        if (colorizationService != null) {
                                            withContext(Dispatchers.IO) { colorizationService.saveImageFileAs(overrideFile, targetFile) }
                                        } else {
                                            withContext(Dispatchers.IO) {
                                                targetFile.parentFile?.mkdirs()
                                                overrideFile.copyTo(targetFile, overwrite = true)
                                            }
                                        }
                                    } else {
                                        val raw = loadPageBytesForColorization(targetPage)
                                        withContext(Dispatchers.IO) {
                                            targetFile.parentFile?.mkdirs()
                                            targetFile.writeBytes(raw)
                                        }
                                    }
                                }
                            }
                        }
                    }
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Download,
                        contentDescription = "Download Current Page",
                        tint = Color.White
                    )
                }

                // Chapter List Button right before the 3-Dot Menu Button
                IconButton(
                    onClick = {
                        hudInteractionTick++
                        showChapterListDialog = true
                    }
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.ViewList,
                        contentDescription = "Chapter List",
                        tint = Color.White
                    )
                }
                // 3-Dot Menu Button on the bottom right of the progress bar!
                IconButton(
                    onClick = {
                        hudInteractionTick++
                        showReaderOptionsSheet = true
                    }
                ) {
                    Icon(
                        imageVector = Icons.Rounded.MoreVert,
                        contentDescription = "Reader Options",
                        tint = Color.White
                    )
                }
            }
        }
         val isRuntimeDownloading = runtimeStatus is RuntimeDownloadStatus.Downloading
         AnimatedVisibility(
             visible = isPanelModeActive && readerMode == ReaderMode.SINGLE &&
                     pages.isNotEmpty() && (panelCache[currentPageIndex] == null || isRuntimeDownloading),
             enter = fadeIn() + slideInVertically { -it },
             exit = fadeOut() + slideOutVertically { -it },
             modifier = Modifier.align(Alignment.TopCenter).padding(top = 72.dp)
         ) {
             Surface(color = Color(0xE6121212), shape = RoundedCornerShape(24.dp)) {
                 Row(
                     modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                     verticalAlignment = Alignment.CenterVertically,
                     horizontalArrangement = Arrangement.spacedBy(10.dp)
                 ) {
                     val rt = runtimeStatus
                     val failure = panelFailed[currentPageIndex]
                     when {
                         rt is RuntimeDownloadStatus.Downloading -> {
                             CircularProgressIndicator(
                                 progress = { rt.progress.coerceAtLeast(0.05f) },
                                 modifier = Modifier.size(16.dp),
                                 strokeWidth = 2.dp,
                                 color = Color.White
                             )
                             Text(
                                 text = rt.stage,
                                 color = Color.White,
                                 style = MaterialTheme.typography.labelLarge
                             )
                         }
                         rt is RuntimeDownloadStatus.Error -> {
                             Text(
                                 text = "Runtime error: ${rt.message}",
                                 color = MaterialTheme.colorScheme.error,
                                 style = MaterialTheme.typography.labelLarge
                             )
                         }
                         failure == null -> {
                             CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = Color.White)
                             Text(
                                 "Detecting panels… you can keep reading",
                                 color = Color.White,
                                 style = MaterialTheme.typography.labelLarge
                             )
                         }
                         else -> {
                             Text(
                                 "Couldn't detect panels on this page",
                                 color = Color.White,
                                 style = MaterialTheme.typography.labelLarge
                             )
                             TextButton(onClick = { panelFailed.remove(currentPageIndex); panelRetryTick++ }) {
                                 Text("Retry")
                             }
                         }
                     }
                 }
             }
         }
         if (isPanelModeActive && readerMode == ReaderMode.SINGLE && pages.isNotEmpty() && showControls) {
             val currentPagePanels = panelCache[currentPageIndex]?.second.orEmpty()
             PanelControlsAndEditorBar(
                 panels = currentPagePanels,
                 activePanelIndex = activePanelIndex,
                 isRightToLeft = isRightToLeft,
                 showBoundaryOverlay = showBoundaryOverlay,
                 isEditingPanels = isEditingPanels,
                 onPrevPanel = { hudInteractionTick++; goPrevPage() },
                 onNextPanel = { hudInteractionTick++; goNextPage() },
                 onToggleDirection = { hudInteractionTick++; isRightToLeft = !isRightToLeft },
                 onToggleOverlay = { hudInteractionTick++; showBoundaryOverlay = !showBoundaryOverlay },
                 onToggleEdit = { hudInteractionTick++; isEditingPanels = !isEditingPanels },
                 onExitPanelView = {
                     isPanelModeActive = false
                     showBoundaryOverlay = false
                     isEditingPanels = false
                 },
                 onUpdatePanels = { updated, newIdx ->
                     val aspect = panelCache[currentPageIndex]?.first ?: 0.7f
                     panelCache[currentPageIndex] = aspect to updated
                     activePanelIndex = newIdx
                     val activePage = pages.getOrNull(currentPageIndex)
                     val activeSpec = panelModelManager.resolveActiveSpec(appSettings.selectedPanelModel, appSettings.customPanelModels)
                     if (activePage != null && activeSpec != null) {
                         val key = PanelResultCache.keyFor(activeSpec.id, isRightToLeft, currentChapter.id, currentPageIndex, activePage.url)
                         panelResultCache.put(key, aspect, updated)
                     }
                 },
                 modifier = Modifier.align(Alignment.TopCenter).padding(top = 64.dp)
             )
         }

         if (showTranslationDialog && translationService != null) {
             val activePage = pages.getOrNull(
                 when (readerMode) {
                     ReaderMode.WEBTOON -> webtoonCurrentIndex
                     ReaderMode.HORIZONTAL_STRIP -> horizontalCurrentIndex
                     else -> currentPageIndex
                 }
             )
             val transSettings = remember(
                 appSettings.translationMode,
                 appSettings.translationSourceLang,
                 appSettings.translationTargetLanguage,
                 appSettings.translationDetectorModelId,
                 appSettings.translationJaOcrModelId,
                 appSettings.translationKoOcrModelId,
                 appSettings.translationZhOcrModelId,
                 appSettings.translationJaMtModelId,
                 appSettings.translationKoMtModelId,
                 appSettings.translationZhMtModelId,
                 appSettings.translationInpaintModelId,
                 appSettings.translationOnlineEndpoint,
                 appSettings.translationOnlineModel,
                 appSettings.translationOnlineApiKey,
                 appSettings.translationAllowOfflineFallback,
                 appSettings.freeOnlineTranslateEnabled,
                 appSettings.freeOnlineTranslateProvider,
                 isRightToLeft
             ) {
                 DesktopTranslationSettings(
                     mode = runCatching { DesktopTranslationMode.valueOf(appSettings.translationMode) }.getOrDefault(DesktopTranslationMode.HYBRID),
                     sourceLanguageHint = appSettings.translationSourceLang,
                     targetLanguage = appSettings.translationTargetLanguage,
                     detectorModelId = appSettings.translationDetectorModelId,
                     jaOcrModelId = appSettings.translationJaOcrModelId,
                     koOcrModelId = appSettings.translationKoOcrModelId,
                     zhOcrModelId = appSettings.translationZhOcrModelId,
                     jaMtModelId = appSettings.translationJaMtModelId,
                     koMtModelId = appSettings.translationKoMtModelId,
                     zhMtModelId = appSettings.translationZhMtModelId,
                     inpaintModelId = appSettings.translationInpaintModelId,
                     onlineEndpoint = appSettings.translationOnlineEndpoint,
                     onlineModel = appSettings.translationOnlineModel,
                     onlineApiKey = appSettings.translationOnlineApiKey,
                     allowOfflineFallback = appSettings.translationAllowOfflineFallback,
                     freeOnlineEnabled = appSettings.freeOnlineTranslateEnabled,
                     freeOnlineProviderId = appSettings.freeOnlineTranslateProvider,
                     readingDirection = if (isRightToLeft) DesktopReadingDirection.RTL else DesktopReadingDirection.LTR
                 )
             }
             LaunchedEffect(activePage?.id) {
                 val p = activePage ?: return@LaunchedEffect
                 if (resolvedOriginalImageByPage[p.id] == null && !p.url.startsWith("file:", ignoreCase = true)) {
                     val resolved = runCatching {
                         withContext(Dispatchers.IO) { service.resolvePageImageUrl(source, p) }
                     }.getOrNull()
                     if (!resolved.isNullOrBlank()) {
                         resolvedOriginalImageByPage[p.id] = resolved
                     }
                 }
             }
             ReaderTranslationDialog(
                 translationService = translationService,
                 appSettings = appSettings,
                 onSettingsChanged = onSettingsChanged,
                 originalImageData = activePage?.let { resolvedOriginalImageByPage[it.id] ?: it.url },
                 originalRefererUrl = runCatching { service.getSourceBaseUrl(source) }.getOrDefault(manga.publicUrl),
                 cachedResult = activePage?.let { translatedResults[it.id] },
                 isTranslatingPage = isTranslatingPage,
                 translatedDisplayEnabled = translatedDisplayEnabled,
                 onSetTranslatedDisplayEnabled = { translatedDisplayEnabled = it },
                 chapterProgress = chapterTranslateProgress,
                 statusMessage = translateStatusMsg,
                 errorMessage = translateErrorMsg,
                 onTranslateCurrentPage = { force ->
                     val p = activePage ?: return@ReaderTranslationDialog
                     val key = "${manga.id}_${currentChapter.id}_${p.id}"
                     scope.launch {
                         isTranslatingPage = true
                         translateErrorMsg = null
                         translateStatusMsg = "Loading page image..."
                         runCatching {
                             val bytes = loadPageBytesForColorization(p)
                             translationService.translatePageBytes(key, bytes, transSettings, forceRetranslate = force).getOrThrow()
                         }.onSuccess { res ->
                             translatedResults[p.id] = res
                             translatedDisplayEnabled = true
                             val hasExistingOrigColor = colorizedFiles[p.id]?.exists() == true ||
                                 colorizationService?.getCachedColorizedFile(key, colorizationSettings, ColorizationService.SOURCE_ORIGINAL) != null
                             if (displayMode == "ORIGINAL") {
                                 displayMode = "TRANSLATED"
                             } else if (displayMode == "ORIGINAL_COLOR" || displayMode == "TRANSLATED_COLOR" || hasExistingOrigColor) {
                                 displayMode = "TRANSLATED_COLOR"
                                 colorizedDisplayEnabled = true
                                 translatedColorizedFiles.remove(p.id)
                                 ensureTranslatedColorizedForPage(p, force = false)
                                     .onSuccess { comp ->
                                         translatedColorizedFiles[p.id] = comp
                                         cachedVariantsTick++
                                     }
                             }
                             translateStatusMsg = if (res.fromCache) {
                                 "Loaded cached translation (${res.meta.regions.size} region(s))."
                             } else {
                                 "Translated ${res.meta.regions.size} region(s) via ${res.meta.translationProviderId} in ${res.meta.processingMs} ms."
                             }
                         }.onFailure { err ->
                             translateErrorMsg = err.message ?: "Translation failed."
                             translateStatusMsg = null
                         }
                         isTranslatingPage = false
                     }
                 },
                 onTranslateChapter = {
                     activeChapterTranslateJob?.cancel()
                     translateErrorMsg = null
                     val tasks = pages.map { p ->
                         val key = "${manga.id}_${currentChapter.id}_${p.id}"
                         key to (suspend { loadPageBytesForColorization(p) })
                     }
                     val preserveExistingColors = displayMode == "ORIGINAL_COLOR" ||
                         displayMode == "TRANSLATED_COLOR" ||
                         colorizedFiles.isNotEmpty()
                     activeChapterTranslateJob = scope.launch {
                         val summary = translationService.translateChapterBatch(
                             chapterId = currentChapter.id,
                             pages = tasks,
                             settings = transSettings,
                             onPageReady = { key, res ->
                                 pages.find { "${manga.id}_${currentChapter.id}_${it.id}" == key }?.let { pg ->
                                     translatedResults[pg.id] = res
                                     if (preserveExistingColors) {
                                         scope.launch {
                                             ensureTranslatedColorizedForPage(pg, force = false).onSuccess { comp ->
                                                 translatedColorizedFiles[pg.id] = comp
                                                 cachedVariantsTick++
                                             }
                                         }
                                     }
                                 }
                             }
                         )
                         translatedDisplayEnabled = translatedResults.isNotEmpty()
                         if (preserveExistingColors && colorizedFiles.isNotEmpty()) {
                             displayMode = "TRANSLATED_COLOR"
                             colorizedDisplayEnabled = true
                         }
                         translateStatusMsg = "Chapter batch ${summary.currentStage}: ${summary.completed}/${summary.total} done" +
                             if (summary.failed > 0) " (${summary.failed} failed)" else ""
                     }
                 },
                 onCancelChapter = {
                     activeChapterTranslateJob?.cancel()
                     activeChapterTranslateJob = null
                 },
                 onSaveTranslatedPage = {
                     val p = activePage ?: return@ReaderTranslationDialog
                     val src = translatedResults[p.id]?.translatedFile ?: return@ReaderTranslationDialog
                     val fd = FileDialog(null as Frame?, "Save Translated Page", FileDialog.SAVE).apply {
                         file = "${manga.title.replace(Regex("[^a-zA-Z0-9_-]+"), "_")}_p${pages.indexOf(p) + 1}_en.png"
                         isVisible = true
                     }
                     val dir = fd.directory
                     val fname = fd.file
                     if (dir != null && fname != null) {
                         runCatching { src.copyTo(File(dir, fname), overwrite = true) }
                             .onSuccess { translateStatusMsg = "Saved to ${it.absolutePath}" }
                             .onFailure { translateErrorMsg = "Save failed: ${it.message}" }
                     }
                 },
                 onRemoveTranslatedPage = {
                     val p = activePage ?: return@ReaderTranslationDialog
                     val key = "${manga.id}_${currentChapter.id}_${p.id}"
                     translationService.removeCachedTranslation(key)
                     translatedResults.remove(p.id)
                     translatedColorizedFiles.remove(p.id)
                     if (displayMode == "TRANSLATED" || displayMode == "TRANSLATED_COLOR") displayMode = "ORIGINAL"
                     translateStatusMsg = "Removed cached translation for this page."
                 },
                 onExportTranslatedCbz = { includeColors ->
                     val safeTitle = manga.title.replace(Regex("[^a-zA-Z0-9._-]"), "_")
                     val chSlug = currentChapter.name.replace(Regex("[^a-zA-Z0-9._-]"), "_").take(36)
                     val suffix = if (includeColors) "Translated_Colored" else "Translated"
                     val dialog = FileDialog(null as Frame?, "Export $suffix Chapter as CBZ", FileDialog.SAVE).apply {
                         file = "${safeTitle}_${chSlug}_$suffix.cbz"
                     }
                     dialog.isVisible = true
                     val d = dialog.directory; val f = dialog.file
                     if (d != null && f != null) {
                         val target = if (f.endsWith(".cbz", ignoreCase = true)) File(d, f) else File(d, "$f.cbz")
                         scope.launch {
                             translateErrorMsg = null
                             translateStatusMsg = "Exporting $suffix CBZ..."
                             translationService.exportProcessedChapterAsCbz(
                                 mangaTitle = manga.title,
                                 chapterTitle = currentChapter.name,
                                 chapterNumber = currentChapter.number,
                                 sourceName = source.title,
                                 pages = pages.map { p -> pageCacheKey(p) to suspend { loadPageBytesForColorization(p) } },
                                 targetCbzFile = target,
                                 modeLabel = if (includeColors) "Translated + Colorized" else "Translated",
                                 expectedTargetLanguage = appSettings.translationTargetLanguage
                             ) { pageKey ->
                                 val pg = pages.find { pageCacheKey(it) == pageKey }
                                 if (includeColors && pg != null) {
                                     translatedColorizedFiles[pg.id]?.takeIf { it.exists() }
                                         ?: (if (translatedResults[pg.id] != null) ensureTranslatedColorizedForPage(pg, force = false).getOrNull() else null)
                                         ?: colorizedFiles[pg.id]?.takeIf { it.exists() }
                                         ?: translatedResults[pg.id]?.translatedFile
                                 } else {
                                     pg?.let { translatedResults[it.id]?.translatedFile }
                                         ?: translationService.getCachedResult(pageKey, appSettings.translationTargetLanguage)?.translatedFile
                                 }
                             }.onSuccess { (outCbz, processedCnt) ->
                                 translateStatusMsg = "Exported ${outCbz.name} ($processedCnt/${pages.size} processed pages)."
                             }.onFailure { err ->
                                 translateErrorMsg = "CBZ export failed: ${err.message ?: err.javaClass.simpleName}"
                             }
                         }
                     }
                 },
                 selectedDisplayMode = displayMode,
                 onSelectDisplayMode = { mode ->
                     applyDesktopDisplayMode(mode, activePage)
                 },
                 onDismiss = { showTranslationDialog = false }
             )
         }

         if (showColorizationDialog && colorizationService != null) {
             val activePage = pages.getOrNull(
                 when (readerMode) {
                     ReaderMode.WEBTOON -> webtoonCurrentIndex
                     ReaderMode.HORIZONTAL_STRIP -> horizontalCurrentIndex
                     else -> currentPageIndex
                 }
             )
             LaunchedEffect(activePage?.id) {
                 val p = activePage ?: return@LaunchedEffect
                 if (resolvedOriginalImageByPage[p.id] == null && !p.url.startsWith("file:", ignoreCase = true)) {
                     val resolved = runCatching {
                         withContext(Dispatchers.IO) { service.resolvePageImageUrl(source, p) }
                     }.getOrNull()
                     if (!resolved.isNullOrBlank()) {
                         resolvedOriginalImageByPage[p.id] = resolved
                     }
                 }
             }
             val cachedVariants = remember(activePage?.id, cachedVariantsTick, colorizedFiles[activePage?.id], colorizationSettings) {
                 activePage?.let { colorizationService.listCachedVariantsForPage(pageCacheKey(it)) }.orEmpty()
             }
             val isTranslatedDialogVariant = (displayMode == "TRANSLATED" || displayMode == "TRANSLATED_COLOR") &&
                 activePage?.let { translatedResults[it.id] != null } == true
             ReaderColorizationDialog(
                 colorizationService = colorizationService,
                 appSettings = appSettings,
                 onSettingsChanged = onSettingsChanged,
                 detectedContentPreset = detectedContentPreset,
                 cachedVariants = cachedVariants,
                 originalImageData = if (isTranslatedDialogVariant) {
                     translatedResults[activePage!!.id]!!.translatedFile
                 } else {
                     activePage?.let { resolvedOriginalImageByPage[it.id] ?: it.url }
                 },
                 originalRefererUrl = runCatching { service.getSourceBaseUrl(source) }.getOrDefault(manga.publicUrl),
                 colorizedImageFile = activePage?.let {
                     if (isTranslatedDialogVariant) translatedColorizedFiles[it.id]
                     else colorizedFiles[it.id]
                 },
                 isColorizingPage = isColorizingPage,
                 colorizedDisplayEnabled = colorizedDisplayEnabled,
                 onSetColorizedDisplayEnabled = { enabled ->
                     applyDesktopDisplayMode(
                         if (enabled) (if (translatedDisplayEnabled) "TRANSLATED_COLOR" else "ORIGINAL_COLOR")
                         else (if (translatedDisplayEnabled) "TRANSLATED" else "ORIGINAL"),
                         activePage
                     )
                 },
                 chapterProgress = activeChapterColorProgress,
                 cbzExportProgress = activeCbzExportProgress,
                 colorizeStatusMsg = colorizeStatusMsg,
                 selectedDisplayMode = displayMode,
                 hasTranslatedPage = activePage?.let { translatedResults[it.id] != null } == true,
                 onSelectDisplayMode = { mode ->
                     applyDesktopDisplayMode(mode, activePage)
                 },
                 onColorizeCurrentPage = {
                     val p = activePage ?: return@ReaderColorizationDialog
                     scope.launch {
                         isColorizingPage = true
                         colorizeStatusMsg = null
                         val isTr = (displayMode == "TRANSLATED" || displayMode == "TRANSLATED_COLOR") && translatedResults[p.id] != null
                         if (isTr && translationService != null) {
                             ensureTranslatedColorizedForPage(p, force = true)
                                 .onSuccess { finalFile ->
                                     colorizedDisplayEnabled = true
                                     translatedDisplayEnabled = true
                                     displayMode = "TRANSLATED_COLOR"
                                     translatedColorizedFiles[p.id] = finalFile
                                     cachedVariantsTick++
                                     colorizeStatusMsg = "Translated + Color ready."
                                 }.onFailure { err ->
                                     colorizeStatusMsg = "Colorize failed: ${err.message?.takeIf { it.isNotBlank() } ?: err.javaClass.simpleName}"
                                 }
                         } else {
                             runCatching { loadPageBytesForColorization(p) }
                                 .mapCatching { bytes ->
                                     val idx = pages.indexOfFirst { it.id == p.id }
                                     colorizationService.colorizePage(
                                         pageKey = pageCacheKey(p),
                                         imageBytes = bytes,
                                         settings = colorizationSettings,
                                         forceReprocess = true,
                                         chapterId = currentChapter.id,
                                         pageIndex = idx,
                                         sourceVariant = ColorizationService.SOURCE_ORIGINAL
                                     ).getOrThrow()
                                 }
                                 .onSuccess { res ->
                                     colorizedDisplayEnabled = true
                                     translatedDisplayEnabled = false
                                     displayMode = "ORIGINAL_COLOR"
                                     colorizedFiles[p.id] = res.outputFile
                                     cachedVariantsTick++
                                 }
                                 .onFailure { err ->
                                     colorizeStatusMsg = "Colorize failed: ${err.message?.takeIf { it.isNotBlank() } ?: err.javaClass.simpleName}"
                                 }
                         }
                         isColorizingPage = false
                     }
                 },
                 onColorizeChapter = {
                     val forTranslated = displayMode == "TRANSLATED" || displayMode == "TRANSLATED_COLOR"
                     colorizedDisplayEnabled = true
                     colorizeStatusMsg = null
                     if (forTranslated && translationService != null) {
                         displayMode = "TRANSLATED_COLOR"
                         translatedDisplayEnabled = true
                         scope.launch {
                             pages.forEachIndexed { idx, p ->
                                 if (translatedResults[p.id] != null) {
                                     ensureTranslatedColorizedForPage(p, force = false)
                                         .onSuccess { f ->
                                             translatedColorizedFiles[p.id] = f
                                             cachedVariantsTick++
                                         }
                                 } else {
                                     runCatching {
                                         val bytes = loadPageBytesForColorization(p)
                                         colorizationService.colorizePage(
                                             pageKey = pageCacheKey(p),
                                             imageBytes = bytes,
                                             settings = colorizationSettings,
                                             chapterId = currentChapter.id,
                                             pageIndex = idx,
                                             sourceVariant = ColorizationService.SOURCE_ORIGINAL
                                         ).getOrThrow()
                                     }.onSuccess { res ->
                                         colorizedFiles[p.id] = res.outputFile
                                         cachedVariantsTick++
                                     }
                                 }
                             }
                         }
                     } else {
                         colorizationService.startChapterColorization(
                             chapterId = currentChapter.id,
                             pages = pages.map { p -> pageCacheKey(p) to suspend { loadPageBytesForColorization(p) } },
                             settings = colorizationSettings,
                             onPageReady = { key, file ->
                                 pages.find { pageCacheKey(it) == key }?.let {
                                     colorizedFiles[it.id] = file
                                     cachedVariantsTick++
                                 }
                             }
                         )
                     }
                 },
                 onCancelChapter = { colorizationService.cancelChapterColorization(currentChapter.id) },
                 onSaveColorizedPage = {
                     val p = activePage ?: return@ReaderColorizationDialog
                     val srcFile = (if (displayMode == "TRANSLATED_COLOR") translatedColorizedFiles[p.id] else null)
                         ?: colorizedFiles[p.id]
                         ?: colorizationService.listCachedVariantsForPage(pageCacheKey(p)).firstOrNull()?.file
                         ?: return@ReaderColorizationDialog
                     val safeTitle = manga.title.replace(Regex("[^a-zA-Z0-9._-]"), "_")
                     val dialog = FileDialog(null as Frame?, "Download Colorized Page (PNG or JPG)", FileDialog.SAVE).apply {
                         file = "${safeTitle}_p${currentPageIndex + 1}_colorized.png"
                     }
                     dialog.isVisible = true
                     val d = dialog.directory; val f = dialog.file
                     if (d != null && f != null) {
                         val target = if (f.contains(".")) File(d, f) else File(d, "$f.png")
                         runCatching { colorizationService.saveImageFileAs(srcFile, target) }
                             .onFailure { err ->
                                 colorizeStatusMsg = "Save failed: ${err.message?.takeIf { it.isNotBlank() } ?: err.javaClass.simpleName}"
                             }
                     }
                 },
                 onRemoveColorizedPage = {
                     val p = activePage ?: return@ReaderColorizationDialog
                     colorizationService.removeCachedColorizedPage(pageCacheKey(p), colorizationSettings)
                     colorizedFiles.remove(p.id)
                     cachedVariantsTick++
                 },
                 onExportColorizedCbz = { colorizeMissing ->
                     val safeTitle = manga.title.replace(Regex("[^a-zA-Z0-9._-]"), "_")
                     val chSlug = currentChapter.name.replace(Regex("[^a-zA-Z0-9._-]"), "_").take(36)
                     val dialog = FileDialog(null as Frame?, "Export Colorized Chapter as CBZ", FileDialog.SAVE).apply {
                         file = "${safeTitle}_${chSlug}_Colorized.cbz"
                     }
                     dialog.isVisible = true
                     val d = dialog.directory; val f = dialog.file
                     if (d != null && f != null) {
                         val target = if (f.endsWith(".cbz", ignoreCase = true)) File(d, f) else File(d, "$f.cbz")
                         colorizationService.exportColorizedChapterAsCbz(
                             chapterId = currentChapter.id,
                             mangaTitle = manga.title,
                             chapterTitle = currentChapter.name,
                             chapterNumber = currentChapter.number,
                             sourceName = source.title,
                             pages = pages.map { p -> pageCacheKey(p) to suspend { loadPageBytesForColorization(p) } },
                             settings = colorizationSettings,
                             targetCbzFile = target,
                             colorizeMissingPages = colorizeMissing,
                             onPageColorized = { key, file ->
                                 pages.find { pageCacheKey(it) == key }?.let {
                                     colorizedFiles[it.id] = file
                                     cachedVariantsTick++
                                 }
                             }
                         )
                     }
                 },
                 onCancelCbzExport = { colorizationService.cancelChapterCbzExport(currentChapter.id) },
                 onUseMangaCover = manga.coverUrl?.takeIf { it.isNotBlank() }?.let { coverUrl ->
                     {
                         scope.launch {
                             runCatching {
                                 val refDir = File(System.getProperty("user.home"), ".kotatsu-desktop.fork/colorization_cache/ref_covers").apply { mkdirs() }
                                 val refFile = File(refDir, "cover_${manga.id}.img")
                                 withContext(Dispatchers.IO) {
                                     if (!refFile.exists() || refFile.length() == 0L) {
                                         val referer = runCatching { service.getSourceBaseUrl(source) }.getOrDefault(manga.publicUrl)
                                         val req = okhttp3.Request.Builder().url(coverUrl).header("Referer", referer).build()
                                         service.httpClient.newCall(req).execute().use { resp ->
                                             if (!resp.isSuccessful) error("HTTP ${resp.code}")
                                             refFile.writeBytes(resp.body.bytes())
                                         }
                                     }
                                 }
                                 onSettingsChanged(appSettings.copy(colorizationReferencePath = refFile.absolutePath))
                                 colorizeStatusMsg = "Loaded manga cover as color reference"
                             }.onFailure { err ->
                                 colorizeStatusMsg = "Cover download failed: ${err.message ?: err.javaClass.simpleName}"
                             }
                         }
                     }
                 },
                 onDismiss = { showColorizationDialog = false }
             )
         }

         if (showEnhancementDialog && enhancementService != null) {
             val activePage = pages.getOrNull(
                 when (readerMode) {
                     ReaderMode.WEBTOON -> webtoonCurrentIndex
                     ReaderMode.HORIZONTAL_STRIP -> horizontalCurrentIndex
                     else -> currentPageIndex
                 }
             )
             LaunchedEffect(activePage?.id) {
                 val p = activePage ?: return@LaunchedEffect
                 if (resolvedOriginalImageByPage[p.id] == null && !p.url.startsWith("file:", ignoreCase = true)) {
                     val resolved = runCatching {
                         withContext(Dispatchers.IO) { service.resolvePageImageUrl(source, p) }
                     }.getOrNull()
                     if (!resolved.isNullOrBlank()) {
                         resolvedOriginalImageByPage[p.id] = resolved
                     }
                 }
             }
             ReaderEnhancementDialog(
                 enhancementService = enhancementService,
                 appSettings = appSettings,
                 onSettingsChanged = onSettingsChanged,
                 originalImageData = activePage?.let { resolvedOriginalImageByPage[it.id] ?: it.url },
                 originalRefererUrl = runCatching { service.getSourceBaseUrl(source) }.getOrDefault(manga.publicUrl),
                 enhancedImageFile = activePage?.let { enhancedFiles[it.id] },
                 lastResult = lastEnhancementResult,
                 isEnhancing = isEnhancingPage,
                 enhancedDisplayEnabled = enhancedDisplayEnabled,
                 enhanceStatusMsg = enhanceStatusMsg,
                 onToggleEnhancedDisplay = { enhancedDisplayEnabled = it },
                 onEnhanceCurrentPage = {
                     val p = activePage ?: return@ReaderEnhancementDialog
                     scope.launch {
                         isEnhancingPage = true
                         enhanceStatusMsg = null
                         runCatching { loadPageBytesForColorization(p) }
                             .mapCatching { bytes ->
                                 val modelReady = enhancementService.modelManager.isModelReady(appSettings.enhancementModelId)
                                 val activeModelId = if (modelReady) appSettings.enhancementModelId else null
                                 if (activeModelId == null && !appSettings.enhancementDescreenEnabled) {
                                     error("Download an AI upscaling model or enable Halftone Descreening first.")
                                 }
                                 enhancementService.enhancePage(
                                     pageKey = pageCacheKey(p),
                                     imageBytes = bytes,
                                     modelId = activeModelId,
                                     descreen = appSettings.enhancementDescreenEnabled,
                                     cpuThreads = appSettings.colorizationCpuThreads,
                                     preferDirectMl = appSettings.colorizationPreferGpu
                                 ).getOrThrow()
                             }
                             .onSuccess { res ->
                                 enhancedDisplayEnabled = true
                                 enhancedFiles[p.id] = res.outputFile
                                 lastEnhancementResult = res
                                 if (!appSettings.enhancementUpscaleEnabled) {
                                     onSettingsChanged(appSettings.copy(enhancementUpscaleEnabled = true))
                                 }
                             }
                             .onFailure { err ->
                                 enhanceStatusMsg = "Enhance failed: ${err.message?.takeIf { it.isNotBlank() } ?: err.javaClass.simpleName}"
                             }
                         isEnhancingPage = false
                     }
                 },
                 onSaveEnhancedPage = {
                     val p = activePage ?: return@ReaderEnhancementDialog
                     val srcFile = enhancedFiles[p.id] ?: return@ReaderEnhancementDialog
                     val safeTitle = manga.title.replace(Regex("[^a-zA-Z0-9._-]"), "_")
                     val dialog = FileDialog(null as Frame?, "Download Enhanced Page (PNG)", FileDialog.SAVE).apply {
                         file = "${safeTitle}_p${activeAnchorIndex + 1}_enhanced.png"
                     }
                     dialog.isVisible = true
                     val d = dialog.directory; val f = dialog.file
                     if (d != null && f != null) {
                         val target = if (f.contains(".")) File(d, f) else File(d, "$f.png")
                         scope.launch {
                             runCatching {
                                 withContext(Dispatchers.IO) {
                                     target.parentFile?.mkdirs()
                                     srcFile.copyTo(target, overwrite = true)
                                 }
                             }.onFailure { err ->
                                 enhanceStatusMsg = "Save failed: ${err.message}"
                             }
                         }
                     }
                 },
                 onClearEnhancedPage = {
                     val p = activePage ?: return@ReaderEnhancementDialog
                     val removedFile = enhancedFiles.remove(p.id)
                     removedFile?.delete()
                 },
                 onDismiss = {
                     showEnhancementDialog = false
                     hudInteractionTick++
                 }
             )
         }

         if (showPanelOnboardingDialog) {
             AlertDialog(
                 onDismissRequest = {
                     showPanelOnboardingDialog = false
                     onSettingsChanged(appSettings.copy(panelOnboardingSeen = true))
                 },
                 title = { Text("What is Panel View?", fontWeight = FontWeight.Bold) },
                 text = {
                     Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                         Text(
                             "Panel View reads manga one panel at a time instead of showing the full page at once.",
                             style = MaterialTheme.typography.bodyMedium
                         )
                         Text(
                             "• Automatically detects panels and orders them for Manga (Right-to-Left) or Comics (Left-to-Right).\n" +
                                 "• Use Arrow keys, Space, or the Panel bar to step panel by panel and auto-advance pages.\n" +
                                 "• Use 'Overlay' and 'Edit' in the Panel bar to inspect or adjust panel boundaries.\n" +
                                 "• Panel View is optional — for vertical Webtoons/Manhwa, continuous vertical scroll is recommended.",
                             style = MaterialTheme.typography.bodySmall,
                             color = MaterialTheme.colorScheme.onSurfaceVariant
                         )
                     }
                 },
                 confirmButton = {
                     Button(onClick = {
                         showPanelOnboardingDialog = false
                         onSettingsChanged(appSettings.copy(panelOnboardingSeen = true))
                     }) { Text("Got it") }
                 }
             )
         }

         if (!showControls && appSettings.showCornerPageCounter && pages.isNotEmpty()) {
             val currentPagePanels = panelCache[currentPageIndex]?.second.orEmpty()
             val panelSuffix = if (isPanelModeActive && readerMode == ReaderMode.SINGLE && currentPagePanels.isNotEmpty()) {
                 " • Panel ${(activePanelIndex + 1).coerceIn(1, currentPagePanels.size)}/${currentPagePanels.size}"
             } else ""

             Surface(
                 color = Color(0x99161616),
                 shape = RoundedCornerShape(12.dp),
                 modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp)
             ) {
                 Text(
                     text = "${activeAnchorIndex + 1} / ${pages.size}$panelSuffix",
                     style = MaterialTheme.typography.labelMedium,
                     color = Color.White,
                     modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                 )
             }
         }

        if (autoScrollEnabled) {
            val isContinuous = readerMode == ReaderMode.WEBTOON || readerMode == ReaderMode.HORIZONTAL_STRIP
            Surface(
                color = Color(0xCC161616),
                shape = RoundedCornerShape(20.dp),
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(start = 16.dp, bottom = if (showControls) 72.dp else 16.dp)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        text = if (isContinuous) "Scroll" else "Swipe",
                        style = MaterialTheme.typography.labelSmall,
                        color = Color(0xFF9FB8FF)
                    )
                    IconButton(
                        onClick = {
                            if (isContinuous) {
                                val next = (autoScrollSpeed - 0.875f).coerceAtLeast(1.0f)
                                autoScrollSpeed = next
                                onSettingsChanged(appSettings.copy(readerAutoScrollSpeed = next))
                            } else {
                                val next = (autoSwipeIntervalSec + 2.0f).coerceAtMost(30.0f)
                                autoSwipeIntervalSec = next
                                onSettingsChanged(appSettings.copy(readerAutoSwipeIntervalSec = next))
                            }
                        },
                        modifier = Modifier.size(28.dp)
                    ) {
                        Icon(Icons.Rounded.Remove, contentDescription = "Slower", tint = Color.White, modifier = Modifier.size(16.dp))
                    }
                    Text(
                        text = if (isContinuous) com.margacis2.kotatsu.companion.core.ReaderAutomationHelper.formatSpeedMultiplier(autoScrollSpeed)
                        else "${autoSwipeIntervalSec.toInt()}s",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        color = Color.White
                    )
                    IconButton(
                        onClick = {
                            if (isContinuous) {
                                val next = (autoScrollSpeed + 0.875f).coerceAtMost(14.0f)
                                autoScrollSpeed = next
                                onSettingsChanged(appSettings.copy(readerAutoScrollSpeed = next))
                            } else {
                                val next = (autoSwipeIntervalSec - 2.0f).coerceAtLeast(2.0f)
                                autoSwipeIntervalSec = next
                                onSettingsChanged(appSettings.copy(readerAutoSwipeIntervalSec = next))
                            }
                        },
                        modifier = Modifier.size(28.dp)
                    ) {
                        Icon(Icons.Rounded.Add, contentDescription = "Faster", tint = Color.White, modifier = Modifier.size(16.dp))
                    }
                    IconButton(
                        onClick = { autoPlayPaused = !autoPlayPaused },
                        modifier = Modifier.size(28.dp)
                    ) {
                        Icon(
                            if (autoPlayPaused) Icons.Rounded.PlayArrow else Icons.Rounded.Pause,
                            contentDescription = if (autoPlayPaused) "Resume" else "Pause",
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                    IconButton(
                        onClick = {
                            autoScrollEnabled = false
                            autoPlayPaused = false
                        },
                        modifier = Modifier.size(28.dp)
                    ) {
                        Icon(Icons.Rounded.Stop, contentDescription = "Stop automation", tint = Color(0xFFFF8A80), modifier = Modifier.size(16.dp))
                    }
                }
            }
        }

        if (showReaderOptionsSheet) {

            ReaderOptionsSheetDialog(
                readerMode = readerMode,
                isRightToLeft = isRightToLeft,
                webtoonWidthPercent = webtoonWidthPercent,
                autoScrollEnabled = autoScrollEnabled,
                autoPlayPaused = autoPlayPaused,
                autoScrollSpeed = autoScrollSpeed,
                autoSwipeIntervalSec = autoSwipeIntervalSec,
                autoBoundaryDelaySec = autoBoundaryDelaySec,
                autoNextChapter = appSettings.readerAutoNextChapter,
                autoResumeOnFocus = appSettings.readerAutoResumeOnFocus,
                spreadStandaloneCover = appSettings.spreadStandaloneCover,
                splitWidePages = appSettings.splitWidePages,
                autoCropBorders = appSettings.autoCropBorders,
                magnifyingGlassEnabled = appSettings.magnifyingGlassEnabled,
                onSelectMode = { newMode, rtl ->
                    userManuallyChangedModeInSession = true
                    isAutoDetectedWebtoon = false
                    readerMode = newMode
                    isRightToLeft = rtl
                    updateZoom(1f)
                    val curBranch = userStore.getPerMangaReaderSettings(manga.id)?.selectedBranch
                    val updatedPrefs = PerMangaReaderSettings(
                        readerModeName = newMode.name,
                        isRightToLeft = rtl,
                        webtoonWidthPercent = webtoonWidthPercent,
                        isReaderModeExplicitlySet = true,
                        selectedBranch = curBranch
                    )
                    userStore.savePerMangaReaderSettings(manga.id, updatedPrefs)
                    deferredModeScopePrompt = updatedPrefs
                },
                onWebtoonWidthChange = { newPercent ->
                    webtoonWidthPercent = newPercent
                    val curBranch = userStore.getPerMangaReaderSettings(manga.id)?.selectedBranch
                    val updatedPrefs = PerMangaReaderSettings(
                        readerModeName = readerMode.name,
                        isRightToLeft = isRightToLeft,
                        webtoonWidthPercent = newPercent,
                        isReaderModeExplicitlySet = userManuallyChangedModeInSession || (savedMangaReaderPrefs?.isReaderModeExplicitlySet == true),
                        selectedBranch = curBranch
                    )
                    userStore.savePerMangaReaderSettings(manga.id, updatedPrefs)
                },
                onToggleAutoScroll = {
                    autoScrollEnabled = !autoScrollEnabled
                    autoPlayPaused = false
                },
                onToggleAutoPause = {
                    autoPlayPaused = !autoPlayPaused
                },
                onAutoScrollSpeedChange = { speed ->
                    autoScrollSpeed = speed
                    onSettingsChanged(appSettings.copy(readerAutoScrollSpeed = speed))
                },
                onAutoSwipeIntervalChange = { sec ->
                    autoSwipeIntervalSec = sec
                    onSettingsChanged(appSettings.copy(readerAutoSwipeIntervalSec = sec))
                },
                onAutoBoundaryDelayChange = { sec ->
                    autoBoundaryDelaySec = sec
                    onSettingsChanged(appSettings.copy(readerAutoBoundaryDelaySec = sec))
                },
                onToggleAutoNextChapter = {
                    onSettingsChanged(appSettings.copy(readerAutoNextChapter = !appSettings.readerAutoNextChapter))
                },
                onToggleAutoResumeOnFocus = {
                    onSettingsChanged(appSettings.copy(readerAutoResumeOnFocus = !appSettings.readerAutoResumeOnFocus))
                },
                onToggleSpreadStandaloneCover = {
                    onSettingsChanged(appSettings.copy(spreadStandaloneCover = !appSettings.spreadStandaloneCover))
                },
                onToggleSplitWidePages = {
                    onSettingsChanged(appSettings.copy(splitWidePages = !appSettings.splitWidePages))
                },
                onToggleAutoCropBorders = {
                    onSettingsChanged(appSettings.copy(autoCropBorders = !appSettings.autoCropBorders))
                },
                onToggleMagnifyingGlass = {
                    onSettingsChanged(appSettings.copy(magnifyingGlassEnabled = !appSettings.magnifyingGlassEnabled))
                },
                onOpenChapterDetails = {
                    showChapterDetailsDialog = true
                },
                onSaveCurrentPage = {
                    val activePage = pages.getOrNull(activeAnchorIndex)
                    if (activePage != null) {
                        scope.launch {
                            runCatching {
                                val resolved = service.resolvePageImageUrl(source, activePage)
                                val outDir = File(downloadManager.defaultDownloadsDir, "saved_pages").apply { mkdirs() }
                                val outFile = File(outDir, "${manga.title.replace(Regex("[^a-zA-Z0-9._-]"), "_")}_p${activeAnchorIndex + 1}.jpg")
                                val req = okhttp3.Request.Builder()
                                    .url(resolved)
                                    .header("Referer", manga.publicUrl)
                                    .build()
                                service.httpClient.newCall(req).execute().use { resp ->
                                    resp.body?.bytes()?.let { outFile.writeBytes(it) }
                                }

                            }.onFailure {
                                if (it is kotlinx.coroutines.CancellationException) {
                                    ensureActive()
                                }
                            }
                        }
                    }
                },
                onOpenColorCorrection = {
                    showColorCorrectionDialog = true
                },
                onOpenAppSettings = {
                    onOpenSettings()
                },
                onDismiss = {
                    showReaderOptionsSheet = false
                    deferredModeScopePrompt?.let {
                        pendingReaderScopePrompt = it
                        deferredModeScopePrompt = null
                    }
                    hudInteractionTick++
                }

            )


        }

        if (showPanelModelDownloadDialog) {
            var chosenVariant by remember {
                mutableStateOf(
                    runCatching { PanelModelVariant.valueOf(appSettings.selectedPanelModel) }
                        .getOrDefault(PanelModelVariant.FAST_10MB)
                )
            }
            val activeStatus = modelStatuses[chosenVariant] ?: ModelDownloadStatus.NotInstalled
            val isDownloading = activeStatus is ModelDownloadStatus.Downloading

            AlertDialog(
                onDismissRequest = { if (!isDownloading) showPanelModelDownloadDialog = false },
                title = { Text("Download Panel Detection AI", fontWeight = FontWeight.Bold) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            "Choose an AI model to detect manga panels on your device. You can switch or delete models anytime in Settings → Reader.",
                            style = MaterialTheme.typography.bodySmall
                        )
                        PanelModelVariant.entries.forEach { variant ->
                            val status = modelStatuses[variant]
                            val isSelected = chosenVariant == variant
                            Card(
                                onClick = { if (!isDownloading) chosenVariant = variant },
                                colors = CardDefaults.cardColors(
                                    containerColor = if (isSelected) MaterialTheme.colorScheme.primaryContainer
                                    else MaterialTheme.colorScheme.surfaceContainerHigh
                                ),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier.padding(12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    RadioButton(
                                        selected = isSelected,
                                        onClick = { if (!isDownloading) chosenVariant = variant }
                                    )
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = "${variant.displayName} (${variant.sizeLabel})",
                                            fontWeight = FontWeight.Bold,
                                            style = MaterialTheme.typography.bodyMedium
                                        )
                                        Text(
                                            text = variant.description,
                                            style = MaterialTheme.typography.bodySmall
                                        )
                                        if (status is ModelDownloadStatus.Installed) {
                                            Text(
                                                text = "Already downloaded",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.primary
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        if (activeStatus is ModelDownloadStatus.Downloading) {
                            LinearProgressIndicator(
                                progress = { activeStatus.progress },
                                modifier = Modifier.fillMaxWidth()
                            )
                            Text(
                                text = "Downloading ${chosenVariant.displayName}: ${(activeStatus.progress * 100).toInt()}%",
                                style = MaterialTheme.typography.labelSmall
                            )
                        } else if (activeStatus is ModelDownloadStatus.Error) {
                            Text(
                                text = activeStatus.message,
                                color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                },
                confirmButton = {
                    Button(
                        enabled = !isDownloading,
                        onClick = {
                            onSettingsChanged(appSettings.copy(selectedPanelModel = chosenVariant.id))
                            if (panelModelManager.isInstalled(chosenVariant)) {
                                isPanelModeActive = true
                                showPanelModelDownloadDialog = false
                            } else {
                                scope.launch {
                                    panelModelManager.downloadModel(chosenVariant)
                                    if (panelModelManager.isInstalled(chosenVariant)) {
                                        isPanelModeActive = true
                                        showPanelModelDownloadDialog = false
                                    }
                                }
                            }
                        }
                    ) {
                        Text(
                            if (panelModelManager.isInstalled(chosenVariant)) "Enable"
                            else "Download (${chosenVariant.sizeLabel})"
                        )
                    }
                },
                dismissButton = {
                    TextButton(
                        enabled = !isDownloading,
                        onClick = { showPanelModelDownloadDialog = false }
                    ) {
                        Text("Cancel")
                    }
                }
            )
        }


        if (showColorCorrectionDialog) {
            ColorCorrectionDialog(
                appSettings = appSettings,
                onSettingsChanged = onSettingsChanged,
                onDismiss = {
                    showColorCorrectionDialog = false
                    hudInteractionTick++
                }
            )
        }

        if (showChapterDetailsDialog) {
            ChapterDetailsDialog(
                manga = manga,
                chapter = currentChapter,
                source = source,
                chapterIndex = effectiveChapterIndex,
                totalChapters = effectiveChapters.size,
                currentPage = (activeAnchorIndex + 1).coerceAtLeast(1),
                totalPages = pages.size,
                isOffline = pages.firstOrNull()?.url?.startsWith("file:", ignoreCase = true) == true,
                onDismiss = {
                    showChapterDetailsDialog = false
                    hudInteractionTick++
                }
            )
        }
         if (showChapterListDialog) {
             val chapterDialogListState = rememberLazyListState(
                 initialFirstVisibleItemIndex = (effectiveChapterIndex - 2).coerceAtLeast(0)
             )
             AlertDialog(
                 onDismissRequest = {
                     showChapterListDialog = false
                     hudInteractionTick++
                 },
                 title = {
                     Column {
                         Text("Chapters", fontWeight = FontWeight.Bold)
                         Text(
                             text = "${effectiveChapters.size} chapters" + (savedBranch?.let { " • $it" } ?: ""),
                             style = MaterialTheme.typography.labelMedium,
                             color = MaterialTheme.colorScheme.secondary
                         )
                     }
                 },
                 text = {
                     Box(modifier = Modifier.fillMaxWidth().heightIn(max = 380.dp)) {
                         LazyColumn(
                             state = chapterDialogListState,
                             verticalArrangement = Arrangement.spacedBy(6.dp),
                             modifier = Modifier.fillMaxWidth().padding(end = 12.dp)
                         ) {
                             items(effectiveChapters.size) { idx ->
                                 val ch = effectiveChapters[idx]
                                 val isCurrent = ch.id == currentChapter.id
                                 Card(
                                     colors = CardDefaults.cardColors(
                                         containerColor = if (isCurrent) MaterialTheme.colorScheme.primaryContainer
                                         else MaterialTheme.colorScheme.surfaceContainerHigh
                                     ),
                                     modifier = Modifier.fillMaxWidth().clickable {
                                         showChapterListDialog = false
                                         hudInteractionTick++
                                         if (!isCurrent) {
                                             selectEffectiveChapter(idx)
                                         }
                                     }
                                 ) {
                                     Row(
                                         modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                         verticalAlignment = Alignment.CenterVertically,
                                         horizontalArrangement = Arrangement.spacedBy(8.dp)
                                     ) {
                                         Text(
                                             text = ch.title ?: "Chapter ${ch.number}",
                                             style = MaterialTheme.typography.bodyMedium,
                                             fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Normal,
                                             color = if (isCurrent) MaterialTheme.colorScheme.onPrimaryContainer
                                             else MaterialTheme.colorScheme.onSurface,
                                             maxLines = 1,
                                             overflow = TextOverflow.Ellipsis,
                                             modifier = Modifier.weight(1f)
                                         )
                                         if (isCurrent) {
                                             Text(
                                                 text = "Reading",
                                                 style = MaterialTheme.typography.labelSmall,
                                                 fontWeight = FontWeight.Bold,
                                                 color = MaterialTheme.colorScheme.primary
                                             )
                                         }
                                     }
                                 }
                             }
                         }
                         VerticalScrollbar(
                             adapter = rememberScrollbarAdapter(chapterDialogListState),
                             modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight()
                         )
                     }
                 },
                 confirmButton = {
                     TextButton(
                         onClick = {
                             showChapterListDialog = false
                             hudInteractionTick++
                         }
                     ) {
                         Text("Close")
                     }
                 }
             )
         }


         pendingReaderScopePrompt?.let { pendingPrefs ->
             val currentBranch = userStore.getPerMangaReaderSettings(manga.id)?.selectedBranch
             val prefsWithBranch = pendingPrefs.copy(selectedBranch = currentBranch)

             AlertDialog(
                 onDismissRequest = {
                     userStore.savePerMangaReaderSettings(manga.id, prefsWithBranch)
                     pendingReaderScopePrompt = null
                     hudInteractionTick++
                 },
                 title = {
                     Text("Apply Reader Settings", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                 },
                 text = {
                     Text(
                         "Would you like to remember these reader options only for \"${manga.title}\" or apply them globally as your default for all manga?"
                     )
                 },
                 confirmButton = {
                     Button(
                         onClick = {
                             userStore.savePerMangaReaderSettings(manga.id, prefsWithBranch)
                             onSettingsChanged(
                                 appSettings.copy(
                                     defaultReaderModeName = pendingPrefs.readerModeName,
                                     defaultRtl = pendingPrefs.isRightToLeft,
                                     webtoonWidthPercent = pendingPrefs.webtoonWidthPercent
                                 )
                             )
                             pendingReaderScopePrompt = null
                             hudInteractionTick++
                         }
                     ) {
                         Text("Globally (All Manga)")
                     }
                 },
                 dismissButton = {
                     OutlinedButton(
                         onClick = {
                             userStore.savePerMangaReaderSettings(manga.id, prefsWithBranch)
                             pendingReaderScopePrompt = null
                             hudInteractionTick++
                         }
                     ) {
                         Text("This Manga Only")
                     }
                 }
             )
         }


    }


}
