package com.kishore.kotatsu.companion.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.kishore.kotatsu.companion.ai.AndroidColorizationManager
import com.kishore.kotatsu.companion.core.CompanionDiscoveryBeacon
import com.kishore.kotatsu.companion.core.DEFAULT_COMPANION_HTTPS_PORT
import com.kishore.kotatsu.companion.data.*
import com.kishore.kotatsu.companion.network.CompanionApiClient
import com.kishore.kotatsu.companion.network.TransferManager
import kotlinx.coroutines.launch
import java.io.File

@Composable
fun ConnectAndSettingsScreen(
    db: CompanionDatabase,
    api: CompanionApiClient,
    transferManager: TransferManager,
    colorManager: AndroidColorizationManager,
    onLaunchQrScanner: () -> Unit
) {
    val settings by db.settings.collectAsState()
    val pcs by db.pairedPcs.collectAsState()
    val conflicts by db.conflicts.collectAsState()
    val mangaList by db.mangaList.collectAsState()

    val scope = rememberCoroutineScope()
    val uriHandler = LocalUriHandler.current

    var subTab by remember { mutableIntStateOf(0) } // 0 = Connect & Sync, 1 = Settings & About

    var manualHost by remember { mutableStateOf("") }
    var manualPort by remember { mutableStateOf(DEFAULT_COMPANION_HTTPS_PORT.toString()) }
    var manualCode by remember { mutableStateOf("") }
    var pairingBusy by remember { mutableStateOf(false) }
    var statusText by remember { mutableStateOf<String?>(null) }
    var isErrorStatus by remember { mutableStateOf(false) }
    var discoveredPcs by remember { mutableStateOf<List<CompanionDiscoveryBeacon>>(emptyList()) }
    var discovering by remember { mutableStateOf(false) }
    var showAboutLicenses by remember { mutableStateOf(false) }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = subTab == 0,
                    onClick = { subTab = 0 },
                    label = { Text("Device Connection & Sync") }
                )
                FilterChip(
                    selected = subTab == 1,
                    onClick = { subTab = 1 },
                    label = { Text("Settings & About") }
                )
            }
        }

        statusText?.let { msg ->
            item {
                Surface(
                    color = if (isErrorStatus) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.secondaryContainer,
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            msg,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (isErrorStatus) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = { statusText = null }) { Text("OK") }
                    }
                }
            }
        }

        if (subTab == 0) {
            // Pair Windows PC Card
            item {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                ) {
                    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text("Pair Windows PC", style = MaterialTheme.typography.titleLarge)
                        Text(
                            "Open the Devices tab inside Kotatsu-Redo (Fork) on Windows, then scan its QR code or enter the 8-character pairing code.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )

                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Button(onClick = onLaunchQrScanner, modifier = Modifier.weight(1f)) {
                                Icon(AppIcons.QrCodeScanner, null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Scan QR Code")
                            }
                            OutlinedButton(
                                enabled = !discovering,
                                onClick = {
                                    discovering = true
                                    scope.launch {
                                        discoveredPcs = api.discoverLanPcs()
                                        if (discoveredPcs.isEmpty()) {
                                            isErrorStatus = true
                                            statusText = "No PC found via UDP broadcast. On mobile hotspots, enter your PC's LAN IP directly below."
                                        } else {
                                            manualHost = discoveredPcs.first().host
                                            manualPort = discoveredPcs.first().port.toString()
                                            isErrorStatus = false
                                            statusText = "Found ${discoveredPcs.size} PC(s) on local Wi-Fi."
                                        }
                                        discovering = false
                                    }
                                }
                            ) {
                                Text(if (discovering) "Scanning..." else "Find PC")
                            }
                        }

                        if (discoveredPcs.isNotEmpty()) {
                            discoveredPcs.forEach { beacon ->
                                Surface(
                                    onClick = {
                                        manualHost = beacon.host
                                        manualPort = beacon.port.toString()
                                    },
                                    shape = RoundedCornerShape(10.dp),
                                    color = MaterialTheme.colorScheme.surfaceContainerHigh
                                ) {
                                    Row(Modifier.fillMaxWidth().padding(10.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                                        Column {
                                            Text(beacon.pcName, fontWeight = FontWeight.SemiBold)
                                            Text("${beacon.host}:${beacon.port} • TLS ${beacon.fingerprint.take(12)}...", style = MaterialTheme.typography.labelSmall)
                                        }
                                        Text("Use IP", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelMedium)
                                    }
                                }
                            }
                        }

                        HorizontalDivider()

                        Text("Manual Pairing Code & Fallback IP", fontWeight = FontWeight.SemiBold)
                        OutlinedTextField(
                            value = manualCode,
                            onValueChange = { manualCode = it.uppercase() },
                            label = { Text("8-Character Code (e.g. K4M9-7W2P)") },
                            singleLine = true,
                            textStyle = LocalTextStyle.current.copy(fontFamily = FontFamily.Monospace),
                            modifier = Modifier.fillMaxWidth()
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                value = manualHost,
                                onValueChange = { manualHost = it },
                                label = { Text("PC IP (optional on Wi-Fi)") },
                                placeholder = { Text("192.168.1.x") },
                                singleLine = true,
                                modifier = Modifier.weight(1.4f)
                            )
                            OutlinedTextField(
                                value = manualPort,
                                onValueChange = { manualPort = it.filter { c -> c.isDigit() } },
                                label = { Text("Port") },
                                singleLine = true,
                                modifier = Modifier.weight(0.7f)
                            )
                        }
                        Button(
                            enabled = manualCode.isNotBlank() && !pairingBusy,
                            onClick = {
                                pairingBusy = true
                                scope.launch {
                                    val port = manualPort.toIntOrNull() ?: DEFAULT_COMPANION_HTTPS_PORT
                                    val fpHint = discoveredPcs.firstOrNull { it.host == manualHost.trim() }?.fingerprint.orEmpty()
                                    api.pairWithManualCode(manualHost, port, manualCode, fpHint)
                                        .onSuccess { paired ->
                                            isErrorStatus = false
                                            statusText = "Paired securely with ${paired.pcName}!"
                                            manualCode = ""
                                            api.syncProgressWithPc(paired)
                                            transferManager.pollPendingFromPc(paired)
                                        }
                                        .onFailure { err ->
                                            isErrorStatus = true
                                            statusText = err.message ?: "Pairing failed"
                                        }
                                    pairingBusy = false
                                }
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(if (pairingBusy) "Pairing over Pinned TLS..." else "Connect & Pair")
                        }
                    }
                }
            }

            // Paired PCs List
            item {
                Text("Paired Computers (${pcs.size})", style = MaterialTheme.typography.titleMedium)
            }
            if (pcs.isEmpty()) {
                item {
                    Text("No paired PCs yet.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            } else {
                items(pcs, key = { it.pcId }) { pc ->
                    Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surfaceContainerLow) {
                        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(pc.pcName, fontWeight = FontWeight.Bold)
                                    Text("https://${pc.primaryHost}:${pc.port} • TLS ${pc.certFingerprint.take(14)}...", style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace)
                                }
                                IconButton(onClick = { db.removePairedPc(pc.pcId) }) {
                                    Icon(AppIcons.Delete, contentDescription = "Disconnect PC", tint = MaterialTheme.colorScheme.error)
                                }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = {
                                    scope.launch {
                                        api.fetchStatus(pc)
                                            .onSuccess { st ->
                                                isErrorStatus = false
                                                statusText = "${st.pcName} online • ${st.downloadedMangaCount} downloaded, ${st.pendingOutgoingCount} pending"
                                                transferManager.pollPendingFromPc(pc)
                                            }
                                            .onFailure { err ->
                                                isErrorStatus = true
                                                statusText = err.message ?: "PC unreachable"
                                            }
                                    }
                                }) {
                                    Text("Check & Pull")
                                }
                                OutlinedButton(onClick = {
                                    scope.launch {
                                        api.syncProgressWithPc(pc)
                                            .onSuccess { r ->
                                                isErrorStatus = false
                                                statusText = "Synced ${r.mergedRecords.size} manga position(s)!"
                                            }
                                            .onFailure { err ->
                                                isErrorStatus = true
                                                statusText = err.message ?: "Sync failed"
                                            }
                                    }
                                }) {
                                    Text("Sync Progress")
                                }
                            }
                        }
                    }
                }
            }

            // Reading Sync Conflicts
            if (conflicts.isNotEmpty()) {
                item {
                    Text("Sync Conflicts (${conflicts.size})", style = MaterialTheme.typography.titleMedium)
                }
                items(conflicts, key = { it.conflictId }) { c ->
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary)
                    ) {
                        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(c.mangaTitle, fontWeight = FontWeight.Bold)
                            Text("Android: Ch. ${c.localRecord.chapterNumber} Page ${c.localRecord.pageIndex + 1}", style = MaterialTheme.typography.bodySmall)
                            Text("${c.remoteRecord.deviceName.ifBlank { "Windows PC" }}: Ch. ${c.remoteRecord.chapterNumber} Page ${c.remoteRecord.pageIndex + 1}", style = MaterialTheme.typography.bodySmall)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(onClick = { db.resolveConflict(c.conflictId, useRemote = false) }) {
                                    Text("Keep Android")
                                }
                                Button(onClick = { db.resolveConflict(c.conflictId, useRemote = true) }) {
                                    Text("Use PC Position")
                                }
                            }
                        }
                    }
                }
            }
        } else {
            // Settings & About SubTab
            item {
                Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainerLow) {
                    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Appearance & Motion", fontWeight = FontWeight.Bold)
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            items(AndroidThemeMode.entries) { mode ->
                                FilterChip(
                                    selected = settings.themeMode == mode,
                                    onClick = { db.updateSettings(settings.copy(themeModeName = mode.name)) },
                                    label = { Text(mode.label) }
                                )
                            }
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("Reduced Motion", fontWeight = FontWeight.Medium)
                                Text("Disable UI transitions across screens", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Switch(
                                checked = settings.reducedMotion,
                                onCheckedChange = { db.updateSettings(settings.copy(reducedMotion = it)) }
                            )
                        }
                    }
                }
            }

            item {
                Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainerLow) {
                    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Reader Defaults", fontWeight = FontWeight.Bold)
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            items(AndroidReaderMode.entries) { m ->
                                FilterChip(
                                    selected = settings.defaultReaderMode == m.name,
                                    onClick = { db.updateSettings(settings.copy(defaultReaderMode = m.name)) },
                                    label = { Text(m.label) }
                                )
                            }
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("Tap Edge Navigation", fontWeight = FontWeight.Medium)
                                Text("Tap left/right zones to turn pages", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Switch(
                                checked = settings.tapNavigationEnabled,
                                onCheckedChange = { db.updateSettings(settings.copy(tapNavigationEnabled = it)) }
                            )
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("Volume Key Navigation", fontWeight = FontWeight.Medium)
                                Text("Use Volume Up/Down to flip pages", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Switch(
                                checked = settings.volumeKeyNavigation,
                                onCheckedChange = { db.updateSettings(settings.copy(volumeKeyNavigation = it)) }
                            )
                        }
                    }
                }
            }

            item {
                Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainerLow) {
                    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Sync, Network & Storage", fontWeight = FontWeight.Bold)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("Background Wi-Fi Sync", fontWeight = FontWeight.Medium)
                                Text("Sync progress & pull queued transfers automatically", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Switch(
                                checked = settings.autoSyncOnWifi,
                                onCheckedChange = { db.updateSettings(settings.copy(autoSyncOnWifi = it)) }
                            )
                        }
                        Text("Duplicate File Handling", style = MaterialTheme.typography.labelMedium)
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf("ASK" to "Ask", "REPLACE" to "Replace", "SKIP" to "Skip").forEach { (k, label) ->
                                FilterChip(
                                    selected = settings.duplicatePolicy == k,
                                    onClick = { db.updateSettings(settings.copy(duplicatePolicy = k)) },
                                    label = { Text(label) }
                                )
                            }
                        }

                        val cbzBytes = remember(mangaList.size) {
                            File(db.appFilesDir, "library_cbz").walkTopDown().filter { it.isFile }.sumOf { it.length() }
                        }
                        Text(
                            "CBZ Library: ${formatSizeBytes(cbzBytes)} • ONNX Models: ${formatSizeBytes(colorManager.totalModelsBytes())} • Colorized Cache: ${formatSizeBytes(colorManager.totalCacheBytes())}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        OutlinedButton(onClick = {
                            db.clearColorizationCacheFiles()
                            isErrorStatus = false
                            statusText = "Cleared colorized output cache."
                        }) {
                            Text("Clear Colorized Image Cache")
                        }
                    }
                }
            }

            item {
                Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainerLow) {
                    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Kotatsu-Redo (Fork) Android Companion", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        Text(
                            "Version 0.4.8-companion • Protocol v1 (Cert-Pinned TLS LAN Sync)\n" +
                                "Built as an offline-first Android companion for Kotatsu-Redo (Fork) on Windows, inspired by the open-source Kotatsu-Redo ecosystem.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            "Upstream Project: Kotatsu-Redo (GPL-3.0)",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.clickable { uriHandler.openUri("https://github.com/Kotatsu-Redo/Kotatsu-Redo") }
                        )
                        Text(
                            "Fork Repository: github.com/margacis2/Kotatsu-Desktop",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.clickable { uriHandler.openUri("https://github.com/margacis2/Kotatsu-Desktop") }
                        )
                        Text(
                            "Maintainer Profile: github.com/margacis2",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.clickable { uriHandler.openUri("https://github.com/margacis2") }
                        )
                        OutlinedButton(onClick = { showAboutLicenses = true }) {
                            Text("Third-Party Open-Source Licenses")
                        }
                    }
                }
            }
        }
    }

    if (showAboutLicenses) {
        AlertDialog(
            onDismissRequest = { showAboutLicenses = false },
            title = { Text("Open-Source Attribution") },
            text = {
                Text(
                    "• Kotatsu-Redo (GNU GPL v3.0) — Original Android project inspiration & contributors\n" +
                        "• Kotlin & Coroutines / Serialization — Apache-2.0\n" +
                        "• AndroidX Jetpack Compose, CameraX & WorkManager — Apache-2.0\n" +
                        "• OkHttp & Coil 3 — Apache-2.0\n" +
                        "• ZXing Core — Apache-2.0\n" +
                        "• Microsoft ONNX Runtime Android — MIT\n" +
                        "• Open-Source ONNX Colorization Models — Per upstream model licenses",
                    style = MaterialTheme.typography.bodySmall
                )
            },
            confirmButton = { TextButton(onClick = { showAboutLicenses = false }) { Text("Close") } }
        )
    }
}
