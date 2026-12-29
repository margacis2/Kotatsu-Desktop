package com.margacis2.kotatsu.android.feature.library

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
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
import com.margacis2.kotatsu.android.core.downloads.DownloadRepository
import com.margacis2.kotatsu.android.core.sync.TransferManager
import com.kishore.kotatsu.companion.core.CompanionCatalogMangaDto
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
    onOpenDownloads: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val settings by db.settings.collectAsState()
    val mangaList by db.mangaList.collectAsState()
    val chaptersMap by db.chaptersByManga.collectAsState()
    val history by db.historyEntries.collectAsState()
    val categories by db.categories.collectAsState()
    val colorPages by db.colorizedPages.collectAsState()
    val pairedPcs by db.pairedPcs.collectAsState()

    var query by remember { mutableStateOf("") }
    var selectedCategoryId by remember { mutableStateOf<String?>(null) }
    var statusFilter by remember { mutableStateOf(LibraryStatusFilter.ALL) }
    var selectedIds by remember { mutableStateOf<Set<Long>>(emptySet()) }
    var statusBanner by remember { mutableStateOf<String?>(null) }

    var showPcCatalogSheet by remember { mutableStateOf(false) }
    var pcCatalog by remember { mutableStateOf<List<CompanionCatalogMangaDto>>(emptyList()) }
    var loadingPcCatalog by remember { mutableStateOf(false) }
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
    val filteredManga = remember(mangaList, chaptersMap, history, colorPages, query, selectedCategoryId, statusFilter, settings.librarySort) {
        val histById = history.associateBy { it.mangaId }
        val colorKeys = colorPages.keys
        val list = mangaList.filter { m ->
            val inFavOrLocal = m.isFavorite || chaptersMap[m.mangaId].orEmpty().any { it.isLocallyAvailable }
            if (!inFavOrLocal) return@filter false
            val qOk = query.isBlank() || m.title.contains(query, ignoreCase = true)
            val catOk = selectedCategoryId == null || selectedCategoryId in m.categories
            val chs = chaptersMap[m.mangaId].orEmpty()
            val readCount = histById[m.mangaId]?.readChapterIds?.size ?: 0
            val statusOk = when (statusFilter) {
                LibraryStatusFilter.ALL -> true
                LibraryStatusFilter.READING -> histById[m.mangaId] != null && readCount < chs.size
                LibraryStatusFilter.COMPLETED -> chs.isNotEmpty() && readCount >= chs.size
                LibraryStatusFilter.UNREAD -> chs.isEmpty() || readCount < chs.size
                LibraryStatusFilter.DOWNLOADED -> chs.any { it.isLocallyAvailable }
                LibraryStatusFilter.COLORIZED -> chs.any { ch -> colorKeys.any { it.contains(ch.chapterId.toString()) } }
            }
            qOk && catOk && statusOk
        }
        when (settings.librarySort) {
            "ALPHA" -> list.sortedBy { it.title.lowercase() }
            "ADDED" -> list.sortedByDescending { it.addedAt }
            else -> list.sortedByDescending { histById[it.mangaId]?.updatedAt ?: it.updatedAt }
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        TopAppBar(
            title = {
                Text(
                    if (selectedIds.isNotEmpty()) "${selectedIds.size} selected" else "Library (${filteredManga.size})",
                    style = MaterialTheme.typography.titleLarge
                )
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
                        statusBanner = if (activePc != null) "Sent offline CBZs to ${activePc.pcName}." else "Pair a PC first in Devices."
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
                    if (activePc != null) {
                        TextButton(onClick = {
                            showPcCatalogSheet = true
                            scope.launch {
                                loadingPcCatalog = true
                                transferManager.api.fetchPcCatalog(activePc).onSuccess { pcCatalog = it }
                                loadingPcCatalog = false
                            }
                        }) { Text("PC Library") }
                    }
                    TextButton(onClick = {
                        archivePicker.launch(arrayOf("*/*"))
                    }) {
                        Icon(AppIcons.Folder, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Import")
                    }
                    IconButton(onClick = {
                        db.updateSettings(settings.copy(libraryListView = !settings.libraryListView))
                    }) {
                        Icon(if (settings.libraryListView) AppIcons.Grid else AppIcons.ListView, "Toggle View")
                    }
                    IconButton(onClick = onManageCategories) {
                        Icon(AppIcons.Category, "Categories")
                    }
                }
            }
        )

        Column(
            modifier = Modifier.padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = { Text("Search favorites & imported archives...") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                item {
                    FilterChip(
                        selected = selectedCategoryId == null,
                        onClick = { selectedCategoryId = null },
                        label = { Text("All") }
                    )
                }
                items(categories, key = { it.id }) { cat ->
                    FilterChip(
                        selected = selectedCategoryId == cat.id,
                        onClick = { selectedCategoryId = cat.id },
                        label = { Text(cat.name) }
                    )
                }
            }
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(LibraryStatusFilter.entries) { st ->
                    FilterChip(
                        selected = statusFilter == st,
                        onClick = { statusFilter = st },
                        label = { Text(st.label) }
                    )
                }
            }
            if (statusBanner != null) {
                EditorialCard(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.padding(10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(statusBanner.orEmpty(), style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                        TextButton(onClick = { statusBanner = null }) { Text("OK") }
                    }
                }
            }
        }

        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            val isTablet = maxWidth >= 600.dp
            val splitPane = maxWidth >= 760.dp && selectedIds.isEmpty() && filteredManga.isNotEmpty()
            val inspectedManga = remember(filteredManga, tabletInspectedId) {
                filteredManga.firstOrNull { it.mangaId == tabletInspectedId } ?: filteredManga.firstOrNull()
            }

            Row(modifier = Modifier.fillMaxSize()) {
                Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
                    if (filteredManga.isEmpty()) {
                        Box(Modifier.fillMaxSize().padding(16.dp), contentAlignment = Alignment.Center) {
                            StatePlaceholderCard(
                                title = "Library Empty",
                                subtitle = "Favorite manga from Browse/Search or import CBZ, CBR, CB7, CBT, or PDF comic files.",
                                actionLabel = "Import Archive",
                                onAction = { archivePicker.launch(arrayOf("*/*")) }
                            )
                        }
                    } else if (settings.libraryListView) {
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(16.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            items(filteredManga, key = { it.mangaId }) { m ->
                                val offlineCh = chaptersMap[m.mangaId].orEmpty().count { it.isLocallyAvailable }
                                val selected = m.mangaId in selectedIds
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
                                        Column(Modifier.weight(1f)) {
                                            Text(m.title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            Text(
                                                "${m.sourceName} • $offlineCh offline ch",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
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
                            columns = GridCells.Adaptive(if (isTablet) 136.dp else 112.dp),
                            contentPadding = PaddingValues(12.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                            modifier = Modifier.fillMaxSize()
                        ) {
                            items(filteredManga, key = { it.mangaId }) { m ->
                                val selected = m.mangaId in selectedIds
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
                                                selectedIds = if (selected) selectedIds - m.mangaId else selectedIds + m.mangaId
                                            }
                                        ),
                                    verticalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Box {
                                        MangaCoverArtwork(
                                            localCoverPath = m.coverPath,
                                            remoteCoverUrl = m.remoteCoverUrl,
                                            title = m.title,
                                            refererUrl = m.publicUrl,
                                            modifier = Modifier.fillMaxWidth().height(if (isTablet) 190.dp else 166.dp)
                                        )
                                        if (selected) {
                                            Icon(
                                                AppIcons.Check,
                                                contentDescription = "Selected",
                                                tint = MaterialTheme.colorScheme.primary,
                                                modifier = Modifier.align(Alignment.TopEnd).padding(6.dp)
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
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier.width(300.dp).fillMaxHeight()
                    ) {
                        Column(
                            modifier = Modifier.fillMaxSize().padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            MangaCoverArtwork(
                                localCoverPath = m.coverPath,
                                remoteCoverUrl = m.remoteCoverUrl,
                                title = m.title,
                                refererUrl = m.publicUrl,
                                modifier = Modifier.fillMaxWidth().height(230.dp)
                            )
                            Text(m.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Text("${m.sourceName} • ${mChapters.size} ch ($offlineCh offline)", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                            if (!m.description.isNullOrBlank()) {
                                Text(m.description.orEmpty(), style = MaterialTheme.typography.bodySmall, maxLines = 5, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Spacer(Modifier.weight(1f))
                            Button(onClick = { onOpenMangaDetails(m) }, modifier = Modifier.fillMaxWidth()) {
                                Text("Open Series Details")
                            }
                        }
                    }
                }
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
                    TextButton(onClick = { showPcCatalogSheet = false; onOpenDownloads() }) { Text("Transfers") }
                }
                if (loadingPcCatalog) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                LazyColumn(
                    modifier = Modifier.heightIn(max = 380.dp),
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
