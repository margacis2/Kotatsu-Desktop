package com.margacis2.kotatsu.android.feature.devices

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.margacis2.kotatsu.android.core.common.AndroidPcAiOffloadMode
import com.margacis2.kotatsu.android.core.common.AndroidSyncTargetMode
import com.margacis2.kotatsu.android.core.common.AndroidThemeMode
import com.margacis2.kotatsu.android.core.common.FormatUtils
import com.margacis2.kotatsu.android.core.common.PairedPcEntity
import com.margacis2.kotatsu.android.core.database.KotatsuAndroidDatabase
import com.margacis2.kotatsu.android.core.design.*
import com.margacis2.kotatsu.android.core.sync.AndroidCloudSyncClient
import com.margacis2.kotatsu.android.core.sync.CompanionConnectionState
import com.margacis2.kotatsu.android.core.sync.TransferManager
import com.margacis2.kotatsu.companion.core.CompanionDiscoveryBeacon
import com.margacis2.kotatsu.companion.core.CompanionEncryptedBundleDto
import com.margacis2.kotatsu.companion.core.CompanionPairingPayload
import com.margacis2.kotatsu.companion.core.CompanionReleaseLinks
import com.margacis2.kotatsu.companion.core.DEFAULT_COMPANION_HTTPS_PORT
import com.margacis2.kotatsu.companion.core.PcAiCapabilitiesDto
import com.margacis2.kotatsu.companion.core.QrPayloadValidation
import com.margacis2.kotatsu.companion.core.ReleaseDownloadLinks
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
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
    val haptic = LocalHapticFeedback.current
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
    var syncPromptTargetPc by remember { mutableStateOf<PairedPcEntity?>(null) }
    var confirmUnpairPc by remember { mutableStateOf<PairedPcEntity?>(null) }
    var showAddPairingSection by remember(pcs.isEmpty()) { mutableStateOf(pcs.isEmpty()) }
    var showManualCodeFields by remember { mutableStateOf(false) }
    var showCloudSection by remember { mutableStateOf(false) }

    var pcAiStatusText by remember { mutableStateOf<String?>(null) }
    var livePcCap by remember { mutableStateOf<PcAiCapabilitiesDto?>(null) }
    LaunchedEffect(pcs) {
        val activePc = pcs.firstOrNull { it.isActive }
        if (activePc == null) {
            livePcCap = null
            return@LaunchedEffect
        }
        while (isActive) {
            if (!com.margacis2.kotatsu.android.core.common.AndroidHardwareDetector.isAppInBackground()) {
                transferManager.api.fetchPcAiCapabilities(activePc).onSuccess { cap ->
                    livePcCap = cap
                }
            }
            delay(4500)
        }
    }

    val cloudSyncClient = remember(db) { AndroidCloudSyncClient(db) }
    var cloudUrlDraft by remember(settings.cloudSyncServerUrl) { mutableStateOf(settings.cloudSyncServerUrl) }
    var cloudEmailDraft by remember(settings.cloudSyncEmail) { mutableStateOf(settings.cloudSyncEmail) }
    var cloudPasswordDraft by remember { mutableStateOf("") }
    var isCloudSignedIn by remember { mutableStateOf(cloudSyncClient.isSignedIn()) }
    var encryptedSharePassphrase by remember { mutableStateOf("") }
    var showEncryptedShareDialog by remember { mutableStateOf<String?>(null) }
    var pendingEncryptedImportBytes by remember { mutableStateOf<ByteArray?>(null) }
    val syncJson = remember { Json { ignoreUnknownKeys = true; encodeDefaults = true } }

    val exportEncryptedLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val pass = encryptedSharePassphrase.trim()
        if (pass.isBlank()) {
            statusText = "Enter an encryption passphrase first."
            return@rememberLauncherForActivityResult
        }
        scope.launch {
            withContext(Dispatchers.IO) {
                runCatching {
                    val bundle = db.exportEncryptedSyncBundle(pass, includeCloudAuth = settings.cloudSyncDeviceEncryptedShare)
                    val raw = syncJson.encodeToString(bundle).toByteArray(Charsets.UTF_8)
                    context.contentResolver.openOutputStream(uri)?.use { it.write(raw) }
                        ?: error("Unable to open output stream")
                }
            }.onSuccess {
                statusText = "Exported AES-256 encrypted sync file (.ktsync)."
            }.onFailure { err ->
                statusText = "Encrypted export failed: ${err.message}"
            }
        }
    }

    val importEncryptedLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val bytes = withContext(Dispatchers.IO) {
                context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            }
            if (bytes != null) {
                pendingEncryptedImportBytes = bytes
                showEncryptedShareDialog = "IMPORT"
            }
        }
    }

    fun executeSyncWithPc(pc: PairedPcEntity) {
        scope.launch {
            busy = true
            transferManager.api.syncProgressWithPc(pc)
                .onSuccess { resp ->
                    var extra = ""
                    if (settings.cloudSyncDeviceEncryptedShare) {
                        transferManager.api.pushEncryptedBundleToPc(pc).onSuccess {
                            extra = " • Encrypted bundle shared"
                        }
                    }
                    statusText = "Synced ${resp.mergedRecords.size} reading record(s) with ${pc.pcName}$extra."
                }
                .onFailure { err -> statusText = "Sync error: ${err.message}" }
            transferManager.pollPendingFromPc(pc)
            busy = false
        }
    }

    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            CompanionReleaseLinks.fetchLatestGithubReleaseLinksSync().onSuccess { releaseLinks = it }
        }
    }

    fun handleIncomingQrRaw(rawQr: String) {
        when (val validation = CompanionPairingPayload.parseQrWithDiagnostics(rawQr)) {
            is QrPayloadValidation.Invalid -> statusText = validation.reason
            is QrPayloadValidation.Valid -> verifyPayloadDialog = validation.payload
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
            statusText = "Decoding QR code from image..."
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

    val activePc = pcs.firstOrNull { it.isActive }
    val unresolvedConflicts = conflicts.filter { !it.resolved }

    // Reusable Connection & Pairing blocks
    val statusBannerCard: @Composable () -> Unit = {
        val isErrorState = connState is CompanionConnectionState.AuthFailed ||
            connState is CompanionConnectionState.PcUnavailable ||
            connState is CompanionConnectionState.ConnectionLost
        EditorialCard(modifier = Modifier.animateContentSize()) {
            Row(
                Modifier.fillMaxWidth().padding(12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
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
                if (statusText != null) {
                    TextButton(onClick = { statusText = null }) { Text("OK") }
                }
            }
        }
    }

    val pairingCard: @Composable () -> Unit = {
        EditorialCard(modifier = Modifier.animateContentSize()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            if (pcs.isEmpty()) "Connect Your Windows PC" else "Pair Another PC",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            "Instant encrypted pairing via QR camera, QR screenshot, or pairing code.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (pcs.isNotEmpty()) {
                        TextButton(onClick = { showAddPairingSection = !showAddPairingSection }) {
                            Text(if (showAddPairingSection) "Hide" else "Add PC")
                        }
                    }
                }

                AnimatedVisibility(visible = pcs.isEmpty() || showAddPairingSection) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        // Primary Scan CTA right at top
                        Button(
                            enabled = !busy,
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onOpenQrScanner()
                            },
                            modifier = Modifier.fillMaxWidth().height(48.dp)
                        ) {
                            Icon(AppIcons.QrCodeScanner, null, Modifier.size(20.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("Scan QR Code (Camera)", maxLines = 1, softWrap = false)
                        }

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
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
                                },
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(AppIcons.Folder, null, Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("QR Image", maxLines = 1, softWrap = false)
                            }
                            OutlinedButton(
                                enabled = !busy,
                                onClick = {
                                    scope.launch {
                                        busy = true
                                        transferManager.api.clearErrorConnectionState()
                                        beacons = transferManager.api.discoverLanPcs()
                                        statusText = if (beacons.isEmpty()) {
                                            "No UDP beacon found on Wi-Fi. Tap Manual Code to enter IP/Code."
                                        } else {
                                            "Found ${beacons.size} Windows PC(s) on local Wi-Fi."
                                        }
                                        if (beacons.isNotEmpty()) showManualCodeFields = true
                                        busy = false
                                    }
                                },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("Find LAN PC", maxLines = 1, softWrap = false)
                            }
                        }

                        if (beacons.isNotEmpty()) {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                beacons.forEach { b ->
                                    Surface(
                                        onClick = {
                                            manualHost = b.host
                                            manualPort = b.port.toString()
                                            showManualCodeFields = true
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
                        }

                        TextButton(
                            onClick = { showManualCodeFields = !showManualCodeFields },
                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp)
                        ) {
                            Text(if (showManualCodeFields) "Hide Manual Pairing Code" else "Enter Pairing Code Manually")
                        }

                        AnimatedVisibility(visible = showManualCodeFields) {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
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
                                        label = { Text("PC IP (optional)") },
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
                                                showAddPairingSection = false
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
                }
            }
        }
    }

    val pairedPcCard: @Composable (PairedPcEntity) -> Unit = { pc ->
        val isOnline = pc.isActive
        EditorialCard(modifier = Modifier.animateContentSize()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                pc.pcName,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            StatusPill(
                                text = if (isOnline) "Connected" else "Disconnected",
                                containerColor = if (isOnline) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
                                contentColor = if (isOnline) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                                dotColor = if (isOnline) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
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
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (isOnline) {
                        Button(
                            enabled = !busy,
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                when (settings.syncTargetMode) {
                                    AndroidSyncTargetMode.LOCAL_ONLY -> {
                                        statusText = "Saved locally on this device only (Sync Target: Local Only)."
                                    }
                                    AndroidSyncTargetMode.PEER_DEVICE -> executeSyncWithPc(pc)
                                    AndroidSyncTargetMode.ASK -> syncPromptTargetPc = pc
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
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                db.setPairedPcActive(pc.pcId, active = false)
                                transferManager.api.resetConnectionState()
                                livePcCap = null
                                pcAiStatusText = null
                                statusText = "Disconnected from ${pc.pcName}. Saved pairing kept — tap Connect anytime."
                            },
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.55f))
                        ) {
                            Text("Disconnect", maxLines = 1, softWrap = false)
                        }
                    } else {
                        Button(
                            enabled = !busy,
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                scope.launch {
                                    busy = true
                                    db.setPairedPcActive(pc.pcId, active = true)
                                    transferManager.api.fetchStatus(pc.copy(isActive = true))
                                        .onSuccess { st ->
                                            statusText = "Connected to ${st.pcName} (${st.downloadedMangaCount} offline, ${st.pendingOutgoingCount} pending)."
                                        }
                                        .onFailure { err ->
                                            statusText = "${pc.pcName} activated, check Wi-Fi: ${err.message}"
                                        }
                                    busy = false
                                }
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Connect", maxLines = 1, softWrap = false)
                        }
                        OutlinedButton(
                            onClick = { confirmUnpairPc = pc },
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error)
                        ) {
                            Text("Forget", maxLines = 1, softWrap = false)
                        }
                    }
                }
                if (isOnline) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        TextButton(
                            onClick = { confirmUnpairPc = pc },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                        ) {
                            Text("Unpair / Remove PC", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }
    }

    val pcAiOffloadCard: @Composable () -> Unit = {
        EditorialCard(modifier = Modifier.animateContentSize()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SectionHeader(
                    title = "PC Hardware AI Offload",
                    subtitle = "Run Colorization & Translation on your paired PC over Wi-Fi / Hotspot"
                )
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(AndroidPcAiOffloadMode.entries) { mode ->
                        FilterChip(
                            selected = settings.pcAiOffloadMode == mode,
                            onClick = { db.updateSettings(settings.copy(pcAiOffloadModeName = mode.name)) },
                            label = { Text(mode.label, maxLines = 1) }
                        )
                    }
                }
                OutlinedButton(
                    enabled = !busy && activePc != null,
                    onClick = {
                        val target = activePc ?: return@OutlinedButton
                        scope.launch {
                            busy = true
                            transferManager.api.fetchPcAiCapabilities(target)
                                .onSuccess { cap ->
                                    livePcCap = cap
                                    pcAiStatusText = "${cap.pcName}: Color=${if (cap.colorizationReady) "${cap.installedColorModels.size} models" else "None"} • Translate=${if (cap.translationReady) "Ready" else "Setup"} • ${cap.hardwareSummary}"
                                }
                                .onFailure { err ->
                                    pcAiStatusText = "PC AI unreachable: ${err.message}"
                                }
                            busy = false
                        }
                    }
                ) { Text(if (activePc != null) "Refresh PC Hardware" else "Connect PC to Inspect") }

                livePcCap?.let { cap ->
                    val pcRamFrac = if (cap.totalRamMb > 0L) (cap.usedRamMb.toFloat() / cap.totalRamMb.toFloat()).coerceIn(0f, 1f) else 0f
                    val pcCpuAnim by animateFloatAsState(
                        targetValue = (cap.cpuLoadPercent / 100f).coerceIn(0f, 1f),
                        animationSpec = tween(durationMillis = 480, easing = FastOutSlowInEasing),
                        label = "dev_pc_cpu"
                    )
                    val pcRamAnim by animateFloatAsState(
                        targetValue = pcRamFrac,
                        animationSpec = tween(durationMillis = 480, easing = FastOutSlowInEasing),
                        label = "dev_pc_ram"
                    )
                    HorizontalDivider()
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (cap.cpuName.isNotBlank()) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text(
                                    "CPU: ${cap.cpuName} (${cap.cpuCores}T)",
                                    style = MaterialTheme.typography.labelSmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                Text("${cap.cpuLoadPercent}%", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                            }
                            LinearProgressIndicator(
                                progress = { pcCpuAnim },
                                modifier = Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(4.dp))
                            )
                        }
                        if (cap.totalRamMb > 0L) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text(
                                    "RAM: ${"%.1f".format(cap.usedRamMb / 1024.0)} / ${"%.1f".format(cap.totalRamMb / 1024.0)} GB",
                                    style = MaterialTheme.typography.labelSmall
                                )
                                Text("${(pcRamFrac * 100).toInt()}%", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                            }
                            LinearProgressIndicator(
                                progress = { pcRamAnim },
                                modifier = Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(4.dp))
                            )
                        }
                        if (cap.gpuName.isNotBlank()) {
                            val vramText = if (cap.gpuVramMb > 0L) " (${"%.1f".format(cap.gpuVramMb / 1024.0)} GB)" else ""
                            val gpuStatus = if (cap.gpuLoadPercent >= 0) " • ${cap.gpuLoadPercent}% load" else if (cap.directMlAvailable) " • DirectML" else ""
                            Text(
                                "GPU: ${cap.gpuName}$vramText$gpuStatus",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.tertiary
                            )
                        }
                        val totalPcModels = cap.installedColorModels.size +
                            cap.installedTranslationModels.size +
                            cap.installedPanelModels.size +
                            cap.installedEnhancementModels.size
                        Text(
                            "PC Models: $totalPcModels total (Color ${cap.installedColorModels.size}, Translate ${cap.installedTranslationModels.size}, Panel ${cap.installedPanelModels.size}, Upscale ${cap.installedEnhancementModels.size})",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                pcAiStatusText?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                }
            }
        }
    }

    val themeAndCloudCard: @Composable () -> Unit = {
        EditorialCard(modifier = Modifier.animateContentSize()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SectionHeader(
                    title = "Sync & Encrypted Backup",
                    subtitle = "Auto-sync target, Windows theme sync, Cloud login & .ktsync export",
                    actionLabel = if (showCloudSection) "Less" else "Cloud / Theme",
                    onAction = { showCloudSection = !showCloudSection }
                )

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Auto-Sync Reading Progress", modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                    Switch(
                        checked = settings.autoSyncEnabled,
                        onCheckedChange = { db.updateSettings(settings.copy(autoSyncEnabled = it)) }
                    )
                }

                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(AndroidSyncTargetMode.entries) { mode ->
                        val label = when (mode) {
                            AndroidSyncTargetMode.PEER_DEVICE -> "To ${activePc?.pcName ?: "Paired PC"}"
                            AndroidSyncTargetMode.LOCAL_ONLY -> "Phone Only"
                            AndroidSyncTargetMode.ASK -> "Ask Each Time"
                        }
                        FilterChip(
                            selected = settings.syncTargetMode == mode,
                            onClick = { db.updateSettings(settings.copy(syncTargetModeName = mode.name)) },
                            label = { Text(label, maxLines = 1) }
                        )
                    }
                }

                AnimatedVisibility(visible = showCloudSection || isCloudSignedIn) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        HorizontalDivider()
                        if (pcs.isNotEmpty()) {
                            Text("Windows Theme Sync", style = MaterialTheme.typography.labelLarge)
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                Text("Follow Windows Theme", modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                                Switch(
                                    checked = settings.followWindowsTheme,
                                    onCheckedChange = { enabled ->
                                        val nextMode = if (enabled) AndroidThemeMode.WINDOWS_SYNCED.name else AndroidThemeMode.DARK.name
                                        db.updateSettings(settings.copy(followWindowsTheme = enabled, themeModeName = nextMode))
                                        if (enabled) {
                                            activePc?.let { active ->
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
                                Text("Sync Windows Accent", modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                                Switch(
                                    checked = settings.syncWindowsAccent,
                                    onCheckedChange = { db.updateSettings(settings.copy(syncWindowsAccent = it)) }
                                )
                            }
                            OutlinedButton(
                                enabled = !busy && activePc != null,
                                onClick = {
                                    val pc = activePc ?: return@OutlinedButton
                                    scope.launch {
                                        busy = true
                                        transferManager.api.fetchWindowsTheme(pc)
                                            .onSuccess { dto -> statusText = "Pulled Windows theme: ${dto.themeMode}" }
                                            .onFailure { err -> statusText = "Theme fetch failed: ${err.message}" }
                                        busy = false
                                    }
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) { Text("Pull Windows Theme Now") }
                            HorizontalDivider()
                        }

                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text("Encrypt Bundle on Sync", modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                            Switch(
                                checked = settings.cloudSyncDeviceEncryptedShare,
                                onCheckedChange = { db.updateSettings(settings.copy(cloudSyncDeviceEncryptedShare = it)) }
                            )
                        }

                        if (!isCloudSignedIn) {
                            OutlinedTextField(
                                value = cloudUrlDraft,
                                onValueChange = { cloudUrlDraft = it },
                                label = { Text("Kotatsu Cloud Sync Server") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            OutlinedTextField(
                                value = cloudEmailDraft,
                                onValueChange = { cloudEmailDraft = it },
                                label = { Text("Email") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            OutlinedTextField(
                                value = cloudPasswordDraft,
                                onValueChange = { cloudPasswordDraft = it },
                                label = { Text("Password") },
                                visualTransformation = PasswordVisualTransformation(),
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            Button(
                                enabled = !busy && cloudEmailDraft.isNotBlank() && cloudPasswordDraft.isNotBlank(),
                                onClick = {
                                    scope.launch {
                                        busy = true
                                        cloudSyncClient.authenticate(cloudUrlDraft, cloudEmailDraft, cloudPasswordDraft)
                                            .onSuccess {
                                                isCloudSignedIn = true
                                                cloudPasswordDraft = ""
                                                if (activePc != null && settings.cloudSyncDeviceEncryptedShare) {
                                                    transferManager.api.pushEncryptedBundleToPc(activePc)
                                                }
                                                cloudSyncClient.syncAll(transferManager.api).onSuccess { sum ->
                                                    statusText = "Signed in & synced (${sum.favoritesPulled} favorites, ${sum.historyMerged} history)."
                                                }.onFailure { err ->
                                                    statusText = "Signed in, initial cloud sync failed: ${err.message}"
                                                }
                                            }
                                            .onFailure { err -> statusText = err.message }
                                        busy = false
                                    }
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) { Text("Sign In & Sync Encrypted") }
                        } else {
                            Text(
                                "Signed in as ${settings.cloudSyncEmail.ifBlank { "Account" }}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(
                                    enabled = !busy,
                                    onClick = {
                                        scope.launch {
                                            busy = true
                                            cloudSyncClient.syncAll(transferManager.api)
                                                .onSuccess { sum ->
                                                    statusText = "Cloud synced: ${sum.favoritesPulled} favorites, ${sum.categoriesPulled} categories, ${sum.historyMerged} history."
                                                }
                                                .onFailure { err -> statusText = "Cloud sync error: ${err.message}" }
                                            busy = false
                                        }
                                    },
                                    modifier = Modifier.weight(1f)
                                ) { Text("Sync Cloud") }
                                OutlinedButton(
                                    onClick = {
                                        cloudSyncClient.signOut()
                                        isCloudSignedIn = false
                                        statusText = "Signed out of Kotatsu Cloud Sync."
                                    }
                                ) { Text("Sign Out") }
                            }
                        }

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = { showEncryptedShareDialog = "EXPORT" },
                                modifier = Modifier.weight(1f)
                            ) { Text("Export .ktsync", maxLines = 1) }
                            OutlinedButton(
                                onClick = { importEncryptedLauncher.launch(arrayOf("*/*")) },
                                modifier = Modifier.weight(1f)
                            ) { Text("Import .ktsync", maxLines = 1) }
                        }
                    }
                }
            }
        }
    }

    val desktopDownloadCard: @Composable () -> Unit = {
        EditorialCard {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Get Kotatsu-Redo Windows Desktop", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilledTonalButton(
                        onClick = {
                            val url = releaseLinks?.msiUrl ?: CompanionReleaseLinks.RELEASES_LATEST_URL
                            runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                        }
                    ) { Text("Windows MSI", maxLines = 1) }
                    OutlinedButton(
                        onClick = {
                            val url = releaseLinks?.portableZipUrl ?: CompanionReleaseLinks.RELEASES_LATEST_URL
                            runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                        }
                    ) { Text("Portable ZIP", maxLines = 1) }
                    OutlinedButton(
                        onClick = {
                            runCatching {
                                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(CompanionReleaseLinks.RELEASES_LATEST_URL)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            }
                        }
                    ) { Text("Releases", maxLines = 1) }
                }
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("Desktop Sync", maxLines = 1)
                        Text(
                            activePc?.let { "Connected to ${it.pcName}" }
                                ?: if (pcs.isNotEmpty()) "${pcs.size} saved PC • Disconnected"
                                else "Scan QR or enter pairing code",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (activePc != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                navigationIcon = {
                    if (onBack != null) {
                        IconButton(onClick = onBack) { Icon(AppIcons.ArrowBack, "Back") }
                    }
                },
                actions = {
                    IconButton(onClick = onOpenQrScanner) {
                        Icon(AppIcons.QrCodeScanner, contentDescription = "Quick Scan QR")
                    }
                }
            )
        }
    ) { padding ->
        BoxWithConstraints(modifier = Modifier.fillMaxSize().padding(padding)) {
            val isLandscapePane = maxWidth >= 680.dp || (maxWidth > maxHeight && maxHeight < 520.dp)

            if (isLandscapePane) {
                Row(
                    modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    LazyColumn(
                        modifier = Modifier.weight(1f).fillMaxHeight().imePadding(),
                        contentPadding = PaddingValues(bottom = 24.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        if (connState !is CompanionConnectionState.Idle || statusText != null) {
                            item { statusBannerCard() }
                        }
                        if (pcs.isEmpty()) {
                            item { pairingCard() }
                        } else {
                            items(pcs, key = { it.pcId }) { pc -> pairedPcCard(pc) }
                            item { pairingCard() }
                        }
                        if (unresolvedConflicts.isNotEmpty()) {
                            item { Text("Sync Conflicts (${unresolvedConflicts.size})", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold) }
                            items(unresolvedConflicts, key = { it.conflictId }) { conflict ->
                                EditorialCard {
                                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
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
                    }

                    LazyColumn(
                        modifier = Modifier.weight(1f).fillMaxHeight().imePadding(),
                        contentPadding = PaddingValues(bottom = 24.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        item { pcAiOffloadCard() }
                        item { themeAndCloudCard() }
                        item { desktopDownloadCard() }
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize().imePadding(),
                    contentPadding = PaddingValues(start = 16.dp, top = 12.dp, end = 16.dp, bottom = 36.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    if (connState !is CompanionConnectionState.Idle || statusText != null) {
                        item { statusBannerCard() }
                    }

                    // Primary hero: Scan/Pair first if no PCs; otherwise Connected PC card first with Disconnect/Sync!
                    if (pcs.isEmpty()) {
                        item { pairingCard() }
                    } else {
                        items(pcs, key = { it.pcId }) { pc -> pairedPcCard(pc) }
                        item { pairingCard() }
                    }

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

                    item { pcAiOffloadCard() }
                    item { themeAndCloudCard() }
                    item { desktopDownloadCard() }
                }
            }
        }
    }

    confirmUnpairPc?.let { target ->
        AlertDialog(
            onDismissRequest = { confirmUnpairPc = null },
            title = { Text("Remove ${target.pcName}?") },
            text = {
                Text("This permanently removes saved pairing keys and certificate pin for ${target.pcName}. If you only want to pause syncing, use Disconnect instead.")
            },
            confirmButton = {
                Button(
                    onClick = {
                        db.removePairedPc(target.pcId)
                        transferManager.api.resetConnectionState()
                        confirmUnpairPc = null
                        statusText = "Unpaired ${target.pcName}."
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                ) { Text("Unpair") }
            },
            dismissButton = {
                TextButton(onClick = { confirmUnpairPc = null }) { Text("Cancel") }
            }
        )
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
                                showAddPairingSection = false
                                statusText = "Paired securely with ${pc.pcName} (${pc.primaryHost}:${pc.port})!"
                            }
                            .onFailure { err ->
                                statusText = "Pairing failed: ${err.message}"
                            }
                        busy = false
                    }
                }) { Text("Connect & Pair") }
            },
            dismissButton = {
                TextButton(onClick = { verifyPayloadDialog = null }) { Text("Cancel") }
            }
        )
    }

    syncPromptTargetPc?.let { targetPc ->
        var rememberChoice by remember { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { syncPromptTargetPc = null },
            title = { Text("Choose Sync Target") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Sync reading history, bookmarks, and encrypted bundle with \"${targetPc.pcName}\", or keep changes only on \"${settings.deviceName.ifBlank { "this phone" }}\"?")
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = rememberChoice, onCheckedChange = { rememberChoice = it })
                        Text("Remember this choice in Settings", style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = {
                Button(onClick = {
                    if (rememberChoice) {
                        db.updateSettings(settings.copy(syncTargetModeName = AndroidSyncTargetMode.PEER_DEVICE.name))
                    }
                    syncPromptTargetPc = null
                    executeSyncWithPc(targetPc)
                }) { Text("Sync to ${targetPc.pcName}") }
            },
            dismissButton = {
                TextButton(onClick = {
                    if (rememberChoice) {
                        db.updateSettings(settings.copy(syncTargetModeName = AndroidSyncTargetMode.LOCAL_ONLY.name))
                    }
                    syncPromptTargetPc = null
                    statusText = "Saved locally on ${settings.deviceName.ifBlank { "this phone" }} only."
                }) { Text("Save on Phone Only") }
            }
        )
    }

    showEncryptedShareDialog?.let { mode ->
        AlertDialog(
            onDismissRequest = {
                showEncryptedShareDialog = null
                pendingEncryptedImportBytes = null
            },
            title = { Text(if (mode == "EXPORT") "Encrypt Sync Bundle" else "Decrypt Sync Bundle") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        if (mode == "EXPORT") "Enter a passphrase to AES-256 encrypt your library, progress & cloud session file (.ktsync)."
                        else "Enter the passphrase used to encrypt this .ktsync file."
                    )
                    OutlinedTextField(
                        value = encryptedSharePassphrase,
                        onValueChange = { encryptedSharePassphrase = it },
                        label = { Text("Passphrase") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(
                    enabled = encryptedSharePassphrase.isNotBlank(),
                    onClick = {
                        if (mode == "EXPORT") {
                            showEncryptedShareDialog = null
                            exportEncryptedLauncher.launch("kotatsu_encrypted_sync.ktsync")
                        } else {
                            val rawBytes = pendingEncryptedImportBytes
                            val pass = encryptedSharePassphrase.trim()
                            showEncryptedShareDialog = null
                            pendingEncryptedImportBytes = null
                            if (rawBytes != null) {
                                scope.launch {
                                    runCatching {
                                        val bundle = syncJson.decodeFromString<CompanionEncryptedBundleDto>(rawBytes.toString(Charsets.UTF_8))
                                        db.importEncryptedSyncBundle(bundle, pass).getOrThrow()
                                    }.onSuccess { count ->
                                        isCloudSignedIn = cloudSyncClient.isSignedIn()
                                        statusText = "Imported encrypted bundle ($count record(s) merged)."
                                    }.onFailure { err ->
                                        statusText = "Decryption failed: ${err.message}"
                                    }
                                }
                            }
                        }
                    }
                ) { Text(if (mode == "EXPORT") "Choose Save File" else "Decrypt & Merge") }
            },
            dismissButton = {
                TextButton(onClick = {
                    showEncryptedShareDialog = null
                    pendingEncryptedImportBytes = null
                }) { Text("Cancel") }
            }
        )
    }
}
