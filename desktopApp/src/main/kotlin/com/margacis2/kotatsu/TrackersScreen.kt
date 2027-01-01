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
import kotlinx.coroutines.launch

@Composable
internal fun TrackersScreen(
    userStore: UserDataStore,
    favoritesList: List<SavedManga>,
    historyList: List<ReadingHistoryEntry>,
    appSettings: AppSettings,
    onSettingsChanged: (AppSettings) -> Unit,
    onOpenSavedManga: (SavedManga) -> Unit,
    onOpenTrackerSettings: () -> Unit,
    lanSyncServer: LocalLanSyncServer? = null
) {
    val scope = rememberCoroutineScope()
    var bindingsMap by remember { mutableStateOf(userStore.getAllTrackedBindings()) }
    var syncStatusMessage by remember { mutableStateOf<String?>(null) }
    var syncErrorMessage by remember { mutableStateOf<String?>(null) }
    var isSyncing by remember { mutableStateOf(false) }
    var showSyncTargetPrompt by remember { mutableStateOf(false) }
    val pairedDevices = remember(appSettings) { userStore.getPairedDevices().filter { !it.isRevoked } }
    val peerName = pairedDevices.firstOrNull()?.deviceName ?: "Paired Mobile"

    val favById = remember(favoritesList) { favoritesList.associateBy { it.id } }
    val histById = remember(historyList) { historyList.associateBy { it.manga.id } }

    val trackedEntries = remember(bindingsMap, favById, histById) {
        bindingsMap.entries.mapNotNull { (mangaId, bindings) ->
            if (bindings.isEmpty()) return@mapNotNull null
            val manga = favById[mangaId] ?: histById[mangaId]?.manga ?: return@mapNotNull null
            Triple(manga, histById[mangaId], bindings)
        }
    }

    fun runAllSyncNow() {
        scope.launch {
            isSyncing = true
            syncStatusMessage = null
            syncErrorMessage = null
            var successCount = 0
            val errors = mutableListOf<String>()
            trackedEntries.forEach { (manga, hist, bindings) ->
                val chNum = hist?.lastChapterNumber?.toInt() ?: 0
                bindings.forEach { binding ->
                    val hasToken = when (binding.trackerId) {
                        "ANILIST" -> appSettings.anilistAccessToken.isNotBlank()
                        "MANGABAKA" -> appSettings.mangabakaAccessToken.isNotBlank()
                        "MAL" -> appSettings.malAccessToken.isNotBlank()
                        "KITSU" -> appSettings.kitsuAccessToken.isNotBlank()
                        "MANGAUPDATES" -> appSettings.mangaUpdatesSessionToken.isNotBlank()
                        "SHIKIMORI" -> appSettings.shikimoriAccessToken.isNotBlank()
                        else -> false
                    }
                    if (!hasToken) {
                        errors.add("${manga.title} (${binding.trackerId}): Not logged in")
                    } else {
                        TrackerSyncService.updateProgress(
                            binding = binding,
                            chapterNumber = maxOf(chNum, binding.lastSyncedChapter),
                            appSettings = appSettings,
                            onSaveSettings = onSettingsChanged
                        ).onSuccess { updatedBinding ->
                            userStore.saveTrackedBinding(manga.id, updatedBinding)
                            successCount++
                        }.onFailure { err ->
                            errors.add("${manga.title} (${binding.trackerId}): ${err.message}")
                        }
                    }
                }
            }
            if (appSettings.kotatsuSyncEnabled && appSettings.kotatsuSyncToken.isNotBlank() && appSettings.syncTargetMode != "LOCAL_ONLY") {
                KotatsuSyncClient.syncAll(appSettings, userStore, onSettingsChanged).onSuccess { sum ->
                    syncStatusMessage = "Synced $successCount tracker(s) + Kotatsu Cloud (${sum.favoritesSynced} favs, ${sum.historySynced} history)."
                }.onFailure { err ->
                    errors.add("Kotatsu Sync: ${err.message}")
                }
            }
            bindingsMap = userStore.getAllTrackedBindings()
            if (errors.isNotEmpty()) {
                syncErrorMessage = "Synced $successCount item(s), ${errors.size} failed: ${errors.first()}"
            } else if (syncStatusMessage == null) {
                syncStatusMessage = "Successfully synced $successCount tracker binding(s)."
            }
            isSyncing = false
        }
    }

    Column(modifier = Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 16.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text("Trackers & Sync", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
                Text(
                    "Manage AniList, MangaBaka, and Kotatsu Sync connections",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onOpenTrackerSettings, shape = RoundedCornerShape(8.dp)) {
                    Icon(Icons.Rounded.Settings, null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Configure Accounts")
                }
                Button(
                    enabled = !isSyncing && (trackedEntries.isNotEmpty() || (appSettings.kotatsuSyncEnabled && appSettings.kotatsuSyncToken.isNotBlank())),
                    onClick = {
                        when (appSettings.syncTargetMode) {
                            "LOCAL_ONLY" -> {
                                syncStatusMessage = "Saved on ${appSettings.companionDeviceName.ifBlank { "this PC" }} only (Sync Target: Local Only)."
                            }
                            "PEER_DEVICE" -> runAllSyncNow()
                            else -> showSyncTargetPrompt = true
                        }
                    },
                    shape = RoundedCornerShape(8.dp)
                ) {
                    if (isSyncing) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onPrimary)
                        Spacer(Modifier.width(6.dp))
                        Text("Syncing...")
                    } else {
                        Icon(Icons.Rounded.Sync, null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Sync All Now")
                    }
                }
            }
        }

        Spacer(Modifier.height(14.dp))

        // Account status cards (Row 1 + Row 2)
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            TrackerAccountCard(
                name = "AniList",
                connected = appSettings.anilistAccessToken.isNotBlank(),
                detail = if (appSettings.anilistAccessToken.isNotBlank()) "Connected" else "Not connected",
                modifier = Modifier.weight(1f),
                onClick = onOpenTrackerSettings
            )
            TrackerAccountCard(
                name = "MangaBaka",
                connected = appSettings.mangabakaAccessToken.isNotBlank(),
                detail = if (appSettings.mangabakaAccessToken.isNotBlank()) "Connected" else "Not connected",
                modifier = Modifier.weight(1f),
                onClick = onOpenTrackerSettings
            )
            TrackerAccountCard(
                name = "Kotatsu Sync",
                connected = appSettings.kotatsuSyncEnabled && appSettings.kotatsuSyncToken.isNotBlank(),
                detail = if (appSettings.kotatsuSyncEnabled && appSettings.kotatsuSyncToken.isNotBlank()) appSettings.kotatsuSyncEmail.ifBlank { "Enabled" } else "Disabled",
                modifier = Modifier.weight(1f),
                onClick = onOpenTrackerSettings
            )
        }
        Spacer(Modifier.height(8.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            TrackerAccountCard(
                name = "MyAnimeList",
                connected = appSettings.malAccessToken.isNotBlank(),
                detail = if (appSettings.malAccessToken.isNotBlank()) appSettings.malUsername.ifBlank { "Connected" } else "Not connected",
                modifier = Modifier.weight(1f),
                onClick = onOpenTrackerSettings
            )
            TrackerAccountCard(
                name = "Kitsu",
                connected = appSettings.kitsuAccessToken.isNotBlank(),
                detail = if (appSettings.kitsuAccessToken.isNotBlank()) appSettings.kitsuUsername.ifBlank { "Connected" } else "Not connected",
                modifier = Modifier.weight(1f),
                onClick = onOpenTrackerSettings
            )
            TrackerAccountCard(
                name = "MangaUpdates",
                connected = appSettings.mangaUpdatesSessionToken.isNotBlank(),
                detail = if (appSettings.mangaUpdatesSessionToken.isNotBlank()) appSettings.mangaUpdatesUsername.ifBlank { "Connected" } else "Not connected",
                modifier = Modifier.weight(1f),
                onClick = onOpenTrackerSettings
            )
            TrackerAccountCard(
                name = "Shikimori",
                connected = appSettings.shikimoriAccessToken.isNotBlank(),
                detail = if (appSettings.shikimoriAccessToken.isNotBlank()) appSettings.shikimoriUsername.ifBlank { "Connected" } else "Not connected",
                modifier = Modifier.weight(1f),
                onClick = onOpenTrackerSettings
            )
        }

        syncStatusMessage?.let {
            Spacer(Modifier.height(10.dp))
            Surface(color = MaterialTheme.colorScheme.primaryContainer, shape = RoundedCornerShape(8.dp)) {
                Text(it, color = MaterialTheme.colorScheme.onPrimaryContainer, modifier = Modifier.fillMaxWidth().padding(12.dp), style = MaterialTheme.typography.bodySmall)
            }
        }
        syncErrorMessage?.let {
            Spacer(Modifier.height(10.dp))
            Surface(color = MaterialTheme.colorScheme.errorContainer, shape = RoundedCornerShape(8.dp)) {
                Text(it, color = MaterialTheme.colorScheme.onErrorContainer, modifier = Modifier.fillMaxWidth().padding(12.dp), style = MaterialTheme.typography.bodySmall)
            }
        }

        Spacer(Modifier.height(10.dp))
        Surface(
            shape = RoundedCornerShape(8.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Sync Target:", style = MaterialTheme.typography.labelLarge)
                listOf(
                    "ASK" to "Ask Each Time",
                    "PEER_DEVICE" to "Sync to $peerName & Cloud",
                    "LOCAL_ONLY" to "This PC Only"
                ).forEach { (k, lbl) ->
                    FilterChip(
                        selected = appSettings.syncTargetMode == k,
                        onClick = { onSettingsChanged(appSettings.copy(syncTargetMode = k)) },
                        label = { Text(lbl) }
                    )
                }
                Spacer(Modifier.weight(1f))
                Text("Auto-Sync", style = MaterialTheme.typography.labelMedium)
                Switch(
                    checked = appSettings.autoSyncPairedDevice,
                    onCheckedChange = { onSettingsChanged(appSettings.copy(autoSyncPairedDevice = it)) }
                )
            }
        }

        lanSyncServer?.let { srv ->
            val lanStatus by srv.status.collectAsState()
            Spacer(Modifier.height(12.dp))
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Icon(
                        Icons.Rounded.Wifi,
                        null,
                        tint = if (lanStatus.isRunning) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("Local Wi-Fi Sync Bridge (LAN)", fontWeight = FontWeight.SemiBold)
                        if (lanStatus.isRunning) {
                            Text(
                                "Listening on ${lanStatus.endpointUrl} • Token: ${lanStatus.pairingToken.take(12)}...",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                            Text(
                                "Pairing URI: ${lanStatus.pairingUri}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        } else {
                            Text(
                                lanStatus.lastError ?: "Stopped • Start to sync directly with Kotatsu Android on the same Wi-Fi",
                                style = MaterialTheme.typography.bodySmall,
                                color = if (lanStatus.lastError != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    if (lanStatus.isRunning) {
                        OutlinedButton(onClick = { srv.regenerateToken() }, shape = RoundedCornerShape(8.dp)) {
                            Text("New Token")
                        }
                        Button(onClick = { srv.stop() }, shape = RoundedCornerShape(8.dp)) {
                            Text("Stop")
                        }
                    } else {
                        Button(onClick = { srv.start(bindLan = true) }, shape = RoundedCornerShape(8.dp)) {
                            Text("Start LAN Sync")
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(14.dp))
        Text("Linked Series (${trackedEntries.size})", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(8.dp))

        if (trackedEntries.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    "No series linked to trackers yet. Open any manga details page to link AniList, MangaBaka, MAL, Kitsu, or MangaUpdates.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(trackedEntries, key = { it.first.id }) { (manga, hist, bindings) ->
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { onOpenSavedManga(manga) },
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                    ) {
                        Row(
                            modifier = Modifier.padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            AsyncImage(
                                model = manga.coverUrl,
                                contentDescription = manga.title,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.size(46.dp, 64.dp).clip(RoundedCornerShape(6.dp))
                            )
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(manga.title, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                bindings.forEach { b ->
                                    Text(
                                        "${b.trackerId}: ${b.remoteTitle} • Ch. ${b.lastSyncedChapter}${b.totalRemoteChapters?.let { "/$it" } ?: ""} (${b.status})",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                            if (hist != null) {
                                Text("Local: Ch. ${hist.lastChapterNumber.toInt()}", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                            }
                        }
                    }
                }
            }
        }
    }

    if (showSyncTargetPrompt) {
        var rememberTarget by remember { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { showSyncTargetPrompt = false },
            title = { Text("Choose Sync Target") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Sync your trackers, cloud account & encrypted bundle with \"$peerName\" / Cloud, or save changes on \"${appSettings.companionDeviceName.ifBlank { "this PC" }}\" only?")
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = rememberTarget, onCheckedChange = { rememberTarget = it })
                        Text("Remember choice in Settings", style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = {
                Button(onClick = {
                    if (rememberTarget) onSettingsChanged(appSettings.copy(syncTargetMode = "PEER_DEVICE"))
                    showSyncTargetPrompt = false
                    runAllSyncNow()
                }) { Text("Sync to $peerName & Cloud") }
            },
            dismissButton = {
                TextButton(onClick = {
                    if (rememberTarget) onSettingsChanged(appSettings.copy(syncTargetMode = "LOCAL_ONLY"))
                    showSyncTargetPrompt = false
                    syncStatusMessage = "Saved on ${appSettings.companionDeviceName.ifBlank { "this PC" }} only."
                }) { Text("Save on PC Only") }
            }
        )
    }
}

@Composable
private fun TrackerAccountCard(
    name: String,
    connected: Boolean,
    detail: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Surface(
        modifier = modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onClick),
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(
            1.dp,
            if (connected) MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)
            else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
        )
    ) {
        Row(
            modifier = Modifier.padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Icon(
                imageVector = if (connected) Icons.Rounded.CheckCircle else Icons.Rounded.RadioButtonUnchecked,
                contentDescription = null,
                tint = if (connected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
            )
            Column {
                Text(name, fontWeight = FontWeight.SemiBold)
                Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}
