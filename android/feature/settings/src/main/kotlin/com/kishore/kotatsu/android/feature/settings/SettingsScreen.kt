package com.kishore.kotatsu.android.feature.settings

import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.kishore.kotatsu.android.core.ai.AndroidColorizationManager
import com.kishore.kotatsu.android.core.common.*
import com.kishore.kotatsu.android.core.database.KotatsuAndroidDatabase
import com.kishore.kotatsu.android.core.design.*
import com.kishore.kotatsu.android.core.downloads.DownloadRepository
import com.kishore.kotatsu.android.core.network.AndroidNetworkStack
import com.kishore.kotatsu.android.core.sync.TransferManager
import com.kishore.kotatsu.companion.core.CompanionReleaseLinks
import com.kishore.kotatsu.companion.core.ReleaseDownloadLinks
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private enum class ThemeColorSlot(val label: String) {
    PRIMARY("Primary Accent"),
    SECONDARY("Secondary Accent"),
    BACKGROUND("App Background"),
    SURFACE("Surface"),
    CARD("Card Surface"),
    NAV_BAR("Navigation Bar"),
    READER_BG("Reader Background"),
    READER_CONTROLS("Reader Controls")
}

private val PRESET_SWATCHES = listOf(
    "#FF6B4A", "#56CCF2", "#3E8EF7", "#8B5CF6", "#EC4899",
    "#2AA876", "#F59E0B", "#E11D48", "#06B6D4", "#0B0E14",
    "#000000", "#101520", "#192030", "#0B132B", "#F8F6F2", "#FFFFFF"
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    db: KotatsuAndroidDatabase,
    networkStack: AndroidNetworkStack,
    downloadRepo: DownloadRepository,
    colorManager: AndroidColorizationManager,
    transferManager: TransferManager? = null,
    onOpenCategories: () -> Unit,
    onOpenDevices: () -> Unit,
    onOpenAbout: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val settings by db.settings.collectAsState()
    val mangaList by db.mangaList.collectAsState()
    val history by db.historyEntries.collectAsState()
    val pairedPcs by db.pairedPcs.collectAsState()

    var statusBanner by remember { mutableStateOf<String?>(null) }
    var flareTestResult by remember { mutableStateOf<String?>(null) }
    var showCustomThemeEditor by remember(settings.themeMode) {
        mutableStateOf(settings.themeMode == AndroidThemeMode.CUSTOM)
    }
    var selectedSlot by remember { mutableStateOf(ThemeColorSlot.PRIMARY) }
    var hexDraft by remember(selectedSlot, settings.themeMode) {
        mutableStateOf(
            argbLongToHexString(
                when (selectedSlot) {
                    ThemeColorSlot.PRIMARY -> settings.customPrimaryColorHex
                    ThemeColorSlot.SECONDARY -> settings.customSecondaryColorHex
                    ThemeColorSlot.BACKGROUND -> settings.customBackgroundColorHex
                    ThemeColorSlot.SURFACE -> settings.customSurfaceColorHex
                    ThemeColorSlot.CARD -> settings.customCardColorHex
                    ThemeColorSlot.NAV_BAR -> settings.customNavBarColorHex
                    ThemeColorSlot.READER_BG -> settings.customReaderBgHex
                    ThemeColorSlot.READER_CONTROLS -> settings.customReaderControlsHex
                }
            )
        )
    }

    val exportBkZipLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/zip")
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            runCatching {
                val tmp = File(context.cacheDir, "kotatsu_backup_${System.currentTimeMillis()}.bk.zip")
                withContext(Dispatchers.IO) {
                    db.exportBackupBkZip(tmp)
                    context.contentResolver.openOutputStream(uri)?.use { out ->
                        tmp.inputStream().use { it.copyTo(out) }
                    }
                    tmp.delete()
                }
            }.onSuccess {
                statusBanner = "Exported Kotatsu backup (.bk.zip) successfully."
            }.onFailure {
                statusBanner = "Backup export failed: ${it.message}"
            }
        }
    }

    val importBackupLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val bytes = withContext(Dispatchers.IO) {
                context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            }
            if (bytes != null) {
                db.importBackupRaw(bytes)
                    .onSuccess { count -> statusBanner = "Restored $count manga series from backup." }
                    .onFailure { statusBanner = "Restore failed: ${it.message}" }
            }
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Text("Settings", style = MaterialTheme.typography.headlineMedium)
        }

        if (statusBanner != null) {
            item {
                EditorialCard {
                    Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text(statusBanner.orEmpty(), style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                        TextButton(onClick = { statusBanner = null }) { Text("OK") }
                    }
                }
            }
        }

        item {
            fun slotArgb(slot: ThemeColorSlot): Long = when (slot) {
                ThemeColorSlot.PRIMARY -> settings.customPrimaryColorHex
                ThemeColorSlot.SECONDARY -> settings.customSecondaryColorHex
                ThemeColorSlot.BACKGROUND -> settings.customBackgroundColorHex
                ThemeColorSlot.SURFACE -> settings.customSurfaceColorHex
                ThemeColorSlot.CARD -> settings.customCardColorHex
                ThemeColorSlot.NAV_BAR -> settings.customNavBarColorHex
                ThemeColorSlot.READER_BG -> settings.customReaderBgHex
                ThemeColorSlot.READER_CONTROLS -> settings.customReaderControlsHex
            }

            fun slotHex(slot: ThemeColorSlot): String =
                argbLongToHexString(slotArgb(slot), includeAlpha = slot == ThemeColorSlot.READER_CONTROLS)

            fun applySlotColor(slot: ThemeColorSlot, hex: String) {
                val argb = parseHexColorToArgbLong(hex) ?: return
                val updated = when (slot) {
                    ThemeColorSlot.PRIMARY -> settings.copy(themeModeName = AndroidThemeMode.CUSTOM.name, customPrimaryColorHex = argb)
                    ThemeColorSlot.SECONDARY -> settings.copy(themeModeName = AndroidThemeMode.CUSTOM.name, customSecondaryColorHex = argb)
                    ThemeColorSlot.BACKGROUND -> settings.copy(themeModeName = AndroidThemeMode.CUSTOM.name, customBackgroundColorHex = argb)
                    ThemeColorSlot.SURFACE -> settings.copy(themeModeName = AndroidThemeMode.CUSTOM.name, customSurfaceColorHex = argb)
                    ThemeColorSlot.CARD -> settings.copy(themeModeName = AndroidThemeMode.CUSTOM.name, customCardColorHex = argb)
                    ThemeColorSlot.NAV_BAR -> settings.copy(themeModeName = AndroidThemeMode.CUSTOM.name, customNavBarColorHex = argb)
                    ThemeColorSlot.READER_BG -> settings.copy(themeModeName = AndroidThemeMode.CUSTOM.name, customReaderBgHex = argb)
                    ThemeColorSlot.READER_CONTROLS -> settings.copy(themeModeName = AndroidThemeMode.CUSTOM.name, customReaderControlsHex = argb)
                }
                db.updateSettings(updated)
            }

            EditorialCard {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("Appearance & Theme", style = MaterialTheme.typography.titleMedium)
                        TextButton(onClick = { showCustomThemeEditor = !showCustomThemeEditor }) {
                            Text(if (showCustomThemeEditor) "Hide Editor" else "Custom Editor")
                        }
                    }
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(AndroidThemeMode.entries) { mode ->
                            FilterChip(
                                selected = settings.themeMode == mode,
                                onClick = {
                                    db.updateSettings(
                                        settings.copy(
                                            themeModeName = mode.name,
                                            followWindowsTheme = mode == AndroidThemeMode.WINDOWS_SYNCED
                                        )
                                    )
                                    if (mode == AndroidThemeMode.CUSTOM) showCustomThemeEditor = true
                                },
                                label = { Text(mode.label) }
                            )
                        }
                    }
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(AndroidVisualStyle.entries) { st ->
                            FilterChip(
                                selected = settings.visualStyle == st,
                                onClick = { db.updateSettings(settings.copy(visualStyleName = st.name)) },
                                label = { Text(st.label) }
                            )
                        }
                    }

                    HorizontalDivider()
                    Text("Windows Desktop Theme Sync", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                    val syncedWin = settings.syncedWindowsTheme
                    if (syncedWin != null) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Box(
                                modifier = Modifier
                                    .size(14.dp)
                                    .clip(CircleShape)
                                    .background(Color(syncedWin.primaryColorHex.toInt()))
                            )
                            val winDark = !syncedWin.themeMode.equals("LIGHT", ignoreCase = true) &&
                                (!syncedWin.themeMode.equals("SYSTEM", ignoreCase = true) || syncedWin.isSystemDark)
                            Text(
                                "Last synced Windows theme: ${syncedWin.themeMode} (${if (winDark) "Dark" else "Light"})",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    ToggleRow("Follow Windows Desktop Theme", settings.followWindowsTheme) { on ->
                        db.updateSettings(
                            settings.copy(
                                followWindowsTheme = on,
                                themeModeName = if (on) AndroidThemeMode.WINDOWS_SYNCED.name else AndroidThemeMode.DARK.name
                            )
                        )
                    }
                    ToggleRow("Sync Windows Accent Color", settings.syncWindowsAccent) { on ->
                        db.updateSettings(settings.copy(syncWindowsAccent = on))
                    }
                    ToggleRow("Auto-Sync Windows Theme on Connect", settings.autoSyncWindowsTheme) { on ->
                        db.updateSettings(settings.copy(autoSyncWindowsTheme = on, syncWindowsThemeOnConnect = on))
                    }
                    val activePc = pairedPcs.firstOrNull { it.isActive }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            enabled = activePc != null && transferManager != null,
                            onClick = {
                                val pc = activePc ?: return@OutlinedButton
                                val tm = transferManager ?: return@OutlinedButton
                                scope.launch {
                                    tm.api.fetchWindowsTheme(pc)
                                        .onSuccess { dto -> statusBanner = "Synced Windows theme: ${dto.themeMode}" }
                                        .onFailure { statusBanner = "Theme sync failed: ${it.message}" }
                                }
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(if (activePc != null) "Sync Windows Theme Now" else "No Active PC")
                        }
                        if (activePc == null) {
                            TextButton(onClick = onOpenDevices) { Text("Pair PC") }
                        }
                    }

                    if (showCustomThemeEditor) {
                        HorizontalDivider()
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text("Custom Theme Studio (8 Slots)", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                            TextButton(onClick = {
                                db.updateSettings(
                                    settings.copy(
                                        themeModeName = AndroidThemeMode.CUSTOM.name,
                                        customPrimaryColorHex = 0xFFFF6B4AL,
                                        customSecondaryColorHex = 0xFF56CCF2L,
                                        customBackgroundColorHex = 0xFF0B0E14L,
                                        customSurfaceColorHex = 0xFF101520L,
                                        customCardColorHex = 0xFF192030L,
                                        customNavBarColorHex = 0xFF101520L,
                                        customReaderBgHex = 0xFF000000L,
                                        customReaderControlsHex = 0xD4000000L
                                    )
                                )
                                hexDraft = slotHex(selectedSlot)
                                statusBanner = "Reset custom theme colors to defaults."
                            }) { Text("Reset Defaults") }
                        }

                        // Live Theme Preview Strip
                        val prevPrimary = Color(settings.customPrimaryColorHex.toInt())
                        val prevBg = Color(settings.customBackgroundColorHex.toInt())
                        val prevCard = Color(settings.customCardColorHex.toInt())
                        Surface(
                            color = prevBg,
                            shape = RoundedCornerShape(12.dp),
                            border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("Live Preview", style = MaterialTheme.typography.labelSmall, color = prevPrimary)
                                Surface(color = prevCard, shape = RoundedCornerShape(8.dp), modifier = Modifier.fillMaxWidth()) {
                                    Row(Modifier.padding(10.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                        Text("Sample Manga Card", style = MaterialTheme.typography.bodySmall, color = if (prevCard.luminance() > 0.45f) Color.Black else Color.White)
                                        Surface(color = prevPrimary, shape = RoundedCornerShape(6.dp)) {
                                            Text("Accent", style = MaterialTheme.typography.labelSmall, color = Color.White, modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp))
                                        }
                                    }
                                }
                            }
                        }

                        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            items(ThemeColorSlot.entries) { slot ->
                                val slotColor = parseHexColorOrNull(slotHex(slot)) ?: MaterialTheme.colorScheme.primary
                                FilterChip(
                                    selected = selectedSlot == slot,
                                    onClick = {
                                        selectedSlot = slot
                                        hexDraft = slotHex(slot)
                                    },
                                    leadingIcon = {
                                        Box(
                                            Modifier
                                                .size(14.dp)
                                                .clip(CircleShape)
                                                .background(slotColor)
                                                .border(1.dp, Color.White.copy(alpha = 0.45f), CircleShape)
                                        )
                                    },
                                    label = { Text(slot.label) }
                                )
                            }
                        }

                        @OptIn(ExperimentalLayoutApi::class)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            PRESET_SWATCHES.forEach { hex ->
                                val c = parseHexColorOrNull(hex) ?: Color.Gray
                                val active = slotHex(selectedSlot).equals(hex, ignoreCase = true)
                                Box(
                                    modifier = Modifier
                                        .size(30.dp)
                                        .clip(CircleShape)
                                        .background(c)
                                        .border(if (active) 2.5.dp else 1.dp, if (active) MaterialTheme.colorScheme.primary else Color.Gray.copy(alpha = 0.5f), CircleShape)
                                        .clickable {
                                            hexDraft = hex
                                            applySlotColor(selectedSlot, hex)
                                        }
                                )
                            }
                        }

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            OutlinedTextField(
                                value = hexDraft,
                                onValueChange = { input ->
                                    hexDraft = input.uppercase().take(9)
                                    if (parseHexColorOrNull(hexDraft) != null) {
                                        applySlotColor(selectedSlot, hexDraft)
                                    }
                                },
                                label = { Text("${selectedSlot.label} HEX") },
                                placeholder = { Text("#FF6B4A") },
                                singleLine = true,
                                textStyle = LocalTextStyle.current.copy(fontFamily = FontFamily.Monospace),
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }

                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        ToggleRow("Dynamic Wallpaper Color (Material You)", settings.useDynamicColor) {
                            db.updateSettings(settings.copy(useDynamicColor = it))
                        }
                    }
                    ToggleRow("Reduced Motion", settings.reducedMotion) {
                        db.updateSettings(settings.copy(reducedMotion = it))
                    }
                }
            }
        }

        item {
            EditorialCard {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Reader Defaults", style = MaterialTheme.typography.titleMedium)
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(AndroidReaderMode.entries) { mode ->
                            FilterChip(
                                selected = settings.defaultReaderMode == mode.name,
                                onClick = { db.updateSettings(settings.copy(defaultReaderMode = mode.name)) },
                                label = { Text(mode.label) }
                            )
                        }
                    }
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(AndroidReaderBackground.entries) { bg ->
                            FilterChip(
                                selected = settings.readerBackgroundName == bg.name,
                                onClick = { db.updateSettings(settings.copy(readerBackgroundName = bg.name)) },
                                label = { Text(bg.label) }
                            )
                        }
                    }
                    ToggleRow("Auto-Webtoon for Manhwa & Manhua", settings.autoWebtoonForManhwaManhua) {
                        db.updateSettings(settings.copy(autoWebtoonForManhwaManhua = it))
                    }
                    ToggleRow("Auto-Crop White/Black Scanner Borders", settings.autoCropBorders) {
                        db.updateSettings(settings.copy(autoCropBorders = it))
                    }
                    ToggleRow("Two-Page Solo Cover Offset", settings.spreadStandaloneCover) {
                        db.updateSettings(settings.copy(spreadStandaloneCover = it))
                    }
                    ToggleRow("Volume Keys Page Turn", settings.volumeKeyNavigation) {
                        db.updateSettings(settings.copy(volumeKeyNavigation = it))
                    }
                    ToggleRow("Double-Swipe / Scroll for Next Chapter", settings.doubleSwipeNextChapter) {
                        db.updateSettings(settings.copy(doubleSwipeNextChapter = it))
                    }
                    ToggleRow("Tap Screen Zones to Turn Pages", settings.tapNavigationEnabled) {
                        db.updateSettings(settings.copy(tapNavigationEnabled = it))
                    }
                    ToggleRow("Keep Screen Awake While Reading", settings.keepScreenOn) {
                        db.updateSettings(settings.copy(keepScreenOn = it))
                    }
                    Text("Preload Nearby Pages (${settings.preloadPagesCount})", style = MaterialTheme.typography.labelMedium)
                    Slider(
                        value = settings.preloadPagesCount.toFloat(),
                        onValueChange = { db.updateSettings(settings.copy(preloadPagesCount = it.toInt())) },
                        valueRange = 1f..5f,
                        steps = 3
                    )
                }
            }
        }

        item {
            EditorialCard {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Sources, Downloads & Library", style = MaterialTheme.typography.titleMedium)
                    val langs = listOf("all" to "All", "en" to "English", "ja" to "Japanese", "ko" to "Korean", "zh" to "Chinese", "es" to "Spanish")
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(langs) { (code, label) ->
                            FilterChip(
                                selected = settings.defaultLanguage.equals(code, ignoreCase = true),
                                onClick = { db.updateSettings(settings.copy(defaultLanguage = code)) },
                                label = { Text(label) }
                            )
                        }
                    }
                    ToggleRow("Hide NSFW / 18+ Sources & Content", settings.hideNsfw) {
                        db.updateSettings(settings.copy(hideNsfw = it))
                    }
                    ToggleRow("Incognito Reading (Pause History)", settings.incognitoMode) {
                        db.updateSettings(settings.copy(incognitoMode = it))
                    }
                    ToggleRow("Wi-Fi Only Chapter Downloads", settings.wifiOnlyDownloads) {
                        db.updateSettings(settings.copy(wifiOnlyDownloads = it))
                    }
                    ToggleRow("Background Favorite Update Checks", settings.autoCheckUpdatesEnabled) {
                        db.updateSettings(settings.copy(autoCheckUpdatesEnabled = it))
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = onOpenCategories, modifier = Modifier.weight(1f)) { Text("Categories") }
                        OutlinedButton(onClick = onOpenDevices, modifier = Modifier.weight(1f)) { Text("PC Companion") }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { exportBkZipLauncher.launch("kotatsu_android_backup.bk.zip") }, modifier = Modifier.weight(1f)) {
                            Text("Export Backup")
                        }
                        OutlinedButton(onClick = { importBackupLauncher.launch(arrayOf("*/*")) }, modifier = Modifier.weight(1f)) {
                            Text("Restore Backup")
                        }
                    }
                }
            }
        }

        item {
            EditorialCard {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Networking, DoH & Privacy", style = MaterialTheme.typography.titleMedium)
                    val dohOptions = listOf("DISABLED", "CLOUDFLARE", "GOOGLE", "ADGUARD")
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(dohOptions) { opt ->
                            FilterChip(
                                selected = settings.dohProvider == opt,
                                onClick = { db.updateSettings(settings.copy(dohProvider = opt)) },
                                label = { Text("DoH: $opt") }
                            )
                        }
                    }
                    ToggleRow("Data Saver (Compress Proxied Covers/Pages)", settings.dataSaverEnabled) {
                        db.updateSettings(settings.copy(dataSaverEnabled = it))
                    }
                    ToggleRow("Proxy Image Requests via wsrv.nl", settings.imageProxyMode == "WSRV_NL") { enabled ->
                        db.updateSettings(settings.copy(imageProxyMode = if (enabled) "WSRV_NL" else "DISABLED"))
                    }
                    ToggleRow("Enable FlareSolverr Clearance Bridge", settings.flareSolverrEnabled) {
                        db.updateSettings(settings.copy(flareSolverrEnabled = it))
                    }
                    if (settings.flareSolverrEnabled) {
                        OutlinedTextField(
                            value = settings.flareSolverrUrl,
                            onValueChange = { db.updateSettings(settings.copy(flareSolverrUrl = it)) },
                            label = { Text("FlareSolverr URL") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            OutlinedButton(onClick = {
                                scope.launch(Dispatchers.IO) {
                                    flareTestResult = networkStack.testFlareSolverr(settings.flareSolverrUrl).getOrElse { it.message ?: "Unreachable" }
                                }
                            }) { Text("Test Bridge") }
                            if (flareTestResult != null) Text(flareTestResult.orEmpty(), style = MaterialTheme.typography.labelSmall)
                        }
                    }
                    OutlinedButton(onClick = {
                        networkStack.clearAllHostCookies()
                        statusBanner = "Cleared stored website & Cloudflare session cookies."
                    }, modifier = Modifier.fillMaxWidth()) {
                        Text("Clear Website Cookies")
                    }
                }
            }
        }

        item {
            val stats = remember(mangaList, history) { downloadRepo.computeStorageStats() }
            EditorialCard {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Storage & Maintenance", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Offline Chapters: ${FormatUtils.formatSizeBytes(stats.downloadedBytes)} • AI Cache: ${FormatUtils.formatSizeBytes(stats.colorizationBytes)} • Image Cache: ${FormatUtils.formatSizeBytes(stats.cacheBytes)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedButton(onClick = {
                        db.clearColorizationCacheFiles()
                        context.cacheDir.listFiles()?.forEach { f ->
                            if (f.name.startsWith("kotatsu_image_cache") || f.name == "reader_pages") f.deleteRecursively()
                        }
                        statusBanner = "Cleared image and AI preview caches."
                    }, modifier = Modifier.fillMaxWidth()) {
                        Text("Clear Image & AI Page Caches")
                    }
                }
            }
        }

        item {
            EditorialCard(onClick = onOpenAbout) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(14.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column {
                        Text("About Kotatsu-Redo (Fork)", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        Text("Version 0.5.0 • Upstream Credits & Open Source Licenses", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Icon(AppIcons.ArrowForward, "Open About")
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AboutScreen(
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var latestRelease by remember { mutableStateOf<ReleaseDownloadLinks?>(null) }
    var releaseLookupStatus by remember { mutableStateOf<String?>(null) }

    fun openUrl(url: String) {
        runCatching {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            CompanionReleaseLinks.fetchLatestGithubReleaseLinksSync().onSuccess { latestRelease = it }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("About Kotatsu-Redo (Fork)") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(AppIcons.ArrowBack, "Back") } }
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                EditorialCard {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Kotatsu-Redo (Fork)", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                        Text("Version 0.5.0 (Android Native Edition) • GNU GPL v3.0", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                        Text(
                            "An unofficial community-developed Android and Windows desktop fork of Kotatsu-Redo maintained by margacis2, bringing manga discovery, library management, offline reading, cross-device LAN sync, and on-device ONNX AI colorization.",
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Text(
                            "Package ID: ${context.packageName}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            "Maintainer: margacis2 • Platform: Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) • ABI: ${Build.SUPPORTED_ABIS.firstOrNull().orEmpty()}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            item {
                EditorialCard {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Original Project & Open-Source Credits", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        Text(
                            "This application builds upon the original open-source Kotatsu and Kotatsu-Redo projects (Koitharu, ztimms73, clquwu, Atraphone, infyProductions, oersen, gekka200, dragonx943, Anonymouss76, and contributors) and their parser ecosystem. Full credit and appreciation go to all upstream developers, translators, and open-source AI model authors.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        OutlinedButton(onClick = { openUrl(CompanionReleaseLinks.UPSTREAM_URL) }, modifier = Modifier.fillMaxWidth()) {
                            Text("Upstream: github.com/Kotatsu-Redo/Kotatsu-Redo")
                        }
                        OutlinedButton(onClick = { openUrl(CompanionReleaseLinks.REPO_URL) }, modifier = Modifier.fillMaxWidth()) {
                            Text("Fork Repository: github.com/margacis2/Kotatsu-Desktop")
                        }
                        Button(onClick = { openUrl(CompanionReleaseLinks.PROFILE_URL) }, modifier = Modifier.fillMaxWidth()) {
                            Text("GitHub Profile: github.com/margacis2")
                        }
                    }
                }
            }

            item {
                EditorialCard {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Companion Apps & Direct Downloads", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        Text(
                            latestRelease?.versionTag?.takeIf { it.isNotBlank() }?.let { "Latest Release: $it" }
                                ?: "Install both Windows Desktop & Android apps for LAN pairing, progress sync, and AI colorization.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = {
                                    openUrl(latestRelease?.msiUrl ?: CompanionReleaseLinks.RELEASES_LATEST_URL)
                                },
                                modifier = Modifier.weight(1f)
                            ) { Text("Windows MSI", maxLines = 1) }
                            OutlinedButton(
                                onClick = {
                                    openUrl(latestRelease?.portableZipUrl ?: CompanionReleaseLinks.RELEASES_LATEST_URL)
                                },
                                modifier = Modifier.weight(1f)
                            ) { Text("Portable ZIP", maxLines = 1) }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = {
                                    openUrl(latestRelease?.apkUrl ?: CompanionReleaseLinks.RELEASES_LATEST_URL)
                                },
                                modifier = Modifier.weight(1f)
                            ) { Text("Android APK", maxLines = 1) }
                            OutlinedButton(
                                onClick = {
                                    releaseLookupStatus = "Checking latest GitHub release..."
                                    scope.launch(Dispatchers.IO) {
                                        CompanionReleaseLinks.fetchLatestGithubReleaseLinksSync()
                                            .onSuccess { rel ->
                                                latestRelease = rel
                                                releaseLookupStatus = "Latest: ${rel.versionTag}"
                                            }
                                            .onFailure {
                                                releaseLookupStatus = "Could not reach GitHub; use Releases button"
                                            }
                                    }
                                },
                                modifier = Modifier.weight(1f)
                            ) { Text("Refresh", maxLines = 1) }
                        }
                        releaseLookupStatus?.let {
                            Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                        }
                    }
                }
            }

            item {
                Text("Open Source Libraries & Licenses", style = MaterialTheme.typography.titleMedium)
            }
            items(FormatUtils.openSourceNotices) { (libName, license) ->
                EditorialCard {
                    Column(Modifier.padding(12.dp)) {
                        Text(libName, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        Text(license, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

@Composable
private fun ToggleRow(label: String, checked: Boolean, onChanged: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChanged)
    }
}
