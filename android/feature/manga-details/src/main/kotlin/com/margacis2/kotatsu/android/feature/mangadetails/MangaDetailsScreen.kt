package com.margacis2.kotatsu.android.feature.mangadetails

import android.graphics.Typeface
import android.text.Html
import android.text.Spanned
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.UnderlineSpan
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.margacis2.kotatsu.android.core.ai.AndroidColorizationManager
import com.margacis2.kotatsu.android.core.common.*
import com.margacis2.kotatsu.android.core.database.KotatsuAndroidDatabase
import com.margacis2.kotatsu.android.core.design.*
import com.margacis2.kotatsu.android.core.downloads.DownloadRepository
import com.margacis2.kotatsu.android.core.parser.AndroidMangaRepository
import com.margacis2.kotatsu.android.core.sync.TransferManager
import kotlinx.coroutines.launch
import org.koitharu.kotatsu.parsers.model.Manga
import java.io.File

private enum class ChapterFilterMode(val label: String) {
    ALL("All"),
    UNREAD("Unread"),
    OFFLINE("Offline")
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class, org.koitharu.kotatsu.parsers.DirectParsersAccess::class)
@Composable
fun MangaDetailsScreen(
    mangaId: Long,
    db: KotatsuAndroidDatabase,
    mangaRepo: AndroidMangaRepository,
    downloadRepo: DownloadRepository,
    transferManager: TransferManager,
    colorManager: AndroidColorizationManager,
    onBack: () -> Unit,
    onOpenReader: (AndroidMangaEntity, AndroidChapterEntity, Int) -> Unit,
    onOpenRelatedManga: (AndroidMangaEntity) -> Unit,
    onOpenSourceMigrationSearch: (String) -> Unit,
    onOpenSourceCatalog: (String) -> Unit = {},
    onOpenAuthorSearch: (String) -> Unit = onOpenSourceMigrationSearch,
    onOpenTagCatalog: (String, String) -> Unit = { _, tag -> onOpenSourceMigrationSearch(tag) },
    onOpenTagGlobalSearch: (String) -> Unit = onOpenSourceMigrationSearch,
    onOpenDownloads: (() -> Unit)? = null
) {
    val scope = rememberCoroutineScope()
    val mangaList by db.mangaList.collectAsState()
    val chaptersMap by db.chaptersByManga.collectAsState()
    val history by db.historyEntries.collectAsState()
    val progressMap by db.progressBySeriesKey.collectAsState()
    val categories by db.categories.collectAsState()
    val conflicts by db.conflicts.collectAsState()
    val pairedPcs by db.pairedPcs.collectAsState()
    val downloadTasks by db.downloadTasks.collectAsState()
    val settings by db.settings.collectAsState()
    val allTrackerLinks by db.trackerLinks.collectAsState()
    val mangaTrackerLinks = remember(allTrackerLinks, mangaId) { allTrackerLinks.filter { it.mangaId == mangaId } }
    val context = androidx.compose.ui.platform.LocalContext.current
    val trackerRepo = remember(context, db) {
        com.margacis2.kotatsu.android.core.sync.AndroidTrackerRepository(
            context,
            db,
            com.margacis2.kotatsu.android.core.network.AndroidNetworkStack.getInstance(context, db)
        )
    }

    val manga = mangaList.firstOrNull { it.mangaId == mangaId }
    val chapters = chaptersMap[mangaId].orEmpty()
    val hist = history.firstOrNull { it.mangaId == mangaId }
    val progress = remember(manga, progressMap) { manga?.let { db.getProgressForManga(it) } }
    val activePc = pairedPcs.firstOrNull { it.isActive }
    val seriesConflict = remember(manga, conflicts) {
        if (manga == null) null else conflicts.firstOrNull { !it.resolved && it.seriesKey == manga.seriesKey }
    }

    var isRefreshing by remember { mutableStateOf(false) }
    var refreshError by remember { mutableStateOf<String?>(null) }
    var relatedManga by remember { mutableStateOf<List<Manga>>(emptyList()) }
    var descriptionExpanded by remember { mutableStateOf(false) }
    var tagsExpanded by remember { mutableStateOf(false) }
    var showCoverPreview by remember { mutableStateOf(false) }
    var showCategorySheet by remember { mutableStateOf(false) }
    var showTrackerSheet by remember { mutableStateOf(false) }
    var showOverflowMenu by remember { mutableStateOf(false) }
    var showEditDialog by remember { mutableStateOf(false) }
    var showStatsDialog by remember { mutableStateOf(false) }
    var selectedTagForAction by remember { mutableStateOf<String?>(null) }

    var chapterQuery by remember { mutableStateOf("") }
    var chapterFilter by remember { mutableStateOf(ChapterFilterMode.ALL) }
    val perMangaPrefsMap by db.perMangaPrefs.collectAsState()
    val savedMangaPrefs = perMangaPrefsMap[mangaId] ?: PerMangaReaderPrefs(mangaId = mangaId)
    val sortDescending = savedMangaPrefs.chapterSortDescending
    val chapterGridMode = savedMangaPrefs.chapterGridMode
    var selectedBranch by remember { mutableStateOf(savedMangaPrefs.selectedBranch) }
    var selectedChapterIds by remember { mutableStateOf<Set<Long>>(emptySet()) }
    var feedbackBanner by remember { mutableStateOf<String?>(null) }
    var pendingBatchConfirmChapters by remember { mutableStateOf<List<AndroidChapterEntity>?>(null) }

    fun setSortDescendingPersisted(descending: Boolean) {
        db.savePerMangaReaderPrefs(savedMangaPrefs.copy(chapterSortDescending = descending))
    }

    fun toggleChapterGridPersisted() {
        db.savePerMangaReaderPrefs(savedMangaPrefs.copy(chapterGridMode = !chapterGridMode))
    }

    fun triggerDownloadUnreadSafe(unread: List<AndroidChapterEntity>) {
        val targetManga = manga ?: return
        if (unread.isEmpty()) {
            feedbackBanner = "No online unread chapters to download."
        } else if (unread.size > 5) {
            pendingBatchConfirmChapters = unread
        } else {
            val count = downloadRepo.enqueueBatchDownload(targetManga, unread)
            feedbackBanner = "Downloading $count chapter(s) cleanly one-by-one."
        }
    }

    LaunchedEffect(mangaId) {
        val current = db.mangaList.value.firstOrNull { it.mangaId == mangaId } ?: return@LaunchedEffect
        if (current.url.isNotBlank() && current.sourceName != "LOCAL_CBZ") {
            isRefreshing = true
            refreshError = null
            mangaRepo.refreshMangaDetailsFromEntity(current)
                .onSuccess { details -> relatedManga = details.relatedManga }
                .onFailure { err ->
                    if (chapters.isEmpty()) refreshError = err.message ?: "Failed to load online details"
                }
            isRefreshing = false
        }
    }

    if (manga == null) {
        Box(Modifier.fillMaxSize().padding(16.dp), contentAlignment = Alignment.Center) {
            StatePlaceholderCard(
                title = "Manga Unavailable",
                subtitle = "This title is no longer in local storage.",
                actionLabel = "Go Back",
                onAction = onBack
            )
        }
        return
    }

    val availableBranches = remember(chapters) {
        chapters.mapNotNull { it.branch?.takeIf { b -> b.isNotBlank() } }.distinct()
    }
    val readIds = hist?.readChapterIds ?: emptySet()
    val filteredChapters = remember(chapters, chapterQuery, chapterFilter, sortDescending, selectedBranch, readIds) {
        val base = chapters.filter { ch ->
            val branchOk = selectedBranch == null || ch.branch == selectedBranch
            val qOk = chapterQuery.isBlank() || ch.title.contains(chapterQuery, ignoreCase = true)
            val modeOk = when (chapterFilter) {
                ChapterFilterMode.ALL -> true
                ChapterFilterMode.UNREAD -> ch.chapterId !in readIds
                ChapterFilterMode.OFFLINE -> ch.isLocallyAvailable
            }
            branchOk && qOk && modeOk
        }
        if (sortDescending) base.sortedWith(compareByDescending<AndroidChapterEntity> { it.number }.thenByDescending { it.chapterId })
        else base.sortedWith(compareBy<AndroidChapterEntity> { it.number }.thenBy { it.chapterId })
    }

    val resumeChapter = remember(chapters, progress, hist) {
        val targetId = progress?.chapterId ?: hist?.lastChapterId
        chapters.firstOrNull { it.chapterId == targetId }
            ?: chapters.firstOrNull { it.syncKey == progress?.syncKey }
            ?: chapters.minByOrNull { it.number }
            ?: chapters.firstOrNull()
    }
    val resumePageIndex = when {
        progress != null && !progress.isDeleted -> progress.pageIndex
        hist != null -> hist.lastPageIndex
        else -> 0
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    if (selectedChapterIds.isNotEmpty()) {
                        Text("${selectedChapterIds.size} selected")
                    } else {
                        Text(manga.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                },
                navigationIcon = {
                    IconButton(onClick = {
                        if (selectedChapterIds.isNotEmpty()) selectedChapterIds = emptySet() else onBack()
                    }) {
                        Icon(if (selectedChapterIds.isNotEmpty()) AppIcons.Close else AppIcons.ArrowBack, "Back")
                    }
                },
                actions = {
                    if (selectedChapterIds.isNotEmpty()) {
                        TextButton(onClick = {
                            selectedChapterIds = filteredChapters.map { it.chapterId }.toSet()
                        }) { Text("All") }
                        TextButton(onClick = {
                            val picks = chapters.filter { it.chapterId in selectedChapterIds }
                            val queued = downloadRepo.enqueueBatchDownload(manga, picks)
                            selectedChapterIds = emptySet()
                            feedbackBanner = "Queued $queued chapter(s) for offline download."
                        }) { Text("DL") }
                        TextButton(onClick = {
                            db.markChaptersReadStatus(mangaId, selectedChapterIds, read = true)
                            selectedChapterIds = emptySet()
                        }) { Text("Read") }
                    } else {
                        IconButton(onClick = { db.toggleFavorite(manga) }) {
                            Icon(
                                if (manga.isFavorite) AppIcons.FavoriteFilled else AppIcons.FavoriteOutline,
                                contentDescription = "Favorite",
                                tint = if (manga.isFavorite) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        IconButton(onClick = {
                            scope.launch {
                                isRefreshing = true
                                mangaRepo.refreshMangaDetailsFromEntity(manga)
                                    .onSuccess { relatedManga = it.relatedManga; refreshError = null }
                                    .onFailure { refreshError = it.message ?: "Refresh failed" }
                                isRefreshing = false
                            }
                        }) {
                            Icon(AppIcons.Sync, contentDescription = "Refresh Chapters")
                        }
                        if (onOpenDownloads != null) {
                            IconButton(onClick = onOpenDownloads) {
                                Icon(AppIcons.Download, contentDescription = "Downloads & Queue")
                            }
                        }
                        Box {
                            IconButton(onClick = { showOverflowMenu = true }) {
                                Icon(AppIcons.MoreVert, contentDescription = "More options")
                            }
                            DropdownMenu(
                                expanded = showOverflowMenu,
                                onDismissRequest = { showOverflowMenu = false }
                            ) {
                                DropdownMenuItem(
                                    text = { Text("Edit") },
                                    onClick = {
                                        showOverflowMenu = false
                                        showEditDialog = true
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text("Statistics") },
                                    onClick = {
                                        showOverflowMenu = false
                                        showStatsDialog = true
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text("Find similar") },
                                    onClick = {
                                        showOverflowMenu = false
                                        val simQuery = manga.tags.firstOrNull { !it.contains(':') }
                                            ?: manga.authors.firstOrNull()
                                            ?: manga.title
                                        onOpenTagGlobalSearch(simQuery)
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text("Alternatives") },
                                    onClick = {
                                        showOverflowMenu = false
                                        onOpenSourceMigrationSearch(manga.title)
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text("Open in web browser") },
                                    onClick = {
                                        showOverflowMenu = false
                                        val rawUrl = manga.publicUrl.ifBlank { manga.url }
                                        val ok = com.margacis2.kotatsu.android.core.network.InAppBrowserCoordinator
                                            .open(rawUrl, manga.title)
                                            .onFailure { err ->
                                                feedbackBanner = err.message ?: "No valid web URL available for this manga."
                                            }
                                            .isSuccess
                                        if (ok) feedbackBanner = null
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text("Create shortcut") },
                                    onClick = {
                                        showOverflowMenu = false
                                        val pinned = runCatching {
                                            val sm = context.getSystemService(android.content.pm.ShortcutManager::class.java)
                                            if (sm == null || !sm.isRequestPinShortcutSupported) {
                                                error("Pinned shortcuts are not supported by your launcher.")
                                            }
                                            val launchIntent = context.packageManager
                                                .getLaunchIntentForPackage(context.packageName)
                                                ?.apply {
                                                    action = android.content.Intent.ACTION_VIEW
                                                    putExtra("shortcut_manga_id", manga.mangaId)
                                                    addFlags(android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP or android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP)
                                                } ?: error("Unable to create launch intent.")
                                            val shortcut = android.content.pm.ShortcutInfo.Builder(
                                                context,
                                                "manga_${manga.mangaId}"
                                            )
                                                .setShortLabel(manga.title.take(25))
                                                .setLongLabel(manga.title.take(60))
                                                .setIcon(
                                                    android.graphics.drawable.Icon.createWithResource(
                                                        context,
                                                        context.applicationInfo.icon
                                                    )
                                                )
                                                .setIntent(launchIntent)
                                                .build()
                                            sm.requestPinShortcut(shortcut, null)
                                        }
                                        pinned.onSuccess { ok ->
                                            feedbackBanner = if (ok) "Shortcut request sent to launcher." else "Launcher did not accept shortcut."
                                        }.onFailure { err ->
                                            feedbackBanner = err.message ?: "Could not create shortcut."
                                        }
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text("Replace source") },
                                    onClick = {
                                        showOverflowMenu = false
                                        onOpenSourceMigrationSearch(manga.title)
                                    }
                                )
                            }
                        }
                    }
                }
            )
        }
    ) { padding ->
        BoxWithConstraints(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentAlignment = Alignment.TopCenter
        ) {
            val isLandscapePane = maxWidth >= 680.dp || (maxWidth > maxHeight && maxHeight < 520.dp)
            val contentMaxWidth = if (maxWidth >= 760.dp) 1040.dp else maxWidth

            val heroHeaderBlock: @Composable () -> Unit = {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    MangaCoverArtwork(
                        localCoverPath = manga.coverPath,
                        remoteCoverUrl = manga.remoteCoverUrl,
                        title = manga.title,
                        refererUrl = manga.publicUrl,
                        modifier = Modifier
                            .size(width = if (isLandscapePane) 96.dp else 112.dp, height = if (isLandscapePane) 136.dp else 160.dp)
                            .clickable { showCoverPreview = true }
                    )
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(manga.title, style = MaterialTheme.typography.titleLarge, maxLines = 3, overflow = TextOverflow.Ellipsis)
                        if (manga.authors.isNotEmpty()) {
                            Text(
                                manga.authors.joinToString(", "),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Text(
                            buildString {
                                append(manga.sourceName)
                                manga.stateName?.let { append(" • $it") }
                                if (manga.rating > 0f) append(" • ★ ${"%.1f".format(manga.rating * 5f)}")
                            },
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary
                        )
                        @OptIn(ExperimentalLayoutApi::class)
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            OutlinedButton(
                                onClick = { showCategorySheet = true },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                            ) {
                                Icon(AppIcons.Category, null, Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Categories (${manga.categories.size})", maxLines = 1, softWrap = false)
                            }
                            OutlinedButton(
                                onClick = { showTrackerSheet = true },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                            ) {
                                Text("Track (${mangaTrackerLinks.size})", maxLines = 1, softWrap = false)
                            }
                            OutlinedButton(
                                onClick = { onOpenSourceMigrationSearch(manga.title) },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                            ) {
                                Text("Migrate", maxLines = 1, softWrap = false)
                            }
                        }
                    }
                }
            }

            val resumeRowBlock: @Composable () -> Unit = {
                if (resumeChapter != null) {
                    val fromOtherDevice = progress != null && progress.deviceId.isNotBlank() && progress.deviceId != settings.deviceId
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = { onOpenReader(manga, resumeChapter, resumePageIndex) },
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(AppIcons.PlayArrow, null, Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(
                                if (hist == null && progress == null) "Start Reading"
                                else if (fromOtherDevice) "Continue (${progress?.deviceName?.ifBlank { "PC" }}) • Ch.${resumeChapter.number.toInt()} p.${resumePageIndex + 1}"
                                else "Continue • Ch.${resumeChapter.number.toInt()} p.${resumePageIndex + 1}",
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        if (activePc != null) {
                            val firstOffline = chapters.firstOrNull { it.isLocallyAvailable }
                            if (firstOffline != null) {
                                OutlinedButton(onClick = {
                                    val offline = chapters.filter { it.isLocallyAvailable }
                                    offline.forEach { transferManager.sendChapterToPc(activePc, manga, it) }
                                    feedbackBanner = "Queued ${offline.size} offline chapter(s) to ${activePc.pcName}."
                                }) {
                                    Icon(AppIcons.Send, null, Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("PC")
                                }
                            }
                        }
                    }
                }
            }

            val synopsisBlock: @Composable () -> Unit = {
                if (!manga.description.isNullOrBlank()) {
                    val formattedDescription = remember(manga.description) {
                        htmlToAnnotatedString(manga.description.orEmpty())
                    }
                    if (formattedDescription.text.isNotBlank()) {
                        EditorialCard(onClick = { descriptionExpanded = !descriptionExpanded }) {
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text("Description", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                                    Text(
                                        if (descriptionExpanded) "Less" else "More",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }
                                Text(
                                    text = formattedDescription,
                                    style = MaterialTheme.typography.bodySmall,
                                    maxLines = if (descriptionExpanded) 30 else 4,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
            }

            val totalChapters = chapters.size
            val readChaptersCount = readIds.count { id -> chapters.any { it.chapterId == id } }
            val currentChapterPos = remember(chapters, resumeChapter, readChaptersCount) {
                if (totalChapters == 0) 0
                else if (readChaptersCount > 0) readChaptersCount.coerceAtMost(totalChapters)
                else if (resumeChapter != null) {
                    val ordered = chapters.sortedWith(compareBy<AndroidChapterEntity> { it.number }.thenBy { it.chapterId })
                    (ordered.indexOfFirst { it.chapterId == resumeChapter.chapterId } + 1).coerceAtLeast(1)
                } else 0
            }
            val progressFraction = if (totalChapters > 0) {
                (readChaptersCount.toFloat() / totalChapters.toFloat()).coerceIn(0f, 1f)
            } else 0f
            val progressPercent = (progressFraction * 100f).toInt()
            val estTotalMinutes = remember(chapters) {
                chapters.sumOf { ch -> if (ch.pageCount > 0) (ch.pageCount * 0.45).toInt().coerceAtLeast(1) else 2 }
            }
            val estTimeLabel = remember(estTotalMinutes) {
                if (estTotalMinutes >= 60) "${estTotalMinutes / 60}h ${estTotalMinutes % 60}m"
                else "${estTotalMinutes.coerceAtLeast(1)}m"
            }
            val sourceLocaleLabel = remember(manga.sourceName) {
                val src = runCatching {
                    mangaRepo.getFilteredSources(hideNsfw = false).firstOrNull {
                        it.name.equals(manga.sourceName, ignoreCase = true) ||
                            it.title.equals(manga.sourceName, ignoreCase = true)
                    }
                }.getOrNull()
                val loc = src?.locale?.trim()?.lowercase().orEmpty()
                when {
                    loc.startsWith("en") -> "English"
                    loc.startsWith("ja") -> "Japanese"
                    loc.startsWith("ko") -> "Korean"
                    loc.startsWith("zh") -> "Chinese"
                    loc.startsWith("id") -> "Indonesian"
                    loc.startsWith("es") -> "Spanish"
                    loc.startsWith("fr") -> "French"
                    loc.startsWith("ru") -> "Russian"
                    loc.startsWith("pt") -> "Portuguese"
                    loc.isNotBlank() -> java.util.Locale.forLanguageTag(loc).displayLanguage.ifBlank { loc.uppercase() }
                    else -> "Unknown"
                }
            }

            val tsukimiInfoCardBlock: @Composable () -> Unit = {
                EditorialCard(modifier = Modifier.fillMaxWidth(), cornerRadius = 14.dp) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        @Composable
                        fun infoRow(
                            label: String,
                            value: String,
                            clickable: Boolean = false,
                            onClick: () -> Unit = {}
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    label,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.width(86.dp)
                                )
                                Text(
                                    value,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = if (clickable) FontWeight.SemiBold else FontWeight.Normal,
                                    color = if (clickable) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier
                                        .weight(1f)
                                        .let { m -> if (clickable) m.clickable(onClick = onClick) else m }
                                )
                            }
                        }

                        infoRow(
                            label = "Source",
                            value = manga.sourceName,
                            clickable = manga.sourceName != "LOCAL_CBZ",
                            onClick = { onOpenSourceCatalog(manga.sourceName) }
                        )
                        if (manga.authors.isNotEmpty()) {
                            infoRow(
                                label = "Author",
                                value = manga.authors.joinToString(", "),
                                clickable = true,
                                onClick = { onOpenAuthorSearch(manga.authors.first()) }
                            )
                        }
                        infoRow(label = "Translation", value = sourceLocaleLabel)
                        infoRow(label = "State", value = manga.stateName?.takeIf { it.isNotBlank() } ?: "Unknown")
                        infoRow(
                            label = "Chapters",
                            value = if (totalChapters > 0) "Chapter $currentChapterPos of $totalChapters ($estTimeLabel)" else "0 chapters"
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                "Progress",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.width(86.dp)
                            )
                            LinearProgressIndicator(
                                progress = { progressFraction },
                                modifier = Modifier.weight(1f).height(6.dp)
                            )
                            Text(
                                "$progressPercent%",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }

            val clickableTagsBlock: @Composable () -> Unit = {
                if (manga.tags.isNotEmpty()) {
                    val maxCollapsed = 10
                    val visibleTags = if (tagsExpanded || manga.tags.size <= maxCollapsed) manga.tags else manga.tags.take(maxCollapsed)
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        @OptIn(ExperimentalLayoutApi::class)
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            visibleTags.forEach { tag ->
                                SuggestionChip(
                                    onClick = { selectedTagForAction = tag },
                                    label = { Text(tag, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                                )
                            }
                            if (manga.tags.size > maxCollapsed) {
                                FilterChip(
                                    selected = tagsExpanded,
                                    onClick = { tagsExpanded = !tagsExpanded },
                                    label = {
                                        Text(
                                            if (tagsExpanded) "Less" else "+${manga.tags.size - maxCollapsed} more",
                                            style = MaterialTheme.typography.labelSmall
                                        )
                                    }
                                )
                            }
                        }
                    }
                }
            }

            if (isLandscapePane) {
                Row(
                    modifier = Modifier.fillMaxHeight().widthIn(max = contentMaxWidth).fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    LazyColumn(
                        modifier = Modifier.weight(0.45f).fillMaxHeight(),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        if (isRefreshing) item { LinearProgressIndicator(modifier = Modifier.fillMaxWidth()) }
                        if (feedbackBanner != null) {
                            item {
                                EditorialCard(modifier = Modifier.fillMaxWidth()) {
                                    Row(Modifier.padding(10.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                        Text(feedbackBanner.orEmpty(), style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                                        TextButton(onClick = { feedbackBanner = null }) { Text("OK") }
                                    }
                                }
                            }
                        }
                        if (refreshError != null) {
                            item {
                                EditorialCard(modifier = Modifier.fillMaxWidth()) {
                                    Text("Offline/Error: $refreshError", modifier = Modifier.padding(10.dp), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                        item { heroHeaderBlock() }

            item { tsukimiInfoCardBlock() }
                        item { resumeRowBlock() }
                        item { synopsisBlock() }
                        if (manga.tags.isNotEmpty()) {
                            item {
                                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    items(manga.tags) { tag -> SuggestionChip(onClick = {}, label = { Text(tag) }) }
                                }
                            }
                        }
                    }

                    LazyColumn(
                        modifier = Modifier.weight(0.55f).fillMaxHeight(),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        if (availableBranches.size > 1) {
                            item {
                                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    item { FilterChip(selected = selectedBranch == null, onClick = { selectedBranch = null }, label = { Text("All Branches") }) }
                                    items(availableBranches) { branch ->
                                        FilterChip(selected = selectedBranch == branch, onClick = { selectedBranch = branch }, label = { Text(branch) })
                                    }
                                }
                            }
                        }
                        item {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                    Text("Chapters (${filteredChapters.size})", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                                    Row(horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.CenterVertically) {
                                        TextButton(
                                            onClick = { setSortDescendingPersisted(!sortDescending) },
                                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp)
                                        ) { Text(if (sortDescending) "Newest" else "Oldest", maxLines = 1, softWrap = false) }
                                        TextButton(
                                            onClick = {
                                                val unread = filteredChapters.filter { it.chapterId !in readIds && it.url.isNotBlank() && !it.isLocallyAvailable }
                                                triggerDownloadUnreadSafe(unread)
                                            },
                                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp)
                                        ) { Text("DL Unread", maxLines = 1, softWrap = false) }
                                        IconButton(onClick = { toggleChapterGridPersisted() }, modifier = Modifier.size(34.dp)) {
                                            Icon(
                                                imageVector = if (chapterGridMode) AppIcons.ListView else AppIcons.Grid,
                                                contentDescription = if (chapterGridMode) "Switch to List View" else "Switch to Thumbnail Grid View"
                                            )
                                        }
                                    }
                                }
                                OutlinedTextField(value = chapterQuery, onValueChange = { chapterQuery = it }, placeholder = { Text("Filter chapters...") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    ChapterFilterMode.entries.forEach { mode ->
                                        FilterChip(selected = chapterFilter == mode, onClick = { chapterFilter = mode }, label = { Text(mode.label) })
                                    }
                                }
                            }
                        }
                        if (chapterGridMode) {
                            val gridRows = filteredChapters.chunked(2)
                            items(gridRows, key = { row -> "lgrid_${row.first().chapterId}" }) { rowChapters ->
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    rowChapters.forEach { ch ->
                                        val isRead = ch.chapterId in readIds
                                        val isSelected = ch.chapterId in selectedChapterIds
                                        val activeDl = downloadTasks.firstOrNull { it.chapterId == ch.chapterId && it.state in setOf("QUEUED", "DOWNLOADING") }
                                        ChapterGridThumbnailCard(
                                            manga = manga,
                                            chapter = ch,
                                            isRead = isRead,
                                            isSelected = isSelected,
                                            activeDownload = activeDl,
                                            modifier = Modifier.weight(1f),
                                            onClick = {
                                                if (selectedChapterIds.isNotEmpty()) {
                                                    selectedChapterIds = if (isSelected) selectedChapterIds - ch.chapterId else selectedChapterIds + ch.chapterId
                                                } else {
                                                    val startPage = if (progress?.chapterId == ch.chapterId) progress.pageIndex else 0
                                                    onOpenReader(manga, ch, startPage)
                                                }
                                            },
                                            onLongClick = { selectedChapterIds = if (isSelected) selectedChapterIds - ch.chapterId else selectedChapterIds + ch.chapterId },
                                            onDownload = {
                                                downloadRepo.enqueueChapterDownload(manga, ch)
                                                feedbackBanner = "Queued '${ch.title}' for download."
                                            },
                                            onDeleteOffline = { db.deleteDownloadedChapter(mangaId, ch.chapterId) }
                                        )
                                    }
                                    if (rowChapters.size == 1) Spacer(Modifier.weight(1f))
                                }
                            }
                        } else {
                        items(filteredChapters, key = { it.chapterId }) { ch ->
                            val isRead = ch.chapterId in readIds
                            val isSelected = ch.chapterId in selectedChapterIds
                            val activeDl = downloadTasks.firstOrNull { it.chapterId == ch.chapterId && it.state in setOf("QUEUED", "DOWNLOADING") }
                            EditorialCard(modifier = Modifier.fillMaxWidth(), cornerRadius = 12.dp) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .combinedClickable(
                                            onClick = {
                                                if (selectedChapterIds.isNotEmpty()) {
                                                    selectedChapterIds = if (isSelected) selectedChapterIds - ch.chapterId else selectedChapterIds + ch.chapterId
                                                } else {
                                                    val startPage = if (progress?.chapterId == ch.chapterId) progress.pageIndex else 0
                                                    onOpenReader(manga, ch, startPage)
                                                }
                                            },
                                            onLongClick = { selectedChapterIds = if (isSelected) selectedChapterIds - ch.chapterId else selectedChapterIds + ch.chapterId }
                                        )
                                        .padding(horizontal = 12.dp, vertical = 8.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text(
                                            ch.title,
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = if (isRead) FontWeight.Normal else FontWeight.SemiBold,
                                            color = if (isRead) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            if (ch.isLocallyAvailable) "Offline CBZ (${FormatUtils.formatSizeBytes(ch.fileSizeBytes)})" else ch.scanlator?.takeIf { it.isNotBlank() } ?: "Online",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = if (ch.isLocallyAvailable) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    if (isSelected) {
                                        Checkbox(checked = true, onCheckedChange = { selectedChapterIds = selectedChapterIds - ch.chapterId })
                                    } else if (activeDl != null) {
                                        CircularProgressIndicator(progress = { activeDl.progress }, modifier = Modifier.size(22.dp), strokeWidth = 2.5.dp)
                                    } else if (ch.isLocallyAvailable) {
                                        IconButton(onClick = { db.deleteDownloadedChapter(mangaId, ch.chapterId) }) { Icon(AppIcons.Delete, "Remove Offline") }
                                    } else if (ch.url.isNotBlank()) {
                                        IconButton(onClick = {
                                            downloadRepo.enqueueChapterDownload(manga, ch)
                                            feedbackBanner = "Queued '${ch.title}' for download."
                                        }) { Icon(AppIcons.Download, "Download Chapter") }
                                    }
                                }
                            }
                        }
                        }
                    }
                }
            } else {
        LazyColumn(
            modifier = Modifier.fillMaxHeight().widthIn(max = contentMaxWidth).fillMaxWidth(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (isRefreshing) {
                item { LinearProgressIndicator(modifier = Modifier.fillMaxWidth()) }
            }

            if (feedbackBanner != null) {
                item {
                    EditorialCard(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier.padding(12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(feedbackBanner.orEmpty(), style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                            TextButton(onClick = { feedbackBanner = null }) { Text("OK") }
                        }
                    }
                }
            }

            if (refreshError != null) {
                item {
                    EditorialCard(modifier = Modifier.fillMaxWidth()) {
                        Text(
                            "Offline/Error: $refreshError",
                            modifier = Modifier.padding(12.dp),
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            }

            item { heroHeaderBlock() }

            item { tsukimiInfoCardBlock() }

            if (seriesConflict != null) {
                item {
                    EditorialCard(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("Sync Position Conflict", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.tertiary)
                            Text(
                                "This device: Ch.${seriesConflict.localRecord.chapterNumber} p.${seriesConflict.localRecord.pageIndex + 1} vs " +
                                    "${seriesConflict.remoteRecord.deviceName.ifBlank { "PC" }}: Ch.${seriesConflict.remoteRecord.chapterNumber} p.${seriesConflict.remoteRecord.pageIndex + 1}",
                                style = MaterialTheme.typography.bodySmall
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(onClick = { db.resolveConflict(seriesConflict.conflictId, useRemote = false) }) {
                                    Text("Keep Mine")
                                }
                                Button(onClick = { db.resolveConflict(seriesConflict.conflictId, useRemote = true) }) {
                                    Text("Use PC Progress")
                                }
                            }
                        }
                    }
                }
            }

            if (resumeChapter != null) {
                item { resumeRowBlock() }
            }

            if (!manga.description.isNullOrBlank()) {
                item { synopsisBlock() }
            }

            if (manga.tags.isNotEmpty()) {
                item { clickableTagsBlock() }
            }

            if (availableBranches.size > 1) {
                item {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        item {
                            FilterChip(selected = selectedBranch == null, onClick = { selectedBranch = null }, label = { Text("All Branches") })
                        }
                        items(availableBranches) { branch ->
                            FilterChip(selected = selectedBranch == branch, onClick = { selectedBranch = branch }, label = { Text(branch) })
                        }
                    }
                }
            }

            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "Chapters (${filteredChapters.size})",
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.CenterVertically) {
                            TextButton(
                                onClick = { setSortDescendingPersisted(!sortDescending) },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                            ) {
                                Text(if (sortDescending) "Newest" else "Oldest", maxLines = 1, softWrap = false)
                            }
                            TextButton(
                                onClick = {
                                    val unread = filteredChapters.filter { it.chapterId !in readIds && it.url.isNotBlank() && !it.isLocallyAvailable }
                                    triggerDownloadUnreadSafe(unread)
                                },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                            ) {
                                Text("DL Unread", maxLines = 1, softWrap = false)
                            }
                            IconButton(
                                onClick = { toggleChapterGridPersisted() },
                                modifier = Modifier.size(34.dp)
                            ) {
                                Icon(
                                    imageVector = if (chapterGridMode) AppIcons.ListView else AppIcons.Grid,
                                    contentDescription = if (chapterGridMode) "Switch to List View" else "Switch to Thumbnail Grid View"
                                )
                            }
                        }
                    }
                    OutlinedTextField(
                        value = chapterQuery,
                        onValueChange = { chapterQuery = it },
                        placeholder = { Text("Filter chapters...") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ChapterFilterMode.entries.forEach { mode ->
                            FilterChip(
                                selected = chapterFilter == mode,
                                onClick = { chapterFilter = mode },
                                label = { Text(mode.label) }
                            )
                        }
                    }
                }
            }

            if (chapterGridMode) {
                val gridRows = filteredChapters.chunked(2)
                items(gridRows, key = { row -> "pgrid_${row.first().chapterId}" }) { rowChapters ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        rowChapters.forEach { ch ->
                            val isRead = ch.chapterId in readIds
                            val isSelected = ch.chapterId in selectedChapterIds
                            val activeDl = downloadTasks.firstOrNull { it.chapterId == ch.chapterId && it.state in setOf("QUEUED", "DOWNLOADING") }
                            ChapterGridThumbnailCard(
                                manga = manga,
                                chapter = ch,
                                isRead = isRead,
                                isSelected = isSelected,
                                activeDownload = activeDl,
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    if (selectedChapterIds.isNotEmpty()) {
                                        selectedChapterIds = if (isSelected) selectedChapterIds - ch.chapterId else selectedChapterIds + ch.chapterId
                                    } else {
                                        val startPage = if (progress?.chapterId == ch.chapterId) progress.pageIndex else 0
                                        onOpenReader(manga, ch, startPage)
                                    }
                                },
                                onLongClick = { selectedChapterIds = if (isSelected) selectedChapterIds - ch.chapterId else selectedChapterIds + ch.chapterId },
                                onDownload = {
                                    downloadRepo.enqueueChapterDownload(manga, ch)
                                    feedbackBanner = "Queued '${ch.title}' for download."
                                },
                                onDeleteOffline = { db.deleteDownloadedChapter(mangaId, ch.chapterId) }
                            )
                        }
                        if (rowChapters.size == 1) Spacer(Modifier.weight(1f))
                    }
                }
            } else {
            items(filteredChapters, key = { it.chapterId }) { ch ->
                val isRead = ch.chapterId in readIds
                val isSelected = ch.chapterId in selectedChapterIds
                val activeDl = downloadTasks.firstOrNull { it.chapterId == ch.chapterId && it.state in setOf("QUEUED", "DOWNLOADING") }

                EditorialCard(
                    modifier = Modifier.fillMaxWidth(),
                    cornerRadius = 12.dp
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .combinedClickable(
                                onClick = {
                                    if (selectedChapterIds.isNotEmpty()) {
                                        selectedChapterIds = if (isSelected) selectedChapterIds - ch.chapterId else selectedChapterIds + ch.chapterId
                                    } else {
                                        val startPage = if (progress?.chapterId == ch.chapterId) progress.pageIndex else 0
                                        onOpenReader(manga, ch, startPage)
                                    }
                                },
                                onLongClick = {
                                    selectedChapterIds = if (isSelected) selectedChapterIds - ch.chapterId else selectedChapterIds + ch.chapterId
                                }
                            )
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                ch.title,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = if (isRead) FontWeight.Normal else FontWeight.SemiBold,
                                color = if (isRead) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                buildString {
                                    if (ch.isLocallyAvailable) append("Offline CBZ (${FormatUtils.formatSizeBytes(ch.fileSizeBytes)})")
                                    else if (ch.scanlator?.isNotBlank() == true) append(ch.scanlator)
                                    else append("Online")
                                    if (ch.uploadDate > 0L) append(" • ${FormatUtils.formatTimestamp(ch.uploadDate)}")
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = if (ch.isLocallyAvailable) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (isSelected) {
                            Checkbox(
                                checked = true,
                                onCheckedChange = { selectedChapterIds = selectedChapterIds - ch.chapterId }
                            )
                        } else if (activeDl != null) {
                            CircularProgressIndicator(
                                progress = { activeDl.progress },
                                modifier = Modifier.size(22.dp),
                                strokeWidth = 2.5.dp
                            )
                        } else if (ch.isLocallyAvailable) {
                            IconButton(onClick = { db.deleteDownloadedChapter(mangaId, ch.chapterId) }) {
                                Icon(AppIcons.Delete, "Remove Offline", tint = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        } else if (ch.url.isNotBlank()) {
                            IconButton(onClick = {
                                downloadRepo.enqueueChapterDownload(manga, ch)
                                feedbackBanner = "Queued '${ch.title}' for download."
                            }) {
                                Icon(AppIcons.Download, "Download Chapter")
                            }
                        }
                    }
                }
            }
            }

            if (relatedManga.isNotEmpty()) {
                item {
                    Text("Related Series", style = MaterialTheme.typography.titleMedium)
                }
                item {
                    val safeRelated = remember(relatedManga) { relatedManga.distinctBy { it.id } }
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        items(safeRelated, key = { "${it.source.name}_${it.id}" }) { rel ->
                            Column(
                                modifier = Modifier.width(106.dp).clickable {
                                    val ent = mangaRepo.toAndroidMangaEntity(rel, db.mangaList.value.firstOrNull { it.mangaId == rel.id })
                                    db.upsertManga(ent)
                                    onOpenRelatedManga(ent)
                                },
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                MangaCoverArtwork(
                                    localCoverPath = null,
                                    remoteCoverUrl = rel.largeCoverUrl ?: rel.coverUrl,
                                    title = rel.title,
                                    refererUrl = rel.publicUrl,
                                    modifier = Modifier.fillMaxWidth().height(150.dp)
                                )
                                Text(rel.title, style = MaterialTheme.typography.labelSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }
        }
            }
        }
    }

    selectedTagForAction?.let { chosenTag ->
        AlertDialog(
            onDismissRequest = { selectedTagForAction = null },
            title = { Text("Explore \"$chosenTag\"") },
            text = { Text("Where would you like to browse manga with this genre/tag?") },
            confirmButton = {
                Button(onClick = {
                    selectedTagForAction = null
                    onOpenTagCatalog(manga.sourceName, chosenTag)
                }) {
                    Text("On ${manga.sourceName}")
                }
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    TextButton(onClick = {
                        selectedTagForAction = null
                        onOpenTagGlobalSearch(chosenTag)
                    }) {
                        Text("All Sources")
                    }
                    TextButton(onClick = { selectedTagForAction = null }) {
                        Text("Cancel")
                    }
                }
            }
        )
    }

    if (showEditDialog) {
        var editTitle by remember(manga.mangaId) { mutableStateOf(manga.title) }
        var editAuthors by remember(manga.mangaId) { mutableStateOf(manga.authors.joinToString(", ")) }
        var editState by remember(manga.mangaId) { mutableStateOf(manga.stateName.orEmpty()) }
        var editTags by remember(manga.mangaId) { mutableStateOf(manga.tags.joinToString(", ")) }
        AlertDialog(
            onDismissRequest = { showEditDialog = false },
            title = { Text("Edit Manga Details") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = editTitle,
                        onValueChange = { editTitle = it },
                        label = { Text("Title") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = editAuthors,
                        onValueChange = { editAuthors = it },
                        label = { Text("Authors (comma-separated)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = editState,
                        onValueChange = { editState = it },
                        label = { Text("State (Ongoing / Finished)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = editTags,
                        onValueChange = { editTags = it },
                        label = { Text("Genres / Tags (comma-separated)") },
                        maxLines = 3,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(onClick = {
                    val saved = db.updateMangaMetadata(
                        mangaId = manga.mangaId,
                        title = editTitle,
                        authors = editAuthors.split(","),
                        stateName = editState,
                        tags = editTags.split(",")
                    )
                    showEditDialog = false
                    feedbackBanner = if (saved) "Manga details updated." else "Could not update manga details."
                }) { Text("Save") }
            },
            dismissButton = {
                TextButton(onClick = { showEditDialog = false }) { Text("Cancel") }
            }
        )
    }

    if (showStatsDialog) {
        val offlineCount = chapters.count { it.isLocallyAvailable }
        val totalSizeBytes = chapters.filter { it.isLocallyAvailable }.sumOf { it.fileSizeBytes }
        val readCount = readIds.count { id -> chapters.any { it.chapterId == id } }
        val pct = if (chapters.isNotEmpty()) (readCount * 100) / chapters.size else 0
        val estMins = chapters.sumOf { ch -> if (ch.pageCount > 0) (ch.pageCount * 0.45).toInt().coerceAtLeast(1) else 2 }
        val estLabel = if (estMins >= 60) "${estMins / 60}h ${estMins % 60}m" else "${estMins.coerceAtLeast(1)}m"
        AlertDialog(
            onDismissRequest = { showStatsDialog = false },
            title = { Text("Reading Statistics") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Source: ${manga.sourceName}", style = MaterialTheme.typography.bodySmall)
                    Text("Chapters read: $readCount / ${chapters.size} ($pct%)", style = MaterialTheme.typography.bodySmall)
                    Text("Downloaded chapters: $offlineCount (${FormatUtils.formatSizeBytes(totalSizeBytes)})", style = MaterialTheme.typography.bodySmall)
                    Text("Estimated reading time: $estLabel", style = MaterialTheme.typography.bodySmall)
                    Text("Current page: ${(resumePageIndex + 1)}", style = MaterialTheme.typography.bodySmall)
                    if (hist != null && hist.updatedAt > 0L) {
                        Text("Last read: ${FormatUtils.formatTimestamp(hist.updatedAt)}", style = MaterialTheme.typography.bodySmall)
                    }
                    if (manga.rating > 0f) {
                        Text("Rating: ★ ${"%.1f".format(manga.rating * 5f)} / 5.0", style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = {
                Button(onClick = { showStatsDialog = false }) { Text("Close") }
            }
        )
    }

    pendingBatchConfirmChapters?.let { batch ->
        AlertDialog(
            onDismissRequest = { pendingBatchConfirmChapters = null },
            title = { Text("Download ${batch.size} Chapters?") },
            text = {
                Text(
                    "Queuing ${batch.size} chapters at once will download them safely 1-by-1 with rate-limit protection so the server doesn't block you (HTTP 429). Choose how many to queue:"
                )
            },
            confirmButton = {
                Button(onClick = {
                    val count = downloadRepo.enqueueBatchDownload(manga, batch.take(10))
                    pendingBatchConfirmChapters = null
                    feedbackBanner = "Queued next $count chapters (safe sequential mode)."
                }) { Text("Next 10 Chapters") }
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    TextButton(onClick = {
                        val count = downloadRepo.enqueueBatchDownload(manga, batch)
                        pendingBatchConfirmChapters = null
                        feedbackBanner = "Queued all $count chapters (safe 1-by-1 queue)."
                    }) { Text("All ${batch.size}") }
                    TextButton(onClick = { pendingBatchConfirmChapters = null }) { Text("Cancel") }
                }
            }
        )
    }

    if (showCoverPreview) {
        Dialog(
            onDismissRequest = { showCoverPreview = false },
            properties = DialogProperties(usePlatformDefaultWidth = false)
        ) {
            var zoom by remember { mutableFloatStateOf(1f) }
            var panX by remember { mutableFloatStateOf(0f) }
            var panY by remember { mutableFloatStateOf(0f) }
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.94f))
                    .pointerInput(Unit) {
                        detectTransformGestures { _, pan, z, _ ->
                            zoom = (zoom * z).coerceIn(1f, 4f)
                            if (zoom > 1.05f) {
                                panX += pan.x
                                panY += pan.y
                            } else {
                                panX = 0f; panY = 0f
                            }
                        }
                    }
            ) {
                MangaCoverArtwork(
                    localCoverPath = manga.coverPath,
                    remoteCoverUrl = manga.remoteCoverUrl,
                    title = manga.title,
                    refererUrl = manga.publicUrl,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .fillMaxWidth(0.9f)
                        .aspectRatio(0.68f)
                        .graphicsLayer {
                            scaleX = zoom; scaleY = zoom
                            translationX = panX; translationY = panY
                        }
                )
                IconButton(
                    onClick = { showCoverPreview = false },
                    modifier = Modifier.align(Alignment.TopEnd).padding(20.dp)
                ) {
                    Icon(AppIcons.Close, "Close Cover Preview", tint = Color.White)
                }
            }
        }
    }

    if (showCategorySheet) {
        ModalBottomSheet(onDismissRequest = { showCategorySheet = false }) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text("Assign Categories", style = MaterialTheme.typography.titleMedium)
                if (categories.isEmpty()) {
                    Text(
                        "No categories yet. Create categories from Settings or Library.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    categories.forEach { cat ->
                        val assigned = cat.id in manga.categories
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(cat.name, style = MaterialTheme.typography.bodyMedium)
                            Checkbox(
                                checked = assigned,
                                onCheckedChange = { checked ->
                                    val updated = if (checked) (manga.categories + cat.id).distinct()
                                    else manga.categories - cat.id
                                    db.setMangaCategories(manga.mangaId, updated)
                                }
                            )
                        }
                    }
                }
                Spacer(Modifier.height(14.dp))
            }
        }
    }

    if (showTrackerSheet) {
        var activeTrackerTab by remember { mutableStateOf("ANILIST") }
        var trackerSearchQuery by remember(manga.title) { mutableStateOf(manga.title) }
        var trackerSearchHits by remember { mutableStateOf<List<com.margacis2.kotatsu.companion.core.SharedTrackerSearchHit>>(emptyList()) }
        var trackerBusy by remember { mutableStateOf(false) }
        var trackerMessage by remember { mutableStateOf<String?>(null) }
        var conflictPrompt by remember { mutableStateOf<com.margacis2.kotatsu.android.core.sync.TrackerConflictInfo?>(null) }
        val localCh = (hist?.lastChapterNumber?.toInt() ?: 0).coerceAtLeast(hist?.readChapterIds?.size ?: 0)

        ModalBottomSheet(onDismissRequest = { showTrackerSheet = false }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 10.dp)
                    .heightIn(max = 560.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("External Trackers — ${manga.title}", style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)

                if (!trackerMessage.isNullOrBlank()) {
                    Text(trackerMessage!!, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                }

                if (mangaTrackerLinks.isNotEmpty()) {
                    mangaTrackerLinks.forEach { link ->
                        val label = com.margacis2.kotatsu.companion.core.SharedTrackersClient.trackerLabel(link.trackerId)
                        EditorialCard {
                            Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f)) {
                                        Text("$label: ${link.remoteTitle}", style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        Text(
                                            "Status: ${link.statusName} • Synced Ch.${link.lastSyncedChapter} • Local Ch.$localCh" +
                                                if (link.pendingSync) " (Pending/Failed)" else "",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = if (link.pendingSync) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    TextButton(onClick = { trackerRepo.unlinkSeries(manga.mangaId, link.trackerId) }) { Text("Unlink") }
                                }
                                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    items(listOf("READING", "COMPLETED", "PAUSED", "PLANNING", "DROPPED")) { stName ->
                                        FilterChip(
                                            selected = link.statusName == stName,
                                            onClick = { db.upsertTrackerLink(link.copy(statusName = stName)) },
                                            label = { Text(stName, style = MaterialTheme.typography.labelSmall) }
                                        )
                                    }
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(
                                        enabled = !trackerBusy,
                                        onClick = {
                                            scope.launch {
                                                trackerBusy = true
                                                trackerRepo.checkConflict(link, localCh).onSuccess { conf ->
                                                    if (conf != null) {
                                                        conflictPrompt = conf
                                                    } else {
                                                        trackerRepo.syncLink(link, maxOf(localCh, link.lastSyncedChapter), link.statusName)
                                                            .onSuccess { trackerMessage = "Synced $label Ch.${it.lastSyncedChapter}" }
                                                            .onFailure { trackerMessage = "$label sync failed: ${it.message}" }
                                                    }
                                                }.onFailure {
                                                    trackerRepo.syncLink(link, maxOf(localCh, link.lastSyncedChapter), link.statusName)
                                                        .onSuccess { trackerMessage = "Synced $label Ch.${it.lastSyncedChapter}" }
                                                        .onFailure { err -> trackerMessage = "$label sync failed: ${err.message}" }
                                                }
                                                trackerBusy = false
                                            }
                                        }
                                    ) { Text("Sync Ch.$localCh") }
                                }
                            }
                        }
                    }
                }

                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(listOf("ANILIST", "MAL", "KITSU", "SHIKIMORI")) { tid ->
                        FilterChip(
                            selected = activeTrackerTab == tid,
                            onClick = {
                                activeTrackerTab = tid
                                trackerSearchHits = emptyList()
                            },
                            label = { Text(com.margacis2.kotatsu.companion.core.SharedTrackersClient.trackerLabel(tid)) }
                        )
                    }
                }

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = trackerSearchQuery,
                        onValueChange = { trackerSearchQuery = it },
                        singleLine = true,
                        label = { Text("Search on tracker") },
                        modifier = Modifier.weight(1f)
                    )
                    Button(
                        enabled = !trackerBusy && trackerSearchQuery.isNotBlank(),
                        onClick = {
                            scope.launch {
                                trackerBusy = true
                                trackerRepo.searchSeries(activeTrackerTab, trackerSearchQuery)
                                    .onSuccess { trackerSearchHits = it; if (it.isEmpty()) trackerMessage = "No matches found." }
                                    .onFailure { trackerMessage = it.message ?: "Search failed" }
                                trackerBusy = false
                            }
                        }
                    ) { Text("Find") }
                }

                LazyColumn(modifier = Modifier.weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(trackerSearchHits, key = { "${it.trackerId}_${it.remoteSeriesId}" }) { hit ->
                        EditorialCard(onClick = {
                            trackerRepo.linkSeries(manga.mangaId, hit, localCh)
                            trackerMessage = "Linked ${hit.title} on ${com.margacis2.kotatsu.companion.core.SharedTrackersClient.trackerLabel(hit.trackerId)}"
                        }) {
                            Row(Modifier.fillMaxWidth().padding(10.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(hit.title, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(
                                        hit.totalChapters?.let { "$it chapters" } ?: "Unknown chapters",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                Text("Link", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))
            }
        }

        conflictPrompt?.let { conf ->
            AlertDialog(
                onDismissRequest = { conflictPrompt = null },
                title = { Text("Tracker Progress Conflict") },
                text = {
                    Text(
                        "${com.margacis2.kotatsu.companion.core.SharedTrackersClient.trackerLabel(conf.link.trackerId)} has Ch.${conf.remoteChapter}, " +
                            "while this device is at Ch.${conf.localChapter}."
                    )
                },
                confirmButton = {
                    Button(onClick = {
                        val c = conf; conflictPrompt = null
                        scope.launch {
                            trackerBusy = true
                            trackerRepo.syncLink(c.link, c.localChapter, c.link.statusName)
                                .onSuccess { trackerMessage = "Pushed local Ch.${it.lastSyncedChapter}" }
                                .onFailure { trackerMessage = it.message }
                            trackerBusy = false
                        }
                    }) { Text("Push Ch.${conf.localChapter}") }
                },
                dismissButton = {
                    TextButton(onClick = {
                        val c = conf; conflictPrompt = null
                        db.upsertTrackerLink(c.link.copy(lastSyncedChapter = c.remoteChapter, pendingSync = false))
                        trackerMessage = "Accepted remote Ch.${c.remoteChapter}"
                    }) { Text("Accept Remote Ch.${conf.remoteChapter}") }
                }
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ChapterGridThumbnailCard(
    manga: AndroidMangaEntity,
    chapter: AndroidChapterEntity,
    isRead: Boolean,
    isSelected: Boolean,
    activeDownload: DownloadTaskEntity?,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onDownload: () -> Unit,
    onDeleteOffline: () -> Unit
) {
    EditorialCard(modifier = modifier, cornerRadius = 12.dp) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .combinedClickable(onClick = onClick, onLongClick = onLongClick)
                .padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Box(modifier = Modifier.fillMaxWidth().height(92.dp)) {
                MangaCoverArtwork(
                    localCoverPath = manga.coverPath,
                    remoteCoverUrl = manga.remoteCoverUrl,
                    title = chapter.title,
                    refererUrl = manga.publicUrl,
                    modifier = Modifier.fillMaxSize()
                )
                Surface(
                    color = Color.Black.copy(alpha = 0.68f),
                    shape = RoundedCornerShape(6.dp),
                    modifier = Modifier.align(Alignment.BottomStart).padding(4.dp)
                ) {
                    val chTag = if (chapter.number > 0f && chapter.number % 1f == 0f) "Ch.${chapter.number.toInt()}"
                    else if (chapter.number > 0f) "Ch.${chapter.number}"
                    else chapter.title.take(10)
                    Text(
                        chTag,
                        color = Color.White,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
                if (chapter.isLocallyAvailable) {
                    Surface(
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        shape = RoundedCornerShape(6.dp),
                        modifier = Modifier.align(Alignment.TopStart).padding(4.dp)
                    ) {
                        Text(
                            "CBZ",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                        )
                    }
                }
                if (isSelected) {
                    Checkbox(
                        checked = true,
                        onCheckedChange = null,
                        modifier = Modifier.align(Alignment.TopEnd)
                    )
                }
            }
            Text(
                chapter.title,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = if (isRead) FontWeight.Normal else FontWeight.SemiBold,
                color = if (isRead) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    if (isRead) "Read" else if (chapter.isLocallyAvailable) FormatUtils.formatSizeBytes(chapter.fileSizeBytes) else "Online",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (chapter.isLocallyAvailable) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1
                )
                if (!isSelected) {
                    if (activeDownload != null) {
                        CircularProgressIndicator(progress = { activeDownload.progress }, modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    } else if (chapter.isLocallyAvailable) {
                        IconButton(onClick = onDeleteOffline, modifier = Modifier.size(28.dp)) {
                            Icon(AppIcons.Delete, "Remove Offline", modifier = Modifier.size(16.dp))
                        }
                    } else if (chapter.url.isNotBlank()) {
                        IconButton(onClick = onDownload, modifier = Modifier.size(28.dp)) {
                            Icon(AppIcons.Download, "Download", modifier = Modifier.size(16.dp))
                        }
                    }
                }
            }
        }
    }
}

private val unsafeHtmlBlockRegex = Regex("""<(script|style)\b[^>]*>.*?</\1>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
private val trailingUnclosedTagRegex = Regex("""<[^>]*$""")
private val excessNewlineRegex = Regex("""\n{3,}""")

private fun htmlToAnnotatedString(raw: String): AnnotatedString {
    if (raw.isBlank()) return AnnotatedString("")
    if (!raw.contains('<') && !raw.contains('&')) {
        return AnnotatedString(raw.trim().replace(excessNewlineRegex, "\n\n"))
    }
    return runCatching {
        val cleaned = raw
            .replace(unsafeHtmlBlockRegex, "")
            .replace(trailingUnclosedTagRegex, "")
        val spanned: Spanned = Html.fromHtml(cleaned, Html.FROM_HTML_MODE_LEGACY)
        val rawText = spanned.toString()
        val trimStart = rawText.indexOfFirst { !it.isWhitespace() }.takeIf { it >= 0 } ?: return AnnotatedString("")
        val trimEnd = rawText.indexOfLast { !it.isWhitespace() } + 1
        val normalized = buildString {
            var newlineRun = 0
            for (i in trimStart until trimEnd) {
                val ch = rawText[i]
                if (ch == '\r') continue
                if (ch == '\n') {
                    newlineRun++
                    if (newlineRun <= 2) append(ch)
                } else {
                    newlineRun = 0
                    append(ch)
                }
            }
        }
        val origToNorm = IntArray(trimEnd - trimStart + 1)
        run {
            var normIdx = 0
            var newlineRun = 0
            for (i in trimStart until trimEnd) {
                origToNorm[i - trimStart] = normIdx
                val ch = rawText[i]
                if (ch == '\r') continue
                if (ch == '\n') {
                    newlineRun++
                    if (newlineRun <= 2) normIdx++
                } else {
                    newlineRun = 0
                    normIdx++
                }
            }
            origToNorm[trimEnd - trimStart] = normIdx
        }
        buildAnnotatedString {
            append(normalized)
            fun mapPos(pos: Int): Int {
                val clamped = pos.coerceIn(trimStart, trimEnd)
                return origToNorm[clamped - trimStart].coerceIn(0, normalized.length)
            }
            spanned.getSpans(trimStart, trimEnd, Any::class.java).forEach { span ->
                val start = mapPos(spanned.getSpanStart(span))
                val end = mapPos(spanned.getSpanEnd(span))
                if (start >= end) return@forEach
                when (span) {
                    is StyleSpan -> when (span.style) {
                        Typeface.BOLD -> addStyle(SpanStyle(fontWeight = FontWeight.Bold), start, end)
                        Typeface.ITALIC -> addStyle(SpanStyle(fontStyle = FontStyle.Italic), start, end)
                        Typeface.BOLD_ITALIC -> addStyle(
                            SpanStyle(fontWeight = FontWeight.Bold, fontStyle = FontStyle.Italic),
                            start,
                            end
                        )
                    }
                    is UnderlineSpan -> addStyle(SpanStyle(textDecoration = TextDecoration.Underline), start, end)
                    is StrikethroughSpan -> addStyle(SpanStyle(textDecoration = TextDecoration.LineThrough), start, end)
                }
            }
        }
    }.getOrElse {
        AnnotatedString(
            raw.replace(unsafeHtmlBlockRegex, "")
                .replace(Regex("<br\\s*/?>", RegexOption.IGNORE_CASE), "\n")
                .replace(Regex("</p>", RegexOption.IGNORE_CASE), "\n\n")
                .replace(Regex("<[^>]+>"), "")
                .replace(excessNewlineRegex, "\n\n")
                .trim()
        )
    }
}
