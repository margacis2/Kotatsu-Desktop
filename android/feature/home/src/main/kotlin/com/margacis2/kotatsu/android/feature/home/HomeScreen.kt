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
import kotlinx.coroutines.launch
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

    var popularPreview by remember { mutableStateOf<List<Manga>>(emptyList()) }
    var checkingUpdates by remember { mutableStateOf(false) }
    var statusMessage by remember { mutableStateOf<String?>(null) }
    var pendingClearHistory by remember { mutableStateOf(false) }
    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(Unit) {
        if (popularPreview.isEmpty()) {
            val src = mangaRepo.getDefaultBrowseSource()
            popularPreview = mangaRepo.browseManga(src, offset = 0).items.take(10)
        }
    }

    val activePc = pairedPcs.firstOrNull { it.isActive }
    val activeDownloads = downloadTasks.filter { it.state in setOf("QUEUED", "DOWNLOADING") }
    val activeTransfers = transfers.filter { it.state in setOf("QUEUED", "TRANSFERRING", "DUPLICATE_PROMPT") }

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
    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(innerPad),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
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
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    IconButton(onClick = onOpenSearch) {
                        Icon(AppIcons.Search, contentDescription = "Global Search")
                    }
                    IconButton(onClick = onOpenBookmarks) {
                        Icon(AppIcons.BookmarkOutline, contentDescription = "Bookmarks")
                    }
                    IconButton(onClick = onOpenDevices) {
                        Icon(
                            AppIcons.Desktop,
                            contentDescription = "Desktop Sync",
                            tint = if (activePc != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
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

        if (updatesFeed.isNotEmpty() || favorites.isNotEmpty()) {
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        if (updatesFeed.isNotEmpty()) "Latest Updates (${updatesFeed.size})" else "Favorite Updates",
                        style = MaterialTheme.typography.titleMedium
                    )
                    TextButton(
                        enabled = !checkingUpdates,
                        onClick = {
                            scope.launch {
                                checkingUpdates = true
                                val hits = runCatching { mangaRepo.checkFavoritesForUpdates() }.getOrDefault(0)
                                checkingUpdates = false
                                statusMessage = if (hits > 0) "Found $hits series with new chapters." else "All favorites up to date."
                            }
                        }
                    ) {
                        Icon(AppIcons.Sync, null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(if (checkingUpdates) "Checking..." else "Check Now")
                    }
                }
            }
        }

        if (updatesFeed.isNotEmpty()) {
            item {
                LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    items(updatesFeed.take(12), key = { it.id }) { item ->
                        val linkedManga = mangaList.firstOrNull { it.mangaId == item.mangaId }
                        MangaCarouselCard(
                            title = item.mangaTitle,
                            subtitle = "+${item.newChaptersCount} ch • ${item.latestChapterTitle}",
                            localCover = linkedManga?.coverPath,
                            remoteCover = item.coverUrl ?: linkedManga?.remoteCoverUrl,
                            onClick = { linkedManga?.let(onOpenMangaDetails) }
                        )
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
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = { pendingClearHistory = true }) {
                            Text("Clear", color = MaterialTheme.colorScheme.error)
                        }
                        TextButton(onClick = onOpenHistory) { Text("View All") }
                    }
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
                            onClick = { onOpenMangaDetails(manga) },
                            onRemoveRecent = {
                                val removed = db.deleteHistoryEntries(setOf(manga.mangaId))
                                if (removed.isNotEmpty()) {
                                    scope.launch {
                                        snackbarHostState.currentSnackbarData?.dismiss()
                                        val res = snackbarHostState.showSnackbar("Removed '${manga.title}' from Recently Read", "Undo")
                                        if (res == SnackbarResult.ActionPerformed) {
                                            db.restoreHistoryEntries(removed)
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
                            onClick = { onOpenMangaDetails(manga) }
                        )
                    }
                }
            }
        }

        if (popularPreview.isNotEmpty()) {
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Popular Discovery", style = MaterialTheme.typography.titleMedium)
                    TextButton(onClick = onOpenDiscover) { Text("Explore") }
                }
            }
            item {
                val safePopular = remember(popularPreview) { popularPreview.distinctBy { it.id } }
                LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    items(safePopular, key = { "${it.source.name}_${it.id}" }) { m ->
                        MangaCarouselCard(
                            title = m.title,
                            subtitle = m.source.name,
                            localCover = null,
                            remoteCover = m.largeCoverUrl ?: m.coverUrl,
                            refererUrl = m.publicUrl,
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

    if (pendingClearHistory) {
        AlertDialog(
            onDismissRequest = { pendingClearHistory = false },
            title = { Text("Clear Recently Read?") },
            text = { Text("This clears all reading history (${history.size} entries) while keeping favorites, bookmarks, and downloaded CBZ chapters intact.") },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    onClick = {
                        pendingClearHistory = false
                        val removed = db.clearAllHistory()
                        if (removed.isNotEmpty()) {
                            scope.launch {
                                val res = snackbarHostState.showSnackbar("Cleared reading history", "Undo")
                                if (res == SnackbarResult.ActionPerformed) db.restoreHistoryEntries(removed)
                            }
                        }
                    }
                ) { Text("Clear") }
            },
            dismissButton = { TextButton(onClick = { pendingClearHistory = false }) { Text("Cancel") } }
        )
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
    onClick: () -> Unit,
    onRemoveRecent: (() -> Unit)? = null
) {
    Column(
        modifier = Modifier
            .width(122.dp)
            .combinedClickable(onClick = onClick, onLongClick = onRemoveRecent),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Box {
            MangaCoverArtwork(
                localCoverPath = localCover,
                remoteCoverUrl = remoteCover,
                title = title,
                refererUrl = refererUrl,
                modifier = Modifier.fillMaxWidth().height(172.dp)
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
