package com.margacis2.kotatsu.android.feature.downloads

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.margacis2.kotatsu.android.core.common.AndroidTransferDirection
import com.margacis2.kotatsu.android.core.common.FormatUtils
import com.margacis2.kotatsu.android.core.database.KotatsuAndroidDatabase
import com.margacis2.kotatsu.android.core.design.*
import com.margacis2.kotatsu.android.core.downloads.DownloadRepository
import com.margacis2.kotatsu.android.core.sync.TransferManager
import kotlinx.coroutines.launch

private enum class DownloadFilterState(val label: String) {
    ALL("All"),
    ACTIVE("Active"),
    PAUSED("Paused"),
    FAILED("Failed"),
    COMPLETED("Done")
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun DownloadsScreen(
    db: KotatsuAndroidDatabase,
    downloadRepo: DownloadRepository,
    transferManager: TransferManager,
    onBack: (() -> Unit)? = null
) {
    val scope = rememberCoroutineScope()
    val downloadTasks by db.downloadTasks.collectAsState()
    val transfers by db.transfers.collectAsState()

    var selectedTab by remember { mutableIntStateOf(0) } // 0 = Chapter Downloads, 1 = PC Transfers
    var statusMsg by remember { mutableStateOf<String?>(null) }
    var searchQuery by remember { mutableStateOf("") }
    var stateFilter by remember { mutableStateOf(DownloadFilterState.ALL) }
    var selectedTaskIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var showDeleteAllConfirm by remember { mutableStateOf(false) }

    val completedCounts = remember(downloadTasks, transfers) {
        downloadTasks.count { it.state == "COMPLETED" } + transfers.count { it.state == "COMPLETED" }
    }
    var storageStats by remember {
        mutableStateOf(
            com.margacis2.kotatsu.android.core.downloads.StorageStats(
                downloadedBytes = 0L,
                cacheBytes = 0L,
                colorizationBytes = 0L,
                aiModelsBytes = 0L,
                freeDeviceBytes = 0L
            )
        )
    }
    LaunchedEffect(completedCounts, downloadTasks.size, transfers.size) {
        kotlinx.coroutines.delay(250)
        storageStats = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            downloadRepo.computeStorageStats()
        }
    }

    val filteredTasks = remember(downloadTasks, searchQuery, stateFilter) {
        val q = searchQuery.trim()
        downloadTasks.filter { t ->
            val qOk = q.isBlank() ||
                t.mangaTitle.contains(q, ignoreCase = true) ||
                t.chapterTitle.contains(q, ignoreCase = true)
            val sOk = when (stateFilter) {
                DownloadFilterState.ALL -> true
                DownloadFilterState.ACTIVE -> t.state in setOf("QUEUED", "DOWNLOADING")
                DownloadFilterState.PAUSED -> t.state == "PAUSED"
                DownloadFilterState.FAILED -> t.state in setOf("FAILED", "CANCELLED")
                DownloadFilterState.COMPLETED -> t.state == "COMPLETED"
            }
            qOk && sOk
        }
    }

    LaunchedEffect(downloadTasks) {
        val existingIds = downloadTasks.map { it.taskId }.toSet()
        selectedTaskIds = selectedTaskIds.intersect(existingIds)
    }

    val importPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris: List<Uri> ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        scope.launch {
            var count = 0
            uris.forEach { uri ->
                transferManager.api.importLocalCbzFromUri(uri).onSuccess { count++ }
            }
            statusMsg = "Imported $count comic archive(s) to Offline Library."
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    if (selectedTab == 0 && selectedTaskIds.isNotEmpty()) {
                        Text("${selectedTaskIds.size} selected", maxLines = 1)
                    } else {
                        Text("Downloads & Queue", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                },
                navigationIcon = {
                    if (selectedTab == 0 && selectedTaskIds.isNotEmpty()) {
                        IconButton(onClick = { selectedTaskIds = emptySet() }) {
                            Icon(AppIcons.Close, "Cancel Selection")
                        }
                    } else if (onBack != null) {
                        IconButton(onClick = onBack) { Icon(AppIcons.ArrowBack, "Back") }
                    }
                },
                actions = {
                    if (selectedTab == 0 && selectedTaskIds.isNotEmpty()) {
                        TextButton(onClick = {
                            selectedTaskIds = filteredTasks.map { it.taskId }.toSet()
                        }) { Text("All") }
                        TextButton(onClick = {
                            downloadRepo.pauseDownloads(selectedTaskIds)
                            statusMsg = "Paused ${selectedTaskIds.size} selected task(s)."
                            selectedTaskIds = emptySet()
                        }) { Text("Pause") }
                        TextButton(onClick = {
                            downloadRepo.resumeDownloads(selectedTaskIds)
                            statusMsg = "Resumed ${selectedTaskIds.size} selected task(s)."
                            selectedTaskIds = emptySet()
                        }) { Text("Resume") }
                        IconButton(onClick = {
                            val count = selectedTaskIds.size
                            downloadRepo.deleteTasks(selectedTaskIds)
                            selectedTaskIds = emptySet()
                            statusMsg = "Deleted $count selected download(s)."
                        }) {
                            Icon(AppIcons.Delete, "Delete Selected", tint = MaterialTheme.colorScheme.error)
                        }
                    } else {
                        if (selectedTab == 0 && filteredTasks.isNotEmpty()) {
                            TextButton(onClick = {
                                selectedTaskIds = filteredTasks.map { it.taskId }.toSet()
                            }) { Text("Select") }
                        }
                        TextButton(onClick = { importPicker.launch(arrayOf("*/*")) }) {
                            Icon(AppIcons.Folder, null, Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Import")
                        }
                        if (selectedTab == 0 && downloadTasks.isNotEmpty()) {
                            TextButton(onClick = { showDeleteAllConfirm = true }) {
                                Text("Clear", color = MaterialTheme.colorScheme.error)
                            }
                        } else if (selectedTab == 1 && transfers.isNotEmpty()) {
                            TextButton(onClick = { db.clearFinishedTransfers() }) {
                                Text("Clear")
                            }
                        }
                    }
                }
            )
        }
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            EditorialCard(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
                Column(modifier = Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("Offline Library: ${FormatUtils.formatSizeBytes(storageStats.downloadedBytes)}", style = MaterialTheme.typography.labelLarge)
                            Text(
                                "Free: ${FormatUtils.formatSizeBytes(storageStats.freeDeviceBytes)} • AI Cache: ${FormatUtils.formatSizeBytes(storageStats.colorizationBytes)}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (selectedTab == 0 && downloadTasks.isNotEmpty()) {
                            Row {
                                TextButton(onClick = { downloadRepo.pauseAll() }) { Text("Pause All") }
                                TextButton(onClick = { downloadRepo.resumeAll() }) { Text("Resume") }
                            }
                        }
                    }
                    if (selectedTab == 0) {
                        val failedCount = downloadTasks.count { it.state == "FAILED" }
                        val doneCount = downloadTasks.count { it.state in setOf("COMPLETED", "CANCELLED") }
                        if (failedCount > 0 || doneCount > 0) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (failedCount > 0) {
                                    OutlinedButton(onClick = {
                                        val c = downloadRepo.retryAllFailed()
                                        statusMsg = "Re-queued $c failed/cancelled task(s) (1-by-1 safe rate)."
                                    }) { Text("Retry Failed ($failedCount)") }
                                }
                                if (doneCount > 0) {
                                    OutlinedButton(onClick = { downloadRepo.clearCompletedAndCancelled() }) {
                                        Text("Clear Done ($doneCount)")
                                    }
                                }
                            }
                        }
                    }
                }
            }

            TabRow(selectedTabIndex = selectedTab) {
                Tab(
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    text = { Text("Chapters (${downloadTasks.size})") }
                )
                Tab(
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    text = { Text("PC Transfers (${transfers.size})") }
                )
            }

            if (statusMsg != null) {
                EditorialCard(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
                    Row(
                        modifier = Modifier.padding(10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(statusMsg.orEmpty(), style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                        TextButton(onClick = { statusMsg = null }) { Text("OK") }
                    }
                }
            }

            if (selectedTab == 0) {
                if (downloadTasks.isNotEmpty()) {
                    OutlinedTextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        placeholder = { Text("Filter queue by manga or chapter...") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)
                    )
                    LazyRow(
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 2.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        items(DownloadFilterState.entries) { fs ->
                            val cnt = when (fs) {
                                DownloadFilterState.ALL -> downloadTasks.size
                                DownloadFilterState.ACTIVE -> downloadTasks.count { it.state in setOf("QUEUED", "DOWNLOADING") }
                                DownloadFilterState.PAUSED -> downloadTasks.count { it.state == "PAUSED" }
                                DownloadFilterState.FAILED -> downloadTasks.count { it.state in setOf("FAILED", "CANCELLED") }
                                DownloadFilterState.COMPLETED -> downloadTasks.count { it.state == "COMPLETED" }
                            }
                            FilterChip(
                                selected = stateFilter == fs,
                                onClick = { stateFilter = fs },
                                label = { Text("${fs.label} ($cnt)") }
                            )
                        }
                    }
                }

                if (filteredTasks.isEmpty()) {
                    Box(Modifier.fillMaxSize().padding(16.dp), contentAlignment = Alignment.Center) {
                        StatePlaceholderCard(
                            title = if (downloadTasks.isEmpty()) "No Chapter Downloads" else "No Matching Queue Items",
                            subtitle = if (downloadTasks.isEmpty()) {
                                "Download chapters cleanly one-by-one from any manga page, or import local CBZ/CBR/CB7/CBT/PDF files."
                            } else {
                                "Try switching queue state filter or clearing your search query."
                            },
                            actionLabel = if (downloadTasks.isEmpty()) "Import Archive" else "Reset Filters",
                            onAction = {
                                if (downloadTasks.isEmpty()) importPicker.launch(arrayOf("*/*"))
                                else { searchQuery = ""; stateFilter = DownloadFilterState.ALL }
                            }
                        )
                    }
                } else {
                    LazyVerticalGrid(
                        columns = GridCells.Adaptive(320.dp),
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(16.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        gridItems(filteredTasks, key = { it.taskId }) { task ->
                            val isSelected = task.taskId in selectedTaskIds
                            EditorialCard {
                                Column(
                                    Modifier
                                        .fillMaxWidth()
                                        .combinedClickable(
                                            onClick = {
                                                if (selectedTaskIds.isNotEmpty()) {
                                                    selectedTaskIds = if (isSelected) selectedTaskIds - task.taskId else selectedTaskIds + task.taskId
                                                }
                                            },
                                            onLongClick = {
                                                selectedTaskIds = if (isSelected) selectedTaskIds - task.taskId else selectedTaskIds + task.taskId
                                            }
                                        )
                                        .padding(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        if (selectedTaskIds.isNotEmpty()) {
                                            Checkbox(
                                                checked = isSelected,
                                                onCheckedChange = {
                                                    selectedTaskIds = if (isSelected) selectedTaskIds - task.taskId else selectedTaskIds + task.taskId
                                                }
                                            )
                                        }
                                        Column(Modifier.weight(1f)) {
                                            Text(task.mangaTitle, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            Text(
                                                "${task.chapterTitle} • ${task.completedPages}/${task.totalPages} pages",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                        Text(
                                            task.state,
                                            style = MaterialTheme.typography.labelMedium,
                                            fontWeight = FontWeight.Bold,
                                            color = when (task.state) {
                                                "COMPLETED" -> MaterialTheme.colorScheme.secondary
                                                "FAILED" -> MaterialTheme.colorScheme.error
                                                else -> MaterialTheme.colorScheme.primary
                                            }
                                        )
                                    }
                                    if (task.state in setOf("DOWNLOADING", "QUEUED", "PAUSED")) {
                                        LinearProgressIndicator(progress = { task.progress }, modifier = Modifier.fillMaxWidth())
                                    }
                                    if (!task.errorMessage.isNullOrBlank()) {
                                        Text(task.errorMessage.orEmpty(), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                                    }
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        when (task.state) {
                                            "DOWNLOADING", "QUEUED" -> {
                                                OutlinedButton(onClick = { downloadRepo.pauseDownload(task.taskId) }) { Text("Pause") }
                                                TextButton(onClick = { downloadRepo.cancelDownload(task.taskId) }) { Text("Cancel") }
                                                TextButton(onClick = { downloadRepo.deleteTasks(setOf(task.taskId)) }) {
                                                    Text("Delete", color = MaterialTheme.colorScheme.error)
                                                }
                                            }
                                            "PAUSED", "FAILED" -> {
                                                Button(onClick = { downloadRepo.resumeDownload(task.taskId) }) { Text("Resume") }
                                                TextButton(onClick = { downloadRepo.deleteTasks(setOf(task.taskId)) }) {
                                                    Text("Delete", color = MaterialTheme.colorScheme.error)
                                                }
                                            }
                                            else -> {
                                                TextButton(onClick = { downloadRepo.deleteTasks(setOf(task.taskId)) }) { Text("Remove") }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            } else {
                if (transfers.isEmpty()) {
                    Box(Modifier.fillMaxSize().padding(16.dp), contentAlignment = Alignment.Center) {
                        StatePlaceholderCard(
                            title = "No PC Transfers",
                            subtitle = "Pair your Windows PC in Devices to send or receive CBZ chapters over Wi-Fi."
                        )
                    }
                } else {
                    LazyVerticalGrid(
                        columns = GridCells.Adaptive(320.dp),
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(16.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        gridItems(transfers, key = { it.transferId }) { tr ->
                            EditorialCard {
                                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(Modifier.weight(1f)) {
                                            Text(
                                                "${if (tr.direction == AndroidTransferDirection.FROM_PC) "PC → Phone" else "Phone → PC"}: ${tr.mangaTitle}",
                                                style = MaterialTheme.typography.titleSmall,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            Text(
                                                "${tr.chapterTitle} • ${FormatUtils.formatSizeBytes(tr.transferredBytes)} / ${FormatUtils.formatSizeBytes(tr.totalBytes)}",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                        Text(tr.state, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                                    }
                                    if (tr.state in setOf("TRANSFERRING", "QUEUED", "PAUSED")) {
                                        LinearProgressIndicator(progress = { tr.progress }, modifier = Modifier.fillMaxWidth())
                                    }
                                    if (tr.state == "DUPLICATE_PROMPT") {
                                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            OutlinedButton(onClick = { transferManager.resolveDuplicateAndContinue(tr.transferId, replace = false) }) { Text("Skip Duplicate") }
                                            Button(onClick = { transferManager.resolveDuplicateAndContinue(tr.transferId, replace = true) }) { Text("Replace") }
                                        }
                                    } else {
                                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            if (tr.state in setOf("TRANSFERRING", "QUEUED")) {
                                                OutlinedButton(onClick = { transferManager.pauseTransfer(tr.transferId) }) { Text("Pause") }
                                                TextButton(onClick = { transferManager.cancelTransfer(tr.transferId) }) { Text("Cancel") }
                                            } else if (tr.state in setOf("PAUSED", "FAILED")) {
                                                Button(onClick = { transferManager.resumeTransfer(tr.transferId) }) { Text("Resume") }
                                                TextButton(onClick = { transferManager.cancelTransfer(tr.transferId) }) { Text("Cancel") }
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

    if (showDeleteAllConfirm) {
        AlertDialog(
            onDismissRequest = { showDeleteAllConfirm = false },
            title = { Text("Manage Download Queue") },
            text = { Text("Clear only finished/cancelled tasks, or delete all ${downloadTasks.size} queued/paused/failed download tasks? Already downloaded offline CBZ files remain safe in your library.") },
            confirmButton = {
                Button(onClick = {
                    downloadRepo.deleteAllTasks()
                    showDeleteAllConfirm = false
                    statusMsg = "Deleted all download queue tasks."
                }) { Text("Delete All") }
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    TextButton(onClick = {
                        downloadRepo.clearCompletedAndCancelled()
                        showDeleteAllConfirm = false
                        statusMsg = "Cleared completed/cancelled items."
                    }) { Text("Clear Done Only") }
                    TextButton(onClick = { showDeleteAllConfirm = false }) { Text("Cancel") }
                }
            }
        )
    }
}
