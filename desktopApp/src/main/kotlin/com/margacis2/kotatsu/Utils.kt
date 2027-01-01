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


internal fun extractChapterNumber(number: Float, title: String?): Float {
    if (number > 0f) return number
    if (title != null) {
        val match = Regex("(\\d+(?:\\.\\d+)?)").find(title)
        if (match != null) {
            return match.groupValues[1].toFloatOrNull() ?: 0f
        }
    }
    return 0f
}


internal fun getEffectiveReadChapterIds(
    orderedFromFirstToLast: List<Pair<Long, Float>>, // (chapterId, chapterNumber)
    explicitReadIds: Set<Long>,
    lastChapterId: Long?
): Set<Long> {
    if (orderedFromFirstToLast.isEmpty()) return explicitReadIds
    if (lastChapterId == null) return explicitReadIds

    val reachedIndex = orderedFromFirstToLast.indexOfFirst { it.first == lastChapterId }
    if (reachedIndex < 0) return explicitReadIds

    val impliedIds = orderedFromFirstToLast.take(reachedIndex + 1).map { it.first }
    return explicitReadIds + impliedIds
}


internal fun computeSeriesProgress(
    chaptersIdAndNum: List<Pair<Long, Float>>,
    explicitReadIds: Set<Long>,
    lastChapterId: Long?
): Triple<Set<Long>, Int, Float> {
    if (chaptersIdAndNum.isEmpty()) return Triple(explicitReadIds, 0, 0f)
    val oldestToNewest = if (
        chaptersIdAndNum.size >= 2 &&
        chaptersIdAndNum.first().second > chaptersIdAndNum.last().second
    ) {
        chaptersIdAndNum.asReversed()
    } else {
        chaptersIdAndNum
    }
    val effectiveIds = getEffectiveReadChapterIds(oldestToNewest, explicitReadIds, lastChapterId)
    val count = chaptersIdAndNum.count { it.first in effectiveIds }
    val fraction = (count.toFloat() / chaptersIdAndNum.size.toFloat()).coerceIn(0f, 1f)
    return Triple(effectiveIds, count, fraction)
}


internal fun pickBackupFile(isSave: Boolean, titleOverride: String? = null): File? {
    val dialog = FileDialog(
        null as Frame?,
        titleOverride ?: if (isSave) "Export Kotatsu Backup (.json)" else "Import Backup (.json or .bk.zip)",
        if (isSave) FileDialog.SAVE else FileDialog.LOAD
    )
    if (isSave) {
        dialog.file = "kotatsu_backup_${LocalDate.now()}.json"
    }
    dialog.isVisible = true
    val dir = dialog.directory ?: return null
    val file = dialog.file ?: return null
    return File(dir, file)
}


internal fun cleanHtmlDescription(raw: String?): String {
    if (raw.isNullOrBlank()) return ""
    return raw.replace(Regex("(?i)<br\\s*/?>"), "\n").replace(Regex("(?i)</p>"), "\n\n").replace(Regex("<[^>]*>"), "")
        .replace("&quot;", "\"").replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").replace("&#39;", "'")
        .replace("&nbsp;", " ").replace(Regex("\n{3,}"), "\n\n").trim()
}


internal fun formatHistoryDateHeader(timestampMillis: Long): String {
    val zone = java.time.ZoneId.systemDefault()
    val date = java.time.Instant.ofEpochMilli(timestampMillis).atZone(zone).toLocalDate()
    val today = java.time.LocalDate.now(zone)
    return when (date) {
        today -> "Today"
        today.minusDays(1) -> "Yesterday"
        else -> date.format(java.time.format.DateTimeFormatter.ofPattern("d MMMM"))
    }
}


internal fun openUrlCrossPlatform(url: String) {
    runCatching {
        val uri = java.net.URI(url.trim())
        val scheme = uri.scheme?.lowercase().orEmpty()
        if ((scheme != "http" && scheme != "https") || uri.host.isNullOrBlank()) {
            return
        }
        if (java.awt.Desktop.isDesktopSupported() &&
            java.awt.Desktop.getDesktop().isSupported(java.awt.Desktop.Action.BROWSE)
        ) {
            java.awt.Desktop.getDesktop().browse(uri)
        } else {
            val safeUrl = uri.toASCIIString()
            val os = System.getProperty("os.name").lowercase()
            val cmd = when {
                os.contains("mac") -> listOf("open", safeUrl)
                os.contains("win") -> listOf("rundll32", "url.dll,FileProtocolHandler", safeUrl)
                else -> listOf("xdg-open", safeUrl)
            }
            ProcessBuilder(cmd).start()
        }
    }
}


internal fun openFolderCrossPlatform(dir: File) {
    runCatching {
        dir.mkdirs()
        if (java.awt.Desktop.isDesktopSupported() &&
            java.awt.Desktop.getDesktop().isSupported(java.awt.Desktop.Action.OPEN)
        ) {
            java.awt.Desktop.getDesktop().open(dir)
        } else {
            val os = System.getProperty("os.name").lowercase()
            val cmd = when {
                os.contains("mac") -> listOf("open", dir.absolutePath)
                os.contains("win") -> listOf("explorer", dir.absolutePath)
                else -> listOf("xdg-open", dir.absolutePath)
            }
            ProcessBuilder(cmd).start()
        }
    }
}


@Composable
internal fun rememberVisibleScrollbarStyle(): androidx.compose.foundation.ScrollbarStyle {
    val unhover = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f)
    val hover = MaterialTheme.colorScheme.primary.copy(alpha = 0.90f)
    return remember(unhover, hover) {
        androidx.compose.foundation.ScrollbarStyle(
            minimalHeight = 24.dp,
            thickness = 8.dp,
            shape = RoundedCornerShape(4.dp),
            hoverDurationMillis = 300,
            unhoverColor = unhover,
            hoverColor = hover
        )
    }
}


fun Modifier.horizontalMouseWheelScroll(
    scrollState: androidx.compose.foundation.lazy.LazyListState
): Modifier = composed {
    val scope = rememberCoroutineScope()
    this.pointerInput(scrollState) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent()
                if (event.type == PointerEventType.Scroll) {
                    val delta = event.changes.firstOrNull()?.scrollDelta ?: Offset.Zero
                    val move = if (kotlin.math.abs(delta.x) > kotlin.math.abs(delta.y)) delta.x else delta.y
                    if (move != 0f) {
                        scope.launch {
                            scrollState.scrollBy(move * 65f)
                        }
                        event.changes.forEach { it.consume() }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
fun Modifier.smoothScroll(
    state: androidx.compose.foundation.gestures.ScrollableState,
    appSettings: AppSettings
): Modifier {
    if (!appSettings.smoothScrollEnabled) return this

    val stepPx = appSettings.smoothScrollStepPx.coerceIn(50f, 320f)
    val stiffness = appSettings.smoothScrollStiffness.coerceIn(100f, 700f)

    return composed {
        val scope = rememberCoroutineScope()
        val animatedOffset = remember { androidx.compose.animation.core.Animatable(0f) }

        LaunchedEffect(state.isScrollInProgress) {
            if (!state.isScrollInProgress && animatedOffset.isRunning) {
                animatedOffset.stop()
            }
        }

        this.onPointerEvent(
            eventType = PointerEventType.Scroll,
            pass = androidx.compose.ui.input.pointer.PointerEventPass.Initial
        ) { event ->
            val deltaY = event.changes.firstOrNull()?.scrollDelta?.y ?: 0f
            if (deltaY != 0f) {
                event.changes.forEach { it.consume() }
                scope.launch {
                    val startValue = animatedOffset.value
                    val targetValue = startValue + (deltaY * stepPx)
                    var lastApplied = startValue

                    animatedOffset.animateTo(
                        targetValue = targetValue,
                        animationSpec = androidx.compose.animation.core.spring(
                            dampingRatio = androidx.compose.animation.core.Spring.DampingRatioNoBouncy,
                            stiffness = stiffness
                        )
                    ) {
                        val delta = value - lastApplied
                        lastApplied = value
                        state.dispatchRawDelta(delta)
                    }
                }
            }
        }
    }
}
