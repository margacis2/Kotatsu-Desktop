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
@Composable
fun MangaDetailsScreen(
    initialManga: Manga,
    source: MangaParserSource,
    service: MangaService,
    userStore: UserDataStore,
    appSettings: AppSettings,
    downloadManager: ChapterDownloadManager,
    companionServer: WindowsCompanionServer? = null,
    onFavoriteToggled: () -> Unit,
    onReplaceManga: (Manga, MangaParserSource) -> Unit = { _, _ -> },
    onChapterClick: (Manga, List<MangaChapter>, Int, Int) -> Unit,
    onBack: () -> Unit,
    onSettingsChanged: (AppSettings) -> Unit = {},
    backGuard: DesktopNavigationBackGuard = DesktopNavigationBackGuard()
) {

    val initialCache = remember(initialManga.id) { userStore.getCachedDetails(initialManga.id) }
    val previousChapterIds = remember(initialManga.id) {
        initialCache?.chapters?.map { it.id }?.toSet().orEmpty()
    }
    val openedNewChapterIds = remember(initialManga.id) {
        mutableStateListOf<Long>()
    }
    var cachedChapters by remember(initialManga.id) {
        mutableStateOf(initialCache?.chapters?.mapNotNull { it.toKotatsuChapter() }.orEmpty())
    }
    var detailedManga by remember { mutableStateOf(initialManga) }
    var isRefreshing by remember { mutableStateOf(true) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var isFavorite by remember(initialManga.id) { mutableStateOf(userStore.isFavorite(initialManga.id)) }
    var showTrackDialog by remember { mutableStateOf(false) }
    var boundTrackers by remember(detailedManga.id) {
        mutableStateOf(userStore.getTrackedBindings(detailedManga.id))
    }
    var historyRefreshTick by remember { mutableStateOf(0) }
    val historyEntry = remember(initialManga.id, historyRefreshTick) {
        userStore.getHistoryForManga(initialManga.id)
    }
    val scope = rememberCoroutineScope()
    val downloadTasks by downloadManager.tasks.collectAsState()
    val activeMangaTask = downloadTasks[detailedManga.id]?.takeIf {
        it.status == DownloadTaskStatus.DOWNLOADING || it.status == DownloadTaskStatus.PAUSED
    }
    var downloadRefreshTick by remember { mutableStateOf(0) }

    var chapterFilterQuery by remember { mutableStateOf("") }
    var sortChaptersAscending by remember(initialManga.id) {
        mutableStateOf(userStore.getPerMangaReaderSettings(initialManga.id)?.chapterSortAscending ?: true)
    }
    var showUnreadOnly by remember { mutableStateOf(false) }
    var selectedBranch by remember(initialManga.id) {
        mutableStateOf(userStore.getPerMangaReaderSettings(initialManga.id)?.selectedBranch)
    }
    var branchMenuExpanded by remember { mutableStateOf(false) }
    var showBatchSaveDialog by remember { mutableStateOf(false) }
    var detailsMenuExpanded by remember { mutableStateOf(false) }
    var showAlternativesDialog by remember { mutableStateOf(false) }
    var showCoverPreview by remember { mutableStateOf(false) }
    var sendChaptersToAndroid by remember { mutableStateOf<List<Long>?>(null) }
    var companionNotice by remember { mutableStateOf<String?>(null) }
    var dismissedCompanionPrompt by remember(initialManga.id) { mutableStateOf(false) }
    val detailsFocusRequester = remember { FocusRequester() }
    val isTextInputFocused = LocalIsTextInputFocused.current

    fun handleDetailsBack(isEscape: Boolean): Boolean = when {
        showCoverPreview -> { showCoverPreview = false; true }
        detailsMenuExpanded -> { detailsMenuExpanded = false; true }
        showBatchSaveDialog -> { showBatchSaveDialog = false; true }
        showTrackDialog -> { showTrackDialog = false; true }
        showAlternativesDialog -> { showAlternativesDialog = false; true }
        !isEscape -> {
            onBack()
            true
        }
        else -> false
    }

    LaunchedEffect(initialManga.id) {
        runCatching { detailsFocusRequester.requestFocus() }
    }



    LaunchedEffect(detailedManga.id, appSettings.autoBindTrackers) {
        if (!appSettings.autoBindTrackers) return@LaunchedEffect
        if (detailedManga.id in appSettings.autoBindAttemptedIds) return@LaunchedEffect

        val hasAniList = appSettings.anilistAccessToken.isNotBlank()
        val hasMangaBaka = appSettings.mangabakaAccessToken.isNotBlank()
        val hasMal = appSettings.malAccessToken.isNotBlank()
        val hasKitsu = appSettings.kitsuAccessToken.isNotBlank()
        val hasMangaUpdates = appSettings.mangaUpdatesSessionToken.isNotBlank()
        if (!hasAniList && !hasMangaBaka && !hasMal && !hasKitsu && !hasMangaUpdates) return@LaunchedEffect

        val candidateTitles = listOf(detailedManga.title) + detailedManga.altTitles
        val currentBindings = userStore.getTrackedBindings(detailedManga.id)
        var updatedAny = false

        suspend fun tryAutoBind(trackerId: String, token: String) {
            if (token.isBlank() || currentBindings.any { it.trackerId == trackerId }) return
            val hit = TrackerSyncService.findBestAutoMatch(
                trackerId = trackerId,
                titles = candidateTitles,
                token = token
            )
            if (hit != null) {
                userStore.saveTrackedBinding(
                    detailedManga.id,
                    TrackedMangaBinding(
                        trackerId = hit.trackerId,
                        remoteSeriesId = hit.remoteSeriesId,
                        remoteTitle = hit.title,
                        remoteUrl = hit.siteUrl,
                        totalRemoteChapters = hit.totalChapters
                    )
                )
                updatedAny = true
            }
        }

        if (hasAniList) {
            tryAutoBind("ANILIST", appSettings.anilistAccessToken)
        }
        if (hasMangaBaka) {
            val validToken = runCatching {
                TrackerSyncService.ensureValidMangaBakaToken(appSettings, onSettingsChanged)
            }.getOrNull().orEmpty()
            tryAutoBind("MANGABAKA", validToken)
        }
        if (hasMal) {
            val validToken = runCatching {
                TrackerSyncService.ensureValidMalToken(appSettings, onSettingsChanged)
            }.getOrNull().orEmpty()
            tryAutoBind("MAL", validToken)
        }
        if (hasKitsu) {
            tryAutoBind("KITSU", appSettings.kitsuAccessToken)
        }
        if (hasMangaUpdates) {
            tryAutoBind("MANGAUPDATES", appSettings.mangaUpdatesSessionToken)
        }

        // Mark as attempted so manual "Unbind" isn't immediately re-bound
        onSettingsChanged(
            appSettings.copy(
                autoBindAttemptedIds = appSettings.autoBindAttemptedIds + detailedManga.id
            )
        )
        if (updatedAny) {
            boundTrackers = userStore.getTrackedBindings(detailedManga.id)
        }
    }
    LaunchedEffect(initialManga.id, source) {
        if (initialManga.url.startsWith("file:", ignoreCase = true) ||
            initialManga.publicUrl.startsWith("local:", ignoreCase = true)
        ) {
            isRefreshing = false
            return@LaunchedEffect
        }
        isRefreshing = true
        errorMessage = null
        userStore.clearNewChaptersBadge(initialManga.id)
        try {
            val fresh = service.getMangaDetails(source, initialManga)
            detailedManga = fresh
            val freshList = fresh.chapters.orEmpty()
            if (freshList.isNotEmpty()) {
                cachedChapters = freshList
                userStore.updateCachedDetails(
                    manga = fresh, source = source, freshChapters = freshList, isBackgroundUpdateCheck = false
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (cachedChapters.isEmpty()) {
                errorMessage = "Failed to load details: ${e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName}"
            }
        } finally {
            isRefreshing = false
        }
    }

    // Declare chapters & readIds BEFORE computing displayedChapters!
    val chapters: List<MangaChapter> = detailedManga.chapters?.takeIf { it.isNotEmpty() } ?: cachedChapters
    val availableBranches: List<String> = remember(chapters) {
        chapters.mapNotNull { it.branch?.trim()?.takeIf { b -> b.isNotEmpty() } }
            .distinct()
            .sorted()
    }
    LaunchedEffect(availableBranches, selectedBranch) {
        if (!isRefreshing && selectedBranch != null && availableBranches.isNotEmpty() && selectedBranch !in availableBranches) {
            selectedBranch = null
        }
    }

    // Normalize chapter order from Chapter 1 -> Latest even if the source lists newest first!
    val oldestToNewestPairs = remember(chapters) {
        val withNums = chapters.map { it.id to extractChapterNumber(it.number, it.title) }
        if (withNums.size >= 2 && withNums.first().second > withNums.last().second) {
            withNums.asReversed()
        } else {
            withNums
        }
    }

    val readIds: Set<Long> = remember(oldestToNewestPairs, historyEntry) {
        getEffectiveReadChapterIds(
            orderedFromFirstToLast = oldestToNewestPairs,
            explicitReadIds = historyEntry?.readChapterIds ?: emptySet(),
            lastChapterId = historyEntry?.lastChapterId
        )
    }


    val displayedChapters: List<Pair<Int, MangaChapter>> = remember(
        chapters, chapterFilterQuery, sortChaptersAscending, showUnreadOnly, selectedBranch, readIds
    ) {
        val indexed = chapters.mapIndexed { idx, ch -> idx to ch }
        val filtered = indexed.filter { (_, ch) ->
            val matchesQuery = chapterFilterQuery.isBlank() || (ch.title?.contains(
                chapterFilterQuery,
                ignoreCase = true
            ) == true) || ch.number.toString().contains(chapterFilterQuery)
            val matchesUnread = !showUnreadOnly || (ch.id !in readIds)
            val matchesBranch = selectedBranch == null || ch.branch?.trim() == selectedBranch
            matchesQuery && matchesUnread && matchesBranch
        }
        if (sortChaptersAscending) filtered else filtered.asReversed()
    }
    val readerChapters = remember(chapters, selectedBranch) {
        if (selectedBranch == null) chapters
        else chapters.filter { it.branch?.trim() == selectedBranch }.ifEmpty { chapters }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .focusRequester(detailsFocusRequester)
            .focusable()
            .onPreviewKeyEvent { event ->
                backGuard.handleKeyEvent(
                    event = event,
                    isTextInputFocused = isTextInputFocused,
                    onEscape = { handleDetailsBack(isEscape = true) },
                    onBack = { handleDetailsBack(isEscape = false) }
                )
            }
            .padding(16.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            OutlinedButton(onClick = { backGuard.dispatchClick { handleDetailsBack(isEscape = false) } }) {
                Text("← Back")
            }
            Text(
                text = detailedManga.title,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )

            Box {
                IconButton(onClick = { detailsMenuExpanded = true }) {
                    Icon(Icons.Rounded.MoreVert, contentDescription = "More options")
                }

                DropdownMenu(
                    expanded = detailsMenuExpanded,
                    onDismissRequest = { detailsMenuExpanded = false },
                    modifier = Modifier.width(230.dp)
                ) {
                    DropdownMenuItem(
                        leadingIcon = {
                            Icon(
                                imageVector = if (isFavorite) Icons.Rounded.Favorite else Icons.Outlined.FavoriteBorder,
                                contentDescription = null
                            )
                        },
                        text = { Text(if (isFavorite) "Remove from Favorites" else "Add to Favorites") },
                        onClick = {
                            isFavorite = userStore.toggleFavorite(detailedManga, source)
                            onFavoriteToggled()
                            detailsMenuExpanded = false
                        }
                    )
                    DropdownMenuItem(
                        leadingIcon = { Icon(Icons.Rounded.Download, contentDescription = null) },
                        text = { Text("Download Chapters") },
                        enabled = chapters.isNotEmpty(),
                        onClick = {
                            detailsMenuExpanded = false
                            showBatchSaveDialog = true
                        }
                    )
                    DropdownMenuItem(
                        leadingIcon = {
                            Icon(
                                imageVector = if (boundTrackers.isNotEmpty()) Icons.Rounded.Sync else Icons.Rounded.AddLink,
                                contentDescription = null
                            )
                        },
                        text = { Text(if (boundTrackers.isEmpty()) "Track Series" else "Tracked (${boundTrackers.size})") },
                        onClick = {
                            detailsMenuExpanded = false
                            showTrackDialog = true
                        }
                    )
                    val downloadedChapterIdsForShare = chapters
                        .filter { downloadManager.isChapterDownloaded(detailedManga.id, it.id) }
                        .map { it.id }
                    if (companionServer != null && downloadedChapterIdsForShare.isNotEmpty()) {
                        DropdownMenuItem(
                            leadingIcon = { Icon(Icons.Rounded.PhoneAndroid, contentDescription = null) },
                            text = { Text("Send Downloaded to Android") },
                            onClick = {
                                detailsMenuExpanded = false
                                sendChaptersToAndroid = downloadedChapterIdsForShare
                            }
                        )
                    }
                    HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                    DropdownMenuItem(
                        leadingIcon = { Icon(Icons.Rounded.FindReplace, contentDescription = null) },
                        text = { Text("Find Alternatives") },
                        onClick = {
                            detailsMenuExpanded = false
                            showAlternativesDialog = true
                        }
                    )
                }
            }

        }

        Spacer(modifier = Modifier.height(16.dp))

        Row(
            modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            val fullCoverUrl = detailedManga.largeCoverUrl ?: detailedManga.coverUrl
            MangaCoverImage(
                coverUrl = fullCoverUrl,
                refererUrl = detailedManga.publicUrl,
                contentDescription = detailedManga.title,
                modifier = Modifier
                    .width(140.dp)
                    .height(200.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .clickable(enabled = !fullCoverUrl.isNullOrBlank()) { showCoverPreview = true }
            )
            if (showCoverPreview && !fullCoverUrl.isNullOrBlank()) {
                ImagePreviewDialog(
                    images = listOf(PreviewImageItem(detailedManga.title, fullCoverUrl, detailedManga.publicUrl)),
                    onDismiss = { showCoverPreview = false }
                )
            }
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                detailedManga.altTitles.firstOrNull()?.let { alt ->
                    Text(
                        text = alt,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.secondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                val authorText =
                    if (detailedManga.authors.isEmpty()) "Unknown" else detailedManga.authors.joinToString()
                Text(
                    "Author: $authorText", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold
                )

                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically
                ) {
                    SuggestionChip(onClick = {}, label = { Text("Source: ${source.title}") })
                    SuggestionChip(onClick = {}, label = { Text("Status: ${detailedManga.state?.name ?: "Unknown"}") })
                    if (detailedManga.rating > 0f) {
                        val score10 = String.format("%.1f", detailedManga.rating * 10f)
                        SuggestionChip(onClick = {}, label = { Text("★ $score10 / 10") })
                    }
                }

                if (chapters.isNotEmpty()) {
                    val readCount = chapters.count { it.id in readIds }
                    val progressFraction = (readCount.toFloat() / chapters.size.toFloat()).coerceIn(0f, 1f)
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            text = "Progress ($readCount/${chapters.size})",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.secondary
                        )
                        LinearProgressIndicator(
                            progress = { progressFraction },
                            modifier = Modifier.weight(1f).height(6.dp).clip(RoundedCornerShape(3.dp))
                        )
                        Text(
                            text = "${(progressFraction * 100).toInt()}%",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }

                if (detailedManga.tags.isNotEmpty()) {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(detailedManga.tags.toList()) { tag ->
                            AssistChip(
                                onClick = {},
                                label = { Text(tag.title, style = MaterialTheme.typography.labelSmall) })
                        }
                    }
                }

                Spacer(modifier = Modifier.height(4.dp))

                val cleanDesc = remember(detailedManga.description) {
                    cleanHtmlDescription(detailedManga.description)
                }
                Text(
                    text = cleanDesc.ifBlank { if (isRefreshing) "Loading synopsis..." else "No description available." },
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 5,
                    overflow = TextOverflow.Ellipsis
                )

                if (historyEntry != null && readerChapters.isNotEmpty()) {
                    val resumeIndex = readerChapters.indexOfFirst { it.id == historyEntry.lastChapterId }
                        .takeIf { it >= 0 }
                        ?: readerChapters.indexOfFirst { ch ->
                            val chNum = extractChapterNumber(ch.number, ch.title)
                            historyEntry.lastChapterNumber > 0f && chNum == historyEntry.lastChapterNumber
                        }
                    if (resumeIndex >= 0) {
                        val resumeChapter = readerChapters[resumeIndex]
                        val resumeTitle = resumeChapter.title ?: historyEntry.lastChapterTitle
                        Spacer(modifier = Modifier.height(6.dp))
                        Button(
                            onClick = {
                                onChapterClick(detailedManga, readerChapters, resumeIndex, historyEntry.lastPageIndex)
                            }
                        ) {
                            Text("▶ Resume $resumeTitle (Page ${historyEntry.lastPageIndex + 1})")
                        }
                    }
                }

                val companionRec = remember(detailedManga.id, detailedManga.title, historyRefreshTick) {
                    userStore.getLatestCompanionRecordForManga(detailedManga.id, detailedManga.title)
                }
                val (localPcId, _) = remember { userStore.ensureCompanionDeviceIdentity() }
                if (!dismissedCompanionPrompt &&
                    companionRec != null &&
                    companionRec.deviceId.isNotBlank() &&
                    companionRec.deviceId != localPcId &&
                    readerChapters.isNotEmpty()
                ) {
                    val sameCh = historyEntry?.lastChapterId == companionRec.chapterId &&
                        historyEntry?.lastPageIndex == companionRec.pageIndex
                    val isRemoteNewer = historyEntry == null || companionRec.updatedAt > historyEntry.updatedAt
                    if (!sameCh && isRemoteNewer) {
                        val targetIdx = readerChapters.indexOfFirst { it.id == companionRec.chapterId }
                            .takeIf { it >= 0 }
                            ?: readerChapters.indexOfFirst { ch ->
                                companionRec.chapterNumber > 0f &&
                                    extractChapterNumber(ch.number, ch.title) == companionRec.chapterNumber
                            }
                        if (targetIdx >= 0) {
                            Spacer(modifier = Modifier.height(6.dp))
                            Surface(
                                color = MaterialTheme.colorScheme.secondaryContainer,
                                shape = RoundedCornerShape(8.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(10.dp),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(Icons.Rounded.PhoneAndroid, null, tint = MaterialTheme.colorScheme.primary)
                                    Text(
                                        text = "Synced from ${companionRec.deviceName.ifBlank { "Android" }}: ${companionRec.chapterTitle.ifBlank { "Ch. ${companionRec.chapterNumber}" }}, Page ${companionRec.pageIndex + 1}",
                                        style = MaterialTheme.typography.bodySmall,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Button(onClick = {
                                        onChapterClick(detailedManga, readerChapters, targetIdx, companionRec.pageIndex)
                                    }) {
                                        Text("Continue")
                                    }
                                    TextButton(onClick = { dismissedCompanionPrompt = true }) {
                                        Text("Dismiss")
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(16.dp))
        HorizontalDivider()
        Spacer(modifier = Modifier.height(8.dp))

        // Chapter Filter, Unread Toggle & Ascending/Descending Sort Toolbar
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            val newChaptersFound = remember(chapters, previousChapterIds, openedNewChapterIds.size) {
                if (previousChapterIds.isEmpty()) 0
                else chapters.count { it.id !in previousChapterIds && it.id !in openedNewChapterIds }
            }
            Text(
                text = when {
                    isRefreshing && chapters.isEmpty() -> "Loading chapters..."
                    isRefreshing -> "Chapters (${displayedChapters.size}/${chapters.size}) • Checking..."
                    newChaptersFound > 0 -> "Chapters (${displayedChapters.size}/${chapters.size}) • +$newChaptersFound NEW"
                    else -> "Chapters (${displayedChapters.size}/${chapters.size})"
                },
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
            Spacer(modifier = Modifier.weight(1f))

            OutlinedTextField(
                value = chapterFilterQuery,
                onValueChange = { chapterFilterQuery = it },
                placeholder = { Text("Filter chapter...") },
                singleLine = true,
                modifier = Modifier.width(180.dp)
            )

            FilterChip(
                selected = showUnreadOnly,
                onClick = { showUnreadOnly = !showUnreadOnly },
                label = { Text("Unread") })
            if (availableBranches.size > 1) {
                Box {
                    OutlinedButton(onClick = { branchMenuExpanded = true }) {
                        Icon(
                            imageVector = Icons.Rounded.Translate,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = selectedBranch ?: "All Branches (${availableBranches.size})",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    DropdownMenu(
                        expanded = branchMenuExpanded,
                        onDismissRequest = { branchMenuExpanded = false },
                        modifier = Modifier.width(220.dp).heightIn(max = 320.dp)
                    ) {
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = "All Branches (${chapters.size})",
                                    fontWeight = if (selectedBranch == null) FontWeight.Bold else FontWeight.Normal,
                                    color = if (selectedBranch == null) MaterialTheme.colorScheme.primary else Color.Unspecified
                                )
                            },
                            onClick = {
                                selectedBranch = null
                                branchMenuExpanded = false
                                val existingPrefs = userStore.getPerMangaReaderSettings(detailedManga.id)
                                    ?: PerMangaReaderSettings(
                                        readerModeName = if (appSettings.autoWebtoonForManhwaManhua &&
                                            ComicFormatDetector.detect(detailedManga, source).isWebtoonDefault
                                        ) "WEBTOON" else appSettings.defaultReaderModeName,
                                        isRightToLeft = appSettings.defaultRtl,
                                        webtoonWidthPercent = appSettings.webtoonWidthPercent,
                                        isReaderModeExplicitlySet = false
                                    )
                                userStore.savePerMangaReaderSettings(
                                    detailedManga.id,
                                    existingPrefs.copy(selectedBranch = null)
                                )
                            }
                        )
                        HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                        availableBranches.forEach { branchName ->
                            val count = chapters.count { it.branch?.trim() == branchName }
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        text = "$branchName ($count)",
                                        fontWeight = if (selectedBranch == branchName) FontWeight.Bold else FontWeight.Normal,
                                        color = if (selectedBranch == branchName) MaterialTheme.colorScheme.primary else Color.Unspecified
                                    )
                                },
                                onClick = {
                                    selectedBranch = branchName
                                    branchMenuExpanded = false
                                    val existingPrefs = userStore.getPerMangaReaderSettings(detailedManga.id)
                                        ?: PerMangaReaderSettings(
                                            readerModeName = if (appSettings.autoWebtoonForManhwaManhua &&
                                                ComicFormatDetector.detect(detailedManga, source).isWebtoonDefault
                                            ) "WEBTOON" else appSettings.defaultReaderModeName,
                                            isRightToLeft = appSettings.defaultRtl,
                                            webtoonWidthPercent = appSettings.webtoonWidthPercent,
                                            isReaderModeExplicitlySet = false
                                        )
                                    userStore.savePerMangaReaderSettings(
                                        detailedManga.id,
                                        existingPrefs.copy(selectedBranch = branchName)
                                    )
                                }
                            )
                        }
                    }
                }
            }

            OutlinedButton(onClick = {
                val nextSort = !sortChaptersAscending
                sortChaptersAscending = nextSort
                val existingPrefs = userStore.getPerMangaReaderSettings(initialManga.id) ?: PerMangaReaderSettings()
                userStore.savePerMangaReaderSettings(
                    initialManga.id,
                    existingPrefs.copy(chapterSortAscending = nextSort)
                )
            }) {
                Text(if (sortChaptersAscending) "Sort: Oldest ↑" else "Sort: Newest ↓")
            }
        }

        errorMessage?.let {
            Text(text = it, color = MaterialTheme.colorScheme.error)
        }

        Spacer(modifier = Modifier.height(8.dp))

        val listState = rememberLazyListState()
        var hasUserScrolled by remember(initialManga.id) { mutableStateOf(false) }

        // Detect manual scrolling (mouse wheel, drag, or scrollbar)
        LaunchedEffect(listState.isScrollInProgress) {
            if (listState.isScrollInProgress) {
                hasUserScrolled = true
            }
        }
        // Auto-scroll to last-read chapter only if the user hasn't scrolled manually
        LaunchedEffect(historyEntry?.lastChapterId, displayedChapters.size, isRefreshing) {
            if (hasUserScrolled) return@LaunchedEffect
            val lastId = historyEntry?.lastChapterId ?: return@LaunchedEffect
            if (displayedChapters.isEmpty()) return@LaunchedEffect
            val targetListIndex = displayedChapters.indexOfFirst { (_, ch) -> ch.id == lastId }
            if (targetListIndex >= 0) {
                listState.scrollToItem((targetListIndex - 1).coerceAtLeast(0))
            }
        }
        Box(modifier = Modifier.fillMaxSize()) {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxSize()
                    .smoothScroll(listState,appSettings),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ){
                items(displayedChapters, key = { it.second.id }) { (originalIndex, chapter) ->
                    val isRead = chapter.id in readIds
                    val isNewChapter = previousChapterIds.isNotEmpty() &&
                            chapter.id !in previousChapterIds &&
                            chapter.id !in openedNewChapterIds
                    val isDownloaded = remember(detailedManga.id, chapter.id, downloadRefreshTick, downloadTasks) {
                        downloadManager.isChapterDownloaded(detailedManga.id, chapter.id)
                    }
                    val isThisChapterDownloading =
                        activeMangaTask != null && activeMangaTask.currentChapterTitle == (chapter.title
                            ?: "Chapter ${chapter.number}")

                    Card(
                        modifier = Modifier.fillMaxWidth().clickable {
                            if (chapter.id !in openedNewChapterIds) {
                                openedNewChapterIds.add(chapter.id)
                            }
                            val targetIndex = readerChapters.indexOfFirst { it.id == chapter.id }
                                .takeIf { it >= 0 } ?: originalIndex
                            onChapterClick(detailedManga, readerChapters, targetIndex, 0)
                        }
                    )
                    {
                        Row(
                            modifier = Modifier.padding(12.dp).fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (isNewChapter) {
                                Box(
                                    modifier = Modifier
                                        .size(8.dp)
                                        .clip(androidx.compose.foundation.shape.CircleShape)
                                        .background(MaterialTheme.colorScheme.primary)
                                )
                            }
                            Text(
                                text = chapter.title ?: "Chapter ${chapter.number}",
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (isRead) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f)
                                else MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.weight(1f)
                            )
                            if (isRead) {
                                Text(
                                    text = "✓ Read",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                            chapter.scanlator?.let {
                                Text(
                                    text = it,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.secondary
                                )
                            }
                            when {
                                isThisChapterDownloading -> {
                                    val totalP = activeMangaTask.currentChapterTotalPages
                                    val pageText =
                                        if (totalP > 0) "${activeMangaTask.currentChapterPage}/$totalP" else "..."
                                    Text(
                                        text = "Downloading ($pageText)...",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }

                                isDownloaded -> {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Text(
                                            text = "Downloaded",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.primary,
                                            fontWeight = FontWeight.Bold
                                        )
                                        if (companionServer != null) {
                                            IconButton(
                                                onClick = { sendChaptersToAndroid = listOf(chapter.id) },
                                                modifier = Modifier.size(28.dp)
                                            ) {
                                                Icon(
                                                    Icons.Rounded.PhoneAndroid,
                                                    contentDescription = "Send chapter to Android",
                                                    modifier = Modifier.size(18.dp),
                                                    tint = MaterialTheme.colorScheme.primary
                                                )
                                            }
                                        }
                                        IconButton(
                                            onClick = {
                                                downloadManager.deleteDownloadedChapter(detailedManga.id, chapter.id)
                                                downloadRefreshTick++
                                            }, modifier = Modifier.size(28.dp)
                                        ) {
                                            Icon(
                                                Icons.Rounded.DeleteOutline,
                                                contentDescription = "Delete download",
                                                modifier = Modifier.size(18.dp)
                                            )
                                        }
                                    }
                                }

                                else -> {
                                    IconButton(
                                        onClick = {
                                            downloadManager.enqueueChaptersDownload(
                                                manga = detailedManga,
                                                chaptersToDownload = listOf(chapter),
                                                source = source,
                                                onChapterCompleted = { downloadRefreshTick++ })
                                        }, modifier = Modifier.size(32.dp)
                                    ) {
                                        Icon(
                                            Icons.Rounded.Download,
                                            contentDescription = "Download chapter",
                                            modifier = Modifier.size(20.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
            VerticalScrollbar(
                adapter = rememberScrollbarAdapter(listState),
                style = androidx.compose.foundation.ScrollbarStyle(
                    minimalHeight = 24.dp,
                    thickness = 10.dp,
                    shape = RoundedCornerShape(5.dp),
                    hoverDurationMillis = 300,
                    unhoverColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f),
                    hoverColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.90f)
                ),
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .fillMaxHeight()
                    .padding(end = 2.dp)
            )

        }
    }

    if (showBatchSaveDialog) {
        SaveMangaDownloadDialog(
            mangaTitle = detailedManga.title,
            totalChapters = chapters.size,
            defaultDir = downloadManager.defaultDownloadsDir,
            onDismiss = { showBatchSaveDialog = false },
            onConfirmSave = { mode, count, format ->
                showBatchSaveDialog = false
                val selectedChapters = when (mode) {
                    1 -> chapters.take(count)
                    2 -> chapters.filter { it.id !in readIds }.take(count)
                    else -> chapters
                }
                downloadManager.enqueueChaptersDownload(
                    manga = detailedManga,
                    chaptersToDownload = selectedChapters,
                    source = source,
                    format = format,
                    onChapterCompleted = { downloadRefreshTick++ })
            })
    }

    if (showTrackDialog) {
        var selectedTracker by remember { mutableStateOf("ANILIST") }
        var searchQuery by remember { mutableStateOf(detailedManga.title) }
        var searchHits by remember { mutableStateOf<List<TrackerSearchHit>>(emptyList()) }
        var isSearching by remember { mutableStateOf(false) }
        var statusMsg by remember { mutableStateOf<String?>(null) }

        AlertDialog(
            onDismissRequest = { showTrackDialog = false },
            title = { Text("Track Series", fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        listOf(
                            "ANILIST" to "AniList",
                            "MANGABAKA" to "MangaBaka",
                            "MAL" to "MyAnimeList",
                            "KITSU" to "Kitsu",
                            "MANGAUPDATES" to "MangaUpdates"
                        ).forEach { (id, label) ->
                            FilterChip(
                                selected = selectedTracker == id,
                                onClick = {
                                    selectedTracker = id
                                    searchHits = emptyList()
                                },
                                label = { Text(label, maxLines = 1) }
                            )
                        }
                    }

                    boundTrackers.forEach { bound ->
                        Surface(tonalElevation = 2.dp, shape = RoundedCornerShape(8.dp), modifier = Modifier.fillMaxWidth()) {
                            Row(
                                modifier = Modifier.padding(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    "${bound.trackerId}: ${bound.remoteTitle} (Ch. ${bound.lastSyncedChapter})",
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.weight(1f)
                                )
                                TextButton(onClick = {
                                    userStore.removeTrackedBinding(detailedManga.id, bound.trackerId)
                                    boundTrackers = userStore.getTrackedBindings(detailedManga.id)
                                }) {
                                    Text("Unbind", color = MaterialTheme.colorScheme.error)
                                }
                            }
                        }
                    }

                    if (boundTrackers.isNotEmpty()) {
                        var isPulling by remember { mutableStateOf(false) }
                        OutlinedButton(
                            enabled = !isPulling && chapters.isNotEmpty(),
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                isPulling = true
                                statusMsg = null
                                scope.launch {
                                    var maxPulledChapter = 0
                                    val errors = mutableListOf<String>()
                                    for (bound in boundTrackers) {
                                        TrackerSyncService.fetchRemoteProgress(
                                            binding = bound,
                                            appSettings = appSettings,
                                            onSaveSettings = onSettingsChanged
                                        ).onSuccess { remoteCh ->
                                            if (remoteCh > maxPulledChapter) {
                                                maxPulledChapter = remoteCh
                                            }
                                            if (remoteCh > bound.lastSyncedChapter) {
                                                userStore.saveTrackedBinding(
                                                    detailedManga.id,
                                                    bound.copy(lastSyncedChapter = remoteCh)
                                                )
                                            }
                                        }.onFailure { err ->
                                            errors.add("${bound.trackerId}: ${err.message}")
                                        }
                                    }

                                    boundTrackers = userStore.getTrackedBindings(detailedManga.id)

                                    if (maxPulledChapter > 0) {
                                        val markedCount = userStore.applyRemoteProgress(
                                            manga = detailedManga,
                                            source = source,
                                            chapters = chapters,
                                            remoteChapterNumber = maxPulledChapter
                                        )
                                        historyRefreshTick++
                                        onFavoriteToggled()
                                        statusMsg = "Pulled Ch. $maxPulledChapter ($markedCount chapters marked read locally)!"
                                    } else if (errors.isNotEmpty()) {
                                        statusMsg = errors.joinToString(" | ")
                                    } else {
                                        statusMsg = "Remote progress is at Ch. 0 — nothing to pull."
                                    }
                                    isPulling = false
                                }
                            }
                        ) {
                            Icon(Icons.Rounded.CloudDownload, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(if (isPulling) "Pulling Progress..." else "Pull Progress from Trackers")
                        }
                    }


                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = searchQuery,
                            onValueChange = { searchQuery = it },
                            label = { Text("Search Title") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        Button(
                            enabled = searchQuery.isNotBlank() && !isSearching,
                            onClick = {
                                isSearching = true
                                statusMsg = null
                                scope.launch {
                                    val token = when (selectedTracker) {
                                        "ANILIST" -> appSettings.anilistAccessToken
                                        "MANGABAKA" -> appSettings.mangabakaAccessToken
                                        "MAL" -> appSettings.malAccessToken.ifBlank {
                                            if (appSettings.malClientId.isNotBlank()) "CLIENT_ID:${appSettings.malClientId}" else ""
                                        }
                                        "KITSU" -> appSettings.kitsuAccessToken
                                        "MANGAUPDATES" -> appSettings.mangaUpdatesSessionToken
                                        else -> ""
                                    }
                                    TrackerSyncService.searchSeries(selectedTracker, searchQuery, token)
                                        .onSuccess { searchHits = it }
                                        .onFailure { statusMsg = it.message }
                                    isSearching = false
                                }
                            }
                        ) {
                            Text(if (isSearching) "..." else "Search")
                        }
                    }

                    statusMsg?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }

                    LazyColumn(modifier = Modifier.heightIn(max = 220.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(searchHits) { hit ->
                            Card(
                                modifier = Modifier.fillMaxWidth().clickable {
                                    val newBinding = TrackedMangaBinding(
                                        trackerId = hit.trackerId,
                                        remoteSeriesId = hit.remoteSeriesId,
                                        remoteTitle = hit.title,
                                        remoteUrl = hit.siteUrl,
                                        totalRemoteChapters = hit.totalChapters
                                    )
                                    userStore.saveTrackedBinding(detailedManga.id, newBinding)
                                    boundTrackers = userStore.getTrackedBindings(detailedManga.id)
                                    statusMsg = "Bound to ${hit.title}!"
                                }
                            ) {
                                Column(modifier = Modifier.padding(10.dp)) {
                                    Text(hit.title, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(
                                        text = "${hit.totalChapters ?: "?"} chapters",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.secondary
                                    )
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showTrackDialog = false }) { Text("Done") }
            }
        )
    }

    if (showAlternativesDialog) {
        var altQuery by remember { mutableStateOf(detailedManga.title) }
        var altHits by remember { mutableStateOf<List<Pair<MangaParserSource, Manga>>>(emptyList()) }
        var isSearchingAlt by remember { mutableStateOf(false) }
        var altStatus by remember { mutableStateOf("Searching other sources for \"${detailedManga.title}\"...") }
        var altSearchJob by remember { mutableStateOf<Job?>(null) }

        fun runAlternativeSearch(queryText: String) {
            altSearchJob?.cancel()
            altSearchJob = scope.launch {
                isSearchingAlt = true
                altHits = emptyList()
                val candidates = service.getFilteredSources(
                    language = appSettings.defaultLanguage,
                    hideNsfw = appSettings.hideNsfw
                ).filter {
                    it != source && (appSettings.enableAllSources || it.name !in appSettings.disabledSourceNames)
                }.take(appSettings.maxSearchSources)

                altStatus = "Scanning ${candidates.size} sources for \"$queryText\"..."
                try {
                    service.searchAcrossSources(
                        sourcesToSearch = candidates,
                        query = queryText,
                        sortOrder = SortOrder.POPULARITY,
                        hideNsfw = appSettings.hideNsfw,
                    ).collect { hit ->
                        val newPairs = hit.results.take(3).map { hit.source to it }
                        altHits = altHits + newPairs
                        altStatus = "Found ${altHits.size} match(es) so far..."
                    }
                    altStatus = if (altHits.isEmpty()) {
                        "No alternatives found. Try editing the search title above."
                    } else {
                        "Found ${altHits.size} alternative(s). Click one to replace this title:"
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    altStatus = "Search error: ${e.message}"
                } finally {
                    isSearchingAlt = false
                }
            }
        }

        LaunchedEffect(Unit) {
            runAlternativeSearch(altQuery)
        }

        AlertDialog(
            onDismissRequest = {
                altSearchJob?.cancel()
                showAlternativesDialog = false
            },
            title = {
                Column {
                    Text("Find Alternatives", fontWeight = FontWeight.Bold)
                    Text(
                        text = "Current source: ${source.title}",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.secondary
                    )
                }
            },
            text = {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedTextField(
                            value = altQuery,
                            onValueChange = { altQuery = it },
                            label = { Text("Alternative Title") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        Button(
                            enabled = altQuery.isNotBlank() && !isSearchingAlt,
                            onClick = { runAlternativeSearch(altQuery.trim()) }
                        ) {
                            Text(if (isSearchingAlt) "..." else "Search")
                        }
                    }

                    Text(
                        text = altStatus,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary
                    )

                    LazyColumn(
                        modifier = Modifier.heightIn(max = 320.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items(altHits, key = { "${it.first.name}_${it.second.id}" }) { (altSource, altManga) ->
                            Card(
                                modifier = Modifier.fillMaxWidth().clickable {
                                    altSearchJob?.cancel()
                                    showAlternativesDialog = false
                                    onReplaceManga(altManga, altSource)
                                }
                            ) {
                                Row(
                                    modifier = Modifier.padding(10.dp),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    MangaCoverImage(
                                        coverUrl = altManga.coverUrl,
                                        refererUrl = altManga.publicUrl,
                                        contentDescription = altManga.title,
                                        modifier = Modifier.width(48.dp).height(68.dp)
                                    )
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = altManga.title,
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.Bold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = "Source: ${altSource.title} (${altSource.locale.uppercase()})",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.primary
                                        )
                                    }
                                    Icon(
                                        Icons.Rounded.SwapHoriz,
                                        contentDescription = "Replace with this source",
                                        tint = MaterialTheme.colorScheme.primary
                                    )
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        altSearchJob?.cancel()
                        showAlternativesDialog = false
                    }
                ) {
                    Text("Close")
                }
            }
        )
    }

    val srv = companionServer
    val toSend = sendChaptersToAndroid
    if (srv != null && !toSend.isNullOrEmpty()) {
        SendToAndroidDialog(
            mangaId = detailedManga.id,
            mangaTitle = detailedManga.title,
            chapterIds = toSend,
            companionServer = srv,
            duplicatePolicy = appSettings.companionDuplicatePolicy,
            onDismiss = { sendChaptersToAndroid = null },
            onSent = { msg -> companionNotice = msg }
        )
    }
    companionNotice?.let { msg ->
        AlertDialog(
            onDismissRequest = { companionNotice = null },
            title = { Text("Companion Transfer Queued") },
            text = { Text(msg) },
            confirmButton = {
                TextButton(onClick = { companionNotice = null }) { Text("OK") }
            }
        )
    }

}
