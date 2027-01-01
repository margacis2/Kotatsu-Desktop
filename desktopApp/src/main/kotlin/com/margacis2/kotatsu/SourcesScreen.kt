package com.margacis2.kotatsu

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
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
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.koitharu.kotatsu.parsers.DirectParsersAccess
import org.koitharu.kotatsu.parsers.model.Manga
import org.koitharu.kotatsu.parsers.model.MangaParserSource

@OptIn(DirectParsersAccess::class)
@Composable
internal fun SourcesScreen(
    service: MangaService,
    appSettings: AppSettings,
    onSettingsChanged: (AppSettings) -> Unit,
    onOpenSource: (MangaParserSource) -> Unit,
    userStore: UserDataStore? = null,
    onDataChanged: () -> Unit = {}
) {
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf("") }
    var languageFilter by remember { mutableStateOf(appSettings.defaultLanguage) }
    var showDisabledOnly by remember { mutableStateOf(false) }
    var healthMap by remember { mutableStateOf(service.getSourceHealthSnapshot()) }
    var checkingSourceName by remember { mutableStateOf<String?>(null) }
    var isBatchChecking by remember { mutableStateOf(false) }
    var showBulkMigrateDialog by remember { mutableStateOf(false) }

    val allSources = remember(languageFilter, appSettings.hideNsfw, appSettings.installedParserVersion) {
        service.getFilteredSources(language = languageFilter, hideNsfw = appSettings.hideNsfw)
    }

    val filteredSources = remember(allSources, query, showDisabledOnly, appSettings.enableAllSources, appSettings.disabledSourceNames) {
        val q = query.trim().lowercase()
        allSources.filter { src ->
            val matchesQuery = q.isBlank() ||
                src.title.lowercase().contains(q) ||
                src.name.lowercase().contains(q) ||
                src.locale.lowercase().contains(q)
            val isEnabled = appSettings.enableAllSources || src.name !in appSettings.disabledSourceNames
            val matchesStatus = !showDisabledOnly || !isEnabled
            matchesQuery && matchesStatus
        }
    }

    Column(modifier = Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 16.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text("Sources & Health Monitor", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
                Text(
                    "${filteredSources.size} sources shown • Enable, disable, browse, or test source availability",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (userStore != null) {
                    FilledTonalButton(
                        onClick = { showBulkMigrateDialog = true },
                        shape = RoundedCornerShape(8.dp)
                    ) {
                        Icon(Icons.Rounded.SwapHoriz, null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Bulk Migrate")
                    }
                }
                OutlinedButton(
                    enabled = !isBatchChecking && filteredSources.isNotEmpty(),
                    onClick = {
                        scope.launch {
                            isBatchChecking = true
                            filteredSources.take(10).forEach { src ->
                                checkingSourceName = src.name
                                service.probeSourceHealth(src)
                                healthMap = service.getSourceHealthSnapshot()
                            }
                            checkingSourceName = null
                            isBatchChecking = false
                        }
                    },
                    shape = RoundedCornerShape(8.dp)
                ) {
                    if (isBatchChecking) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(6.dp))
                        Text("Checking...")
                    } else {
                        Icon(Icons.Rounded.HealthAndSafety, null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Check Top 10 Health")
                    }
                }
            }
        }

        Spacer(Modifier.height(12.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = { Text("Filter sources by name or locale...") },
                leadingIcon = { Icon(Icons.Rounded.Search, null) },
                singleLine = true,
                modifier = Modifier.weight(1f)
            )
            FilterChip(
                selected = languageFilter == "all",
                onClick = { languageFilter = if (languageFilter == "all") appSettings.defaultLanguage else "all" },
                label = { Text(if (languageFilter == "all") "All Languages" else "Lang: $languageFilter") }
            )
            FilterChip(
                selected = showDisabledOnly,
                onClick = { showDisabledOnly = !showDisabledOnly },
                label = { Text("Disabled Only") }
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(
                    checked = appSettings.enableAllSources,
                    onCheckedChange = { onSettingsChanged(appSettings.copy(enableAllSources = it)) }
                )
                Text("Enable All", style = MaterialTheme.typography.bodySmall)
            }
        }

        Spacer(Modifier.height(12.dp))

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            items(filteredSources, key = { it.name }) { source ->
                val isEnabled = appSettings.enableAllSources || source.name !in appSettings.disabledSourceNames
                val health = healthMap[source.name]
                val isChecking = checkingSourceName == source.name

                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(source.title, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Surface(
                                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                    shape = RoundedCornerShape(4.dp)
                                ) {
                                    Text(
                                        text = source.locale.ifBlank { "multi" }.uppercase(),
                                        style = MaterialTheme.typography.labelSmall,
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                    )
                                }
                                if (service.isNsfwSource(source)) {
                                    Surface(color = MaterialTheme.colorScheme.errorContainer, shape = RoundedCornerShape(4.dp)) {
                                        Text("NSFW", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onErrorContainer, modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp))
                                    }
                                }
                            }
                            if (health != null) {
                                val statusText = if (health.isHealthy) {
                                    "Healthy • ${health.lastLatencyMs}ms"
                                } else {
                                    "Error (${health.consecutiveFailures}x): ${health.lastErrorMessage ?: "Unknown"}"
                                }
                                Text(
                                    text = statusText,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (health.isHealthy) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            } else {
                                Text(
                                    text = "Not tested this session • ${source.contentType.name.lowercase()}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }

                        IconButton(
                            enabled = !isChecking,
                            onClick = {
                                scope.launch {
                                    checkingSourceName = source.name
                                    service.probeSourceHealth(source)
                                    healthMap = service.getSourceHealthSnapshot()
                                    checkingSourceName = null
                                }
                            }
                        ) {
                            if (isChecking) {
                                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                            } else {
                                Icon(Icons.Rounded.NetworkCheck, "Test source health")
                            }
                        }

                        FilledTonalButton(
                            onClick = { onOpenSource(source) },
                            shape = RoundedCornerShape(8.dp)
                        ) {
                            Text("Browse")
                        }

                        Switch(
                            checked = isEnabled,
                            onCheckedChange = { checked ->
                                val updatedDisabled = if (checked) {
                                    appSettings.disabledSourceNames - source.name
                                } else {
                                    appSettings.disabledSourceNames + source.name
                                }
                                onSettingsChanged(
                                    appSettings.copy(
                                        enableAllSources = if (!checked) false else appSettings.enableAllSources,
                                        disabledSourceNames = updatedDisabled
                                    )
                                )
                            }
                        )
                    }
                }
            }
        }
    }

    if (showBulkMigrateDialog && userStore != null) {
        BulkSourceMigrationDialog(
            userStore = userStore,
            service = service,
            appSettings = appSettings,
            candidateSources = allSources,
            onDataChanged = onDataChanged,
            onDismiss = { showBulkMigrateDialog = false }
        )
    }
}

@OptIn(DirectParsersAccess::class)
@Composable
private fun BulkSourceMigrationDialog(
    userStore: UserDataStore,
    service: MangaService,
    appSettings: AppSettings,
    candidateSources: List<MangaParserSource>,
    onDataChanged: () -> Unit,
    onDismiss: () -> Unit
) {
    val scope = rememberCoroutineScope()
    var refreshTick by remember { mutableStateOf(0) }
    val sourceCounts = remember(refreshTick) {
        userStore.getLibrarySourceCounts()
            .filterKeys { !it.equals("LOCAL_IMPORT", ignoreCase = true) }
            .entries
            .sortedByDescending { it.value }
    }
    var selectedOldSourceName by remember(sourceCounts) {
        mutableStateOf(sourceCounts.firstOrNull()?.key)
    }
    var selectedTargetSource by remember {
        mutableStateOf(
            candidateSources.firstOrNull {
                (appSettings.enableAllSources || it.name !in appSettings.disabledSourceNames) &&
                    it.name != selectedOldSourceName
            } ?: candidateSources.firstOrNull()
        )
    }
    var showTargetPicker by remember { mutableStateOf(false) }
    var targetSearch by remember { mutableStateOf("") }

    val sourceEntries = remember(selectedOldSourceName, refreshTick) {
        selectedOldSourceName?.let { userStore.getLibraryEntriesForSource(it) }.orEmpty()
    }
    val matches = remember(selectedOldSourceName, selectedTargetSource?.name, refreshTick) {
        mutableStateMapOf<Long, Pair<Manga, MangaParserSource>?>()
    }
    val checkedIds = remember(selectedOldSourceName, selectedTargetSource?.name, refreshTick) {
        mutableStateMapOf<Long, Boolean>()
    }
    var isMatching by remember { mutableStateOf(false) }
    var matchProgress by remember { mutableStateOf(0) }
    var isMigrating by remember { mutableStateOf(false) }
    var statusBanner by remember { mutableStateOf<String?>(null) }

    fun norm(s: String): String = s.lowercase().replace(Regex("[^a-z0-9]"), "")

    AlertDialog(
        onDismissRequest = { if (!isMigrating) onDismiss() },
        modifier = Modifier.widthIn(min = 660.dp, max = 860.dp),
        title = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(Icons.Rounded.SwapHoriz, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Column {
                    Text("Bulk Source Migration", fontWeight = FontWeight.Bold)
                    Text(
                        "Transfer library favorites, history, bookmarks & reader settings from an old/broken source to a working source",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        },
        text = {
            Column(modifier = Modifier.fillMaxWidth().heightIn(max = 520.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (sourceCounts.isEmpty()) {
                    Text("No online manga entries found in your library to migrate.")
                } else {
                    Text("1. Source to migrate FROM:", style = MaterialTheme.typography.labelLarge)
                    LazyColumn(modifier = Modifier.heightIn(max = 96.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        items(sourceCounts, key = { it.key }) { (srcName, count) ->
                            val selected = srcName == selectedOldSourceName
                            val display = MangaParserSource.entries.find { it.name == srcName }?.title ?: srcName
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable(enabled = !isMatching && !isMigrating) {
                                    selectedOldSourceName = srcName
                                    statusBanner = null
                                }
                            ) {
                                Row(modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text(display, fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal)
                                    Text("$count series", style = MaterialTheme.typography.labelMedium)
                                }
                            }
                        }
                    }

                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("2. Target source:", style = MaterialTheme.typography.labelLarge)
                        Box {
                            OutlinedButton(
                                enabled = !isMatching && !isMigrating,
                                onClick = { showTargetPicker = true }
                            ) {
                                Text(selectedTargetSource?.title ?: "Select target source")
                                Spacer(Modifier.width(4.dp))
                                Icon(Icons.Rounded.ArrowDropDown, null)
                            }
                            DropdownMenu(
                                expanded = showTargetPicker,
                                onDismissRequest = { showTargetPicker = false },
                                modifier = Modifier.width(300.dp).heightIn(max = 320.dp)
                            ) {
                                Box(modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) {
                                    OutlinedTextField(
                                        value = targetSearch,
                                        onValueChange = { targetSearch = it },
                                        placeholder = { Text("Filter source...") },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }
                                val picks = candidateSources.filter {
                                    it.name != selectedOldSourceName &&
                                        (targetSearch.isBlank() || it.title.contains(targetSearch, ignoreCase = true))
                                }.take(35)
                                picks.forEach { src ->
                                    DropdownMenuItem(
                                        text = { Text("${src.title} (${src.locale.uppercase()})") },
                                        onClick = {
                                            selectedTargetSource = src
                                            showTargetPicker = false
                                        }
                                    )
                                }
                            }
                        }

                        Spacer(Modifier.weight(1f))

                        Button(
                            enabled = !isMatching && !isMigrating && sourceEntries.isNotEmpty() && selectedTargetSource != null,
                            onClick = {
                                val tgt = selectedTargetSource ?: return@Button
                                scope.launch {
                                    isMatching = true
                                    matchProgress = 0
                                    statusBanner = null
                                    val sem = Semaphore(3)
                                    coroutineScope {
                                        sourceEntries.map { entry ->
                                            async {
                                                sem.withPermit {
                                                    val found = runCatching {
                                                        service.searchManga(
                                                            source = tgt,
                                                            query = entry.title,
                                                            hideNsfw = appSettings.hideNsfw,
                                                            offset = 0
                                                        )
                                                    }.getOrDefault(emptyList())
                                                    val targetNorm = norm(entry.title)
                                                    val best = found.firstOrNull { norm(it.title) == targetNorm }
                                                        ?: found.firstOrNull {
                                                            val fn = norm(it.title)
                                                            fn.isNotEmpty() && targetNorm.isNotEmpty() &&
                                                                (fn.contains(targetNorm) || targetNorm.contains(fn))
                                                        }
                                                        ?: found.firstOrNull()
                                                    matches[entry.id] = best?.let { it to tgt }
                                                    checkedIds[entry.id] = (best != null)
                                                    matchProgress++
                                                }
                                            }
                                        }.awaitAll()
                                    }
                                    val hitCount = matches.values.count { it != null }
                                    statusBanner = "Matched $hitCount of ${sourceEntries.size} series on ${tgt.title}."
                                    isMatching = false
                                }
                            }
                        ) {
                            Text(if (isMatching) "Searching ($matchProgress/${sourceEntries.size})..." else "Find Matches (${sourceEntries.size})")
                        }
                    }

                    statusBanner?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                    }

                    LazyColumn(modifier = Modifier.weight(1f, fill = false).heightIn(max = 260.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(sourceEntries, key = { it.id }) { entry ->
                            val match = matches[entry.id]
                            val checked = checkedIds[entry.id] == true && match != null
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Checkbox(
                                        checked = checked,
                                        enabled = match != null && !isMigrating,
                                        onCheckedChange = { checkedIds[entry.id] = it }
                                    )
                                    AsyncImage(
                                        model = match?.first?.coverUrl ?: entry.coverUrl,
                                        contentDescription = entry.title,
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier.size(34.dp, 48.dp).clip(RoundedCornerShape(4.dp))
                                    )
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(entry.title, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        val detail = when {
                                            match != null -> "→ ${match.first.title} (${match.second.title})"
                                            entry.id in matches -> "No match found on ${selectedTargetSource?.title}"
                                            else -> "Pending search"
                                        }
                                        Text(
                                            detail,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = if (match != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            val readyCount = sourceEntries.count { checkedIds[it.id] == true && matches[it.id] != null }
            Button(
                enabled = readyCount > 0 && !isMigrating && !isMatching,
                onClick = {
                    isMigrating = true
                    var migrated = 0
                    sourceEntries.forEach { entry ->
                        val pair = matches[entry.id]
                        if (checkedIds[entry.id] == true && pair != null) {
                            userStore.migrateMangaSource(entry.id, pair.first, pair.second)
                            migrated++
                        }
                    }
                    onDataChanged()
                    refreshTick++
                    isMigrating = false
                    statusBanner = "Migrated $migrated series cleanly (history, bookmarks, categories & reader prefs preserved)."
                }
            ) {
                Text(if (isMigrating) "Migrating..." else "Migrate Selected ($readyCount)")
            }
        },
        dismissButton = {
            TextButton(enabled = !isMigrating, onClick = onDismiss) { Text("Close") }
        }
    )
}
