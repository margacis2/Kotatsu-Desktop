package com.margacis2.kotatsu

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.margacis2.kotatsu.companion.core.ReadingStatsCalculator
import com.margacis2.kotatsu.companion.core.StatsTimePeriod

@Composable
fun StatisticsScreen(
    favorites: List<SavedManga>,
    history: List<ReadingHistoryEntry>,
    userStore: UserDataStore,
    appSettings: AppSettings,
    onSettingsChanged: (AppSettings) -> Unit,
    onBackToHistory: () -> Unit
) {
    var selectedPeriod by remember { mutableStateOf(StatsTimePeriod.WEEK) }
    var refreshTick by remember { mutableStateOf(0) }
    var showClearDialog by remember { mutableStateOf(false) }

    val activityRecords = remember(refreshTick, history.size) {
        userStore.getAllReadingActivity()
    }
    val summary = remember(activityRecords, selectedPeriod) {
        ReadingStatsCalculator.summarize(activityRecords, selectedPeriod)
    }
    val totalHistoryChapters = remember(history) { history.sumOf { it.readChapterIds.size } }
    val topSources = remember(favorites, history) {
        val counts = mutableMapOf<String, Int>()
        favorites.forEach { counts[it.sourceName] = (counts[it.sourceName] ?: 0) + 1 }
        history.forEach { counts[it.manga.sourceName] = (counts[it.manga.sourceName] ?: 0) + 1 }
        counts.entries.sortedByDescending { it.value }.take(5)
    }

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column {
                Text("Reading Statistics", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                Text(
                    "Local-only reading activity, streaks, and daily heatmap — never uploaded automatically",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (activityRecords.isNotEmpty()) {
                    OutlinedButton(
                        onClick = { showClearDialog = true },
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error)
                    ) {
                        Icon(Icons.Rounded.DeleteOutline, null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Clear Activity")
                    }
                }
                OutlinedButton(onClick = onBackToHistory) {
                    Text("← Reading History")
                }
            }
        }

        // Period Filter + Tracking Opt-out Row
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                StatsTimePeriod.entries.forEach { p ->
                    FilterChip(
                        selected = selectedPeriod == p,
                        onClick = { selectedPeriod = p },
                        label = { Text(p.label) }
                    )
                }
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.clickable {
                    onSettingsChanged(appSettings.copy(trackReadingActivity = !appSettings.trackReadingActivity))
                }
            ) {
                Text("Track Activity", style = MaterialTheme.typography.bodySmall)
                Switch(
                    checked = appSettings.trackReadingActivity,
                    onCheckedChange = { onSettingsChanged(appSettings.copy(trackReadingActivity = it)) }
                )
            }
        }

        // Metric Summary Cards
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            StatMetricCard(
                label = "Reading Time (${selectedPeriod.label})",
                value = ReadingStatsCalculator.formatDuration(summary.totalDurationMs),
                sub = "${summary.sessionsCount} session(s)",
                modifier = Modifier.weight(1f)
            )
            StatMetricCard(
                label = "Pages Read",
                value = "${summary.totalPagesRead}",
                sub = "${summary.chaptersCompleted} ch completed • ${summary.mangaCompleted} series",
                modifier = Modifier.weight(1f)
            )
            StatMetricCard(
                label = "Reading Streak",
                value = "${summary.currentStreakDays} day(s)",
                sub = "Longest: ${summary.longestStreakDays} day(s)",
                modifier = Modifier.weight(1f)
            )
            StatMetricCard(
                label = "Library & History",
                value = "${favorites.size} / ${history.size}",
                sub = "$totalHistoryChapters chapter(s) marked read",
                modifier = Modifier.weight(1f)
            )
        }

        // 12-Week Daily Activity Heatmap Calendar
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Daily Activity Heatmap (Last 12 Weeks)", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("Less", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        (0..4).forEach { lvl ->
                            Box(
                                modifier = Modifier
                                    .size(12.dp)
                                    .clip(RoundedCornerShape(3.dp))
                                    .background(heatmapColor(lvl, MaterialTheme.colorScheme.primary, MaterialTheme.colorScheme.surfaceVariant))
                            )
                        }
                        Text("More", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                val weeks = summary.heatmapDays.chunked(7)
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    weeks.forEach { week ->
                        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            week.forEach { cell ->
                                Box(
                                    modifier = Modifier
                                        .size(16.dp)
                                        .clip(RoundedCornerShape(4.dp))
                                        .background(heatmapColor(cell.level, MaterialTheme.colorScheme.primary, MaterialTheme.colorScheme.surfaceVariant))
                                )
                            }
                        }
                    }
                }
            }
        }

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            // Most-Read Manga
            Card(modifier = Modifier.weight(1f)) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Most-Read Manga (${selectedPeriod.label})", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    if (summary.topManga.isEmpty()) {
                        Text("Read manga chapters to record local activity stats.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    } else {
                        summary.topManga.forEach { item ->
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text(item.title, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    "${ReadingStatsCalculator.formatDuration(item.totalDurationMs)} • ${item.totalPagesRead}p",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.primary,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                    }
                }
            }

            // Top Sources
            Card(modifier = Modifier.weight(1f)) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Top Sources (Library & History)", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    if (topSources.isEmpty()) {
                        Text("Start reading or favouring manga to see source stats.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    } else {
                        topSources.forEach { (sourceName, count) ->
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text(sourceName, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    "$count title(s)",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.primary,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (showClearDialog) {
        AlertDialog(
            onDismissRequest = { showClearDialog = false },
            title = { Text("Clear Reading Activity?") },
            text = { Text("Deletes all local reading sessions, duration logs, and streaks. Library favorites, history entries, and downloads stay untouched.") },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    onClick = {
                        userStore.clearReadingActivity()
                        showClearDialog = false
                        refreshTick++
                    }
                ) { Text("Clear Activity") }
            },
            dismissButton = {
                TextButton(onClick = { showClearDialog = false }) { Text("Cancel") }
            }
        )
    }
}

@Composable
private fun StatMetricCard(label: String, value: String, sub: String, modifier: Modifier = Modifier) {
    Card(modifier = modifier) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.secondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(value, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            Text(sub, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

private fun heatmapColor(level: Int, accent: Color, empty: Color): Color = when (level) {
    1 -> accent.copy(alpha = 0.25f)
    2 -> accent.copy(alpha = 0.48f)
    3 -> accent.copy(alpha = 0.72f)
    4 -> accent
    else -> empty.copy(alpha = 0.55f)
}
