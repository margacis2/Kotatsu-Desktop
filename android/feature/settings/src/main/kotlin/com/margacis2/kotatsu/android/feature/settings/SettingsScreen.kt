package com.margacis2.kotatsu.android.feature.settings

import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.input.PasswordVisualTransformation
import com.margacis2.kotatsu.android.core.ai.AndroidColorizationManager
import com.margacis2.kotatsu.android.core.ai.AndroidModelDownloadState
import com.margacis2.kotatsu.android.core.ai.AndroidPanelModelManager
import com.margacis2.kotatsu.android.core.ai.AndroidPanelModelStatus
import com.margacis2.kotatsu.android.core.ai.AndroidPanelModelVariant
import com.margacis2.kotatsu.android.core.ai.MangaTranslationManager
import com.margacis2.kotatsu.android.core.common.*
import com.margacis2.kotatsu.android.core.database.KotatsuAndroidDatabase
import com.margacis2.kotatsu.android.core.design.*
import com.margacis2.kotatsu.android.core.downloads.DownloadRepository
import com.margacis2.kotatsu.android.core.network.AndroidNetworkStack
import com.margacis2.kotatsu.android.core.sync.TransferManager
import com.margacis2.kotatsu.companion.core.CompanionReleaseLinks
import com.margacis2.kotatsu.companion.core.PcAiCapabilitiesDto
import com.margacis2.kotatsu.companion.core.PcModelEntryDto
import com.margacis2.kotatsu.companion.core.ReleaseDownloadLinks
import com.margacis2.kotatsu.companion.core.colorization.SharedColorizationCatalog
import com.margacis2.kotatsu.companion.core.translation.SharedTranslationModelSpec
import com.margacis2.kotatsu.companion.core.translation.SharedTranslationPurpose
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private enum class SettingsGroup(val label: String) {
    ALL("All"),
    APPEARANCE("Appearance"),
    READER("Reader"),
    AI("AI & Models"),
    LIBRARY_NET("Privacy & Sources"),
    SYNC_STORAGE("Sync & Storage"),
    SYSTEM("System & About")
}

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
    "#0060F0", "#2B7BFF", "#56CCF2", "#3E8EF7", "#8B5CF6",
    "#EC4899", "#2AA876", "#F59E0B", "#E11D48", "#06B6D4",
    "#FF6B4A", "#0B0E14", "#000000", "#101520", "#192030", "#0B132B"
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    db: KotatsuAndroidDatabase,
    networkStack: AndroidNetworkStack,
    downloadRepo: DownloadRepository,
    colorManager: AndroidColorizationManager,
    translationManager: MangaTranslationManager? = null,
    transferManager: TransferManager? = null,
    onOpenCategories: () -> Unit,
    onOpenDevices: () -> Unit,
    onOpenTranslationModels: () -> Unit = {},
    onCheckAppUpdates: (() -> Unit)? = null,
    latestUpdateTag: String? = null,
    builtInFeedbackEndpoint: String = "",
    onOpenAbout: () -> Unit,
    onRequestNsfwAccess: ((() -> Unit) -> Unit)? = null
) {
    val context = LocalContext.current
    val resolvedTranslationManager = remember(translationManager) {
        translationManager ?: MangaTranslationManager.getInstance(context)
    }
    val scope = rememberCoroutineScope()
    val settings by db.settings.collectAsState()
    val mangaList by db.mangaList.collectAsState()
    val history by db.historyEntries.collectAsState()
    val pairedPcs by db.pairedPcs.collectAsState()

    var activeSettingsGroup by remember { mutableStateOf(SettingsGroup.APPEARANCE) }
    var statusBanner by remember { mutableStateOf<String?>(null) }
    var flareTestResult by remember { mutableStateOf<String?>(null) }
    var showAiTutorials by remember { mutableStateOf(false) }
    var showFaqDialog by remember { mutableStateOf(false) }
    var showChangeNsfwPasswordDialog by remember { mutableStateOf(false) }
    var storageRefreshTick by remember { mutableIntStateOf(0) }
    val trackerRepo = remember(context, db, networkStack) {
        com.margacis2.kotatsu.android.core.sync.AndroidTrackerRepository(context, db, networkStack)
    }
    var trackerAccountsTick by remember { mutableIntStateOf(0) }
    val trackerAccounts = remember(trackerAccountsTick) { trackerRepo.allAccounts() }
    val trackerLinks by db.trackerLinks.collectAsState()
    var trackerLoginDialogId by remember { mutableStateOf<String?>(null) }
    var trackerTokenDraft by remember { mutableStateOf("") }
    var trackerActionBusy by remember { mutableStateOf(false) }
    var parserDiagStatus by remember { mutableStateOf<String?>(null) }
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

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val isLandscapePane = maxWidth >= 680.dp || (maxWidth > maxHeight && maxHeight < 520.dp)

        Row(modifier = Modifier.fillMaxSize()) {
            if (isLandscapePane) {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.width(196.dp).fillMaxHeight()
                ) {
                    LazyColumn(
                        contentPadding = PaddingValues(10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        item {
                            Text(
                                "Settings",
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp)
                            )
                        }
                        items(SettingsGroup.entries) { grp ->
                            val selected = activeSettingsGroup == grp
                            Surface(
                                onClick = { activeSettingsGroup = grp },
                                shape = RoundedCornerShape(12.dp),
                                color = if (selected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
                                contentColor = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface
                            ) {
                                Text(
                                    grp.label,
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp)
                                )
                            }
                        }
                    }
                }
            }

    LazyColumn(
        modifier = Modifier.weight(1f).fillMaxHeight(),
        contentPadding = PaddingValues(if (isLandscapePane) 14.dp else 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        if (!isLandscapePane) {
            item {
                Text("Settings", style = MaterialTheme.typography.headlineMedium)
            }
            item {
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(SettingsGroup.entries) { grp ->
                        FilterChip(
                            selected = activeSettingsGroup == grp,
                            onClick = { activeSettingsGroup = grp },
                            label = { Text(grp.label, maxLines = 1) }
                        )
                    }
                }
            }
        }

        if (showChangeNsfwPasswordDialog) {
            item {
                ChangeNsfwPasswordDialog(
                    db = db,
                    settings = settings,
                    onDismiss = { showChangeNsfwPasswordDialog = false },
                    onChanged = { msg ->
                        showChangeNsfwPasswordDialog = false
                        statusBanner = msg
                    }
                )
            }
        }

        if (activeSettingsGroup == SettingsGroup.ALL || activeSettingsGroup == SettingsGroup.SYSTEM) {
            item {
                MobileAndPcLiveTelemetryCard(
                    db = db,
                    settings = settings,
                    colorManager = colorManager,
                    translationManager = resolvedTranslationManager,
                    transferManager = transferManager,
                    pairedPcs = pairedPcs
                )
            }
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

        if (activeSettingsGroup == SettingsGroup.ALL || activeSettingsGroup == SettingsGroup.APPEARANCE) {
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
        }

        if (activeSettingsGroup == SettingsGroup.ALL || activeSettingsGroup == SettingsGroup.READER) {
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
        }

        if (activeSettingsGroup == SettingsGroup.ALL || activeSettingsGroup == SettingsGroup.LIBRARY_NET) {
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
                    ToggleRow("Hide NSFW / 18+ Sources & Content", settings.hideNsfw) { hide ->
                        if (!hide && onRequestNsfwAccess != null) {
                            onRequestNsfwAccess {
                                db.updateSettings(db.settings.value.copy(hideNsfw = false))
                            }
                        } else {
                            db.updateSettings(settings.copy(hideNsfw = hide))
                        }
                    }
                    ToggleRow("Blur NSFW Thumbnails", settings.blurNsfwThumbnails) { blur ->
                        db.updateSettings(settings.copy(blurNsfwThumbnails = blur))
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            "Default Browse & Discovery Sort",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium
                        )
                        @OptIn(ExperimentalLayoutApi::class)
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            listOf(
                                "NEWEST" to "Newest",
                                "UPDATED" to "Updated",
                                "POPULARITY" to "Popularity",
                                "RATING" to "Rating",
                                "ALPHABETICAL" to "Alphabetical",
                                "RELEVANCE" to "Relevance"
                            ).forEach { (key, label) ->
                                FilterChip(
                                    selected = settings.defaultCatalogSortName.equals(key, ignoreCase = true),
                                    onClick = { db.updateSettings(settings.copy(defaultCatalogSortName = key)) },
                                    label = { Text(label, maxLines = 1) }
                                )
                            }
                        }
                    }
                    if (!settings.hideNsfw) {
                        Surface(
                            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.25f),
                            shape = androidx.compose.foundation.shape.RoundedCornerShape(10.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(Modifier.padding(horizontal = 10.dp, vertical = 4.dp)) {
                                ToggleRow("Incognito Reading (Pause History) • 18+ Privacy", settings.incognitoMode) {
                                    db.updateSettings(settings.copy(incognitoMode = it))
                                }
                            }
                        }
                    } else {
                        ToggleRow("Incognito Reading (Pause History)", settings.incognitoMode) {
                            db.updateSettings(settings.copy(incognitoMode = it))
                        }
                    }
                    ToggleRow("Show Incognito Icon in Browse Top Bar", settings.showBrowseIncognitoButton) {
                        db.updateSettings(settings.copy(showBrowseIncognitoButton = it))
                    }
                    HorizontalDivider()
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("NSFW Lock Security", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                            Text(
                                if (settings.appLockConfigured) "Password configured (${settings.appLockType})"
                                else "Not configured yet — triggers when enabling 18+ mode",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (settings.appLockConfigured) {
                            OutlinedButton(onClick = { showChangeNsfwPasswordDialog = true }) {
                                Text("Change Password")
                            }
                        } else if (onRequestNsfwAccess != null) {
                            OutlinedButton(onClick = { onRequestNsfwAccess {} }) {
                                Text("Set Up Lock")
                            }
                        }
                    }
                    if (settings.appLockConfigured) {
                        ToggleRow("Unlock NSFW with Fingerprint", settings.appLockFingerprintEnabled) {
                            db.updateSettings(settings.copy(appLockFingerprintEnabled = it))
                        }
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
        }

        if (activeSettingsGroup == SettingsGroup.ALL || activeSettingsGroup == SettingsGroup.AI) {
        item {
            val transEpoch by resolvedTranslationManager.completionEpoch.collectAsState()
            var transCacheBytes by remember { mutableLongStateOf(0L) }
            LaunchedEffect(transEpoch) {
                transCacheBytes = withContext(Dispatchers.IO) { resolvedTranslationManager.totalCacheBytes() }
            }
            var apiKeyDraft by remember { mutableStateOf("") }
            var pcTokenDraft by remember { mutableStateOf("") }
            LaunchedEffect(Unit) {
                val (loadedApi, loadedPc) = withContext(Dispatchers.IO) {
                    db.loadTranslationSecret(KotatsuAndroidDatabase.SECRET_ONLINE_API_KEY) to
                        db.loadTranslationSecret(KotatsuAndroidDatabase.SECRET_PC_SERVER_TOKEN)
                }
                if (apiKeyDraft.isEmpty() && loadedApi.isNotEmpty()) apiKeyDraft = loadedApi
                if (pcTokenDraft.isEmpty() && loadedPc.isNotEmpty()) pcTokenDraft = loadedPc
            }
            var onlineTestStatus by remember { mutableStateOf<String?>(null) }
            var onlineTestBusy by remember { mutableStateOf(false) }
            var pcTestBusy by remember { mutableStateOf(false) }
            var pcTestStatus by remember { mutableStateOf<String?>(null) }

            EditorialCard {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("Hybrid AI Manga Translation", style = MaterialTheme.typography.titleMedium)
                        TextButton(onClick = onOpenTranslationModels) { Text("Models") }
                    }
                    ToggleRow("Enable Manga Translation", settings.translationEnabled) {
                        db.updateSettings(settings.copy(translationEnabled = it))
                    }
                    val activeTargetLang = AndroidTranslationTargetLanguage.fromCode(settings.translationTargetLang)
                    Text(
                        "Target Translation Language: ${activeTargetLang.label} (${activeTargetLang.code})",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(AndroidTranslationTargetLanguage.entries) { lang ->
                            FilterChip(
                                selected = activeTargetLang == lang,
                                onClick = { db.updateSettings(settings.copy(translationTargetLang = lang.code)) },
                                label = { Text("${lang.label} (${lang.code})", maxLines = 1) }
                            )
                        }
                    }
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.25f),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            com.margacis2.kotatsu.companion.core.translation.SharedTranslationCatalog.targetLanguageCoverageSummary(activeTargetLang.code),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                        )
                    }
                    Text("Translation Processing Mode", style = MaterialTheme.typography.labelMedium)
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(AndroidTranslationMode.entries) { m ->
                            FilterChip(
                                selected = settings.translationMode == m,
                                onClick = { db.updateSettings(settings.copy(translationModeName = m.name)) },
                                label = { Text(m.label) }
                            )
                        }
                    }
                    Text("Performance Profile", style = MaterialTheme.typography.labelMedium)
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(AndroidAiPerformanceProfile.entries) { prof ->
                            FilterChip(
                                selected = settings.translationProfile == prof,
                                onClick = { db.updateSettings(settings.copy(translationProfileName = prof.name)) },
                                label = { Text(prof.label) }
                            )
                        }
                    }
                    Text("Max Parallel Chapter Pages (${settings.translationMaxParallelPages})", style = MaterialTheme.typography.labelMedium)
                    Slider(
                        value = settings.translationMaxParallelPages.toFloat(),
                        onValueChange = { db.updateSettings(settings.copy(translationMaxParallelPages = it.toInt().coerceIn(1, 3))) },
                        valueRange = 1f..3f,
                        steps = 1
                    )
                    Text("Typesetting Font Scale (${"%.2f".format(settings.translationFontScale)}x) & Margin (${settings.translationTextMarginDp.toInt()} dp)", style = MaterialTheme.typography.labelMedium)
                    Slider(
                        value = settings.translationFontScale,
                        onValueChange = { db.updateSettings(settings.copy(translationFontScale = it)) },
                        valueRange = 0.75f..1.5f
                    )
                    Slider(
                        value = settings.translationTextMarginDp,
                        onValueChange = { db.updateSettings(settings.copy(translationTextMarginDp = it)) },
                        valueRange = 2f..16f
                    )
                    ToggleRow("Auto-Translate Newly Opened Pages", settings.autoTranslateNewPages) {
                        db.updateSettings(settings.copy(autoTranslateNewPages = it))
                    }
                    ToggleRow("Auto-Translate Chapters on Open", settings.autoTranslateChapter) {
                        db.updateSettings(settings.copy(autoTranslateChapter = it))
                    }
                    Text("PC Hardware AI Offload (Wi-Fi / Hotspot)", style = MaterialTheme.typography.labelMedium)
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(AndroidPcAiOffloadMode.entries) { offload ->
                            FilterChip(
                                selected = settings.pcAiOffloadMode == offload,
                                onClick = { db.updateSettings(settings.copy(pcAiOffloadModeName = offload.name)) },
                                label = { Text(offload.label) }
                            )
                        }
                    }
                    ToggleRow("Free Online OCR Translator (No API Key)", settings.freeOnlineTranslateEnabled) {
                        db.updateSettings(settings.copy(freeOnlineTranslateEnabled = it))
                    }
                    if (settings.freeOnlineTranslateEnabled) {
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            items(AndroidFreeOnlineTranslator.entries) { freeProv ->
                                FilterChip(
                                    selected = settings.freeOnlineTranslator == freeProv,
                                    onClick = { db.updateSettings(settings.copy(freeOnlineTranslateProvider = freeProv.name)) },
                                    label = { Text(freeProv.label) }
                                )
                            }
                        }
                    }

                    HorizontalDivider()
                    Text("Optional Online API Provider", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                    ToggleRow("Enable Online API Fallback", settings.onlineTranslateEnabled) {
                        db.updateSettings(settings.copy(onlineTranslateEnabled = it))
                    }
                    if (settings.onlineTranslateEnabled) {
                        ToggleRow("I consent to send extracted OCR text only (no images)", settings.onlineTranslateConsentGranted) {
                            db.updateSettings(settings.copy(onlineTranslateConsentGranted = it))
                        }
                        OutlinedTextField(
                            value = settings.onlineTranslateEndpoint,
                            onValueChange = { db.updateSettings(settings.copy(onlineTranslateEndpoint = it)) },
                            label = { Text("OpenAI-Compatible Endpoint") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = settings.onlineTranslateModel,
                            onValueChange = { db.updateSettings(settings.copy(onlineTranslateModel = it)) },
                            label = { Text("Model Name") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = apiKeyDraft,
                            onValueChange = { apiKeyDraft = it },
                            label = { Text("API Key (Android Keystore Encrypted)") },
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        ToggleRow("Allow offline fallback if Online API fails", settings.onlineTranslateAllowOfflineFallback) {
                            db.updateSettings(settings.copy(onlineTranslateAllowOfflineFallback = it))
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = {
                                db.saveTranslationSecret(KotatsuAndroidDatabase.SECRET_ONLINE_API_KEY, apiKeyDraft.trim())
                                onlineTestStatus = null
                                statusBanner = if (apiKeyDraft.isBlank()) "Cleared online translation API key." else "Saved API key securely."
                            }, modifier = Modifier.weight(1f)) { Text("Save Key") }
                            OutlinedButton(
                                enabled = !onlineTestBusy,
                                onClick = {
                                    db.saveTranslationSecret(KotatsuAndroidDatabase.SECRET_ONLINE_API_KEY, apiKeyDraft.trim())
                                    onlineTestBusy = true
                                    onlineTestStatus = "Testing API endpoint..."
                                    scope.launch {
                                        resolvedTranslationManager.onlineTranslator.testConnection(settings, apiKeyDraft.trim())
                                            .onSuccess { res ->
                                                onlineTestStatus = "Connected (HTTP ${res.httpCode} • ${res.latencyMs}ms • ${res.model})"
                                            }
                                            .onFailure { err ->
                                                onlineTestStatus = "Error: ${err.message}"
                                            }
                                        onlineTestBusy = false
                                    }
                                }
                            ) { Text(if (onlineTestBusy) "..." else "Test API") }
                            OutlinedButton(onClick = {
                                apiKeyDraft = ""
                                onlineTestStatus = null
                                db.saveTranslationSecret(KotatsuAndroidDatabase.SECRET_ONLINE_API_KEY, "")
                                statusBanner = "Removed stored API key."
                            }) { Text("Clear") }
                        }
                        if (onlineTestStatus != null) {
                            Text(
                                onlineTestStatus.orEmpty(),
                                style = MaterialTheme.typography.labelSmall,
                                color = if (onlineTestStatus?.startsWith("Connected") == true) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                            )
                        }
                    }

                    HorizontalDivider()
                    Text("Optional PC / Local Server Backend", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                    ToggleRow("Enable PC / Server Backend", settings.pcTranslateEnabled) {
                        db.updateSettings(settings.copy(pcTranslateEnabled = it))
                    }
                    if (settings.pcTranslateEnabled) {
                        Text(
                            "Tip: Do not use localhost on Android — enter your PC's Wi-Fi/Hotspot IPv4 shown in Desktop Companion tab (e.g. http://192.168.1.50:8780).",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        OutlinedTextField(
                            value = settings.pcTranslateEndpoint,
                            onValueChange = { db.updateSettings(settings.copy(pcTranslateEndpoint = it)) },
                            label = { Text("Server URL (e.g. http://192.168.1.50:8780)") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = pcTokenDraft,
                            onValueChange = { pcTokenDraft = it },
                            label = { Text("Bearer Token (Optional, Encrypted)") },
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        ToggleRow("Allow offline fallback if PC Server fails", settings.pcTranslateAllowOfflineFallback) {
                            db.updateSettings(settings.copy(pcTranslateAllowOfflineFallback = it))
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = {
                                db.saveTranslationSecret(KotatsuAndroidDatabase.SECRET_PC_SERVER_TOKEN, pcTokenDraft.trim())
                                statusBanner = "Saved server auth token securely."
                            }, modifier = Modifier.weight(1f)) { Text("Save Token") }
                            OutlinedButton(
                                enabled = !pcTestBusy,
                                onClick = {
                                    db.saveTranslationSecret(KotatsuAndroidDatabase.SECRET_PC_SERVER_TOKEN, pcTokenDraft.trim())
                                    pcTestBusy = true
                                    pcTestStatus = "Connecting to PC server..."
                                    scope.launch {
                                        resolvedTranslationManager.pcClient.testConnection(settings)
                                            .onSuccess { cap -> pcTestStatus = "Connected: ${cap.engineName} v${cap.version} (${cap.supportedSourceLanguages.joinToString()})" }
                                            .onFailure { err -> pcTestStatus = "Error: ${err.message}" }
                                        pcTestBusy = false
                                    }
                                },
                                modifier = Modifier.weight(1f)
                            ) { Text(if (pcTestBusy) "..." else "Test Server") }
                        }
                        if (pcTestStatus != null) {
                            Text(
                                pcTestStatus.orEmpty(),
                                style = MaterialTheme.typography.labelSmall,
                                color = if (pcTestStatus?.startsWith("Connected") == true) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                            )
                        }
                    }

                    HorizontalDivider()
                    Text(
                        "Translation Cache: ${FormatUtils.formatSizeBytes(transCacheBytes)} (original chapters kept safe)",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    AiCacheLimitSelector(
                        maxMb = settings.aiCacheMaxSizeMb,
                        onSelectMb = { mb ->
                            db.updateSettings(settings.copy(aiCacheMaxSizeMb = mb))
                            scope.launch {
                                val freed = withContext(Dispatchers.IO) { downloadRepo.enforceAiCacheSizeLimit(mb) }
                                storageRefreshTick++
                                statusBanner = if (mb == 0) {
                                    "AI generated cache cap set to Unlimited."
                                } else if (freed > 0L) {
                                    "AI cache limit set to $mb MB (trimmed ${FormatUtils.formatSizeBytes(freed)})."
                                } else {
                                    "AI generated cache limit set to $mb MB."
                                }
                            }
                        }
                    )
                    OutlinedButton(onClick = {
                        scope.launch {
                            val freed = withContext(Dispatchers.IO) { downloadRepo.clearAiCachesOnly() }
                            resolvedTranslationManager.clearAllTranslationCache()
                            AndroidColorizationManager.getInstance(context).clearColorizedCache()
                            storageRefreshTick++
                            statusBanner = "Cleared generated AI caches cleanly (${FormatUtils.formatSizeBytes(freed)} freed)."
                        }
                    }, modifier = Modifier.fillMaxWidth()) {
                        Text("Clear Generated AI Caches")
                    }
                }
            }
        }
        }

        if (activeSettingsGroup == SettingsGroup.ALL || activeSettingsGroup == SettingsGroup.SYNC_STORAGE) {
        item {
            var stats by remember {
                mutableStateOf(
                    com.margacis2.kotatsu.android.core.downloads.StorageStats(
                        downloadedBytes = 0L,
                        cacheBytes = 0L,
                        colorizationBytes = 0L,
                        aiModelsBytes = 0L,
                        freeDeviceBytes = 0L
                    )
                )
            }
            LaunchedEffect(storageRefreshTick, mangaList.size, history.size) {
                stats = withContext(Dispatchers.IO) { downloadRepo.computeStorageStats() }
            }
            EditorialCard {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Storage & Maintenance", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Offline Chapters: ${FormatUtils.formatSizeBytes(stats.downloadedBytes)} • AI Generated Cache: ${FormatUtils.formatSizeBytes(stats.colorizationBytes)} • Image Cache: ${FormatUtils.formatSizeBytes(stats.cacheBytes)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        "Installed AI Models: ${FormatUtils.formatSizeBytes(stats.aiModelsBytes)} • Device Free Space: ${FormatUtils.formatSizeBytes(stats.freeDeviceBytes)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    AiCacheLimitSelector(
                        maxMb = settings.aiCacheMaxSizeMb,
                        onSelectMb = { mb ->
                            db.updateSettings(settings.copy(aiCacheMaxSizeMb = mb))
                            scope.launch {
                                val freed = withContext(Dispatchers.IO) { downloadRepo.enforceAiCacheSizeLimit(mb) }
                                storageRefreshTick++
                                statusBanner = if (mb == 0) {
                                    "AI generated cache cap set to Unlimited."
                                } else if (freed > 0L) {
                                    "AI cache limit set to $mb MB (trimmed ${FormatUtils.formatSizeBytes(freed)})."
                                } else {
                                    "AI generated cache limit set to $mb MB."
                                }
                            }
                        }
                    )
                    OutlinedButton(onClick = {
                        scope.launch {
                            withContext(Dispatchers.IO) {
                                downloadRepo.clearAllAppAndAiCaches()
                            }
                            resolvedTranslationManager.clearAllTranslationCache()
                            AndroidColorizationManager.getInstance(context).clearColorizedCache()
                            storageRefreshTick++
                            statusBanner = "Cleared image, web, translation & AI page caches cleanly."
                        }
                    }, modifier = Modifier.fillMaxWidth()) {
                        Text("Clear Image & AI Page Caches")
                    }
                }
            }
        }

        item {
            EditorialCard {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "External Manga Trackers (AniList, MAL, Kitsu, Shikimori)",
                        style = MaterialTheme.typography.titleMedium
                    )
                    Text(
                        "Tokens are encrypted inside Android Keystore and never logged or uploaded automatically unless enabled.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    trackerAccounts.forEach { acct ->
                        val label = com.margacis2.kotatsu.companion.core.SharedTrackersClient.trackerLabel(acct.trackerId)
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(label, style = MaterialTheme.typography.titleSmall)
                                Text(
                                    if (acct.connected) "Signed in as ${acct.username}" else "Not connected",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (acct.connected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            if (acct.connected) {
                                TextButton(onClick = {
                                    trackerRepo.disconnect(acct.trackerId)
                                    trackerAccountsTick++
                                    statusBanner = "Disconnected $label"
                                }) { Text("Disconnect", color = MaterialTheme.colorScheme.error) }
                            } else {
                                OutlinedButton(onClick = {
                                    trackerTokenDraft = ""
                                    trackerLoginDialogId = acct.trackerId
                                }) { Text("Connect Token") }
                            }
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Auto-Sync Linked Trackers on Chapter Complete")
                            Text("Off by default — respects your explicit consent", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Switch(
                            checked = settings.autoSyncTrackers,
                            onCheckedChange = { db.updateSettings(settings.copy(autoSyncTrackers = it)) }
                        )
                    }
                    val pendingCount = trackerLinks.count { it.pendingSync }
                    if (pendingCount > 0) {
                        Button(
                            enabled = !trackerActionBusy,
                            onClick = {
                                scope.launch {
                                    trackerActionBusy = true
                                    val (ok, fail) = trackerRepo.retryPendingSyncs()
                                    statusBanner = "Tracker retry: $ok synced, $fail remaining."
                                    trackerActionBusy = false
                                }
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) { Text("Retry Pending Tracker Syncs ($pendingCount)") }
                    }
                }
            }
        }
        }

        if (activeSettingsGroup == SettingsGroup.ALL || activeSettingsGroup == SettingsGroup.LIBRARY_NET) {
        item {
            EditorialCard {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Parser Compatibility & Integrity",
                        style = MaterialTheme.typography.titleMedium
                    )
                    val stateFile = remember(context) { File(db.appFilesDir, "parsers_state.json") }
                    val pState = remember(parserDiagStatus) {
                        com.margacis2.kotatsu.companion.core.SignedParserManifestVerifier.loadState(stateFile)
                    }
                    Text(
                        "Bundled kotatsu-parsers-redo revision: ${pState.bundledRevision} (API v2)",
                        style = MaterialTheme.typography.bodySmall
                    )
                    if (!parserDiagStatus.isNullOrBlank()) {
                        Text(parserDiagStatus!!, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                    }
                    OutlinedButton(onClick = {
                        scope.launch {
                            parserDiagStatus = "Verifying upstream ECDSA signature..."
                            runCatching {
                                val bodyBytes = withContext(Dispatchers.IO) {
                                    val req = okhttp3.Request.Builder()
                                        .url("https://github.com/Kotatsu-Redo/kotatsu-parsers-redo/releases/download/parsers-bundle/parsers-v2.json")
                                        .header("User-Agent", "Kotatsu-Redo-Fork-Android")
                                        .get()
                                        .build()
                                    networkStack.okHttpClient.newCall(req).execute().use { resp ->
                                        if (!resp.isSuccessful) error("HTTP ${resp.code}")
                                        resp.body.bytes()
                                    }
                                }
                                val m = com.margacis2.kotatsu.companion.core.SignedParserManifestVerifier.verifyAndParse(
                                    bodyBytes,
                                    androidSdkInt = Build.VERSION.SDK_INT
                                ).getOrThrow()
                                com.margacis2.kotatsu.companion.core.SignedParserManifestVerifier.saveState(
                                    stateFile,
                                    pState.copy(lastKnownGoodManifestVersion = m.version, lastCheckedAtMs = System.currentTimeMillis(), lastError = "")
                                )
                                "ECDSA Verified ✓ Latest upstream rev: ${m.revision} (v${m.version}, minSdk ${m.minSdk})"
                            }.onSuccess { parserDiagStatus = it }
                                .onFailure { parserDiagStatus = "Check skipped/failed: ${it.message}" }
                        }
                    }, modifier = Modifier.fillMaxWidth()) {
                        Text("Verify Signed Upstream Parser Manifest")
                    }
                }
            }
        }
        }

        if (activeSettingsGroup == SettingsGroup.ALL || activeSettingsGroup == SettingsGroup.SYSTEM) {
        item {
            var diagRefreshTick by remember { mutableIntStateOf(0) }
            var benchmarkOutput by remember { mutableStateOf<String?>(null) }
            var benchmarkRunning by remember { mutableStateOf(false) }
            val hwCaps = remember(diagRefreshTick) { colorManager.inspectHardwareCapabilities() }
            val execPlan = remember(settings.capabilityProfileOverride, settings.executionPref, settings.colorLongSide, diagRefreshTick) {
                colorManager.buildExecutionPlan(settings)
            }
            val colorCompat = remember(settings.activeColorModelId, execPlan) {
                com.margacis2.kotatsu.companion.core.AdaptivePerformanceEngine.evaluateColorModelCompatibility(
                    com.margacis2.kotatsu.companion.core.colorization.SharedColorizationCatalog.getSpec(settings.activeColorModelId),
                    hwCaps,
                    execPlan
                )
            }
            val unsafeList = remember(diagRefreshTick) {
                com.margacis2.kotatsu.companion.core.BackendFailureTracker.listMarkedUnsafe()
            }
            EditorialCard {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("Universal Hardware & Diagnostics", style = MaterialTheme.typography.titleMedium)
                        TextButton(onClick = { diagRefreshTick++ }) { Text("Refresh") }
                    }
                    Text(
                        "${hwCaps.osVersionName} (API ${hwCaps.apiLevel}) • ${hwCaps.cpuArchitecture} (${hwCaps.cpuCores} cores)",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        "GPU: ${hwCaps.gpuName} (${hwCaps.gpuVendor.label}) • GL ${hwCaps.openGlEsVersion.ifBlank { "N/A" }} • Vulkan=${if (hwCaps.vulkanSupported) hwCaps.vulkanVersion.ifBlank { "Yes" } else "No"} • NNAPI=${if (hwCaps.nnapiSupported) "Yes" else "No"}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        "RAM: ${hwCaps.availableRamMb} MB free / ${hwCaps.totalRamMb} MB • Storage: ${hwCaps.availableStorageMb} MB free • ${hwCaps.screenWidthPx}x${hwCaps.screenHeightPx}@${hwCaps.refreshRateHz.toInt()}Hz (${hwCaps.densityDpi}dpi) • Thermal: ${hwCaps.thermalState.label}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        "Profile: ${execPlan.effectiveProfile.label} (Detected: ${execPlan.detectedProfile.label}) • Backends: ${execPlan.preferredBackendOrder.joinToString { it.name }}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        "Adaptive Limits: Decode<=${execPlan.maxImageDecodeLongSidePx}px • MemCache=${execPlan.imageMemoryCacheMb}MB • DiskCache=${execPlan.imageDiskCacheMb}MB • Prefetch=${execPlan.prefetchPagesCount} • AI Side=${execPlan.aiColorLongSide}px/${execPlan.aiThreads}T",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text("Capability Profile Override", style = MaterialTheme.typography.labelLarge)
                    val profOptions = listOf("AUTO") + com.margacis2.kotatsu.companion.core.CapabilityProfile.entries.map { it.name }
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(profOptions) { opt ->
                            val label = if (opt == "AUTO") "Auto (${execPlan.detectedProfile.label})"
                            else com.margacis2.kotatsu.companion.core.CapabilityProfile.valueOf(opt).label
                            FilterChip(
                                selected = settings.capabilityProfileOverride.equals(opt, ignoreCase = true),
                                onClick = { db.updateSettings(settings.copy(capabilityProfileOverride = opt)) },
                                label = { Text(label) }
                            )
                        }
                    }
                    ToggleRow("Sync Processed Pages (Color / Translation) With PC", settings.syncProcessedArtifacts) {
                        db.updateSettings(settings.copy(syncProcessedArtifacts = it))
                    }
                    if (!colorCompat.compatible || colorCompat.warnings.isNotEmpty() || execPlan.adaptationReasons.isNotEmpty() || unsafeList.isNotEmpty()) {
                        val warns = buildList {
                            colorCompat.blockingReason?.let { add(it) }
                            addAll(colorCompat.warnings)
                            addAll(execPlan.adaptationReasons)
                            if (unsafeList.isNotEmpty()) add("Bypassed unstable backends: ${unsafeList.joinToString()}")
                        }
                        Text(
                            warns.joinToString(" • "),
                            style = MaterialTheme.typography.labelSmall,
                            color = if (!colorCompat.compatible) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.tertiary
                        )
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            enabled = !benchmarkRunning,
                            onClick = {
                                scope.launch {
                                    benchmarkRunning = true
                                    val report = withContext(Dispatchers.Default) {
                                        val startHeap = com.margacis2.kotatsu.companion.core.PerformanceBenchmarkRunner.currentUsedHeapMb()
                                        val (_, pngEncodeMs) = com.margacis2.kotatsu.companion.core.PerformanceBenchmarkRunner.measureTimed {
                                            val bmp = android.graphics.Bitmap.createBitmap(1080, 1520, android.graphics.Bitmap.Config.ARGB_8888)
                                            bmp.eraseColor(android.graphics.Color.WHITE)
                                            val baos = java.io.ByteArrayOutputStream()
                                            bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 90, baos)
                                            bmp.recycle()
                                            baos.toByteArray()
                                        }
                                        val (rawBytes, _) = com.margacis2.kotatsu.companion.core.PerformanceBenchmarkRunner.measureTimed {
                                            val bmp = android.graphics.Bitmap.createBitmap(1080, 1520, android.graphics.Bitmap.Config.ARGB_8888)
                                            val baos = java.io.ByteArrayOutputStream()
                                            bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, baos)
                                            bmp.recycle()
                                            baos.toByteArray()
                                        }
                                        val (_, jpegDecodeMs) = com.margacis2.kotatsu.companion.core.PerformanceBenchmarkRunner.measureTimed {
                                            android.graphics.BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size)?.recycle()
                                        }
                                        val peakHeap = com.margacis2.kotatsu.companion.core.PerformanceBenchmarkRunner.currentUsedHeapMb()
                                        "Measured (1080x1520) • Decode=${"%.1f".format(jpegDecodeMs)}ms • Encode=${"%.1f".format(pngEncodeMs)}ms • Heap=${startHeap}->${peakHeap}MB • Model=${colorCompat.modelName} (${colorCompat.recommendedBackend.label})"
                                    }
                                    benchmarkOutput = report
                                    benchmarkRunning = false
                                }
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(if (benchmarkRunning) "Benchmarking..." else "Run Benchmark")
                        }
                        if (unsafeList.isNotEmpty()) {
                            OutlinedButton(onClick = {
                                com.margacis2.kotatsu.companion.core.BackendFailureTracker.reset()
                                diagRefreshTick++
                                statusBanner = "Reset backend circuit breakers."
                            }) { Text("Reset Backends") }
                        }
                    }
                    if (!benchmarkOutput.isNullOrBlank()) {
                        Text(benchmarkOutput!!, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                    }
                }
            }
        }

        item {
            EditorialCard(onClick = { showFaqDialog = true }) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(14.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("FAQ & Complete Guides", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        Text(
                            "4-Stage AI Translator setup, 429 Download Queue, Cache Limits & PC Sync",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Icon(AppIcons.ArrowForward, "Open FAQ")
                }
            }
        }

        item {
            EditorialCard(onClick = { showAiTutorials = true }) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(14.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("AI & Features Tutorial (Animated Guide)", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        Text(
                            "Learn AI Colorizer styles, Panels, Free OCR Translator, PC Offload & Privacy",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Icon(AppIcons.ArrowForward, "Open Tutorials")
                }
            }
        }

        item {
            EditorialCard {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("App Updates & Feature Tips", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Text(
                        latestUpdateTag?.takeIf { it.isNotBlank() }?.let { "Latest checked release: $it (Installed: v1.0.5)" }
                            ?: "Startup release checks run every 12h against GitHub Releases (Installed: v1.0.5).",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = {
                                if (onCheckAppUpdates != null) {
                                    onCheckAppUpdates()
                                    statusBanner = "Checking GitHub Releases for v1.0.5 updates..."
                                } else {
                                    scope.launch {
                                        val res = withContext(Dispatchers.IO) { CompanionReleaseLinks.fetchLatestGithubReleaseLinksSync() }
                                        res.onSuccess { rel ->
                                            val newer = CompanionReleaseLinks.isRemoteReleaseNewer("1.0.5", rel.versionTag)
                                            db.updateSettings(
                                                db.settings.value.copy(
                                                    lastCheckedAppVersionTag = rel.versionTag,
                                                    lastAppUpdateCheckAtMs = System.currentTimeMillis()
                                                )
                                            )
                                            statusBanner = if (newer) {
                                                "Update available: ${rel.versionTag}! Open About to download."
                                            } else {
                                                "You are on the latest version (v1.0.5 • GitHub: ${rel.versionTag})."
                                            }
                                        }.onFailure { err ->
                                            statusBanner = "Update check failed: ${err.message}"
                                        }
                                    }
                                }
                            },
                            modifier = Modifier.weight(1f)
                        ) { Text("Check Updates", maxLines = 1) }
                        OutlinedButton(
                            onClick = {
                                db.updateSettings(
                                    settings.copy(
                                        onboardingTooltipsSkipped = false,
                                        seenTooltipFeatureKeys = emptySet()
                                    )
                                )
                                statusBanner = "Feature tooltips reset — highlighted tips will appear cleanly."
                            },
                            modifier = Modifier.weight(1f)
                        ) { Text("Replay Tips", maxLines = 1) }
                    }
                }
            }
        }

        item {
            var showFeedbackDialog by remember { mutableStateOf(false) }
            var feedbackInitialMode by remember { mutableStateOf(FeedbackMode.APP_REVIEW) }
            var formUrlDraft by remember(settings.feedbackGoogleFormUrl) { mutableStateOf(settings.feedbackGoogleFormUrl) }

            EditorialCard {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("App Review & Bug Report", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Text(
                        "Send a quick review or report bugs with an optional screenshot. You can also connect your own Google Form URL below.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("Ask for review on reopen", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                            Text(
                                "Prompts once on your second reopen (turn off anytime).",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = settings.feedbackPromptEnabled,
                            onCheckedChange = { enabled ->
                                db.updateSettings(
                                    db.settings.value.copy(
                                        feedbackPromptEnabled = enabled
                                    )
                                )
                                statusBanner = if (enabled) {
                                    "Reopen review prompt enabled."
                                } else {
                                    "Reopen review prompt turned off."
                                }
                            }
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = {
                                feedbackInitialMode = FeedbackMode.APP_REVIEW
                                showFeedbackDialog = true
                            },
                            modifier = Modifier.weight(1f)
                        ) { Text("Review App", maxLines = 1) }
                        OutlinedButton(
                            onClick = {
                                feedbackInitialMode = FeedbackMode.BUG_REPORT
                                showFeedbackDialog = true
                            },
                            modifier = Modifier.weight(1f)
                        ) { Text("Report a Bug", maxLines = 1) }
                    }
                    val hasBuiltIn = builtInFeedbackEndpoint.startsWith("https://", ignoreCase = true)
                    if (hasBuiltIn) {
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                "Feedback Service: Connected (submissions sent automatically & privately)",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)
                            )
                        }
                    } else {
                        OutlinedTextField(
                            value = formUrlDraft,
                            onValueChange = { formUrlDraft = it },
                            label = { Text("Google Form / Sheet Web App URL") },
                            placeholder = { Text("https://script.google.com/macros/s/.../exec") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = {
                                    val cleaned = formUrlDraft.trim()
                                    val valid = cleaned.isEmpty() || cleaned.startsWith("https://", ignoreCase = true)
                                    if (!valid) {
                                        statusBanner = "Google Form URL must start with https://"
                                    } else {
                                        db.updateSettings(db.settings.value.copy(feedbackGoogleFormUrl = cleaned))
                                        statusBanner = if (cleaned.isEmpty()) "Google Form URL cleared." else "Google Form URL saved."
                                    }
                                },
                                modifier = Modifier.weight(1f)
                            ) { Text("Save Form URL", maxLines = 1) }
                            OutlinedButton(
                                enabled = settings.feedbackGoogleFormUrl.startsWith("https://", ignoreCase = true),
                                onClick = {
                                    runCatching {
                                        context.startActivity(
                                            Intent(Intent.ACTION_VIEW, Uri.parse(settings.feedbackGoogleFormUrl)).apply {
                                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                            }
                                        )
                                    }.onFailure { err ->
                                        statusBanner = "Could not open Google Form: ${err.message}"
                                    }
                                },
                                modifier = Modifier.weight(1f)
                            ) { Text("Open Form", maxLines = 1) }
                        }
                    }
                }
            }

            if (showFeedbackDialog) {
                FeedbackAndBugReportDialog(
                    db = db,
                    initialMode = feedbackInitialMode,
                    defaultEndpoint = builtInFeedbackEndpoint,
                    onDismiss = { showFeedbackDialog = false }
                )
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
                        Text("Version 1.0.5 • Upstream Credits & Open Source Licenses", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Icon(AppIcons.ArrowForward, "Open About")
                }
            }
        }
        }
    }
        }
    }

    if (showAiTutorials) {
        AiTutorialDialog(onDismiss = { showAiTutorials = false })
    }
    if (showFaqDialog) {
        FaqAndGuidesDialog(
            onDismiss = { showFaqDialog = false },
            onReplayTooltips = {
                db.updateSettings(
                    settings.copy(
                        onboardingTooltipsSkipped = false,
                        seenTooltipFeatureKeys = emptySet()
                    )
                )
                statusBanner = "Feature tooltips reset — highlighted tips will appear cleanly."
            }
        )
    }

    trackerLoginDialogId?.let { tid ->
        val label = com.margacis2.kotatsu.companion.core.SharedTrackersClient.trackerLabel(tid)
        AlertDialog(
            onDismissRequest = { if (!trackerActionBusy) trackerLoginDialogId = null },
            title = { Text("Connect $label") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Paste your personal $label OAuth access token. It is encrypted via Android Keystore.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    OutlinedTextField(
                        value = trackerTokenDraft,
                        onValueChange = { trackerTokenDraft = it },
                        label = { Text("Access Token") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(enabled = !trackerActionBusy && trackerTokenDraft.isNotBlank(), onClick = {
                    scope.launch {
                        trackerActionBusy = true
                        trackerRepo.connectWithToken(tid, trackerTokenDraft)
                            .onSuccess { meta ->
                                statusBanner = "Connected $label as ${meta.username}"
                                trackerAccountsTick++
                                trackerLoginDialogId = null
                            }
                            .onFailure { err ->
                                statusBanner = "$label auth failed: ${err.message}"
                            }
                        trackerActionBusy = false
                    }
                }) { Text(if (trackerActionBusy) "Verifying..." else "Connect") }
            },
            dismissButton = {
                TextButton(enabled = !trackerActionBusy, onClick = { trackerLoginDialogId = null }) { Text("Cancel") }
            }
        )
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
                windowInsets = WindowInsets(0, 0, 0, 0),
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
                        Text("Version 1.0.5 (Android Native Edition) • GNU GPL v3.0", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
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
                                                val newer = CompanionReleaseLinks.isRemoteReleaseNewer("1.0.5", rel.versionTag)
                                                releaseLookupStatus = if (newer) {
                                                    "Update Available: ${rel.versionTag} (Current: v1.0.5)"
                                                } else {
                                                    "Up to date on v1.0.5 (GitHub: ${rel.versionTag})"
                                                }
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AiCacheLimitSelector(
    maxMb: Int,
    onSelectMb: (Int) -> Unit
) {
    val options = remember { listOf(128, 256, 512, 1024, 2048, 0) }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            "AI Generated Cache Limit: ${if (maxMb <= 0) "Unlimited" else "$maxMb MB"}",
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold
        )
        Text(
            "Automatically trims oldest AI colorized / translated / panel cached pages above this cap.",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            options.forEach { mb ->
                FilterChip(
                    selected = maxMb == mb,
                    onClick = { onSelectMb(mb) },
                    label = {
                        Text(
                            if (mb == 0) "Unlimited" else if (mb >= 1024) "${mb / 1024} GB" else "$mb MB",
                            style = MaterialTheme.typography.labelSmall
                        )
                    }
                )
            }
        }
    }
}

private data class MobileTelemetryModelChip(
    val id: String,
    val name: String,
    val meta: String,
    val isActive: Boolean,
    val onToggle: () -> Unit
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MobileAndPcLiveTelemetryCard(
    db: KotatsuAndroidDatabase,
    settings: AndroidSettings,
    colorManager: AndroidColorizationManager,
    translationManager: MangaTranslationManager,
    transferManager: TransferManager?,
    pairedPcs: List<PairedPcEntity>
) {
    val scope = rememberCoroutineScope()
    var hw by remember { mutableStateOf(colorManager.inspectDeviceHardware()) }
    var mobileUsage by remember { mutableStateOf(AndroidHardwareDetector.sampleMobileLiveUsage()) }
    LaunchedEffect(Unit) {
        while (isActive) {
            if (!com.margacis2.kotatsu.android.core.common.AndroidHardwareDetector.isAppInBackground()) {
                val pair = withContext(Dispatchers.IO) {
                    colorManager.inspectDeviceHardware() to AndroidHardwareDetector.sampleMobileLiveUsage()
                }
                hw = pair.first
                mobileUsage = pair.second
            }
            delay(2000)
        }
    }

    val activePc = remember(pairedPcs) { pairedPcs.firstOrNull { it.isActive } }
    var pcCap by remember { mutableStateOf<PcAiCapabilitiesDto?>(null) }
    var modelToggleFeedback by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(activePc?.pcId, transferManager) {
        if (activePc == null || transferManager == null) {
            pcCap = null
            return@LaunchedEffect
        }
        while (isActive) {
            if (!com.margacis2.kotatsu.android.core.common.AndroidHardwareDetector.isAppInBackground()) {
                transferManager.api.fetchPcAiCapabilities(activePc).onSuccess { pcCap = it }
            }
            delay(4000)
        }
    }

    val colorStates by colorManager.modelStates.collectAsState()
    val translationStates by translationManager.modelManager.modelStates.collectAsState()
    val panelMgr = remember(db) { AndroidPanelModelManager(db) }
    val panelStatuses by panelMgr.statuses.collectAsState()

    val usedRamMb = (hw.totalRamMb - hw.availRamMb).coerceAtLeast(0L)
    val ramFrac = if (hw.totalRamMb > 0L) (usedRamMb.toFloat() / hw.totalRamMb.toFloat()).coerceIn(0f, 1f) else 0f
    val cpuFrac = ((mobileUsage.cpuClockPercent.takeIf { it >= 0 } ?: mobileUsage.appCpuPercent) / 100f).coerceIn(0f, 1f)
    val animatedMobileCpu by animateFloatAsState(
        targetValue = cpuFrac,
        animationSpec = tween(durationMillis = 550, easing = FastOutSlowInEasing),
        label = "mobile_cpu"
    )
    val animatedRam by animateFloatAsState(
        targetValue = ramFrac,
        animationSpec = tween(durationMillis = 550, easing = FastOutSlowInEasing),
        label = "mobile_ram"
    )
    val animatedBattery by animateFloatAsState(
        targetValue = (hw.batteryPercent / 100f).coerceIn(0f, 1f),
        animationSpec = tween(durationMillis = 550, easing = FastOutSlowInEasing),
        label = "mobile_battery"
    )

    val installedMobileColor = colorManager.availableModels
        .filter { colorStates[it.id] is AndroidModelDownloadState.Installed }
        .map { spec ->
            val active = spec.id == settings.activeColorModelId
            MobileTelemetryModelChip(
                id = spec.id,
                name = spec.name,
                meta = "Color • ${FormatUtils.formatSizeBytes(spec.expectedSizeBytes)}",
                isActive = active,
                onToggle = {
                    val nextId = if (active) "" else spec.id
                    db.updateSettings(settings.copy(activeColorModelId = nextId))
                    if (active) colorManager.unloadActiveModelSession()
                    modelToggleFeedback = if (nextId.isBlank()) "Deactivated ${spec.name} on phone." else "Activated ${spec.name} on phone."
                }
            )
        }

    fun isTransActive(spec: SharedTranslationModelSpec): Boolean {
        if (spec.id in settings.disabledTranslationModelIds) return false
        return when (spec.purpose) {
            SharedTranslationPurpose.TEXT_DETECTION -> settings.activeTextDetectorModelId == spec.id
            SharedTranslationPurpose.OCR -> when (spec.id) {
                "ppocr_v5_korean_mobile" -> settings.preferredKoOcrModelId == spec.id
                "ppocr_v5_cjk_server" -> settings.preferredZhOcrModelId == spec.id
                "ppocr_v5_english_mobile" -> settings.preferredEnOcrModelId == spec.id
                else -> settings.preferredJaOcrModelId == spec.id
            }
            SharedTranslationPurpose.TRANSLATION -> true
            SharedTranslationPurpose.INPAINTING -> settings.activeInpaintModelId == spec.id
        }
    }

    fun toggleTransModel(spec: SharedTranslationModelSpec, currentlyActive: Boolean) {
        val updated = if (currentlyActive) {
            val nextDisabled = settings.disabledTranslationModelIds + spec.id
            when (spec.purpose) {
                SharedTranslationPurpose.TEXT_DETECTION -> settings.copy(
                    activeTextDetectorModelId = if (settings.activeTextDetectorModelId == spec.id) "" else settings.activeTextDetectorModelId,
                    disabledTranslationModelIds = nextDisabled
                )
                SharedTranslationPurpose.OCR -> when (spec.id) {
                    "ppocr_v5_korean_mobile" -> settings.copy(preferredKoOcrModelId = if (settings.preferredKoOcrModelId == spec.id) "" else settings.preferredKoOcrModelId, disabledTranslationModelIds = nextDisabled)
                    "ppocr_v5_cjk_server" -> settings.copy(preferredZhOcrModelId = if (settings.preferredZhOcrModelId == spec.id) "" else settings.preferredZhOcrModelId, disabledTranslationModelIds = nextDisabled)
                    "ppocr_v5_english_mobile" -> settings.copy(preferredEnOcrModelId = if (settings.preferredEnOcrModelId == spec.id) "" else settings.preferredEnOcrModelId, disabledTranslationModelIds = nextDisabled)
                    else -> settings.copy(preferredJaOcrModelId = if (settings.preferredJaOcrModelId == spec.id) "" else settings.preferredJaOcrModelId, disabledTranslationModelIds = nextDisabled)
                }
                SharedTranslationPurpose.INPAINTING -> settings.copy(
                    activeInpaintModelId = if (settings.activeInpaintModelId == spec.id) "" else settings.activeInpaintModelId,
                    disabledTranslationModelIds = nextDisabled
                )
                SharedTranslationPurpose.TRANSLATION -> settings.copy(disabledTranslationModelIds = nextDisabled)
            }
        } else {
            val nextDisabled = settings.disabledTranslationModelIds - spec.id
            when (spec.purpose) {
                SharedTranslationPurpose.TEXT_DETECTION -> settings.copy(activeTextDetectorModelId = spec.id, disabledTranslationModelIds = nextDisabled)
                SharedTranslationPurpose.OCR -> when (spec.id) {
                    "ppocr_v5_korean_mobile" -> settings.copy(preferredKoOcrModelId = spec.id, disabledTranslationModelIds = nextDisabled)
                    "ppocr_v5_cjk_server" -> settings.copy(preferredZhOcrModelId = spec.id, disabledTranslationModelIds = nextDisabled)
                    "ppocr_v5_english_mobile" -> settings.copy(preferredEnOcrModelId = spec.id, disabledTranslationModelIds = nextDisabled)
                    else -> settings.copy(preferredJaOcrModelId = spec.id, disabledTranslationModelIds = nextDisabled)
                }
                SharedTranslationPurpose.INPAINTING -> settings.copy(activeInpaintModelId = spec.id, disabledTranslationModelIds = nextDisabled)
                SharedTranslationPurpose.TRANSLATION -> settings.copy(disabledTranslationModelIds = nextDisabled)
            }
        }
        db.updateSettings(updated)
        if (currentlyActive) translationManager.releaseIdleMemory()
        modelToggleFeedback = if (currentlyActive) "Deactivated ${spec.name} on phone." else "Activated ${spec.name} on phone."
    }

    val installedMobileTrans = translationManager.modelManager.availableModels
        .filter { translationStates[it.id] is AndroidModelDownloadState.Installed }
        .map { spec ->
            val active = isTransActive(spec)
            MobileTelemetryModelChip(
                id = spec.id,
                name = spec.name,
                meta = "${spec.purpose.label} • ${FormatUtils.formatSizeBytes(spec.expectedSizeBytes)}",
                isActive = active,
                onToggle = { toggleTransModel(spec, active) }
            )
        }
    val installedMobilePanels = AndroidPanelModelVariant.entries.mapNotNull { v ->
        val st = panelStatuses[v]
        if (st is AndroidPanelModelStatus.Installed) {
            val active = v.id == settings.selectedPanelModelId
            MobileTelemetryModelChip(
                id = v.id,
                name = v.displayName,
                meta = "Panel • ${"%.1f".format(st.sizeMb)} MB",
                isActive = active,
                onToggle = {
                    val nextId = if (active) "" else v.id
                    db.updateSettings(settings.copy(selectedPanelModelId = nextId))
                    modelToggleFeedback = if (nextId.isBlank()) "Deactivated ${v.displayName} on phone." else "Activated ${v.displayName} on phone."
                }
            )
        } else null
    }
    val allMobileInstalled = installedMobileColor + installedMobileTrans + installedMobilePanels

    EditorialCard {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Live Hardware & AI Models", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Text(
                        "${Build.MANUFACTURER} ${Build.MODEL} • ${hw.cpuCores} cores • NNAPI ${if (hw.supportsNnapi) "Ready" else "CPU"} • ${allMobileInstalled.size} model(s)",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Text(
                    "LIVE",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.Bold
                )
            }

            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                val freqSuffix = if (mobileUsage.cpuAvgFreqMhz > 0) " • ${mobileUsage.cpuAvgFreqMhz} MHz" else ""
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(
                        "Phone CPU Clock/Usage$freqSuffix (App ${mobileUsage.appCpuPercent}%)",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text("${(cpuFrac * 100).toInt()}%", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                }
                LinearProgressIndicator(
                    progress = { animatedMobileCpu },
                    modifier = Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(4.dp))
                )
            }

            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(
                        "Phone RAM: ${"%.1f".format(usedRamMb / 1024.0)} / ${"%.1f".format(hw.totalRamMb / 1024.0)} GB (App ${mobileUsage.appHeapUsedMb}/${mobileUsage.appHeapMaxMb} MB)",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text("${(ramFrac * 100).toInt()}%", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                }
                LinearProgressIndicator(
                    progress = { animatedRam },
                    modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(4.dp))
                )
            }

            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(
                        "Thermal: ${hw.thermalStatusLabel} • Battery: ${hw.batteryPercent}%${if (hw.isCharging) " (Charging)" else ""}",
                        style = MaterialTheme.typography.labelMedium
                    )
                    Text(hw.recommendedProfile.label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.tertiary)
                }
                LinearProgressIndicator(
                    progress = { animatedBattery },
                    color = MaterialTheme.colorScheme.tertiary,
                    modifier = Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(4.dp))
                )
            }

            var mobileModelsExpanded by remember { mutableStateOf(false) }
            val activeMobileModels = allMobileInstalled.filter { it.isActive }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .clickable { mobileModelsExpanded = !mobileModelsExpanded }
                    .padding(vertical = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "Active Mobile Models (${activeMobileModels.size}/${allMobileInstalled.size})",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary
                )
                Text(
                    if (mobileModelsExpanded) "Hide ▲" else "Manage ▾",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.SemiBold
                )
            }
            if (activeMobileModels.isEmpty() && !mobileModelsExpanded) {
                Text(
                    if (allMobileInstalled.isEmpty()) "No mobile ONNX models downloaded yet — tap AI Studio or use Paired PC."
                    else "All downloaded models are paused — tap Manage ▾ to activate.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else if (!mobileModelsExpanded) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    activeMobileModels.forEach { chip ->
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = MaterialTheme.colorScheme.primaryContainer
                        ) {
                            Text(
                                "${chip.name} • ACTIVE",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                        }
                    }
                }
            }
            androidx.compose.animation.AnimatedVisibility(visible = mobileModelsExpanded) {
                if (allMobileInstalled.isEmpty()) {
                    Text(
                        "No mobile ONNX models downloaded yet — install lightweight models in AI Studio or offload to your Paired PC.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        allMobileInstalled.forEach { chip ->
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = if (chip.isActive) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable { chip.onToggle() }
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            chip.name,
                                            style = MaterialTheme.typography.labelMedium,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            color = if (chip.isActive) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface
                                        )
                                        Text(chip.meta, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                    Text(
                                        if (chip.isActive) "ACTIVE" else "OFF",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.Bold,
                                        color = if (chip.isActive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                }
            }

            pcCap?.let { cap ->
                HorizontalDivider()
                val pcRamFrac = if (cap.totalRamMb > 0L) (cap.usedRamMb.toFloat() / cap.totalRamMb.toFloat()).coerceIn(0f, 1f) else 0f
                val pcGpuFrac = if (cap.gpuLoadPercent >= 0) (cap.gpuLoadPercent / 100f).coerceIn(0f, 1f) else -1f
                val pcAnimatedCpu by animateFloatAsState(
                    targetValue = (cap.cpuLoadPercent / 100f).coerceIn(0f, 1f),
                    animationSpec = tween(durationMillis = 550, easing = FastOutSlowInEasing),
                    label = "paired_pc_cpu"
                )
                val pcAnimatedRam by animateFloatAsState(
                    targetValue = pcRamFrac,
                    animationSpec = tween(durationMillis = 550, easing = FastOutSlowInEasing),
                    label = "paired_pc_ram"
                )
                val pcAnimatedGpu by animateFloatAsState(
                    targetValue = pcGpuFrac.coerceIn(0f, 1f),
                    animationSpec = tween(durationMillis = 550, easing = FastOutSlowInEasing),
                    label = "paired_pc_gpu"
                )
                val pcModelsTotal = cap.pcModelDetails.size.takeIf { it > 0 } ?: (
                    cap.installedColorModels.size +
                        cap.installedTranslationModels.size +
                        cap.installedPanelModels.size +
                        cap.installedEnhancementModels.size
                    )

                Text(
                    "Paired PC (${cap.pcName}) • Live Hardware",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary
                )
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
                        progress = { pcAnimatedCpu },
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
                        progress = { pcAnimatedRam },
                        modifier = Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(4.dp))
                    )
                }
                if (cap.gpuName.isNotBlank() || cap.gpuLoadPercent >= 0) {
                    val vramUsedText = if (cap.gpuUsedVramMb >= 0L && cap.gpuVramMb > 0L) {
                        " • VRAM ${"%.1f".format(cap.gpuUsedVramMb / 1024.0)}/${"%.1f".format(cap.gpuVramMb / 1024.0)} GB"
                    } else if (cap.gpuVramMb > 0L) {
                        " (${"%.1f".format(cap.gpuVramMb / 1024.0)} GB)"
                    } else ""
                    val loadLabel = if (cap.gpuLoadPercent >= 0) "${cap.gpuLoadPercent}%" else if (cap.directMlAvailable) "DirectML" else "CPU"
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(
                            "PC GPU: ${cap.gpuName.ifBlank { "Adapter" }}$vramUsedText",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.tertiary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        Text(loadLabel, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.tertiary)
                    }
                    if (pcGpuFrac >= 0f) {
                        LinearProgressIndicator(
                            progress = { pcAnimatedGpu },
                            color = MaterialTheme.colorScheme.tertiary,
                            modifier = Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(4.dp))
                        )
                    }
                }
                var pcModelsExpanded by remember { mutableStateOf(false) }
                val activePcModels = cap.pcModelDetails.filter { it.isActive }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { pcModelsExpanded = !pcModelsExpanded }
                        .padding(vertical = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "Active PC Models (${activePcModels.size}/$pcModelsTotal)",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        if (pcModelsExpanded) "Hide ▲" else "Manage ▾",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                if (cap.pcModelDetails.isNotEmpty()) {
                    if (!pcModelsExpanded) {
                        if (activePcModels.isEmpty()) {
                            Text(
                                "All PC models are paused — tap Manage ▾ to activate.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                activePcModels.forEach { pcModel ->
                                    Surface(
                                        shape = RoundedCornerShape(8.dp),
                                        color = MaterialTheme.colorScheme.primaryContainer
                                    ) {
                                        Text(
                                            "${pcModel.name} • ACTIVE",
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                    androidx.compose.animation.AnimatedVisibility(visible = pcModelsExpanded) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            cap.pcModelDetails.forEach { pcModel ->
                                Surface(
                                    shape = RoundedCornerShape(10.dp),
                                    color = if (pcModel.isActive) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(10.dp))
                                        .clickable {
                                            val pc = activePc ?: return@clickable
                                            scope.launch {
                                                modelToggleFeedback = "Updating ${pcModel.name} on ${pc.pcName}..."
                                                val res = withContext(Dispatchers.IO) {
                                                    transferManager?.api?.togglePcModelActive(
                                                        pc = pc,
                                                        category = pcModel.category,
                                                        modelId = pcModel.id,
                                                        active = !pcModel.isActive
                                                    )
                                                }
                                                res?.onSuccess { resp ->
                                                    modelToggleFeedback = resp.message.ifBlank {
                                                        if (resp.active) "Activated ${pcModel.name} on PC" else "Deactivated ${pcModel.name} on PC"
                                                    }
                                                    withContext(Dispatchers.IO) {
                                                        transferManager?.api?.fetchPcAiCapabilities(pc)?.onSuccess { pcCap = it }
                                                    }
                                                }?.onFailure { err ->
                                                    modelToggleFeedback = "PC toggle failed: ${err.message}"
                                                }
                                            }
                                        }
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(Modifier.weight(1f)) {
                                            Text(
                                                pcModel.name,
                                                style = MaterialTheme.typography.labelMedium,
                                                fontWeight = FontWeight.SemiBold,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                color = if (pcModel.isActive) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface
                                            )
                                            val sizeLabel = if (pcModel.sizeMb > 0) " • ${pcModel.sizeMb} MB" else ""
                                            Text(
                                                "${pcModel.category}$sizeLabel",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                        Text(
                                            if (pcModel.isActive) "ACTIVE" else "OFF",
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = FontWeight.Bold,
                                            color = if (pcModel.isActive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                            }
                        }
                    }
                } else {
                    Text(
                        "PC Models: $pcModelsTotal • Active Color: ${cap.activeColorModelId.ifBlank { "None" }}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            modelToggleFeedback?.let { msg ->
                Text(
                    msg,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }
        }
    }
}

@Composable
private fun ChangeNsfwPasswordDialog(
    db: KotatsuAndroidDatabase,
    settings: AndroidSettings,
    onDismiss: () -> Unit,
    onChanged: (String) -> Unit
) {
    val scope = rememberCoroutineScope()
    var currentSecret by remember { mutableStateOf("") }
    var newLockType by remember { mutableStateOf(settings.appLockType.ifBlank { "PIN4" }) }
    var newSecret by remember { mutableStateOf("") }
    var confirmSecret by remember { mutableStateOf("") }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("Change NSFW Lock Password") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = currentSecret,
                    onValueChange = { currentSecret = it; errorMsg = null },
                    label = { Text("Current Password / PIN") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth()
                )
                Text("New Lock Type", style = MaterialTheme.typography.labelMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("PIN4" to "4-Digit", "PIN6" to "6-Digit", "ALPHANUMERIC" to "Password").forEach { (code, label) ->
                        FilterChip(
                            selected = newLockType == code,
                            onClick = { newLockType = code; newSecret = ""; confirmSecret = ""; errorMsg = null },
                            label = { Text(label, maxLines = 1) }
                        )
                    }
                }
                OutlinedTextField(
                    value = newSecret,
                    onValueChange = { newSecret = it; errorMsg = null },
                    label = { Text("New Password / PIN") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = confirmSecret,
                    onValueChange = { confirmSecret = it; errorMsg = null },
                    label = { Text("Confirm New Password / PIN") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth()
                )
                if (errorMsg != null) {
                    Text(errorMsg.orEmpty(), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            Button(
                enabled = !busy,
                onClick = {
                    if (currentSecret.isBlank()) {
                        errorMsg = "Enter your current password or PIN."
                        return@Button
                    }
                    val formatErr = com.margacis2.kotatsu.android.core.database.AppLockSecurity.validateCredentialFormat(newLockType, newSecret)
                    if (formatErr != null) {
                        errorMsg = formatErr
                        return@Button
                    }
                    if (newSecret.trim() != confirmSecret.trim()) {
                        errorMsg = "New password and confirmation do not match."
                        return@Button
                    }
                    busy = true
                    scope.launch {
                        val validCurrent = withContext(Dispatchers.Default) {
                            com.margacis2.kotatsu.android.core.database.AppLockSecurity.verifyCredential(
                                currentSecret,
                                settings.appLockHashEncrypted
                            )
                        }
                        if (!validCurrent) {
                            busy = false
                            errorMsg = "Current password is incorrect."
                            return@launch
                        }
                        val newEncryptedHash = withContext(Dispatchers.Default) {
                            com.margacis2.kotatsu.android.core.database.AppLockSecurity.protectCredential(newSecret)
                        }
                        db.updateSettings(
                            settings.copy(
                                appLockConfigured = true,
                                appLockType = newLockType,
                                appLockHashEncrypted = newEncryptedHash
                            )
                        )
                        busy = false
                        onChanged("NSFW lock password updated successfully.")
                    }
                }
            ) {
                Text(if (busy) "Saving..." else "Update")
            }
        },
        dismissButton = {
            TextButton(enabled = !busy, onClick = onDismiss) { Text("Cancel") }
        }
    )
}
