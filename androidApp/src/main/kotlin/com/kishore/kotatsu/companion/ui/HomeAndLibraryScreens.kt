package com.kishore.kotatsu.companion.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.ImageLoader
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import com.kishore.kotatsu.companion.core.CompanionCatalogMangaDto
import com.kishore.kotatsu.companion.core.CompanionProgressRecord
import com.kishore.kotatsu.companion.data.*
import com.kishore.kotatsu.companion.network.CompanionApiClient
import com.kishore.kotatsu.companion.network.TransferManager
import kotlinx.coroutines.launch
import java.io.File

fun formatSizeBytes(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return "${"%.1f".format(kb)} KB"
    val mb = kb / 1024.0
    return if (mb < 1024.0) "${"%.1f".format(mb)} MB" else "${"%.2f".format(mb / 1024.0)} GB"
}

@Composable
fun MangaCoverArtwork(
    coverPath: String?,
    title: String,
    modifier: Modifier = Modifier,
    pcImageLoader: Pair<ImageLoader, String>? = null
) {
    val file = coverPath?.takeIf { it.isNotBlank() }?.let { File(it) }?.takeIf { it.exists() }
    val ctx = LocalContext.current
    Surface(
        modifier = modifier,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = RoundedCornerShape(12.dp)
    ) {
        when {
            file != null -> {
                AsyncImage(
                    model = file,
                    contentDescription = title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
            }
            pcImageLoader != null -> {
                val (loader, url) = pcImageLoader
                AsyncImage(
                    model = ImageRequest.Builder(ctx).data(url).build(),
                    imageLoader = loader,
                    contentDescription = title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
            }
            else -> {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.linearGradient(
                                listOf(
                                    MaterialTheme.colorScheme.primaryContainer,
                                    MaterialTheme.colorScheme.secondaryContainer
                                )
                            )
                        )
                        .padding(8.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = title.take(18),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

@Composable
fun HomeScreen(
    db: CompanionDatabase,
    api: CompanionApiClient,
    transferManager: TransferManager,
    onOpenManga: (AndroidMangaEntity) -> Unit,
    onContinueReading: (AndroidMangaEntity, AndroidChapterEntity, Int) -> Unit,
    onOpenConnect: () -> Unit,
    onOpenTransfers: () -> Unit,
    onOpenLibrary: () -> Unit
) {
    val settings by db.settings.collectAsState()
    val pcs by db.pairedPcs.collectAsState()
    val mangaList by db.mangaList.collectAsState()
    val chaptersMap by db.chaptersByManga.collectAsState()
    val progressMap by db.progressBySeriesKey.collectAsState()
    val transfers by db.transfers.collectAsState()
    val conflicts by db.conflicts.collectAsState()

    val scope = rememberCoroutineScope()
    val activePc = pcs.firstOrNull { it.isActive }
    var isSyncing by remember { mutableStateOf(false) }
    var syncBanner by remember { mutableStateOf<String?>(null) }

    val activeTransfers = remember(transfers) {
        transfers.filter { it.state in setOf("QUEUED", "TRANSFERRING", "PAUSED", "DUPLICATE_PROMPT") }
    }

    val continueItems = remember(mangaList, chaptersMap, progressMap) {
        progressMap.values
            .filter { !it.isDeleted }
            .sortedByDescending { it.updatedAt }
            .mapNotNull { rec ->
                val m = mangaList.firstOrNull { it.mangaId == rec.mangaId || it.seriesKey == rec.seriesKey }
                    ?: return@mapNotNull null
                val chs = chaptersMap[m.mangaId].orEmpty()
                val ch = chs.firstOrNull { it.chapterId == rec.chapterId }
                    ?: chs.firstOrNull { rec.chapterNumber > 0f && it.number == rec.chapterNumber }
                    ?: chs.firstOrNull()
                    ?: return@mapNotNull null
                Triple(m, ch, rec)
            }
    }

    val heroItem = continueItems.firstOrNull()

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // Editorial Top Header + Live Companion Link Pill
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Kotatsu-Redo", style = MaterialTheme.typography.headlineMedium)
                    Text(
                        "Android Companion",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Surface(
                        onClick = onOpenConnect,
                        shape = RoundedCornerShape(20.dp),
                        color = if (activePc != null) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(AppIcons.Desktop, null, modifier = Modifier.size(16.dp))
                            Text(
                                text = activePc?.pcName ?: "Pair PC",
                                style = MaterialTheme.typography.labelMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    if (activePc != null) {
                        FilledTonalIconButton(
                            enabled = !isSyncing,
                            onClick = {
                                isSyncing = true
                                scope.launch {
                                    api.syncProgressWithPc(activePc)
                                        .onSuccess { resp ->
                                            transferManager.pollPendingFromPc(activePc)
                                            syncBanner = "Synced ${resp.mergedRecords.size} progress item(s)."
                                        }
                                        .onFailure { err -> syncBanner = err.message ?: "Sync failed" }
                                    isSyncing = false
                                }
                            }
                        ) {
                            Icon(AppIcons.Sync, contentDescription = "Sync now")
                        }
                    }
                }
            }
        }

        syncBanner?.let { msg ->
            item {
                Surface(color = MaterialTheme.colorScheme.secondaryContainer, shape = RoundedCornerShape(12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(msg, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                        TextButton(onClick = { syncBanner = null }) { Text("OK") }
                    }
                }
            }
        }

        if (conflicts.isNotEmpty()) {
            item {
                Surface(
                    onClick = onOpenConnect,
                    color = MaterialTheme.colorScheme.primaryContainer,
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(AppIcons.Warning, null, tint = MaterialTheme.colorScheme.primary)
                        Column(Modifier.weight(1f)) {
                            Text("${conflicts.size} Reading Sync Conflict(s)", fontWeight = FontWeight.Bold)
                            Text("Tap to pick PC vs Android page position without losing history", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }
        }

        // Hero Continue Reading Card
        item {
            if (heroItem != null) {
                val (manga, chapter, rec) = heroItem
                val fromOtherDevice = rec.deviceId.isNotBlank() && rec.deviceId != settings.deviceId
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(16.dp),
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        MangaCoverArtwork(
                            coverPath = manga.coverPath,
                            title = manga.title,
                            modifier = Modifier.width(98.dp).height(142.dp)
                        )
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Surface(
                                color = MaterialTheme.colorScheme.primaryContainer,
                                shape = RoundedCornerShape(6.dp)
                            ) {
                                Text(
                                    text = if (fromOtherDevice) "FROM ${rec.deviceName.uppercase()}" else "CONTINUE READING",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                )
                            }
                            Text(manga.title, style = MaterialTheme.typography.titleLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Text(
                                text = "Continue reading — ${chapter.title}, Page ${rec.pageIndex + 1}" +
                                    if (rec.totalPages > 0) " / ${rec.totalPages}" else "",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.secondary,
                                fontWeight = FontWeight.SemiBold
                            )
                            val frac = if (rec.totalPages > 0) ((rec.pageIndex + 1).toFloat() / rec.totalPages).coerceIn(0f, 1f) else 0f
                            LinearProgressIndicator(
                                progress = { frac },
                                modifier = Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(3.dp))
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(
                                    onClick = { onContinueReading(manga, chapter, rec.pageIndex) },
                                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
                                ) {
                                    Icon(AppIcons.PlayArrow, null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("Continue")
                                }
                                OutlinedButton(
                                    onClick = { onOpenManga(manga) },
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                                ) {
                                    Text("Details")
                                }
                            }
                        }
                    }
                }
            } else {
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text("Move your manga between PC & Android", style = MaterialTheme.typography.titleLarge)
                        Text(
                            if (activePc == null) "Pair your Windows PC with a QR scan or 8-character code to pull downloaded chapters and sync exact page positions."
                            else "Connected to ${activePc.pcName}. Pull chapters from your PC catalog or import local CBZ files in Library.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            if (activePc == null) {
                                Button(onClick = onOpenConnect) { Text("Pair with Windows PC") }
                            } else {
                                Button(onClick = onOpenLibrary) { Text("Browse PC / Library") }
                            }
                            OutlinedButton(onClick = onOpenLibrary) { Text("Open Library") }
                        }
                    }
                }
            }
        }

        // Incoming / Active Transfers Strip
        if (activeTransfers.isNotEmpty()) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Active Transfers (${activeTransfers.size})", style = MaterialTheme.typography.titleMedium)
                        TextButton(onClick = onOpenTransfers) { Text("Manage") }
                    }
                    activeTransfers.take(3).forEach { tr ->
                        Surface(
                            onClick = onOpenTransfers,
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerLow
                        ) {
                            Column(modifier = Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text("${tr.mangaTitle} — ${tr.chapterTitle}", fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                                    Text("${(tr.progress * 100).toInt()}%", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                                }
                                LinearProgressIndicator(
                                    progress = { tr.progress },
                                    modifier = Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(3.dp))
                                )
                            }
                        }
                    }
                }
            }
        }

        // Recently Read Carousel
        if (continueItems.size > 1) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Recently Read", style = MaterialTheme.typography.titleMedium)
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        items(continueItems.drop(1).take(10), key = { it.first.mangaId }) { (manga, ch, rec) ->
                            Column(
                                modifier = Modifier.width(120.dp).clickable { onContinueReading(manga, ch, rec.pageIndex) },
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                MangaCoverArtwork(coverPath = manga.coverPath, title = manga.title, modifier = Modifier.fillMaxWidth().height(166.dp))
                                Text(manga.title, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    "Ch.${if (ch.number > 0f) ch.number else "?"} • P.${rec.pageIndex + 1}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.secondary
                                )
                            }
                        }
                    }
                }
            }
        }

        // Recently Added Library
        if (mangaList.isNotEmpty()) {
            item {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Library (${mangaList.size})", style = MaterialTheme.typography.titleMedium)
                    TextButton(onClick = onOpenLibrary) { Text("View All") }
                }
            }
            items(mangaList.sortedByDescending { it.addedAt }.take(8), key = { it.mangaId }) { manga ->
                val chs = chaptersMap[manga.mangaId].orEmpty()
                val prog = progressMap[manga.seriesKey] ?: progressMap.values.firstOrNull { it.mangaId == manga.mangaId }
                Surface(
                    onClick = { onOpenManga(manga) },
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        MangaCoverArtwork(coverPath = manga.coverPath, title = manga.title, modifier = Modifier.size(56.dp, 80.dp))
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(manga.title, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text("${chs.size} CBZ chapter(s) • ${manga.sourceName}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            prog?.let { p ->
                                val chLabel = if (p.chapterTitle.startsWith("Chapter", ignoreCase = true) || p.chapterTitle.startsWith("Ch.", ignoreCase = true)) {
                                    p.chapterTitle
                                } else "Ch. ${p.chapterTitle}"
                                Text(
                                    "$chLabel, Page ${p.pageIndex + 1}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun LibraryScreen(
    db: CompanionDatabase,
    api: CompanionApiClient,
    transferManager: TransferManager,
    pcImageLoader: ImageLoader?,
    onOpenManga: (AndroidMangaEntity) -> Unit,
    onOpenConnect: () -> Unit
) {
    val settings by db.settings.collectAsState()
    val pcs by db.pairedPcs.collectAsState()
    val mangaList by db.mangaList.collectAsState()
    val chaptersMap by db.chaptersByManga.collectAsState()
    val progressMap by db.progressBySeriesKey.collectAsState()
    val colorizedMap by db.colorizedPages.collectAsState()

    val scope = rememberCoroutineScope()
    val activePc = pcs.firstOrNull { it.isActive }

    var searchQuery by remember { mutableStateOf("") }
    var filterMode by remember { mutableStateOf("ALL") } // ALL, READING, COLORIZED
    var sortMode by remember { mutableStateOf(settings.librarySort) }
    var selectionMode by remember { mutableStateOf(false) }
    val selectedIds = remember { mutableStateMapOf<Long, Boolean>() }
    var statusNotice by remember { mutableStateOf<String?>(null) }

    // PC Catalog Sheet state
    var showPcCatalog by remember { mutableStateOf(false) }
    var isFetchingCatalog by remember { mutableStateOf(false) }
    var pcCatalog by remember { mutableStateOf<List<CompanionCatalogMangaDto>>(emptyList()) }
    var catalogError by remember { mutableStateOf<String?>(null) }

    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) {
            scope.launch {
                api.importLocalCbzFromUri(uri)
                    .onSuccess { (m, ch) -> statusNotice = "Imported \"${m.title}\" — ${ch.title}" }
                    .onFailure { err -> statusNotice = "Import failed: ${err.message}" }
            }
        }
    }

    val filtered = remember(mangaList, chaptersMap, progressMap, colorizedMap, searchQuery, filterMode, sortMode) {
        val base = mangaList.filter { m ->
            val qOk = searchQuery.isBlank() || m.title.contains(searchQuery, ignoreCase = true) ||
                m.authors.any { it.contains(searchQuery, ignoreCase = true) }
            val chs = chaptersMap[m.mangaId].orEmpty()
            val hasColor = chs.any { ch -> colorizedMap.keys.any { k -> k.startsWith(ch.syncKey) } }
            val hasProg = progressMap.values.any { it.mangaId == m.mangaId }
            val fOk = when (filterMode) {
                "COLORIZED" -> hasColor
                "READING" -> hasProg
                else -> true
            }
            qOk && fOk
        }
        when (sortMode) {
            "TITLE" -> base.sortedBy { it.title.lowercase() }
            "ADDED" -> base.sortedByDescending { it.addedAt }
            else -> base.sortedByDescending { m ->
                progressMap.values.firstOrNull { it.mangaId == m.mangaId }?.updatedAt ?: m.updatedAt
            }
        }
    }

    Column(modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        // Header Row (Title + View Toggle)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text(
                if (selectionMode) "${selectedIds.count { it.value }} Selected" else "Library (${filtered.size})",
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.weight(1f)
            )
            if (selectionMode) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    val chosen = filtered.filter { selectedIds[it.mangaId] == true }
                    FilledTonalButton(
                        enabled = chosen.isNotEmpty() && activePc != null,
                        onClick = {
                            val pc = activePc ?: return@FilledTonalButton
                            var count = 0
                            chosen.forEach { m ->
                                chaptersMap[m.mangaId].orEmpty().forEach { ch ->
                                    transferManager.sendChapterToPc(pc, m, ch)
                                    count++
                                }
                            }
                            selectedIds.clear()
                            selectionMode = false
                            statusNotice = "Queued $count chapter(s) for Send to PC."
                        }
                    ) {
                        Icon(AppIcons.Send, null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Send to PC", maxLines = 1, softWrap = false)
                    }
                    IconButton(onClick = {
                        selectedIds.filterValues { it }.keys.forEach { db.deleteManga(it) }
                        selectedIds.clear()
                        selectionMode = false
                    }) {
                        Icon(AppIcons.Delete, contentDescription = "Delete selected", tint = MaterialTheme.colorScheme.error)
                    }
                    IconButton(onClick = { selectedIds.clear(); selectionMode = false }) {
                        Icon(AppIcons.Close, contentDescription = "Exit selection")
                    }
                }
            } else {
                IconButton(onClick = { db.updateSettings(settings.copy(libraryListView = !settings.libraryListView)) }) {
                    Icon(if (settings.libraryListView) AppIcons.Grid else AppIcons.ListView, contentDescription = "Toggle layout")
                }
            }
        }

        if (!selectionMode) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    modifier = Modifier.weight(1f),
                    onClick = { importLauncher.launch(arrayOf("application/zip", "application/x-cbz", "*/*")) }
                ) {
                    Icon(AppIcons.Add, null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Import CBZ", maxLines = 1, softWrap = false)
                }
                FilledTonalButton(
                    modifier = Modifier.weight(1f),
                    onClick = {
                        if (activePc == null) {
                            onOpenConnect()
                        } else {
                            showPcCatalog = true
                            isFetchingCatalog = true
                            catalogError = null
                            scope.launch {
                                api.fetchPcCatalog(activePc)
                                    .onSuccess { pcCatalog = it }
                                    .onFailure { err -> catalogError = err.message ?: "Failed loading PC catalog" }
                                isFetchingCatalog = false
                            }
                        }
                    }
                ) {
                    Icon(AppIcons.Desktop, null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("PC Library", maxLines = 1, softWrap = false)
                }
            }
        }

        statusNotice?.let { msg ->
            Surface(color = MaterialTheme.colorScheme.secondaryContainer, shape = RoundedCornerShape(10.dp)) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(msg, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                    TextButton(onClick = { statusNotice = null }) { Text("OK") }
                }
            }
        }

        OutlinedTextField(
            value = searchQuery,
            onValueChange = { searchQuery = it },
            placeholder = { Text("Search manga or author...") },
            leadingIcon = { Icon(AppIcons.Search, null, modifier = Modifier.size(18.dp)) },
            singleLine = true,
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth()
        )

        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(listOf("ALL" to "All", "READING" to "In Progress", "COLORIZED" to "AI Colorized")) { (k, label) ->
                FilterChip(selected = filterMode == k, onClick = { filterMode = k }, label = { Text(label) })
            }
            items(listOf("RECENT" to "Recent", "TITLE" to "A–Z", "ADDED" to "Added")) { (k, label) ->
                FilterChip(
                    selected = sortMode == k,
                    onClick = {
                        sortMode = k
                        db.updateSettings(settings.copy(librarySort = k))
                    },
                    label = { Text("Sort: $label") }
                )
            }
        }

        if (filtered.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("No manga in your Android library yet", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Import a .cbz file, pull chapters from Windows PC Library, or send chapters from Windows.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        } else if (!settings.libraryListView) {
            LazyVerticalGrid(
                columns = GridCells.Adaptive(minSize = 112.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxSize()
            ) {
                items(filtered, key = { it.mangaId }) { manga ->
                    val chs = chaptersMap[manga.mangaId].orEmpty()
                    val rec = progressMap[manga.seriesKey] ?: progressMap.values.firstOrNull { it.mangaId == manga.mangaId }
                    val isSel = selectedIds[manga.mangaId] == true
                    val frac = if (rec != null && rec.totalPages > 0) ((rec.pageIndex + 1).toFloat() / rec.totalPages).coerceIn(0f, 1f) else 0f

                    Column(
                        modifier = Modifier
                            .clip(RoundedCornerShape(12.dp))
                            .combinedClickable(
                                onClick = {
                                    if (selectionMode) {
                                        selectedIds[manga.mangaId] = !isSel
                                    } else {
                                        onOpenManga(manga)
                                    }
                                },
                                onLongClick = {
                                    selectionMode = true
                                    selectedIds[manga.mangaId] = true
                                }
                            )
                            .then(
                                if (isSel) Modifier.background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.4f))
                                else Modifier
                            )
                            .padding(4.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Box {
                            MangaCoverArtwork(coverPath = manga.coverPath, title = manga.title, modifier = Modifier.fillMaxWidth().height(162.dp))
                            Surface(
                                color = Color.Black.copy(alpha = 0.7f),
                                shape = RoundedCornerShape(6.dp),
                                modifier = Modifier.align(Alignment.TopEnd).padding(6.dp)
                            ) {
                                Text("${chs.size} ch", color = Color.White, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp))
                            }
                        }
                        if (frac > 0f) {
                            LinearProgressIndicator(progress = { frac }, modifier = Modifier.fillMaxWidth().height(3.dp).clip(RoundedCornerShape(2.dp)))
                        }
                        Text(manga.title, style = MaterialTheme.typography.labelLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxSize()) {
                items(filtered, key = { it.mangaId }) { manga ->
                    val chs = chaptersMap[manga.mangaId].orEmpty()
                    val rec = progressMap[manga.seriesKey] ?: progressMap.values.firstOrNull { it.mangaId == manga.mangaId }
                    val isSel = selectedIds[manga.mangaId] == true

                    Surface(
                        color = if (isSel) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .combinedClickable(
                                onClick = {
                                    if (selectionMode) selectedIds[manga.mangaId] = !isSel else onOpenManga(manga)
                                },
                                onLongClick = {
                                    selectionMode = true
                                    selectedIds[manga.mangaId] = true
                                }
                            )
                    ) {
                        Row(Modifier.padding(10.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            MangaCoverArtwork(coverPath = manga.coverPath, title = manga.title, modifier = Modifier.size(56.dp, 80.dp))
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(manga.title, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text("${chs.size} chapter(s) • ${formatSizeBytes(chs.sumOf { it.fileSizeBytes })}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                rec?.let {
                                    Text("Ch. ${it.chapterTitle} • Page ${it.pageIndex + 1}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showPcCatalog && activePc != null) {
        val pcBase by remember(activePc) { mutableStateOf("https://${activePc.primaryHost}:${activePc.port}") }
        AlertDialog(
            onDismissRequest = { showPcCatalog = false },
            title = { Text("Pull from ${activePc.pcName}") },
            text = {
                Box(modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp)) {
                    when {
                        isFetchingCatalog -> Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator()
                        }
                        catalogError != null -> Text(catalogError!!, color = MaterialTheme.colorScheme.error)
                        pcCatalog.isEmpty() -> Text("No downloaded manga chapters found on your Windows PC.")
                        else -> LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            items(pcCatalog, key = { it.mangaId }) { pcManga ->
                                Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = RoundedCornerShape(12.dp)) {
                                    Column(Modifier.fillMaxWidth().padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                                            val loaderPair = if (pcImageLoader != null && pcManga.coverAvailable) {
                                                pcImageLoader to "$pcBase/api/v1/library/cover/${pcManga.mangaId}"
                                            } else null
                                            MangaCoverArtwork(
                                                coverPath = null,
                                                title = pcManga.title,
                                                pcImageLoader = loaderPair,
                                                modifier = Modifier.size(48.dp, 68.dp)
                                            )
                                            Column(Modifier.weight(1f)) {
                                                Text(pcManga.title, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                                Text("${pcManga.totalChaptersDownloaded} ch • ${formatSizeBytes(pcManga.totalSizeBytes)}", style = MaterialTheme.typography.labelSmall)
                                            }
                                            FilledTonalButton(onClick = {
                                                pcManga.chapters.forEach { ch ->
                                                    transferManager.startPullChapterFromPc(
                                                        pc = activePc,
                                                        mangaId = pcManga.mangaId,
                                                        chapterId = ch.chapterId,
                                                        mangaTitle = pcManga.title,
                                                        chapterTitle = ch.title,
                                                        expectedBytes = ch.sizeBytes
                                                    )
                                                }
                                                statusNotice = "Queued ${pcManga.chapters.size} chapter(s) from ${pcManga.title}."
                                                showPcCatalog = false
                                            }) {
                                                Text("Pull All")
                                            }
                                        }
                                        pcManga.chapters.take(4).forEach { ch ->
                                            Row(
                                                modifier = Modifier.fillMaxWidth(),
                                                horizontalArrangement = Arrangement.SpaceBetween,
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Text(ch.title, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                                                TextButton(onClick = {
                                                    transferManager.startPullChapterFromPc(
                                                        pc = activePc,
                                                        mangaId = pcManga.mangaId,
                                                        chapterId = ch.chapterId,
                                                        mangaTitle = pcManga.title,
                                                        chapterTitle = ch.title,
                                                        expectedBytes = ch.sizeBytes
                                                    )
                                                    statusNotice = "Queued ${ch.title} from PC."
                                                }) { Text("Get (${formatSizeBytes(ch.sizeBytes)})") }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showPcCatalog = false }) { Text("Close") } }
        )
    }
}
