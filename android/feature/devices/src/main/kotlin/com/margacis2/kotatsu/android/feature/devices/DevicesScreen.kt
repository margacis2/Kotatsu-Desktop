package com.margacis2.kotatsu.android.feature.devices

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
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
import androidx.compose.ui.platform.LocalContext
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
import com.kishore.kotatsu.companion.core.CompanionDiscoveryBeacon
import com.kishore.kotatsu.companion.core.CompanionEncryptedBundleDto
import com.kishore.kotatsu.companion.core.CompanionPairingPayload
import com.kishore.kotatsu.companion.core.CompanionReleaseLinks
import com.kishore.kotatsu.companion.core.DEFAULT_COMPANION_HTTPS_PORT
import com.kishore.kotatsu.companion.core.PcAiCapabilitiesDto
import com.kishore.kotatsu.companion.core.QrPayloadValidation
import com.kishore.kotatsu.companion.core.ReleaseDownloadLinks
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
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
    var syncPromptTargetPc by remember { mutableStateOf<PairedPcEntity?>(null) }
    var pcAiStatusText by remember { mutableStateOf<String?>(null) }
    var livePcCap by remember { mutableStateOf<PcAiCapabilitiesDto?>(null) }
    LaunchedEffect(pcs) {
        val activePc = pcs.firstOrNull { it.isActive }
        if (activePc == null) {
            livePcCap = null
            return@LaunchedEffect
        }
        while (isActive) {
            transferManager.api.fetchPcAiCapabilities(activePc).onSuccess { cap ->
                livePcCap = cap
            }
            delay(3000)
        }
    }
    val cloudSyncClient = remember(db) { AndroidCloudSyncClient(db) }
    var cloudUrlDraft by remember(settings.cloudSyncServerUrl) { mutableStateOf(settings.cloudSyncServerUrl) }
    var cloudEmailDraft by remember(settings.cloudSyncEmail) { mutableStateOf(settings.cloudSyncEmail) }
    var cloudPasswordDraft by remember { mutableStateOf("") }
    var isCloudSignedIn by remember { mutableStateOf(cloudSyncClient.isSignedIn()) }
    var encryptedSharePassphrase by remember { mutableStateOf("") }
    var showEncryptedShareDialog by remember { mutableStateOf<String?>(null) } // "EXPORT" or "IMPORT"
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
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("PC Hardware AI Offload (Wi-Fi / Hotspot)", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "Run AI Colorization & Manga Translation on your paired Windows PC automatically when connected over Wi-Fi or Hotspot — no manual token or port setup needed.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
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
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            OutlinedButton(
                                enabled = !busy && pcs.any { it.isActive },
                                onClick = {
                                    val activePc = pcs.firstOrNull { it.isActive } ?: return@OutlinedButton
                                    scope.launch {
                                        busy = true
                                        transferManager.api.fetchPcAiCapabilities(activePc)
                                            .onSuccess { cap ->
                                                livePcCap = cap
                                                pcAiStatusText = "${cap.pcName}: Colorizer=${if (cap.colorizationReady) "Ready (${cap.installedColorModels.size} models)" else "No model"} • Translator=${if (cap.translationReady) "Ready" else "Setup needed"} • ${cap.hardwareSummary}"
                                            }
                                            .onFailure { err ->
                                                pcAiStatusText = "PC AI unreachable: ${err.message}"
                                            }
                                        busy = false
                                    }
                                }
                            ) { Text("Test PC AI Hardware") }
                        }
                        livePcCap?.let { cap ->
                            val pcRamFrac = if (cap.totalRamMb > 0L) (cap.usedRamMb.toFloat() / cap.totalRamMb.toFloat()).coerceIn(0f, 1f) else 0f
                            val pcCpuAnim by animateFloatAsState(
                                targetValue = (cap.cpuLoadPercent / 100f).coerceIn(0f, 1f),
                                animationSpec = tween(durationMillis = 550, easing = FastOutSlowInEasing),
                                label = "dev_pc_cpu"
                            )
                            val pcRamAnim by animateFloatAsState(
                                targetValue = pcRamFrac,
                                animationSpec = tween(durationMillis = 550, easing = FastOutSlowInEasing),
                                label = "dev_pc_ram"
                            )
                            HorizontalDivider()
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                if (cap.cpuName.isNotBlank()) {
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                        Text(
                                            "PC CPU: ${cap.cpuName} (${cap.cpuCores}T)",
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
                                            "PC RAM: ${"%.1f".format(cap.usedRamMb / 1024.0)} / ${"%.1f".format(cap.totalRamMb / 1024.0)} GB",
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
                                        "PC GPU: ${cap.gpuName}$vramText$gpuStatus",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.tertiary
                                    )
                                }
                                val totalPcModels = cap.installedColorModels.size +
                                    cap.installedTranslationModels.size +
                                    cap.installedPanelModels.size +
                                    cap.installedEnhancementModels.size
                                Text(
                                    "PC Models Installed: $totalPcModels (Color: ${cap.installedColorModels.size}, Translate: ${cap.installedTranslationModels.size}, Panel: ${cap.installedPanelModels.size}, Upscale: ${cap.installedEnhancementModels.size})",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                if (cap.activeColorModelId.isNotBlank()) {
                                    Text(
                                        "Active Colorizer: ${cap.activeColorModelId}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }
                            }
                        }
                        pcAiStatusText?.let {
                            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                        }
                    }
                }
            }

            item {
                EditorialCard {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Cloud Sync & Encrypted Cross-Device Share", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "Sign in to Kotatsu Sync on mobile, choose where changes sync (${pcs.firstOrNull { it.isActive }?.pcName ?: "PC"} vs this phone only), and encrypt synced bundles for seamless pairing handoff.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text("Auto-Sync Automatically", modifier = Modifier.weight(1f))
                            Switch(
                                checked = settings.autoSyncEnabled,
                                onCheckedChange = { db.updateSettings(settings.copy(autoSyncEnabled = it)) }
                            )
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text("Encrypt & Share on Pairing / Sync", modifier = Modifier.weight(1f))
                            Switch(
                                checked = settings.cloudSyncDeviceEncryptedShare,
                                onCheckedChange = { db.updateSettings(settings.copy(cloudSyncDeviceEncryptedShare = it)) }
                            )
                        }
                        Text("Default Sync Target", style = MaterialTheme.typography.labelLarge)
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(AndroidSyncTargetMode.entries) { mode ->
                                val label = when (mode) {
                                    AndroidSyncTargetMode.PEER_DEVICE -> "Sync to ${pcs.firstOrNull { it.isActive }?.pcName ?: "Paired PC"}"
                                    AndroidSyncTargetMode.LOCAL_ONLY -> "This Phone Only"
                                    AndroidSyncTargetMode.ASK -> "Ask Each Time"
                                }
                                FilterChip(
                                    selected = settings.syncTargetMode == mode,
                                    onClick = { db.updateSettings(settings.copy(syncTargetModeName = mode.name)) },
                                    label = { Text(label, maxLines = 1) }
                                )
                            }
                        }

                        HorizontalDivider()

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
                                                val activePc = pcs.firstOrNull { it.isActive }
                                                if (activePc != null && settings.cloudSyncDeviceEncryptedShare) {
                                                    transferManager.api.pushEncryptedBundleToPc(activePc)
                                                }
                                                cloudSyncClient.syncAll(transferManager.api).onSuccess { sum ->
                                                    statusText = "Signed in & synced (${sum.favoritesPulled} favorites, ${sum.historyMerged} history)${if (activePc != null && settings.cloudSyncDeviceEncryptedShare) " + encrypted share sent to ${activePc.pcName}" else ""}."
                                                }.onFailure { err ->
                                                    statusText = "Signed in, initial cloud sync failed: ${err.message}"
                                                }
                                            }
                                            .onFailure { err -> statusText = err.message }
                                        busy = false
                                    }
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("Sign In & Sync Encrypted")
                            }
                        } else {
                            Text(
                                "Signed in as ${settings.cloudSyncEmail.ifBlank { "Account" }} • ${settings.cloudSyncServerUrl}",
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
                                ) { Text("Sync Cloud Now") }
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
                            ) { Text("Export Encrypted (.ktsync)", maxLines = 1) }
                            OutlinedButton(
                                onClick = { importEncryptedLauncher.launch(arrayOf("*/*")) },
                                modifier = Modifier.weight(1f)
                            ) { Text("Import .ktsync", maxLines = 1) }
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
                                        when (settings.syncTargetMode) {
                                            AndroidSyncTargetMode.LOCAL_ONLY -> {
                                                statusText = "Saved locally on this device only (Sync Target: Local Only)."
                                            }
                                            AndroidSyncTargetMode.PEER_DEVICE -> {
                                                executeSyncWithPc(pc)
                                            }
                                            AndroidSyncTargetMode.ASK -> {
                                                syncPromptTargetPc = pc
                                            }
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
                        Text("PC Hardware AI Offload (Wi-Fi / Hotspot)", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "Run AI Colorization & Manga Translation on your paired Windows PC automatically when connected over Wi-Fi or Hotspot — no manual token or port setup needed.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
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
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            OutlinedButton(
                                enabled = !busy && pcs.any { it.isActive },
                                onClick = {
                                    val activePc = pcs.firstOrNull { it.isActive } ?: return@OutlinedButton
                                    scope.launch {
                                        busy = true
                                        transferManager.api.fetchPcAiCapabilities(activePc)
                                            .onSuccess { cap ->
                                                livePcCap = cap
                                                pcAiStatusText = "${cap.pcName}: Colorizer=${if (cap.colorizationReady) "Ready (${cap.installedColorModels.size} models)" else "No model"} • Translator=${if (cap.translationReady) "Ready" else "Setup needed"} • ${cap.hardwareSummary}"
                                            }
                                            .onFailure { err ->
                                                pcAiStatusText = "PC AI unreachable: ${err.message}"
                                            }
                                        busy = false
                                    }
                                }
                            ) { Text("Test PC AI Hardware") }
                        }
                        livePcCap?.let { cap ->
                            val pcRamFrac = if (cap.totalRamMb > 0L) (cap.usedRamMb.toFloat() / cap.totalRamMb.toFloat()).coerceIn(0f, 1f) else 0f
                            val pcCpuAnim by animateFloatAsState(
                                targetValue = (cap.cpuLoadPercent / 100f).coerceIn(0f, 1f),
                                animationSpec = tween(durationMillis = 550, easing = FastOutSlowInEasing),
                                label = "dev_pc_cpu"
                            )
                            val pcRamAnim by animateFloatAsState(
                                targetValue = pcRamFrac,
                                animationSpec = tween(durationMillis = 550, easing = FastOutSlowInEasing),
                                label = "dev_pc_ram"
                            )
                            HorizontalDivider()
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                if (cap.cpuName.isNotBlank()) {
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                        Text(
                                            "PC CPU: ${cap.cpuName} (${cap.cpuCores}T)",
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
                                            "PC RAM: ${"%.1f".format(cap.usedRamMb / 1024.0)} / ${"%.1f".format(cap.totalRamMb / 1024.0)} GB",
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
                                        "PC GPU: ${cap.gpuName}$vramText$gpuStatus",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.tertiary
                                    )
                                }
                                val totalPcModels = cap.installedColorModels.size +
                                    cap.installedTranslationModels.size +
                                    cap.installedPanelModels.size +
                                    cap.installedEnhancementModels.size
                                Text(
                                    "PC Models Installed: $totalPcModels (Color: ${cap.installedColorModels.size}, Translate: ${cap.installedTranslationModels.size}, Panel: ${cap.installedPanelModels.size}, Upscale: ${cap.installedEnhancementModels.size})",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                if (cap.activeColorModelId.isNotBlank()) {
                                    Text(
                                        "Active Colorizer: ${cap.activeColorModelId}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }
                            }
                        }
                        pcAiStatusText?.let {
                            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                        }
                    }
                }
            }

            item {
                EditorialCard {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Cloud Sync & Encrypted Cross-Device Share", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "Sign in to Kotatsu Sync on mobile, choose where changes sync (${pcs.firstOrNull { it.isActive }?.pcName ?: "PC"} vs this phone only), and encrypt synced bundles for seamless pairing handoff.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text("Auto-Sync Automatically", modifier = Modifier.weight(1f))
                            Switch(
                                checked = settings.autoSyncEnabled,
                                onCheckedChange = { db.updateSettings(settings.copy(autoSyncEnabled = it)) }
                            )
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text("Encrypt & Share on Pairing / Sync", modifier = Modifier.weight(1f))
                            Switch(
                                checked = settings.cloudSyncDeviceEncryptedShare,
                                onCheckedChange = { db.updateSettings(settings.copy(cloudSyncDeviceEncryptedShare = it)) }
                            )
                        }
                        Text("Default Sync Target", style = MaterialTheme.typography.labelLarge)
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(AndroidSyncTargetMode.entries) { mode ->
                                val label = when (mode) {
                                    AndroidSyncTargetMode.PEER_DEVICE -> "Sync to ${pcs.firstOrNull { it.isActive }?.pcName ?: "Paired PC"}"
                                    AndroidSyncTargetMode.LOCAL_ONLY -> "This Phone Only"
                                    AndroidSyncTargetMode.ASK -> "Ask Each Time"
                                }
                                FilterChip(
                                    selected = settings.syncTargetMode == mode,
                                    onClick = { db.updateSettings(settings.copy(syncTargetModeName = mode.name)) },
                                    label = { Text(label, maxLines = 1) }
                                )
                            }
                        }

                        HorizontalDivider()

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
                                                val activePc = pcs.firstOrNull { it.isActive }
                                                if (activePc != null && settings.cloudSyncDeviceEncryptedShare) {
                                                    transferManager.api.pushEncryptedBundleToPc(activePc)
                                                }
                                                cloudSyncClient.syncAll(transferManager.api).onSuccess { sum ->
                                                    statusText = "Signed in & synced (${sum.favoritesPulled} favorites, ${sum.historyMerged} history)${if (activePc != null && settings.cloudSyncDeviceEncryptedShare) " + encrypted share sent to ${activePc.pcName}" else ""}."
                                                }.onFailure { err ->
                                                    statusText = "Signed in, initial cloud sync failed: ${err.message}"
                                                }
                                            }
                                            .onFailure { err -> statusText = err.message }
                                        busy = false
                                    }
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("Sign In & Sync Encrypted")
                            }
                        } else {
                            Text(
                                "Signed in as ${settings.cloudSyncEmail.ifBlank { "Account" }} • ${settings.cloudSyncServerUrl}",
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
                                ) { Text("Sync Cloud Now") }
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
                            ) { Text("Export Encrypted (.ktsync)", maxLines = 1) }
                            OutlinedButton(
                                onClick = { importEncryptedLauncher.launch(arrayOf("*/*")) },
                                modifier = Modifier.weight(1f)
                            ) { Text("Import .ktsync", maxLines = 1) }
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

    syncPromptTargetPc?.let { targetPc ->
        var rememberChoice by remember { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { syncPromptTargetPc = null },
            title = { Text("Choose Sync Target") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Sync your reading history, bookmarks, and encrypted sync bundle with \"${targetPc.pcName}\", or keep changes only on \"${settings.deviceName.ifBlank { "this phone" }}\"?"
                    )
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
                }) {
                    Text("Sync to ${targetPc.pcName}")
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    if (rememberChoice) {
                        db.updateSettings(settings.copy(syncTargetModeName = AndroidSyncTargetMode.LOCAL_ONLY.name))
                    }
                    syncPromptTargetPc = null
                    statusText = "Saved locally on ${settings.deviceName.ifBlank { "this phone" }} only."
                }) {
                    Text("Save on Phone Only")
                }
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
                        if (mode == "EXPORT") "Enter a passphrase to AES-256 encrypt your library, progress & cloud session file (.ktsync) for sharing with another device."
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
