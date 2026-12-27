package com.kishore.kotatsu

import androidx.compose.ui.window.Tray
import androidx.compose.ui.graphics.asComposeImageBitmap
import org.koitharu.kotatsu.parsers.model.ContentRating
import coil3.disk.DiskCache
import coil3.memory.MemoryCache
import okio.Path.Companion.toOkioPath
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.HorizontalScrollbar
import androidx.compose.foundation.Image
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.scrollBy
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
import com.kishore.kotatsu.ai.colorization.ColorizationModelManager
import com.kishore.kotatsu.ai.colorization.ColorizationService
import com.kishore.kotatsu.ai.enhancement.EnhancementModelManager
import com.kishore.kotatsu.ai.enhancement.EnhancementService
import kotlinx.coroutines.Job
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


@OptIn(DirectParsersAccess::class)
private sealed interface RootScreenState {
    data object Main : RootScreenState
    data class Details(val pair: Pair<Manga, MangaParserSource>) : RootScreenState
    data class Reader(
        val pair: Pair<Manga, MangaParserSource>,
        val readerData: Triple<Manga, List<MangaChapter>, Int>,
        val initialPage: Int
    ) : RootScreenState
}

@OptIn(DirectParsersAccess::class)
@Composable
fun KotatsuApp(
    userStore: UserDataStore,
    preloadedService: MangaService = remember { MangaService() },
    appSettings: AppSettings,
    onSettingsChanged: (AppSettings) -> Unit,
    isFullscreen: Boolean = false,
    onToggleFullscreen: () -> Unit = {},
    onReadingStateChanged: (Boolean) -> Unit = {},
) {
    LaunchedEffect(
        appSettings.proxyEnabled,
        appSettings.proxyType,
        appSettings.proxyHost,
        appSettings.proxyPort,
        appSettings.mangadexClearanceCookie,
        appSettings.dohProvider,
        appSettings.flareSolverrEnabled,
        appSettings.flareSolverrUrl
    ) {
        preloadedService.applyNetworkSettings(appSettings)
    }
    val downloadManager = remember { ChapterDownloadManager(preloadedService, userStore) }
    LaunchedEffect(appSettings.customDownloadDir, appSettings.maxConcurrentDownloads) {
        downloadManager.configure(appSettings.customDownloadDir, appSettings.maxConcurrentDownloads)
    }
    LaunchedEffect(Unit) {
        downloadManager.restorePersistedQueue()
    }
    val downloadTasks by downloadManager.tasks.collectAsState()

    val panelModelManager = remember {
        PanelModelManager(File(System.getProperty("user.home"), ".kotatsu-desktop.fork"))
    }
    val colorizationService = remember {
        ColorizationService(ColorizationModelManager())
    }
    val enhancementService = remember {
        EnhancementService(EnhancementModelManager())
    }

    TrackTextInputFocusHost {
    val isTextInputFocused = LocalIsTextInputFocused.current
    val backGuard = remember { DesktopNavigationBackGuard() }
    val appFocusRequester = remember { FocusRequester() }
    val tabBackStack = remember { mutableStateListOf<AppTab>() }
    var activeSettingsSubScreen by remember { mutableStateOf<SettingsSubScreen?>(null) }

    var activeTab by remember {
        mutableStateOf(
            runCatching { AppTab.valueOf(appSettings.lastActiveTab) }.getOrDefault(AppTab.HOME)
        )
    }
    LaunchedEffect(activeTab) {
        if (appSettings.lastActiveTab != activeTab.name) {
            onSettingsChanged(appSettings.copy(lastActiveTab = activeTab.name))
        }
    }
    fun navigateToTab(targetTab: AppTab, recordHistory: Boolean = true) {
        if (targetTab == activeTab) return
        if (recordHistory) {
            tabBackStack.add(activeTab)
            if (tabBackStack.size > 30) tabBackStack.removeAt(0)
        }
        if (targetTab != AppTab.SETTINGS) {
            activeSettingsSubScreen = null
        }
        activeTab = targetTab
    }
    var favoritesList by remember { mutableStateOf(userStore.getFavorites()) }
    var historyList by remember { mutableStateOf(userStore.getHistory()) }
    var bookmarksList by remember { mutableStateOf(userStore.getBookmarks()) }
    val lanSyncServer = remember {
        LocalLanSyncServer(userStore) {
            favoritesList = userStore.getFavorites()
            historyList = userStore.getHistory()
            bookmarksList = userStore.getBookmarks()
        }
    }
    val companionServer = remember {
        WindowsCompanionServer(userStore, downloadManager, preloadedService) {
            favoritesList = userStore.getFavorites()
            historyList = userStore.getHistory()
            bookmarksList = userStore.getBookmarks()
        }
    }
    LaunchedEffect(appSettings.companionAutoStart) {
        if (appSettings.companionAutoStart) {
            companionServer.start(appSettings.companionPort)
        }
    }
    DisposableEffect(Unit) {
        onDispose {
            companionServer.stop()
        }
    }
    val companionState by companionServer.uiState.collectAsState()
    var showFeedbackDialog by remember { mutableStateOf(false) }
    var menuExpanded by remember { mutableStateOf(false) }

    // Global top search bar state
    var globalSearchQuery by remember { mutableStateOf("") }
    var searchExecutionTick by remember { mutableStateOf(0) }

    fun refreshUserData() {
        favoritesList = userStore.getFavorites()
        historyList = userStore.getHistory()
        bookmarksList = userStore.getBookmarks()
    }

    var updateBannerText by remember { mutableStateOf<String?>(null) }
    val appScope = rememberCoroutineScope()
    var isScanningUpdates by remember { mutableStateOf(false) }
    var updateScanStatusText by remember { mutableStateOf<String?>(null) }

    fun triggerManualUpdateScan(targets: List<SavedManga> = userStore.getWatchedTitlesForUpdateCheck(appSettings.notifyAllTitles)) {
        if (isScanningUpdates) return
        if (targets.isEmpty()) {
            updateScanStatusText = "No watched titles in Favorites or History yet."
            return
        }
        appScope.launch {
            isScanningUpdates = true
            var checked = 0
            var totalNew = 0
            updateScanStatusText = "Checking ${targets.size} title(s) for new chapters..."

            try {
                preloadedService.checkFavoritesForUpdates(targets).collect { result ->
                    checked++
                    val freshChapters = result.freshDetails.chapters.orEmpty()
                    val newlyDetected = userStore.updateCachedDetails(
                        manga = result.freshDetails,
                        source = result.source,
                        freshChapters = freshChapters,
                        isBackgroundUpdateCheck = true
                    )
                    val baseline = result.savedManga.lastCheckedChapterCount
                    val countDiff = if (baseline > 0) (freshChapters.size - baseline).coerceAtLeast(0) else 0
                    val diff = maxOf(newlyDetected, countDiff)

                    if (diff > 0) {
                        totalNew += diff
                        userStore.updateFavoriteNewChapterCount(
                            mangaId = result.savedManga.id,
                            newCount = result.savedManga.newChaptersCount + diff,
                            latestTotalChapters = freshChapters.size
                        )
                        val latestChTitle = freshChapters.lastOrNull()?.title
                            ?: freshChapters.firstOrNull()?.title.orEmpty()
                        userStore.recordUpdateFeedItem(
                            manga = result.savedManga,
                            newChaptersCount = diff,
                            latestChapterTitle = latestChTitle
                        )
                    } else if (freshChapters.isNotEmpty() && baseline == 0) {
                        userStore.updateFavoriteNewChapterCount(
                            mangaId = result.savedManga.id,
                            newCount = result.savedManga.newChaptersCount,
                            latestTotalChapters = freshChapters.size
                        )
                    }

                    refreshUserData()
                    updateScanStatusText = "Checked $checked / ${targets.size} • Found $totalNew new chapter(s)..."
                }

                onSettingsChanged(userStore.getSettings().copy(lastAutoUpdateCheckMillis = System.currentTimeMillis()))
                refreshUserData()

                val summary = if (totalNew > 0) {
                    "Done! Found $totalNew new chapter(s)."
                } else {
                    "All ${targets.size} watched titles are up to date!"
                }
                updateScanStatusText = summary
                if (totalNew > 0) {
                    updateBannerText = summary
                    if (appSettings.notifyOnNewChapters) {
                        DesktopNotifier.notifyNewChapters("New Manga Chapters Available", summary)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                updateScanStatusText = "Update check error: ${e.message}"
            } finally {
                isScanningUpdates = false
            }
        }
    }


    LaunchedEffect(
        appSettings.autoCheckUpdatesEnabled,
        appSettings.updateCheckIntervalHours,
        appSettings.notifyAllTitles,
        favoritesList,
        historyList
    ) {
        val watchedTitles = userStore.getWatchedTitlesForUpdateCheck(appSettings.notifyAllTitles)
        if (!appSettings.autoCheckUpdatesEnabled || watchedTitles.isEmpty()) return@LaunchedEffect

        val intervalMillis = appSettings.updateCheckIntervalHours.coerceAtLeast(1) * 3_600_000L
        while (true) {
            val now = System.currentTimeMillis()
            if (now - appSettings.lastAutoUpdateCheckMillis >= intervalMillis) {
                val updatedTitles = mutableListOf<String>()
                var totalNewChapters = 0

                preloadedService.checkFavoritesForUpdates(watchedTitles).collect { result ->

                val freshChapters = result.freshDetails.chapters.orEmpty()
                    val latestCount = freshChapters.size
                    val newlyDetected = userStore.updateCachedDetails(
                        manga = result.freshDetails,
                        source = result.source,
                        freshChapters = freshChapters,
                        isBackgroundUpdateCheck = true
                    )
                    val baseline = result.savedManga.lastCheckedChapterCount
                    val countDiff = if (baseline > 0) (latestCount - baseline).coerceAtLeast(0) else 0
                    val diff = maxOf(newlyDetected, countDiff)

                    if (diff > 0) {
                        val combinedUnread = result.savedManga.newChaptersCount + diff
                        userStore.updateFavoriteNewChapterCount(
                            mangaId = result.savedManga.id,
                            newCount = combinedUnread,
                            latestTotalChapters = latestCount
                        )
                        updatedTitles.add("${result.savedManga.title} (+$diff)")
                        totalNewChapters += diff
                        val latestChTitle = freshChapters.lastOrNull()?.title
                            ?: freshChapters.firstOrNull()?.title.orEmpty()
                        userStore.recordUpdateFeedItem(
                            manga = result.savedManga,
                            newChaptersCount = diff,
                            latestChapterTitle = latestChTitle
                        )
                    } else if (latestCount > 0 && baseline == 0) {
                        userStore.updateFavoriteNewChapterCount(
                            mangaId = result.savedManga.id,
                            newCount = result.savedManga.newChaptersCount,
                            latestTotalChapters = latestCount
                        )
                    }
                }

                refreshUserData()
                onSettingsChanged(userStore.getSettings().copy(lastAutoUpdateCheckMillis = System.currentTimeMillis()))

                if (totalNewChapters > 0) {
                    val summary = if (updatedTitles.size == 1) {
                        "${updatedTitles.first()} is now available!"
                    } else {
                        "$totalNewChapters new chapters across ${updatedTitles.size} manga: ${updatedTitles.take(3).joinToString(", ")}"
                    }
                    updateBannerText = summary
                    if (appSettings.notifyOnNewChapters) {
                        DesktopNotifier.notifyNewChapters("New Manga Chapters Available", summary)
                    }
                }
            }
            delay((15 * 60_000L).milliseconds)
        }
    }

    LaunchedEffect(Unit) {
        delay(2000L.milliseconds)
        userStore.runPeriodicBackupIfDue(userStore.getSettings()) { updated ->
            onSettingsChanged(updated)
        }
        val now = System.currentTimeMillis()
        if (now - userStore.getSettings().lastParserCheckMillis >= 24 * 3_600_000L) {
            ParserAutoUpdater.checkAndDownloadParserUpdate(userStore.getSettings().installedParserVersion)
                .onSuccess { res ->
                    onSettingsChanged(
                        userStore.getSettings().copy(   // read AFTER the network call finished
                            lastParserCheckMillis = now,
                            installedParserVersion = res.latestVersion
                        )
                    )
                    if (res.updated) updateBannerText = res.message
                }
        }
    }
    LaunchedEffect(
        appSettings.kotatsuSyncEnabled,
        appSettings.kotatsuSyncToken,
        appSettings.kotatsuSyncIntervalHours
    ) {
        if (!appSettings.kotatsuSyncEnabled || appSettings.kotatsuSyncToken.isBlank()) return@LaunchedEffect
        val intervalMs = appSettings.kotatsuSyncIntervalHours.coerceAtLeast(1) * 3_600_000L
        while (true) {
            val current = userStore.getSettings()
            val now = System.currentTimeMillis()
            if (now - current.lastKotatsuSyncMillis >= intervalMs) {
                KotatsuSyncClient.syncAll(
                    appSettings = current,
                    userStore = userStore,
                    onSettingsUpdated = onSettingsChanged
                ).onSuccess { refreshUserData() }
            }
            delay((15 * 60_000L).milliseconds)
        }
    }

    var lockedSource by remember { mutableStateOf<MangaParserSource?>(null) }
    var selectedMangaPair by remember { mutableStateOf<Pair<Manga, MangaParserSource>?>(null) }
    var readerState by remember { mutableStateOf<Triple<Manga, List<MangaChapter>, Int>?>(null) }
    var initialReaderPage by remember { mutableStateOf(0) }

    val currentReader = readerState
    val currentPair = selectedMangaPair
    LaunchedEffect(currentReader != null && currentPair != null) {
        onReadingStateChanged(currentReader != null && currentPair != null)
    }
    val rootScreen: RootScreenState = when {
        currentReader != null && currentPair != null -> RootScreenState.Reader(
            pair = currentPair,
            readerData = currentReader,
            initialPage = initialReaderPage
        )
        currentPair != null -> RootScreenState.Details(currentPair)
        else -> RootScreenState.Main
    }
    LaunchedEffect(rootScreen is RootScreenState.Details, rootScreen is RootScreenState.Main, activeTab, activeSettingsSubScreen) {
        if (rootScreen !is RootScreenState.Reader) {
            runCatching { appFocusRequester.requestFocus() }
        }
    }
    fun handleGlobalBackFromMain(isEscape: Boolean): Boolean {
        return when {
            showFeedbackDialog -> {
                showFeedbackDialog = false
                true
            }
            menuExpanded -> {
                menuExpanded = false
                true
            }
            activeTab == AppTab.SETTINGS && activeSettingsSubScreen != null -> {
                activeSettingsSubScreen = null
                true
            }
            !isEscape && tabBackStack.isNotEmpty() -> {
                activeTab = tabBackStack.removeAt(tabBackStack.lastIndex)
                true
            }
            else -> false
        }
    }
    AnimatedContent(
        targetState = rootScreen,
        contentKey = { state ->
            when (state) {
                is RootScreenState.Reader -> "READER"
                is RootScreenState.Details -> "DETAILS"
                RootScreenState.Main -> "MAIN"
            }
        },
        transitionSpec = {
            (fadeIn(tween(180))).togetherWith(fadeOut(tween(140)))
        },
        label = "RootScreenTransition"
    ) { screenMode ->
    when (screenMode) {
        is RootScreenState.Reader -> {
            val (manga, allChapters, chapterIndex) = screenMode.readerData
            val activeSource = screenMode.pair.second
            MangaReaderScreen(
                manga = manga,
                chapters = allChapters,
                currentChapterIndex = chapterIndex,
                initialPageIndex = screenMode.initialPage,
                appSettings = appSettings,
                isFullscreen = isFullscreen,
                userStore = userStore,
                onToggleFullscreen = onToggleFullscreen,
                onSettingsChanged = onSettingsChanged,
                onOpenSettings = {
                    backGuard.dispatchClick {
                        readerState = null
                        selectedMangaPair = null
                        activeSettingsSubScreen = null
                        navigateToTab(AppTab.SETTINGS)
                    }
                },
                source = activeSource,
                service = preloadedService,
                downloadManager = downloadManager,
                onProgressUpdated = { chapter, pageIdx ->
                    // Respect Incognito Mode: do not record history when active
                    if (!appSettings.incognitoMode) {
                        userStore.recordReadingProgress(manga, activeSource, chapter, pageIdx)
                        refreshUserData()
                    }
                },
                onSelectChapterIndex = { newIndex ->
                    initialReaderPage = 0
                    readerState = Triple(manga, allChapters, newIndex)
                },
                onBack = {
                    initialReaderPage = 0
                    readerState = null
                },
                panelModelManager = panelModelManager,
                colorizationService = colorizationService,
                enhancementService = enhancementService,
                backGuard = backGuard)
        }

        is RootScreenState.Details -> {
            val pairData = screenMode.pair
            MangaDetailsScreen(
                initialManga = pairData.first,
                source = pairData.second,
                service = preloadedService,
                userStore = userStore,
                appSettings = appSettings,
                onSettingsChanged = onSettingsChanged,
                downloadManager = downloadManager,
                companionServer = companionServer,
                onFavoriteToggled = { refreshUserData() },
                onReplaceManga = { replacementManga, replacementSource ->
                    userStore.migrateMangaSource(
                        oldMangaId = pairData.first.id,
                        newManga = replacementManga,
                        newSource = replacementSource
                    )
                    refreshUserData()
                    selectedMangaPair = replacementManga to replacementSource
                },
                onChapterClick = { loadedManga, allChapters, index, startPage ->
                    initialReaderPage = startPage
                    readerState = Triple(loadedManga, allChapters, index)
                },
                onBack = {
                    selectedMangaPair = null
                },
                backGuard = backGuard
            )
        }


        else -> {
            val isCollapsed = appSettings.sidebarCollapsed
            val sidebarWidth by animateDpAsState(
                targetValue = if (isCollapsed) 64.dp else 208.dp,
                animationSpec = tween(durationMillis = 180),
                label = "SidebarWidth"
            )
            val unreadFeedCount = remember(favoritesList, historyList) {
                userStore.getUpdateFeed().size
            }
            val activeDownloadCount = remember(downloadTasks) {
                downloadTasks.values.count {
                    it.status == DownloadTaskStatus.DOWNLOADING || it.status == DownloadTaskStatus.QUEUED
                }
            }

            fun openSavedManga(saved: SavedManga) {
                val manga = saved.toKotatsuManga()
                val src = runCatching { MangaParserSource.valueOf(saved.sourceName) }.getOrNull()
                if (manga != null && src != null) {
                    selectedMangaPair = manga to src
                }
            }

            fun continueHistoryInReader(entry: ReadingHistoryEntry) {
                val manga = entry.manga.toKotatsuManga() ?: return
                val src = runCatching { MangaParserSource.valueOf(entry.manga.sourceName) }.getOrNull() ?: return
                appScope.launch {
                    val cached = userStore.getCachedDetails(entry.manga.id)?.chapters?.mapNotNull { it.toKotatsuChapter() }.orEmpty()
                    val chapters = if (cached.isNotEmpty()) cached else {
                        runCatching { preloadedService.getMangaDetails(src, manga).chapters.orEmpty() }.getOrDefault(emptyList())
                    }
                    val chIdx = chapters.indexOfFirst { it.id == entry.lastChapterId }.coerceAtLeast(0)
                    if (chapters.isNotEmpty()) {
                        selectedMangaPair = manga to src
                        initialReaderPage = entry.lastPageIndex
                        readerState = Triple(manga, chapters, chIdx)
                    } else {
                        selectedMangaPair = manga to src
                    }
                }
            }

            fun openBookmarkInReader(bm: PageBookmark) {
                val saved = favoritesList.find { it.id == bm.mangaId }
                    ?: historyList.find { it.manga.id == bm.mangaId }?.manga
                val src = runCatching { MangaParserSource.valueOf(bm.sourceName) }.getOrNull() ?: return
                val baseManga = saved?.toKotatsuManga() ?: Manga(
                    id = bm.mangaId,
                    title = bm.mangaTitle,
                    altTitles = emptySet(),
                    url = bm.publicUrl,
                    publicUrl = bm.publicUrl,
                    rating = -1f,
                    contentRating = null,
                    coverUrl = bm.coverUrl,
                    largeCoverUrl = bm.coverUrl,
                    tags = emptySet(),
                    state = null,
                    authors = emptySet(),
                    source = src
                )
                appScope.launch {
                    val cached = userStore.getCachedDetails(bm.mangaId)?.chapters?.mapNotNull { it.toKotatsuChapter() }.orEmpty()
                    val chapters = if (cached.isNotEmpty()) cached else {
                        runCatching { preloadedService.getMangaDetails(src, baseManga).chapters.orEmpty() }.getOrDefault(emptyList())
                    }
                    val chIdx = chapters.indexOfFirst { it.id == bm.chapterId }.coerceAtLeast(0)
                    if (chapters.isNotEmpty()) {
                        selectedMangaPair = baseManga to src
                        initialReaderPage = bm.pageIndex
                        readerState = Triple(baseManga, chapters, chIdx)
                    } else {
                        selectedMangaPair = baseManga to src
                    }
                }
            }

            val searchFocusRequester = remember { FocusRequester() }
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .focusRequester(appFocusRequester)
                    .focusable()
                    .onPreviewKeyEvent { event ->
                        when {
                            event.type == KeyEventType.KeyDown && event.isCtrlPressed && event.key == Key.F -> {
                                searchFocusRequester.requestFocus()
                                true
                            }
                            else -> backGuard.handleKeyEvent(
                                event = event,
                                isTextInputFocused = isTextInputFocused,
                                onEscape = { handleGlobalBackFromMain(isEscape = true) },
                                onBack = { handleGlobalBackFromMain(isEscape = false) }
                            )
                        }
                    }
            ) {
                // Collapsible Desktop Left Sidebar (Fluent-inspired)
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.width(sidebarWidth).fillMaxHeight()
                ) {
                    Column(
                        modifier = Modifier.fillMaxSize().padding(vertical = 8.dp, horizontal = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp),
                            horizontalArrangement = if (isCollapsed) Arrangement.Center else Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (!isCollapsed) {
                                Text(
                                    "Kotatsu-Redo (Fork)",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.primary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                            }
                            IconButton(
                                modifier = Modifier.size(32.dp),
                                onClick = {
                                    onSettingsChanged(appSettings.copy(sidebarCollapsed = !isCollapsed))
                                }
                            ) {
                                Icon(
                                    if (isCollapsed) Icons.AutoMirrored.Rounded.MenuOpen else Icons.Rounded.Menu,
                                    contentDescription = "Toggle Sidebar",
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }

                        HorizontalDivider(
                            modifier = Modifier.padding(vertical = 4.dp),
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)
                        )

                        @Composable
                        fun SidebarItem(
                            tab: AppTab,
                            label: String,
                            icon: androidx.compose.ui.graphics.vector.ImageVector,
                            badgeCount: Int = 0
                        ) {
                            val selected = activeTab == tab
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = if (selected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable {
                                        refreshUserData()
                                        navigateToTab(tab)
                                    }
                            ) {
                                Row(
                                    modifier = Modifier.padding(
                                        horizontal = if (isCollapsed) 0.dp else 10.dp,
                                        vertical = 8.dp
                                    ),
                                    horizontalArrangement = if (isCollapsed) Arrangement.Center else Arrangement.spacedBy(10.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    BadgedBox(
                                        badge = {
                                            if (badgeCount > 0) {
                                                Badge { Text(if (badgeCount > 99) "99+" else "$badgeCount") }
                                            }
                                        }
                                    ) {
                                        Icon(
                                            imageVector = icon,
                                            contentDescription = label,
                                            tint = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.size(20.dp)
                                        )
                                    }
                                    if (!isCollapsed) {
                                        Text(
                                            text = label,
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                            color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f)
                                        )
                                    }
                                }
                            }
                        }

                        Column(
                            modifier = Modifier.weight(1f).verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            val activeCompanionCount = companionState.transfers.count {
                                it.state in setOf("PREPARING", "QUEUED", "TRANSFERRING")
                            }
                            SidebarItem(AppTab.HOME, "Home", Icons.Rounded.Home)
                            SidebarItem(AppTab.BROWSE, "Browse", Icons.Rounded.Explore)
                            SidebarItem(AppTab.SOURCES, "Sources", Icons.Rounded.Extension)
                            SidebarItem(AppTab.FAVORITES, "Library", Icons.Rounded.CollectionsBookmark)
                            SidebarItem(AppTab.CATEGORIES, "Categories", Icons.Rounded.Label)
                            SidebarItem(AppTab.UPDATES, "Updates", Icons.Rounded.Notifications, badgeCount = unreadFeedCount)
                            SidebarItem(AppTab.DOWNLOADS, "Downloads", Icons.Rounded.Download, badgeCount = activeDownloadCount)
                            SidebarItem(AppTab.HISTORY, "History", Icons.Rounded.History)
                            SidebarItem(AppTab.BOOKMARKS, "Bookmarks", Icons.Rounded.Bookmark)
                            SidebarItem(AppTab.TRACKERS, "Trackers", Icons.Rounded.Sync)
                            SidebarItem(AppTab.COMPANION, "Devices", Icons.Rounded.PhoneAndroid, badgeCount = activeCompanionCount)
                            SidebarItem(AppTab.STATISTICS, "Statistics", Icons.Rounded.BarChart)
                        }

                        HorizontalDivider(
                            modifier = Modifier.padding(vertical = 4.dp),
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)
                        )
                        SidebarItem(AppTab.SETTINGS, "Settings", Icons.Outlined.Settings)
                    }
                }

                VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))

                // Right Side: Desktop Top Toolbar + Active Screen Content
                Column(modifier = Modifier.weight(1f).fillMaxHeight()) {
                    Surface(color = MaterialTheme.colorScheme.surface) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text(
                                text = activeTab.title,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.widthIn(min = 90.dp)
                            )

                            OutlinedTextField(
                                value = globalSearchQuery,
                                onValueChange = { globalSearchQuery = it },
                                placeholder = { Text("Search manga across sources...") },
                                leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null, modifier = Modifier.size(18.dp)) },
                                singleLine = true,
                                shape = RoundedCornerShape(8.dp),
                                modifier = Modifier.weight(1f).focusRequester(searchFocusRequester).onPreviewKeyEvent { event ->
                                    if (event.type == KeyEventType.KeyDown && event.key == Key.Enter) {
                                        navigateToTab(AppTab.BROWSE)
                                        searchExecutionTick++
                                        true
                                    } else {
                                        false
                                    }
                                }
                            )

                            if (activeDownloadCount > 0) {
                                FilledTonalButton(
                                    onClick = { navigateToTab(AppTab.DOWNLOADS) },
                                    shape = RoundedCornerShape(8.dp),
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                                ) {
                                    CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                                    Spacer(Modifier.width(6.dp))
                                    Text("$activeDownloadCount", style = MaterialTheme.typography.labelMedium)
                                }
                            }

                            IconButton(onClick = { navigateToTab(AppTab.UPDATES) }) {
                                BadgedBox(badge = {
                                    if (unreadFeedCount > 0) {
                                        Badge { Text("$unreadFeedCount") }
                                    }
                                }) {
                                    Icon(Icons.Rounded.NotificationsNone, contentDescription = "Updates")
                                }
                            }

                            IconButton(onClick = {
                                val nextMode = when (appSettings.appThemeMode) {
                                    "DARK" -> "LIGHT"
                                    "LIGHT" -> "SYSTEM"
                                    else -> "DARK"
                                }
                                onSettingsChanged(
                                    appSettings.copy(
                                        appThemeMode = nextMode,
                                        darkTheme = nextMode != "LIGHT"
                                    )
                                )
                            }) {
                                Icon(
                                    imageVector = when (appSettings.appThemeMode) {
                                        "LIGHT" -> Icons.Rounded.LightMode
                                        "SYSTEM" -> Icons.Rounded.BrightnessAuto
                                        else -> Icons.Rounded.DarkMode
                                    },
                                    contentDescription = "Cycle Theme"
                                )
                            }

                            if (appSettings.incognitoMode) {
                                AssistChip(
                                    onClick = { onSettingsChanged(appSettings.copy(incognitoMode = false)) },
                                    label = { Text("Incognito") },
                                    leadingIcon = {
                                        Icon(
                                            Icons.Rounded.VisibilityOff,
                                            contentDescription = null,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                )
                            }

                            Box {
                                IconButton(onClick = { menuExpanded = true }) {
                                    Icon(Icons.Rounded.MoreVert, contentDescription = "More options")
                                }

                                DropdownMenu(
                                    expanded = menuExpanded,
                                    onDismissRequest = { menuExpanded = false },
                                    modifier = Modifier.width(230.dp)
                                ) {
                                    DropdownMenuItem(
                                        leadingIcon = {
                                            Icon(
                                                if (isFullscreen) Icons.Rounded.FullscreenExit else Icons.Rounded.Fullscreen,
                                                contentDescription = null
                                            )
                                        },
                                        text = { Text(if (isFullscreen) "Exit Fullscreen (F11)" else "Fullscreen (F11)") },
                                        onClick = {
                                            onToggleFullscreen()
                                            menuExpanded = false
                                        }
                                    )
                                    DropdownMenuItem(
                                        leadingIcon = { Icon(Icons.Rounded.VisibilityOff, contentDescription = null) },
                                        text = { Text(if (appSettings.incognitoMode) "Incognito: ON" else "Incognito: OFF") },
                                        onClick = {
                                            onSettingsChanged(appSettings.copy(incognitoMode = !appSettings.incognitoMode))
                                            menuExpanded = false
                                        }
                                    )
                                    if (activeTab == AppTab.HOME) {
                                        val isHomeList = appSettings.homeViewMode == "LIST"
                                        DropdownMenuItem(
                                            leadingIcon = { Icon(Icons.Rounded.GridView, contentDescription = null) },
                                            trailingIcon = {
                                                if (!isHomeList) Icon(Icons.Rounded.Check, contentDescription = "Active", modifier = Modifier.size(18.dp))
                                            },
                                            text = { Text("Grid View") },
                                            onClick = {
                                                onSettingsChanged(appSettings.copy(homeViewMode = "GRID"))
                                                menuExpanded = false
                                            }
                                        )
                                        DropdownMenuItem(
                                            leadingIcon = { Icon(Icons.AutoMirrored.Rounded.ViewList, contentDescription = null) },
                                            trailingIcon = {
                                                if (isHomeList) Icon(Icons.Rounded.Check, contentDescription = "Active", modifier = Modifier.size(18.dp))
                                            },
                                            text = { Text("List View") },
                                            onClick = {
                                                onSettingsChanged(appSettings.copy(homeViewMode = "LIST"))
                                                menuExpanded = false
                                            }
                                        )
                                    } else {
                                        DropdownMenuItem(
                                            leadingIcon = {
                                                Icon(
                                                    if (appSettings.compactGrid) Icons.AutoMirrored.Rounded.ViewList else Icons.Rounded.GridView,
                                                    contentDescription = null
                                                )
                                            },
                                            text = { Text(if (appSettings.compactGrid) "Switch to List View" else "Switch to Grid View") },
                                            onClick = {
                                                onSettingsChanged(appSettings.copy(compactGrid = !appSettings.compactGrid))
                                                menuExpanded = false
                                            }
                                        )
                                    }
                                    DropdownMenuItem(
                                        leadingIcon = { Icon(Icons.Rounded.DeleteOutline, contentDescription = null) },
                                        text = { Text("Clear History") },
                                        onClick = {
                                            userStore.clearHistory()
                                            refreshUserData()
                                            menuExpanded = false
                                        }
                                    )
                                    DropdownMenuItem(
                                        leadingIcon = { Icon(Icons.Rounded.Info, contentDescription = null) },
                                        text = { Text("About Kotatsu-Redo (Fork)") },
                                        onClick = {
                                            menuExpanded = false
                                            activeSettingsSubScreen = SettingsSubScreen.ABOUT
                                            navigateToTab(AppTab.SETTINGS)
                                        }
                                    )
                                    DropdownMenuItem(
                                        leadingIcon = { Icon(Icons.Rounded.BugReport, contentDescription = null) },
                                        text = { Text("Send Feedback / Report Bug") },
                                        onClick = {
                                            menuExpanded = false
                                            showFeedbackDialog = true
                                        }
                                    )
                                }
                            }
                        }
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))

                    updateBannerText?.let { msg ->
                        Surface(
                            color = MaterialTheme.colorScheme.secondaryContainer,
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Icon(Icons.Rounded.NotificationsActive, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                                Text(text = msg, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                                TextButton(onClick = {
                                    navigateToTab(AppTab.UPDATES)
                                    updateBannerText = null
                                }) {
                                    Text("View")
                                }
                                IconButton(onClick = { updateBannerText = null }) {
                                    Icon(Icons.Rounded.Close, contentDescription = "Dismiss")
                                }
                            }
                        }
                    }


                    // Active Tab Screen with smooth 160ms fade transition
                    AnimatedContent(
                        targetState = activeTab,
                        transitionSpec = {
                            fadeIn(tween(160)).togetherWith(fadeOut(tween(120)))
                        },
                        label = "ActiveTabTransition",
                        modifier = Modifier.weight(1f).fillMaxWidth()
                    ) { tab ->
                    when (tab) {
                        AppTab.HOME -> HomeScreen(
                            favoritesList = favoritesList,
                            historyList = historyList,
                            bookmarks = bookmarksList,
                            updateFeed = userStore.getUpdateFeed(),
                            downloadTasks = downloadTasks,
                            service = preloadedService,
                            appSettings = appSettings,
                            onSettingsChanged = onSettingsChanged,
                            onOpenSavedManga = { openSavedManga(it) },
                            onResumeHistory = { entry -> continueHistoryInReader(entry) },
                            onOpenBookmark = { bm -> openBookmarkInReader(bm) },
                            onOpenManga = { manga, src -> selectedMangaPair = manga to src },
                            onOpenSource = { src ->
                                lockedSource = src
                                navigateToTab(AppTab.BROWSE)
                            },
                            onNavigateTab = { navigateToTab(it) }
                        )

                        AppTab.SOURCES -> SourcesScreen(
                            service = preloadedService,
                            userStore = userStore,
                            appSettings = appSettings,
                            onSettingsChanged = onSettingsChanged,
                            onDataChanged = { refreshUserData() },
                            onOpenSource = { src ->
                                lockedSource = src
                                navigateToTab(AppTab.BROWSE)
                            }
                        )

                        AppTab.CATEGORIES -> CategoriesScreen(
                            userStore = userStore,
                            favoritesList = favoritesList,
                            onDataChanged = { refreshUserData() },
                            onOpenLibrary = { navigateToTab(AppTab.FAVORITES) }
                        )

                        AppTab.BOOKMARKS -> BookmarksScreen(
                            bookmarks = bookmarksList,
                            onOpenBookmark = { bm -> openBookmarkInReader(bm) },
                            onDeleteBookmark = { id ->
                                userStore.removeBookmark(id)
                                refreshUserData()
                            }
                        )

                        AppTab.TRACKERS -> TrackersScreen(
                            userStore = userStore,
                            favoritesList = favoritesList,
                            historyList = historyList,
                            appSettings = appSettings,
                            onSettingsChanged = onSettingsChanged,
                            onOpenSavedManga = { openSavedManga(it) },
                            onOpenTrackerSettings = {
                                activeSettingsSubScreen = SettingsSubScreen.TRACKERS
                                navigateToTab(AppTab.SETTINGS)
                            },
                            lanSyncServer = lanSyncServer
                        )

                        AppTab.COMPANION -> CompanionScreen(
                            companionServer = companionServer,
                            downloadManager = downloadManager,
                            userStore = userStore,
                            appSettings = appSettings,
                            onSettingsChanged = onSettingsChanged
                        )

                        AppTab.HISTORY -> ReadingHistoryScreen(
                            history = historyList,
                            isCompactGrid = appSettings.compactGrid,
                            appSettings = appSettings,
                            userStore = userStore,
                            service = preloadedService,
                            downloadManager = downloadManager,
                            onDataChanged = { refreshUserData() },
                            onOpenEntry = { entry ->
                                val manga = entry.manga.toKotatsuManga()
                                val src = runCatching { MangaParserSource.valueOf(entry.manga.sourceName) }.getOrNull()
                                if (manga != null && src != null) {
                                    selectedMangaPair = manga to src
                                }
                            },
                            onContinueReading = { entry -> continueHistoryInReader(entry) },
                            showSnowCap = appSettings.christmasSnowEnabled)

                        AppTab.FAVORITES -> SavedLibraryScreen(
                            title = "Saved Favorites",
                            emptyMessage = "No favorites yet. Search a manga above and click 'Add to Favorites'!",
                            items = favoritesList,
                            isCompactGrid = appSettings.compactGrid,
                            service = preloadedService,
                            appSettings = appSettings,
                            userStore = userStore,
                            downloadManager = downloadManager,
                            companionServer = companionServer,
                            isCheckingUpdates = isScanningUpdates,
                            updateStatusText = updateScanStatusText,
                            onCheckUpdates = { triggerManualUpdateScan(favoritesList) },
                            onDataChanged = { refreshUserData() },
                            onOpenManga = { saved ->
                                val manga = saved.toKotatsuManga()
                                val src = runCatching { MangaParserSource.valueOf(saved.sourceName) }.getOrNull()
                                if (manga != null && src != null) {
                                    selectedMangaPair = manga to src
                                }
                            },
                            showSnowCap = appSettings.christmasSnowEnabled)

                        AppTab.BROWSE -> MangaSearchScreen(
                            service = preloadedService,
                            appSettings = appSettings,
                            onSettingsChanged = onSettingsChanged,
                            searchQuery = globalSearchQuery,
                            searchTriggerTick = searchExecutionTick,
                            lockedSource = lockedSource,
                            onLockedSourceChanged = { newSource -> lockedSource = newSource },
                            onMangaClick = { clickedManga, mangaSource ->
                                selectedMangaPair = clickedManga to mangaSource
                            })

                        AppTab.STATISTICS -> StatisticsScreen(
                            favorites = favoritesList,
                            history = historyList,
                            onBackToHistory = { navigateToTab(AppTab.HISTORY) })

                        AppTab.SETTINGS -> SettingsScreen(
                            appSettings = appSettings,
                            userStore = userStore,
                            service = preloadedService,

                            downloadManager = downloadManager,
                            isCheckingUpdates = isScanningUpdates,
                            externalUpdateStatus = updateScanStatusText,
                            onCheckUpdatesNow = { triggerManualUpdateScan() },
                            onSettingsChanged = onSettingsChanged,
                            onDataRestoredOrCleared = { refreshUserData() },
                            panelModelManager = panelModelManager,
                            colorizationService = colorizationService,
                            activeSubScreen = activeSettingsSubScreen,
                            onActiveSubScreenChange = { activeSettingsSubScreen = it },
                        )


                        AppTab.DOWNLOADS -> DownloadsScreen(
                            downloadManager = downloadManager,
                            userStore = userStore,
                            appSettings = appSettings,
                            companionServer = companionServer,
                            onOpenMangaById = { mangaId ->
                                val saved = userStore.getFavorites().find { it.id == mangaId } ?: userStore.getHistory()
                                    .find { it.manga.id == mangaId }?.manga
                                val manga = saved?.toKotatsuManga()
                                val src =
                                    saved?.let { runCatching { MangaParserSource.valueOf(it.sourceName) }.getOrNull() }
                                if (manga != null && src != null) {
                                    selectedMangaPair = manga to src
                                }
                            })

                        AppTab.UPDATES -> UpdatesFeedScreen(

                        userStore = userStore,
                        service = preloadedService,
                        appSettings = appSettings,
                        isCheckingFeeds = isScanningUpdates,
                        feedStatusText = updateScanStatusText,
                        onCheckFeeds = { triggerManualUpdateScan() },
                        onSettingsChanged = onSettingsChanged,
                        onDataChanged = { refreshUserData() },
                        onOpenMangaById = { mangaId ->
                            userStore.clearFavoriteNewChapterBadge(mangaId)
                            userStore.removeUpdateFeedItem(mangaId)
                            refreshUserData()
                            val saved = userStore.getFavorites().find { it.id == mangaId }
                                ?: userStore.getHistory().find { it.manga.id == mangaId }?.manga
                            val manga = saved?.toKotatsuManga()
                            val src = saved?.let { runCatching { MangaParserSource.valueOf(it.sourceName) }.getOrNull() }
                            if (manga != null && src != null) {
                                selectedMangaPair = manga to src
                            }
                        }
                    )
                    }
                    }
                }
            }
        }

    }
    }
    if (showFeedbackDialog) {
        FeedbackReportDialog(
            appSettings = appSettings,
            onDismiss = { showFeedbackDialog = false }
        )
    }
    }
}
