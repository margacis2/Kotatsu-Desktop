package com.margacis2.kotatsu

import androidx.compose.ui.window.Tray
import androidx.compose.ui.graphics.asComposeImageBitmap
import org.koitharu.kotatsu.parsers.model.ContentRating
import coil3.disk.DiskCache
import coil3.memory.MemoryCache
import okio.Path.Companion.toOkioPath
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import com.margacis2.kotatsu.ai.enhancement.EnhancementService
import com.margacis2.kotatsu.ai.translation.DesktopTranslationService
import com.margacis2.kotatsu.ai.translation.TranslationModelState
import kotlinx.coroutines.isActive
import androidx.compose.animation.fadeIn
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ScrollState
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
import com.margacis2.kotatsu.ai.colorization.ColorizationService
import com.margacis2.kotatsu.ai.colorization.ModelDownloadState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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

@Composable
private fun PreferenceClickRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    subtitle: String,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(24.dp)
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.secondary
            )
        }
    }
}

@Composable
private fun PreferenceSwitchRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .clickable { onCheckedChange(!checked) }
            .padding(horizontal = 8.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(24.dp)
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.secondary
            )
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun <T> SingleChoicePreferenceDialog(
    title: String,
    options: List<Pair<T, String>>,
    selectedValue: T,
    onSelect: (T) -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title, style = MaterialTheme.typography.headlineSmall) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                options.forEach { (value, label) ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .clickable {
                                onSelect(value)
                                onDismiss()
                            }
                            .padding(vertical = 8.dp, horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        RadioButton(
                            selected = value == selectedValue,
                            onClick = {
                                onSelect(value)
                                onDismiss()
                            }
                        )
                        Text(text = label, style = MaterialTheme.typography.bodyLarge)
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}


@OptIn(DirectParsersAccess::class)
@Composable
fun SettingsScreen(
    appSettings: AppSettings,
    userStore: UserDataStore,
    service: MangaService,
    downloadManager: ChapterDownloadManager,
    panelModelManager: PanelModelManager,
    isCheckingUpdates: Boolean = false,
    externalUpdateStatus: String? = null,
    onCheckUpdatesNow: () -> Unit = {},
    onSettingsChanged: (AppSettings) -> Unit,
    onDataRestoredOrCleared: () -> Unit,
    colorizationService: ColorizationService? = null,
    translationService: DesktopTranslationService? = null,
    enhancementService: EnhancementService? = null,
    activeSubScreen: SettingsSubScreen? = null,
    onActiveSubScreenChange: ((SettingsSubScreen?) -> Unit)? = null
)
{
    var internalSubScreen by remember { mutableStateOf(activeSubScreen) }
    val resolvedSubScreen = if (onActiveSubScreenChange != null) activeSubScreen else internalSubScreen
    fun updateSubScreen(target: SettingsSubScreen?) {
        if (onActiveSubScreenChange != null) {
            onActiveSubScreenChange(target)
        } else {
            internalSubScreen = target
        }
    }
    var statusMessage by remember { mutableStateOf<String?>(null) }
    var showAiTutorials by remember { mutableStateOf(false) }
    var showFaqDialog by remember { mutableStateOf(false) }

    val rootScrollState = rememberScrollState()
    val settingsScope = rememberCoroutineScope()

    Box(modifier = Modifier.fillMaxSize()) {
        AnimatedContent(
            targetState = resolvedSubScreen,
            transitionSpec = {
                (fadeIn(animationSpec = tween(160)) + slideInHorizontally(animationSpec = tween(180)) { fullWidth ->
                    if (targetState != null) fullWidth / 24 else -fullWidth / 24
                }) togetherWith fadeOut(animationSpec = tween(120))
            },
            label = "settings_subscreen"
        ) { currentScreen ->
            val pageScrollState = if (currentScreen == null) {
                rootScrollState
            } else {
                remember(currentScreen) { ScrollState(0) }
            }
            Box(modifier = Modifier.fillMaxSize()) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(pageScrollState)
                        .padding(start = 24.dp, top = 24.dp, end = 32.dp, bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
        if (currentScreen == null) {
            Text("Settings", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            Text(
                "Choose a category to configure your desktop experience",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.secondary
            )

            Card(
                onClick = { showAiTutorials = true },
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(18.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    Surface(
                        color = MaterialTheme.colorScheme.tertiaryContainer,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.size(44.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.Rounded.AutoAwesome,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onTertiaryContainer
                            )
                        }
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text("AI & Features Tutorial (Animated Guide)", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        Text(
                            "Interactive visual walkthrough of AI Colorizer styles, Panel View, Free Online Translator, LAN PC Offload & Sync",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.secondary
                        )
                    }
                    Icon(
                        Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                        contentDescription = "Open Tutorials",
                        tint = MaterialTheme.colorScheme.secondary
                    )
                }
            }

            Card(
                onClick = { showFaqDialog = true },
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(18.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    Surface(
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.size(44.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.Rounded.HelpOutline,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSecondaryContainer
                            )
                        }
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text("FAQ & Setup Guides", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        Text(
                            "4-Stage AI Translator setup, Downloads 429 retry backoff, AI Cache Limit & Mobile Sync answers",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.secondary
                        )
                    }
                    Icon(
                        Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                        contentDescription = "Open FAQ",
                        tint = MaterialTheme.colorScheme.secondary
                    )
                }
            }

            LivePcHardwareAndModelsCard(
                appSettings = appSettings,
                colorizationService = colorizationService,
                translationService = translationService,
                panelModelManager = panelModelManager,
                enhancementService = enhancementService,
                compact = true,
                onOpenDetails = {
                    statusMessage = null
                    updateSubScreen(SettingsSubScreen.PERFORMANCE)
                }
            )

            SettingsSubScreen.entries.forEach { screen ->
                Card(
                    onClick = {
                        statusMessage = null
                        updateSubScreen(screen)
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(18.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        Surface(
                            color = MaterialTheme.colorScheme.primaryContainer,
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.size(44.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = screen.icon,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onPrimaryContainer
                                )
                            }
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(screen.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                            Text(
                                screen.subtitle,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.secondary
                            )
                        }
                        Icon(
                            Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                            contentDescription = "Open ${screen.title}",
                            tint = MaterialTheme.colorScheme.secondary
                        )
                    }
                }
            }
        } else {
            // Sub-screen Header with Back Button
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                OutlinedButton(onClick = {
                    statusMessage = null
                    updateSubScreen(null)
                }) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Settings")
                }
                Text(currentScreen.title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            }

            when (currentScreen) {
                SettingsSubScreen.APPEARANCE -> {
                    var showThemeDialog by remember { mutableStateOf(false) }
                    var showCustomThemeDialog by remember { mutableStateOf(false) }
                    var showLanguageDialog by remember { mutableStateOf(false) }
                    var showScrollTuningDialog by remember { mutableStateOf(false) }
                    val visibleThemes = remember {
                        AppThemeMode.entries.filter { !it.isSeasonal || isChristmasSeason() }
                    }
                    val currentThemeLabel = remember(appSettings.appThemeMode) {
                        runCatching { AppThemeMode.valueOf(appSettings.appThemeMode).label }.getOrDefault("Dark")
                    }
                    val currentLangLabel = when (appSettings.defaultLanguage) {
                        "en" -> "English (EN)"
                        "all" -> "All Languages"
                        "ja" -> "Japanese (JA)"
                        "ko" -> "Korean (KO)"
                        else -> appSettings.defaultLanguage.uppercase()
                    }

                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                text = "Theme & Visuals",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                            PreferenceClickRow(
                                icon = Icons.Rounded.Palette,
                                title = "App theme",
                                subtitle = currentThemeLabel,
                                onClick = { showThemeDialog = true }
                            )
                            if (appSettings.appThemeMode == AppThemeMode.CUSTOM.name) {
                                PreferenceClickRow(
                                    icon = Icons.Rounded.Tune,
                                    title = "Custom theme studio",
                                    subtitle = "Edit primary, secondary, background & card RGB colors",
                                    onClick = { showCustomThemeDialog = true }
                                )
                            }
                            PreferenceSwitchRow(
                                icon = Icons.Rounded.AcUnit,
                                title = "Falling snow overlay",
                                subtitle = "Gentle snowflakes across library screens (fades out while reading)",
                                checked = appSettings.christmasSnowEnabled,
                                onCheckedChange = { onSettingsChanged(appSettings.copy(christmasSnowEnabled = it)) }
                            )

                            PreferenceSwitchRow(
                                icon = Icons.Rounded.SwapVert,
                                title = "Smooth mouse-wheel scrolling",
                                subtitle = "Fluid spring-animated scrolling across library, search, and settings",
                                checked = appSettings.smoothScrollEnabled,
                                onCheckedChange = { onSettingsChanged(appSettings.copy(smoothScrollEnabled = it)) }
                            )
                            if (appSettings.smoothScrollEnabled) {
                                PreferenceClickRow(
                                    icon = Icons.Rounded.Tune,
                                    title = "Scroll smoothness & speed",
                                    subtitle = "Speed: ${appSettings.smoothScrollStepPx.toInt()} px • Glide softness: ${
                                        when {
                                            appSettings.smoothScrollStiffness <= 190f -> "Ultra Soft"
                                            appSettings.smoothScrollStiffness <= 300f -> "Balanced"
                                            else -> "Snappy"
                                        }
                                    }",
                                    onClick = { showScrollTuningDialog = true }
                                )
                            }


                            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))

                            Text(
                                text = "Content & Privacy",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                            PreferenceClickRow(
                                icon = Icons.Rounded.Language,
                                title = "Default source language",
                                subtitle = currentLangLabel,
                                onClick = { showLanguageDialog = true }
                            )
                            PreferenceSwitchRow(
                                icon = Icons.Rounded.Block,
                                title = "Hide NSFW / adult content",
                                subtitle = "Filter out adult sources and NSFW-tagged titles",
                                checked = appSettings.hideNsfw,
                                onCheckedChange = { onSettingsChanged(appSettings.copy(hideNsfw = it)) }
                            )
                            if (!appSettings.hideNsfw) {
                                Surface(
                                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.25f),
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    PreferenceSwitchRow(
                                        icon = Icons.Rounded.VisibilityOff,
                                        title = "Incognito mode (18+ Privacy • Pause History)",
                                        subtitle = "NSFW is enabled — turn this on to browse/read without saving history",
                                        checked = appSettings.incognitoMode,
                                        onCheckedChange = { onSettingsChanged(appSettings.copy(incognitoMode = it)) }
                                    )
                                }
                            } else {
                                PreferenceSwitchRow(
                                    icon = Icons.Rounded.VisibilityOff,
                                    title = "Incognito mode",
                                    subtitle = "Pause reading history tracking while reading chapters",
                                    checked = appSettings.incognitoMode,
                                    onCheckedChange = { onSettingsChanged(appSettings.copy(incognitoMode = it)) }
                                )
                            }
                            PreferenceSwitchRow(
                                icon = Icons.Rounded.Visibility,
                                title = "Show Incognito toggle icon in Browse / Top bar",
                                subtitle = "Quickly turn Incognito on or off while browsing",
                                checked = appSettings.showBrowseIncognitoIcon,
                                onCheckedChange = { onSettingsChanged(appSettings.copy(showBrowseIncognitoIcon = it)) }
                            )
                        }
                    }

                    if (showThemeDialog) {
                        SingleChoicePreferenceDialog(
                            title = "App theme",
                            options = visibleThemes.map { it.name to it.label },
                            selectedValue = appSettings.appThemeMode,
                            onSelect = { selectedName ->
                                val mode = AppThemeMode.valueOf(selectedName)
                                val prev = if (mode == AppThemeMode.CHRISTMAS) appSettings.appThemeMode else appSettings.previousThemeMode
                                onSettingsChanged(
                                    appSettings.copy(
                                        appThemeMode = mode.name,
                                        previousThemeMode = prev,
                                        darkTheme = mode != AppThemeMode.LIGHT
                                    )
                                )
                                if (mode == AppThemeMode.CUSTOM) showCustomThemeDialog = true
                            },
                            onDismiss = { showThemeDialog = false }
                        )
                    }

                    if (showLanguageDialog) {
                        SingleChoicePreferenceDialog(
                            title = "Default source language",
                            options = listOf(
                                "en" to "English (EN)",
                                "all" to "All Languages",
                                "ja" to "Japanese (JA)",
                                "ko" to "Korean (KO)"
                            ),
                            selectedValue = appSettings.defaultLanguage,
                            onSelect = { onSettingsChanged(appSettings.copy(defaultLanguage = it)) },
                            onDismiss = { showLanguageDialog = false }
                        )
                    }
                    if (showCustomThemeDialog) {
                        // 0 = Primary Accent, 1 = Secondary Accent, 2 = Background, 3 = Card Surface
                        var activeTarget by remember { mutableStateOf(0) }

                        val targetLabels = listOf("Primary Accent", "Secondary", "Background", "Card Surface")
                        val currentTargetArgb: Long = when (activeTarget) {
                            0 -> appSettings.customPrimaryColor
                            1 -> appSettings.customSecondaryColor
                            2 -> appSettings.customBackgroundColor
                            else -> appSettings.customCardColor
                        }

                        val rVal = ((currentTargetArgb shr 16) and 0xFF).toInt()
                        val gVal = ((currentTargetArgb shr 8) and 0xFF).toInt()
                        val bVal = (currentTargetArgb and 0xFF).toInt()

                        var hexInput by remember(activeTarget, currentTargetArgb) {
                            mutableStateOf(String.format("#%02X%02X%02X", rVal, gVal, bVal))
                        }

                        fun applyColorToActiveTarget(newArgb: Long) {
                            val updated = when (activeTarget) {
                                0 -> appSettings.copy(appThemeMode = AppThemeMode.CUSTOM.name, customPrimaryColor = newArgb)
                                1 -> appSettings.copy(appThemeMode = AppThemeMode.CUSTOM.name, customSecondaryColor = newArgb)
                                2 -> appSettings.copy(
                                    appThemeMode = AppThemeMode.CUSTOM.name,
                                    customBackgroundColor = newArgb,
                                    darkTheme = Color(newArgb.toInt()).luminance() <= 0.5f
                                )
                                else -> appSettings.copy(appThemeMode = AppThemeMode.CUSTOM.name, customCardColor = newArgb)
                            }
                            onSettingsChanged(updated)
                        }

                        fun updateRgb(r: Int, g: Int, b: Int) {
                            val argb = (0xFFL shl 24) or ((r.coerceIn(0, 255).toLong()) shl 16) or
                                    ((g.coerceIn(0, 255).toLong()) shl 8) or (b.coerceIn(0, 255).toLong())
                            applyColorToActiveTarget(argb)
                        }

                        val quickPresets = listOf(
                            "Kotatsu Blue" to 0xFF0060F0,
                            "Sky Blue" to 0xFF82B1FF,
                            "Crimson" to 0xFFFF5A5F,
                            "Emerald" to 0xFF6BCB9A,
                            "Sakura" to 0xFFFF80AB,
                            "Violet" to 0xFFB388FF,
                            "Amber" to 0xFFFFD54F,
                            "Slate Dark" to 0xFF10141B,
                            "Pure Black" to 0xFF000000,
                            "Warm Paper" to 0xFFF6F2E9,
                            "Clean White" to 0xFFFFFFFF
                        )

                        AlertDialog(
                            onDismissRequest = { showCustomThemeDialog = false },
                            title = {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    Icon(Icons.Rounded.Palette, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                                    Text("Custom Theme Studio", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                                }
                            },
                            text = {
                                Column(
                                    modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                                    verticalArrangement = Arrangement.spacedBy(12.dp)
                                ) {
                                    // 1. Choose which part of the UI to edit
                                    Text("Select Color Slot to Edit", style = MaterialTheme.typography.labelLarge)
                                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                                        targetLabels.forEachIndexed { index, label ->
                                            val slotColor = when (index) {
                                                0 -> Color(appSettings.customPrimaryColor.toInt())
                                                1 -> Color(appSettings.customSecondaryColor.toInt())
                                                2 -> Color(appSettings.customBackgroundColor.toInt())
                                                else -> Color(appSettings.customCardColor.toInt())
                                            }
                                            SegmentedButton(
                                                selected = activeTarget == index,
                                                onClick = { activeTarget = index },
                                                shape = SegmentedButtonDefaults.itemShape(index = index, count = targetLabels.size),
                                                icon = {
                                                    Box(
                                                        modifier = Modifier
                                                            .size(12.dp)
                                                            .clip(androidx.compose.foundation.shape.CircleShape)
                                                            .background(slotColor)
                                                    )
                                                },
                                                label = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                                            )
                                        }
                                    }

                                    // 2. Live Preview Swatch + #HEX Input
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(48.dp)
                                                .clip(RoundedCornerShape(10.dp))
                                                .background(Color(currentTargetArgb.toInt()))
                                        )
                                        OutlinedTextField(
                                            value = hexInput,
                                            onValueChange = { raw ->
                                                hexInput = raw
                                                val cleaned = raw.trim().removePrefix("#")
                                                if (cleaned.length == 6) {
                                                    cleaned.toLongOrNull(16)?.let { rgb ->
                                                        applyColorToActiveTarget(0xFF000000L or rgb)
                                                    }
                                                }
                                            },
                                            label = { Text("Hex Color (#RRGGBB)") },
                                            singleLine = true,
                                            modifier = Modifier.weight(1f)
                                        )
                                    }

                                    // 3. Red, Green, Blue Sliders
                                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                            Text("Red (R)", style = MaterialTheme.typography.labelMedium, color = Color(0xFFFF6B6B))
                                            Text("$rVal", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                                        }
                                        Slider(
                                            value = rVal.toFloat(),
                                            onValueChange = { updateRgb(it.toInt(), gVal, bVal) },
                                            valueRange = 0f..255f,
                                            colors = SliderDefaults.colors(
                                                thumbColor = Color(0xFFFF5252),
                                                activeTrackColor = Color(0xFFFF5252)
                                            )
                                        )

                                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                            Text("Green (G)", style = MaterialTheme.typography.labelMedium, color = Color(0xFF6BCB9A))
                                            Text("$gVal", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                                        }
                                        Slider(
                                            value = gVal.toFloat(),
                                            onValueChange = { updateRgb(rVal, it.toInt(), bVal) },
                                            valueRange = 0f..255f,
                                            colors = SliderDefaults.colors(
                                                thumbColor = Color(0xFF4CAF50),
                                                activeTrackColor = Color(0xFF4CAF50)
                                            )
                                        )

                                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                            Text("Blue (B)", style = MaterialTheme.typography.labelMedium, color = Color(0xFF82B1FF))
                                            Text("$bVal", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                                        }
                                        Slider(
                                            value = bVal.toFloat(),
                                            onValueChange = { updateRgb(rVal, gVal, it.toInt()) },
                                            valueRange = 0f..255f,
                                            colors = SliderDefaults.colors(
                                                thumbColor = Color(0xFF448AFF),
                                                activeTrackColor = Color(0xFF448AFF)
                                            )
                                        )
                                    }

                                    // 4. Quick One-Tap Swatches for the active slot
                                    Text("Quick Swatches", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.secondary)
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        quickPresets.forEach { (name, argb) ->
                                            FilterChip(
                                                selected = currentTargetArgb == argb,
                                                onClick = { applyColorToActiveTarget(argb) },
                                                leadingIcon = {
                                                    Box(
                                                        modifier = Modifier
                                                            .size(12.dp)
                                                            .clip(androidx.compose.foundation.shape.CircleShape)
                                                            .background(Color(argb.toInt()))
                                                    )
                                                },
                                                label = { Text(name) }
                                            )
                                        }
                                    }
                                }
                            },
                            confirmButton = {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    OutlinedButton(
                                        onClick = {
                                            onSettingsChanged(
                                                appSettings.copy(
                                                    appThemeMode = AppThemeMode.CUSTOM.name,
                                                    customPrimaryColor = 0xFF82B1FF,
                                                    customSecondaryColor = 0xFF80CBC4,
                                                    customBackgroundColor = 0xFF10131A,
                                                    customCardColor = 0xFF1B202C,
                                                    darkTheme = true
                                                )
                                            )
                                        }
                                    ) {
                                        Text("Reset Default")
                                    }
                                    Button(onClick = { showCustomThemeDialog = false }) {
                                        Text("Done")
                                    }
                                }
                            }
                        )
                    }
                    if (showScrollTuningDialog) {
                        // Map stiffness (550f snappy -> 120f ultra-smooth) to an intuitive 0..100% Smoothness slider
                        val smoothnessPercent = (((550f - appSettings.smoothScrollStiffness) / (550f - 120f)) * 100f)
                            .coerceIn(0f, 100f)

                        AlertDialog(
                            onDismissRequest = { showScrollTuningDialog = false },
                            title = { Text("Scroll Smoothness & Speed", style = MaterialTheme.typography.headlineSmall) },
                            text = {
                                Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                                    // 1. Fastness (Distance per wheel tick)
                                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween
                                        ) {
                                            Text("Fastness (Scroll speed)", style = MaterialTheme.typography.labelLarge)
                                            Text(
                                                "${appSettings.smoothScrollStepPx.toInt()} px/tick",
                                                style = MaterialTheme.typography.labelMedium,
                                                color = MaterialTheme.colorScheme.primary,
                                                fontWeight = FontWeight.Bold
                                            )
                                        }
                                        Slider(
                                            value = appSettings.smoothScrollStepPx,
                                            onValueChange = { newStep ->
                                                onSettingsChanged(appSettings.copy(smoothScrollStepPx = newStep))
                                            },
                                            valueRange = 60f..280f
                                        )
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween
                                        ) {
                                            Text("Slow", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.secondary)
                                            Text("Fast", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.secondary)
                                        }
                                    }

                                    // 2. Smoothness (Spring glide softness)
                                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween
                                        ) {
                                            Text("Smoothness (Glide softness)", style = MaterialTheme.typography.labelLarge)
                                            Text(
                                                "${smoothnessPercent.toInt()}%",
                                                style = MaterialTheme.typography.labelMedium,
                                                color = MaterialTheme.colorScheme.primary,
                                                fontWeight = FontWeight.Bold
                                            )
                                        }
                                        Slider(
                                            value = smoothnessPercent,
                                            onValueChange = { pct ->
                                                val mappedStiffness = 550f - ((pct / 100f) * (550f - 120f))
                                                onSettingsChanged(appSettings.copy(smoothScrollStiffness = mappedStiffness))
                                            },
                                            valueRange = 0f..100f
                                        )
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween
                                        ) {
                                            Text("Snappy", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.secondary)
                                            Text("Silky Glide", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.secondary)
                                        }
                                    }

                                    // Quick one-tap presets
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        listOf(
                                            Triple("Gentle", 110f, 180f),
                                            Triple("Balanced", 155f, 240f),
                                            Triple("Fast & Silky", 215f, 175f),
                                            Triple("Turbo", 260f, 340f)
                                        ).forEach { (label, presetStep, presetStiff) ->
                                            FilterChip(
                                                selected = kotlin.math.abs(appSettings.smoothScrollStepPx - presetStep) < 8f &&
                                                        kotlin.math.abs(appSettings.smoothScrollStiffness - presetStiff) < 15f,
                                                onClick = {
                                                    onSettingsChanged(
                                                        appSettings.copy(
                                                            smoothScrollStepPx = presetStep,
                                                            smoothScrollStiffness = presetStiff
                                                        )
                                                    )
                                                },
                                                label = { Text(label) }
                                            )
                                        }
                                    }
                                }
                            },
                            confirmButton = {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    TextButton(onClick = {
                                        onSettingsChanged(
                                            appSettings.copy(
                                                smoothScrollStepPx = 155f,
                                                smoothScrollStiffness = 240f
                                            )
                                        )
                                    }) {
                                        Text("Reset")
                                    }
                                    Button(onClick = { showScrollTuningDialog = false }) {
                                        Text("Done")
                                    }
                                }
                            }
                        )
                    }


                }

                SettingsSubScreen.READER -> {
                    // Dialog visibility flags
                    var showModeDialog by remember { mutableStateOf(false) }
                    var showTransitionDialog by remember { mutableStateOf(false) }
                    var showPanelModelDialog by remember { mutableStateOf(false) }
                    var showPanelDirDialog by remember { mutableStateOf(false) }
                    var showBgDialog by remember { mutableStateOf(false) }
                    var showFitDialog by remember { mutableStateOf(false) }
                    var showWebtoonGapDialog by remember { mutableStateOf(false) }
                    var showHudTimerDialog by remember { mutableStateOf(false) }

                    // Custom ONNX import dialog states
                    var pendingImportFile by remember { mutableStateOf<File?>(null) }
                    var isImportingCustomModel by remember { mutableStateOf(false) }
                    var importErrorText by remember { mutableStateOf<String?>(null) }
                    val latestSettings by rememberUpdatedState(appSettings)
                    var importModelName by remember { mutableStateOf("") }
                    var importModelArch by remember { mutableStateOf(PanelModelArchitecture.YOLO) }
                    var importFallbackSize by remember { mutableStateOf("640") }

                    val currentModeLabel = remember(appSettings.defaultReaderModeName) {
                        runCatching { ReaderMode.valueOf(appSettings.defaultReaderModeName).label }.getOrDefault("Single Page")
                    }
                    val currentTransitionLabel = remember(appSettings.pageTransitionStyle) {
                        runCatching { PageTransitionStyle.valueOf(appSettings.pageTransitionStyle).label }.getOrDefault("Slide")
                    }
                    val activePanelModelLabel = remember(appSettings.selectedPanelModel, appSettings.customPanelModels) {
                        PanelModelVariant.entries.find { it.id == appSettings.selectedPanelModel }?.displayName
                            ?: appSettings.customPanelModels.find { it.id == appSettings.selectedPanelModel }?.displayName
                            ?: "None selected"
                    }
                    val panelDirLabel = when (appSettings.panelDirection) {
                        "RTL" -> "Right-to-left (Manga)"
                        "LTR" -> "Left-to-right (Comics)"
                        else -> "Follow manga direction"
                    }
                    val currentBgLabel = remember(appSettings.readerBackgroundName) {
                        runCatching { ReaderBackgroundOption.valueOf(appSettings.readerBackgroundName).label }.getOrDefault("Dark Gray")
                    }
                    val currentFitLabel = remember(appSettings.readerFitModeName) {
                        runCatching { ReaderFitMode.valueOf(appSettings.readerFitModeName).label }.getOrDefault("Fit Screen")
                    }
                    val webtoonGapLabel = when (appSettings.webtoonPageGapDp) {
                        0 -> "Seamless (0dp)"
                        8 -> "Small gap (8dp)"
                        16 -> "Large gap (16dp)"
                        else -> "${appSettings.webtoonPageGapDp}dp"
                    }
                    val hudTimerLabel = when (appSettings.hudAutoHideMillis) {
                        1500L -> "1.5 seconds"
                        2500L -> "2.5 seconds"
                        5000L -> "5.0 seconds"
                        0L -> "Never hide"
                        else -> "${appSettings.hudAutoHideMillis} ms"
                    }

                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            // --- SECTION: PAGES ---
                            Text(
                                text = "Pages",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                            PreferenceClickRow(
                                icon = Icons.AutoMirrored.Rounded.MenuBook,
                                title = "Default mode",
                                subtitle = currentModeLabel,
                                onClick = { showModeDialog = true }
                            )
                            PreferenceClickRow(
                                icon = Icons.Rounded.Animation,
                                title = "Page turn animation",
                                subtitle = currentTransitionLabel,
                                onClick = { showTransitionDialog = true }
                            )
                            PreferenceClickRow(
                                icon = Icons.Rounded.FitScreen,
                                title = "Default page fit mode",
                                subtitle = currentFitLabel,
                                onClick = { showFitDialog = true }
                            )
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable { onSettingsChanged(appSettings.copy(defaultRtl = !appSettings.defaultRtl)) }
                                    .padding(horizontal = 8.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(16.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Rounded.FormatTextdirectionRToL,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(24.dp)
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text("Right-to-left (RTL) direction", style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                                    Text("Recommended for Japanese manga in two-page spread", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.secondary)
                                }
                                Switch(checked = appSettings.defaultRtl, onCheckedChange = { onSettingsChanged(appSettings.copy(defaultRtl = it)) })
                            }

                            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))

                            // --- SECTION: PANEL DETECTION ---
                            Text(
                                text = "Panel View (AI)",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                            PreferenceClickRow(
                                icon = Icons.Rounded.AutoAwesomeMosaic,
                                title = "Panel detection model",
                                subtitle = activePanelModelLabel,
                                onClick = { showPanelModelDialog = true }
                            )
                            PreferenceClickRow(
                                icon = Icons.Rounded.SwapHoriz,
                                title = "Panel reading order",
                                subtitle = panelDirLabel,
                                onClick = { showPanelDirDialog = true }
                            )
                            var panelCacheTick by remember { mutableStateOf(0) }
                            var panelCacheStats by remember { mutableStateOf("Calculating...") }
                            LaunchedEffect(panelCacheTick) {
                                panelCacheStats = withContext(Dispatchers.IO) {
                                    val cacheDir = File(File(System.getProperty("user.home"), ".kotatsu-desktop.fork"), "panel_cache")
                                    val files = cacheDir.listFiles()?.filter { it.isFile }.orEmpty()
                                    val bytes = files.sumOf { it.length() }
                                    val mb = String.format("%.2f MB", bytes / (1024.0 * 1024.0))
                                    "${files.size} cached pages ($mb)"
                                }
                            }

                            PreferenceClickRow(
                                icon = Icons.Rounded.CleaningServices,
                                title = "Clear AI panel detection cache",
                                subtitle = "$panelCacheStats • Tap to re-detect panels fresh",
                                onClick = {
                                    val appRoot = File(System.getProperty("user.home"), ".kotatsu-desktop.fork")
                                    PanelResultCache(appRoot).clear()
                                    panelCacheTick++
                                    statusMessage = "AI panel detection cache cleared!"
                                }
                            )


                            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))

                            // --- SECTION: WEBTOON & INTERFACE ---
                            Text(
                                text = "Webtoon & Interface",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable { onSettingsChanged(appSettings.copy(autoWebtoonForManhwaManhua = !appSettings.autoWebtoonForManhwaManhua)) }
                                    .padding(horizontal = 8.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(16.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.AutoAwesome,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(24.dp)
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text("Auto-enable Webtoon scroll for Manhwa & Manhua", style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                                    Text("Identify Korean/Chinese titles, webtoon tags & vertical strips automatically", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.secondary)
                                }
                                Switch(
                                    checked = appSettings.autoWebtoonForManhwaManhua,
                                    onCheckedChange = { onSettingsChanged(appSettings.copy(autoWebtoonForManhwaManhua = it)) }
                                )
                            }
                            PreferenceClickRow(
                                icon = Icons.Rounded.ViewDay,
                                title = "Webtoon panel spacing",
                                subtitle = webtoonGapLabel,
                                onClick = { showWebtoonGapDialog = true }
                            )
                            PreferenceClickRow(
                                icon = Icons.Rounded.Palette,
                                title = "Reader background color",
                                subtitle = currentBgLabel,
                                onClick = { showBgDialog = true }
                            )
                            PreferenceClickRow(
                                icon = Icons.Rounded.Timer,
                                title = "HUD auto-hide timer",
                                subtitle = hudTimerLabel,
                                onClick = { showHudTimerDialog = true }
                            )
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable { onSettingsChanged(appSettings.copy(showCornerPageCounter = !appSettings.showCornerPageCounter)) }
                                    .padding(horizontal = 8.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(16.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Pin,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(24.dp)
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text("Corner page counter", style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                                    Text("Show subtle page & panel indicator when HUD is hidden", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.secondary)
                                }
                                Switch(
                                    checked = appSettings.showCornerPageCounter,
                                    onCheckedChange = { onSettingsChanged(appSettings.copy(showCornerPageCounter = it)) }
                                )
                            }

                            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))

                            Text(
                                text = "Spread, Borders & Magnifier",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                            PreferenceSwitchRow(
                                icon = Icons.Rounded.AutoStories,
                                title = "Standalone cover in double-page spread",
                                subtitle = "Display page 1 alone before pairing double spreads",
                                checked = appSettings.spreadStandaloneCover,
                                onCheckedChange = { onSettingsChanged(appSettings.copy(spreadStandaloneCover = it)) }
                            )
                            PreferenceSwitchRow(
                                icon = Icons.Rounded.Splitscreen,
                                title = "Split wide landscape spreads (Single mode)",
                                subtitle = "Read wide two-page spreads half at a time in RTL/LTR order",
                                checked = appSettings.splitWidePages,
                                onCheckedChange = { onSettingsChanged(appSettings.copy(splitWidePages = it)) }
                            )
                            PreferenceSwitchRow(
                                icon = Icons.Rounded.Crop,
                                title = "Auto-crop scanner borders",
                                subtitle = "Automatically trim solid white or black scanner margins",
                                checked = appSettings.autoCropBorders,
                                onCheckedChange = { onSettingsChanged(appSettings.copy(autoCropBorders = it)) }
                            )
                            PreferenceSwitchRow(
                                icon = Icons.Rounded.ZoomIn,
                                title = "Magnifying glass hover loupe (M)",
                                subtitle = "Enable high-resolution cursor zoom lens inside reader",
                                checked = appSettings.magnifyingGlassEnabled,
                                onCheckedChange = { onSettingsChanged(appSettings.copy(magnifyingGlassEnabled = it)) }
                            )
                        }
                    }

                    // --- POP-UP DIALOGS ---
                    if (showModeDialog) {
                        SingleChoicePreferenceDialog(
                            title = "Default mode",
                            options = ReaderMode.entries.map { it.name to it.label },
                            selectedValue = appSettings.defaultReaderModeName,
                            onSelect = { onSettingsChanged(appSettings.copy(defaultReaderModeName = it)) },
                            onDismiss = { showModeDialog = false }
                        )
                    }

                    if (showTransitionDialog) {
                        SingleChoicePreferenceDialog(
                            title = "Page turn animation",
                            options = PageTransitionStyle.entries.map { it.name to it.label },
                            selectedValue = appSettings.pageTransitionStyle,
                            onSelect = { onSettingsChanged(appSettings.copy(pageTransitionStyle = it)) },
                            onDismiss = { showTransitionDialog = false }
                        )
                    }

                    if (showFitDialog) {
                        SingleChoicePreferenceDialog(
                            title = "Default page fit mode",
                            options = ReaderFitMode.entries.map { it.name to it.label },
                            selectedValue = appSettings.readerFitModeName,
                            onSelect = { onSettingsChanged(appSettings.copy(readerFitModeName = it)) },
                            onDismiss = { showFitDialog = false }
                        )
                    }

                    if (showPanelDirDialog) {
                        SingleChoicePreferenceDialog(
                            title = "Panel reading order",
                            options = listOf(
                                "AUTO" to "Follow manga direction",
                                "RTL" to "Right-to-left (Manga)",
                                "LTR" to "Left-to-right (Comics)"
                            ),
                            selectedValue = appSettings.panelDirection,
                            onSelect = { onSettingsChanged(appSettings.copy(panelDirection = it)) },
                            onDismiss = { showPanelDirDialog = false }
                        )
                    }

                    if (showBgDialog) {
                        SingleChoicePreferenceDialog(
                            title = "Reader background color",
                            options = ReaderBackgroundOption.entries.map { it.name to it.label },
                            selectedValue = appSettings.readerBackgroundName,
                            onSelect = { onSettingsChanged(appSettings.copy(readerBackgroundName = it)) },
                            onDismiss = { showBgDialog = false }
                        )
                    }

                    if (showWebtoonGapDialog) {
                        SingleChoicePreferenceDialog(
                            title = "Webtoon panel spacing",
                            options = listOf(0 to "Seamless (0dp)", 8 to "Small gap (8dp)", 16 to "Large gap (16dp)"),
                            selectedValue = appSettings.webtoonPageGapDp,
                            onSelect = { onSettingsChanged(appSettings.copy(webtoonPageGapDp = it)) },
                            onDismiss = { showWebtoonGapDialog = false }
                        )
                    }

                    if (showHudTimerDialog) {
                        SingleChoicePreferenceDialog(
                            title = "HUD auto-hide timer",
                            options = listOf(1500L to "1.5 seconds", 2500L to "2.5 seconds", 5000L to "5.0 seconds", 0L to "Never hide"),
                            selectedValue = appSettings.hudAutoHideMillis,
                            onSelect = { onSettingsChanged(appSettings.copy(hudAutoHideMillis = it)) },
                            onDismiss = { showHudTimerDialog = false }
                        )
                    }

                    // Pop-up Dialog for Built-in + Custom ONNX Models
                    if (showPanelModelDialog) {
                        val modelStatuses by panelModelManager.statuses.collectAsState()
                        val latestSettings by rememberUpdatedState(appSettings)

                        val runtimeStatus by OnnxRuntimeLoader.runtimeStatus.collectAsState()
                        (runtimeStatus as? RuntimeDownloadStatus.Downloading)?.let { rt ->
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(rt.stage, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                                LinearProgressIndicator(progress = { rt.progress }, modifier = Modifier.fillMaxWidth())
                            }
                        }

                        AlertDialog(
                            onDismissRequest = { showPanelModelDialog = false },
                            title = { Text("Panel detection model", style = MaterialTheme.typography.headlineSmall) },
                            text = {
                                Column(
                                    modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    // Built-in Models
                                    PanelModelVariant.entries.forEach { variant ->
                                        val status = modelStatuses[variant] ?: ModelDownloadStatus.NotInstalled
                                        val isSelected = appSettings.selectedPanelModel == variant.id
                                        val isInstalled = status is ModelDownloadStatus.Installed

                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clip(RoundedCornerShape(8.dp))
                                                .clickable(enabled = isInstalled) {
                                                    onSettingsChanged(appSettings.copy(selectedPanelModel = variant.id,panelViewEnabled = true))
                                                    showPanelModelDialog = false
                                                }
                                                .padding(vertical = 6.dp, horizontal = 4.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                                        ) {
                                            RadioButton(
                                                selected = isSelected && isInstalled,
                                                enabled = isInstalled,
                                                onClick = {
                                                    if (isInstalled) {
                                                        onSettingsChanged(appSettings.copy(selectedPanelModel = variant.id,panelViewEnabled = true))
                                                        showPanelModelDialog = false
                                                    }
                                                }
                                            )
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(
                                                    text = "${variant.displayName} (${variant.sizeLabel})",
                                                    style = MaterialTheme.typography.bodyLarge
                                                )
                                                Text(
                                                    text = variant.description,
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.secondary
                                                )
                                                if (status is ModelDownloadStatus.Downloading) {
                                                    Spacer(modifier = Modifier.height(4.dp))
                                                    LinearProgressIndicator(
                                                        progress = { status.progress },
                                                        modifier = Modifier.fillMaxWidth()
                                                    )
                                                }
                                            }
                                            when (status) {
                                                is ModelDownloadStatus.NotInstalled, is ModelDownloadStatus.Error -> {
                                                    TextButton(onClick = {
                                                        settingsScope.launch {
                                                            panelModelManager.downloadModel(variant)
                                                            if (panelModelManager.isInstalled(variant)) {
                                                                onSettingsChanged(latestSettings.copy(selectedPanelModel = variant.id, panelViewEnabled = true))
                                                            }
                                                        }
                                                    }) {
                                                        Text("Download")
                                                    }
                                                }
                                                is ModelDownloadStatus.Downloading -> {
                                                    Text("${(status.progress * 100).toInt()}%", style = MaterialTheme.typography.labelMedium)
                                                }
                                                is ModelDownloadStatus.Installed -> {
                                                    IconButton(onClick = {
                                                        settingsScope.launch {
                                                            panelModelManager.deleteModel(variant)
                                                            val remaining = panelModelManager.resolveActiveSpec("", latestSettings.customPanelModels)
                                                            if (isSelected && remaining != null) {
                                                                onSettingsChanged(latestSettings.copy(selectedPanelModel = remaining.id))
                                                            }
                                                        }
                                                    }) {
                                                        Icon(
                                                            Icons.Rounded.DeleteOutline,
                                                            contentDescription = "Delete model",
                                                            tint = MaterialTheme.colorScheme.error
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }

                                    // Custom User Models
                                    appSettings.customPanelModels.forEach { custom ->
                                        val isSelected = appSettings.selectedPanelModel == custom.id
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clip(RoundedCornerShape(8.dp))
                                                .clickable {
                                                    onSettingsChanged(appSettings.copy(selectedPanelModel = custom.id, panelViewEnabled = true))
                                                    showPanelModelDialog = false
                                                }
                                                .padding(vertical = 6.dp, horizontal = 4.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                                        ) {
                                            RadioButton(
                                                selected = isSelected,
                                                onClick = {
                                                    onSettingsChanged(appSettings.copy(selectedPanelModel = custom.id))
                                                    showPanelModelDialog = false
                                                }
                                            )
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(custom.displayName, style = MaterialTheme.typography.bodyLarge)
                                                Text(
                                                    text = "Custom ${custom.architecture} • ${custom.fallbackInputSize}px",
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.secondary
                                                )
                                            }
                                            IconButton(onClick = {
                                                settingsScope.launch {
                                                    panelModelManager.deleteCustomModel(custom)
                                                    val remainingCustom = appSettings.customPanelModels.filterNot { it.id == custom.id }
                                                    val nextSelected = if (isSelected) {
                                                        panelModelManager.resolveActiveSpec("", remainingCustom)?.id ?: PanelModelVariant.FAST_10MB.id
                                                    } else {
                                                        appSettings.selectedPanelModel
                                                    }
                                                    onSettingsChanged(
                                                        appSettings.copy(
                                                            customPanelModels = remainingCustom,
                                                            selectedPanelModel = nextSelected
                                                        )
                                                    )
                                                }
                                            }) {
                                                Icon(
                                                    Icons.Rounded.DeleteOutline,
                                                    contentDescription = "Delete custom model",
                                                    tint = MaterialTheme.colorScheme.error
                                                )
                                            }
                                        }
                                    }

                                    HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

                                    // Import Custom .onnx Trigger Row
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(8.dp))
                                            .clickable {
                                                val dialog = FileDialog(null as Frame?, "Select Custom ONNX Panel Model", FileDialog.LOAD).apply {
                                                    filenameFilter = java.io.FilenameFilter { _, name ->
                                                        name.endsWith(".onnx", ignoreCase = true)
                                                    }
                                                    isVisible = true
                                                }
                                                val chosenFile = dialog.files?.firstOrNull()
                                                    ?: if (dialog.file != null && dialog.directory != null) {
                                                        File(dialog.directory, dialog.file)
                                                    } else null

                                                if (chosenFile != null) {
                                                    showPanelModelDialog = false
                                                    importErrorText = null
                                                    pendingImportFile = chosenFile
                                                    importModelName = chosenFile.nameWithoutExtension
                                                    importModelArch = if (chosenFile.name.contains("detr", ignoreCase = true)) {
                                                        PanelModelArchitecture.DETR
                                                    } else {
                                                        PanelModelArchitecture.YOLO
                                                    }
                                                    importFallbackSize = if (importModelArch == PanelModelArchitecture.DETR) "576" else "640"
                                                }
                                            }
                                            .padding(vertical = 8.dp, horizontal = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                                    ) {
                                        Icon(Icons.Rounded.Add, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                                        Text(
                                            text = "Add custom .onnx model...",
                                            style = MaterialTheme.typography.bodyLarge,
                                            color = MaterialTheme.colorScheme.primary,
                                            fontWeight = FontWeight.SemiBold
                                        )
                                    }

                                }
                            },
                            confirmButton = {},
                            dismissButton = {
                                TextButton(onClick = { showPanelModelDialog = false }) { Text("Cancel") }
                            }
                        )
                    }

                    // Pop-up Dialog for Configuring Imported .onnx File
                    pendingImportFile?.let { fileToImport ->
                        AlertDialog(
                            onDismissRequest = { if (!isImportingCustomModel) pendingImportFile = null },
                            title = { Text("Import Custom ONNX Model", style = MaterialTheme.typography.headlineSmall) },
                            text = {
                                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                    Text(
                                        text = "File: ${fileToImport.name} (${String.format("%.1f MB", fileToImport.length() / (1024.0 * 1024.0))})",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.secondary
                                    )
                                    OutlinedTextField(
                                        value = importModelName,
                                        onValueChange = { importModelName = it },
                                        enabled = !isImportingCustomModel,
                                        label = { Text("Model Name") },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                    Text("Architecture", style = MaterialTheme.typography.labelLarge)
                                    PanelModelArchitecture.entries.forEach { arch ->
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clip(RoundedCornerShape(8.dp))
                                                .clickable(enabled = !isImportingCustomModel) {
                                                    importModelArch = arch
                                                    importFallbackSize = if (arch == PanelModelArchitecture.DETR) "576" else "640"
                                                }
                                                .padding(vertical = 4.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                                        ) {
                                            RadioButton(
                                                selected = importModelArch == arch,
                                                enabled = !isImportingCustomModel,
                                                onClick = {
                                                    importModelArch = arch
                                                    importFallbackSize = if (arch == PanelModelArchitecture.DETR) "576" else "640"
                                                }
                                            )
                                            Text(arch.label, style = MaterialTheme.typography.bodyLarge)
                                        }
                                    }
                                    OutlinedTextField(
                                        value = importFallbackSize,
                                        onValueChange = { importFallbackSize = it.filter(Char::isDigit) },
                                        enabled = !isImportingCustomModel,
                                        label = { Text("Fallback Input Size (px)") },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                    if (isImportingCustomModel) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                                        ) {
                                            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                                            Text(
                                                "Validating ONNX graph & copying model...",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.primary
                                            )
                                        }
                                    }
                                    importErrorText?.let { err ->
                                        Text(
                                            text = err,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.error
                                        )
                                    }
                                }
                            },
                            confirmButton = {
                                Button(
                                    enabled = !isImportingCustomModel && importModelName.isNotBlank(),
                                    onClick = {
                                        val fallbackPx = importFallbackSize.toIntOrNull()?.coerceIn(128, 2048) ?: 640
                                        isImportingCustomModel = true
                                        importErrorText = null
                                        settingsScope.launch {
                                            panelModelManager.importCustomModel(
                                                sourceFile = fileToImport,
                                                displayName = importModelName,
                                                architecture = importModelArch,
                                                fallbackInputSize = fallbackPx
                                            ).onSuccess { imported ->
                                                val freshSettings = userStore.getSettings()
                                                val updated = freshSettings.copy(
                                                    customPanelModels = freshSettings.customPanelModels + imported,
                                                    selectedPanelModel = imported.id,
                                                    panelViewEnabled = true
                                                )
                                                onSettingsChanged(updated)
                                                statusMessage = "Imported & activated: ${imported.displayName}"
                                                isImportingCustomModel = false
                                                pendingImportFile = null
                                            }.onFailure { err ->
                                                isImportingCustomModel = false
                                                importErrorText = err.message ?: "Failed to import ONNX model."
                                            }
                                        }
                                    }
                                ) {
                                    Text(if (isImportingCustomModel) "Importing..." else "Import")
                                }
                            },
                            dismissButton = {
                                TextButton(
                                    enabled = !isImportingCustomModel,
                                    onClick = { pendingImportFile = null }
                                ) { Text("Cancel") }
                            }
                        )
                    }
                }

                SettingsSubScreen.TRACKERS -> {
                    var showKotatsuLoginDialog by remember { mutableStateOf(false) }
                    var showSyncIntervalDialog by remember { mutableStateOf(false) }
                    var showAniListDialog by remember { mutableStateOf(false) }
                    var showMangaBakaDialog by remember { mutableStateOf(false) }
                    var showMalDialog by remember { mutableStateOf(false) }
                    var showKitsuDialog by remember { mutableStateOf(false) }
                    var showMangaUpdatesDialog by remember { mutableStateOf(false) }
                    var showShikimoriDialog by remember { mutableStateOf(false) }
                    var isSyncBusy by remember { mutableStateOf(false) }
                    var isVerifying by remember { mutableStateOf(false) }

                    val isKotatsuSignedIn = appSettings.kotatsuSyncToken.isNotBlank()
                    val lastSyncedText = remember(appSettings.lastKotatsuSyncMillis) {
                        if (appSettings.lastKotatsuSyncMillis <= 0L) "Never"
                        else {
                            val instant = java.time.Instant.ofEpochMilli(appSettings.lastKotatsuSyncMillis)
                            java.time.format.DateTimeFormatter.ofPattern("dd MMM yyyy, HH:mm")
                                .withZone(java.time.ZoneId.systemDefault())
                                .format(instant)
                        }
                    }
                    val syncIntervalLabel = when (appSettings.kotatsuSyncIntervalHours) {
                        1 -> "Every 1 hour"
                        3 -> "Every 3 hours"
                        6 -> "Every 6 hours"
                        12 -> "Every 12 hours"
                        24 -> "Daily"
                        else -> "Every ${appSettings.kotatsuSyncIntervalHours} hours"
                    }

                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            // --- SECTION: KOTATSU SYNC ---
                            Text(
                                text = "Kotatsu Synchronization",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                            if (!isKotatsuSignedIn) {
                                PreferenceClickRow(
                                    icon = Icons.Rounded.Sync,
                                    title = "Sign in to Kotatsu Sync",
                                    subtitle = "Sync Favorites, Categories & Reading History with Android",
                                    onClick = { showKotatsuLoginDialog = true }
                                )
                            } else {
                                PreferenceSwitchRow(
                                    icon = Icons.Rounded.Sync,
                                    title = "Enable Kotatsu Sync",
                                    subtitle = "Signed in as ${appSettings.kotatsuSyncEmail.ifBlank { "Account" }} • Last synced: $lastSyncedText",
                                    checked = appSettings.kotatsuSyncEnabled,
                                    onCheckedChange = { onSettingsChanged(appSettings.copy(kotatsuSyncEnabled = it)) }
                                )
                                PreferenceClickRow(
                                    icon = Icons.Rounded.Schedule,
                                    title = "Auto-sync interval",
                                    subtitle = syncIntervalLabel,
                                    onClick = { showSyncIntervalDialog = true }
                                )
                                PreferenceClickRow(
                                    icon = Icons.Rounded.CloudSync,
                                    title = if (isSyncBusy) "Syncing now..." else "Sync now",
                                    subtitle = appSettings.kotatsuSyncServerUrl,
                                    onClick = {
                                        if (!isSyncBusy) {
                                            isSyncBusy = true
                                            statusMessage = "Syncing with ${appSettings.kotatsuSyncServerUrl}..."
                                            settingsScope.launch {
                                                KotatsuSyncClient.syncAll(
                                                    appSettings = appSettings,
                                                    userStore = userStore,
                                                    onSettingsUpdated = onSettingsChanged
                                                ).onSuccess { summary ->
                                                    onDataRestoredOrCleared()
                                                    statusMessage = "Sync complete! ${summary.favoritesSynced} favorites, ${summary.categoriesSynced} categories, ${summary.historySynced} history."
                                                }.onFailure { err ->
                                                    statusMessage = err.message ?: "Sync failed"
                                                }
                                                isSyncBusy = false
                                            }
                                        }
                                    }
                                )

                                PreferenceClickRow(
                                    icon = Icons.AutoMirrored.Rounded.Logout,
                                    title = "Sign out of Kotatsu Sync",
                                    subtitle = "Disconnect account from this device",
                                    onClick = {
                                        onSettingsChanged(
                                            appSettings.copy(
                                                kotatsuSyncEnabled = false,
                                                kotatsuSyncToken = ""
                                            )
                                        )
                                        statusMessage = "Signed out of Kotatsu Sync."
                                    }
                                )
                            }

                            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))

                            // --- SECTION: EXTERNAL TRACKERS ---
                            Text(
                                text = "External Trackers",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                            PreferenceClickRow(
                                icon = Icons.Rounded.BookmarkAdded,
                                title = "AniList",
                                subtitle = if (appSettings.anilistAccessToken.isNotBlank()) "Connected • Tap to update or disconnect" else "Not connected • Tap to connect",
                                onClick = { showAniListDialog = true }
                            )
                            PreferenceClickRow(
                                icon = Icons.Rounded.MenuBook,
                                title = "MangaBaka",
                                subtitle = if (appSettings.mangabakaAccessToken.isNotBlank()) "Connected • Tap to update or disconnect" else "Not connected • Tap to connect",
                                onClick = { showMangaBakaDialog = true }
                            )
                            PreferenceClickRow(
                                icon = Icons.Rounded.LibraryBooks,
                                title = "MyAnimeList (MAL)",
                                subtitle = if (appSettings.malAccessToken.isNotBlank()) {
                                    "Connected${appSettings.malUsername.takeIf { it.isNotBlank() }?.let { " as $it" } ?: ""} • Tap to update or disconnect"
                                } else {
                                    "Not connected • OAuth2 PKCE or Token"
                                },
                                onClick = { showMalDialog = true }
                            )
                            PreferenceClickRow(
                                icon = Icons.Rounded.Pets,
                                title = "Kitsu",
                                subtitle = if (appSettings.kitsuAccessToken.isNotBlank()) {
                                    "Connected${appSettings.kitsuUsername.takeIf { it.isNotBlank() }?.let { " as $it" } ?: ""} • Tap to update or disconnect"
                                } else {
                                    "Not connected • Sign in with email/username"
                                },
                                onClick = { showKitsuDialog = true }
                            )
                            PreferenceClickRow(
                                icon = Icons.Rounded.Update,
                                title = "MangaUpdates (Baka-Updates)",
                                subtitle = if (appSettings.mangaUpdatesSessionToken.isNotBlank()) {
                                    "Connected${appSettings.mangaUpdatesUsername.takeIf { it.isNotBlank() }?.let { " as $it" } ?: ""} • Tap to update or disconnect"
                                } else {
                                    "Not connected • Sign in with MangaUpdates account"
                                },
                                onClick = { showMangaUpdatesDialog = true }
                            )
                            PreferenceClickRow(
                                icon = Icons.Rounded.Sync,
                                title = "Shikimori",
                                subtitle = if (appSettings.shikimoriAccessToken.isNotBlank()) {
                                    "Connected${appSettings.shikimoriUsername.takeIf { it.isNotBlank() }?.let { " as $it" } ?: ""} • Tap to update or disconnect"
                                } else {
                                    "Not connected • Sign in with Shikimori access token"
                                },
                                onClick = { showShikimoriDialog = true }
                            )
                            PreferenceSwitchRow(
                                icon = Icons.Rounded.AutoFixHigh,
                                title = "Auto-bind series to trackers",
                                subtitle = "Automatically match and link manga on AniList, MangaBaka, MAL, Kitsu, or MangaUpdates",
                                checked = appSettings.autoBindTrackers,
                                onCheckedChange = { enabled ->
                                    onSettingsChanged(appSettings.copy(autoBindTrackers = enabled))
                                }
                            )

                        }
                    }

                    // --- POP-UP DIALOGS ---
                    if (showShikimoriDialog) {
                        var tokenInput by remember { mutableStateOf("") }
                        var shikiStatus by remember { mutableStateOf<String?>(null) }
                        AlertDialog(
                            onDismissRequest = { if (!isVerifying) showShikimoriDialog = false },
                            title = { Text("Shikimori Account") },
                            text = {
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text(
                                        "Paste your Shikimori OAuth Bearer token. Tokens are never logged.",
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                    OutlinedTextField(
                                        value = tokenInput,
                                        onValueChange = { tokenInput = it },
                                        label = { Text("Access Token") },
                                        singleLine = true
                                    )
                                    shikiStatus?.let {
                                        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                                    }
                                }
                            },
                            confirmButton = {
                                Button(enabled = !isVerifying && tokenInput.isNotBlank(), onClick = {
                                    settingsScope.launch {
                                        isVerifying = true
                                        shikiStatus = "Verifying Shikimori token..."
                                        com.margacis2.kotatsu.companion.core.SharedTrackersClient
                                            .verifyToken("SHIKIMORI", tokenInput)
                                            .onSuccess { (_, name) ->
                                                onSettingsChanged(
                                                    appSettings.copy(
                                                        shikimoriAccessToken = tokenInput.trim(),
                                                        shikimoriUsername = name
                                                    )
                                                )
                                                showShikimoriDialog = false
                                            }
                                            .onFailure { shikiStatus = it.message ?: "Verification failed" }
                                        isVerifying = false
                                    }
                                }) { Text("Connect") }
                            },
                            dismissButton = {
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    if (appSettings.shikimoriAccessToken.isNotBlank()) {
                                        TextButton(onClick = {
                                            onSettingsChanged(appSettings.copy(shikimoriAccessToken = "", shikimoriUsername = ""))
                                            showShikimoriDialog = false
                                        }) { Text("Disconnect") }
                                    }
                                    TextButton(onClick = { showShikimoriDialog = false }) { Text("Cancel") }
                                }
                            }
                        )
                    }
                    if (showKotatsuLoginDialog) {
                        var serverInput by remember(appSettings.kotatsuSyncServerUrl) { mutableStateOf(appSettings.kotatsuSyncServerUrl) }
                        var emailInput by remember(appSettings.kotatsuSyncEmail) { mutableStateOf(appSettings.kotatsuSyncEmail) }
                        var passwordInput by remember { mutableStateOf("") }

                        AlertDialog(
                            onDismissRequest = { if (!isSyncBusy) showKotatsuLoginDialog = false },
                            title = { Text("Kotatsu Sync Sign In", style = MaterialTheme.typography.headlineSmall) },
                            text = {
                                Column(
                                    modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                                    verticalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    Text("Server Preset", style = MaterialTheme.typography.labelLarge)
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        listOf(
                                            "https://kotatsuredo.app" to "Kotatsu-Redo",
                                            "https://cringe-studios.com" to "Cringe-Studio",
                                            "https://shirizu.org" to "shirizu.org"
                                        ).forEach { (presetUrl, label) ->
                                            FilterChip(
                                                selected = serverInput.trim().trimEnd('/').equals(presetUrl, ignoreCase = true),
                                                onClick = { serverInput = presetUrl },
                                                label = { Text(label) }
                                            )
                                        }
                                    }
                                    OutlinedTextField(
                                        value = serverInput,
                                        onValueChange = { serverInput = it },
                                        label = { Text("Server Address") },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                    OutlinedTextField(
                                        value = emailInput,
                                        onValueChange = { emailInput = it },
                                        label = { Text("Email") },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                    OutlinedTextField(
                                        value = passwordInput,
                                        onValueChange = { passwordInput = it },
                                        label = { Text("Password") },
                                        singleLine = true,
                                        visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }
                            },
                            confirmButton = {
                                Button(
                                    enabled = emailInput.isNotBlank() && passwordInput.isNotBlank() && !isSyncBusy,
                                    onClick = {
                                        isSyncBusy = true
                                        statusMessage = "Signing in to Kotatsu Sync..."
                                        settingsScope.launch {
                                            val cleanUrl = serverInput.trim().ifBlank { "https://kotatsuredo.app" }
                                            KotatsuSyncClient.authenticate(
                                                serverUrl = cleanUrl,
                                                email = emailInput.trim(),
                                                password = passwordInput
                                            ).onSuccess { token ->
                                                val updated = appSettings.copy(
                                                    kotatsuSyncEnabled = true,
                                                    kotatsuSyncServerUrl = cleanUrl,
                                                    kotatsuSyncEmail = emailInput.trim(),
                                                    kotatsuSyncToken = token
                                                )
                                                onSettingsChanged(updated)
                                                showKotatsuLoginDialog = false
                                                KotatsuSyncClient.syncAll(
                                                    appSettings = updated,
                                                    userStore = userStore,
                                                    onSettingsUpdated = onSettingsChanged
                                                ).onSuccess { summary ->
                                                    onDataRestoredOrCleared()
                                                    statusMessage = "Signed in & synced! (${summary.favoritesSynced} favorites, ${summary.historySynced} history)"
                                                }.onFailure { syncErr ->
                                                    statusMessage = "Signed in, but initial sync failed: ${syncErr.message}"
                                                }
                                            }.onFailure { err ->
                                                statusMessage = err.message ?: "Kotatsu Sync login failed"
                                            }
                                            isSyncBusy = false
                                        }
                                    }
                                ) {
                                    Text(if (isSyncBusy) "Connecting..." else "Sign In & Sync")
                                }
                            },
                            dismissButton = {
                                TextButton(enabled = !isSyncBusy, onClick = { showKotatsuLoginDialog = false }) { Text("Cancel") }
                            }
                        )
                    }

                    if (showSyncIntervalDialog) {
                        SingleChoicePreferenceDialog(
                            title = "Auto-sync interval",
                            options = listOf(1 to "Every 1 hour", 3 to "Every 3 hours", 6 to "Every 6 hours", 12 to "Every 12 hours", 24 to "Daily"),
                            selectedValue = appSettings.kotatsuSyncIntervalHours,
                            onSelect = { onSettingsChanged(appSettings.copy(kotatsuSyncIntervalHours = it)) },
                            onDismiss = { showSyncIntervalDialog = false }
                        )
                    }

                    if (showAniListDialog) {
                        var anilistInput by remember(appSettings.anilistAccessToken) { mutableStateOf(appSettings.anilistAccessToken) }
                        AlertDialog(
                            onDismissRequest = { if (!isVerifying) showAniListDialog = false },
                            title = { Text("AniList Tracker", style = MaterialTheme.typography.headlineSmall) },
                            text = {
                                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                    OutlinedButton(
                                        onClick = { openUrlCrossPlatform("https://anilist.co/api/v2/oauth/authorize?client_id=58848&response_type=token") },
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text("Get AniList Token in Browser")
                                    }
                                    OutlinedTextField(
                                        value = anilistInput,
                                        onValueChange = { anilistInput = it },
                                        label = { Text("AniList Access Token") },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }
                            },
                            confirmButton = {
                                Button(
                                    enabled = anilistInput.isNotBlank() && !isVerifying,
                                    onClick = {
                                        isVerifying = true
                                        settingsScope.launch {
                                            TrackerSyncService.verifyAniListToken(anilistInput)
                                                .onSuccess { username ->
                                                    onSettingsChanged(appSettings.copy(anilistAccessToken = anilistInput.trim()))
                                                    statusMessage = "Connected to AniList as $username!"
                                                    showAniListDialog = false
                                                }
                                                .onFailure { statusMessage = "AniList error: ${it.message}" }
                                            isVerifying = false
                                        }
                                    }
                                ) {
                                    Text(if (isVerifying) "Verifying..." else "Save & Verify")
                                }
                            },
                            dismissButton = {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    if (appSettings.anilistAccessToken.isNotBlank()) {
                                        TextButton(
                                            enabled = !isVerifying,
                                            onClick = {
                                                onSettingsChanged(appSettings.copy(anilistAccessToken = ""))
                                                statusMessage = "Disconnected from AniList."
                                                showAniListDialog = false
                                            }
                                        ) { Text("Disconnect", color = MaterialTheme.colorScheme.error) }
                                    }
                                    TextButton(enabled = !isVerifying, onClick = { showAniListDialog = false }) { Text("Cancel") }
                                }
                            }
                        )
                    }

                    if (showMangaBakaDialog) {
                        var mangabakaInput by remember(appSettings.mangabakaAccessToken) { mutableStateOf(appSettings.mangabakaAccessToken) }
                        AlertDialog(
                            onDismissRequest = { if (!isVerifying) showMangaBakaDialog = false },
                            title = { Text("MangaBaka Tracker", style = MaterialTheme.typography.headlineSmall) },
                            text = {
                                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                    Button(
                                        enabled = !isVerifying,
                                        onClick = {
                                            isVerifying = true
                                            statusMessage = "Waiting for MangaBaka browser authorization..."
                                            settingsScope.launch {
                                                TrackerSyncService.loginMangaBakaOAuth { url ->
                                                    openUrlCrossPlatform(url)
                                                }.onSuccess { bundle ->
                                                    onSettingsChanged(
                                                        appSettings.copy(
                                                            mangabakaAccessToken = bundle.accessToken,
                                                            mangabakaRefreshToken = bundle.refreshToken,
                                                            mangabakaExpiresAt = bundle.expiresAt
                                                        )
                                                    )
                                                    statusMessage = "Connected to MangaBaka via OAuth!"
                                                    showMangaBakaDialog = false
                                                }.onFailure {
                                                    statusMessage = "MangaBaka OAuth error: ${it.message}"
                                                }
                                                isVerifying = false
                                            }
                                        },
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text("Login with MangaBaka (OAuth)")
                                    }
                                    OutlinedTextField(
                                        value = mangabakaInput,
                                        onValueChange = { mangabakaInput = it },
                                        label = { Text("Or Paste Personal Access Token") },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }
                            },
                            confirmButton = {
                                Button(
                                    enabled = mangabakaInput.isNotBlank() && !isVerifying,
                                    onClick = {
                                        isVerifying = true
                                        settingsScope.launch {
                                            TrackerSyncService.verifyMangaBakaToken(mangabakaInput)
                                                .onSuccess { msg ->
                                                    onSettingsChanged(appSettings.copy(mangabakaAccessToken = mangabakaInput.trim()))
                                                    statusMessage = msg
                                                    showMangaBakaDialog = false
                                                }
                                                .onFailure { statusMessage = "MangaBaka error: ${it.message}" }
                                            isVerifying = false
                                        }
                                    }
                                ) {
                                    Text(if (isVerifying) "Verifying..." else "Save & Verify Token")
                                }
                            },
                            dismissButton = {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    if (appSettings.mangabakaAccessToken.isNotBlank()) {
                                        TextButton(
                                            enabled = !isVerifying,
                                            onClick = {
                                                onSettingsChanged(
                                                    appSettings.copy(
                                                        mangabakaAccessToken = "",
                                                        mangabakaRefreshToken = "",
                                                        mangabakaExpiresAt = 0L
                                                    )
                                                )
                                                statusMessage = "Disconnected from MangaBaka."
                                                showMangaBakaDialog = false
                                            }
                                        ) { Text("Disconnect", color = MaterialTheme.colorScheme.error) }
                                    }
                                    TextButton(enabled = !isVerifying, onClick = { showMangaBakaDialog = false }) { Text("Cancel") }
                                }
                            }
                        )
                    }

                    if (showMalDialog) {
                        var clientIdInput by remember(appSettings.malClientId) { mutableStateOf(appSettings.malClientId) }
                        var tokenInput by remember(appSettings.malAccessToken) { mutableStateOf(appSettings.malAccessToken) }
                        AlertDialog(
                            onDismissRequest = { if (!isVerifying) showMalDialog = false },
                            title = { Text("MyAnimeList Tracker", style = MaterialTheme.typography.headlineSmall) },
                            text = {
                                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    Text(
                                        "Create a free MAL API app (App Redirect URI: http://127.0.0.1) at myanimelist.net/apiconfig, enter your Client ID, and sign in via browser PKCE.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.secondary
                                    )
                                    OutlinedTextField(
                                        value = clientIdInput,
                                        onValueChange = { clientIdInput = it },
                                        label = { Text("MAL Client ID") },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                    Button(
                                        enabled = clientIdInput.isNotBlank() && !isVerifying,
                                        onClick = {
                                            isVerifying = true
                                            settingsScope.launch {
                                                val cleanCid = clientIdInput.trim()
                                                onSettingsChanged(appSettings.copy(malClientId = cleanCid))
                                                TrackerSyncService.loginMalOAuth(cleanCid) { url ->
                                                    openUrlCrossPlatform(url)
                                                }.onSuccess { bundle ->
                                                    onSettingsChanged(
                                                        appSettings.copy(
                                                            malClientId = cleanCid,
                                                            malAccessToken = bundle.accessToken,
                                                            malRefreshToken = bundle.refreshToken,
                                                            malExpiresAt = bundle.expiresAt,
                                                            malUsername = bundle.username
                                                        )
                                                    )
                                                    statusMessage = "Connected to MyAnimeList as ${bundle.username}!"
                                                    showMalDialog = false
                                                }.onFailure { err ->
                                                    statusMessage = "MAL OAuth failed: ${err.message}"
                                                }
                                                isVerifying = false
                                            }
                                        },
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text(if (isVerifying) "Waiting for Browser..." else "Sign in with Browser (OAuth PKCE)")
                                    }
                                    OutlinedTextField(
                                        value = tokenInput,
                                        onValueChange = { tokenInput = it },
                                        label = { Text("Or paste MAL Bearer Token") },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }
                            },
                            confirmButton = {
                                Button(
                                    enabled = tokenInput.isNotBlank() && !isVerifying,
                                    onClick = {
                                        isVerifying = true
                                        settingsScope.launch {
                                            TrackerSyncService.verifyMalToken(tokenInput)
                                                .onSuccess { user ->
                                                    onSettingsChanged(
                                                        appSettings.copy(
                                                            malClientId = clientIdInput.trim(),
                                                            malAccessToken = tokenInput.trim(),
                                                            malUsername = user
                                                        )
                                                    )
                                                    statusMessage = "Connected to MyAnimeList as $user!"
                                                    showMalDialog = false
                                                }
                                                .onFailure { statusMessage = "MAL error: ${it.message}" }
                                            isVerifying = false
                                        }
                                    }
                                ) {
                                    Text(if (isVerifying) "Verifying..." else "Save & Verify Token")
                                }
                            },
                            dismissButton = {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    if (appSettings.malAccessToken.isNotBlank()) {
                                        TextButton(
                                            enabled = !isVerifying,
                                            onClick = {
                                                onSettingsChanged(
                                                    appSettings.copy(
                                                        malAccessToken = "",
                                                        malRefreshToken = "",
                                                        malExpiresAt = 0L,
                                                        malUsername = ""
                                                    )
                                                )
                                                statusMessage = "Disconnected from MyAnimeList."
                                                showMalDialog = false
                                            }
                                        ) { Text("Disconnect", color = MaterialTheme.colorScheme.error) }
                                    }
                                    TextButton(enabled = !isVerifying, onClick = { showMalDialog = false }) { Text("Cancel") }
                                }
                            }
                        )
                    }

                    if (showKitsuDialog) {
                        var userInput by remember(appSettings.kitsuUsername) { mutableStateOf(appSettings.kitsuUsername) }
                        var passInput by remember { mutableStateOf("") }
                        var tokenInput by remember(appSettings.kitsuAccessToken) { mutableStateOf(appSettings.kitsuAccessToken) }
                        AlertDialog(
                            onDismissRequest = { if (!isVerifying) showKitsuDialog = false },
                            title = { Text("Kitsu Tracker", style = MaterialTheme.typography.headlineSmall) },
                            text = {
                                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    OutlinedTextField(
                                        value = userInput,
                                        onValueChange = { userInput = it },
                                        label = { Text("Kitsu Email or Username") },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                    OutlinedTextField(
                                        value = passInput,
                                        onValueChange = { passInput = it },
                                        label = { Text("Password") },
                                        singleLine = true,
                                        visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                    OutlinedTextField(
                                        value = tokenInput,
                                        onValueChange = { tokenInput = it },
                                        label = { Text("Or Bearer Token (optional)") },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }
                            },
                            confirmButton = {
                                Button(
                                    enabled = ((userInput.isNotBlank() && passInput.isNotBlank()) || tokenInput.isNotBlank()) && !isVerifying,
                                    onClick = {
                                        isVerifying = true
                                        settingsScope.launch {
                                            if (userInput.isNotBlank() && passInput.isNotBlank()) {
                                                TrackerSyncService.loginKitsu(userInput, passInput)
                                                    .onSuccess { bundle ->
                                                        onSettingsChanged(
                                                            appSettings.copy(
                                                                kitsuAccessToken = bundle.accessToken,
                                                                kitsuRefreshToken = bundle.refreshToken,
                                                                kitsuUsername = bundle.username
                                                            )
                                                        )
                                                        statusMessage = "Connected to Kitsu as ${bundle.username}!"
                                                        showKitsuDialog = false
                                                    }
                                                    .onFailure { statusMessage = "Kitsu error: ${it.message}" }
                                            } else {
                                                TrackerSyncService.verifyKitsuToken(tokenInput)
                                                    .onSuccess { name ->
                                                        onSettingsChanged(appSettings.copy(kitsuAccessToken = tokenInput.trim(), kitsuUsername = name))
                                                        statusMessage = "Connected to Kitsu as $name!"
                                                        showKitsuDialog = false
                                                    }
                                                    .onFailure { statusMessage = "Kitsu error: ${it.message}" }
                                            }
                                            isVerifying = false
                                        }
                                    }
                                ) {
                                    Text(if (isVerifying) "Connecting..." else "Connect")
                                }
                            },
                            dismissButton = {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    if (appSettings.kitsuAccessToken.isNotBlank()) {
                                        TextButton(
                                            enabled = !isVerifying,
                                            onClick = {
                                                onSettingsChanged(
                                                    appSettings.copy(kitsuAccessToken = "", kitsuRefreshToken = "", kitsuUsername = "")
                                                )
                                                statusMessage = "Disconnected from Kitsu."
                                                showKitsuDialog = false
                                            }
                                        ) { Text("Disconnect", color = MaterialTheme.colorScheme.error) }
                                    }
                                    TextButton(enabled = !isVerifying, onClick = { showKitsuDialog = false }) { Text("Cancel") }
                                }
                            }
                        )
                    }

                    if (showMangaUpdatesDialog) {
                        var userInput by remember(appSettings.mangaUpdatesUsername) { mutableStateOf(appSettings.mangaUpdatesUsername) }
                        var passInput by remember { mutableStateOf("") }
                        var tokenInput by remember(appSettings.mangaUpdatesSessionToken) { mutableStateOf(appSettings.mangaUpdatesSessionToken) }
                        AlertDialog(
                            onDismissRequest = { if (!isVerifying) showMangaUpdatesDialog = false },
                            title = { Text("MangaUpdates Tracker", style = MaterialTheme.typography.headlineSmall) },
                            text = {
                                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    OutlinedTextField(
                                        value = userInput,
                                        onValueChange = { userInput = it },
                                        label = { Text("MangaUpdates Username") },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                    OutlinedTextField(
                                        value = passInput,
                                        onValueChange = { passInput = it },
                                        label = { Text("Password") },
                                        singleLine = true,
                                        visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                    OutlinedTextField(
                                        value = tokenInput,
                                        onValueChange = { tokenInput = it },
                                        label = { Text("Or Session Token (optional)") },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }
                            },
                            confirmButton = {
                                Button(
                                    enabled = ((userInput.isNotBlank() && passInput.isNotBlank()) || tokenInput.isNotBlank()) && !isVerifying,
                                    onClick = {
                                        isVerifying = true
                                        settingsScope.launch {
                                            if (userInput.isNotBlank() && passInput.isNotBlank()) {
                                                TrackerSyncService.loginMangaUpdates(userInput, passInput)
                                                    .onSuccess { bundle ->
                                                        onSettingsChanged(
                                                            appSettings.copy(
                                                                mangaUpdatesSessionToken = bundle.sessionToken,
                                                                mangaUpdatesUsername = bundle.username
                                                            )
                                                        )
                                                        statusMessage = "Connected to MangaUpdates as ${bundle.username}!"
                                                        showMangaUpdatesDialog = false
                                                    }
                                                    .onFailure { statusMessage = "MangaUpdates error: ${it.message}" }
                                            } else {
                                                TrackerSyncService.verifyMangaUpdatesToken(tokenInput)
                                                    .onSuccess { name ->
                                                        onSettingsChanged(
                                                            appSettings.copy(mangaUpdatesSessionToken = tokenInput.trim(), mangaUpdatesUsername = name)
                                                        )
                                                        statusMessage = "Connected to MangaUpdates as $name!"
                                                        showMangaUpdatesDialog = false
                                                    }
                                                    .onFailure { statusMessage = "MangaUpdates error: ${it.message}" }
                                            }
                                            isVerifying = false
                                        }
                                    }
                                ) {
                                    Text(if (isVerifying) "Connecting..." else "Connect")
                                }
                            },
                            dismissButton = {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    if (appSettings.mangaUpdatesSessionToken.isNotBlank()) {
                                        TextButton(
                                            enabled = !isVerifying,
                                            onClick = {
                                                onSettingsChanged(
                                                    appSettings.copy(mangaUpdatesSessionToken = "", mangaUpdatesUsername = "")
                                                )
                                                statusMessage = "Disconnected from MangaUpdates."
                                                showMangaUpdatesDialog = false
                                            }
                                        ) { Text("Disconnect", color = MaterialTheme.colorScheme.error) }
                                    }
                                    TextButton(enabled = !isVerifying, onClick = { showMangaUpdatesDialog = false }) { Text("Cancel") }
                                }
                            }
                        )
                    }
                }

                SettingsSubScreen.SOURCES -> {
                    var activeSourceSubPage by remember { mutableStateOf<Int?>(null) } // null = Overview, 1 = Manage Sources, 2 = Sources Catalog
                    var sourceSearchQuery by remember { mutableStateOf("") }
                    var catalogLangFilter by remember { mutableStateOf("all") }
                    var catalogTypeFilter by remember { mutableStateOf("ALL") } // ALL, MANGA, COMICS, MANHWA, MANHUA, NSFW
                    var showTypeFilterDialog by remember { mutableStateOf(false) }
                    var showLangFilterDialog by remember { mutableStateOf(false) }
                    var isUpdatingParsers by remember { mutableStateOf(false) }

                    val allSources = remember(appSettings.installedParserVersion) {
                        MangaParserSource.entries
                            .distinctBy { it.name }
                            .filter { !it.isBroken }
                            .sortedBy { it.title }
                    }
                    val availableLanguageOptions = remember(allSources) {
                        val countsByCode = allSources
                            .groupingBy { it.locale.trim().lowercase().ifBlank { "multi" } }
                            .eachCount()

                        val sortedEntries = countsByCode.entries
                            .map { (code, count) ->
                                val readableName = when (code) {
                                    "multi" -> "Multi-language"
                                    else -> java.util.Locale.forLanguageTag(code)
                                        .getDisplayLanguage(java.util.Locale.ENGLISH)
                                        .replaceFirstChar { it.uppercase() }
                                        .ifBlank { code.uppercase() }
                                }
                                code to "$readableName (${code.uppercase()}) • $count"
                            }
                            .sortedBy { it.second }

                        listOf("all" to "All Languages (${allSources.size})") + sortedEntries
                    }

                    val enabledSources = remember(appSettings.enableAllSources, appSettings.disabledSourceNames) {
                        if (appSettings.enableAllSources) allSources
                        else allSources.filter { it.name !in appSettings.disabledSourceNames }
                    }

                    if (activeSourceSubPage == null) {
                        // --- CLEAN OVERVIEW USING PREFERENCE ROWS ---
                        Card(modifier = Modifier.fillMaxWidth()) {
                            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(
                                    text = "Parser Engine",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                )
                                PreferenceClickRow(
                                    icon = Icons.Rounded.SystemUpdateAlt,
                                    title = if (isUpdatingParsers) "Checking for parser updates..." else "Update / repair manga sources",
                                    subtitle = "Installed parser version: ${appSettings.installedParserVersion}",
                                    onClick = {
                                        if (!isUpdatingParsers) {
                                            isUpdatingParsers = true
                                            statusMessage = "Checking for new & repaired manga sources..."
                                            settingsScope.launch {
                                                ParserAutoUpdater.checkAndDownloadParserUpdate(appSettings.installedParserVersion)
                                                    .onSuccess { res ->
                                                        onSettingsChanged(
                                                            appSettings.copy(
                                                                lastParserCheckMillis = System.currentTimeMillis(),
                                                                installedParserVersion = res.latestVersion
                                                            )
                                                        )
                                                        statusMessage = res.message
                                                    }
                                                    .onFailure { err ->
                                                        statusMessage = "Parser update check failed: ${err.message}"
                                                    }
                                                isUpdatingParsers = false
                                            }
                                        }
                                    }
                                )
                                PreferenceSwitchRow(
                                    icon = Icons.Rounded.DoneAll,
                                    title = "Enable all manga sources",
                                    subtitle = if (appSettings.enableAllSources) "All ${allSources.size} sources are active in global search"
                                    else "${enabledSources.size} of ${allSources.size} sources enabled",
                                    checked = appSettings.enableAllSources,
                                    onCheckedChange = { enableAll ->
                                        onSettingsChanged(appSettings.copy(enableAllSources = enableAll))
                                    }
                                )

                                HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))

                                Text(
                                    text = "Source Lists",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                )
                                PreferenceClickRow(
                                    icon = Icons.Rounded.Tune,
                                    title = "Manage active sources",
                                    subtitle = "${enabledSources.size} enabled • View or toggle active sites",
                                    onClick = {
                                        sourceSearchQuery = ""
                                        catalogTypeFilter = "ALL"
                                        catalogLangFilter = "all"
                                        activeSourceSubPage = 1
                                    }
                                )
                                PreferenceClickRow(
                                    icon = Icons.Rounded.Explore,
                                    title = "Sources catalog",
                                    subtitle = "Browse all ${allSources.size} sources by language, type & NSFW",
                                    onClick = {
                                        sourceSearchQuery = ""
                                        catalogTypeFilter = "ALL"
                                        catalogLangFilter = "all"
                                        activeSourceSubPage = 2
                                    }
                                )
                            }
                        }
                    } else {
                        // --- DEDICATED SUB-SCREEN: MANAGE SOURCES (1) OR SOURCES CATALOG (2) ---
                        val isCatalog = activeSourceSubPage == 2
                        val baseList = if (isCatalog) allSources else enabledSources

                        val filteredList = remember(baseList, sourceSearchQuery, catalogLangFilter, catalogTypeFilter, isCatalog, appSettings.hideNsfw) {
                            baseList.filter { src ->
                                val matchesSearch = sourceSearchQuery.isBlank() ||
                                        src.title.contains(sourceSearchQuery, ignoreCase = true) ||
                                        src.name.contains(sourceSearchQuery, ignoreCase = true) ||
                                        src.locale.contains(sourceSearchQuery, ignoreCase = true)
                                val normalizedLocale = src.locale.trim().lowercase().ifBlank { "multi" }
                                val matchesLang = catalogLangFilter == "all" || normalizedLocale == catalogLangFilter

                                val isNsfwSource = service.isNsfwSource(src)
                                val matchesType = when (catalogTypeFilter) {
                                    "ALL" -> true
                                    "NSFW" -> isNsfwSource
                                    "MANGA" -> src.contentType.name == "MANGA"
                                    "COMICS" -> src.contentType.name == "COMICS"
                                    "MANHWA" -> src.locale.equals("ko", ignoreCase = true) ||
                                            src.title.contains("manhwa", ignoreCase = true) ||
                                            src.title.contains("webtoon", ignoreCase = true) ||
                                            src.title.contains("toon", ignoreCase = true)
                                    "MANHUA" -> src.locale.equals("zh", ignoreCase = true) ||
                                            src.title.contains("manhua", ignoreCase = true)
                                    else -> true
                                }
                                val respectsGlobalNsfw = (catalogTypeFilter == "NSFW") || !appSettings.hideNsfw || !isNsfwSource
                                matchesSearch && matchesLang && matchesType && respectsGlobalNsfw
                            }
                        }

                        val typeFilterLabel = when (catalogTypeFilter) {
                            "MANGA" -> "Manga"
                            "COMICS" -> "Comics"
                            "MANHWA" -> "Manhwa"
                            "MANHUA" -> "Manhua"
                            "NSFW" -> "NSFW"
                            else -> "All Types"
                        }
                        val langFilterLabel = when (catalogLangFilter) {
                            "en" -> "English (EN)"
                            "ja" -> "Japanese (JA)"
                            "ko" -> "Korean (KO)"
                            "zh" -> "Chinese (ZH)"
                            "es" -> "Spanish (ES)"
                            "ru" -> "Russian (RU)"
                            "fr" -> "French (FR)"
                            else -> "All Languages"
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            OutlinedButton(onClick = { activeSourceSubPage = null }) {
                                Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Sources")
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = if (isCatalog) "Sources Catalog" else "Manage Sources",
                                    style = MaterialTheme.typography.titleLarge,
                                    fontWeight = FontWeight.Bold
                                )
                                Text(
                                    text = "Showing ${filteredList.size} of ${baseList.size} sources",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.secondary
                                )
                            }
                            OutlinedButton(onClick = { showTypeFilterDialog = true }) {
                                Text("Type: $typeFilterLabel")
                            }
                            OutlinedButton(onClick = { showLangFilterDialog = true }) {
                                Text("Lang: ${catalogLangFilter.uppercase()}")
                            }
                        }

                        OutlinedTextField(
                            value = sourceSearchQuery,
                            onValueChange = { sourceSearchQuery = it },
                            placeholder = { Text("Search ${baseList.size} sources by name or language code...") },
                            leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                            trailingIcon = {
                                if (sourceSearchQuery.isNotEmpty()) {
                                    IconButton(onClick = { sourceSearchQuery = "" }) {
                                        Icon(Icons.Rounded.Close, contentDescription = "Clear search")
                                    }
                                }
                            },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )

                        // Bulk Enable / Disable Filtered Sources Row
                        if (filteredList.isNotEmpty()) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "Bulk actions (${filteredList.size} shown):",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.secondary,
                                    modifier = Modifier.weight(1f)
                                )
                                TextButton(onClick = {
                                    val filteredNames = filteredList.map { it.name }.toSet()
                                    val updatedDisabled = appSettings.disabledSourceNames - filteredNames
                                    onSettingsChanged(
                                        appSettings.copy(
                                            enableAllSources = updatedDisabled.isEmpty(),
                                            disabledSourceNames = updatedDisabled
                                        )
                                    )
                                }) {
                                    Text("Enable All Shown")
                                }
                                TextButton(onClick = {
                                    val filteredNames = filteredList.map { it.name }.toSet()
                                    val updatedDisabled = appSettings.disabledSourceNames + filteredNames
                                    onSettingsChanged(
                                        appSettings.copy(
                                            enableAllSources = false,
                                            disabledSourceNames = updatedDisabled
                                        )
                                    )
                                }) {
                                    Text("Disable All Shown", color = MaterialTheme.colorScheme.error)
                                }
                            }
                        }

                        // Virtualized LazyColumn so all 1,000+ sources render smoothly without lag or truncation
                        Card(modifier = Modifier.fillMaxWidth().heightIn(max = 560.dp)) {
                            if (filteredList.isEmpty()) {
                                Box(modifier = Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                                    Text("No matching sources found.", style = MaterialTheme.typography.bodyMedium)
                                }
                            } else {
                                val sourcesListState = rememberLazyListState()
                                LazyColumn(
                                    state = sourcesListState,
                                    modifier = Modifier.fillMaxWidth()
                                        .padding(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(2.dp)
                                ) {
                                    items(filteredList, key = { it.name }) { src ->
                                        val isEnabled = appSettings.enableAllSources || (src.name !in appSettings.disabledSourceNames)
                                        val tagLabel = when {
                                            service.isNsfwSource(src) -> "NSFW"
                                            src.locale.equals("ko", ignoreCase = true) -> "Manhwa"
                                            src.locale.equals("zh", ignoreCase = true) -> "Manhua"
                                            src.contentType.name == "COMICS" -> "Comics"
                                            else -> "Manga"
                                        }
                                        val langLabel = src.locale.ifBlank { "MULTI" }.uppercase()

                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clip(RoundedCornerShape(10.dp))
                                                .clickable {
                                                    val updatedDisabled = if (!isEnabled) {
                                                        appSettings.disabledSourceNames - src.name
                                                    } else {
                                                        appSettings.disabledSourceNames + src.name
                                                    }
                                                    onSettingsChanged(
                                                        appSettings.copy(
                                                            enableAllSources = false,
                                                            disabledSourceNames = updatedDisabled
                                                        )
                                                    )
                                                }
                                                .padding(horizontal = 12.dp, vertical = 10.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                                        ) {
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(
                                                    text = src.title,
                                                    style = MaterialTheme.typography.bodyLarge,
                                                    fontWeight = FontWeight.Medium,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                                Text(
                                                    text = "$langLabel • $tagLabel",
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.secondary
                                                )
                                            }
                                            Switch(
                                                checked = isEnabled,
                                                onCheckedChange = { checked ->
                                                    val updatedDisabled = if (checked) {
                                                        appSettings.disabledSourceNames - src.name
                                                    } else {
                                                        appSettings.disabledSourceNames + src.name
                                                    }
                                                    onSettingsChanged(
                                                        appSettings.copy(
                                                            enableAllSources = false,
                                                            disabledSourceNames = updatedDisabled
                                                        )
                                                    )
                                                }
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        if (showTypeFilterDialog) {
                            SingleChoicePreferenceDialog(
                                title = "Filter by content type",
                                options = listOf(
                                    "ALL" to "All Types",
                                    "MANGA" to "Manga",
                                    "COMICS" to "Comics",
                                    "MANHWA" to "Manhwa",
                                    "MANHUA" to "Manhua",
                                    "NSFW" to "NSFW"
                                ),
                                selectedValue = catalogTypeFilter,
                                onSelect = { catalogTypeFilter = it },
                                onDismiss = { showTypeFilterDialog = false }
                            )
                        }

                        if (showLangFilterDialog) {
                            SingleChoicePreferenceDialog(
                                title = "Filter by language",
                                options = availableLanguageOptions,
                                selectedValue = catalogLangFilter,
                                onSelect = { catalogLangFilter = it },
                                onDismiss = { showLangFilterDialog = false }
                            )
                        }

                    }
                }
                SettingsSubScreen.UPDATES -> {
                    var showIntervalDialog by remember { mutableStateOf(false) }

                    val intervalLabel = when (appSettings.updateCheckIntervalHours) {
                        1 -> "Every 1 hour"
                        3 -> "Every 3 hours"
                        6 -> "Every 6 hours"
                        12 -> "Every 12 hours"
                        24 -> "Daily"
                        else -> "Every ${appSettings.updateCheckIntervalHours} hours"
                    }

                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                text = "Feed & Notifications",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                            PreferenceSwitchRow(
                                icon = Icons.Rounded.Sync,
                                title = "Automatic background update check",
                                subtitle = "Periodically scan your library for newly released chapters",
                                checked = appSettings.autoCheckUpdatesEnabled,
                                onCheckedChange = { onSettingsChanged(appSettings.copy(autoCheckUpdatesEnabled = it)) }
                            )
                            PreferenceClickRow(
                                icon = Icons.Rounded.Schedule,
                                title = "Check interval",
                                subtitle = intervalLabel,
                                onClick = { showIntervalDialog = true }
                            )
                            PreferenceSwitchRow(
                                icon = Icons.Rounded.LibraryAddCheck,
                                title = "Check all titles (Favorites & History)",
                                subtitle = if (appSettings.notifyAllTitles) "Scans every manga in Favorites and History"
                                else "Only scans titles with notifications enabled",
                                checked = appSettings.notifyAllTitles,
                                onCheckedChange = { onSettingsChanged(appSettings.copy(notifyAllTitles = it)) }
                            )
                            PreferenceSwitchRow(
                                icon = Icons.Rounded.NotificationsActive,
                                title = "System tray notifications",
                                subtitle = "Show a desktop notification when new chapters arrive",
                                checked = appSettings.notifyOnNewChapters,
                                onCheckedChange = { onSettingsChanged(appSettings.copy(notifyOnNewChapters = it)) }
                            )
                            PreferenceClickRow(
                                icon = Icons.Rounded.Refresh,
                                title = if (isCheckingUpdates) "Checking for updates..." else "Check for updates now",
                                subtitle = "Run an immediate scan across your tracked titles",
                                onClick = { if (!isCheckingUpdates) onCheckUpdatesNow() }
                            )

                            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))

                            Text(
                                text = "Background & Startup",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                            PreferenceSwitchRow(
                                icon = Icons.Rounded.Minimize,
                                title = "Keep running in system tray on close",
                                subtitle = "Minimizes to tray when closed so background update checks continue",
                                checked = appSettings.runInBackgroundTray,
                                onCheckedChange = { onSettingsChanged(appSettings.copy(runInBackgroundTray = it)) }
                            )
                            PreferenceSwitchRow(
                                icon = Icons.Rounded.PowerSettingsNew,
                                title = "Start minimized in tray on boot",
                                subtitle = "Automatically launch Kotatsu-Redo (Fork) silently in the background on login",
                                checked = appSettings.launchOnStartupMinimized,
                                onCheckedChange = { enabled ->
                                    StartupManager.setAutoStartEnabled(enabled)
                                        .onSuccess { msg -> statusMessage = msg }
                                        .onFailure { err -> statusMessage = "Startup error: ${err.message}" }
                                    onSettingsChanged(
                                        appSettings.copy(
                                            launchOnStartupMinimized = enabled,
                                            runInBackgroundTray = if (enabled) true else appSettings.runInBackgroundTray
                                        )
                                    )
                                }
                            )
                        }
                    }

                    if (showIntervalDialog) {
                        SingleChoicePreferenceDialog(
                            title = "Check interval",
                            options = listOf(
                                1 to "Every 1 hour",
                                3 to "Every 3 hours",
                                6 to "Every 6 hours",
                                12 to "Every 12 hours",
                                24 to "Daily"
                            ),
                            selectedValue = appSettings.updateCheckIntervalHours,
                            onSelect = { onSettingsChanged(appSettings.copy(updateCheckIntervalHours = it)) },
                            onDismiss = { showIntervalDialog = false }
                        )
                    }
                }
                SettingsSubScreen.PERFORMANCE -> {
                    var showPreloadDialog by remember { mutableStateOf(false) }
                    var showSearchScopeDialog by remember { mutableStateOf(false) }
                    var showPerfModeDialog by remember { mutableStateOf(false) }
                    var showCacheSizeDialog by remember { mutableStateOf(false) }

                    LivePcHardwareAndModelsCard(
                        appSettings = appSettings,
                        colorizationService = colorizationService,
                        translationService = translationService,
                        panelModelManager = panelModelManager,
                        enhancementService = enhancementService,
                        onSettingsChanged = onSettingsChanged
                    )

                    val preloadLabel = when (appSettings.preloadPagesCount) {
                        0 -> "Off"
                        3 -> "3 pages ahead"
                        5 -> "5 pages ahead"
                        10 -> "10 pages ahead"
                        -1 -> "All chapter pages"
                        else -> "${appSettings.preloadPagesCount} pages"
                    }

                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                text = "Performance Profile",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                            PreferenceClickRow(
                                icon = Icons.Rounded.Tune,
                                title = "Performance mode",
                                subtitle = when (appSettings.performanceMode) {
                                    "BATTERY" -> "Battery-friendly (16-bit images, reduced preloading, 1 download)"
                                    "PERFORMANCE" -> "Performance (32-bit images, 10-page preload, 4 downloads)"
                                    else -> "Balanced (Recommended)"
                                },
                                onClick = { showPerfModeDialog = true }
                            )
                            PreferenceClickRow(
                                icon = Icons.Rounded.Storage,
                                title = "Image disk cache limit",
                                subtitle = "${appSettings.imageCacheSizeMb} MB",
                                onClick = { showCacheSizeDialog = true }
                            )
                            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
                            Text(
                                text = "Memory & Bandwidth",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                            PreferenceSwitchRow(
                                icon = Icons.Rounded.DataSaverOn,
                                title = "Data saver mode",
                                subtitle = "Caps resolution to 1080p and limits preloading to 2 pages",
                                checked = appSettings.dataSaverEnabled,
                                onCheckedChange = { onSettingsChanged(appSettings.copy(dataSaverEnabled = it)) }
                            )
                            PreferenceSwitchRow(
                                icon = Icons.Rounded.Memory,
                                title = "Reduce off-screen pages quality",
                                subtitle = "Preloads upcoming pages at lower resolution to cut RAM usage by ~65%",
                                checked = appSettings.reduceOffscreenQuality,
                                onCheckedChange = { onSettingsChanged(appSettings.copy(reduceOffscreenQuality = it)) }
                            )
                            PreferenceSwitchRow(
                                icon = Icons.Rounded.HighQuality,
                                title = "32-bit true color mode (ARGB_8888)",
                                subtitle = "Disable to use 16-bit RGB_565 decoding for half the memory footprint",
                                checked = appSettings.trueColor32Bit,
                                onCheckedChange = { onSettingsChanged(appSettings.copy(trueColor32Bit = it)) }
                            )

                            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))

                            Text(
                                text = "Preloading & Search",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                            PreferenceClickRow(
                                icon = Icons.Rounded.Downloading,
                                title = "Background page preloading",
                                subtitle = preloadLabel,
                                onClick = { showPreloadDialog = true }
                            )
                            PreferenceClickRow(
                                icon = Icons.Rounded.TravelExplore,
                                title = "Global search scope",
                                subtitle = "${appSettings.maxSearchSources} sources scanned per search",
                                onClick = { showSearchScopeDialog = true }
                            )
                        }
                    }

                    colorizationService?.let { cs ->
                        Spacer(Modifier.height(12.dp))
                        val modelStates by cs.modelManager.states.collectAsState()
                        var showThreadDialog by remember { mutableStateOf(false) }
                        var colorCacheTick by remember { mutableStateOf(0) }
                        val colorCacheMb = remember(colorCacheTick) { cs.cacheSizeBytes() / (1024.0 * 1024.0) }

                        Card(modifier = Modifier.fillMaxWidth()) {
                            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(
                                    text = "AI Manga Colorization (Local ONNX)",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                Text(
                                    text = "Runs locally on Windows via ONNX Runtime without cloud APIs. Original pages are never modified.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )

                                cs.modelManager.availableModels.forEach { spec ->
                                    val st = modelStates[spec.id] ?: ModelDownloadState.NotDownloaded
                                    Surface(
                                        shape = RoundedCornerShape(8.dp),
                                        color = MaterialTheme.colorScheme.surfaceContainerHigh
                                    ) {
                                        Column(modifier = Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                            Row(
                                                modifier = Modifier.fillMaxWidth(),
                                                horizontalArrangement = Arrangement.SpaceBetween,
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Column(modifier = Modifier.weight(1f)) {
                                                    Text(spec.name, fontWeight = FontWeight.SemiBold)
                                                    Text(
                                                        "${spec.tier.label} • ${"%.1f".format(spec.expectedSizeBytes / (1024.0 * 1024.0))} MB • ${spec.architecture} • ${spec.license}",
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                                    )
                                                }
                                                when (st) {
                                                    is ModelDownloadState.NotDownloaded -> {
                                                        Button(onClick = { cs.modelManager.startOrResumeDownload(spec.id) }) {
                                                            Text("Download")
                                                        }
                                                    }
                                                    is ModelDownloadState.Downloading -> {
                                                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                                            OutlinedButton(onClick = { cs.modelManager.pauseDownload(spec.id) }) { Text("Pause") }
                                                        }
                                                    }
                                                    is ModelDownloadState.Paused -> {
                                                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                                            Button(onClick = { cs.modelManager.startOrResumeDownload(spec.id) }) { Text("Resume") }
                                                            OutlinedButton(onClick = { cs.modelManager.deleteModel(spec.id) }) { Text("Delete") }
                                                        }
                                                    }
                                                    is ModelDownloadState.Verifying -> {
                                                        Text("Verifying SHA-256...", style = MaterialTheme.typography.labelMedium)
                                                    }
                                                    is ModelDownloadState.Ready -> {
                                                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                                            Text("Ready", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelMedium)
                                                            OutlinedButton(onClick = { cs.modelManager.deleteModel(spec.id) }) { Text("Delete") }
                                                        }
                                                    }
                                                    is ModelDownloadState.Error -> {
                                                        Button(onClick = { cs.modelManager.startOrResumeDownload(spec.id) }) { Text("Retry") }
                                                    }
                                                }
                                            }
                                            if (st is ModelDownloadState.Downloading) {
                                                val frac = if (st.totalBytes > 0L) (st.downloadedBytes.toFloat() / st.totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
                                                LinearProgressIndicator(progress = { frac }, modifier = Modifier.fillMaxWidth().height(5.dp))
                                                Text("${(frac * 100).toInt()}% (${st.downloadedBytes / (1024 * 1024)} / ${st.totalBytes / (1024 * 1024)} MB)", style = MaterialTheme.typography.labelSmall)
                                            } else if (st is ModelDownloadState.Error) {
                                                Text(st.message, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelSmall)
                                            }
                                        }
                                    }
                                }

                                PreferenceClickRow(
                                    icon = Icons.Rounded.Memory,
                                    title = "CPU inference threads",
                                    subtitle = "${appSettings.colorizationCpuThreads} thread(s)",
                                    onClick = { showThreadDialog = true }
                                )
                                PreferenceSwitchRow(
                                    icon = Icons.Rounded.DeveloperBoard,
                                    title = "Prefer DirectML GPU acceleration",
                                    subtitle = "Uses DirectML when supported and falls back automatically to CPU",
                                    checked = appSettings.colorizationPreferGpu,
                                    onCheckedChange = { onSettingsChanged(appSettings.copy(colorizationPreferGpu = it)) }
                                )
                                PreferenceSwitchRow(
                                    icon = Icons.Rounded.AutoFixHigh,
                                    title = "Preserve manga line art & speech bubbles",
                                    subtitle = "Retains crisp black ink outlines and white text bubbles",
                                    checked = appSettings.colorizationPreserveLineArt,
                                    onCheckedChange = { onSettingsChanged(appSettings.copy(colorizationPreserveLineArt = it)) }
                                )
                                PreferenceSwitchRow(
                                    icon = Icons.Rounded.DownloadDone,
                                    title = "Auto-colorize downloaded chapters",
                                    subtitle = "Automatically colorizes offline chapters when opened in the reader",
                                    checked = appSettings.colorizationAutoDownloaded,
                                    onCheckedChange = { onSettingsChanged(appSettings.copy(colorizationAutoDownloaded = it)) }
                                )
                                PreferenceClickRow(
                                    icon = Icons.Rounded.CleaningServices,
                                    title = "Clear colorized page cache",
                                    subtitle = "${"%.1f".format(colorCacheMb)} MB cached",
                                    onClick = {
                                        cs.clearAllCache()
                                        colorCacheTick++
                                        statusMessage = "Colorization cache cleared."
                                    }
                                )
                            }
                        }

                        if (showThreadDialog) {
                            SingleChoicePreferenceDialog(
                                title = "CPU inference threads",
                                options = listOf(1, 2, 4, 6, 8).map { it to "$it thread(s)" },
                                selectedValue = appSettings.colorizationCpuThreads,
                                onSelect = { onSettingsChanged(appSettings.copy(colorizationCpuThreads = it)) },
                                onDismiss = { showThreadDialog = false }
                            )
                        }
                    }

                    if (showPreloadDialog) {
                        SingleChoicePreferenceDialog(
                            title = "Background page preloading",
                            options = listOf(
                                0 to "Off",
                                3 to "3 pages ahead",
                                5 to "5 pages ahead",
                                10 to "10 pages ahead",
                                -1 to "All chapter pages"
                            ),
                            selectedValue = appSettings.preloadPagesCount,
                            onSelect = { onSettingsChanged(appSettings.copy(preloadPagesCount = it)) },
                            onDismiss = { showPreloadDialog = false }
                        )
                    }

                    if (showSearchScopeDialog) {
                        SingleChoicePreferenceDialog(
                            title = "Global search scope",
                            options = listOf(30, 60, 100, 150).map { it to "$it sources" },
                            selectedValue = appSettings.maxSearchSources,
                            onSelect = { onSettingsChanged(appSettings.copy(maxSearchSources = it)) },
                            onDismiss = { showSearchScopeDialog = false }
                        )
                    }
                    if (showPerfModeDialog) {
                        SingleChoicePreferenceDialog(
                            title = "Performance mode",
                            options = listOf(
                                "BATTERY" to "Battery-friendly",
                                "BALANCED" to "Balanced (Recommended)",
                                "PERFORMANCE" to "Performance"
                            ),
                            selectedValue = appSettings.performanceMode,
                            onSelect = { mode ->
                                val updated = when (mode) {
                                    "BATTERY" -> appSettings.copy(
                                        performanceMode = mode,
                                        trueColor32Bit = false,
                                        reduceOffscreenQuality = true,
                                        preloadPagesCount = 1,
                                        maxConcurrentDownloads = 1
                                    )
                                    "PERFORMANCE" -> appSettings.copy(
                                        performanceMode = mode,
                                        trueColor32Bit = true,
                                        reduceOffscreenQuality = false,
                                        preloadPagesCount = 10,
                                        maxConcurrentDownloads = 4
                                    )
                                    else -> appSettings.copy(
                                        performanceMode = mode,
                                        trueColor32Bit = true,
                                        reduceOffscreenQuality = true,
                                        preloadPagesCount = 3,
                                        maxConcurrentDownloads = 2
                                    )
                                }
                                onSettingsChanged(updated)
                            },
                            onDismiss = { showPerfModeDialog = false }
                        )
                    }
                    if (showCacheSizeDialog) {
                        SingleChoicePreferenceDialog(
                            title = "Image disk cache limit",
                            options = listOf(256, 512, 1024, 2048).map { it to "$it MB" },
                            selectedValue = appSettings.imageCacheSizeMb,
                            onSelect = { onSettingsChanged(appSettings.copy(imageCacheSizeMb = it)) },
                            onDismiss = { showCacheSizeDialog = false }
                        )
                    }
                }
                SettingsSubScreen.SHORTCUTS -> {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("Reader & Navigation Shortcuts", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                            PreferenceSwitchRow(
                                icon = Icons.Rounded.SpaceBar,
                                title = "Spacebar advances page / scrolls",
                                subtitle = "Use Space to move to the next page or scroll in Webtoon mode",
                                checked = appSettings.shortcutSpaceNext,
                                onCheckedChange = { onSettingsChanged(appSettings.copy(shortcutSpaceNext = it)) }
                            )
                            PreferenceSwitchRow(
                                icon = Icons.Rounded.Fullscreen,
                                title = "Press 'F' to toggle Fullscreen",
                                subtitle = "In addition to F11 (Esc exits fullscreen)",
                                checked = appSettings.shortcutAltFullscreen.equals("F", ignoreCase = true),
                                onCheckedChange = {
                                    onSettingsChanged(appSettings.copy(shortcutAltFullscreen = if (it) "F" else ""))
                                }
                            )
                            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                            val shortcuts = listOf(
                                "Left / Right Arrows" to "Previous / Next page (respects RTL)",
                                "Page Up / Page Down" to "Previous / Next page",
                                "Home / End" to "First / Last page of chapter",
                                "Ctrl + Plus / Minus / 0" to "Zoom in / Zoom out / Reset zoom",
                                "N / P" to "Next / Previous chapter",
                                "H" to "Toggle Reader HUD",
                                "Backspace / Alt + Left" to "Navigate back (ignored while typing in text inputs)",
                                "F11 / Esc" to "Toggle fullscreen / close dialog or exit reader"
                            )
                            shortcuts.forEach { (key, desc) ->
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Text(key, fontWeight = FontWeight.Medium, style = MaterialTheme.typography.bodyMedium)
                                    Text(desc, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    }
                }
                SettingsSubScreen.NETWORK -> {
                    var showDohDialog by remember { mutableStateOf(false) }
                    var showImgProxyDialog by remember { mutableStateOf(false) }
                    var showProxyConfigDialog by remember { mutableStateOf(false) }
                    var showCookieDialog by remember { mutableStateOf(false) }
                    var showFlareSolverrDialog by remember { mutableStateOf(false) }
                    var isTestingFlareSolverr by remember { mutableStateOf(false) }

                    val dohLabel = when (appSettings.dohProvider) {
                        "CLOUDFLARE" -> "Cloudflare (1.1.1.1)"
                        "GOOGLE" -> "Google (8.8.8.8)"
                        "AD GUARD" -> "AdGuard"
                        "ZEROMS" -> "0ms"
                        else -> "Disabled"
                    }
                    val imgProxyLabel = when (appSettings.imageProxyMode) {
                        "WSRV_NL" -> "wsrv.nl (Cloudflare CDN)"
                        "CUSTOM" -> appSettings.customImageProxyUrl.ifBlank { "Custom proxy" }
                        else -> "Disabled"
                    }

                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                text = "DNS & CDN",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                            PreferenceClickRow(
                                icon = Icons.Rounded.Dns,
                                title = "DNS-over-HTTPS (DoH)",
                                subtitle = dohLabel,
                                onClick = { showDohDialog = true }
                            )
                            PreferenceClickRow(
                                icon = Icons.Rounded.ImageSearch,
                                title = "Image optimization proxy",
                                subtitle = imgProxyLabel,
                                onClick = { showImgProxyDialog = true }
                            )

                            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))

                            Text(
                                text = "Proxy & Bypass",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                            PreferenceSwitchRow(
                                icon = Icons.Rounded.VpnKey,
                                title = "Custom HTTP / SOCKS proxy",
                                subtitle = if (appSettings.proxyEnabled) "${appSettings.proxyType}://${appSettings.proxyHost}:${appSettings.proxyPort}"
                                else "Off • Direct connection",
                                checked = appSettings.proxyEnabled,
                                onCheckedChange = { enabled ->
                                    onSettingsChanged(appSettings.copy(proxyEnabled = enabled))
                                    if (enabled) showProxyConfigDialog = true
                                }
                            )
                            if (appSettings.proxyEnabled) {
                                PreferenceClickRow(
                                    icon = Icons.Rounded.SettingsEthernet,
                                    title = "Configure proxy server",
                                    subtitle = "${appSettings.proxyType} • ${appSettings.proxyHost}:${appSettings.proxyPort}",
                                    onClick = { showProxyConfigDialog = true }
                                )
                            }
                            PreferenceClickRow(
                                icon = Icons.Rounded.Cookie,
                                title = "Clearance cookie (cf_clearance)",
                                subtitle = if (appSettings.mangadexClearanceCookie.isBlank()) "Not set" else "Configured",
                                onClick = { showCookieDialog = true }
                            )

                            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))

                            Text(
                                text = "Cloudflare Challenge Solver (FlareSolverr)",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                            PreferenceSwitchRow(
                                icon = Icons.Rounded.Shield,
                                title = "Auto-solve Cloudflare challenges via FlareSolverr",
                                subtitle = "Automatically invoke local FlareSolverr when a source returns a Cloudflare challenge",
                                checked = appSettings.flareSolverrEnabled,
                                onCheckedChange = { onSettingsChanged(appSettings.copy(flareSolverrEnabled = it)) }
                            )
                            PreferenceClickRow(
                                icon = Icons.Rounded.Link,
                                title = "FlareSolverr endpoint URL",
                                subtitle = appSettings.flareSolverrUrl.ifBlank { "http://localhost:8191/v1" },
                                onClick = { showFlareSolverrDialog = true }
                            )
                            PreferenceClickRow(
                                icon = Icons.Rounded.NetworkCheck,
                                title = "Test FlareSolverr connection",
                                subtitle = if (isTestingFlareSolverr) "Testing endpoint..." else "Check whether FlareSolverr is reachable",
                                onClick = {
                                    if (!isTestingFlareSolverr) {
                                        isTestingFlareSolverr = true
                                        settingsScope.launch {
                                            withContext(Dispatchers.IO) {
                                                FlareSolverrClient.testConnection(appSettings.flareSolverrUrl)
                                            }.onSuccess { msg ->
                                                statusMessage = msg
                                            }.onFailure { err ->
                                                statusMessage = "FlareSolverr error: ${err.message}"
                                            }
                                            isTestingFlareSolverr = false
                                        }
                                    }
                                }
                            )
                            PreferenceClickRow(
                                icon = Icons.Rounded.CleaningServices,
                                title = "Clear per-host solved cookies",
                                subtitle = "Reset cached cf_clearance & User-Agent clearances solved this session",
                                onClick = {
                                    NetworkConfig.clearHostClearances()
                                    statusMessage = "Cleared cached per-host Cloudflare cookies."
                                }
                            )
                        }
                    }

                    if (showDohDialog) {
                        SingleChoicePreferenceDialog(
                            title = "DNS-over-HTTPS (DoH)",
                            options = listOf(
                                "DISABLED" to "Disabled",
                                "CLOUDFLARE" to "Cloudflare (1.1.1.1)",
                                "GOOGLE" to "Google (8.8.8.8)",
                                "AD GUARD" to "AdGuard",
                                "ZEROMS" to "0ms"
                            ),
                            selectedValue = appSettings.dohProvider,
                            onSelect = { onSettingsChanged(appSettings.copy(dohProvider = it)) },
                            onDismiss = { showDohDialog = false }
                        )
                    }

                    if (showImgProxyDialog) {
                        var customUrlInput by remember(appSettings.customImageProxyUrl) { mutableStateOf(appSettings.customImageProxyUrl) }
                        AlertDialog(
                            onDismissRequest = { showImgProxyDialog = false },
                            title = { Text("Image optimization proxy", style = MaterialTheme.typography.headlineSmall) },
                            text = {
                                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    listOf(
                                        "DISABLED" to "Disabled",
                                        "WSRV_NL" to "wsrv.nl (Cloudflare CDN)",
                                        "CUSTOM" to "Custom Proxy"
                                    ).forEach { (id, label) ->
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clip(RoundedCornerShape(8.dp))
                                                .clickable {
                                                    onSettingsChanged(appSettings.copy(imageProxyMode = id))
                                                    if (id != "CUSTOM") showImgProxyDialog = false
                                                }
                                                .padding(vertical = 6.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                                        ) {
                                            RadioButton(
                                                selected = appSettings.imageProxyMode == id,
                                                onClick = {
                                                    onSettingsChanged(appSettings.copy(imageProxyMode = id))
                                                    if (id != "CUSTOM") showImgProxyDialog = false
                                                }
                                            )
                                            Text(label, style = MaterialTheme.typography.bodyLarge)
                                        }
                                    }
                                    if (appSettings.imageProxyMode == "CUSTOM") {
                                        OutlinedTextField(
                                            value = customUrlInput,
                                            onValueChange = { customUrlInput = it },
                                            label = { Text("Custom Image Proxy Base URL") },
                                            singleLine = true,
                                            modifier = Modifier.fillMaxWidth()
                                        )
                                    }
                                }
                            },
                            confirmButton = {
                                if (appSettings.imageProxyMode == "CUSTOM") {
                                    Button(onClick = {
                                        onSettingsChanged(appSettings.copy(customImageProxyUrl = customUrlInput.trim()))
                                        statusMessage = "Custom image proxy saved!"
                                        showImgProxyDialog = false
                                    }) { Text("Save") }
                                }
                            },
                            dismissButton = {
                                TextButton(onClick = { showImgProxyDialog = false }) { Text("Cancel") }
                            }
                        )
                    }

                    if (showProxyConfigDialog) {
                        var hostInput by remember(appSettings.proxyHost) { mutableStateOf(appSettings.proxyHost) }
                        var portInput by remember(appSettings.proxyPort) { mutableStateOf(appSettings.proxyPort.toString()) }
                        var typeInput by remember(appSettings.proxyType) { mutableStateOf(appSettings.proxyType) }

                        AlertDialog(
                            onDismissRequest = { showProxyConfigDialog = false },
                            title = { Text("Proxy server", style = MaterialTheme.typography.headlineSmall) },
                            text = {
                                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        listOf("SOCKS", "HTTP").forEach { type ->
                                            FilterChip(
                                                selected = typeInput.equals(type, ignoreCase = true),
                                                onClick = { typeInput = type },
                                                label = { Text(type) }
                                            )
                                        }
                                    }
                                    OutlinedTextField(
                                        value = hostInput,
                                        onValueChange = { hostInput = it },
                                        label = { Text("Host") },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                    OutlinedTextField(
                                        value = portInput,
                                        onValueChange = { portInput = it.filter(Char::isDigit) },
                                        label = { Text("Port") },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }
                            },
                            confirmButton = {
                                Button(onClick = {
                                    onSettingsChanged(
                                        appSettings.copy(
                                            proxyType = typeInput,
                                            proxyHost = hostInput.trim(),
                                            proxyPort = portInput.toIntOrNull() ?: appSettings.proxyPort
                                        )
                                    )
                                    statusMessage = "Proxy settings saved!"
                                    showProxyConfigDialog = false
                                }) { Text("Save") }
                            },
                            dismissButton = {
                                TextButton(onClick = { showProxyConfigDialog = false }) { Text("Cancel") }
                            }
                        )
                    }

                    if (showCookieDialog) {
                        var cookieInput by remember(appSettings.mangadexClearanceCookie) { mutableStateOf(appSettings.mangadexClearanceCookie) }
                        AlertDialog(
                            onDismissRequest = { showCookieDialog = false },
                            title = { Text("Clearance cookie", style = MaterialTheme.typography.headlineSmall) },
                            text = {
                                OutlinedTextField(
                                    value = cookieInput,
                                    onValueChange = { cookieInput = it },
                                    label = { Text("cf_clearance Cookie (Optional)") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            },
                            confirmButton = {
                                Button(onClick = {
                                    onSettingsChanged(appSettings.copy(mangadexClearanceCookie = cookieInput.trim()))
                                    statusMessage = "Clearance cookie saved!"
                                    showCookieDialog = false
                                }) { Text("Save") }
                            },
                            dismissButton = {
                                TextButton(onClick = { showCookieDialog = false }) { Text("Cancel") }
                            }
                        )
                    }

                    if (showFlareSolverrDialog) {
                        var fsUrlInput by remember(appSettings.flareSolverrUrl) { mutableStateOf(appSettings.flareSolverrUrl) }
                        AlertDialog(
                            onDismissRequest = { showFlareSolverrDialog = false },
                            title = { Text("FlareSolverr URL", style = MaterialTheme.typography.headlineSmall) },
                            text = {
                                OutlinedTextField(
                                    value = fsUrlInput,
                                    onValueChange = { fsUrlInput = it },
                                    label = { Text("Endpoint URL (e.g. http://localhost:8191/v1)") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            },
                            confirmButton = {
                                Button(onClick = {
                                    onSettingsChanged(
                                        appSettings.copy(
                                            flareSolverrUrl = fsUrlInput.trim().ifBlank { "http://localhost:8191/v1" }
                                        )
                                    )
                                    statusMessage = "FlareSolverr endpoint saved!"
                                    showFlareSolverrDialog = false
                                }) { Text("Save") }
                            },
                            dismissButton = {
                                TextButton(onClick = { showFlareSolverrDialog = false }) { Text("Cancel") }
                            }
                        )
                    }
                }
                SettingsSubScreen.BACKUP -> {
                    var showBackupIntervalDialog by remember { mutableStateOf(false) }
                    val backupIntervalLabel = when (appSettings.periodicBackupIntervalHours) {
                        12 -> "Every 12 hours"
                        24 -> "Daily"
                        72 -> "Every 3 days"
                        168 -> "Weekly"
                        else -> "Every ${appSettings.periodicBackupIntervalHours} hours"
                    }

                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                text = "Automatic Backups",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                            PreferenceSwitchRow(
                                icon = Icons.Rounded.Backup,
                                title = "Periodic auto-backup",
                                subtitle = "Saves rolling JSON backups to ${userStore.getPeriodicBackupDir().absolutePath}",
                                checked = appSettings.periodicBackupEnabled,
                                onCheckedChange = { onSettingsChanged(appSettings.copy(periodicBackupEnabled = it)) }
                            )
                            PreferenceClickRow(
                                icon = Icons.Rounded.Schedule,
                                title = "Auto-backup frequency",
                                subtitle = backupIntervalLabel,
                                onClick = { showBackupIntervalDialog = true }
                            )
                            PreferenceClickRow(
                                icon = Icons.Rounded.Save,
                                title = "Run auto-backup now",
                                subtitle = "Create a snapshot immediately",
                                onClick = {
                                    val savedFile = userStore.createRollingBackup(appSettings.periodicBackupKeepCount)
                                    onSettingsChanged(appSettings.copy(lastPeriodicBackupMillis = System.currentTimeMillis()))
                                    statusMessage = "Periodic backup created: ${savedFile.name}"
                                }
                            )
                            PreferenceClickRow(
                                icon = Icons.Rounded.FolderOpen,
                                title = "Open backups folder",
                                subtitle = userStore.getPeriodicBackupDir().absolutePath,
                                onClick = { openFolderCrossPlatform(userStore.getPeriodicBackupDir()) }
                            )

                            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))

                            Text(
                                text = "Manual Export & Import",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                            PreferenceClickRow(
                                icon = Icons.Rounded.UploadFile,
                                title = "Export desktop backup (.json)",
                                subtitle = "Save favorites, categories, and reading history to a file",
                                onClick = {
                                    val file = pickBackupFile(isSave = true)
                                    if (file != null) {
                                        runCatching { userStore.exportBackupTo(file) }
                                            .onSuccess { statusMessage = "Backup exported to ${file.absolutePath}" }
                                            .onFailure { statusMessage = "Export failed: ${it.message}" }
                                    }
                                }
                            )
                            PreferenceClickRow(
                                icon = Icons.Rounded.DownloadForOffline,
                                title = "Import backup (.json / .bk.zip)",
                                subtitle = "Restore from Kotatsu-Redo (Fork) JSON or Kotatsu Android .bk.zip",
                                onClick = {
                                    val file = pickBackupFile(isSave = false, titleOverride = "Select Desktop (.json) or Android (.bk.zip) Backup")
                                    if (file != null) {
                                        val res = if (file.name.endsWith(".zip", ignoreCase = true)) {
                                            runCatching { userStore.importKotatsuAndroidZip(file) }
                                        } else {
                                            runCatching { userStore.importBackupFrom(file) }
                                        }
                                        res.onSuccess { (favCount, histCount) ->
                                            onDataRestoredOrCleared()
                                            statusMessage = "Imported $favCount favorites and $histCount history entries!"
                                        }.onFailure { statusMessage = "Import failed: ${it.message}" }
                                    }
                                }
                            )
                            var showResetConfirm by remember { mutableStateOf(false) }
                            PreferenceClickRow(
                                icon = Icons.Rounded.DeleteSweep,
                                title = "Clear reading history",
                                subtitle = "Remove all reading history entries from this device",
                                onClick = {
                                    userStore.clearHistory()
                                    onDataRestoredOrCleared()
                                    statusMessage = "Reading history cleared."
                                }
                            )
                            PreferenceClickRow(
                                icon = Icons.Rounded.RestartAlt,
                                title = "Reset all settings to defaults",
                                subtitle = "Restore default appearance, reader, download, and network settings",
                                onClick = { showResetConfirm = true }
                            )
                            if (showResetConfirm) {
                                AlertDialog(
                                    onDismissRequest = { showResetConfirm = false },
                                    title = { Text("Reset Settings?") },
                                    text = { Text("All preferences will be restored to defaults. Your library, history, and downloads will not be deleted.") },
                                    confirmButton = {
                                        Button(
                                            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                                            onClick = {
                                                val defaults = userStore.resetSettingsToDefaults()
                                                onSettingsChanged(defaults)
                                                showResetConfirm = false
                                                statusMessage = "Settings reset to defaults."
                                            }
                                        ) { Text("Reset") }
                                    },
                                    dismissButton = {
                                        TextButton(onClick = { showResetConfirm = false }) { Text("Cancel") }
                                    }
                                )
                            }
                        }
                    }

                    if (showBackupIntervalDialog) {
                        SingleChoicePreferenceDialog(
                            title = "Auto-backup frequency",
                            options = listOf(12 to "Every 12 hours", 24 to "Daily", 72 to "Every 3 days", 168 to "Weekly"),
                            selectedValue = appSettings.periodicBackupIntervalHours,
                            onSelect = { onSettingsChanged(appSettings.copy(periodicBackupIntervalHours = it)) },
                            onDismiss = { showBackupIntervalDialog = false }
                        )
                    }
                }

                SettingsSubScreen.DOWNLOADS -> {
                    var cacheRefreshTick by remember { mutableStateOf(0) }
                    var showConcurrentDialog by remember { mutableStateOf(false) }
                    val appRootDir = remember { File(System.getProperty("user.home"), ".kotatsu-desktop.fork") }
                    val downloadsDir = downloadManager.defaultDownloadsDir
                    val imageCacheDir = remember { File(appRootDir, "image_cache") }

                    fun folderSizeMb(dir: File): String {
                        if (!dir.exists()) return "0.0 MB"
                        val bytes = dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
                        return String.format("%.1f MB", bytes / (1024.0 * 1024.0))
                    }

                    var downloadsSize by remember { mutableStateOf("Calculating...") }
                    var cacheSize by remember { mutableStateOf("Calculating...") }
                    var aiCacheSize by remember { mutableStateOf("Calculating...") }
                    LaunchedEffect(cacheRefreshTick, downloadsDir.absolutePath) {
                        val (dl, cache, aiBytes) = withContext(Dispatchers.IO) {
                            Triple(
                                folderSizeMb(downloadsDir),
                                folderSizeMb(imageCacheDir),
                                userStore.computeAiCacheSizeBytes()
                            )
                        }
                        downloadsSize = dl
                        cacheSize = cache
                        aiCacheSize = String.format("%.1f MB", aiBytes / (1024.0 * 1024.0))
                    }

                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                            Text("Offline Chapters Folder", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                            Text(
                                text = downloadsDir.absolutePath,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.secondary
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("Downloaded Manga Size: $downloadsSize", style = MaterialTheme.typography.bodyLarge)
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    OutlinedButton(
                                        onClick = {
                                            val chooser = javax.swing.JFileChooser(downloadsDir).apply {
                                                fileSelectionMode = javax.swing.JFileChooser.DIRECTORIES_ONLY
                                                dialogTitle = "Select Downloads Folder"
                                            }
                                            if (chooser.showOpenDialog(null) == javax.swing.JFileChooser.APPROVE_OPTION) {
                                                val chosen = chooser.selectedFile.absolutePath
                                                onSettingsChanged(appSettings.copy(customDownloadDir = chosen))
                                                cacheRefreshTick++
                                                statusMessage = "Download folder updated to $chosen"
                                            }
                                        }
                                    ) {
                                        Text("Change Folder")
                                    }
                                    OutlinedButton(
                                        onClick = { openFolderCrossPlatform(downloadsDir) }
                                    ) {
                                        Icon(Icons.Rounded.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text("Open Folder")
                                    }
                                }
                            }

                            HorizontalDivider()

                            PreferenceClickRow(
                                icon = Icons.Rounded.DownloadForOffline,
                                title = "Simultaneous downloads",
                                subtitle = "${appSettings.maxConcurrentDownloads} concurrent download(s)",
                                onClick = { showConcurrentDialog = true }
                            )
                            PreferenceSwitchRow(
                                icon = Icons.Rounded.AutoDelete,
                                title = "Auto-cleanup read chapters",
                                subtitle = "Automatically remove downloaded chapters after marking them read",
                                checked = appSettings.autoCleanupReadDownloads,
                                onCheckedChange = { onSettingsChanged(appSettings.copy(autoCleanupReadDownloads = it)) }
                            )

                            HorizontalDivider()

                            Text("Image & Page Disk Cache", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                            Text(
                                text = "Caches recently viewed covers and manga pages (up to 512 MB) for fast loading.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.secondary
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("Current Cache Usage: $cacheSize", style = MaterialTheme.typography.bodyLarge)
                                OutlinedButton(
                                    onClick = {
                                        runCatching {
                                            imageCacheDir.deleteRecursively()
                                            imageCacheDir.mkdirs()
                                        }
                                        cacheRefreshTick++
                                        statusMessage = "Image disk cache cleared!"
                                    }
                                ) {
                                    Icon(Icons.Rounded.CleaningServices, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text("Clear Image Cache")
                                }
                            }

                            HorizontalDivider()

                            Text("AI Generated Output Cache", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                            Text(
                                text = "Generated Colorization, Translation, Panel & Upscale pages ($aiCacheSize). Offline chapters & downloaded models stay safe.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.secondary
                            )
                            val capOptions = listOf(256, 512, 1024, 2048, 0)
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                capOptions.forEach { mb ->
                                    val label = if (mb == 0) "Unlimited" else if (mb >= 1024) "${mb / 1024} GB" else "$mb MB"
                                    FilterChip(
                                        selected = appSettings.aiCacheMaxSizeMb == mb,
                                        onClick = {
                                            onSettingsChanged(appSettings.copy(aiCacheMaxSizeMb = mb))
                                            settingsScope.launch {
                                                val freed = withContext(Dispatchers.IO) { userStore.enforceAiCacheSizeLimit(mb) }
                                                cacheRefreshTick++
                                                statusMessage = if (mb == 0) "AI cache cap set to Unlimited."
                                                else "AI cache cap set to $label (freed ${"%.1f".format(freed / (1024.0 * 1024.0))} MB)."
                                            }
                                        },
                                        label = { Text(label) }
                                    )
                                }
                            }
                            OutlinedButton(
                                onClick = {
                                    settingsScope.launch {
                                        val freed = withContext(Dispatchers.IO) { userStore.clearAiCaches() }
                                        cacheRefreshTick++
                                        statusMessage = "Cleared AI generated caches (${"%.1f".format(freed / (1024.0 * 1024.0))} MB freed)."
                                    }
                                }
                            ) {
                                Icon(Icons.Rounded.AutoFixOff, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Clear AI Generated Caches")
                            }

                            HorizontalDivider()

                            Text("SQLite Persistent Library Database", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                            Text(
                                text = "Database file: ${userStore.getStoragePath()}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.secondary
                            )
                            Text(
                                text = "Database & WAL Size: ${String.format("%.2f MB", userStore.getDatabaseSizeBytes() / (1024.0 * 1024.0))}",
                                style = MaterialTheme.typography.bodyMedium
                            )
                        }
                    }
                    if (showConcurrentDialog) {
                        SingleChoicePreferenceDialog(
                            title = "Simultaneous downloads",
                            options = (1..6).map { it to "$it concurrent download(s)" },
                            selectedValue = appSettings.maxConcurrentDownloads,
                            onSelect = { onSettingsChanged(appSettings.copy(maxConcurrentDownloads = it)) },
                            onDismiss = { showConcurrentDialog = false }
                        )
                    }
                }



                SettingsSubScreen.ABOUT -> {
                    var showAboutFeedback by remember { mutableStateOf(false) }
                    var isCheckingAppUpdate by remember { mutableStateOf(false) }
                    var appUpdateStatusMessage by remember { mutableStateOf<String?>(null) }
                    var manualUpdateRelease by remember { mutableStateOf<AppReleaseInfo?>(null) }
                    var showLicensesDialog by remember { mutableStateOf(false) }
                    val aboutIcon = rememberIcoPainter("app_icon.ico")
                    val isWindowsOs = remember { System.getProperty("os.name").orEmpty().contains("win", ignoreCase = true) }
                    val displayDataDir = if (isWindowsOs) "%USERPROFILE%\\.kotatsu-desktop.fork" else "~/.kotatsu-desktop.fork"

                    // 1. Application Identity Card
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(16.dp)
                            ) {
                                if (aboutIcon != null) {
                                    Image(
                                        painter = aboutIcon,
                                        contentDescription = "Kotatsu-Redo (Fork)",
                                        modifier = Modifier.size(60.dp).clip(RoundedCornerShape(14.dp))
                                    )
                                }
                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(
                                        "Kotatsu-Redo (Fork)",
                                        style = MaterialTheme.typography.headlineSmall,
                                        fontWeight = FontWeight.Bold
                                    )
                                    Text(
                                        "Version ${AppUpdateChecker.CURRENT_VERSION} • Build ${AppUpdateChecker.CURRENT_VERSION}-win • Unofficial Desktop Fork",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.primary,
                                        fontWeight = FontWeight.Medium
                                    )
                                }
                            }

                            Text(
                                "An unofficial community-developed desktop fork of Kotatsu-Redo, bringing manga discovery, library management, offline reading and AI-assisted manga colorization to Windows.",
                                style = MaterialTheme.typography.bodyMedium
                            )

                            HorizontalDivider()

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("Check for App Updates on Startup", style = MaterialTheme.typography.bodyLarge)
                                Switch(
                                    checked = appSettings.checkAppUpdatesOnStartup,
                                    onCheckedChange = { onSettingsChanged(appSettings.copy(checkAppUpdatesOnStartup = it)) }
                                )
                            }

                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                OutlinedButton(
                                    enabled = !isCheckingAppUpdate,
                                    onClick = {
                                        isCheckingAppUpdate = true
                                        appUpdateStatusMessage = null
                                        settingsScope.launch {
                                            AppUpdateChecker.checkForUpdate()
                                                .onSuccess { update ->
                                                    if (update != null) {
                                                        manualUpdateRelease = update
                                                        appUpdateStatusMessage = "Update ${update.versionTag} available!"
                                                    } else {
                                                        appUpdateStatusMessage = "You're on the latest version (v${AppUpdateChecker.CURRENT_VERSION})."
                                                    }
                                                }
                                                .onFailure { err ->
                                                    appUpdateStatusMessage = "Update check failed: ${err.message}"
                                                }
                                            isCheckingAppUpdate = false
                                        }
                                    }
                                ) {
                                    Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(if (isCheckingAppUpdate) "Checking..." else "Check for Updates")
                                }

                                OutlinedButton(onClick = { showAboutFeedback = true }) {
                                    Icon(Icons.Rounded.BugReport, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text("Report Bug / Feedback")
                                }

                                OutlinedButton(onClick = { showLicensesDialog = true }) {
                                    Icon(Icons.Rounded.Info, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text("Third-Party Licenses")
                                }
                            }

                            appUpdateStatusMessage?.let { msg ->
                                Text(
                                    text = msg,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.primary,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                    }

                    // 2. Original Project & Upstream Credits
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text("Original Project", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                            Text("Kotatsu-Redo (GPL-3.0)", style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold)
                            Text(
                                "This desktop application builds upon the original open-source Kotatsu-Redo project and its ecosystem. Credit and appreciation go to the original developers and contributors.",
                                style = MaterialTheme.typography.bodyMedium
                            )
                            Surface(
                                tonalElevation = 2.dp,
                                shape = RoundedCornerShape(10.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text("Verified Upstream Maintainers & Core Contributors", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
                                    Text(
                                        "Koitharu (original Kotatsu creator), ztimms73 (Kotatsu-Redo maintainer), clquwu, Atraphone, infyProductions, oersen, gekka200, dragonx943, Anonymouss76, and community translators/contributors.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    Text(
                                        "Fork Maintainer: margacis2 (github.com/margacis2/Kotatsu-Desktop).",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                            OutlinedButton(
                                onClick = { openUrlCrossPlatform("https://github.com/Kotatsu-Redo/Kotatsu-Redo") }
                            ) {
                                Icon(Icons.AutoMirrored.Rounded.OpenInNew, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("https://github.com/Kotatsu-Redo/Kotatsu-Redo")
                            }
                        }
                    }

                    // 3. Desktop Fork & Developer Links
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text("Desktop Fork", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                            Text(
                                "An independent community desktop fork with additional Windows desktop features and modifications.",
                                style = MaterialTheme.typography.bodyMedium
                            )
                            Text("GitHub Profile & Repository", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Button(
                                    onClick = { openUrlCrossPlatform("https://github.com/margacis2/Kotatsu-Desktop") }
                                ) {
                                    Icon(Icons.AutoMirrored.Rounded.OpenInNew, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text("GitHub Repository")
                                }
                                FilledTonalButton(
                                    onClick = { openUrlCrossPlatform("https://github.com/margacis2") }
                                ) {
                                    Icon(Icons.AutoMirrored.Rounded.OpenInNew, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text("GitHub Profile (github.com/margacis2)")
                                }
                                OutlinedButton(
                                    onClick = { openUrlCrossPlatform(com.margacis2.kotatsu.companion.core.CompanionReleaseLinks.RELEASES_LATEST_URL) }
                                ) {
                                    Icon(Icons.Rounded.PhoneAndroid, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text("Android APK Releases")
                                }
                                OutlinedButton(
                                    onClick = { openUrlCrossPlatform("https://www.gnu.org/licenses/gpl-3.0.html") }
                                ) {
                                    Icon(Icons.AutoMirrored.Rounded.OpenInNew, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text("GPL-3.0 License")
                                }
                            }
                        }
                    }

                    // 4. Build, Platform & Dependency Acknowledgments
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text("Build, Platform & Open-Source Libraries", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                            Surface(
                                tonalElevation = 2.dp,
                                shape = RoundedCornerShape(10.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text("Application Version: ${AppUpdateChecker.CURRENT_VERSION}", style = MaterialTheme.typography.bodySmall)
                                    Text("Build Version: ${AppUpdateChecker.CURRENT_VERSION}-win", style = MaterialTheme.typography.bodySmall)
                                    Text("Maintainer: margacis2 (github.com/margacis2)", style = MaterialTheme.typography.bodySmall)
                                    Text("Platform: ${System.getProperty("os.name") ?: "Windows"} (${System.getProperty("os.version") ?: ""})", style = MaterialTheme.typography.bodySmall)
                                    Text("Architecture: ${System.getProperty("os.arch") ?: "amd64"}", style = MaterialTheme.typography.bodySmall)
                                    Text("Runtime: Java ${System.getProperty("java.version") ?: "21"}", style = MaterialTheme.typography.bodySmall)
                                    Text("License: GNU General Public License v3.0 (GPL-3.0)", style = MaterialTheme.typography.bodySmall)
                                    Text("Data Directory: $displayDataDir", style = MaterialTheme.typography.bodySmall)
                                }
                            }
                            Text(
                                "Open-Source Ecosystem Acknowledgments: Kotlin (2.5.0), JetBrains Compose Multiplatform & Material3 (1.13.0), kotatsu-parsers-redo, Coil 3 (3.7.0), OkHttp & DoH (5.5.1), ONNX Runtime (1.32.0, optional local runtime), Kotlinx Coroutines (1.11.0) & Serialization (1.13.0), Jsoup (1.24.1), AndroidX Lifecycle (2.11.0), and verified ONNX colorization models.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    LivePcHardwareAndModelsCard(
                        appSettings = appSettings,
                        colorizationService = colorizationService,
                        translationService = translationService,
                        panelModelManager = panelModelManager,
                        enhancementService = enhancementService,
                        compact = false,
                        onSettingsChanged = onSettingsChanged
                    )

                    if (showLicensesDialog) {
                        AlertDialog(
                            onDismissRequest = { showLicensesDialog = false },
                            title = { Text("Licenses & Upstream Attribution") },
                            text = {
                                Column(
                                    modifier = Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Text(
                                        "Kotatsu-Redo (Fork) is licensed under GNU GPL v3.0, building upon Kotatsu-Redo (GPL-3.0) and its parser library kotatsu-parsers-redo (GPL-3.0).",
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                    HorizontalDivider()
                                    val libs = listOf(
                                        "Kotatsu-Redo & kotatsu-parsers-redo" to "GPL-3.0 — Upstream Creators & Contributors",
                                        "Kotlin (2.5.0) & Coroutines / Serialization" to "Apache-2.0 — JetBrains",
                                        "Compose Multiplatform, Material3 & Skiko" to "Apache-2.0 — JetBrains",
                                        "Coil 3 (3.7.0)" to "Apache-2.0 — Coil Contributors",
                                        "OkHttp & OkHttp DoH (5.5.1)" to "Apache-2.0 — Square, Inc.",
                                        "Microsoft ONNX Runtime (1.32.0)" to "MIT — Microsoft Corporation",
                                        "ZXing Core, PDFBox, Commons Compress, WebP ImageIO, XZ" to "Apache-2.0 / Public Domain",
                                        "SQLite-JDBC & junrar" to "Apache-2.0 / Junrar License",
                                        "Jsoup (1.24.1)" to "MIT — Jonathan Hedley",
                                        "Open-Source ONNX Colorization & Panel Models" to "Unlicense (Mini-UNet), MIT (MangaColorV2, ColorUNet-Manga), Apache-2.0 (DDColor, Sana Manga Coloring), CC-BY-NC-SA-4.0 (Manga Light v6 by sharky172), YOLO Panel Detector"
                                    )
                                    libs.forEach { (name, license) ->
                                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                            Text(name, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                                            Text(license, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                    }
                                }
                            },
                            confirmButton = {
                                Button(onClick = { showLicensesDialog = false }) { Text("Close") }
                            }
                        )
                    }

                    manualUpdateRelease?.let { update ->
                        AlertDialog(
                            onDismissRequest = { manualUpdateRelease = null },
                            title = { Text("${update.title} (${update.versionTag})") },
                            text = {
                                Column(modifier = Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState())) {
                                    Text(update.changelog.ifBlank { "Bug fixes and improvements." }, style = MaterialTheme.typography.bodySmall)
                                }
                            },
                            confirmButton = {
                                Button(onClick = {
                                    val targetUrl = AppUpdateChecker.getBestDownloadUrl(update)
                                    openUrlCrossPlatform(targetUrl)
                                    manualUpdateRelease = null
                                }) {
                                    Text("Download")
                                }
                            },

                            dismissButton = {
                                TextButton(onClick = { manualUpdateRelease = null }) { Text("Close") }
                            }
                        )
                    }

                    if (showAboutFeedback) {
                        FeedbackReportDialog(
                            appSettings = appSettings,
                            onDismiss = { showAboutFeedback = false }
                        )
                    }
                }

            }
            (externalUpdateStatus ?: statusMessage)?.let { msg ->
                Text(
                    text = msg,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }
                }
                VerticalScrollbar(
                    adapter = rememberScrollbarAdapter(pageScrollState),
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .fillMaxHeight()
                        .padding(end = 6.dp, top = 8.dp, bottom = 8.dp)
                )
            }
        }
    }

    if (showAiTutorials) {
        DesktopAiTutorialDialog(onDismiss = { showAiTutorials = false })
    }
    if (showFaqDialog) {
        DesktopFaqDialog(onDismiss = { showFaqDialog = false })
    }
 }

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LivePcHardwareAndModelsCard(
    appSettings: AppSettings,
    colorizationService: ColorizationService?,
    translationService: DesktopTranslationService?,
    panelModelManager: PanelModelManager,
    enhancementService: EnhancementService?,
    compact: Boolean = false,
    onOpenDetails: (() -> Unit)? = null,
    onSettingsChanged: ((AppSettings) -> Unit)? = null
) {
    var hw by remember {
        mutableStateOf(DesktopHardwareMonitor.sampleSnapshotBlocking(appSettings.colorizationPreferGpu))
    }
    LaunchedEffect(appSettings.colorizationPreferGpu) {
        hw = DesktopHardwareMonitor.sampleSnapshot(appSettings.colorizationPreferGpu, forceRefresh = false)
        while (isActive) {
            delay(1800)
            hw = DesktopHardwareMonitor.sampleSnapshot(appSettings.colorizationPreferGpu)
        }
    }

    val cpuProgress by animateFloatAsState(
        targetValue = (hw.cpuLoadPercent / 100f).coerceIn(0f, 1f),
        animationSpec = tween(durationMillis = 550, easing = FastOutSlowInEasing),
        label = "pc_cpu_load"
    )
    val ramFrac = if (hw.totalRamMb > 0L) (hw.usedRamMb.toFloat() / hw.totalRamMb.toFloat()).coerceIn(0f, 1f) else 0f
    val ramProgress by animateFloatAsState(
        targetValue = ramFrac,
        animationSpec = tween(durationMillis = 550, easing = FastOutSlowInEasing),
        label = "pc_ram_load"
    )
    val gpuProgress by animateFloatAsState(
        targetValue = if (hw.gpuLoadPercent >= 0) (hw.gpuLoadPercent / 100f).coerceIn(0f, 1f)
        else if (hw.directMlAvailable) 0.15f else 0f,
        animationSpec = tween(durationMillis = 550, easing = FastOutSlowInEasing),
        label = "pc_gpu_load"
    )

    val colorStates = colorizationService?.modelManager?.states?.collectAsState()?.value.orEmpty()
    val translationStates = translationService?.modelManager?.states?.collectAsState()?.value.orEmpty()
    val panelStatuses by panelModelManager.statuses.collectAsState()
    val enhanceStates = enhancementService?.modelManager?.states?.collectAsState()?.value.orEmpty()

    val downloadedColor = colorizationService?.modelManager?.availableModels
        ?.filter { colorStates[it.id] is ModelDownloadState.Ready }
        ?.map { spec ->
            val inUse = spec.id == appSettings.colorizationModelId
            val mb = spec.expectedSizeBytes / (1024.0 * 1024.0)
            Triple(spec.name, "${"%.0f".format(mb)} MB • Color", inUse) to {
                onSettingsChanged?.invoke(appSettings.copy(colorizationModelId = if (inUse) "" else spec.id))
            }
        }.orEmpty()

    val activeTransIds = remember(
        appSettings.translationDetectorModelId,
        appSettings.translationJaOcrModelId,
        appSettings.translationKoOcrModelId,
        appSettings.translationZhOcrModelId,
        appSettings.translationJaMtModelId,
        appSettings.translationKoMtModelId,
        appSettings.translationZhMtModelId,
        appSettings.translationInpaintModelId
    ) {
        setOf(
            appSettings.translationDetectorModelId,
            appSettings.translationJaOcrModelId,
            appSettings.translationKoOcrModelId,
            appSettings.translationZhOcrModelId,
            appSettings.translationJaMtModelId,
            appSettings.translationKoMtModelId,
            appSettings.translationZhMtModelId,
            appSettings.translationInpaintModelId
        )
    }
    val downloadedTrans = translationService?.modelManager?.catalog
        ?.filter { translationStates[it.id] is TranslationModelState.Ready }
        ?.map { spec ->
            val ready = translationStates[spec.id] as? TranslationModelState.Ready
            val mb = (ready?.sizeBytes ?: spec.expectedSizeBytes) / (1024.0 * 1024.0)
            val inUse = spec.id in activeTransIds
            Triple(spec.name, "${"%.1f".format(mb)} MB • Translate", inUse) to {
                onSettingsChanged?.let { cb ->
                    val next = when (spec.purpose) {
                        com.margacis2.kotatsu.companion.core.translation.SharedTranslationPurpose.TEXT_DETECTION ->
                            appSettings.copy(translationDetectorModelId = if (inUse) "" else spec.id)
                        com.margacis2.kotatsu.companion.core.translation.SharedTranslationPurpose.OCR -> when (spec.id) {
                            "ppocr_v5_korean_mobile" -> appSettings.copy(translationKoOcrModelId = if (inUse) "" else spec.id)
                            "ppocr_v5_cjk_server" -> appSettings.copy(translationZhOcrModelId = if (inUse) "" else spec.id)
                            else -> appSettings.copy(translationJaOcrModelId = if (inUse) "" else spec.id)
                        }
                        com.margacis2.kotatsu.companion.core.translation.SharedTranslationPurpose.INPAINTING ->
                            appSettings.copy(translationInpaintModelId = if (inUse) "" else spec.id)
                        com.margacis2.kotatsu.companion.core.translation.SharedTranslationPurpose.TRANSLATION -> when {
                            spec.id.contains("_ko_") -> appSettings.copy(translationKoMtModelId = if (inUse) "" else spec.id)
                            spec.id.contains("_zh_") -> appSettings.copy(translationZhMtModelId = if (inUse) "" else spec.id)
                            else -> appSettings.copy(translationJaMtModelId = if (inUse) "" else spec.id)
                        }
                    }
                    cb(next)
                }
            }
        }.orEmpty()

    val downloadedPanels = buildList {
        PanelModelVariant.entries.forEach { v ->
            val st = panelStatuses[v]
            if (st is ModelDownloadStatus.Installed) {
                val inUse = v.id == appSettings.selectedPanelModel
                add(Triple(v.displayName, "${"%.1f".format(st.actualSizeMb)} MB • Panel", inUse) to {
                    onSettingsChanged?.invoke(appSettings.copy(selectedPanelModel = if (inUse) "" else v.id))
                })
            }
        }
        appSettings.customPanelModels.filter { panelModelManager.isInstalled(it.toSpec()) }.forEach { custom ->
            val inUse = custom.id == appSettings.selectedPanelModel
            add(Triple(custom.displayName, "Custom • Panel", inUse) to {
                onSettingsChanged?.invoke(appSettings.copy(selectedPanelModel = if (inUse) "" else custom.id))
            })
        }
    }

    val downloadedEnhance = enhancementService?.modelManager?.availableModels
        ?.filter { enhanceStates[it.id] is ModelDownloadState.Ready }
        ?.map { spec ->
            val mb = spec.expectedSizeBytes / (1024.0 * 1024.0)
            val inUse = spec.id == appSettings.enhancementModelId && (appSettings.enhancementDescreenEnabled || appSettings.enhancementUpscaleEnabled)
            Triple(spec.name, "${"%.1f".format(mb)} MB • Upscale", inUse) to {
                onSettingsChanged?.invoke(
                    appSettings.copy(
                        enhancementModelId = if (inUse) "" else spec.id,
                        enhancementUpscaleEnabled = !inUse
                    )
                )
            }
        }.orEmpty()

    val allDownloaded = downloadedColor + downloadedTrans + downloadedPanels + downloadedEnhance
    val activeModels = allDownloaded.filter { it.first.third }
    var modelsDropdownExpanded by remember { mutableStateOf(false) }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Rounded.Memory, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    Column {
                        Text(
                            if (compact) "PC Hardware & AI Telemetry (Live)" else "Live PC Hardware Specs & Active AI Models",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            "${hw.osName} (${hw.arch}) • DirectML ${if (hw.directMlAvailable) "Ready" else "CPU Mode"} • ${allDownloaded.size} model(s) installed",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                if (compact && onOpenDetails != null) {
                    FilledTonalButton(onClick = onOpenDetails) {
                        Text("Details")
                    }
                }
            }

            // CPU Bar
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(
                        "CPU: ${hw.cpuName} (${hw.cpuCores} threads)",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        "${hw.cpuLoadPercent}% (App ${hw.processCpuLoadPercent}%)",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                LinearProgressIndicator(
                    progress = { cpuProgress },
                    modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(4.dp))
                )
            }

            // RAM Bar
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(
                        "RAM: ${"%.1f".format(hw.usedRamMb / 1024.0)} / ${"%.1f".format(hw.totalRamMb / 1024.0)} GB • JVM ${hw.jvmUsedMb}/${hw.jvmMaxMb} MB",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        "${(ramFrac * 100).toInt()}%",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                LinearProgressIndicator(
                    progress = { ramProgress },
                    modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(4.dp))
                )
            }

            // GPU Spec & Live Bar
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    val vramLabel = if (hw.gpuVramMb > 0L) " (${"%.1f".format(hw.gpuVramMb / 1024.0)} GB VRAM)" else ""
                    Text(
                        "GPU: ${hw.gpuName}$vramLabel",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    val gpuRight = when {
                        hw.gpuLoadPercent >= 0 && hw.gpuUsedVramMb >= 0L ->
                            "${hw.gpuLoadPercent}% • ${hw.gpuUsedVramMb} MB"
                        hw.gpuLoadPercent >= 0 -> "${hw.gpuLoadPercent}%"
                        hw.directMlAvailable -> "DirectML Ready"
                        else -> "CPU Fallback"
                    }
                    Text(
                        gpuRight,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.tertiary
                    )
                }
                LinearProgressIndicator(
                    progress = { gpuProgress },
                    color = MaterialTheme.colorScheme.tertiary,
                    modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(4.dp))
                )
            }

            if (!compact) {
                HorizontalDivider()
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { modelsDropdownExpanded = !modelsDropdownExpanded }
                        .padding(vertical = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "Active AI Models (${activeModels.size}/${allDownloaded.size})",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        if (modelsDropdownExpanded) "Hide ▲" else "Manage ▾",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                if (activeModels.isEmpty() && !modelsDropdownExpanded) {
                    Text(
                        if (allDownloaded.isEmpty()) "No local ONNX AI models downloaded yet. Download models in Reader AI Tools or AI Studio."
                        else "All downloaded models are paused — click Manage ▾ to activate.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else if (!modelsDropdownExpanded) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        activeModels.forEach { (info, _) ->
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = MaterialTheme.colorScheme.primaryContainer
                            ) {
                                Text(
                                    "${info.first} • ACTIVE",
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer
                                )
                            }
                        }
                    }
                }
                androidx.compose.animation.AnimatedVisibility(visible = modelsDropdownExpanded) {
                    if (allDownloaded.isEmpty()) {
                        Text(
                            "No local ONNX AI models downloaded yet.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            allDownloaded.forEach { (info, onToggle) ->
                                val (name, meta, isActiveModel) = info
                                Surface(
                                    shape = RoundedCornerShape(10.dp),
                                    color = if (isActiveModel) {
                                        MaterialTheme.colorScheme.primaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.surfaceContainerHigh
                                    },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(10.dp))
                                        .then(if (onSettingsChanged != null) Modifier.clickable { onToggle() } else Modifier)
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                name,
                                                style = MaterialTheme.typography.labelMedium,
                                                fontWeight = FontWeight.SemiBold,
                                                color = if (isActiveModel) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface
                                            )
                                            Text(
                                                meta,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                        Text(
                                            if (isActiveModel) "ACTIVE" else "OFF",
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = FontWeight.Bold,
                                            color = if (isActiveModel) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            } else if (activeModels.isNotEmpty()) {
                Text(
                    "Active AI Models: ${activeModels.joinToString(" • ") { it.first.first }}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }

            if (!compact) {
                val uCaps = remember(hw, appSettings.colorizationPreferGpu) {
                    DesktopHardwareMonitor.toUniversalCapabilities(appSettings.colorizationPreferGpu, hw)
                }
                val uPlan = remember(uCaps, appSettings.capabilityProfileOverride, appSettings.colorizationPreferGpu, appSettings.colorizationLongSide) {
                    com.margacis2.kotatsu.companion.core.AdaptivePerformanceEngine.buildExecutionPlan(
                        caps = uCaps,
                        profileOverride = appSettings.capabilityProfileOverride,
                        preferGpuAcceleration = appSettings.colorizationPreferGpu,
                        requestedColorLongSide = appSettings.colorizationLongSide
                    )
                }
                val unsafeBackends = remember(hw) {
                    com.margacis2.kotatsu.companion.core.BackendFailureTracker.listMarkedUnsafe()
                }
                var deskBenchmarkOutput by remember { mutableStateOf<String?>(null) }
                var deskBenchmarkBusy by remember { mutableStateOf(false) }
                val deskScope = rememberCoroutineScope()

                HorizontalDivider()
                Text(
                    "Adaptive Profile: ${uPlan.effectiveProfile.label} (Detected: ${uPlan.detectedProfile.label}) • Backends: ${uCaps.detectedBackends().joinToString { it.name }}",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary
                )
                Text(
                    "Display: ${hw.screenWidthPx}x${hw.screenHeightPx}@${hw.refreshRateHz.toInt()}Hz • Storage: ${hw.availableStorageMb / 1024} GB free • CUDA=${if (hw.cudaAvailable) "Driver Ready" else "No"} • DirectML=${if (hw.directMlAvailable) "Ready" else "No"} • Vulkan=${if (hw.vulkanAvailable) "Yes" else "No"} • OpenCL=${if (hw.openClAvailable) "Yes" else "No"}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    "Plan: Decode<=${uPlan.maxImageDecodeLongSidePx}px • MemCache=${uPlan.imageMemoryCacheMb}MB • DiskCache=${uPlan.imageDiskCacheMb}MB • Batch=${uPlan.aiBatchSize} • Jobs=${uPlan.maxConcurrentAiJobs} • AI=${uPlan.aiColorLongSide}px/${uPlan.aiThreads}T",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (onSettingsChanged != null) {
                    val profOpts = listOf("AUTO") + com.margacis2.kotatsu.companion.core.CapabilityProfile.entries.map { it.name }
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        profOpts.forEach { opt ->
                            val lbl = if (opt == "AUTO") "Auto (${uPlan.detectedProfile.label})"
                            else com.margacis2.kotatsu.companion.core.CapabilityProfile.valueOf(opt).label
                            FilterChip(
                                selected = appSettings.capabilityProfileOverride.equals(opt, ignoreCase = true),
                                onClick = { onSettingsChanged(appSettings.copy(capabilityProfileOverride = opt)) },
                                label = { Text(lbl) }
                            )
                        }
                    }
                }
                if (uPlan.adaptationReasons.isNotEmpty() || unsafeBackends.isNotEmpty()) {
                    Text(
                        (uPlan.adaptationReasons + if (unsafeBackends.isNotEmpty()) listOf("Bypassed failed backends: ${unsafeBackends.size}") else emptyList()).joinToString(" • "),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.tertiary
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        enabled = !deskBenchmarkBusy,
                        onClick = {
                            deskScope.launch {
                                deskBenchmarkBusy = true
                                deskBenchmarkOutput = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                                    val startHeap = com.margacis2.kotatsu.companion.core.PerformanceBenchmarkRunner.currentUsedHeapMb()
                                    val (jpgBytes, encodeMs) = com.margacis2.kotatsu.companion.core.PerformanceBenchmarkRunner.measureTimed {
                                        val img = java.awt.image.BufferedImage(1280, 1800, java.awt.image.BufferedImage.TYPE_INT_RGB)
                                        val g = img.createGraphics()
                                        g.color = java.awt.Color(240, 240, 240); g.fillRect(0, 0, 1280, 1800)
                                        g.color = java.awt.Color(20, 40, 90); g.fillRect(60, 60, 400, 600)
                                        g.dispose()
                                        val baos = java.io.ByteArrayOutputStream()
                                        javax.imageio.ImageIO.write(img, "jpg", baos)
                                        baos.toByteArray()
                                    }
                                    val (_, decodeMs) = com.margacis2.kotatsu.companion.core.PerformanceBenchmarkRunner.measureTimed {
                                        javax.imageio.ImageIO.read(java.io.ByteArrayInputStream(jpgBytes))
                                    }
                                    val peakHeap = com.margacis2.kotatsu.companion.core.PerformanceBenchmarkRunner.currentUsedHeapMb()
                                    val colorEval = com.margacis2.kotatsu.companion.core.AdaptivePerformanceEngine.evaluateColorModelCompatibility(
                                        com.margacis2.kotatsu.companion.core.colorization.SharedColorizationCatalog.getSpec(appSettings.colorizationModelId),
                                        uCaps,
                                        uPlan
                                    )
                                    "Measured (1280x1800) • Decode=${"%.1f".format(decodeMs)}ms • Encode=${"%.1f".format(encodeMs)}ms • Heap=${startHeap}->${peakHeap}MB • Backend=${colorEval.recommendedBackend.label} (${colorEval.modelName})"
                                }
                                deskBenchmarkBusy = false
                            }
                        }
                    ) {
                        Text(if (deskBenchmarkBusy) "Running Benchmark..." else "Run Benchmark")
                    }
                    if (unsafeBackends.isNotEmpty()) {
                        OutlinedButton(onClick = { com.margacis2.kotatsu.companion.core.BackendFailureTracker.reset() }) {
                            Text("Reset Failed Backends")
                        }
                    }
                }
                if (!deskBenchmarkOutput.isNullOrBlank()) {
                    Text(
                        deskBenchmarkOutput!!,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
        }
    }
}
