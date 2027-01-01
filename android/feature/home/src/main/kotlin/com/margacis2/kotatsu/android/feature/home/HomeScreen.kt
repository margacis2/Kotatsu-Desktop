package com.margacis2.kotatsu.android.feature.home

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.margacis2.kotatsu.android.core.ai.AndroidColorizationManager
import com.margacis2.kotatsu.android.core.common.*
import com.margacis2.kotatsu.android.core.database.KotatsuAndroidDatabase
import com.margacis2.kotatsu.android.core.design.*
import com.margacis2.kotatsu.android.core.parser.AndroidMangaRepository
import com.margacis2.kotatsu.android.core.sync.TransferManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koitharu.kotatsu.parsers.DirectParsersAccess
import org.koitharu.kotatsu.parsers.model.Manga

@OptIn(ExperimentalMaterial3Api::class, DirectParsersAccess::class)
@Composable
fun HomeScreen(
    db: KotatsuAndroidDatabase,
    mangaRepo: AndroidMangaRepository,
    transferManager: TransferManager,
    colorManager: AndroidColorizationManager,
    onOpenMangaDetails: (AndroidMangaEntity) -> Unit,
    onOpenReader: (AndroidMangaEntity, AndroidChapterEntity, Int) -> Unit,
    onOpenSearch: () -> Unit,
    onOpenDiscover: () -> Unit,
    onOpenTrending: () -> Unit = onOpenDiscover,
    onOpenDevices: () -> Unit,
    onOpenDownloads: () -> Unit,
    onOpenHistory: () -> Unit,
    onOpenBookmarks: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val mangaList by db.mangaList.collectAsState()
    val chaptersByManga by db.chaptersByManga.collectAsState()
    val history by db.historyEntries.collectAsState()
    val progressMap by db.progressBySeriesKey.collectAsState()
    val pairedPcs by db.pairedPcs.collectAsState()
    val transfers by db.transfers.collectAsState()
    val downloadTasks by db.downloadTasks.collectAsState()
    val updatesFeed by db.updatesFeed.collectAsState()
    val settings by db.settings.collectAsState()

    var popularMixed by remember { mutableStateOf<List<Manga>>(emptyList()) }
    var popularRefreshing by remember { mutableStateOf(true) }
    var refreshNonce by remember { mutableIntStateOf(0) }
    var checkingUpdates by remember { mutableStateOf(false) }
    var statusMessage by remember { mutableStateOf<String?>(null) }
    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(
        settings.hideNsfw,
        settings.disabledSourceNames,
        settings.selectedBrowseLanguages,
        settings.defaultCatalogSortName,
        refreshNonce
    ) {
        mangaRepo.observeDiscoverFeed(
            selectedLanguages = settings.selectedBrowseLanguages,
            hideNsfw = settings.hideNsfw,
            preferredSort = mangaRepo.resolvePreferredSortOrder(settings.defaultCatalogSortName),
            forceRefresh = refreshNonce > 0
        ).collect { feed ->
            val nonEmptyShelves = feed.sections.filter { shelf ->
                shelf.items.isNotEmpty() && (!settings.hideNsfw || !mangaRepo.isNsfwSource(shelf.source))
            }
            if (nonEmptyShelves.isNotEmpty()) {
                // Round-robin mix across working sources so users see variety & only healthy sites load
                val mixed = ArrayList<Manga>(24)
                val seenIds = HashSet<Long>()
                val maxDepth = nonEmptyShelves.maxOf { it.items.size }
                for (depth in 0 until maxDepth) {
                    for (shelf in nonEmptyShelves) {
                        val item = shelf.items.getOrNull(depth) ?: continue
                        if (settings.hideNsfw && mangaRepo.isNsfwManga(item)) continue
                        if (seenIds.add(item.id)) {
                            mixed.add(item)
                            if (mixed.size >= 24) break
                        }
                    }
                    if (mixed.size >= 24) break
                }
                popularMixed = mixed
            }
            popularRefreshing = feed.isRefreshing
        }
    }

    val activePc = remember(pairedPcs) { pairedPcs.firstOrNull { it.isActive } }
    val activeDownloads = remember(downloadTasks) {
        downloadTasks.filter { it.state in setOf("QUEUED", "DOWNLOADING") }
    }
    val activeTransfers = remember(transfers) {
        transfers.filter { it.state in setOf("QUEUED", "TRANSFERRING", "DUPLICATE_PROMPT") }
    }

    val latestContinuePair = remember(mangaList, history, progressMap) {
        val sortedProg = progressMap.values
            .filter { !it.isDeleted }
            .sortedByDescending { it.updatedAt }
        var matchManga: AndroidMangaEntity? = null
        var matchProgress = sortedProg.firstOrNull()
        if (matchProgress != null) {
            matchManga = mangaList.firstOrNull {
                it.seriesKey == matchProgress.seriesKey || it.mangaId == matchProgress.mangaId
            }
        }
        if (matchManga == null && history.isNotEmpty()) {
            val h = history.first()
            matchManga = mangaList.firstOrNull { it.mangaId == h.mangaId }
        }
        if (matchManga != null && matchProgress != null) {
            matchManga to matchProgress
        } else null
    }

    val recentlyReadManga = remember(history, mangaList) {
        val byId = mangaList.associateBy { it.mangaId }
        history.mapNotNull { byId[it.mangaId] }.distinctBy { it.mangaId }.take(12)
    }
    val favorites = remember(mangaList) { mangaList.filter { it.isFavorite }.take(12) }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        contentWindowInsets = WindowInsets(0, 0, 0, 0)
    ) { innerPad ->
    BoxWithConstraints(modifier = Modifier.fillMaxSize().padding(innerPad)) {
        val isLandscapePane = maxWidth >= 680.dp || (maxWidth > maxHeight && maxHeight < 520.dp)
        val cardW = if (isLandscapePane) 108.dp else 122.dp
        val cardH = if (isLandscapePane) 144.dp else 172.dp

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(if (isLandscapePane) 12.dp else 16.dp),
        verticalArrangement = Arrangement.spacedBy(if (isLandscapePane) 12.dp else 16.dp)
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        "Kotatsu-Redo (Fork)",
                        style = MaterialTheme.typography.titleLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = if (settings.incognitoMode) "Incognito Mode Active"
                        else if (activePc != null) "Linked to ${activePc.pcName}"
                        else "Standalone Reader & Discovery",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (settings.incognitoMode) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(0.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { refreshNonce++ }, modifier = Modifier.size(36.dp)) {
                        Icon(AppIcons.Refresh, contentDescription = "Refresh Home", modifier = Modifier.size(20.dp))
                    }
                    IconButton(onClick = onOpenSearch, modifier = Modifier.size(36.dp)) {
                        Icon(AppIcons.Search, contentDescription = "Global Search", modifier = Modifier.size(20.dp))
                    }
                    IconButton(onClick = onOpenDownloads, modifier = Modifier.size(36.dp)) {
                        val qBadge = activeDownloads.size + activeTransfers.size
                        BadgedBox(badge = { if (qBadge > 0) Badge { Text("$qBadge") } }) {
                            Icon(AppIcons.Download, contentDescription = "Downloads & Queue", modifier = Modifier.size(20.dp))
                        }
                    }
                    IconButton(onClick = onOpenBookmarks, modifier = Modifier.size(36.dp)) {
                        Icon(AppIcons.BookmarkOutline, contentDescription = "Bookmarks", modifier = Modifier.size(20.dp))
                    }
                    IconButton(onClick = onOpenDevices, modifier = Modifier.size(36.dp)) {
                        Icon(
                            AppIcons.Desktop,
                            contentDescription = "Desktop Sync",
                            tint = if (activePc != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
            }
        }

        if (statusMessage != null) {
            item {
                EditorialCard(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(statusMessage.orEmpty(), style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                        TextButton(onClick = { statusMessage = null }) { Text("Dismiss") }
                    }
                }
            }
        }

        if (latestContinuePair != null) {
            val (manga, rec) = latestContinuePair
            val chapters = chaptersByManga[manga.mangaId].orEmpty()
            val targetChapter = chapters.firstOrNull { it.chapterId == rec.chapterId }
                ?: chapters.firstOrNull { it.syncKey == rec.syncKey }
                ?: chapters.firstOrNull()
            val syncedFromOtherDevice = rec.deviceId.isNotBlank() && rec.deviceId != settings.deviceId

            item {
                EditorialCard(
                    onClick = {
                        if (targetChapter != null) {
                            onOpenReader(manga, targetChapter, rec.pageIndex)
                        } else {
                            onOpenMangaDetails(manga)
                        }
                    }
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(14.dp),
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        MangaCoverArtwork(
                            localCoverPath = manga.coverPath,
                            remoteCoverUrl = manga.remoteCoverUrl ?: rec.coverUrl,
                            title = manga.title,
                            blurNsfw = settings.blurNsfwThumbnails && manga.isNsfw,
                            modifier = Modifier.size(width = 78.dp, height = 112.dp)
                        )
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Surface(
                                    color = MaterialTheme.colorScheme.primaryContainer,
                                    shape = RoundedCornerShape(8.dp)
                                ) {
                                    Text(
                                        if (syncedFromOtherDevice) "Continue from ${rec.deviceName.ifBlank { "PC" }}"
                                        else "Continue Reading",
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onPrimaryContainer
                                    )
                                }
                            }
                            Text(
                                manga.title,
                                style = MaterialTheme.typography.titleMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                buildString {
                                    append(rec.chapterTitle.ifBlank { "Chapter ${rec.chapterNumber}" })
                                    append(" • Page ${rec.pageIndex + 1}")
                                    if (rec.totalPages > 0) append("/${rec.totalPages}")
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (rec.totalPages > 0) {
                                LinearProgressIndicator(
                                    progress = { ((rec.pageIndex + 1f) / rec.totalPages).coerceIn(0f, 1f) },
                                    modifier = Modifier.fillMaxWidth().height(5.dp)
                                )
                            }
                            @OptIn(ExperimentalLayoutApi::class)
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Button(
                                    onClick = {
                                        if (targetChapter != null) onOpenReader(manga, targetChapter, rec.pageIndex)
                                        else onOpenMangaDetails(manga)
                                    },
                                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
                                ) {
                                    Icon(AppIcons.PlayArrow, null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("Resume", maxLines = 1, softWrap = false)
                                }
                                OutlinedButton(
                                    onClick = { onOpenMangaDetails(manga) },
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                                ) {
                                    Text("Details", maxLines = 1, softWrap = false)
                                }
                            }
                        }
                    }
                }
            }
        } else {
            item {
                StatePlaceholderCard(
                    title = "Ready to Read",
                    subtitle = "Browse thousands of manga, manhwa & manhua sources or import CBZ/CBR/CB7/PDF archives.",
                    actionLabel = "Browse Sources",
                    onAction = onOpenDiscover
                )
            }
        }

        if (activeDownloads.isNotEmpty() || activeTransfers.isNotEmpty()) {
            item {
                EditorialCard(onClick = onOpenDownloads) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("Active Queue", style = MaterialTheme.typography.titleMedium)
                            Text(
                                "${activeDownloads.size} downloads • ${activeTransfers.size} PC sync",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                        val firstDl = activeDownloads.firstOrNull()
                        if (firstDl != null) {
                            Text(
                                "${firstDl.mangaTitle} — ${firstDl.chapterTitle} (${firstDl.completedPages}/${firstDl.totalPages})",
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            LinearProgressIndicator(
                                progress = { firstDl.progress },
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }
                }
            }
        }

        if (recentlyReadManga.isNotEmpty()) {
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Recently Read", style = MaterialTheme.typography.titleMedium)
                    TextButton(onClick = onOpenHistory) { Text("View All") }
                }
            }
            item {
                LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    items(recentlyReadManga, key = { it.mangaId }) { manga ->
                        val hist = history.firstOrNull { it.mangaId == manga.mangaId }
                        MangaCarouselCard(
                            title = manga.title,
                            subtitle = hist?.let { "Ch. ${it.lastChapterNumber.toInt()} • p.${it.lastPageIndex + 1}" } ?: manga.sourceName,
                            localCover = manga.coverPath,
                            remoteCover = manga.remoteCoverUrl,
                            blurNsfw = settings.blurNsfwThumbnails && manga.isNsfw,
                            onClick = { onOpenMangaDetails(manga) },
                            onRemoveRecent = {
                                val removed = db.deleteHistoryEntries(setOf(manga.mangaId))
                                if (removed.isNotEmpty()) {
                                    scope.launch {
                                        snackbarHostState.currentSnackbarData?.dismiss()
                                        var undone = false
                                        val snackJob = launch {
                                            val res = snackbarHostState.showSnackbar(
                                                message = "Removed '${manga.title}' from Recently Read",
                                                actionLabel = "Undo",
                                                duration = SnackbarDuration.Indefinite
                                            )
                                            if (res == SnackbarResult.ActionPerformed) {
                                                undone = true
                                                db.restoreHistoryEntries(removed)
                                            }
                                        }
                                        delay(3000L)
                                        if (snackJob.isActive) {
                                            snackbarHostState.currentSnackbarData?.dismiss()
                                        }
                                        snackJob.join()
                                        if (!undone && db.historyEntries.value.none { it.mangaId == manga.mangaId }) {
                                            val pc = db.pairedPcs.value.firstOrNull { it.isActive }
                                            if (pc != null && db.settings.value.syncTargetMode != AndroidSyncTargetMode.LOCAL_ONLY) {
                                                withContext(Dispatchers.IO) {
                                                    runCatching { transferManager.api.syncProgressWithPc(pc) }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        )
                    }
                }
            }
        }

        if (favorites.isNotEmpty()) {
            item {
                Text("Saved Favorites", style = MaterialTheme.typography.titleMedium)
            }
            item {
                LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    items(favorites, key = { it.mangaId }) { manga ->
                        val offlineCount = chaptersByManga[manga.mangaId].orEmpty().count { it.isLocallyAvailable }
                        MangaCarouselCard(
                            title = manga.title,
                            subtitle = if (offlineCount > 0) "$offlineCount offline ch" else manga.sourceName,
                            localCover = manga.coverPath,
                            remoteCover = manga.remoteCoverUrl,
                            blurNsfw = settings.blurNsfwThumbnails && manga.isNsfw,
                            onClick = { onOpenMangaDetails(manga) }
                        )
                    }
                }
            }
        }

        if (popularMixed.isEmpty() && popularRefreshing) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Popular Discovery", style = MaterialTheme.typography.titleMedium)
                        CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                    }
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        items(6) {
                            ShimmerBox(modifier = Modifier.size(width = cardW, height = cardH))
                        }
                    }
                }
            }
        } else if (popularMixed.isNotEmpty()) {
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        modifier = Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text("Popular Discovery", style = MaterialTheme.typography.titleMedium)
                        if (popularRefreshing) {
                            CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                        }
                    }
                    TextButton(onClick = onOpenDiscover) { Text("Explore All") }
                }
            }
            val topShelf = popularMixed.take(12)
            val secondShelf = popularMixed.drop(12)
            item {
                LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    items(topShelf, key = { "pop1_${it.source.name}_${it.id}" }) { m ->
                        val pSrc = m.source as? org.koitharu.kotatsu.parsers.model.MangaParserSource
                        val isNsfwItem = mangaRepo.isNsfwManga(m) || (pSrc != null && mangaRepo.isNsfwSource(pSrc))
                        MangaCarouselCard(
                            title = m.title,
                            subtitle = pSrc?.title ?: m.source.name,
                            localCover = null,
                            remoteCover = m.largeCoverUrl ?: m.coverUrl,
                            refererUrl = m.publicUrl,
                            blurNsfw = settings.blurNsfwThumbnails && isNsfwItem,
                            cardWidth = cardW,
                            cardHeight = cardH,
                            onClick = {
                                val entity = mangaRepo.toAndroidMangaEntity(m, db.mangaList.value.firstOrNull { it.mangaId == m.id })
                                db.upsertManga(entity)
                                onOpenMangaDetails(entity)
                            }
                        )
                    }
                }
            }
            if (secondShelf.isNotEmpty()) {
                item {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "Trending Across Sources",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        TextButton(
                            onClick = onOpenTrending,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                        ) {
                            Text("View More", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
                item {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        items(secondShelf, key = { "pop2_${it.source.name}_${it.id}" }) { m ->
                            val pSrc = m.source as? org.koitharu.kotatsu.parsers.model.MangaParserSource
                            val isNsfwItem = mangaRepo.isNsfwManga(m) || (pSrc != null && mangaRepo.isNsfwSource(pSrc))
                            MangaCarouselCard(
                                title = m.title,
                                subtitle = pSrc?.title ?: m.source.name,
                                localCover = null,
                                remoteCover = m.largeCoverUrl ?: m.coverUrl,
                                refererUrl = m.publicUrl,
                                blurNsfw = settings.blurNsfwThumbnails && isNsfwItem,
                                cardWidth = cardW,
                                cardHeight = cardH,
                                onClick = {
                                    val entity = mangaRepo.toAndroidMangaEntity(m, db.mangaList.value.firstOrNull { it.mangaId == m.id })
                                    db.upsertManga(entity)
                                    onOpenMangaDetails(entity)
                                }
                            )
                        }
                    }
                }
            }
        }

        item {
            val totalChRead = history.sumOf { it.readChapterIds.size }
            val offlineChapters = chaptersByManga.values.flatten().count { it.isLocallyAvailable }
            val colorCount = db.colorizedPages.collectAsState().value.values.sumOf { it.size }
            EditorialCard(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(14.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly
                ) {
                    StatCell("Library", mangaList.count { it.isFavorite }.toString())
                    StatCell("Ch. Read", totalChRead.toString())
                    StatCell("Offline", "$offlineChapters ch")
                    StatCell("AI Color", "$colorCount pg")
                }
            }
        }
    }
    }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MangaCarouselCard(
    title: String,
    subtitle: String,
    localCover: String?,
    remoteCover: String?,
    refererUrl: String = "",
    blurNsfw: Boolean = false,
    cardWidth: androidx.compose.ui.unit.Dp = 122.dp,
    cardHeight: androidx.compose.ui.unit.Dp = 172.dp,
    onClick: () -> Unit,
    onRemoveRecent: (() -> Unit)? = null
) {
    Column(
        modifier = Modifier
            .width(cardWidth)
            .combinedClickable(onClick = onClick, onLongClick = onRemoveRecent),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Box {
            MangaCoverArtwork(
                localCoverPath = localCover,
                remoteCoverUrl = remoteCover,
                title = title,
                refererUrl = refererUrl,
                blurNsfw = blurNsfw,
                modifier = Modifier.fillMaxWidth().height(cardHeight)
            )
            if (onRemoveRecent != null) {
                Surface(
                    onClick = onRemoveRecent,
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.86f),
                    modifier = Modifier.align(Alignment.TopEnd).padding(4.dp)
                ) {
                    Icon(
                        AppIcons.Close,
                        contentDescription = "Remove from recently read",
                        modifier = Modifier.padding(4.dp).size(14.dp)
                    )
                }
            }
        }
        Text(
            title,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
        Text(
            subtitle,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun StatCell(label: String, value: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
