package com.kishore.kotatsu.android.feature.devices

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.kishore.kotatsu.android.core.common.AndroidThemeMode
import com.kishore.kotatsu.android.core.common.FormatUtils
import com.kishore.kotatsu.android.core.database.KotatsuAndroidDatabase
import com.kishore.kotatsu.android.core.design.*
import com.kishore.kotatsu.android.core.sync.CompanionConnectionState
import com.kishore.kotatsu.android.core.sync.TransferManager
import com.kishore.kotatsu.companion.core.CompanionDiscoveryBeacon
import com.kishore.kotatsu.companion.core.CompanionPairingPayload
import com.kishore.kotatsu.companion.core.CompanionReleaseLinks
import com.kishore.kotatsu.companion.core.DEFAULT_COMPANION_HTTPS_PORT
import com.kishore.kotatsu.companion.core.QrPayloadValidation
import com.kishore.kotatsu.companion.core.ReleaseDownloadLinks
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DevicesScreen(
    db: KotatsuAndroidDatabase,
    transferManager: TransferManager,
    pendingScannedQrUri: String? = null,
    onConsumeScannedQrUri: () -> Unit = {},
    onOpenQrScanner: () -> Unit,
    onBack: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val pcs by db.pairedPcs.collectAsState()
    val conflicts by db.conflicts.collectAsState()
    val settings by db.settings.collectAsState()
    val connState by transferManager.api.connectionState.collectAsState()

    var manualCode by remember { mutableStateOf("") }
    var manualHost by remember { mutableStateOf("") }
    var manualPort by remember { mutableStateOf(DEFAULT_COMPANION_HTTPS_PORT.toString()) }
    var busy by remember { mutableStateOf(false) }
    var statusText by remember { mutableStateOf<String?>(null) }
    var beacons by remember { mutableStateOf<List<CompanionDiscoveryBeacon>>(emptyList()) }

    var verifyPayloadDialog by remember { mutableStateOf<CompanionPairingPayload?>(null) }
    var multipleQrChoices by remember { mutableStateOf<List<String>?>(null) }
    var releaseLinks by remember { mutableStateOf<ReleaseDownloadLinks?>(null) }

    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            CompanionReleaseLinks.fetchLatestGithubReleaseLinksSync().onSuccess { releaseLinks = it }
        }
    }

    fun handleIncomingQrRaw(rawQr: String) {
        when (val validation = CompanionPairingPayload.parseQrWithDiagnostics(rawQr)) {
            is QrPayloadValidation.Invalid -> {
                statusText = validation.reason
            }
            is QrPayloadValidation.Valid -> {
                verifyPayloadDialog = validation.payload
            }
        }
    }

    LaunchedEffect(pendingScannedQrUri) {
        val raw = pendingScannedQrUri ?: return@LaunchedEffect
        onConsumeScannedQrUri()
        handleIncomingQrRaw(raw)
    }

    fun handleQrImageSelection(uri: Uri) {
        scope.launch {
            busy = true
            statusText = "Decoding QR code from image on device..."
            when (val outcome = QrCodeDecoder.decodeFromImageUri(context, uri)) {
                is QrImageScanOutcome.Single -> handleIncomingQrRaw(outcome.rawText)
                is QrImageScanOutcome.Multiple -> multipleQrChoices = outcome.candidates
                is QrImageScanOutcome.Failed -> statusText = outcome.message
            }
            busy = false
        }
    }

    val imageDocPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri -> if (uri != null) handleQrImageSelection(uri) }

    val imageMediaPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri -> if (uri != null) handleQrImageSelection(uri) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Desktop Companion Sync") },
                navigationIcon = {
                    if (onBack != null) {
                        IconButton(onClick = onBack) { Icon(AppIcons.ArrowBack, "Back") }
                    }
                }
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding).imePadding(),
            contentPadding = PaddingValues(start = 16.dp, top = 16.dp, end = 16.dp, bottom = 36.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (connState !is CompanionConnectionState.Idle || statusText != null) {
                item {
                    val isErrorState = connState is CompanionConnectionState.AuthFailed ||
                        connState is CompanionConnectionState.PcUnavailable ||
                        connState is CompanionConnectionState.ConnectionLost
                    EditorialCard {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            if (connState !is CompanionConnectionState.Idle) {
                                Text(
                                    connState.displayLabel,
                                    style = MaterialTheme.typography.labelLarge,
                                    color = if (isErrorState) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
                                )
                            }
                            if (statusText != null) {
                                Text(statusText.orEmpty(), style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            }

            item {
                EditorialCard {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Pair with Kotatsu-Redo Windows", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "Scan the camera QR, upload a QR screenshot from this device, or enter the 8-character pairing code over Wi-Fi / hotspot.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        @OptIn(ExperimentalLayoutApi::class)
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Button(enabled = !busy, onClick = onOpenQrScanner) {
                                Icon(AppIcons.QrCodeScanner, null, Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Scan QR (Camera)", maxLines = 1, softWrap = false)
                            }
                            OutlinedButton(
                                enabled = !busy,
                                onClick = {
                                    runCatching {
                                        imageMediaPicker.launch(
                                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                                        )
                                    }.onFailure {
                                        imageDocPicker.launch(arrayOf("image/png", "image/jpeg", "image/webp"))
                                    }
                                }
                            ) {
                                Icon(AppIcons.Folder, null, Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Scan QR from Image", maxLines = 1, softWrap = false)
                            }
                            OutlinedButton(
                                enabled = !busy,
                                onClick = {
                                    scope.launch {
                                        busy = true
                                        transferManager.api.clearErrorConnectionState()
                                        beacons = transferManager.api.discoverLanPcs()
                                        statusText = if (beacons.isEmpty()) {
                                            "No UDP beacon found. Enter the PC's LAN IP manually or pick a saved QR screenshot."
                                        } else {
                                            "Discovered ${beacons.size} Windows PC(s) on LAN."
                                        }
                                        busy = false
                                    }
                                }
                            ) {
                                Text("Discover LAN", maxLines = 1, softWrap = false)
                            }
                        }

                        if (beacons.isNotEmpty()) {
                            beacons.forEach { b ->
                                Surface(
                                    onClick = {
                                        manualHost = b.host
                                        manualPort = b.port.toString()
                                    },
                                    color = MaterialTheme.colorScheme.secondaryContainer,
                                    shape = MaterialTheme.shapes.small
                                ) {
                                    Text(
                                        "Tap to fill: ${b.pcName} • ${b.host}:${b.port}",
                                        modifier = Modifier.fillMaxWidth().padding(10.dp),
                                        style = MaterialTheme.typography.labelLarge
                                    )
                                }
                            }
                        }

                        OutlinedTextField(
                            value = manualCode,
                            onValueChange = { manualCode = it.uppercase().take(12) },
                            label = { Text("Pairing Code (e.g. ABCD-EFGH)") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                value = manualHost,
                                onValueChange = { manualHost = it },
                                label = { Text("PC IP (optional fallback)") },
                                singleLine = true,
                                modifier = Modifier.weight(1.4f)
                            )
                            OutlinedTextField(
                                value = manualPort,
                                onValueChange = { manualPort = it },
                                label = { Text("Port") },
                                singleLine = true,
                                modifier = Modifier.weight(0.8f)
                            )
                        }
                        Button(
                            enabled = !busy && manualCode.isNotBlank(),
                            onClick = {
                                scope.launch {
                                    busy = true
                                    statusText = null
                                    transferManager.api.pairWithManualCode(
                                        pairingCode = manualCode,
                                        hostHint = manualHost,
                                        portHint = manualPort.toIntOrNull() ?: DEFAULT_COMPANION_HTTPS_PORT
                                    ).onSuccess { pc ->
                                        statusText = "Paired securely with ${pc.pcName} (${pc.primaryHost}:${pc.port})!"
                                        manualCode = ""
                                    }.onFailure { err ->
                                        statusText = "Pairing failed: ${err.message}"
                                    }
                                    busy = false
                                }
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(if (busy) "Connecting..." else "Pair with Code")
                        }
                    }
                }
            }

            if (pcs.isNotEmpty()) {
                item { Text("Paired & Recent PCs (${pcs.size})", style = MaterialTheme.typography.titleMedium) }
                items(pcs, key = { it.pcId }) { pc ->
                    EditorialCard {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(pc.pcName, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                                    Text(
                                        "${pc.primaryHost}:${pc.port} • Last seen ${FormatUtils.formatTimestamp(pc.lastSeenAt)}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    Text(
                                        "Cert Pin: ${pc.certFingerprint.take(16)}...",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontFamily = FontFamily.Monospace,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                TextButton(onClick = { db.removePairedPc(pc.pcId) }) {
                                    Text("Unpair", color = MaterialTheme.colorScheme.error)
                                }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(
                                    enabled = !busy,
                                    onClick = {
                                        scope.launch {
                                            busy = true
                                            transferManager.api.syncProgressWithPc(pc)
                                                .onSuccess { resp -> statusText = "Synced ${resp.mergedRecords.size} reading record(s)." }
                                                .onFailure { err -> statusText = "Sync error: ${err.message}" }
                                            transferManager.pollPendingFromPc(pc)
                                            busy = false
                                        }
                                    },
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Icon(AppIcons.Sync, null, Modifier.size(16.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Sync Now", maxLines = 1, softWrap = false)
                                }
                                OutlinedButton(
                                    enabled = !busy,
                                    onClick = {
                                        scope.launch {
                                            busy = true
                                            transferManager.api.fetchStatus(pc)
                                                .onSuccess { st -> statusText = "${st.pcName}: ${st.downloadedMangaCount} offline, ${st.pendingOutgoingCount} outgoing" }
                                                .onFailure { err -> statusText = "Offline: ${err.message}" }
                                            busy = false
                                        }
                                    }
                                ) { Text("Reconnect") }
                            }
                        }
                    }
                }

                item {
                    EditorialCard {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("Windows Theme Synchronization", style = MaterialTheme.typography.titleMedium)
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                Text("Follow Windows Desktop Theme", modifier = Modifier.weight(1f))
                                Switch(
                                    checked = settings.followWindowsTheme,
                                    onCheckedChange = { enabled ->
                                        val nextMode = if (enabled) AndroidThemeMode.WINDOWS_SYNCED.name else AndroidThemeMode.DARK.name
                                        db.updateSettings(settings.copy(followWindowsTheme = enabled, themeModeName = nextMode))
                                        if (enabled) {
                                            pcs.firstOrNull { it.isActive }?.let { active ->
                                                scope.launch {
                                                    transferManager.api.fetchWindowsTheme(active)
                                                        .onSuccess { statusText = "Applied Windows theme (${it.themeMode})." }
                                                        .onFailure { statusText = "Theme sync error: ${it.message}" }
                                                }
                                            }
                                        }
                                    }
                                )
                            }
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                Text("Sync Windows Accent Color", modifier = Modifier.weight(1f))
                                Switch(
                                    checked = settings.syncWindowsAccent,
                                    onCheckedChange = { db.updateSettings(settings.copy(syncWindowsAccent = it)) }
                                )
                            }
                            OutlinedButton(
                                enabled = !busy && pcs.any { it.isActive },
                                onClick = {
                                    val pc = pcs.firstOrNull { it.isActive } ?: return@OutlinedButton
                                    scope.launch {
                                        busy = true
                                        transferManager.api.fetchWindowsTheme(pc)
                                            .onSuccess { dto -> statusText = "Pulled Windows theme: ${dto.themeMode}" }
                                            .onFailure { err -> statusText = "Theme fetch failed: ${err.message}" }
                                        busy = false
                                    }
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("Pull Windows Theme Now")
                            }
                        }
                    }
                }
            }

            val unresolvedConflicts = conflicts.filter { !it.resolved }
            if (unresolvedConflicts.isNotEmpty()) {
                item { Text("Sync Conflicts (${unresolvedConflicts.size})", style = MaterialTheme.typography.titleMedium) }
                items(unresolvedConflicts, key = { it.conflictId }) { conflict ->
                    EditorialCard {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(conflict.mangaTitle, style = MaterialTheme.typography.titleSmall)
                            Text(
                                "Phone: Ch.${conflict.localRecord.chapterNumber} p.${conflict.localRecord.pageIndex + 1} • PC: Ch.${conflict.remoteRecord.chapterNumber} p.${conflict.remoteRecord.pageIndex + 1}",
                                style = MaterialTheme.typography.bodySmall
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(onClick = { db.resolveConflict(conflict.conflictId, useRemote = false) }) { Text("Keep Phone") }
                                Button(onClick = { db.resolveConflict(conflict.conflictId, useRemote = true) }) { Text("Keep PC") }
                            }
                        }
                    }
                }
            }

            item {
                EditorialCard {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Download Windows Desktop App", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "Need Kotatsu-Redo (Fork) on your Windows 10/11 PC? Grab the matching desktop installer or portable ZIP:",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = {
                                    val url = releaseLinks?.msiUrl ?: CompanionReleaseLinks.RELEASES_LATEST_URL
                                    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                                },
                                modifier = Modifier.weight(1f)
                            ) { Text("Windows MSI", maxLines = 1) }
                            OutlinedButton(
                                onClick = {
                                    val url = releaseLinks?.portableZipUrl ?: CompanionReleaseLinks.RELEASES_LATEST_URL
                                    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                                },
                                modifier = Modifier.weight(1f)
                            ) { Text("Portable ZIP", maxLines = 1) }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = {
                                    val url = releaseLinks?.apkUrl ?: CompanionReleaseLinks.RELEASES_LATEST_URL
                                    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                                },
                                modifier = Modifier.weight(1f)
                            ) { Text("Android APK", maxLines = 1) }
                            OutlinedButton(
                                onClick = {
                                    runCatching {
                                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(CompanionReleaseLinks.RELEASES_LATEST_URL)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                    }
                                },
                                modifier = Modifier.weight(1f)
                            ) { Text("Releases", maxLines = 1) }
                        }
                    }
                }
            }
        }
    }

    if (multipleQrChoices != null) {
        val list = multipleQrChoices!!
        AlertDialog(
            onDismissRequest = { multipleQrChoices = null },
            title = { Text("Multiple QR Codes Found") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Pick the Kotatsu Windows pairing QR code:")
                    list.forEach { raw ->
                        OutlinedButton(
                            onClick = {
                                multipleQrChoices = null
                                handleIncomingQrRaw(raw)
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) { Text(raw.take(64)) }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { multipleQrChoices = null }) { Text("Cancel") }
            }
        )
    }

    if (verifyPayloadDialog != null) {
        val p = verifyPayloadDialog!!
        val remSec = ((p.expiresAt - System.currentTimeMillis()) / 1000L).coerceAtLeast(0L)
        AlertDialog(
            onDismissRequest = { verifyPayloadDialog = null },
            title = { Text("Verify Windows PC Pairing") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("PC Name: ${p.pcName}", fontWeight = FontWeight.SemiBold)
                    Text("Protocol: v${p.version} • Port: ${p.port}", style = MaterialTheme.typography.bodySmall)
                    Text("Hosts: ${p.hosts.joinToString(", ")}", style = MaterialTheme.typography.bodySmall)
                    Text("Code: ${p.code} (${remSec}s left)", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                    Text(
                        "TLS SHA-256: ${p.fingerprint.take(16)}...${p.fingerprint.takeLast(8)}",
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            },
            confirmButton = {
                Button(onClick = {
                    val payloadToPair = p
                    verifyPayloadDialog = null
                    scope.launch {
                        busy = true
                        transferManager.api.pairWithPayload(payloadToPair)
                            .onSuccess { pc ->
                                statusText = "Paired securely with ${pc.pcName} (${pc.primaryHost}:${pc.port})!"
                            }
                            .onFailure { err ->
                                statusText = "Pairing failed: ${err.message}"
                            }
                        busy = false
                    }
                }) {
                    Text("Connect & Pair")
                }
            },
            dismissButton = {
                TextButton(onClick = { verifyPayloadDialog = null }) { Text("Cancel") }
            }
        )
    }
}
