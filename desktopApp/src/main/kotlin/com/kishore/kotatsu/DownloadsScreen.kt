package com.kishore.kotatsu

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


@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun DownloadsScreen(
    downloadManager: ChapterDownloadManager,
    userStore: UserDataStore,
    appSettings: AppSettings = AppSettings(),
    companionServer: WindowsCompanionServer? = null,
    onOpenMangaById: (Long) -> Unit
) {
    val tasksMap by downloadManager.tasks.collectAsState()
    var refreshTick by remember { mutableStateOf(0) }

    val activeAndErroredTasks = remember(tasksMap) {
        tasksMap.values
            .filter { it.status != DownloadTaskStatus.COMPLETED }
            .sortedByDescending { it.updatedAt }
    }

    val completedDownloads = remember(tasksMap, refreshTick) {
        downloadManager.getAllDownloadedManga(userStore)
    }
    val storageBytes = remember(tasksMap, refreshTick) {
        downloadManager.calculateStorageUsageBytes()
    }
    val downloadHistory = remember(tasksMap, refreshTick) {
        userStore.getDownloadHistory()
    }
    var showHistory by remember { mutableStateOf(false) }
    var actionBanner by remember { mutableStateOf<String?>(null) }
    var sendToAndroidTarget by remember { mutableStateOf<Triple<Long, String, List<Long>>?>(null) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text("Downloads & Offline Library", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                val mb = storageBytes / (1024.0 * 1024.0)
                val rawDir = downloadManager.defaultDownloadsDir.absolutePath
                val homeDir = System.getProperty("user.home").orEmpty()
                val safeDirDisplay = if (homeDir.isNotBlank() && rawDir.startsWith(homeDir, ignoreCase = true)) {
                    val prefix = if (System.getProperty("os.name").orEmpty().contains("win", ignoreCase = true)) "%USERPROFILE%" else "~"
                    prefix + rawDir.substring(homeDir.length)
                } else {
                    rawDir
                }
                Text(
                    text = "${completedDownloads.size} offline series • ${"%.1f".format(mb)} MB used • $safeDirDisplay",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = {
                        val dialog = FileDialog(null as Frame?, "Import CBZ / ZIP Archive", FileDialog.LOAD)
                        dialog.setFilenameFilter { _, name ->
                            name.endsWith(".cbz", ignoreCase = true) || name.endsWith(".zip", ignoreCase = true)
                        }
                        dialog.isVisible = true
                        val dir = dialog.directory
                        val file = dialog.file
                        if (dir != null && file != null) {
                            downloadManager.importCbzArchive(File(dir, file), userStore)
                                .onSuccess { imported ->
                                    actionBanner = "Imported \"${imported.title}\" to offline library."
                                    refreshTick++
                                }
                                .onFailure { err ->
                                    actionBanner = "Import failed: ${err.message}"
                                }
                        }
                    },
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Icon(Icons.Rounded.Archive, null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Import CBZ/ZIP")
                }
                OutlinedButton(
                    onClick = {
                        val cleaned = downloadManager.verifyAndCleanCorruptedDownloads()
                        actionBanner = if (cleaned > 0) "Cleaned $cleaned incomplete/corrupted chapter(s)." else "All downloaded chapters verified healthy."
                        refreshTick++
                    },
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Icon(Icons.Rounded.Verified, null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Verify")
                }
                FilterChip(
                    selected = showHistory,
                    onClick = { showHistory = !showHistory },
                    label = { Text("History (${downloadHistory.size})") }
                )
            }
        }

        actionBanner?.let { msg ->
            Surface(color = MaterialTheme.colorScheme.secondaryContainer, shape = RoundedCornerShape(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(msg, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSecondaryContainer)
                    TextButton(onClick = { actionBanner = null }) { Text("Dismiss") }
                }
            }
        }

        if (showHistory) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("Download History", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                if (downloadHistory.isNotEmpty()) {
                    TextButton(onClick = { userStore.clearDownloadHistory(); refreshTick++ }) { Text("Clear History") }
                }
            }
            if (downloadHistory.isEmpty()) {
                Text("No download history yet.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                downloadHistory.take(20).forEach { entry ->
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(entry.mangaTitle, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    "${entry.chaptersCount} ch • ${"%.2f".format(entry.totalBytes / (1024.0 * 1024.0))} MB • ${entry.status}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (entry.status == "FAILED") MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }
        }

        // 1. In Progress & Recent Errors Section
        if (activeAndErroredTasks.isNotEmpty()) {
            Text(
                text = "In progress & Queue",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.secondary
            )

            activeAndErroredTasks.forEach { task ->
                val isError = task.status == DownloadTaskStatus.ERROR
                val isPaused = task.status == DownloadTaskStatus.PAUSED
                var showMenu by remember { mutableStateOf(false) }

                Box {
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .onPointerEvent(PointerEventType.Press) { event ->
                                if (event.buttons.isSecondaryPressed) {
                                    showMenu = true
                                }
                            }
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                MangaCoverImage(
                                    coverUrl = task.coverUrl,
                                    refererUrl = task.publicUrl,
                                    contentDescription = task.mangaTitle,
                                    modifier = Modifier.width(60.dp).height(85.dp)
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = task.mangaTitle,
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    when {
                                        isError -> {
                                            Text(
                                                text = "An error occurred",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.secondary
                                            )
                                            Text(
                                                text = task.errorMessage?.takeIf { it.isNotBlank() } ?: "Download failed (no details)",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.error,
                                                fontWeight = FontWeight.SemiBold
                                            )
                                        }
                                        isPaused -> {
                                            Text(
                                                text = "Paused • ${task.completedChapters}/${task.totalChaptersToDownload} chapters",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.secondary
                                            )
                                        }
                                        else -> {
                                            val speedKb = task.speedBytesPerSec / 1024.0
                                            val speedLabel = if (speedKb >= 1024.0) "${"%.1f".format(speedKb / 1024.0)} MB/s" else "${"%.0f".format(speedKb)} KB/s"
                                            val dlMb = task.bytesDownloaded / (1024.0 * 1024.0)
                                            Text(
                                                text = "Downloading ${task.currentChapterTitle} (${task.completedChapters}/${task.totalChaptersToDownload} ch) • ${"%.1f".format(dlMb)} MB • $speedLabel",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.secondary,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                    }
                                }

                                if (!isError) {
                                    Text(
                                        text = "${(task.overallProgress * 100).toInt()}%",
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                            }

                            if (!isError) {
                                LinearProgressIndicator(
                                    progress = { task.overallProgress },
                                    modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp))
                                )

                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                                ) {
                                    OutlinedButton(
                                        onClick = { downloadManager.togglePause(task.mangaId) },
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Text(if (isPaused) "Resume" else "Pause")
                                    }
                                    OutlinedButton(
                                        onClick = {
                                            downloadManager.cancelDownload(task.mangaId)
                                            refreshTick++
                                        },
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Text("Cancel")
                                    }
                                }
                            } else {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End)
                                ) {
                                    Button(onClick = { downloadManager.retryDownload(task.mangaId) }) {
                                        Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text("Retry")
                                    }
                                    OutlinedButton(
                                        onClick = {
                                            downloadManager.cancelDownload(task.mangaId)
                                            refreshTick++
                                        }
                                    ) {
                                        Text("Dismiss")
                                    }
                                }
                            }
                        }
                    }

                    // Right-Click Context Menu for Active / Errored Tasks
                    DropdownMenu(
                        expanded = showMenu,
                        onDismissRequest = { showMenu = false },
                        modifier = Modifier.width(220.dp)
                    ) {
                        if (isError) {
                            DropdownMenuItem(
                                leadingIcon = { Icon(Icons.Rounded.Refresh, contentDescription = null) },
                                text = { Text("Retry Download") },
                                onClick = {
                                    downloadManager.retryDownload(task.mangaId)
                                    showMenu = false
                                }
                            )
                        } else {
                            DropdownMenuItem(
                                leadingIcon = {
                                    Icon(
                                        if (isPaused) Icons.Rounded.PlayArrow else Icons.Rounded.Pause,
                                        contentDescription = null
                                    )
                                },
                                text = { Text(if (isPaused) "Resume Download" else "Pause Download") },
                                onClick = {
                                    downloadManager.togglePause(task.mangaId)
                                    showMenu = false
                                }
                            )
                        }
                        DropdownMenuItem(
                            leadingIcon = { Icon(Icons.AutoMirrored.Rounded.OpenInNew, contentDescription = null) },
                            text = { Text("Open Manga") },
                            onClick = {
                                showMenu = false
                                onOpenMangaById(task.mangaId)
                            }
                        )
                        HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                        DropdownMenuItem(
                            leadingIcon = {
                                Icon(
                                    Icons.Rounded.DeleteOutline,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.error
                                )
                            },
                            text = { Text("Cancel & Delete Files", color = MaterialTheme.colorScheme.error) },
                            onClick = {
                                downloadManager.deleteAllDownloadsForManga(task.mangaId)
                                refreshTick++
                                showMenu = false
                            }
                        )
                    }
                }
            }
        }
// 2. Completed Offline Library Section
        Text(
            text = "Downloaded Library",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.secondary
        )
        if (completedDownloads.isEmpty() && activeAndErroredTasks.isEmpty()) {
            Text(
                text = "No downloads yet. Open any manga and click the Download button to save chapters for offline reading!",
                style = MaterialTheme.typography.bodyMedium
            )
        } else {
            completedDownloads.forEach { summary ->
                var showMenu by remember { mutableStateOf(false) }
                Box {
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .onPointerEvent(PointerEventType.Press) { event ->
                                when {
                                    event.buttons.isSecondaryPressed -> showMenu = true
                                    event.buttons.isPrimaryPressed -> onOpenMangaById(summary.mangaId)
                                }
                            }
                    ) {
                        Row(
                            modifier = Modifier.padding(12.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            MangaCoverImage(
                                coverUrl = summary.coverUrl,
                                refererUrl = summary.publicUrl,
                                contentDescription = summary.mangaTitle,
                                modifier = Modifier.width(60.dp).height(85.dp)
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = summary.mangaTitle,
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold
                                )
                                Text(
                                    text = "Downloaded",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                Text(
                                    text = "${summary.downloadedChapterCount} chapter(s)",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.secondary
                                )
                            }
                            if (companionServer != null) {
                                IconButton(
                                    onClick = {
                                        val chIds = downloadManager.getCompanionCatalog(userStore)
                                            .find { it.mangaId == summary.mangaId }
                                            ?.chapters?.map { it.chapterId }.orEmpty()
                                        if (chIds.isNotEmpty()) {
                                            sendToAndroidTarget = Triple(summary.mangaId, summary.mangaTitle, chIds)
                                        }
                                    }
                                ) {
                                    Icon(
                                        Icons.Rounded.PhoneAndroid,
                                        contentDescription = "Send to Android",
                                        tint = MaterialTheme.colorScheme.primary
                                    )
                                }
                            }
                            IconButton(
                                onClick = {
                                    downloadManager.deleteAllDownloadsForManga(summary.mangaId)
                                    refreshTick++
                                }
                            ) {
                                Icon(
                                    Icons.Rounded.DeleteOutline,
                                    contentDescription = "Delete downloaded manga",
                                    tint = MaterialTheme.colorScheme.error
                                )
                            }
                        }
                    }
// Right-Click Context Menu for Completed Downloads
                    DropdownMenu(
                        expanded = showMenu,
                        onDismissRequest = { showMenu = false },
                        modifier = Modifier.width(230.dp)
                    ) {
                        DropdownMenuItem(
                            leadingIcon = { Icon(Icons.AutoMirrored.Rounded.OpenInNew, contentDescription = null) },
                            text = { Text("Open Manga") },
                            onClick = {
                                showMenu = false
                                onOpenMangaById(summary.mangaId)
                            }
                        )
                        DropdownMenuItem(
                            leadingIcon = { Icon(Icons.Rounded.FolderOpen, contentDescription = null) },
                            text = { Text("Open Folder") },
                            onClick = {
                                val folder = File(downloadManager.defaultDownloadsDir, summary.mangaId.toString())
                                if (folder.exists()) {
                                    openFolderCrossPlatform(folder)
                                }
                                showMenu = false
                            }
                        )
                        if (companionServer != null) {
                            DropdownMenuItem(
                                leadingIcon = { Icon(Icons.Rounded.PhoneAndroid, contentDescription = null) },
                                text = { Text("Send to Android") },
                                onClick = {
                                    showMenu = false
                                    val chIds = downloadManager.getCompanionCatalog(userStore)
                                        .find { it.mangaId == summary.mangaId }
                                        ?.chapters?.map { it.chapterId }.orEmpty()
                                    if (chIds.isNotEmpty()) {
                                        sendToAndroidTarget = Triple(summary.mangaId, summary.mangaTitle, chIds)
                                    }
                                }
                            )
                        }
                        DropdownMenuItem(
                            leadingIcon = { Icon(Icons.Rounded.Archive, contentDescription = null) },
                            text = { Text("Export as CBZ") },
                            onClick = {
                                showMenu = false
                                val targetDir = File(System.getProperty("user.home"), "Downloads").apply { mkdirs() }
                                downloadManager.exportMangaToCbz(summary.mangaId, summary.mangaTitle, targetDir)
                                    .onSuccess { out -> actionBanner = "Exported to ${out.absolutePath}" }
                                    .onFailure { err -> actionBanner = "Export failed: ${err.message}" }
                            }
                        )

                        HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                        DropdownMenuItem(
                            leadingIcon = {
                                Icon(
                                    Icons.Rounded.DeleteOutline,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.error
                                )
                            },
                            text = { Text("Delete Downloaded Manga", color = MaterialTheme.colorScheme.error) },
                            onClick = {
                                downloadManager.deleteAllDownloadsForManga(summary.mangaId)
                                refreshTick++
                                showMenu = false
                            }
                        )
                    }
                }
            }
        }
        val srv = companionServer
        val sendTarget = sendToAndroidTarget
        if (srv != null && sendTarget != null) {
            SendToAndroidDialog(
                mangaId = sendTarget.first,
                mangaTitle = sendTarget.second,
                chapterIds = sendTarget.third,
                companionServer = srv,
                duplicatePolicy = appSettings.companionDuplicatePolicy,
                onDismiss = { sendToAndroidTarget = null },
                onSent = { msg -> actionBanner = msg }
            )
        }
    }
}
