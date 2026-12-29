package com.margacis2.kotatsu.android.feature.history

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.margacis2.kotatsu.android.core.common.AndroidChapterEntity
import com.margacis2.kotatsu.android.core.common.AndroidMangaEntity
import com.margacis2.kotatsu.android.core.common.FormatUtils
import com.margacis2.kotatsu.android.core.database.HistoryEntryEntity
import com.margacis2.kotatsu.android.core.database.KotatsuAndroidDatabase
import com.margacis2.kotatsu.android.core.design.*
import com.kishore.kotatsu.companion.core.ReadingStatsCalculator
import com.kishore.kotatsu.companion.core.StatsTimePeriod
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun HistoryScreen(
    db: KotatsuAndroidDatabase,
    onOpenMangaDetails: (AndroidMangaEntity) -> Unit,
    onOpenReader: (AndroidMangaEntity, AndroidChapterEntity, Int) -> Unit,
    onBack: (() -> Unit)? = null
) {
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val history by db.historyEntries.collectAsState()
    val mangaList by db.mangaList.collectAsState()
    val chaptersByManga by db.chaptersByManga.collectAsState()

    var query by remember { mutableStateOf("") }
    var sourceFilter by remember { mutableStateOf<String?>(null) }
    var selectedIds by remember { mutableStateOf<Set<Long>>(emptySet()) }
    var showClearAllDialog by remember { mutableStateOf(false) }
    var showStatsView by remember { mutableStateOf(false) }
    var selectedPeriod by remember { mutableStateOf(StatsTimePeriod.WEEK) }
    var showClearStatsDialog by remember { mutableStateOf(false) }
    val readingActivity by db.readingActivity.collectAsState()
    val settings by db.settings.collectAsState()
    val statsSummary = remember(readingActivity, selectedPeriod) {
        ReadingStatsCalculator.summarize(readingActivity, selectedPeriod)
    }

    val mangaById = remember(mangaList) { mangaList.associateBy { it.mangaId } }
    val joined = remember(history, mangaById, query, sourceFilter) {
        history.mapNotNull { entry ->
            val m = mangaById[entry.mangaId] ?: return@mapNotNull null
            val qOk = query.isBlank() || m.title.contains(query, ignoreCase = true) || entry.lastChapterTitle.contains(query, ignoreCase = true)
            val srcOk = sourceFilter == null || m.sourceName == sourceFilter
            if (qOk && srcOk) entry to m else null
        }
    }
    val sources = remember(history, mangaById) {
        history.mapNotNull { mangaById[it.mangaId]?.sourceName }.distinct()
    }

    fun deleteWithUndo(targets: Set<Long>, message: String) {
        val removed: List<HistoryEntryEntity> = db.deleteHistoryEntries(targets)
        selectedIds = emptySet()
        if (removed.isNotEmpty()) {
            scope.launch {
                snackbarHostState.currentSnackbarData?.dismiss()
                val res = snackbarHostState.showSnackbar(
                    message = message,
                    actionLabel = "Undo",
                    duration = SnackbarDuration.Short
                )
                if (res == SnackbarResult.ActionPerformed) {
                    db.restoreHistoryEntries(removed)
                }
            }
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        when {
                            selectedIds.isNotEmpty() -> "${selectedIds.size} selected"
                            showStatsView -> "Reading Statistics"
                            else -> "History (${joined.size})"
                        },
                        style = MaterialTheme.typography.titleLarge
                    )
                },
                navigationIcon = {
                    if (selectedIds.isNotEmpty()) {
                        IconButton(onClick = { selectedIds = emptySet() }) { Icon(AppIcons.Close, "Cancel Selection") }
                    } else if (onBack != null) {
                        IconButton(onClick = onBack) { Icon(AppIcons.ArrowBack, "Back") }
                    }
                },
                actions = {
                    if (selectedIds.isNotEmpty()) {
                        TextButton(onClick = { selectedIds = joined.map { it.first.mangaId }.toSet() }) {
                            Text("All")
                        }
                        IconButton(onClick = {
                            deleteWithUndo(selectedIds, "Removed ${selectedIds.size} item(s) from history")
                        }) {
                            Icon(AppIcons.Delete, "Delete Selected", tint = MaterialTheme.colorScheme.error)
                        }
                    } else {
                        TextButton(onClick = { showStatsView = !showStatsView }) {
                            Text(if (showStatsView) "History" else "Statistics")
                        }
                        if (!showStatsView && history.isNotEmpty()) {
                            TextButton(onClick = { showClearAllDialog = true }) {
                                Text("Clear All", color = MaterialTheme.colorScheme.error)
                            }
                        } else if (showStatsView && readingActivity.isNotEmpty()) {
                            TextButton(onClick = { showClearStatsDialog = true }) {
                                Text("Clear Stats", color = MaterialTheme.colorScheme.error)
                            }
                        }
                    }
                }
            )
        }
    ) { padding ->
        if (showStatsView) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("Track Reading Activity", style = MaterialTheme.typography.titleSmall)
                        Text(
                            "Local-only reading time, pages & streaks",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = settings.trackReadingActivity,
                        onCheckedChange = { db.updateSettings(settings.copy(trackReadingActivity = it)) }
                    )
                }

                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(StatsTimePeriod.entries) { period ->
                        FilterChip(
                            selected = selectedPeriod == period,
                            onClick = { selectedPeriod = period },
                            label = { Text(period.label) }
                        )
                    }
                }

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    EditorialCard(Modifier.weight(1f)) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("Reading Time", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.secondary)
                            Text(ReadingStatsCalculator.formatDuration(statsSummary.totalDurationMs), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                            Text("${statsSummary.sessionsCount} session(s)", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                    EditorialCard(Modifier.weight(1f)) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("Pages Read", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.secondary)
                            Text("${statsSummary.totalPagesRead}", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                            Text("${statsSummary.chaptersCompleted} ch • ${statsSummary.mangaCompleted} completed", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }

                EditorialCard(Modifier.fillMaxWidth()) {
                    Row(
                        Modifier.fillMaxWidth().padding(12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            Text("Current Streak", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.secondary)
                            Text("${statsSummary.currentStreakDays} day(s)", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        }
                        Column(horizontalAlignment = Alignment.End) {
                            Text("Longest Streak", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.secondary)
                            Text("${statsSummary.longestStreakDays} day(s)", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        }
                    }
                }

                EditorialCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Daily Activity (Last 12 Weeks)", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        val weeks = statsSummary.heatmapDays.chunked(7)
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            weeks.forEach { week ->
                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    week.forEach { cell ->
                                        val col = when (cell.level) {
                                            1 -> MaterialTheme.colorScheme.primary.copy(alpha = 0.25f)
                                            2 -> MaterialTheme.colorScheme.primary.copy(alpha = 0.48f)
                                            3 -> MaterialTheme.colorScheme.primary.copy(alpha = 0.72f)
                                            4 -> MaterialTheme.colorScheme.primary
                                            else -> MaterialTheme.colorScheme.surfaceVariant
                                        }
                                        Box(
                                            modifier = Modifier
                                                .size(13.dp)
                                                .clip(RoundedCornerShape(3.dp))
                                                .background(col)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                EditorialCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Most-Read Manga (${selectedPeriod.label})", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        if (statsSummary.topManga.isEmpty()) {
                            Text("No local sessions recorded yet in this period.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        } else {
                            statsSummary.topManga.forEach { item ->
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text(item.title, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                                    Spacer(Modifier.width(8.dp))
                                    Text("${ReadingStatsCalculator.formatDuration(item.totalDurationMs)} • ${item.totalPagesRead}p", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                                }
                            }
                        }
                    }
                }
            }
        } else {
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            Column(
                modifier = Modifier.padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = { Text("Search reading history...") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                if (sources.size > 1) {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        item {
                            FilterChip(selected = sourceFilter == null, onClick = { sourceFilter = null }, label = { Text("All Sources") })
                        }
                        items(sources) { src ->
                            FilterChip(selected = sourceFilter == src, onClick = { sourceFilter = src }, label = { Text(src) })
                        }
                    }
                }
            }

            if (joined.isEmpty()) {
                Box(Modifier.fillMaxSize().padding(16.dp), contentAlignment = Alignment.Center) {
                    StatePlaceholderCard(
                        title = "No Reading History",
                        subtitle = "Chapters you read appear here. Removing history preserves your favorites and offline downloads."
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    items(joined, key = { it.first.mangaId }) { (entry, manga) ->
                        val isSelected = entry.mangaId in selectedIds
                        val chapters = chaptersByManga[manga.mangaId].orEmpty()
                        val targetCh = chapters.firstOrNull { it.chapterId == entry.lastChapterId }
                        val hasOffline = chapters.any { it.isLocallyAvailable }

                        EditorialCard(cornerRadius = 14.dp) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .combinedClickable(
                                        onClick = {
                                            if (selectedIds.isNotEmpty()) {
                                                selectedIds = if (isSelected) selectedIds - entry.mangaId else selectedIds + entry.mangaId
                                            } else {
                                                onOpenMangaDetails(manga)
                                            }
                                        },
                                        onLongClick = {
                                            selectedIds = if (isSelected) selectedIds - entry.mangaId else selectedIds + entry.mangaId
                                        }
                                    )
                                    .padding(12.dp),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                MangaCoverArtwork(
                                    localCoverPath = manga.coverPath,
                                    remoteCoverUrl = manga.remoteCoverUrl,
                                    title = manga.title,
                                    refererUrl = manga.publicUrl,
                                    modifier = Modifier.size(width = 60.dp, height = 86.dp)
                                )
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(3.dp)
                                ) {
                                    Text(
                                        manga.title,
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        buildString {
                                            append(entry.lastChapterTitle.ifBlank { "Ch. ${entry.lastChapterNumber}" })
                                            append(" • Page ${entry.lastPageIndex + 1}")
                                            if (entry.totalPages > 0) append("/${entry.totalPages}")
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        buildString {
                                            append(manga.sourceName)
                                            append(" • ${FormatUtils.formatTimestamp(entry.updatedAt)}")
                                            if (hasOffline) append(" • Offline")
                                        },
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (hasOffline) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                if (selectedIds.isNotEmpty()) {
                                    Checkbox(
                                        checked = isSelected,
                                        onCheckedChange = { on ->
                                            selectedIds = if (on) selectedIds + entry.mangaId else selectedIds - entry.mangaId
                                        }
                                    )
                                } else {
                                    Row {
                                        if (targetCh != null) {
                                            IconButton(onClick = { onOpenReader(manga, targetCh, entry.lastPageIndex) }) {
                                                Icon(AppIcons.PlayArrow, "Continue Reading", tint = MaterialTheme.colorScheme.primary)
                                            }
                                        }
                                        IconButton(onClick = {
                                            deleteWithUndo(setOf(entry.mangaId), "Removed '${manga.title}' from history")
                                        }) {
                                            Icon(AppIcons.Delete, "Delete History Entry")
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
    }

    if (showClearStatsDialog) {
        AlertDialog(
            onDismissRequest = { showClearStatsDialog = false },
            title = { Text("Clear Reading Statistics?") },
            text = { Text("Deletes all locally recorded reading durations, pages read, and streaks. Favorites, downloads, and history remain untouched.") },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    onClick = {
                        showClearStatsDialog = false
                        db.clearReadingActivity()
                    }
                ) { Text("Clear Stats") }
            },
            dismissButton = {
                TextButton(onClick = { showClearStatsDialog = false }) { Text("Cancel") }
            }
        )
    }

    if (showClearAllDialog) {
        AlertDialog(
            onDismissRequest = { showClearAllDialog = false },
            title = { Text("Clear Reading History?") },
            text = {
                Text("This clears all ${history.size} history entries. Favorites, downloaded CBZ chapters, and bookmarks remain untouched.")
            },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    onClick = {
                        showClearAllDialog = false
                        val removed = db.clearAllHistory()
                        if (removed.isNotEmpty()) {
                            scope.launch {
                                val res = snackbarHostState.showSnackbar("Cleared reading history", "Undo")
                                if (res == SnackbarResult.ActionPerformed) db.restoreHistoryEntries(removed)
                            }
                        }
                    }
                ) { Text("Clear History") }
            },
            dismissButton = {
                TextButton(onClick = { showClearAllDialog = false }) { Text("Cancel") }
            }
        )
    }
}
