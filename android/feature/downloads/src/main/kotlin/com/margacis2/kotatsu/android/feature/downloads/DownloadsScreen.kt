package com.margacis2.kotatsu.android.feature.downloads

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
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

@OptIn(ExperimentalMaterial3Api::class)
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
    val storageStats = remember(downloadTasks, transfers) { downloadRepo.computeStorageStats() }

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
                title = { Text("Downloads & Transfers") },
                navigationIcon = {
                    if (onBack != null) {
                        IconButton(onClick = onBack) { Icon(AppIcons.ArrowBack, "Back") }
                    }
                },
                actions = {
                    TextButton(onClick = { importPicker.launch(arrayOf("*/*")) }) {
                        Icon(AppIcons.Folder, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Import")
                    }
                    TextButton(onClick = {
                        if (selectedTab == 0) downloadRepo.clearCompletedAndCancelled()
                        else db.clearFinishedTransfers()
                    }) {
                        Text("Clear")
                    }
                }
            )
        }
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            EditorialCard(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column {
                        Text("Offline Library: ${FormatUtils.formatSizeBytes(storageStats.downloadedBytes)}", style = MaterialTheme.typography.labelLarge)
                        Text(
                            "Free Space: ${FormatUtils.formatSizeBytes(storageStats.freeDeviceBytes)} • Cache: ${FormatUtils.formatSizeBytes(storageStats.cacheBytes)}",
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
                EditorialCard(modifier = Modifier.fillMaxWidth().padding(12.dp)) {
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
                if (downloadTasks.isEmpty()) {
                    Box(Modifier.fillMaxSize().padding(16.dp), contentAlignment = Alignment.Center) {
                        StatePlaceholderCard(
                            title = "No Chapter Downloads",
                            subtitle = "Download chapters from any manga page for offline reading, or import local CBZ/CBR/CB7/CBT/PDF files.",
                            actionLabel = "Import Archive",
                            onAction = { importPicker.launch(arrayOf("*/*")) }
                        )
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        items(downloadTasks, key = { it.taskId }) { task ->
                            EditorialCard {
                                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(Modifier.weight(1f)) {
                                            Text(task.mangaTitle, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            Text("${task.chapterTitle} • ${task.completedPages}/${task.totalPages} pages", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
                                            }
                                            "PAUSED", "FAILED" -> {
                                                Button(onClick = { downloadRepo.resumeDownload(task.taskId) }) { Text("Resume") }
                                                TextButton(onClick = { downloadRepo.deleteTasks(setOf(task.taskId)) }) { Text("Delete") }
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
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        items(transfers, key = { it.transferId }) { tr ->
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
}
