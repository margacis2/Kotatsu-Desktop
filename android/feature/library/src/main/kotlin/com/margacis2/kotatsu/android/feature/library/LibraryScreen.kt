package com.margacis2.kotatsu.android.feature.library

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.margacis2.kotatsu.android.core.ai.AndroidColorizationManager
import com.margacis2.kotatsu.android.core.common.*
import com.margacis2.kotatsu.android.core.database.KotatsuAndroidDatabase
import com.margacis2.kotatsu.android.core.design.*
import com.margacis2.kotatsu.android.core.downloads.DownloadRepository
import com.margacis2.kotatsu.android.core.sync.TransferManager
import com.margacis2.kotatsu.companion.core.CompanionCatalogMangaDto
import com.margacis2.kotatsu.companion.core.SharedTrackersClient
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun LibraryScreen(
    db: KotatsuAndroidDatabase,
    downloadRepo: DownloadRepository,
    transferManager: TransferManager,
    colorManager: AndroidColorizationManager,
    onOpenMangaDetails: (AndroidMangaEntity) -> Unit,
    onManageCategories: () -> Unit,
    onOpenDownloads: () -> Unit,
    onOpenDevices: () -> Unit = {},
    onOpenTrackersSettings: () -> Unit = {}
) {
    val scope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current
    val settings by db.settings.collectAsState()
    val mangaList by db.mangaList.collectAsState()
    val chaptersMap by db.chaptersByManga.collectAsState()
    val history by db.historyEntries.collectAsState()
    val categories by db.categories.collectAsState()
    val colorPages by db.colorizedPages.collectAsState()
    val pairedPcs by db.pairedPcs.collectAsState()
    val trackerLinks by db.trackerLinks.collectAsState()
    val downloadTasks by db.downloadTasks.collectAsState()

    var query by remember { mutableStateOf("") }
    var selectedCategoryId by remember { mutableStateOf<String?>(null) }
    var statusFilter by remember { mutableStateOf(LibraryStatusFilter.ALL) }
    var trackedOnlyFilter by remember { mutableStateOf(false) }
    var selectedIds by remember { mutableStateOf<Set<Long>>(emptySet()) }
    var statusBanner by remember { mutableStateOf<String?>(null) }

    var showPcCatalogSheet by remember { mutableStateOf(false) }
    var showTrackersSheet by remember { mutableStateOf(false) }
    var pcCatalog by remember { mutableStateOf<List<CompanionCatalogMangaDto>>(emptyList()) }
    var loadingPcCatalog by remember { mutableStateOf(false) }
    var syncingToPc by remember { mutableStateOf(false) }
    var tabletInspectedId by remember { mutableStateOf<Long?>(null) }

    val archivePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris: List<Uri> ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        scope.launch {
            var okCount = 0
            var lastErr: String? = null
            uris.forEach { uri ->
                transferManager.api.importLocalCbzFromUri(uri)
                    .onSuccess { okCount++ }
                    .onFailure { lastErr = it.message }
            }
            statusBanner = when {
                okCount > 0 && lastErr == null -> "Imported $okCount local archive(s) into Library."
                okCount > 0 -> "Imported $okCount archive(s); skipped 1 (${lastErr.orEmpty()})."
                else -> "Import failed: ${lastErr ?: "Unsupported file"}"
            }
        }
    }

    val activePc = pairedPcs.firstOrNull { it.isActive }
    val trackerLinksByManga = remember(trackerLinks) { trackerLinks.groupBy { it.mangaId } }
    val histById = remember(history) { history.associateBy { it.mangaId } }

    val filteredManga = remember(
        mangaList, chaptersMap, histById, colorPages, trackerLinksByManga,
        query, selectedCategoryId, statusFilter, trackedOnlyFilter, settings.librarySort
    ) {
        val colorKeys = colorPages.keys
        val list = mangaList.filter { m ->
            val inFavOrLocal = m.isFavorite || chaptersMap[m.mangaId].orEmpty().any { it.isLocallyAvailable }
            if (!inFavOrLocal) return@filter false
            val qOk = query.isBlank() || m.title.contains(query, ignoreCase = true)
            val catOk = selectedCategoryId == null || selectedCategoryId in m.categories
            val chs = chaptersMap[m.mangaId].orEmpty()
            val readCount = histById[m.mangaId]?.readChapterIds?.size ?: 0
            val trackOk = !trackedOnlyFilter || trackerLinksByManga[m.mangaId].orEmpty().isNotEmpty()
            val statusOk = when (statusFilter) {
                LibraryStatusFilter.ALL -> true
                LibraryStatusFilter.READING -> histById[m.mangaId] != null && readCount < chs.size
                LibraryStatusFilter.COMPLETED -> chs.isNotEmpty() && readCount >= chs.size
                LibraryStatusFilter.UNREAD -> chs.isEmpty() || readCount < chs.size
                LibraryStatusFilter.DOWNLOADED -> chs.any { it.isLocallyAvailable }
                LibraryStatusFilter.COLORIZED -> chs.any { ch -> colorKeys.any { it.contains(ch.chapterId.toString()) } }
            }
            qOk && catOk && trackOk && statusOk
        }
        when (settings.librarySort) {
            "ALPHA" -> list.sortedBy { it.title.lowercase() }
            "ADDED" -> list.sortedByDescending { it.addedAt }
            else -> list.sortedByDescending { histById[it.mangaId]?.updatedAt ?: it.updatedAt }
        }
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val isLandscapePane = maxWidth >= 680.dp || (maxWidth > maxHeight && maxHeight < 520.dp)
        val isTablet = maxWidth >= 600.dp
        val splitPane = isLandscapePane && selectedIds.isEmpty() && filteredManga.isNotEmpty()
        val inspectedManga = remember(filteredManga, tabletInspectedId) {
            filteredManga.firstOrNull { it.mangaId == tabletInspectedId } ?: filteredManga.firstOrNull()
        }

        Column(modifier = Modifier.fillMaxSize()) {
            TopAppBar(
                windowInsets = WindowInsets(0, 0, 0, 0),
                title = {
                    Column {
                        Text(
                            if (selectedIds.isNotEmpty()) "${selectedIds.size} selected" else "Library (${filteredManga.size})",
                            style = if (isLandscapePane) MaterialTheme.typography.titleMedium else MaterialTheme.typography.titleLarge,
                            maxLines = 1
                        )
                        if (selectedIds.isEmpty()) {
                            Text(
                                buildString {
                                    append("${trackerLinks.size} tracked")
                                    if (activePc != null) append(" • Synced: ${activePc.pcName}")
                                    else append(" • Local")
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = if (activePc != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1
                            )
                        }
                    }
                },
                actions = {
                    if (selectedIds.isNotEmpty()) {
                        TextButton(onClick = { selectedIds = filteredManga.map { it.mangaId }.toSet() }) { Text("All") }
                        TextButton(onClick = {
                            selectedIds.forEach { mId ->
                                val m = mangaList.firstOrNull { it.mangaId == mId } ?: return@forEach
                                val offline = chaptersMap[mId].orEmpty().filter { it.isLocallyAvailable }
                                if (activePc != null) offline.forEach { transferManager.sendChapterToPc(activePc, m, it) }
                            }
                            selectedIds = emptySet()
                            statusBanner = if (activePc != null) "Sent offline CBZs to ${activePc.pcName}." else "Pair a PC first in Desktop Sync."
                        }) { Text("To PC") }
                        TextButton(onClick = {
                            selectedIds.forEach { mId ->
                                val m = mangaList.firstOrNull { it.mangaId == mId } ?: return@forEach
                                if (m.isFavorite) db.toggleFavorite(m)
                            }
                            selectedIds = emptySet()
                        }) { Text("Remove") }
                        IconButton(onClick = { selectedIds = emptySet() }) { Icon(AppIcons.Close, "Clear Selection") }
                    } else {
                        if (isLandscapePane) {
                            TextButton(onClick = { showTrackersSheet = true }) {
                                Text("Trackers (${trackerLinks.size})", maxLines = 1)
                            }
                        } else {
                            IconButton(onClick = { showTrackersSheet = true }) {
                                BadgedBox(badge = {
                                    if (trackerLinks.isNotEmpty()) Badge { Text("${trackerLinks.size}") }
                                }) {
                                    Icon(AppIcons.Sync, contentDescription = "Trackers (${trackerLinks.size})")
                                }
                            }
                        }
                        IconButton(onClick = onOpenDownloads) {
                            val activeDlCount = downloadTasks.count { it.state in setOf("QUEUED", "DOWNLOADING") }
                            BadgedBox(badge = { if (activeDlCount > 0) Badge { Text("$activeDlCount") } }) {
                                Icon(AppIcons.Download, contentDescription = "Downloads & Queue")
                            }
                        }
                        IconButton(onClick = {
                            if (activePc != null) {
                                showPcCatalogSheet = true
                                scope.launch {
                                    loadingPcCatalog = true
                                    transferManager.api.fetchPcCatalog(activePc).onSuccess { pcCatalog = it }
                                    loadingPcCatalog = false
                                }
                            } else {
                                onOpenDevices()
                            }
                        }) {
                            Icon(
                                AppIcons.Desktop,
                                contentDescription = if (activePc != null) "PC Library & Sync" else "Connect PC",
                                tint = if (activePc != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (isLandscapePane) {
                            IconButton(onClick = { archivePicker.launch(arrayOf("*/*")) }) {
                                Icon(AppIcons.Folder, contentDescription = "Import Archive")
                            }
                            IconButton(onClick = {
                                db.updateSettings(settings.copy(libraryListView = !settings.libraryListView))
                            }) {
                                Icon(if (settings.libraryListView) AppIcons.Grid else AppIcons.ListView, "Toggle View")
                            }
                            IconButton(onClick = onManageCategories) {
                                Icon(AppIcons.Category, "Categories")
                            }
                        } else {
                            var showLibMenu by remember { mutableStateOf(false) }
                            Box {
                                IconButton(onClick = { showLibMenu = true }) {
                                    Icon(AppIcons.MoreVert, contentDescription = "More library actions")
                                }
                                DropdownMenu(
                                    expanded = showLibMenu,
                                    onDismissRequest = { showLibMenu = false }
                                ) {
                                    DropdownMenuItem(
                                        text = { Text("Import Archive (CBZ/PDF)") },
                                        leadingIcon = { Icon(AppIcons.Folder, null) },
                                        onClick = {
                                            showLibMenu = false
                                            archivePicker.launch(arrayOf("*/*"))
                                        }
                                    )
                                    DropdownMenuItem(
                                        text = { Text(if (settings.libraryListView) "Switch to Grid View" else "Switch to List View") },
                                        leadingIcon = { Icon(if (settings.libraryListView) AppIcons.Grid else AppIcons.ListView, null) },
                                        onClick = {
                                            showLibMenu = false
                                            db.updateSettings(settings.copy(libraryListView = !settings.libraryListView))
                                        }
                                    )
                                    DropdownMenuItem(
                                        text = { Text("Manage Categories") },
                                        leadingIcon = { Icon(AppIcons.Category, null) },
                                        onClick = {
                                            showLibMenu = false
                                            onManageCategories()
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
            )

            Column(
                modifier = Modifier.padding(horizontal = if (isLandscapePane) 12.dp else 16.dp),
                verticalArrangement = Arrangement.spacedBy(if (isLandscapePane) 4.dp else 6.dp)
            ) {
                if (isLandscapePane) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedTextField(
                            value = query,
                            onValueChange = { query = it },
                            placeholder = { Text("Filter library...") },
                            singleLine = true,
                            trailingIcon = if (query.isNotEmpty()) {
                                {
                                    IconButton(onClick = { query = "" }) { Icon(AppIcons.Close, "Clear") }
                                }
                            } else null,
                            modifier = Modifier.weight(0.42f)
                        )
                        LazyRow(
                            modifier = Modifier.weight(0.58f),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            item {
                                FilterChip(
                                    selected = trackedOnlyFilter,
                                    onClick = { trackedOnlyFilter = !trackedOnlyFilter },
                                    label = { Text("Tracked", maxLines = 1) }
                                )
                            }
                            items(LibraryStatusFilter.entries) { st ->
                                FilterChip(
                                    selected = statusFilter == st,
                                    onClick = { statusFilter = st },
                                    label = { Text(st.label, maxLines = 1) }
                                )
                            }
                            item {
                                val nextSort = when (settings.librarySort) {
                                    "RECENT" -> "ALPHA"
                                    "ALPHA" -> "ADDED"
                                    else -> "RECENT"
                                }
                                AssistChip(
                                    onClick = { db.updateSettings(settings.copy(librarySort = nextSort)) },
                                    label = { Text("Sort: ${settings.librarySort.lowercase().replaceFirstChar { it.uppercase() }}", maxLines = 1) }
                                )
                            }
                            items(categories, key = { it.id }) { cat ->
                                FilterChip(
                                    selected = selectedCategoryId == cat.id,
                                    onClick = { selectedCategoryId = if (selectedCategoryId == cat.id) null else cat.id },
                                    label = { Text(cat.name, maxLines = 1) }
                                )
                            }
                        }
                    }
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedTextField(
                            value = query,
                            onValueChange = { query = it },
                            placeholder = { Text("Search library & archives...") },
                            singleLine = true,
                            trailingIcon = if (query.isNotEmpty()) {
                                {
                                    IconButton(onClick = { query = "" }) { Icon(AppIcons.Close, "Clear") }
                                }
                            } else null,
                            modifier = Modifier.weight(1f)
                        )
                        val nextSort = when (settings.librarySort) {
                            "RECENT" -> "ALPHA"
                            "ALPHA" -> "ADDED"
                            else -> "RECENT"
                        }
                        FilledTonalButton(
                            onClick = { db.updateSettings(settings.copy(librarySort = nextSort)) },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 12.dp)
                        ) {
                            Text(
                                when (settings.librarySort) {
                                    "ALPHA" -> "A-Z"
                                    "ADDED" -> "New"
                                    else -> "Recent"
                                },
                                maxLines = 1
                            )
                        }
                    }
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        item {
                            FilterChip(
                                selected = selectedCategoryId == null && !trackedOnlyFilter && statusFilter == LibraryStatusFilter.ALL,
                                onClick = {
                                    selectedCategoryId = null
                                    trackedOnlyFilter = false
                                    statusFilter = LibraryStatusFilter.ALL
                                },
                                label = { Text("All") }
                            )
                        }
                        item {
                            FilterChip(
                                selected = trackedOnlyFilter,
                                onClick = { trackedOnlyFilter = !trackedOnlyFilter },
                                label = { Text("Tracked (${trackerLinks.distinctBy { it.mangaId }.size})") }
                            )
                        }
                        items(LibraryStatusFilter.entries.filter { it != LibraryStatusFilter.ALL }) { st ->
                            FilterChip(
                                selected = statusFilter == st,
                                onClick = { statusFilter = if (statusFilter == st) LibraryStatusFilter.ALL else st },
                                label = { Text(st.label) }
                            )
                        }
                        items(categories, key = { it.id }) { cat ->
                            FilterChip(
                                selected = selectedCategoryId == cat.id,
                                onClick = { selectedCategoryId = if (selectedCategoryId == cat.id) null else cat.id },
                                label = { Text(cat.name) }
                            )
                        }
                    }
                }

                if (statusBanner != null) {
                    EditorialCard(modifier = Modifier.fillMaxWidth().animateContentSize()) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(statusBanner.orEmpty(), style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                            TextButton(onClick = { statusBanner = null }) { Text("OK") }
                        }
                    }
                }
            }

            Row(modifier = Modifier.weight(1f).fillMaxWidth()) {
                Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
                    if (filteredManga.isEmpty()) {
                        Box(Modifier.fillMaxSize().padding(16.dp), contentAlignment = Alignment.Center) {
                            StatePlaceholderCard(
                                title = "Library Empty",
                                subtitle = "Favorite manga from Browse/Search or import CBZ, CBR, CB7, CBT, or PDF archives.",
                                actionLabel = "Import Archive",
                                onAction = { archivePicker.launch(arrayOf("*/*")) }
                            )
                        }
                    } else if (settings.libraryListView) {
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            items(filteredManga, key = { it.mangaId }) { m ->
                                val chs = chaptersMap[m.mangaId].orEmpty()
                                val offlineCh = chs.count { it.isLocallyAvailable }
                                val readCount = histById[m.mangaId]?.readChapterIds?.size ?: 0
                                val mTrackers = trackerLinksByManga[m.mangaId].orEmpty()
                                val selected = m.mangaId in selectedIds
                                val isInspected = splitPane && inspectedManga?.mangaId == m.mangaId
                                EditorialCard(cornerRadius = 12.dp) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .combinedClickable(
                                                onClick = {
                                                    if (selectedIds.isNotEmpty()) {
                                                        selectedIds = if (selected) selectedIds - m.mangaId else selectedIds + m.mangaId
                                                    } else if (splitPane) {
                                                        tabletInspectedId = m.mangaId
                                                    } else onOpenMangaDetails(m)
                                                },
                                                onLongClick = {
                                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                                    selectedIds = if (selected) selectedIds - m.mangaId else selectedIds + m.mangaId
                                                }
                                            )
                                            .padding(10.dp),
                                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        MangaCoverArtwork(
                                            localCoverPath = m.coverPath,
                                            remoteCoverUrl = m.remoteCoverUrl,
                                            title = m.title,
                                            refererUrl = m.publicUrl,
                                            modifier = Modifier.size(width = 52.dp, height = 74.dp)
                                        )
                                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                            Text(
                                                m.title,
                                                style = MaterialTheme.typography.titleSmall,
                                                fontWeight = if (isInspected) FontWeight.Bold else FontWeight.SemiBold,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            Text(
                                                buildString {
                                                    append(m.sourceName)
                                                    if (chs.isNotEmpty()) append(" • $readCount/${chs.size} read")
                                                    if (offlineCh > 0) append(" • $offlineCh CBZ")
                                                },
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                            if (mTrackers.isNotEmpty()) {
                                                Text(
                                                    "Tracked: " + mTrackers.joinToString(", ") {
                                                        "${SharedTrackersClient.trackerLabel(it.trackerId)} Ch.${it.lastSyncedChapter}"
                                                    },
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.primary
                                                )
                                            }
                                        }
                                        if (selected) {
                                            Checkbox(checked = true, onCheckedChange = { selectedIds = selectedIds - m.mangaId })
                                        }
                                    }
                                }
                            }
                        }
                    } else {
                        LazyVerticalGrid(
                            columns = GridCells.Adaptive(if (isLandscapePane) 114.dp else if (isTablet) 136.dp else 112.dp),
                            contentPadding = PaddingValues(12.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                            modifier = Modifier.fillMaxSize()
                        ) {
                            items(filteredManga, key = { it.mangaId }) { m ->
                                val selected = m.mangaId in selectedIds
                                val chs = chaptersMap[m.mangaId].orEmpty()
                                val offlineCh = chs.count { it.isLocallyAvailable }
                                val readCount = histById[m.mangaId]?.readChapterIds?.size ?: 0
                                val progress = if (chs.isNotEmpty()) (readCount.toFloat() / chs.size.toFloat()).coerceIn(0f, 1f) else 0f
                                val mTrackers = trackerLinksByManga[m.mangaId].orEmpty()

                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .combinedClickable(
                                            onClick = {
                                                if (selectedIds.isNotEmpty()) {
                                                    selectedIds = if (selected) selectedIds - m.mangaId else selectedIds + m.mangaId
                                                } else if (splitPane) {
                                                    tabletInspectedId = m.mangaId
                                                } else onOpenMangaDetails(m)
                                            },
                                            onLongClick = {
                                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                                selectedIds = if (selected) selectedIds - m.mangaId else selectedIds + m.mangaId
                                            }
                                        ),
                                    verticalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .aspectRatio(0.68f)
                                            .clip(RoundedCornerShape(12.dp))
                                    ) {
                                        MangaCoverArtwork(
                                            localCoverPath = m.coverPath,
                                            remoteCoverUrl = m.remoteCoverUrl,
                                            title = m.title,
                                            refererUrl = m.publicUrl,
                                            modifier = Modifier.fillMaxSize()
                                        )
                                        Row(
                                            modifier = Modifier.align(Alignment.TopStart).padding(6.dp),
                                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                                        ) {
                                            if (offlineCh > 0) {
                                                Surface(
                                                    shape = RoundedCornerShape(6.dp),
                                                    color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.92f)
                                                ) {
                                                    Text(
                                                        "$offlineCh CBZ",
                                                        style = MaterialTheme.typography.labelSmall,
                                                        modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp)
                                                    )
                                                }
                                            }
                                            if (mTrackers.isNotEmpty()) {
                                                Surface(
                                                    shape = RoundedCornerShape(6.dp),
                                                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.92f)
                                                ) {
                                                    Text(
                                                        "${mTrackers.size} Tracked",
                                                        style = MaterialTheme.typography.labelSmall,
                                                        modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp)
                                                    )
                                                }
                                            }
                                        }
                                        if (selected) {
                                            Surface(
                                                color = MaterialTheme.colorScheme.primary,
                                                shape = RoundedCornerShape(8.dp),
                                                modifier = Modifier.align(Alignment.TopEnd).padding(6.dp)
                                            ) {
                                                Icon(
                                                    AppIcons.Check,
                                                    contentDescription = "Selected",
                                                    tint = MaterialTheme.colorScheme.onPrimary,
                                                    modifier = Modifier.padding(3.dp).size(14.dp)
                                                )
                                            }
                                        }
                                        if (progress > 0f) {
                                            LinearProgressIndicator(
                                                progress = { progress },
                                                modifier = Modifier.fillMaxWidth().height(4.dp).align(Alignment.BottomCenter)
                                            )
                                        }
                                    }
                                    Text(
                                        m.title,
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }
                }

                if (splitPane && inspectedManga != null) {
                    val m = inspectedManga
                    val mChapters = chaptersMap[m.mangaId].orEmpty()
                    val offlineCh = mChapters.count { it.isLocallyAvailable }
                    val readCount = histById[m.mangaId]?.readChapterIds?.size ?: 0
                    val mTrackers = trackerLinksByManga[m.mangaId].orEmpty()

                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier.width(306.dp).fillMaxHeight()
                    ) {
                        Column(
                            modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                MangaCoverArtwork(
                                    localCoverPath = m.coverPath,
                                    remoteCoverUrl = m.remoteCoverUrl,
                                    title = m.title,
                                    refererUrl = m.publicUrl,
                                    modifier = Modifier.size(width = 76.dp, height = 108.dp)
                                )
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(m.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    Text("${m.sourceName}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                                    Text("Read $readCount / ${mChapters.size} ch", style = MaterialTheme.typography.labelSmall)
                                    if (offlineCh > 0) {
                                        Text("$offlineCh offline CBZ ready", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.secondary)
                                    }
                                }
                            }

                            EditorialCard(cornerRadius = 12.dp) {
                                Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                        Text("Reading Trackers", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                                        TextButton(onClick = { showTrackersSheet = true }, contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)) {
                                            Text("View All")
                                        }
                                    }
                                    if (mTrackers.isEmpty()) {
                                        Text("Not linked yet. Open Series Details -> Track.", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    } else {
                                        mTrackers.forEach { link ->
                                            Text(
                                                "${SharedTrackersClient.trackerLabel(link.trackerId)} • Ch.${link.lastSyncedChapter} (${link.statusName})",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.primary
                                            )
                                        }
                                    }
                                }
                            }

                            Button(onClick = { onOpenMangaDetails(m) }, modifier = Modifier.fillMaxWidth()) {
                                Text("Open Series Details")
                            }

                            if (activePc != null) {
                                OutlinedButton(
                                    enabled = !syncingToPc,
                                    onClick = {
                                        scope.launch {
                                            syncingToPc = true
                                            transferManager.api.syncProgressWithPc(activePc)
                                                .onSuccess { statusBanner = "Synced reading progress with ${activePc.pcName}." }
                                                .onFailure { err -> statusBanner = "Sync failed: ${err.message}" }
                                            if (offlineCh > 0) {
                                                mChapters.filter { it.isLocallyAvailable }.forEach {
                                                    transferManager.sendChapterToPc(activePc, m, it)
                                                }
                                                statusBanner = "Synced progress & queued $offlineCh CBZ(s) to ${activePc.pcName}."
                                            }
                                            syncingToPc = false
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Icon(AppIcons.Sync, null, Modifier.size(16.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text(if (offlineCh > 0) "Sync & Send CBZ to ${activePc.pcName}" else "Sync Progress to ${activePc.pcName}")
                                }
                            } else {
                                OutlinedButton(onClick = onOpenDevices, modifier = Modifier.fillMaxWidth()) {
                                    Text("Connect PC to Sync")
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showTrackersSheet) {
        ModalBottomSheet(onDismissRequest = { showTrackersSheet = false }) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("Manga Trackers & Sync", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        Text(
                            "${trackerLinks.size} linked tracker entries across your library",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    TextButton(onClick = {
                        showTrackersSheet = false
                        onOpenTrackersSettings()
                    }) { Text("Accounts") }
                }

                if (activePc != null) {
                    Button(
                        enabled = !syncingToPc,
                        onClick = {
                            scope.launch {
                                syncingToPc = true
                                transferManager.api.syncProgressWithPc(activePc)
                                    .onSuccess { statusBanner = "Synced ${it.mergedRecords.size} series & tracker records with ${activePc.pcName}." }
                                    .onFailure { statusBanner = "PC sync failed: ${it.message}" }
                                syncingToPc = false
                                showTrackersSheet = false
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(AppIcons.Sync, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Sync All Progress & Trackers to ${activePc.pcName}")
                    }
                } else {
                    OutlinedButton(
                        onClick = {
                            showTrackersSheet = false
                            onOpenDevices()
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Connect Windows PC for Cross-Device Sync")
                    }
                }

                if (trackerLinks.isEmpty()) {
                    StatePlaceholderCard(
                        title = "No Linked Trackers Yet",
                        subtitle = "Connect AniList, MyAnimeList, Kitsu, or Shikimori in Accounts, then tap 'Track' inside any manga page."
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier.heightIn(max = 320.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items(trackerLinks, key = { it.id }) { link ->
                            val linkedManga = mangaList.firstOrNull { it.mangaId == link.mangaId }
                            EditorialCard(
                                onClick = {
                                    linkedManga?.let {
                                        showTrackersSheet = false
                                        onOpenMangaDetails(it)
                                    }
                                },
                                cornerRadius = 12.dp
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(12.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(linkedManga?.title ?: link.remoteTitle, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        Text(
                                            "${SharedTrackersClient.trackerLabel(link.trackerId)} • Ch.${link.lastSyncedChapter} • ${link.statusName}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.primary
                                        )
                                    }
                                    if (link.pendingSync) {
                                        Badge { Text("Pending") }
                                    }
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(16.dp))
            }
        }
    }

    if (showPcCatalogSheet && activePc != null) {
        ModalBottomSheet(onDismissRequest = { showPcCatalogSheet = false }) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("${activePc.pcName} Library (${pcCatalog.size})", style = MaterialTheme.typography.titleMedium)
                    Row {
                        TextButton(
                            enabled = !syncingToPc,
                            onClick = {
                                scope.launch {
                                    syncingToPc = true
                                    transferManager.api.syncProgressWithPc(activePc)
                                        .onSuccess { statusBanner = "Synced ${it.mergedRecords.size} reading records with ${activePc.pcName}." }
                                        .onFailure { statusBanner = "Sync failed: ${it.message}" }
                                    syncingToPc = false
                                }
                            }
                        ) { Text("Sync Progress") }
                        TextButton(onClick = { showPcCatalogSheet = false; onOpenDownloads() }) { Text("Transfers") }
                    }
                }
                if (loadingPcCatalog) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                LazyColumn(
                    modifier = Modifier.heightIn(max = 360.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(pcCatalog, key = { it.mangaId }) { pcManga ->
                        EditorialCard {
                            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(pcManga.title, style = MaterialTheme.typography.titleSmall)
                                Text(
                                    "${pcManga.chapters.size} chapters • ${FormatUtils.formatSizeBytes(pcManga.totalSizeBytes)}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Button(onClick = {
                                    pcManga.chapters.forEach { ch ->
                                        transferManager.startPullChapterFromPc(
                                            pc = activePc,
                                            mangaId = pcManga.mangaId,
                                            chapterId = ch.chapterId,
                                            mangaTitle = pcManga.title,
                                            chapterTitle = ch.title
                                        )
                                    }
                                    statusBanner = "Pulling ${pcManga.chapters.size} chapter(s) from ${activePc.pcName}."
                                    showPcCatalogSheet = false
                                }) {
                                    Icon(AppIcons.Download, null, Modifier.size(16.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Pull All Chapters to Phone")
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(16.dp))
            }
        }
    }
}
