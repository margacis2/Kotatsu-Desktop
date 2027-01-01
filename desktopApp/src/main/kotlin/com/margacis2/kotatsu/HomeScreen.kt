package com.margacis2.kotatsu

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import androidx.compose.material.icons.automirrored.rounded.ViewList
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import org.koitharu.kotatsu.parsers.DirectParsersAccess
import org.koitharu.kotatsu.parsers.model.Manga
import org.koitharu.kotatsu.parsers.model.MangaListFilter
import org.koitharu.kotatsu.parsers.model.MangaParserSource
import org.koitharu.kotatsu.parsers.model.SortOrder

private val HOME_SECTION_TITLES = mapOf(
    "CONTINUE_READING" to "Continue Reading",
    "RECENTLY_UPDATED" to "Recently Updated",
    "RECENTLY_READ" to "Recently Read",
    "BOOKMARKED_MANGA" to "Bookmarked Pages",
    "ACTIVE_DOWNLOADS" to "Active Downloads",
    "POPULAR_MANGA" to "Popular Manga",
    "RECENTLY_ADDED" to "Recently Added to Library",
    "LATEST_CHAPTERS" to "Latest Chapters",
    "RECENT_SOURCES" to "Active Sources",
    "READING_STATS" to "Reading Statistics"
)

@OptIn(DirectParsersAccess::class)
@Composable
internal fun HomeScreen(
    favoritesList: List<SavedManga>,
    historyList: List<ReadingHistoryEntry>,
    bookmarks: List<PageBookmark>,
    updateFeed: List<UpdateFeedItem>,
    downloadTasks: Map<Long, MangaDownloadTask>,
    service: MangaService,
    appSettings: AppSettings,
    onSettingsChanged: (AppSettings) -> Unit,
    onOpenSavedManga: (SavedManga) -> Unit,
    onResumeHistory: (ReadingHistoryEntry) -> Unit,
    onOpenBookmark: (PageBookmark) -> Unit,
    onOpenManga: (Manga, MangaParserSource) -> Unit,
    onOpenSource: (MangaParserSource) -> Unit,
    onNavigateTab: (AppTab) -> Unit
) {
    var showCustomizeDialog by remember { mutableStateOf(false) }

    // Progressive loading for Popular Manga from first enabled source
    var popularManga by remember { mutableStateOf<List<Manga>>(emptyList()) }
    var popularSource by remember { mutableStateOf<MangaParserSource?>(null) }
    var popularLoading by remember { mutableStateOf(false) }
    var popularError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(appSettings.defaultLanguage, appSettings.hideNsfw, appSettings.disabledSourceNames) {
        val sources = service.getFilteredSources(appSettings.defaultLanguage, appSettings.hideNsfw)
            .filter { appSettings.enableAllSources || it.name !in appSettings.disabledSourceNames }
        val chosen = sources.firstOrNull { it.name.contains("MANGADEX", ignoreCase = true) }
            ?: sources.firstOrNull()
        popularSource = chosen
        if (chosen != null) {
            popularLoading = true
            popularError = null
            runCatching {
                service.searchManga(
                    source = chosen,
                    query = "",
                    sortOrder = SortOrder.POPULARITY,
                    hideNsfw = appSettings.hideNsfw
                )
            }.onSuccess { list ->
                popularManga = list.take(16)
            }.onFailure { err ->
                popularError = err.message ?: "Failed to load popular manga"
            }
            popularLoading = false
        }
    }

    val sectionsOrder = remember(appSettings.homeSectionsOrder) {
        val known = HOME_SECTION_TITLES.keys
        (appSettings.homeSectionsOrder.filter { it in known } + known.filter { it !in appSettings.homeSectionsOrder }).distinct()
    }
    val visibleSections = remember(sectionsOrder, appSettings.hiddenHomeSections) {
        sectionsOrder.filter { it !in appSettings.hiddenHomeSections }
    }
    val isListView = appSettings.homeViewMode == "LIST"

    Column(modifier = Modifier.fillMaxSize()) {
        // Header bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column {
                Text(
                    text = "Welcome back",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = "${favoritesList.size} in library • ${historyList.size} read • ${bookmarks.size} bookmarks",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                ) {
                    Row(modifier = Modifier.padding(2.dp)) {
                        IconButton(
                            modifier = Modifier.size(32.dp),
                            onClick = { onSettingsChanged(appSettings.copy(homeViewMode = "GRID")) }
                        ) {
                            Icon(
                                Icons.Rounded.GridView,
                                contentDescription = "Grid View",
                                tint = if (!isListView) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                        IconButton(
                            modifier = Modifier.size(32.dp),
                            onClick = { onSettingsChanged(appSettings.copy(homeViewMode = "LIST")) }
                        ) {
                            Icon(
                                Icons.AutoMirrored.Rounded.ViewList,
                                contentDescription = "List View",
                                tint = if (isListView) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }
                OutlinedButton(
                    onClick = { onNavigateTab(AppTab.BROWSE) },
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Icon(Icons.Rounded.Explore, null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Browse")
                }
                FilledTonalButton(
                    onClick = { showCustomizeDialog = true },
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Icon(Icons.Rounded.Tune, null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Customize")
                }
            }
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 24.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(22.dp)
        ) {
            visibleSections.forEach { sectionId ->
                when (sectionId) {
                    "CONTINUE_READING" -> {
                        val continueItems = historyList.take(8)
                        if (continueItems.isNotEmpty()) {
                            item(key = "CONTINUE_READING") {
                                HomeSectionHeader("Continue Reading", "Jump back into your latest chapters") {
                                    onNavigateTab(AppTab.HISTORY)
                                }
                                Spacer(Modifier.height(10.dp))
                                if (isListView) {
                                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        continueItems.forEach { entry ->
                                            HomeListMangaRow(
                                                title = entry.manga.title,
                                                coverUrl = entry.manga.coverUrl,
                                                subtitle = "${entry.lastChapterTitle} • Page ${entry.lastPageIndex + 1}",
                                                meta = "${entry.manga.sourceName} • ${entry.readChapterIds.size} ch read",
                                                onClick = { onResumeHistory(entry) }
                                            )
                                        }
                                    }
                                } else {
                                    LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                        items(continueItems, key = { it.manga.id }) { entry ->
                                            ContinueReadingCard(entry = entry, onClick = { onResumeHistory(entry) })
                                        }
                                    }
                                }
                            }
                        }
                    }

                    "RECENTLY_UPDATED" -> {
                        val updated = favoritesList.filter { it.newChaptersCount > 0 }.take(12)
                        if (updated.isNotEmpty()) {
                            item(key = "RECENTLY_UPDATED") {
                                HomeSectionHeader("Recently Updated", "${updated.size} series with new chapters") {
                                    onNavigateTab(AppTab.UPDATES)
                                }
                                Spacer(Modifier.height(10.dp))
                                if (isListView) {
                                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        updated.forEach { saved ->
                                            HomeListMangaRow(
                                                title = saved.title,
                                                coverUrl = saved.coverUrl,
                                                subtitle = "+${saved.newChaptersCount} new chapter(s)",
                                                meta = "${saved.sourceName} • ${saved.authors.joinToString().ifBlank { "Unknown author" }}",
                                                badge = "+${saved.newChaptersCount}",
                                                onClick = { onOpenSavedManga(saved) }
                                            )
                                        }
                                    }
                                } else {
                                    LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                        items(updated, key = { it.id }) { saved ->
                                            CompactSavedMangaCard(
                                                saved = saved,
                                                badge = "+${saved.newChaptersCount}",
                                                onClick = { onOpenSavedManga(saved) }
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    "RECENTLY_READ" -> {
                        if (historyList.isNotEmpty()) {
                            item(key = "RECENTLY_READ") {
                                HomeSectionHeader("Recently Read") { onNavigateTab(AppTab.HISTORY) }
                                Spacer(Modifier.height(10.dp))
                                if (isListView) {
                                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        historyList.take(8).forEach { entry ->
                                            HomeListMangaRow(
                                                title = entry.manga.title,
                                                coverUrl = entry.manga.coverUrl,
                                                subtitle = "${entry.lastChapterTitle} • Page ${entry.lastPageIndex + 1}",
                                                meta = entry.manga.sourceName,
                                                onClick = { onOpenSavedManga(entry.manga) }
                                            )
                                        }
                                    }
                                } else {
                                    LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                        items(historyList.take(12), key = { "rr_${it.manga.id}" }) { entry ->
                                            CompactSavedMangaCard(
                                                saved = entry.manga,
                                                subtitle = entry.lastChapterTitle,
                                                onClick = { onOpenSavedManga(entry.manga) }
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    "BOOKMARKED_MANGA" -> {
                        if (bookmarks.isNotEmpty()) {
                            item(key = "BOOKMARKED_MANGA") {
                                HomeSectionHeader("Bookmarked Pages", "${bookmarks.size} saved") {
                                    onNavigateTab(AppTab.BOOKMARKS)
                                }
                                Spacer(Modifier.height(10.dp))
                                LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                    items(bookmarks.take(10), key = { it.id }) { bm ->
                                        Surface(
                                            modifier = Modifier
                                                .width(230.dp)
                                                .clip(RoundedCornerShape(8.dp))
                                                .clickable { onOpenBookmark(bm) },
                                            shape = RoundedCornerShape(8.dp),
                                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                                        ) {
                                            Row(
                                                modifier = Modifier.padding(10.dp),
                                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                AsyncImage(
                                                    model = bm.coverUrl,
                                                    contentDescription = bm.mangaTitle,
                                                    contentScale = ContentScale.Crop,
                                                    modifier = Modifier.size(44.dp, 62.dp).clip(RoundedCornerShape(6.dp))
                                                )
                                                Column(modifier = Modifier.weight(1f)) {
                                                    Text(bm.mangaTitle, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                                                    Text(bm.chapterTitle, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                                    Text("Page ${bm.pageIndex + 1}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    "ACTIVE_DOWNLOADS" -> {
                        val active = downloadTasks.values.filter {
                            it.status == DownloadTaskStatus.DOWNLOADING ||
                                it.status == DownloadTaskStatus.QUEUED ||
                                it.status == DownloadTaskStatus.PAUSED
                        }
                        if (active.isNotEmpty()) {
                            item(key = "ACTIVE_DOWNLOADS") {
                                HomeSectionHeader("Active Downloads", "${active.size} in queue") {
                                    onNavigateTab(AppTab.DOWNLOADS)
                                }
                                Spacer(Modifier.height(10.dp))
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    active.take(3).forEach { task ->
                                        Surface(
                                            shape = RoundedCornerShape(8.dp),
                                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                                        ) {
                                            Column(modifier = Modifier.fillMaxWidth().padding(12.dp)) {
                                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                                    Text(task.mangaTitle, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                                    Text("${(task.overallProgress * 100).toInt()}%", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                                                }
                                                Spacer(Modifier.height(6.dp))
                                                LinearProgressIndicator(progress = { task.overallProgress }, modifier = Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(3.dp)))
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    "POPULAR_MANGA" -> {
                        item(key = "POPULAR_MANGA") {
                            HomeSectionHeader(
                                title = "Popular Manga",
                                subtitle = popularSource?.let { "From ${it.title}" }
                            ) { onNavigateTab(AppTab.BROWSE) }
                            Spacer(Modifier.height(10.dp))
                            when {
                                popularLoading -> {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                                        Text("Loading popular titles...", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                                popularError != null -> {
                                    Text("Could not load popular manga: $popularError", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                                }
                                popularManga.isNotEmpty() && popularSource != null -> {
                                    val activePopSource = popularSource!!
                                    if (isListView) {
                                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                            popularManga.take(10).forEach { manga ->
                                                HomeListMangaRow(
                                                    title = manga.title,
                                                    coverUrl = manga.coverUrl,
                                                    subtitle = manga.authors.joinToString().ifBlank { "Unknown author" },
                                                    meta = "${activePopSource.title} • ${manga.state?.name ?: "Ongoing"}",
                                                    badge = if (manga.rating > 0f) String.format("%.1f★", manga.rating * 5f) else null,
                                                    onClick = { onOpenManga(manga, activePopSource) }
                                                )
                                            }
                                        }
                                    } else {
                                        LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                            items(popularManga, key = { it.id }) { manga ->
                                                Surface(
                                                    modifier = Modifier
                                                        .width(135.dp)
                                                        .clip(RoundedCornerShape(8.dp))
                                                        .clickable { onOpenManga(manga, activePopSource) },
                                                    shape = RoundedCornerShape(8.dp),
                                                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                                                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
                                                ) {
                                                    Column {
                                                        AsyncImage(
                                                            model = manga.coverUrl,
                                                            contentDescription = manga.title,
                                                            contentScale = ContentScale.Crop,
                                                            modifier = Modifier.fillMaxWidth().height(185.dp)
                                                        )
                                                        Text(
                                                            text = manga.title,
                                                            maxLines = 2,
                                                            overflow = TextOverflow.Ellipsis,
                                                            style = MaterialTheme.typography.labelMedium,
                                                            modifier = Modifier.padding(8.dp)
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    "RECENTLY_ADDED" -> {
                        val added = favoritesList.sortedByDescending { it.addedAt }.take(12)
                        if (added.isNotEmpty()) {
                            item(key = "RECENTLY_ADDED") {
                                HomeSectionHeader("Recently Added to Library") { onNavigateTab(AppTab.FAVORITES) }
                                Spacer(Modifier.height(10.dp))
                                if (isListView) {
                                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        added.forEach { saved ->
                                            HomeListMangaRow(
                                                title = saved.title,
                                                coverUrl = saved.coverUrl,
                                                subtitle = saved.authors.joinToString().ifBlank { "Unknown author" },
                                                meta = "${saved.sourceName} • ${saved.stateName ?: "Library"}",
                                                onClick = { onOpenSavedManga(saved) }
                                            )
                                        }
                                    }
                                } else {
                                    LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                        items(added, key = { "add_${it.id}" }) { saved ->
                                            CompactSavedMangaCard(saved = saved, onClick = { onOpenSavedManga(saved) })
                                        }
                                    }
                                }
                            }
                        }
                    }

                    "LATEST_CHAPTERS" -> {
                        if (updateFeed.isNotEmpty()) {
                            item(key = "LATEST_CHAPTERS") {
                                HomeSectionHeader("Latest Chapters") { onNavigateTab(AppTab.UPDATES) }
                                Spacer(Modifier.height(10.dp))
                                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    updateFeed.take(5).forEach { item ->
                                        Surface(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clip(RoundedCornerShape(8.dp))
                                                .clickable {
                                                    favoritesList.find { it.id == item.mangaId }?.let(onOpenSavedManga)
                                                },
                                            shape = RoundedCornerShape(8.dp),
                                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
                                        ) {
                                            Row(
                                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.SpaceBetween
                                            ) {
                                                Column(modifier = Modifier.weight(1f)) {
                                                    Text(item.mangaTitle, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                                    if (item.latestChapterTitle.isNotBlank()) {
                                                        Text(item.latestChapterTitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                                    }
                                                }
                                                Badge(containerColor = MaterialTheme.colorScheme.primaryContainer) {
                                                    Text("+${item.newChaptersCount}", modifier = Modifier.padding(horizontal = 4.dp))
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    "RECENT_SOURCES" -> {
                        val recentSources = (historyList.map { it.manga.sourceName } + favoritesList.map { it.sourceName })
                            .distinct()
                            .mapNotNull { name -> runCatching { MangaParserSource.valueOf(name) }.getOrNull() }
                            .take(8)
                        if (recentSources.isNotEmpty()) {
                            item(key = "RECENT_SOURCES") {
                                HomeSectionHeader("Active Sources") { onNavigateTab(AppTab.SOURCES) }
                                Spacer(Modifier.height(10.dp))
                                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    items(recentSources, key = { it.name }) { src ->
                                        AssistChip(
                                            onClick = { onOpenSource(src) },
                                            label = { Text(src.title) },
                                            leadingIcon = { Icon(Icons.Rounded.Extension, null, modifier = Modifier.size(16.dp)) }
                                        )
                                    }
                                }
                            }
                        }
                    }

                    "READING_STATS" -> {
                        item(key = "READING_STATS") {
                            val totalChaptersRead = remember(historyList) { historyList.sumOf { it.readChapterIds.size } }
                            Surface(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable { onNavigateTab(AppTab.STATISTICS) },
                                shape = RoundedCornerShape(10.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                            ) {
                                Row(
                                    modifier = Modifier.padding(16.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                        Icon(Icons.Rounded.BarChart, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(28.dp))
                                        Column {
                                            Text("Reading Statistics", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                                            Text(
                                                "${favoritesList.size} Library Titles • ${historyList.size} Series Read • $totalChaptersRead Chapters Completed",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    }
                                    TextButton(onClick = { onNavigateTab(AppTab.STATISTICS) }) {
                                        Text("View Details")
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showCustomizeDialog) {
        AlertDialog(
            onDismissRequest = { showCustomizeDialog = false },
            title = { Text("Customize Home Dashboard", fontWeight = FontWeight.SemiBold) },
            text = {
                LazyColumn(
                    modifier = Modifier.heightIn(max = 420.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    items(sectionsOrder.size) { index ->
                        val id = sectionsOrder[index]
                        val visible = id !in appSettings.hiddenHomeSections
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Checkbox(
                                checked = visible,
                                onCheckedChange = { checked ->
                                    val newHidden = if (checked) appSettings.hiddenHomeSections - id else appSettings.hiddenHomeSections + id
                                    onSettingsChanged(appSettings.copy(hiddenHomeSections = newHidden))
                                }
                            )
                            Text(HOME_SECTION_TITLES[id] ?: id, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                            IconButton(
                                enabled = index > 0,
                                onClick = {
                                    val mutable = sectionsOrder.toMutableList()
                                    val tmp = mutable[index - 1]
                                    mutable[index - 1] = mutable[index]
                                    mutable[index] = tmp
                                    onSettingsChanged(appSettings.copy(homeSectionsOrder = mutable))
                                }
                            ) { Icon(Icons.Rounded.ArrowUpward, "Move up", modifier = Modifier.size(18.dp)) }
                            IconButton(
                                enabled = index < sectionsOrder.lastIndex,
                                onClick = {
                                    val mutable = sectionsOrder.toMutableList()
                                    val tmp = mutable[index + 1]
                                    mutable[index + 1] = mutable[index]
                                    mutable[index] = tmp
                                    onSettingsChanged(appSettings.copy(homeSectionsOrder = mutable))
                                }
                            ) { Icon(Icons.Rounded.ArrowDownward, "Move down", modifier = Modifier.size(18.dp)) }
                        }
                    }
                }
            },
            confirmButton = {
                Button(onClick = { showCustomizeDialog = false }) { Text("Done") }
            }
        )
    }
}

@Composable
private fun HomeSectionHeader(
    title: String,
    subtitle: String? = null,
    onSeeAll: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            if (!subtitle.isNullOrBlank()) {
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        TextButton(onClick = onSeeAll) { Text("See all") }
    }
}

@Composable
private fun ContinueReadingCard(
    entry: ReadingHistoryEntry,
    onClick: () -> Unit
) {
    Surface(
        modifier = Modifier
            .width(270.dp)
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
    ) {
        Row(
            modifier = Modifier.padding(10.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            AsyncImage(
                model = entry.manga.coverUrl,
                contentDescription = entry.manga.title,
                contentScale = ContentScale.Crop,
                modifier = Modifier.size(58.dp, 82.dp).clip(RoundedCornerShape(6.dp))
            )
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(entry.manga.title, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Text(entry.lastChapterTitle, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Icon(Icons.AutoMirrored.Rounded.MenuBook, null, modifier = Modifier.size(14.dp), tint = MaterialTheme.colorScheme.primary)
                    Text("Page ${entry.lastPageIndex + 1}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                }
            }
        }
    }
}

@Composable
private fun CompactSavedMangaCard(
    saved: SavedManga,
    subtitle: String? = null,
    badge: String? = null,
    onClick: () -> Unit
) {
    Surface(
        modifier = Modifier
            .width(135.dp)
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
    ) {
        Column {
            Box(modifier = Modifier.fillMaxWidth().height(185.dp)) {
                AsyncImage(
                    model = saved.coverUrl,
                    contentDescription = saved.title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
                if (!badge.isNullOrBlank()) {
                    Surface(
                        color = MaterialTheme.colorScheme.primary,
                        shape = RoundedCornerShape(6.dp),
                        modifier = Modifier.align(Alignment.TopEnd).padding(6.dp)
                    ) {
                        Text(badge, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onPrimary, modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp))
                    }
                }
            }
            Column(modifier = Modifier.padding(8.dp)) {
                Text(saved.title, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelMedium)
                if (!subtitle.isNullOrBlank()) {
                    Text(subtitle, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun HomeListMangaRow(
    title: String,
    coverUrl: String?,
    subtitle: String,
    meta: String,
    badge: String? = null,
    onClick: () -> Unit
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
    ) {
        Row(
            modifier = Modifier.padding(10.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            AsyncImage(
                model = coverUrl,
                contentDescription = title,
                contentScale = ContentScale.Crop,
                modifier = Modifier.size(48.dp, 68.dp).clip(RoundedCornerShape(6.dp))
            )
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Text(subtitle, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                Text(meta, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (!badge.isNullOrBlank()) {
                Surface(color = MaterialTheme.colorScheme.primaryContainer, shape = RoundedCornerShape(6.dp)) {
                    Text(badge, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onPrimaryContainer, modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp))
                }
            }
        }
    }
}
