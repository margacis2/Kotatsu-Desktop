package com.kishore.kotatsu.companion.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.kishore.kotatsu.companion.ai.AndroidColorizationManager
import com.kishore.kotatsu.companion.data.*
import com.kishore.kotatsu.companion.network.TransferManager
import com.kishore.kotatsu.companion.reader.AndroidCbzPageSource
import java.io.File

@Composable
fun AndroidMangaDetailsScreen(
    manga: AndroidMangaEntity,
    db: CompanionDatabase,
    transferManager: TransferManager,
    colorManager: AndroidColorizationManager,
    onOpenReader: (chapterIdx: Int, pageIndex: Int) -> Unit,
    onOpenColorizeChapter: (AndroidChapterEntity) -> Unit,
    onBack: () -> Unit
) {
    val settings by db.settings.collectAsState()
    val chaptersMap by db.chaptersByManga.collectAsState()
    val progressMap by db.progressBySeriesKey.collectAsState()
    val pcs by db.pairedPcs.collectAsState()
    val conflicts by db.conflicts.collectAsState()

    val chapters = chaptersMap[manga.mangaId].orEmpty()
    val progress = progressMap[manga.seriesKey] ?: progressMap.values.firstOrNull { it.mangaId == manga.mangaId }
    val activePc = pcs.firstOrNull { it.isActive }
    val seriesConflict = conflicts.firstOrNull { it.seriesKey == manga.seriesKey || it.localRecord.mangaId == manga.mangaId }
    val colorProg by colorManager.chapterProgress.collectAsState()

    var actionNotice by remember { mutableStateOf<String?>(null) }
    var dismissedRemoteOffer by remember(manga.mangaId) { mutableStateOf(false) }

    BackHandler(onBack = onBack)

    LazyColumn(
        modifier = Modifier.fillMaxSize().statusBarsPadding(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalIconButton(onClick = onBack) {
                    Icon(AppIcons.ArrowBack, contentDescription = "Back")
                }
                Text(manga.title, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                if (activePc != null && chapters.isNotEmpty()) {
                    FilledTonalButton(onClick = {
                        chapters.forEach { ch -> transferManager.sendChapterToPc(activePc, manga, ch) }
                        actionNotice = "Queued ${chapters.size} chapter(s) to send to ${activePc.pcName}."
                    }) {
                        Icon(AppIcons.Send, null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Send to PC")
                    }
                }
            }
        }

        actionNotice?.let { msg ->
            item {
                Surface(color = MaterialTheme.colorScheme.secondaryContainer, shape = RoundedCornerShape(10.dp)) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(msg, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                        TextButton(onClick = { actionNotice = null }) { Text("OK") }
                    }
                }
            }
        }

        // Cover & Summary Header
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
                MangaCoverArtwork(coverPath = manga.coverPath, title = manga.title, modifier = Modifier.width(114.dp).height(162.dp))
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(manga.title, style = MaterialTheme.typography.titleLarge, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    if (manga.authors.isNotEmpty()) {
                        Text(manga.authors.joinToString(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
                    }
                    Text("${chapters.size} local chapter(s) • ${manga.sourceName}", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)

                    if (chapters.isNotEmpty()) {
                        val resumeIdx = progress?.let { p ->
                            chapters.indexOfFirst { it.chapterId == p.chapterId }
                                .takeIf { it >= 0 }
                                ?: chapters.indexOfFirst { p.chapterNumber > 0f && it.number == p.chapterNumber }
                                    .takeIf { it >= 0 }
                        } ?: 0
                        val resumePage = progress?.pageIndex ?: 0
                        val resumeCh = chapters[resumeIdx]
                        Button(onClick = { onOpenReader(resumeIdx, resumePage) }) {
                            Icon(AppIcons.PlayArrow, null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(
                                if (progress != null) "Continue ${resumeCh.title}, P.${resumePage + 1}"
                                else "Start ${resumeCh.title}"
                            )
                        }
                    }
                }
            }
        }

        // Continue Reading Cross-Device Offer Banner
        if (!dismissedRemoteOffer && progress != null && progress.deviceId.isNotBlank() && progress.deviceId != settings.deviceId && chapters.isNotEmpty()) {
            val targetIdx = chapters.indexOfFirst { it.chapterId == progress.chapterId }
                .takeIf { it >= 0 }
                ?: chapters.indexOfFirst { progress.chapterNumber > 0f && it.number == progress.chapterNumber }
            if (targetIdx >= 0) {
                item {
                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer,
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.5f))
                    ) {
                        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                "Continue reading — ${progress.chapterTitle.ifBlank { "Ch. ${progress.chapterNumber}" }}, Page ${progress.pageIndex + 1}",
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                "Synced from ${progress.deviceName.ifBlank { "Windows PC" }}. Open at this exact position or choose another chapter below.",
                                style = MaterialTheme.typography.bodySmall
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = { onOpenReader(targetIdx, progress.pageIndex) }) {
                                    Text("Continue Page ${progress.pageIndex + 1}")
                                }
                                OutlinedButton(onClick = { dismissedRemoteOffer = true }) {
                                    Text("Use This Device")
                                }
                            }
                        }
                    }
                }
            }
        }

        // Offline Sync Conflict Card for this Manga
        if (seriesConflict != null) {
            item {
                Surface(color = MaterialTheme.colorScheme.secondaryContainer, shape = RoundedCornerShape(14.dp)) {
                    Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Reading Progress Conflict Detected", fontWeight = FontWeight.Bold)
                        Text("Android: Ch. ${seriesConflict.localRecord.chapterNumber} Page ${seriesConflict.localRecord.pageIndex + 1} | PC: Ch. ${seriesConflict.remoteRecord.chapterNumber} Page ${seriesConflict.remoteRecord.pageIndex + 1}", style = MaterialTheme.typography.bodySmall)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { db.resolveConflict(seriesConflict.conflictId, useRemote = false) }) {
                                Text("Keep Local")
                            }
                            Button(onClick = { db.resolveConflict(seriesConflict.conflictId, useRemote = true) }) {
                                Text("Use Synced Position")
                            }
                        }
                    }
                }
            }
        }

        item {
            Text("Chapters (${chapters.size})", style = MaterialTheme.typography.titleMedium)
        }

        items(chapters.indices.toList(), key = { chapters[it].chapterId }) { idx ->
            val ch = chapters[idx]
            val isCurrent = progress?.chapterId == ch.chapterId || (progress != null && progress.chapterNumber > 0f && progress.chapterNumber == ch.number)
            val isRead = progress?.readChapterKeys?.contains(ch.syncKey) == true
            val batchState = colorProg[ch.chapterId]

            Surface(
                shape = RoundedCornerShape(14.dp),
                color = if (isCurrent) MaterialTheme.colorScheme.surfaceContainerHigh else MaterialTheme.colorScheme.surfaceContainerLow,
                border = if (isCurrent) BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)) else null,
                modifier = Modifier.fillMaxWidth().clickable {
                    val startP = if (isCurrent) (progress?.pageIndex ?: 0) else 0
                    onOpenReader(idx, startP)
                }
            ) {
                Row(
                    modifier = Modifier.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            ch.title,
                            fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            listOfNotNull(
                                "${ch.pageCount} pages",
                                formatSizeBytes(ch.fileSizeBytes),
                                if (isCurrent) progress?.let { "Page ${it.pageIndex + 1}" } else null,
                                if (isRead && !isCurrent) "Read" else null
                            ).joinToString(" • "),
                            style = MaterialTheme.typography.labelSmall,
                            color = if (isCurrent) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        batchState?.takeIf { it.isRunning }?.let { st ->
                            Text("Colorizing ${st.completed}/${st.total}...", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.secondary)
                        }
                    }

                    IconButton(onClick = { onOpenColorizeChapter(ch) }) {
                        Icon(AppIcons.Palette, contentDescription = "AI Colorize chapter")
                    }
                    if (activePc != null) {
                        IconButton(onClick = {
                            transferManager.sendChapterToPc(activePc, manga, ch)
                            actionNotice = "Queued ${ch.title} to send to ${activePc.pcName}."
                        }) {
                            Icon(AppIcons.Send, contentDescription = "Send to PC")
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun TransfersScreen(
    db: CompanionDatabase,
    transferManager: TransferManager,
    onOpenConnect: () -> Unit
) {
    val transfers by db.transfers.collectAsState()
    val pcs by db.pairedPcs.collectAsState()
    val activePc = pcs.firstOrNull { it.isActive }

    val active = remember(transfers) {
        transfers.filter { it.state in setOf("QUEUED", "TRANSFERRING", "PAUSED", "DUPLICATE_PROMPT") }
    }
    val finished = remember(transfers) {
        transfers.filter { it.state !in setOf("QUEUED", "TRANSFERRING", "PAUSED", "DUPLICATE_PROMPT") }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Column {
                    Text("Transfers", style = MaterialTheme.typography.headlineMedium)
                    Text(
                        if (activePc != null) "Connected PC: ${activePc.pcName}" else "Not connected to PC",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (finished.isNotEmpty()) {
                    TextButton(onClick = { db.clearFinishedTransfers() }) { Text("Clear History") }
                }
            }
        }

        if (transfers.isEmpty()) {
            item {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow
                ) {
                    Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("No CBZ transfers yet", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "Send chapters from Windows or open Library -> Send to PC / PC Library to share CBZ files with SHA-256 verification and resume support.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (activePc == null) {
                            Button(onClick = onOpenConnect) { Text("Pair with Windows PC") }
                        }
                    }
                }
            }
        }

        if (active.isNotEmpty()) {
            item { Text("Active & Queue (${active.size})", style = MaterialTheme.typography.titleMedium) }
            items(active, key = { it.transferId }) { tr ->
                TransferItemCard(tr, transferManager)
            }
        }

        if (finished.isNotEmpty()) {
            item { Text("Completed & History (${finished.size})", style = MaterialTheme.typography.titleMedium) }
            items(finished, key = { it.transferId }) { tr ->
                TransferItemCard(tr, transferManager)
            }
        }
    }
}

@Composable
private fun TransferItemCard(
    tr: AndroidTransferEntity,
    transferManager: TransferManager
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = if (tr.state == "DUPLICATE_PROMPT") BorderStroke(1.dp, MaterialTheme.colorScheme.primary) else null
    ) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val dirText = if (tr.direction == AndroidTransferDirection.FROM_PC) "PC -> Android" else "Android -> PC"
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("$dirText • ${tr.mangaTitle}", fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(tr.chapterTitle, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.secondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Text(
                    text = if (tr.state == "TRANSFERRING") "${(tr.progress * 100).toInt()}%" else tr.state,
                    style = MaterialTheme.typography.labelMedium,
                    color = if (tr.state == "FAILED") MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
                )
            }

            val speedLabel = if (tr.speedBytesPerSec > 0L && tr.state == "TRANSFERRING") "${formatSizeBytes(tr.speedBytesPerSec)}/s" else ""
            val etaLabel = if (tr.etaSeconds >= 0L && tr.state == "TRANSFERRING") "ETA ${tr.etaSeconds}s" else ""
            val stats = listOf(
                "${formatSizeBytes(tr.transferredBytes)} / ${formatSizeBytes(tr.totalBytes)}",
                speedLabel,
                etaLabel
            ).filter { it.isNotBlank() }.joinToString(" • ")
            Text(stats, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

            tr.errorMessage?.let { err ->
                Text(err, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
            }

            if (tr.state in setOf("TRANSFERRING", "PAUSED", "QUEUED")) {
                LinearProgressIndicator(progress = { tr.progress }, modifier = Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(3.dp)))
            }

            when (tr.state) {
                "DUPLICATE_PROMPT" -> {
                    Text("A matching chapter already exists. Replace it or skip?", style = MaterialTheme.typography.bodySmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { transferManager.resolveDuplicateAndContinue(tr.transferId, replace = false) }) {
                            Text("Skip")
                        }
                        Button(onClick = { transferManager.resolveDuplicateAndContinue(tr.transferId, replace = true) }) {
                            Text("Replace")
                        }
                    }
                }
                "TRANSFERRING", "QUEUED" -> {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { transferManager.pauseTransfer(tr.transferId) }) {
                            Icon(AppIcons.Pause, null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Pause")
                        }
                        OutlinedButton(onClick = { transferManager.cancelTransfer(tr.transferId) }) {
                            Text("Cancel")
                        }
                    }
                }
                "PAUSED", "FAILED" -> {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { transferManager.resumeTransfer(tr.transferId) }) {
                            Icon(AppIcons.PlayArrow, null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(if (tr.state == "FAILED") "Retry" else "Resume")
                        }
                        OutlinedButton(onClick = { transferManager.cancelTransfer(tr.transferId) }) {
                            Text("Cancel")
                        }
                    }
                }
            }
        }
    }
}
