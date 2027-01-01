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


internal enum class AppTab(val title: String) {
    HOME("Home"),
    BROWSE("Browse"),
    SOURCES("Sources"),
    FAVORITES("Library"),
    CATEGORIES("Categories"),
    UPDATES("Updates"),
    DOWNLOADS("Downloads"),
    HISTORY("History"),
    BOOKMARKS("Bookmarks"),
    TRACKERS("Trackers"),
    COMPANION("Devices"),
    STATISTICS("Statistics"),
    SETTINGS("Settings")
}


internal enum class ReaderMode(val label: String) {
    WEBTOON("Webtoon Scroll"),
    SINGLE("Single Page"),
    DOUBLE("Two-Page Spread"),
    HORIZONTAL_STRIP("Horizontal Strip")
}


internal enum class ReaderBackgroundOption(val label: String, val color: Color) {
    DARK_GRAY("Dark Gray", Color(0xFF0E0E0E)),
    PURE_BLACK("Pure Black", Color(0xFF000000)),
    SEPIA("Sepia Paper", Color(0xFFF4ECD8)),
    WHITE("Light White", Color(0xFFFFFFFF)),
    SMART("Smart Auto (Page Edge)", Color(0xFF14161A))
}


internal enum class ReaderFitMode(val label: String, val contentScale: ContentScale) {
    FIT_SCREEN("Fit Screen", ContentScale.Fit),
    FIT_WIDTH("Fit Width", ContentScale.FillWidth),
    FIT_HEIGHT("Fit Height", ContentScale.FillHeight),
    ORIGINAL("Original Size", ContentScale.None)
}


internal enum class PageTransitionStyle(val label: String) {
    NONE("None"),
    SLIDE("Slide"),
    FADE("Fade"),
    CURL_DEPTH("Page Depth")
}


enum class SettingsSubScreen(
    val title: String,
    val subtitle: String,
    val icon: androidx.compose.ui.graphics.vector.ImageVector
) {
    APPEARANCE("Appearance & General", "Dark theme, incognito mode, language, and content filters", Icons.Rounded.Palette),
    READER("Reader & Display", "Reading mode, RTL direction, page fit, background, and HUD", Icons.Rounded.AutoStories),
    TRACKERS("Tracking & Sync", "Kotatsu Sync (Android), AniList, and MangaBaka", Icons.Rounded.Sync),
    SOURCES("Sources & Parsers", "Manage sources, browse catalog, enable all, and auto-updates", Icons.Rounded.Extension),
    UPDATES("Updates & Notifications", "Auto-update schedule, Windows alerts, and manual check", Icons.Rounded.Notifications),
    DOWNLOADS("Downloads & Storage", "Offline folder location, image cache size, and storage cleanup", Icons.Rounded.Folder),
    PERFORMANCE("Performance & Search", "Performance profiles, page preloading, and global search scope", Icons.Rounded.Speed),
    SHORTCUTS("Keyboard Shortcuts", "Customize reader and navigation hotkeys", Icons.Rounded.Keyboard),
    NETWORK("Network & Proxy", "HTTP/SOCKS proxy, DNS-over-HTTPS, and image optimization proxy", Icons.Rounded.VpnLock),
    BACKUP("Backup & Data", "Export or restore desktop/Android backups and clear history", Icons.Rounded.Backup),
    ABOUT("About Kotatsu-Redo (Fork)", "Version info, upstream credits, licenses, and repository", Icons.Rounded.Info),
}
