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


@OptIn(ExperimentalComposeUiApi::class, DirectParsersAccess::class)
@Composable
fun ReadingHistoryScreen(
    history: List<ReadingHistoryEntry>,
    isCompactGrid: Boolean = false,
    userStore: UserDataStore,
    appSettings: AppSettings = AppSettings(),
    service: MangaService,
    downloadManager: ChapterDownloadManager,
    onDataChanged: () -> Unit,
    onOpenEntry: (ReadingHistoryEntry) -> Unit,
    onContinueReading: (ReadingHistoryEntry) -> Unit = onOpenEntry,
    showSnowCap: Boolean = false,
) {
    val historyListState = rememberLazyListState()
    var searchQuery by remember { mutableStateOf("") }
    var selectedSourceFilter by remember { mutableStateOf<String?>(null) }
    var selectedTypeFilter by remember { mutableStateOf("ALL") }
    var localGridMode by remember(isCompactGrid) { mutableStateOf(isCompactGrid) }
    var selectionMode by remember { mutableStateOf(false) }
    var selectedIds by remember { mutableStateOf<Set<Long>>(emptySet()) }
    var showClearAllConfirm by remember { mutableStateOf(false) }
    var undoDeletedEntries by remember { mutableStateOf<List<ReadingHistoryEntry>>(emptyList()) }
    var previewImage by remember { mutableStateOf<PreviewImageItem?>(null) }

    val availableSources = remember(history) {
        history.map { it.manga.sourceName }.distinct().sorted()
    }

    val filteredHistory = remember(history, searchQuery, selectedSourceFilter, selectedTypeFilter) {
        val q = searchQuery.trim().lowercase()
        history.filter { entry ->
            val matchesQuery = q.isBlank() ||
                entry.manga.title.lowercase().contains(q) ||
                entry.lastChapterTitle.lowercase().contains(q) ||
                entry.manga.sourceName.lowercase().contains(q)
            val matchesSource = selectedSourceFilter == null || entry.manga.sourceName == selectedSourceFilter
            val srcObj = runCatching { MangaParserSource.valueOf(entry.manga.sourceName) }.getOrNull()
            val matchesType = when (selectedTypeFilter) {
                "ALL" -> true
                "MANGA" -> srcObj?.contentType?.name == "MANGA"
                "COMICS" -> srcObj?.contentType?.name == "COMICS"
                "MANHWA" -> srcObj?.locale.equals("ko", ignoreCase = true) ||
                    entry.manga.sourceName.contains("MANHWA", ignoreCase = true) ||
                    entry.manga.sourceName.contains("WEBTOON", ignoreCase = true)
                "MANHUA" -> srcObj?.locale.equals("zh", ignoreCase = true) ||
                    entry.manga.sourceName.contains("MANHUA", ignoreCase = true)
                else -> true
            }
            matchesQuery && matchesSource && matchesType
        }
    }

    val groupedHistory = remember(filteredHistory) {
        filteredHistory.groupBy { formatHistoryDateHeader(it.updatedAt) }
    }
    val downloadTasks by downloadManager.tasks.collectAsState()
    val timeFormatter = remember {
        java.time.format.DateTimeFormatter.ofPattern("HH:mm").withZone(java.time.ZoneId.systemDefault())
    }

    fun deleteEntriesWithUndo(entriesToDelete: List<ReadingHistoryEntry>) {
        if (entriesToDelete.isEmpty()) return
        undoDeletedEntries = entriesToDelete
        userStore.removeHistoryEntries(entriesToDelete.map { it.manga.id }.toSet())
        selectedIds = emptySet()
        selectionMode = false
        onDataChanged()
    }

    LaunchedEffect(undoDeletedEntries) {
        if (undoDeletedEntries.isNotEmpty()) {
            kotlinx.coroutines.delay(3000L)
            undoDeletedEntries = emptyList()
        }
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        val gridColumns = (maxWidth / 185.dp).toInt().coerceAtLeast(2)

        Column(modifier = Modifier.fillMaxSize().padding(8.dp)) {
            // Header + Action Toolbar
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text("Reading History", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                    Text(
                        "${filteredHistory.size} of ${history.size} series",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { localGridMode = !localGridMode }) {
                        Icon(
                            if (localGridMode) Icons.AutoMirrored.Rounded.ViewList else Icons.Rounded.GridView,
                            contentDescription = "Toggle Grid/List"
                        )
                    }
                    if (history.isNotEmpty()) {
                        FilterChip(
                            selected = selectionMode,
                            onClick = {
                                selectionMode = !selectionMode
                                if (!selectionMode) selectedIds = emptySet()
                            },
                            label = { Text(if (selectionMode) "Cancel Select" else "Select") }
                        )
                        if (selectionMode) {
                            OutlinedButton(onClick = {
                                selectedIds = filteredHistory.map { it.manga.id }.toSet()
                            }) { Text("Select All") }
                            Button(
                                enabled = selectedIds.isNotEmpty(),
                                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                                onClick = {
                                    val targets = history.filter { it.manga.id in selectedIds }
                                    deleteEntriesWithUndo(targets)
                                }
                            ) { Text("Delete (${selectedIds.size})") }
                        } else {
                            OutlinedButton(onClick = { showClearAllConfirm = true }) {
                                Icon(Icons.Rounded.DeleteSweep, null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Clear All")
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            // Search + Source/Type filters
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    placeholder = { Text("Search history by title, chapter, or source...") },
                    leadingIcon = { Icon(Icons.Rounded.Search, null, modifier = Modifier.size(18.dp)) },
                    singleLine = true,
                    modifier = Modifier.weight(1f)
                )
                var sourceMenuOpen by remember { mutableStateOf(false) }
                Box {
                    FilterChip(
                        selected = selectedSourceFilter != null,
                        onClick = { sourceMenuOpen = true },
                        label = {
                            val label = selectedSourceFilter?.let {
                                runCatching { MangaParserSource.valueOf(it).title }.getOrDefault(it)
                            } ?: "All Sources"
                            Text(label)
                        }
                    )
                    DropdownMenu(expanded = sourceMenuOpen, onDismissRequest = { sourceMenuOpen = false }) {
                        DropdownMenuItem(text = { Text("All Sources") }, onClick = {
                            selectedSourceFilter = null
                            sourceMenuOpen = false
                        })
                        availableSources.forEach { srcName ->
                            val title = runCatching { MangaParserSource.valueOf(srcName).title }.getOrDefault(srcName)
                            DropdownMenuItem(text = { Text(title) }, onClick = {
                                selectedSourceFilter = srcName
                                sourceMenuOpen = false
                            })
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(6.dp))
            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                items(listOf("ALL" to "All Types", "MANGA" to "Manga", "MANHWA" to "Manhwa", "MANHUA" to "Manhua", "COMICS" to "Comics")) { (key, label) ->
                    FilterChip(
                        selected = selectedTypeFilter == key,
                        onClick = { selectedTypeFilter = key },
                        label = { Text(label) }
                    )
                }
            }

            if (undoDeletedEntries.isNotEmpty()) {
                Spacer(modifier = Modifier.height(8.dp))
                Surface(color = MaterialTheme.colorScheme.secondaryContainer, shape = RoundedCornerShape(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "Removed ${undoDeletedEntries.size} history item(s).",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer
                        )
                        Row {
                            TextButton(onClick = {
                                userStore.restoreHistoryEntries(undoDeletedEntries)
                                undoDeletedEntries = emptyList()
                                onDataChanged()
                            }) { Text("Undo") }
                            TextButton(onClick = { undoDeletedEntries = emptyList() }) { Text("Dismiss") }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            if (filteredHistory.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        text = if (history.isEmpty()) {
                            "No reading history yet. Open any manga and start reading!"
                        } else {
                            "No history entries match your current search/filters."
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                LazyColumn(
                    state = historyListState,
                    modifier = Modifier.fillMaxSize().smoothScroll(historyListState, appSettings),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    groupedHistory.forEach { (dateHeader, entriesForDate) ->
                        item(key = "header_$dateHeader") {
                            Text(
                                text = dateHeader,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.secondary,
                                modifier = Modifier.padding(top = 4.dp, bottom = 2.dp)
                            )
                        }

                        if (localGridMode) {
                            val rows = entriesForDate.chunked(gridColumns)
                            items(
                                items = rows,
                                key = { row -> "grid_${dateHeader}_${row.first().manga.id}" }
                            ) { rowItems ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                                ) {
                                    rowItems.forEach { entry ->
                                        val cachedChapters = remember(entry.manga.id, entry.updatedAt) {
                                            userStore.getCachedDetails(entry.manga.id)?.chapters.orEmpty()
                                        }
                                        val newCount = remember(entry.manga.id, entry.updatedAt) {
                                            userStore.getNewChaptersCount(entry.manga.id)
                                        }
                                        val (_, _, progress) = remember(cachedChapters, entry) {
                                            val pairs = cachedChapters.map { it.id to extractChapterNumber(it.number, it.title) }
                                            computeSeriesProgress(
                                                chaptersIdAndNum = pairs,
                                                explicitReadIds = entry.readChapterIds,
                                                lastChapterId = entry.lastChapterId
                                            )
                                        }

                                        var showContextMenu by remember { mutableStateOf(false) }
                                        val isDownloaded = remember(entry.manga.id, downloadTasks) {
                                            downloadManager.hasDownloadedChapters(entry.manga.id)
                                        }
                                        val isSelected = entry.manga.id in selectedIds

                                        Box(modifier = Modifier.weight(1f)) {
                                            Card(
                                                modifier = Modifier.fillMaxWidth()
                                                    .clickable {
                                                        if (selectionMode) {
                                                            selectedIds = if (isSelected) selectedIds - entry.manga.id else selectedIds + entry.manga.id
                                                        } else {
                                                            onContinueReading(entry)
                                                        }
                                                    }
                                                    .onPointerEvent(PointerEventType.Press) { event ->
                                                        if (event.buttons.isSecondaryPressed) {
                                                            showContextMenu = true
                                                        }
                                                    }
                                            ) {
                                                Column(modifier = Modifier.padding(8.dp)) {
                                                    Box {
                                                        MangaCoverWithBadge(
                                                            coverUrl = entry.manga.coverUrl,
                                                            title = entry.manga.title,
                                                            newChaptersCount = newCount,
                                                            refererUrl = entry.manga.publicUrl,
                                                            isDownloaded = isDownloaded,
                                                            progressFraction = if (cachedChapters.isNotEmpty()) progress else null,
                                                            showSnowCap = showSnowCap,
                                                            modifier = Modifier.fillMaxWidth().aspectRatio(0.68f).clip(RoundedCornerShape(8.dp))
                                                        )
                                                        if (selectionMode) {
                                                            Checkbox(
                                                                checked = isSelected,
                                                                onCheckedChange = { checked ->
                                                                    selectedIds = if (checked) selectedIds + entry.manga.id else selectedIds - entry.manga.id
                                                                },
                                                                modifier = Modifier.align(Alignment.TopStart)
                                                            )
                                                        }
                                                    }
                                                    Spacer(modifier = Modifier.height(6.dp))
                                                    Text(
                                                        text = entry.manga.title,
                                                        style = MaterialTheme.typography.titleSmall,
                                                        fontWeight = FontWeight.Bold,
                                                        maxLines = 2,
                                                        overflow = TextOverflow.Ellipsis
                                                    )
                                                    Text(
                                                        text = "${entry.lastChapterTitle} • P.${entry.lastPageIndex + 1}",
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = MaterialTheme.colorScheme.primary,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis
                                                    )
                                                }
                                            }

                                            HistoryItemContextMenu(
                                                expanded = showContextMenu,
                                                entry = entry,
                                                userStore = userStore,
                                                service = service,
                                                onDismiss = { showContextMenu = false },
                                                onOpen = { onOpenEntry(entry) },
                                                onContinueReading = { onContinueReading(entry) },
                                                onViewCover = {
                                                    val url = entry.manga.largeCoverUrl ?: entry.manga.coverUrl
                                                    if (!url.isNullOrBlank()) {
                                                        previewImage = PreviewImageItem(entry.manga.title, url, entry.manga.publicUrl)
                                                    }
                                                },
                                                onRemoveWithUndo = { deleteEntriesWithUndo(listOf(entry)) },
                                                onDataChanged = onDataChanged
                                            )
                                        }
                                    }
                                    repeat(gridColumns - rowItems.size) {
                                        Spacer(modifier = Modifier.weight(1f))
                                    }
                                }
                            }
                        } else {
                            // LIST MODE (Previously missing!)
                            items(
                                items = entriesForDate,
                                key = { entry -> "list_${dateHeader}_${entry.manga.id}" }
                            ) { entry ->
                                val cachedChapters = remember(entry.manga.id, entry.updatedAt) {
                                    userStore.getCachedDetails(entry.manga.id)?.chapters.orEmpty()
                                }
                                val newCount = remember(entry.manga.id, entry.updatedAt) {
                                    userStore.getNewChaptersCount(entry.manga.id)
                                }
                                val (_, _, progress) = remember(cachedChapters, entry) {
                                    val pairs = cachedChapters.map { it.id to extractChapterNumber(it.number, it.title) }
                                    computeSeriesProgress(
                                        chaptersIdAndNum = pairs,
                                        explicitReadIds = entry.readChapterIds,
                                        lastChapterId = entry.lastChapterId
                                    )
                                }
                                val isDownloaded = remember(entry.manga.id, downloadTasks) {
                                    downloadManager.hasDownloadedChapters(entry.manga.id)
                                }
                                val sourceTitle = remember(entry.manga.sourceName) {
                                    runCatching { MangaParserSource.valueOf(entry.manga.sourceName).title }
                                        .getOrDefault(entry.manga.sourceName)
                                }
                                val isSelected = entry.manga.id in selectedIds
                                var showContextMenu by remember { mutableStateOf(false) }

                                Box {
                                    Card(
                                        modifier = Modifier.fillMaxWidth()
                                            .clickable {
                                                if (selectionMode) {
                                                    selectedIds = if (isSelected) selectedIds - entry.manga.id else selectedIds + entry.manga.id
                                                } else {
                                                    onOpenEntry(entry)
                                                }
                                            }
                                            .onPointerEvent(PointerEventType.Press) { event ->
                                                if (event.buttons.isSecondaryPressed) {
                                                    showContextMenu = true
                                                }
                                            }
                                    ) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth().padding(10.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                                        ) {
                                            if (selectionMode) {
                                                Checkbox(
                                                    checked = isSelected,
                                                    onCheckedChange = { checked ->
                                                        selectedIds = if (checked) selectedIds + entry.manga.id else selectedIds - entry.manga.id
                                                    }
                                                )
                                            }
                                            MangaCoverWithBadge(
                                                coverUrl = entry.manga.coverUrl,
                                                title = entry.manga.title,
                                                newChaptersCount = newCount,
                                                refererUrl = entry.manga.publicUrl,
                                                isDownloaded = isDownloaded,
                                                progressFraction = if (cachedChapters.isNotEmpty()) progress else null,
                                                showSnowCap = showSnowCap,
                                                modifier = Modifier.width(62.dp).height(90.dp).clip(RoundedCornerShape(6.dp))
                                            )
                                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                                Text(
                                                    text = entry.manga.title,
                                                    style = MaterialTheme.typography.titleMedium,
                                                    fontWeight = FontWeight.SemiBold,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                                Text(
                                                    text = "$sourceTitle • ${timeFormatter.format(java.time.Instant.ofEpochMilli(entry.updatedAt))}" +
                                                        if (isDownloaded) " • Offline Ready" else "",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                                Text(
                                                    text = "${entry.lastChapterTitle} • Page ${entry.lastPageIndex + 1}",
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.primary
                                                )
                                                if (cachedChapters.isNotEmpty()) {
                                                    LinearProgressIndicator(
                                                        progress = { progress.coerceIn(0f, 1f) },
                                                        modifier = Modifier.fillMaxWidth(0.6f).height(4.dp).clip(RoundedCornerShape(2.dp))
                                                    )
                                                }
                                            }
                                            FilledTonalButton(
                                                onClick = { onContinueReading(entry) },
                                                shape = RoundedCornerShape(8.dp)
                                            ) {
                                                Icon(Icons.AutoMirrored.Rounded.MenuBook, null, modifier = Modifier.size(16.dp))
                                                Spacer(Modifier.width(6.dp))
                                                Text("Continue")
                                            }
                                            IconButton(onClick = { deleteEntriesWithUndo(listOf(entry)) }) {
                                                Icon(Icons.Rounded.DeleteOutline, "Remove from history")
                                            }
                                        }
                                    }

                                    HistoryItemContextMenu(
                                        expanded = showContextMenu,
                                        entry = entry,
                                        userStore = userStore,
                                        service = service,
                                        onDismiss = { showContextMenu = false },
                                        onOpen = { onOpenEntry(entry) },
                                        onContinueReading = { onContinueReading(entry) },
                                        onViewCover = {
                                            val url = entry.manga.largeCoverUrl ?: entry.manga.coverUrl
                                            if (!url.isNullOrBlank()) {
                                                previewImage = PreviewImageItem(entry.manga.title, url, entry.manga.publicUrl)
                                            }
                                        },
                                        onRemoveWithUndo = { deleteEntriesWithUndo(listOf(entry)) },
                                        onDataChanged = onDataChanged
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showClearAllConfirm) {
        AlertDialog(
            onDismissRequest = { showClearAllConfirm = false },
            title = { Text("Clear Entire History?") },
            text = { Text("This will remove all ${history.size} reading history entries. Your favorites, downloaded chapters, and metadata will not be deleted.") },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    onClick = {
                        undoDeletedEntries = history
                        userStore.clearHistory()
                        showClearAllConfirm = false
                        onDataChanged()
                    }
                ) { Text("Clear All") }
            },
            dismissButton = {
                TextButton(onClick = { showClearAllConfirm = false }) { Text("Cancel") }
            }
        )
    }

    previewImage?.let { item ->
        ImagePreviewDialog(images = listOf(item), onDismiss = { previewImage = null })
    }
}

    @Composable
    fun SaveMangaDownloadDialog(
        mangaTitle: String,
        totalChapters: Int,
        defaultDir: File,
        onDismiss: () -> Unit,
        onConfirmSave: (selectionMode: Int, customCount: Int, format: DownloadFormat) -> Unit
    ) {
        // 0 = Whole manga, 1 = First N chapters, 2 = Next unread N chapters
        var selectedMode by remember { mutableStateOf(0) }
        var firstNCount by remember { mutableStateOf(5) }
        var nextUnreadCount by remember { mutableStateOf(1) }
        var showMoreOptions by remember { mutableStateOf(false) }
        var selectedFormat by remember { mutableStateOf(DownloadFormat.IMAGES) }

        AlertDialog(onDismissRequest = onDismiss, title = {
            Column {
                Text("Save manga", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                Text(
                    text = mangaTitle,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.secondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }, text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                // Option 1: The whole manga
                Row(
                    modifier = Modifier.fillMaxWidth().clickable { selectedMode = 0 },
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    RadioButton(selected = selectedMode == 0, onClick = { selectedMode = 0 })
                    Column(modifier = Modifier.padding(start = 8.dp)) {
                        Text("The whole manga", style = MaterialTheme.typography.bodyLarge)
                        Text(
                            text = "$totalChapters chapters",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.secondary
                        )
                    }
                }

                // Option 2: First N chapters
                Row(
                    modifier = Modifier.fillMaxWidth().clickable { selectedMode = 1 },
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    RadioButton(selected = selectedMode == 1, onClick = { selectedMode = 1 })
                    Text(
                        text = "First $firstNCount chapters",
                        style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier.weight(1f).padding(start = 8.dp)
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        listOf(5, 10, 25).forEach { count ->
                            FilterChip(selected = firstNCount == count, onClick = {
                                selectedMode = 1
                                firstNCount = count
                            }, label = { Text("$count") })
                        }
                    }
                }

                // Option 3: Next unread N chapters
                Row(
                    modifier = Modifier.fillMaxWidth().clickable { selectedMode = 2 },
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    RadioButton(selected = selectedMode == 2, onClick = { selectedMode = 2 })
                    Text(
                        text = "Next unread $nextUnreadCount chapter(s)",
                        style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier.weight(1f).padding(start = 8.dp)
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        listOf(1, 5, 10).forEach { count ->
                            FilterChip(selected = nextUnreadCount == count, onClick = {
                                selectedMode = 2
                                nextUnreadCount = count
                            }, label = { Text("$count") })
                        }
                    }
                }

                HorizontalDivider()

                // Expandable "More options" (just like Image 2!)
                Row(
                    modifier = Modifier.fillMaxWidth().clickable { showMoreOptions = !showMoreOptions },
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "More options",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    Icon(
                        if (showMoreOptions) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown,
                        contentDescription = null
                    )
                }

                if (showMoreOptions) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            "Destination directory",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.secondary
                        )
                        Surface(
                            tonalElevation = 2.dp,
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = defaultDir.absolutePath,
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.padding(10.dp)
                            )
                        }

                        Text(
                            "Preferred download format",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.secondary
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            DownloadFormat.entries.forEach { fmt ->
                                FilterChip(
                                    selected = selectedFormat == fmt,
                                    onClick = { selectedFormat = fmt },
                                    label = { Text(fmt.label) })
                            }
                        }
                    }
                }
            }
        }, confirmButton = {
            Button(
                onClick = {
                    val count = when (selectedMode) {
                        1 -> firstNCount
                        2 -> nextUnreadCount
                        else -> totalChapters
                    }
                    onConfirmSave(selectedMode, count, selectedFormat)
                }) {
                Text("Save")
            }
        }, dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        })
    }


@OptIn(DirectParsersAccess::class)
@Composable
internal fun HistoryItemContextMenu(
    expanded: Boolean,
    entry: ReadingHistoryEntry,
    userStore: UserDataStore,
    service: MangaService,
    onDismiss: () -> Unit,
    onOpen: () -> Unit,
    onContinueReading: () -> Unit = onOpen,
    onViewCover: () -> Unit = {},
    onRemoveWithUndo: () -> Unit = {
        userStore.removeFromHistory(entry.manga.id)
    },
    onDataChanged: () -> Unit
) {
    val isFav = remember(expanded, entry.manga.id) { userStore.isFavorite(entry.manga.id) }
    val isNotifyOn = remember(expanded, entry.manga.id) { userStore.isNotifyEnabled(entry.manga.id) }
    val scope = rememberCoroutineScope()

    DropdownMenu(
        expanded = expanded, onDismissRequest = onDismiss, modifier = Modifier.width(240.dp)
    ) {
        DropdownMenuItem(
            leadingIcon = { Icon(Icons.AutoMirrored.Rounded.MenuBook, contentDescription = null) },
            text = { Text("Continue Reading") },
            onClick = {
                onDismiss()
                onContinueReading()
            }
        )
        DropdownMenuItem(
            leadingIcon = { Icon(Icons.AutoMirrored.Rounded.OpenInNew, contentDescription = null) },
            text = { Text("Open Manga") },
            onClick = {
                onDismiss()
                onOpen()
            }
        )
        if (!entry.manga.coverUrl.isNullOrBlank()) {
            DropdownMenuItem(
                leadingIcon = { Icon(Icons.Rounded.Image, contentDescription = null) },
                text = { Text("View Cover Image") },
                onClick = {
                    onDismiss()
                    onViewCover()
                }
            )
        }
        DropdownMenuItem(
            leadingIcon = { Icon(Icons.Rounded.DoneAll, contentDescription = null) },
            text = { Text("Mark All Read / Clear Badge") },
            onClick = {
                userStore.clearFavoriteNewChapterBadge(entry.manga.id)
                val manga = entry.manga.toKotatsuManga()
                val src = runCatching { MangaParserSource.valueOf(entry.manga.sourceName) }.getOrNull()
                val lastCached = userStore.getCachedDetails(entry.manga.id)?.chapters?.lastOrNull()?.toKotatsuChapter()
                if (manga != null && src != null && lastCached != null) {
                    userStore.recordReadingProgress(manga, src, lastCached, 0)
                }
                onDataChanged()
                onDismiss()
            }
        )
        DropdownMenuItem(leadingIcon = {
            Icon(
                if (isFav) Icons.Rounded.Favorite else Icons.Outlined.FavoriteBorder, contentDescription = null
            )
        }, text = { Text(if (isFav) "Remove from Favorites" else "Add to Favorites") }, onClick = {
            val manga = entry.manga.toKotatsuManga()
            val src = runCatching { MangaParserSource.valueOf(entry.manga.sourceName) }.getOrNull()
            if (manga != null && src != null) {
                userStore.toggleFavorite(manga, src)
                onDataChanged()
            }
            onDismiss()
        })
        DropdownMenuItem(
            leadingIcon = {
                Icon(
                    if (isNotifyOn) Icons.Rounded.NotificationsActive else Icons.Rounded.NotificationsOff,
                    contentDescription = null
                )
            },
            text = {
                Text(
                    if (isNotifyOn) "New chapter alerts: ON" else "Check for new chapters & notify"
                )
            },
            onClick = {
                userStore.toggleHistoryNotify(entry)
                onDataChanged()
                onDismiss()
            }
        )
        DropdownMenuItem(
            leadingIcon = { Icon(Icons.Rounded.RestartAlt, contentDescription = null) },
            text = { Text("Reset Read Chapters") },
            onClick = {
                userStore.resetReadChapters(entry.manga.id)
                onDataChanged()
                onDismiss()
            })
        HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
        DropdownMenuItem(leadingIcon = {
            Icon(
                Icons.Rounded.DeleteOutline, contentDescription = null, tint = MaterialTheme.colorScheme.error
            )
        }, text = { Text("Remove from History", color = MaterialTheme.colorScheme.error) }, onClick = {
            onRemoveWithUndo()
            onDataChanged()
            onDismiss()
        })
        DropdownMenuItem(
            leadingIcon = { Icon(Icons.Rounded.Refresh, contentDescription = null) },
            text = { Text("Check for Updates") },
            onClick = {
                onDismiss()
                scope.launch {
                    val source = runCatching { MangaParserSource.valueOf(entry.manga.sourceName) }.getOrNull()
                        ?: return@launch
                    runCatching {
                        val stub = Manga(
                            id = entry.manga.id,
                            title = entry.manga.title,
                            altTitles = emptySet(),
                            url = entry.manga.url,
                            publicUrl = entry.manga.publicUrl,
                            rating = -1f,
                            contentRating = ContentRating.SAFE,
                            coverUrl = entry.manga.coverUrl,
                            tags = emptySet(),
                            state = null,
                            authors = emptySet(),
                            largeCoverUrl = null,
                            description = null,
                            chapters = null,
                            source = source
                        )
                        val details = service.getMangaDetails(source, stub)
                        val freshChapters = details.chapters.orEmpty()
                        if (freshChapters.isNotEmpty()) {
                            userStore.updateCachedDetails(
                                manga = details,
                                source = source,
                                freshChapters = freshChapters,
                                isBackgroundUpdateCheck = true
                            )
                            onDataChanged()
                        }
                    }.onFailure {
                        if (it is kotlinx.coroutines.CancellationException) {
                            ensureActive()
                        }
                    }
                }
            }
        )

    }
}
