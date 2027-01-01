package com.margacis2.kotatsu

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.margacis2.kotatsu.companion.core.CompanionCatalogMangaDto
import com.margacis2.kotatsu.companion.core.CompanionReleaseLinks
import com.margacis2.kotatsu.companion.core.PairedDeviceInfo
import com.margacis2.kotatsu.companion.core.ReleaseDownloadLinks
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.awt.FileDialog
import java.awt.Frame
import java.awt.image.BufferedImage
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private fun generateQrImageBitmap(content: String, sizePx: Int = 360): ImageBitmap? {
    if (content.isBlank()) return null
    return runCatching {
        val hints = mapOf(EncodeHintType.MARGIN to 1)
        val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx, hints)
        val img = BufferedImage(sizePx, sizePx, BufferedImage.TYPE_INT_ARGB)
        for (y in 0 until sizePx) {
            for (x in 0 until sizePx) {
                img.setRGB(x, y, if (matrix[x, y]) 0xFF000000.toInt() else 0xFFFFFFFF.toInt())
            }
        }
        img.toComposeImageBitmap()
    }.getOrNull()
}

private fun formatCompanionBytes(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return "${"%.1f".format(kb)} KB"
    val mb = kb / 1024.0
    if (mb < 1024.0) return "${"%.2f".format(mb)} MB"
    return "${"%.2f".format(mb / 1024.0)} GB"
}

private fun formatCompanionTimestamp(ts: Long): String {
    if (ts <= 0L) return "Never"
    val fmt = DateTimeFormatter.ofPattern("dd MMM HH:mm").withZone(ZoneId.systemDefault())
    return fmt.format(Instant.ofEpochMilli(ts))
}

@Composable
internal fun CompanionScreen(
    companionServer: WindowsCompanionServer,
    downloadManager: ChapterDownloadManager,
    userStore: UserDataStore,
    appSettings: AppSettings,
    onSettingsChanged: (AppSettings) -> Unit,
    pcTranslationServer: PcTranslationServer? = null
) {
    val state by companionServer.uiState.collectAsState()
    val clipboard = LocalClipboardManager.current

    var pcNameInput by remember(state.pcName) { mutableStateOf(state.pcName) }
    var releaseLinks by remember { mutableStateOf<ReleaseDownloadLinks?>(null) }
    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            CompanionReleaseLinks.fetchLatestGithubReleaseLinksSync().onSuccess { releaseLinks = it }
        }
    }
    var nowMs by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(state.isRunning, state.pairingExpiresAt) {
        while (state.isRunning && state.pairingExpiresAt > System.currentTimeMillis()) {
            nowMs = System.currentTimeMillis()
            delay(1000L)
        }
    }

    var catalogRefreshTick by remember { mutableStateOf(0) }
    val completedTransferCount = state.transfers.count { it.state == "COMPLETED" }
    val catalog: List<CompanionCatalogMangaDto> = remember(catalogRefreshTick, completedTransferCount, state.lastSyncAt) {
        downloadManager.getCompanionCatalog(userStore)
    }
    var selectedDeviceId by remember(state.pairedDevices) {
        val activeDevices = state.pairedDevices.filterNot { it.isRevoked }
        mutableStateOf(activeDevices.firstOrNull()?.deviceId.orEmpty())
    }
    val selectedChapters = remember { mutableStateMapOf<Pair<Long, Long>, Boolean>() }
    var actionStatus by remember { mutableStateOf<String?>(null) }

    val activePairedDevices = remember(state.pairedDevices) {
        state.pairedDevices.filterNot { it.isRevoked }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // Header Row
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    "Android Companion & Device Connection",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    "Pair over Wi-Fi / Hotspot via pinned HTTPS QR or short code — no cloud account needed",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Surface(
                    color = if (state.isRunning) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Text(
                        text = if (state.isRunning) "TLS Server Active • :${state.port}" else "Server Stopped",
                        style = MaterialTheme.typography.labelMedium,
                        color = if (state.isRunning) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                    )
                }
                if (state.isRunning) {
                    OutlinedButton(onClick = {
                        companionServer.stop()
                        onSettingsChanged(appSettings.copy(companionAutoStart = false))
                    }) {
                        Text("Stop Server")
                    }
                } else {
                    Button(onClick = {
                        onSettingsChanged(appSettings.copy(companionAutoStart = true))
                        companionServer.start()
                    }) {
                        Text("Start Server")
                    }
                }
            }
        }

        state.lastError?.let { err ->
            Surface(color = MaterialTheme.colorScheme.errorContainer, shape = RoundedCornerShape(8.dp)) {
                Text(
                    text = err,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.fillMaxWidth().padding(12.dp)
                )
            }
        }

        actionStatus?.let { msg ->
            Surface(color = MaterialTheme.colorScheme.secondaryContainer, shape = RoundedCornerShape(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(msg, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSecondaryContainer)
                    TextButton(onClick = { actionStatus = null }) { Text("Dismiss") }
                }
            }
        }

        // Row 1: QR Pairing + PC Identity & Paired Devices
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // QR & Manual Code Card
            Surface(
                modifier = Modifier.weight(1.1f),
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("Pair New Android Device", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)

                    Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        val qrBitmap = remember(state.pairingQrUri) {
                            generateQrImageBitmap(state.pairingQrUri)
                        }
                        Surface(
                            color = Color.White,
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.size(196.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxSize().padding(8.dp)) {
                                if (state.isRunning && qrBitmap != null) {
                                    Image(
                                        bitmap = qrBitmap,
                                        contentDescription = "Pairing QR Code",
                                        modifier = Modifier.fillMaxSize()
                                    )
                                } else {
                                    Text(
                                        "Start server to display QR",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = Color.DarkGray
                                    )
                                }
                            }
                        }

                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("Manual Pairing Code", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.secondary)
                            Surface(
                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                shape = RoundedCornerShape(8.dp)
                            ) {
                                Text(
                                    text = if (state.isRunning && state.pairingCode.isNotBlank()) state.pairingCode else "----",
                                    style = MaterialTheme.typography.headlineSmall,
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                                )
                            }
                            val remSec = ((state.pairingExpiresAt - nowMs) / 1000L).coerceAtLeast(0L)
                            val expText = if (!state.isRunning) "Offline"
                            else if (remSec > 0L) "Expires in ${remSec / 60}m ${remSec % 60}s"
                            else "Expired — regenerate code"
                            Text(expText, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            if (state.isRunning && state.certFingerprint.isNotBlank()) {
                                val sasCode = com.margacis2.kotatsu.companion.core.CompanionCrypto.formatShortVerificationCode(state.certFingerprint)
                                Text(
                                    "PC Security Code: $sasCode",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.secondary
                                )
                            }

                            Text(
                                text = "LAN IPs: ${state.hostIps.joinToString(", ")} • Port ${state.port}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                text = "TLS Pin: ${state.certFingerprint.take(16)}...",
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )

                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                OutlinedButton(
                                    enabled = state.isRunning,
                                    onClick = { companionServer.regeneratePairingCode() },
                                    shape = RoundedCornerShape(8.dp)
                                ) {
                                    Icon(Icons.Rounded.Refresh, null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("Regenerate")
                                }
                                OutlinedButton(
                                    enabled = state.isRunning && state.pairingQrUri.isNotBlank(),
                                    onClick = {
                                        clipboard.setText(AnnotatedString(state.pairingQrUri))
                                        actionStatus = "Copied pairing URI to clipboard."
                                    },
                                    shape = RoundedCornerShape(8.dp)
                                ) {
                                    Text("Copy URI")
                                }
                                OutlinedButton(
                                    enabled = state.isRunning && state.pairingQrUri.isNotBlank(),
                                    onClick = {
                                        val size = 512
                                        val border = 32
                                        val matrix = QRCodeWriter().encode(state.pairingQrUri, BarcodeFormat.QR_CODE, size - border * 2, size - border * 2)
                                        val img = BufferedImage(size, size, BufferedImage.TYPE_INT_RGB).apply {
                                            val g = createGraphics()
                                            g.color = java.awt.Color.WHITE
                                            g.fillRect(0, 0, size, size)
                                            g.dispose()
                                            for (y in 0 until matrix.height) {
                                                for (x in 0 until matrix.width) {
                                                    if (matrix[x, y]) setRGB(x + border, y + border, 0xFF000000.toInt())
                                                }
                                            }
                                        }
                                        val outFile = File(userStore.getAppDir(), "kotatsu_pairing_qr.png")
                                        javax.imageio.ImageIO.write(img, "png", outFile)
                                        actionStatus = "Saved pairing QR PNG: ${outFile.absolutePath}"
                                    },
                                    shape = RoundedCornerShape(8.dp)
                                ) {
                                    Text("Save QR PNG")
                                }
                            }
                        }
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = pcNameInput,
                            onValueChange = { pcNameInput = it },
                            label = { Text("PC Device Name") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        Button(
                            enabled = pcNameInput.isNotBlank() && pcNameInput.trim() != state.pcName,
                            onClick = {
                                companionServer.updatePcName(pcNameInput)
                                actionStatus = "Updated PC name to \"${pcNameInput.trim()}\"."
                            },
                            shape = RoundedCornerShape(8.dp)
                        ) {
                            Text("Save")
                        }
                    }
                }
            }

            // Paired Devices & Policy Card
            Surface(
                modifier = Modifier.weight(0.9f),
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "Paired Devices (${activePairedDevices.size})",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        if (state.lastSyncAt > 0L) {
                            Text(
                                "Last sync: ${formatCompanionTimestamp(state.lastSyncAt)}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }

                    if (state.pairedDevices.isEmpty()) {
                        Text(
                            "No Android devices paired yet. Open Kotatsu Companion on your phone and scan the QR code or enter the pairing code.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        state.pairedDevices.forEach { dev ->
                            val onlineRecent = !dev.isRevoked && (nowMs - dev.lastSeenAt) < 120_000L
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = MaterialTheme.colorScheme.surfaceContainer,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier.padding(10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    Icon(
                                        Icons.Rounded.PhoneAndroid,
                                        contentDescription = null,
                                        tint = when {
                                            dev.isRevoked -> MaterialTheme.colorScheme.error
                                            onlineRecent -> MaterialTheme.colorScheme.primary
                                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                                        }
                                    )
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = dev.deviceName,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        val statusLabel = when {
                                            dev.isRevoked -> "Disconnected (Revoked)"
                                            onlineRecent -> "Connected recently • ${dev.lastAddress ?: "LAN"}"
                                            else -> "Paired • Last seen ${formatCompanionTimestamp(dev.lastSeenAt)}"
                                        }
                                        Text(
                                            statusLabel,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = if (dev.isRevoked) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    if (!dev.isRevoked) {
                                        OutlinedButton(
                                            onClick = { companionServer.disconnectDevice(dev.deviceId) },
                                            shape = RoundedCornerShape(8.dp)
                                        ) {
                                            Text("Disconnect")
                                        }
                                    }
                                    IconButton(onClick = { companionServer.forgetDevice(dev.deviceId) }) {
                                        Icon(Icons.Rounded.DeleteOutline, contentDescription = "Forget device")
                                    }
                                }
                            }
                        }
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))

                    Text("Sync Destination & Auto-Sync", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                    val firstMobileName = activePairedDevices.firstOrNull()?.deviceName ?: "Paired Mobile"
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(
                            "ASK" to "Ask Each Time",
                            "PEER_DEVICE" to "Sync to $firstMobileName",
                            "LOCAL_ONLY" to "Save on PC Only"
                        ).forEach { (modeKey, modeLabel) ->
                            FilterChip(
                                selected = appSettings.syncTargetMode == modeKey,
                                onClick = { onSettingsChanged(appSettings.copy(syncTargetMode = modeKey)) },
                                label = { Text(modeLabel) }
                            )
                        }
                    }
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Auto-Sync with Paired Device & Cloud", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
                            Text("Automatically sync progress and AES-256 encrypted sync bundles when paired or signed in", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Switch(
                            checked = appSettings.autoSyncPairedDevice,
                            onCheckedChange = { onSettingsChanged(appSettings.copy(autoSyncPairedDevice = it)) }
                        )
                    }
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Encrypt & Share Cloud/Library on Pairing", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
                            Text("Allows seamless encrypted handoff to your mobile at pairing or sync time", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Switch(
                            checked = appSettings.encryptedCloudShareOnPair,
                            onCheckedChange = { onSettingsChanged(appSettings.copy(encryptedCloudShareOnPair = it)) }
                        )
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))

                    Text("Duplicate Transfer Policy", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf("ASK" to "Ask", "REPLACE" to "Replace", "SKIP" to "Skip").forEach { (key, label) ->
                            FilterChip(
                                selected = appSettings.companionDuplicatePolicy == key,
                                onClick = { onSettingsChanged(appSettings.copy(companionDuplicatePolicy = key)) },
                                label = { Text(label) }
                            )
                        }
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))

                    val apkUrl = releaseLinks?.apkUrl ?: CompanionReleaseLinks.RELEASES_LATEST_URL
                    val apkQr = remember(apkUrl) { generateQrImageBitmap(apkUrl, 180) }
                    Text("Get Android Companion App", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (apkQr != null) {
                            Surface(color = Color.White, shape = RoundedCornerShape(8.dp), modifier = Modifier.size(84.dp)) {
                                Image(bitmap = apkQr, contentDescription = "Android APK QR", modifier = Modifier.fillMaxSize().padding(4.dp))
                            }
                        }
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                releaseLinks?.versionTag?.takeIf { it.isNotBlank() }?.let { "Latest Release: $it" }
                                    ?: "Scan QR with your phone camera or download the matching Android APK:",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Button(
                                    onClick = { openUrlCrossPlatform(apkUrl) },
                                    shape = RoundedCornerShape(8.dp)
                                ) { Text("Download Android APK") }
                                OutlinedButton(
                                    onClick = { openUrlCrossPlatform(CompanionReleaseLinks.RELEASES_LATEST_URL) },
                                    shape = RoundedCornerShape(8.dp)
                                ) { Text("All Releases") }
                            }
                        }
                    }
                }
            }
        }

        // Sync Conflicts Card (shown whenever conflicts exist)
        if (state.conflicts.isNotEmpty()) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.55f),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.tertiary.copy(alpha = 0.5f))
            ) {
                Column(modifier = Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        "Reading Sync Conflicts (${state.conflicts.size})",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    state.conflicts.forEach { c ->
                        Surface(shape = RoundedCornerShape(8.dp), color = MaterialTheme.colorScheme.surface) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(c.mangaTitle, fontWeight = FontWeight.Bold)
                                    Text(
                                        "PC: Ch. ${c.localRecord.chapterNumber} Page ${c.localRecord.pageIndex + 1} (${formatCompanionTimestamp(c.localRecord.updatedAt)})",
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                    Text(
                                        "${c.remoteRecord.deviceName.ifBlank { "Android" }}: Ch. ${c.remoteRecord.chapterNumber} Page ${c.remoteRecord.pageIndex + 1} (${formatCompanionTimestamp(c.remoteRecord.updatedAt)})",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }
                                OutlinedButton(onClick = { companionServer.resolveConflict(c.conflictId, useAndroidRemote = false) }) {
                                    Text("Keep PC")
                                }
                                Button(onClick = { companionServer.resolveConflict(c.conflictId, useAndroidRemote = true) }) {
                                    Text("Use Android")
                                }
                            }
                        }
                    }
                }
            }
        }

        // Send Manga & CBZ to Android Card
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
        ) {
            Column(modifier = Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column {
                        Text(
                            "Send Downloaded / Imported Manga & CBZ to Android",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            "${catalog.size} offline title(s) ready in library",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { catalogRefreshTick++ }, shape = RoundedCornerShape(8.dp)) {
                            Icon(Icons.Rounded.Refresh, null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Refresh")
                        }
                        OutlinedButton(
                            enabled = activePairedDevices.isNotEmpty() && state.isRunning,
                            onClick = {
                                val target = selectedDeviceId.ifBlank { activePairedDevices.firstOrNull()?.deviceId.orEmpty() }
                                if (target.isNotBlank()) {
                                    val dialog = FileDialog(null as Frame?, "Select CBZ / ZIP to Send to Android", FileDialog.LOAD)
                                    dialog.setFilenameFilter { _, name ->
                                        name.endsWith(".cbz", ignoreCase = true) || name.endsWith(".zip", ignoreCase = true)
                                    }
                                    dialog.isVisible = true
                                    val d = dialog.directory
                                    val f = dialog.file
                                    if (d != null && f != null) {
                                        companionServer.queueExternalCbzToDevice(
                                            cbzFile = File(d, f),
                                            targetDeviceId = target,
                                            duplicatePolicy = appSettings.companionDuplicatePolicy
                                        )
                                        actionStatus = "Queued \"$f\" for transfer to Android."
                                    }
                                }
                            },
                            shape = RoundedCornerShape(8.dp)
                        ) {
                            Icon(Icons.Rounded.FolderOpen, null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Pick .cbz File...")
                        }
                        val chosenKeys = selectedChapters.filterValues { it }.keys.toList()
                        Button(
                            enabled = activePairedDevices.isNotEmpty() && state.isRunning && chosenKeys.isNotEmpty(),
                            onClick = {
                                val target = selectedDeviceId.ifBlank { activePairedDevices.first().deviceId }
                                chosenKeys.forEach { (mId, chId) ->
                                    companionServer.queueSendChapterToDevice(
                                        mangaId = mId,
                                        chapterId = chId,
                                        targetDeviceId = target,
                                        duplicatePolicy = appSettings.companionDuplicatePolicy
                                    )
                                }
                                selectedChapters.clear()
                                actionStatus = "Queued ${chosenKeys.size} chapter(s) for transfer."
                            },
                            shape = RoundedCornerShape(8.dp)
                        ) {
                            Icon(Icons.Rounded.Send, null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Send Selected (${chosenKeys.size})")
                        }
                    }
                }

                if (activePairedDevices.size > 1) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("Target device:", style = MaterialTheme.typography.labelMedium)
                        activePairedDevices.forEach { dev ->
                            FilterChip(
                                selected = selectedDeviceId == dev.deviceId,
                                onClick = { selectedDeviceId = dev.deviceId },
                                label = { Text(dev.deviceName) }
                            )
                        }
                    }
                }

                if (catalog.isEmpty()) {
                    Text(
                        "No downloaded or imported manga chapters yet. Download or import CBZ files first to share with Android.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        catalog.forEach { manga ->
                            var expanded by remember(manga.mangaId) { mutableStateOf(false) }
                            Surface(shape = RoundedCornerShape(8.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
                                Column(modifier = Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth().clickable { expanded = !expanded },
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(manga.title, fontWeight = FontWeight.SemiBold)
                                            Text(
                                                "${manga.totalChaptersDownloaded} chapter(s) • ${formatCompanionBytes(manga.totalSizeBytes)} • ${manga.sourceName}",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                            val allSelected = manga.chapters.isNotEmpty() && manga.chapters.all {
                                                selectedChapters[manga.mangaId to it.chapterId] == true
                                            }
                                            TextButton(onClick = {
                                                val nextVal = !allSelected
                                                manga.chapters.forEach { ch ->
                                                    selectedChapters[manga.mangaId to ch.chapterId] = nextVal
                                                }
                                            }) {
                                                Text(if (allSelected) "Deselect All" else "Select All")
                                            }
                                            Icon(
                                                if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                                                contentDescription = null
                                            )
                                        }
                                    }

                                    if (expanded) {
                                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f))
                                        manga.chapters.forEach { ch ->
                                            val key = manga.mangaId to ch.chapterId
                                            val checked = selectedChapters[key] == true
                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .clip(RoundedCornerShape(6.dp))
                                                    .clickable { selectedChapters[key] = !checked }
                                                    .padding(horizontal = 4.dp, vertical = 4.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                                            ) {
                                                Checkbox(checked = checked, onCheckedChange = { selectedChapters[key] = it })
                                                Text(
                                                    ch.title,
                                                    modifier = Modifier.weight(1f),
                                                    style = MaterialTheme.typography.bodySmall,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                                if (ch.hasColorizedPages) {
                                                    Surface(
                                                        color = MaterialTheme.colorScheme.primaryContainer,
                                                        shape = RoundedCornerShape(6.dp)
                                                    ) {
                                                        Text(
                                                            "AI Colored",
                                                            style = MaterialTheme.typography.labelSmall,
                                                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                                                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                                        )
                                                    }
                                                }
                                                Text(
                                                    "${ch.pageCount}p • ${formatCompanionBytes(ch.sizeBytes)}",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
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

        // Transfers Queue & History Card
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
        ) {
            Column(modifier = Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "Companion Transfers (${state.transfers.size})",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    if (state.transfers.any { it.state in setOf("COMPLETED", "FAILED", "CANCELLED", "SKIPPED_DUPLICATE") }) {
                        TextButton(onClick = { companionServer.clearFinishedTransfers() }) {
                            Text("Clear Finished")
                        }
                    }
                }

                if (state.transfers.isEmpty()) {
                    Text(
                        "No active or recent CBZ transfers between Windows and Android.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    state.transfers.forEach { tr ->
                        Surface(shape = RoundedCornerShape(8.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
                            Column(modifier = Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        val dirBadge = if (tr.direction == DesktopTransferDirection.WINDOWS_TO_ANDROID) "PC → Android" else "Android → PC"
                                        Text("$dirBadge • ${tr.title}", fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        val speedText = if (tr.speedBytesPerSec > 0L) "${formatCompanionBytes(tr.speedBytesPerSec)}/s" else ""
                                        val etaText = if (tr.etaSeconds >= 0L && tr.state == "TRANSFERRING") "ETA ${tr.etaSeconds}s" else ""
                                        val metaLine = listOf(
                                            tr.state,
                                            "${formatCompanionBytes(tr.transferredBytes)} / ${formatCompanionBytes(tr.totalBytes)}",
                                            speedText,
                                            etaText,
                                            tr.deviceName
                                        ).filter { it.isNotBlank() }.joinToString(" • ")
                                        Text(
                                            metaLine,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = if (tr.state == "FAILED") MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                        tr.errorMessage?.let { err ->
                                            Text(err, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                                        }
                                    }
                                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        when (tr.state) {
                                            "TRANSFERRING", "QUEUED", "PREPARING" -> {
                                                OutlinedButton(onClick = { companionServer.pauseTransfer(tr.transferId) }) { Text("Pause") }
                                                OutlinedButton(onClick = { companionServer.cancelTransfer(tr.transferId) }) { Text("Cancel") }
                                            }
                                            "PAUSED", "FAILED" -> {
                                                Button(onClick = { companionServer.resumeTransfer(tr.transferId) }) { Text(if (tr.state == "FAILED") "Retry" else "Resume") }
                                                OutlinedButton(onClick = { companionServer.cancelTransfer(tr.transferId) }) { Text("Cancel") }
                                            }
                                        }
                                    }
                                }
                                if (tr.state in setOf("TRANSFERRING", "PAUSED", "QUEUED", "PREPARING")) {
                                    LinearProgressIndicator(
                                        progress = { tr.progress },
                                        modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp))
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        if (pcTranslationServer != null) {
            PcTranslationServerCard(
                server = pcTranslationServer,
                appSettings = appSettings,
                onSettingsChanged = onSettingsChanged,
                onCopy = { txt -> clipboard.setText(AnnotatedString(txt)) }
            )
        }
    }
}

@Composable
private fun PcTranslationServerCard(
    server: PcTranslationServer,
    appSettings: AppSettings,
    onSettingsChanged: (AppSettings) -> Unit,
    onCopy: (String) -> Unit
) {
    val st by server.state.collectAsState()
    var portDraft by remember(appSettings.translationServerPort) { mutableStateOf(appSettings.translationServerPort.toString()) }
    var tokenDraft by remember(appSettings.translationServerToken) { mutableStateOf(appSettings.translationServerToken) }
    var backendUrlDraft by remember(appSettings.translationServerBackendUrl) { mutableStateOf(appSettings.translationServerBackendUrl) }
    var backendModelDraft by remember(appSettings.translationServerBackendModel) { mutableStateOf(appSettings.translationServerBackendModel) }
    var backendKeyDraft by remember(appSettings.translationServerBackendApiKey) { mutableStateOf(appSettings.translationServerBackendApiKey) }

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.25f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("PC Hardware AI & Translation Server", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Text(
                        if (st.isRunning) "Standalone server running on ${st.bindHost}:${st.port} • ${st.requestCount} req(s) • Paired HTTPS offload (Color + Translate) also active!"
                        else "Paired Android phones automatically use PC Colorization & Translation over Companion HTTPS on Wi-Fi / Hotspot. Start below only if you also want standalone HTTP :${portDraft.ifBlank { "8780" }}.",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (st.isRunning) Color(0xFF2AA876) else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Button(onClick = {
                    val p = portDraft.toIntOrNull()?.coerceIn(1024, 65000) ?: PcTranslationServerConfig.DEFAULT_PORT
                    val cfg = PcTranslationServerConfig(
                        bindLan = appSettings.translationServerBindLan,
                        port = p,
                        authToken = tokenDraft.trim(),
                        backendEndpoint = backendUrlDraft.trim(),
                        backendModel = backendModelDraft.trim().ifBlank { "gpt-4o-mini" },
                        backendApiKey = backendKeyDraft.trim()
                    )
                    if (st.isRunning) {
                        server.stop()
                        onSettingsChanged(appSettings.copy(translationServerEnabled = false))
                    } else {
                        onSettingsChanged(
                            appSettings.copy(
                                translationServerEnabled = true,
                                translationServerPort = p,
                                translationServerToken = cfg.authToken,
                                translationServerBackendUrl = cfg.backendEndpoint,
                                translationServerBackendModel = cfg.backendModel,
                                translationServerBackendApiKey = cfg.backendApiKey
                            )
                        )
                        server.start(cfg)
                    }
                }) {
                    Text(if (st.isRunning) "Stop" else "Start")
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                FilterChip(
                    selected = !appSettings.translationServerBindLan,
                    onClick = {
                        val next = appSettings.copy(translationServerBindLan = false)
                        onSettingsChanged(next)
                        server.updateConfigWhileRunning(server.loadConfigFromStore().copy(bindLan = false))
                    },
                    label = { Text("Localhost (127.0.0.1)") }
                )
                FilterChip(
                    selected = appSettings.translationServerBindLan,
                    onClick = {
                        val next = appSettings.copy(translationServerBindLan = true)
                        onSettingsChanged(next)
                        server.updateConfigWhileRunning(server.loadConfigFromStore().copy(bindLan = true))
                    },
                    label = { Text("LAN (Wi-Fi / Hotspot)") }
                )
                OutlinedTextField(
                    value = portDraft,
                    onValueChange = { portDraft = it.filter(Char::isDigit).take(5) },
                    label = { Text("Port") },
                    singleLine = true,
                    modifier = Modifier.width(100.dp)
                )
            }

            if (st.lanIps.isNotEmpty()) {
                val lanUrl = "http://${st.lanIps.first()}:${portDraft.ifBlank { "8780" }}"
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Android URL: $lanUrl", style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                    TextButton(onClick = { onCopy(lanUrl) }) { Text("Copy") }
                }
                Text(
                    "Note: Windows Firewall is never modified automatically. Allow TCP ${portDraft.ifBlank { "8780" }} on Private networks only if Android cannot connect.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = tokenDraft,
                    onValueChange = { tokenDraft = it },
                    label = { Text("Bearer Token (recommended; required on LAN)") },
                    singleLine = true,
                    modifier = Modifier.weight(1f)
                )
                OutlinedButton(onClick = { tokenDraft = PcTranslationServer.generateToken() }) { Text("Generate") }
                if (tokenDraft.isNotBlank()) {
                    TextButton(onClick = { onCopy(tokenDraft) }) { Text("Copy") }
                }
            }
            if (appSettings.translationServerBindLan) {
                Text(
                    "Security notice: Legacy standalone :${portDraft.ifBlank { "8780" }} LAN mode uses unencrypted HTTP. Prefer paired Companion HTTPS (:8443) for phone-to-PC AI offload over Wi-Fi.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.tertiary
                )
            }

            Text("Optional PC Translation Backend (Ollama / LM Studio / OpenAI-Compatible)", style = MaterialTheme.typography.labelMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = backendUrlDraft,
                    onValueChange = { backendUrlDraft = it },
                    label = { Text("Endpoint (e.g. http://127.0.0.1:11434/v1/chat/completions)") },
                    singleLine = true,
                    modifier = Modifier.weight(1f)
                )
                OutlinedTextField(
                    value = backendModelDraft,
                    onValueChange = { backendModelDraft = it },
                    label = { Text("Model") },
                    singleLine = true,
                    modifier = Modifier.width(160.dp)
                )
            }
            OutlinedTextField(
                value = backendKeyDraft,
                onValueChange = { backendKeyDraft = it },
                label = { Text("Backend API Key (optional)") },
                visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            st.lastError?.let { err ->
                Text("Error: $err", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
            }
            if (st.activeJobs.isNotEmpty()) {
                Text("Jobs (${st.activeJobs.size})", style = MaterialTheme.typography.labelMedium)
                st.activeJobs.take(5).forEach { job ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("${job.jobId} • ${job.state} (${job.completedPages}/${job.totalPages})", style = MaterialTheme.typography.bodySmall)
                        if (job.state == "RUNNING" || job.state == "QUEUED") {
                            TextButton(onClick = { server.cancelJob(job.jobId) }) { Text("Cancel") }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun SendToAndroidDialog(
    mangaId: Long,
    mangaTitle: String,
    chapterIds: List<Long>,
    companionServer: WindowsCompanionServer,
    duplicatePolicy: String,
    onDismiss: () -> Unit,
    onSent: (String) -> Unit
) {
    val state by companionServer.uiState.collectAsState()
    val devices = remember(state.pairedDevices) { state.pairedDevices.filterNot { it.isRevoked } }
    var selectedDevId by remember(devices) { mutableStateOf(devices.firstOrNull()?.deviceId.orEmpty()) }
    var chosenPolicy by remember(duplicatePolicy) { mutableStateOf(duplicatePolicy) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Send to Android Companion") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("\"$mangaTitle\" (${chapterIds.size} chapter(s))", fontWeight = FontWeight.SemiBold)
                if (!state.isRunning) {
                    Text("Companion HTTPS server is stopped. Start it first under Devices.", color = MaterialTheme.colorScheme.error)
                } else if (devices.isEmpty()) {
                    Text("No paired Android device found. Pair your Android phone in the Devices tab first.")
                } else {
                    Text("Select Paired Device", style = MaterialTheme.typography.labelLarge)
                    devices.forEach { d ->
                        Row(
                            modifier = Modifier.fillMaxWidth().clickable { selectedDevId = d.deviceId },
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(selected = selectedDevId == d.deviceId, onClick = { selectedDevId = d.deviceId })
                            Column {
                                Text(d.deviceName, fontWeight = FontWeight.Medium)
                                Text(d.lastAddress ?: "Wi-Fi", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                    Text("If Duplicate Exists", style = MaterialTheme.typography.labelLarge)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("ASK" to "Ask", "REPLACE" to "Replace", "SKIP" to "Skip").forEach { (k, label) ->
                            FilterChip(selected = chosenPolicy == k, onClick = { chosenPolicy = k }, label = { Text(label) })
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                enabled = state.isRunning && selectedDevId.isNotBlank() && chapterIds.isNotEmpty(),
                onClick = {
                    chapterIds.forEach { chId ->
                        companionServer.queueSendChapterToDevice(mangaId, chId, selectedDevId, chosenPolicy)
                    }
                    onSent("Queued ${chapterIds.size} chapter(s) of \"$mangaTitle\" for Android.")
                    onDismiss()
                }
            ) {
                Text("Send Now")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        }
    )
}
