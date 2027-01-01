package com.margacis2.kotatsu.android.feature.history

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animateIntAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items as gridItems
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
import com.margacis2.kotatsu.android.core.sync.TransferManager
import com.margacis2.kotatsu.companion.core.ReadingStatsCalculator
import com.margacis2.kotatsu.companion.core.StatsTimePeriod
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun HistoryScreen(
    db: KotatsuAndroidDatabase,
    transferManager: TransferManager? = null,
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
                var undone = false
                val snackJob = launch {
                    val res = snackbarHostState.showSnackbar(
                        message = message,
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
                if (!undone && transferManager != null && db.settings.value.syncTargetMode != com.margacis2.kotatsu.android.core.common.AndroidSyncTargetMode.LOCAL_ONLY) {
                    val pc = db.pairedPcs.value.firstOrNull { it.isActive }
                    if (pc != null) {
                        withContext(Dispatchers.IO) {
                            runCatching { transferManager.api.syncProgressWithPc(pc) }
                        }
                    }
                }
            }
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                windowInsets = WindowInsets(0, 0, 0, 0),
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
            val comparison = remember(readingActivity, selectedPeriod) {
                com.margacis2.kotatsu.companion.core.ReadingStatsBentoHelper.computePeriodComparison(
                    records = readingActivity,
                    period = selectedPeriod
                )
            }
            val sevenDayBars = remember(readingActivity) {
                com.margacis2.kotatsu.companion.core.ReadingStatsBentoHelper.computeLastSevenDaysBars(
                    records = readingActivity
                )
            }
            val selectedPeriodIndex = StatsTimePeriod.entries.indexOf(selectedPeriod).coerceAtLeast(0)
            val tabularStyle = MaterialTheme.typography.headlineSmall.copy(
                fontWeight = FontWeight.Bold,
                fontFeatureSettings = "tnum"
            )

            BoxWithConstraints(modifier = Modifier.fillMaxSize().padding(padding)) {
                val isLandscapePane = maxWidth >= 680.dp || (maxWidth > maxHeight && maxHeight < 520.dp)

                val kpiSection: @Composable () -> Unit = {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedCard(modifier = Modifier.fillMaxWidth()) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text("Track Reading Activity", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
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
                        }

                        SecondaryScrollableTabRow(
                            selectedTabIndex = selectedPeriodIndex,
                            edgePadding = 0.dp
                        ) {
                            StatsTimePeriod.entries.forEach { period ->
                                Tab(
                                    selected = selectedPeriod == period,
                                    onClick = { selectedPeriod = period },
                                    text = { Text(period.label, maxLines = 1) }
                                )
                            }
                        }

                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            OutlinedCard(Modifier.weight(1f)) {
                                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text("Reading Time", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    Text(ReadingStatsCalculator.formatDuration(statsSummary.totalDurationMs), style = tabularStyle)
                                    val subtitle = if (comparison.hasPreviousData) {
                                        val sign = if (comparison.deltaPercent >= 0) "+" else ""
                                        "$sign${comparison.deltaPercent}% vs prior • ${statsSummary.sessionsCount} sess"
                                    } else {
                                        "${statsSummary.sessionsCount} session(s)"
                                    }
                                    Text(
                                        subtitle,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = when {
                                            comparison.hasPreviousData && comparison.deltaPercent > 0 -> MaterialTheme.colorScheme.primary
                                            comparison.hasPreviousData && comparison.deltaPercent < 0 -> MaterialTheme.colorScheme.error
                                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                                        }
                                    )
                                }
                            }
                            OutlinedCard(Modifier.weight(1f)) {
                                val animatedPages by animateIntAsState(
                                    targetValue = statsSummary.totalPagesRead,
                                    animationSpec = tween(durationMillis = 650, easing = FastOutSlowInEasing),
                                    label = "stats_pages_count"
                                )
                                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text("Pages Read", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    Text(
                                        com.margacis2.kotatsu.companion.core.ReadingStatsBentoHelper.formatCompactNumber(animatedPages),
                                        style = tabularStyle
                                    )
                                    Text(
                                        "${statsSummary.chaptersCompleted} ch • ${statsSummary.mangaCompleted} done",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }

                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            OutlinedCard(Modifier.weight(1f)) {
                                val animatedStreak by animateIntAsState(
                                    targetValue = statsSummary.currentStreakDays,
                                    animationSpec = tween(durationMillis = 550, easing = FastOutSlowInEasing),
                                    label = "stats_streak_count"
                                )
                                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text("Current Streak", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    Text("${animatedStreak}d", style = tabularStyle)
                                    Text(
                                        "Best ${statsSummary.longestStreakDays}d",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                            val activeDaysCount = statsSummary.heatmapDays.count { it.durationMs > 0L }
                            val avgPerSessionMs = if (statsSummary.sessionsCount > 0) statsSummary.totalDurationMs / statsSummary.sessionsCount else 0L
                            OutlinedCard(Modifier.weight(1f)) {
                                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text("Avg Session", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    Text(ReadingStatsCalculator.formatDuration(avgPerSessionMs), style = tabularStyle)
                                    Text(
                                        "$activeDaysCount active days (12w)",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                }

                val chartsAndTopSection: @Composable () -> Unit = {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedCard(Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                    Text("Last 7 Days", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                                    val week7Ms = sevenDayBars.sumOf { it.durationMs }
                                    Text(
                                        ReadingStatsCalculator.formatDuration(week7Ms),
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }
                                val maxDayMs = (sevenDayBars.maxOfOrNull { it.durationMs } ?: 0L).coerceAtLeast(1L)
                                Row(
                                    modifier = Modifier.fillMaxWidth().height(104.dp),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalAlignment = Alignment.Bottom
                                ) {
                                    sevenDayBars.forEachIndexed { barIdx, bar ->
                                        val targetFraction = if (bar.durationMs > 0L) (bar.durationMs.toFloat() / maxDayMs.toFloat()).coerceIn(0.10f, 1f) else 0.04f
                                        val animFraction by animateFloatAsState(
                                            targetValue = targetFraction,
                                            animationSpec = tween(durationMillis = 520 + (barIdx * 45), easing = FastOutSlowInEasing),
                                            label = "stats_day_bar_$barIdx"
                                        )
                                        val barColor = when {
                                            bar.isToday && bar.durationMs > 0L -> MaterialTheme.colorScheme.primary
                                            bar.isPeak -> MaterialTheme.colorScheme.tertiary
                                            bar.durationMs > 0L -> MaterialTheme.colorScheme.secondary.copy(alpha = 0.65f)
                                            else -> MaterialTheme.colorScheme.surfaceVariant
                                        }
                                        Column(
                                            modifier = Modifier.weight(1f),
                                            horizontalAlignment = Alignment.CenterHorizontally,
                                            verticalArrangement = Arrangement.Bottom
                                        ) {
                                            if (bar.durationMs > 0L) {
                                                Text(
                                                    ReadingStatsCalculator.formatDuration(bar.durationMs),
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    maxLines = 1
                                                )
                                            }
                                            Spacer(Modifier.height(4.dp))
                                            Box(
                                                modifier = Modifier
                                                    .fillMaxWidth(0.56f)
                                                    .height((64f * animFraction).dp)
                                                    .clip(RoundedCornerShape(topStart = 5.dp, topEnd = 5.dp))
                                                    .background(barColor)
                                            )
                                            Spacer(Modifier.height(4.dp))
                                            Text(
                                                if (bar.isToday) "Today" else bar.shortDayLabel,
                                                style = MaterialTheme.typography.labelSmall,
                                                fontWeight = if (bar.isToday || bar.isPeak) FontWeight.Bold else FontWeight.Normal,
                                                color = if (bar.isToday) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        OutlinedCard(Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("Activity Heatmap (Last 12 Weeks)", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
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

                        OutlinedCard(Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Text("Top Series (${selectedPeriod.label})", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                                if (statsSummary.topManga.isEmpty()) {
                                    Text("No local sessions recorded yet in this period.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                } else {
                                    val maxDur = (statsSummary.topManga.maxOfOrNull { it.totalDurationMs } ?: 1L).coerceAtLeast(1L)
                                    statsSummary.topManga.forEachIndexed { idx, item ->
                                        val mangaEntity = mangaById[item.mangaId]
                                        val totalChapters = chaptersByManga[item.mangaId].orEmpty().size
                                        val hist = history.firstOrNull { it.mangaId == item.mangaId }
                                        val progress = if (totalChapters > 0 && hist != null) {
                                            (hist.lastChapterNumber / totalChapters.toFloat()).coerceIn(0f, 1f)
                                        } else {
                                            (item.totalDurationMs.toFloat() / maxDur.toFloat()).coerceIn(0.05f, 1f)
                                        }
                                        Column(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .then(
                                                    if (mangaEntity != null) Modifier.clickable { onOpenMangaDetails(mangaEntity) }
                                                    else Modifier
                                                ),
                                            verticalArrangement = Arrangement.spacedBy(4.dp)
                                        ) {
                                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                                Surface(
                                                    shape = RoundedCornerShape(6.dp),
                                                    color = if (idx == 0) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant
                                                ) {
                                                    Text(
                                                        "#${idx + 1}",
                                                        style = MaterialTheme.typography.labelSmall,
                                                        fontWeight = FontWeight.Bold,
                                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                                    )
                                                }
                                                Text(
                                                    item.title,
                                                    style = MaterialTheme.typography.bodyMedium,
                                                    fontWeight = FontWeight.Medium,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                    modifier = Modifier.weight(1f)
                                                )
                                                Text(
                                                    "${ReadingStatsCalculator.formatDuration(item.totalDurationMs)} • ${item.totalPagesRead}p",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.primary
                                                )
                                            }
                                            val animProg by animateFloatAsState(
                                                targetValue = progress,
                                                animationSpec = tween(durationMillis = 550 + (idx * 60), easing = FastOutSlowInEasing),
                                                label = "stats_series_prog_$idx"
                                            )
                                            LinearProgressIndicator(
                                                progress = { animProg },
                                                modifier = Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(3.dp))
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        // Library Breakdown + Top Genres & Top Sources (Tsukimi-style animated cards)
                        val favCount = mangaList.count { it.isFavorite }
                        val readingCount = history.size
                        val offlineChCount = chaptersByManga.values.flatten().count { it.isLocallyAvailable }
                        val genreCounts = remember(mangaList, history) {
                            val readIds = history.map { it.mangaId }.toSet()
                            val map = LinkedHashMap<String, Int>()
                            mangaList.filter { it.isFavorite || it.mangaId in readIds }.forEach { m ->
                                m.tags.forEach { tag ->
                                    val clean = tag.trim()
                                    if (clean.isNotBlank()) map[clean] = (map[clean] ?: 0) + 1
                                }
                            }
                            map.entries.sortedByDescending { it.value }.take(6)
                        }
                        val sourceCounts = remember(mangaList, history) {
                            val readIds = history.map { it.mangaId }.toSet()
                            val map = LinkedHashMap<String, Int>()
                            mangaList.filter { it.isFavorite || it.mangaId in readIds }.forEach { m ->
                                val clean = m.sourceName.trim()
                                if (clean.isNotBlank()) map[clean] = (map[clean] ?: 0) + 1
                            }
                            map.entries.sortedByDescending { it.value }.take(5)
                        }

                        OutlinedCard(Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Text("Library Overview", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                        Text("$favCount", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                                        Text("Favorites", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                        Text("$readingCount", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.secondary)
                                        Text("Read", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                        Text("$offlineChCount", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.tertiary)
                                        Text("Offline Ch", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                            }
                        }

                        if (genreCounts.isNotEmpty()) {
                            OutlinedCard(Modifier.fillMaxWidth()) {
                                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text("Top Genres", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                                    val maxG = genreCounts.maxOf { it.value }.coerceAtLeast(1)
                                    genreCounts.forEachIndexed { idx, (genre, count) ->
                                        val frac by animateFloatAsState(
                                            targetValue = (count.toFloat() / maxG.toFloat()).coerceIn(0.08f, 1f),
                                            animationSpec = tween(durationMillis = 520 + (idx * 55), easing = FastOutSlowInEasing),
                                            label = "stats_genre_$idx"
                                        )
                                        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                                Text(genre, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                                Text("$count", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                                            }
                                            LinearProgressIndicator(
                                                progress = { frac },
                                                modifier = Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(3.dp))
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        if (sourceCounts.isNotEmpty()) {
                            OutlinedCard(Modifier.fillMaxWidth()) {
                                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text("Top Sources", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                                    val maxS = sourceCounts.maxOf { it.value }.coerceAtLeast(1)
                                    sourceCounts.forEachIndexed { idx, (srcName, count) ->
                                        val frac by animateFloatAsState(
                                            targetValue = (count.toFloat() / maxS.toFloat()).coerceIn(0.08f, 1f),
                                            animationSpec = tween(durationMillis = 520 + (idx * 55), easing = FastOutSlowInEasing),
                                            label = "stats_src_$idx"
                                        )
                                        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                                Text(srcName, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                                Text("$count series", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.secondary)
                                            }
                                            LinearProgressIndicator(
                                                progress = { frac },
                                                color = MaterialTheme.colorScheme.secondary,
                                                modifier = Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(3.dp))
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                if (isLandscapePane) {
                    Row(
                        modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Column(modifier = Modifier.weight(0.95f).fillMaxHeight().verticalScroll(rememberScrollState())) {
                            kpiSection()
                        }
                        Column(modifier = Modifier.weight(1.05f).fillMaxHeight().verticalScroll(rememberScrollState())) {
                            chartsAndTopSection()
                        }
                    }
                } else {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        kpiSection()
                        chartsAndTopSection()
                    }
                }
            }
        } else {
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                val isLandscapeList = maxWidth >= 680.dp || (maxWidth > maxHeight && maxHeight < 560.dp)
                val gridCols = if (maxWidth >= 980.dp) 3 else 2

                Column(modifier = Modifier.fillMaxSize()) {
                    if (isLandscapeList) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            OutlinedTextField(
                                value = query,
                                onValueChange = { query = it },
                                placeholder = { Text("Search reading history...") },
                                singleLine = true,
                                modifier = Modifier.weight(0.45f)
                            )
                            if (sources.size > 1) {
                                LazyRow(
                                    modifier = Modifier.weight(0.55f),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    item {
                                        FilterChip(selected = sourceFilter == null, onClick = { sourceFilter = null }, label = { Text("All Sources") })
                                    }
                                    items(sources) { src ->
                                        FilterChip(selected = sourceFilter == src, onClick = { sourceFilter = src }, label = { Text(src) })
                                    }
                                }
                            }
                        }
                    } else {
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
                    }

                    if (joined.isEmpty()) {
                        Box(Modifier.fillMaxSize().padding(16.dp), contentAlignment = Alignment.Center) {
                            StatePlaceholderCard(
                                title = "No Reading History",
                                subtitle = "Chapters you read appear here. Removing history preserves your favorites and offline downloads."
                            )
                        }
                    } else if (isLandscapeList) {
                        LazyVerticalGrid(
                            columns = GridCells.Fixed(gridCols),
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(12.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            gridItems(joined, key = { it.first.mangaId }) { (entry, manga) ->
                                val isSelected = entry.mangaId in selectedIds
                                val chapters = chaptersByManga[manga.mangaId].orEmpty()
                                val targetCh = chapters.firstOrNull { it.chapterId == entry.lastChapterId }
                                val hasOffline = chapters.any { it.isLocallyAvailable }
                                EditorialCard(cornerRadius = 12.dp) {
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
                                            .padding(10.dp),
                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        MangaCoverArtwork(
                                            localCoverPath = manga.coverPath,
                                            remoteCoverUrl = manga.remoteCoverUrl,
                                            title = manga.title,
                                            refererUrl = manga.publicUrl,
                                            modifier = Modifier.size(width = 48.dp, height = 68.dp)
                                        )
                                        Column(
                                            modifier = Modifier.weight(1f),
                                            verticalArrangement = Arrangement.spacedBy(2.dp)
                                        ) {
                                            Text(
                                                manga.title,
                                                style = MaterialTheme.typography.titleSmall,
                                                fontWeight = FontWeight.SemiBold,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            Text(
                                                "${entry.lastChapterTitle.ifBlank { "Ch. ${entry.lastChapterNumber}" }} • p.${entry.lastPageIndex + 1}",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            Text(
                                                buildString {
                                                    append(manga.sourceName)
                                                    if (hasOffline) append(" • Offline")
                                                },
                                                style = MaterialTheme.typography.labelSmall,
                                                color = if (hasOffline) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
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
                                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                                if (targetCh != null) {
                                                    IconButton(
                                                        onClick = { onOpenReader(manga, targetCh, entry.lastPageIndex) },
                                                        modifier = Modifier.size(30.dp)
                                                    ) {
                                                        Icon(AppIcons.PlayArrow, "Continue Reading", tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
                                                    }
                                                }
                                                IconButton(
                                                    onClick = { deleteWithUndo(setOf(entry.mangaId), "Removed '${manga.title}' from history") },
                                                    modifier = Modifier.size(30.dp)
                                                ) {
                                                    Icon(AppIcons.Delete, "Delete History Entry", modifier = Modifier.size(18.dp))
                                                }
                                            }
                                        }
                                    }
                                }
                            }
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
