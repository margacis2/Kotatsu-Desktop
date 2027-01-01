package com.margacis2.kotatsu

import androidx.compose.ui.window.Tray
import androidx.compose.ui.graphics.asComposeImageBitmap
import org.koitharu.kotatsu.parsers.model.ContentRating
import coil3.disk.DiskCache
import coil3.memory.MemoryCache
import okio.Path.Companion.toOkioPath
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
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


@OptIn(DirectParsersAccess::class)
@Composable
internal fun ChapterDetailsDialog(
    manga: Manga,
    chapter: MangaChapter,
    source: MangaParserSource,
    chapterIndex: Int,
    totalChapters: Int,
    currentPage: Int,
    totalPages: Int,
    isOffline: Boolean,
    onDismiss: () -> Unit
) {
    val formattedDate = remember(chapter.uploadDate) {
        if (chapter.uploadDate > 0L) {
            java.time.Instant.ofEpochMilli(chapter.uploadDate)
                .atZone(java.time.ZoneId.systemDefault())
                .toLocalDate()
                .format(java.time.format.DateTimeFormatter.ofPattern("dd MMM yyyy"))
        } else {
            "Unknown"
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(Icons.Rounded.Info, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Text("Chapter Details", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = manga.title,
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )

                Surface(
                    tonalElevation = 2.dp,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        ChapterDetailRow("Chapter Title", chapter.title ?: "Chapter ${chapter.number}")
                        ChapterDetailRow(
                            "Chapter Number",
                            if (chapter.number > 0f) chapter.number.toString().removeSuffix(".0") else "N/A"
                        )
                        if (chapter.volume > 0) {
                            ChapterDetailRow("Volume", "Vol. ${chapter.volume}")
                        }
                        ChapterDetailRow("Position in List", "${chapterIndex + 1} of $totalChapters")
                        ChapterDetailRow("Reading Progress", "Page $currentPage of $totalPages")
                        ChapterDetailRow("Source", source.title)
                        ChapterDetailRow("Scanlator / Group", chapter.scanlator?.takeIf { it.isNotBlank() } ?: "Unknown")
                        chapter.branch?.takeIf { it.isNotBlank() }?.let { branchName ->
                            ChapterDetailRow("Branch / Language", branchName)
                        }
                        ChapterDetailRow("Upload Date", formattedDate)
                        ChapterDetailRow(
                            "Playback Mode",
                            if (isOffline) "Offline (Downloaded on Disk)" else "Online Streaming"
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = onDismiss) {
                Text("Close")
            }
        }
    )
}


@Composable
internal fun ChapterDetailRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.secondary
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(start = 12.dp)
        )
    }
}


@Composable
internal fun ReaderOptionsSheetDialog(
    readerMode: ReaderMode,
    isRightToLeft: Boolean,
    webtoonWidthPercent: Float,
    autoScrollEnabled: Boolean,
    autoPlayPaused: Boolean = false,
    autoScrollSpeed: Float,
    autoSwipeIntervalSec: Float = 6.0f,
    autoBoundaryDelaySec: Float = 3.0f,
    autoNextChapter: Boolean = false,
    autoResumeOnFocus: Boolean = false,
    spreadStandaloneCover: Boolean = true,
    splitWidePages: Boolean = false,
    autoCropBorders: Boolean = false,
    magnifyingGlassEnabled: Boolean = false,
    onSelectMode: (ReaderMode, Boolean) -> Unit,
    onWebtoonWidthChange: (Float) -> Unit,
    onToggleAutoScroll: () -> Unit,
    onToggleAutoPause: () -> Unit = {},
    onAutoScrollSpeedChange: (Float) -> Unit,
    onAutoSwipeIntervalChange: (Float) -> Unit = {},
    onAutoBoundaryDelayChange: (Float) -> Unit = {},
    onToggleAutoNextChapter: () -> Unit = {},
    onToggleAutoResumeOnFocus: () -> Unit = {},
    onToggleSpreadStandaloneCover: () -> Unit = {},
    onToggleSplitWidePages: () -> Unit = {},
    onToggleAutoCropBorders: () -> Unit = {},
    onToggleMagnifyingGlass: () -> Unit = {},
    onSaveCurrentPage: () -> Unit,
    onOpenChapterDetails: () -> Unit,
    onOpenColorCorrection: () -> Unit,
    onOpenAppSettings: () -> Unit,
    onDismiss: () -> Unit
)
 {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text("Reader Options", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        },
        text = {
            Column(
                modifier = Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text("Read mode", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.secondary)

                // Segmented 4-button selector matching Screenshot 1!
                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    val options = listOf(
                        Triple("Standard", ReaderMode.SINGLE, false),
                        Triple("Right-to-left", ReaderMode.SINGLE, true),
                        Triple("Spread", ReaderMode.DOUBLE, isRightToLeft),
                        Triple("Webtoon", ReaderMode.WEBTOON, false)
                    )
                    options.forEachIndexed { index, (label, mode, rtl) ->
                        val isSelected = when (index) {
                            0 -> readerMode == ReaderMode.SINGLE && !isRightToLeft
                            1 -> readerMode == ReaderMode.SINGLE && isRightToLeft
                            2 -> readerMode == ReaderMode.DOUBLE
                            else -> readerMode == ReaderMode.WEBTOON
                        }
                        SegmentedButton(
                            selected = isSelected,
                            onClick = { onSelectMode(mode, rtl) },
                            shape = SegmentedButtonDefaults.itemShape(index = index, count = options.size),
                            label = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                        )
                    }
                }

                // Minimize / Resize Webtoon Reading Pages width slider
                if (readerMode == ReaderMode.WEBTOON) {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text("Webtoon Page Size (Minimize / Zoom)", style = MaterialTheme.typography.bodyMedium)
                            Text(
                                text = "${(webtoonWidthPercent * 100).toInt()}%",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                        Slider(
                            value = webtoonWidthPercent,
                            onValueChange = onWebtoonWidthChange,
                            valueRange = 0.20f..1.0f
                        )
                    }
                }

                HorizontalDivider()

                // Action rows matching Screenshot 1
                Surface(
                    onClick = {
                        onSaveCurrentPage()
                        onDismiss()
                    },
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(10.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Rounded.SaveAlt, contentDescription = null)
                        Text("Save page", style = MaterialTheme.typography.bodyLarge)
                    }
                }

                val isContinuousMode = readerMode == ReaderMode.WEBTOON || readerMode == ReaderMode.HORIZONTAL_STRIP
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onToggleAutoScroll() }
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Rounded.SlowMotionVideo, contentDescription = null)
                        Column {
                            Text(
                                if (isContinuousMode) "Auto-Scroll (Continuous)" else "Auto-Swipe (Timed Pages)",
                                style = MaterialTheme.typography.bodyLarge
                            )
                            Text(
                                when {
                                    autoScrollEnabled && autoPlayPaused -> "Paused"
                                    autoScrollEnabled -> "Active"
                                    else -> "Off"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (autoScrollEnabled) {
                            OutlinedButton(onClick = onToggleAutoPause, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)) {
                                Text(if (autoPlayPaused) "Resume" else "Pause", style = MaterialTheme.typography.labelSmall)
                            }
                        }
                        Switch(checked = autoScrollEnabled, onCheckedChange = { onToggleAutoScroll() })
                    }
                }

                Column(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    if (isContinuousMode) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("Auto-scroll speed", style = MaterialTheme.typography.bodyMedium)
                            Text(
                                text = com.margacis2.kotatsu.companion.core.ReaderAutomationHelper.formatSpeedMultiplier(autoScrollSpeed),
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                        Slider(
                            value = autoScrollSpeed,
                            onValueChange = onAutoScrollSpeedChange,
                            valueRange = 1.0f..14.0f
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf(
                                1.75f to "0.5x",
                                3.5f to "1.0x",
                                5.25f to "1.5x",
                                7.0f to "2.0x"
                            ).forEach { (speedVal, label) ->
                                FilterChip(
                                    selected = kotlin.math.abs(autoScrollSpeed - speedVal) < 0.25f,
                                    onClick = { onAutoScrollSpeedChange(speedVal) },
                                    label = { Text(label, style = MaterialTheme.typography.labelSmall) }
                                )
                            }
                        }
                    } else {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("Page transition interval", style = MaterialTheme.typography.bodyMedium)
                            Text(
                                text = "${autoSwipeIntervalSec.toInt()}s / page",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                        Slider(
                            value = autoSwipeIntervalSec,
                            onValueChange = onAutoSwipeIntervalChange,
                            valueRange = 2f..30f
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf(3f to "3s", 6f to "6s", 10f to "10s", 15f to "15s").forEach { (sec, label) ->
                                FilterChip(
                                    selected = kotlin.math.abs(autoSwipeIntervalSec - sec) < 0.8f,
                                    onClick = { onAutoSwipeIntervalChange(sec) },
                                    label = { Text(label, style = MaterialTheme.typography.labelSmall) }
                                )
                            }
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("End-of-chapter delay", style = MaterialTheme.typography.bodyMedium)
                        Text("${autoBoundaryDelaySec.toInt()}s", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                    }
                    Slider(
                        value = autoBoundaryDelaySec,
                        onValueChange = onAutoBoundaryDelayChange,
                        valueRange = 1f..10f
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth().clickable { onToggleAutoNextChapter() },
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Auto-advance to next chapter", style = MaterialTheme.typography.bodySmall)
                        Switch(checked = autoNextChapter, onCheckedChange = { onToggleAutoNextChapter() })
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth().clickable { onToggleAutoResumeOnFocus() },
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Resume automatically on window focus", style = MaterialTheme.typography.bodySmall)
                        Switch(checked = autoResumeOnFocus, onCheckedChange = { onToggleAutoResumeOnFocus() })
                    }
                }

                if (readerMode == ReaderMode.DOUBLE) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onToggleSpreadStandaloneCover() }
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Standalone Cover Page", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                            Text("Show page 1 alone so spreads align", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.secondary)
                        }
                        Switch(checked = spreadStandaloneCover, onCheckedChange = { onToggleSpreadStandaloneCover() })
                    }
                }

                if (readerMode == ReaderMode.SINGLE) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onToggleSplitWidePages() }
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Split Wide Landscape Spreads", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                            Text("Read wide 2-page images one half at a time", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.secondary)
                        }
                        Switch(checked = splitWidePages, onCheckedChange = { onToggleSplitWidePages() })
                    }
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onToggleAutoCropBorders() }
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Auto-Crop Scanner Borders", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                        Text("Trim outer solid white/black scan margins", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.secondary)
                    }
                    Switch(checked = autoCropBorders, onCheckedChange = { onToggleAutoCropBorders() })
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onToggleMagnifyingGlass() }
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Magnifying Glass Loupe (M)", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                        Text("Show cursor zoom lens over manga details", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.secondary)
                    }
                    Switch(checked = magnifyingGlassEnabled, onCheckedChange = { onToggleMagnifyingGlass() })
                }

                Surface(
                    onClick = {
                        onDismiss()
                        onOpenColorCorrection()
                    },
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(10.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Rounded.Palette, contentDescription = null)
                        Text("Color correction", style = MaterialTheme.typography.bodyLarge)
                    }
                }

                Surface(
                    onClick = {
                        onDismiss()
                        onOpenChapterDetails()
                    },
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(10.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Rounded.Info, contentDescription = null)
                        Text("Chapter details", style = MaterialTheme.typography.bodyLarge)
                    }
                }


                Surface(
                    onClick = {
                        onDismiss()
                        onOpenAppSettings()
                    },
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(10.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Rounded.Settings, contentDescription = null)
                        Text("Settings", style = MaterialTheme.typography.bodyLarge)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Done") }
        }
    )
}


@Composable
internal fun ColorCorrectionDialog(
    appSettings: AppSettings,
    onSettingsChanged: (AppSettings) -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Color correction", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Button(onClick = onDismiss) { Text("Done") }
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Invert colors", style = MaterialTheme.typography.bodyLarge)
                    Switch(
                        checked = appSettings.readerInvertColors,
                        onCheckedChange = { onSettingsChanged(appSettings.copy(readerInvertColors = it)) }
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Grayscale", style = MaterialTheme.typography.bodyLarge)
                    Switch(
                        checked = appSettings.readerGrayscale,
                        onCheckedChange = { onSettingsChanged(appSettings.copy(readerGrayscale = it)) }
                    )
                }

                Column {
                    Text("Brightness (${(appSettings.readerBrightness * 100).toInt()}%)", style = MaterialTheme.typography.bodyMedium)
                    Slider(
                        value = appSettings.readerBrightness,
                        onValueChange = { onSettingsChanged(appSettings.copy(readerBrightness = it)) },
                        valueRange = -0.5f..0.5f
                    )
                }

                Column {
                    Text("Contrast (${(appSettings.readerContrast * 100).toInt()}%)", style = MaterialTheme.typography.bodyMedium)
                    Slider(
                        value = appSettings.readerContrast,
                        onValueChange = { onSettingsChanged(appSettings.copy(readerContrast = it)) },
                        valueRange = 0.5f..2.0f
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Yellowish background (blue filter)", style = MaterialTheme.typography.bodyLarge)
                    Switch(
                        checked = appSettings.readerBlueFilter,
                        onCheckedChange = { onSettingsChanged(appSettings.copy(readerBlueFilter = it)) }
                    )
                }
            }
        },
        confirmButton = {
            OutlinedButton(
                onClick = {
                    onSettingsChanged(
                        appSettings.copy(
                            readerInvertColors = false,
                            readerGrayscale = false,
                            readerBrightness = 0f,
                            readerContrast = 1f,
                            readerBlueFilter = false
                        )
                    )
                }
            ) {
                Text("Reset")
            }
        }
    )
}
