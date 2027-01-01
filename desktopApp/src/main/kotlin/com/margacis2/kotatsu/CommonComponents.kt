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


@Composable
fun MangaCoverWithBadge(
    coverUrl: String?,
    title: String,
    refererUrl: String = "",
    newChaptersCount: Int = 0,
    isDownloaded: Boolean = false,
    progressFraction: Float? = null,
    showSnowCap: Boolean = false,
    modifier: Modifier = Modifier
) {
    val platformContext = LocalPlatformContext.current
    val effectiveCoverUrl = remember(coverUrl) {
        val raw = coverUrl?.trim().orEmpty()
        if (raw.startsWith("http", ignoreCase = true) && raw.substringBefore('?').endsWith(".avif", ignoreCase = true)) {
            val encoded = java.net.URLEncoder.encode(raw, "UTF-8")
            "https://wsrv.nl"
        } else {
            coverUrl
        }
    }
    val coverRequest = remember(effectiveCoverUrl, refererUrl) {
        val candidate = if (refererUrl.startsWith("http", ignoreCase = true)) refererUrl else effectiveCoverUrl.orEmpty()
        val origin = runCatching {
            val uri = java.net.URI(candidate)
            if (!uri.scheme.isNullOrBlank() && !uri.host.isNullOrBlank()) "${uri.scheme}://${uri.host}/" else null
        }.getOrNull()
        val builder = ImageRequest.Builder(platformContext).data(effectiveCoverUrl)
        if (origin != null) {
            builder.httpHeaders(NetworkHeaders.Builder().set("Referer", origin).build())
        }
        builder.build()
    }

    Box(modifier = modifier) {
        AsyncImage(
            model = coverRequest,
            contentDescription = title,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize()
        )

        CoverSnowCapOverlay(
            enabled = showSnowCap,
            seed = title.hashCode(),
            modifier = Modifier.align(Alignment.TopCenter)
        )

        // Top-Left: Offline / Downloaded Save Icon Badge
        if (isDownloaded) {
            Surface(
                color = MaterialTheme.colorScheme.tertiaryContainer,
                contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                shape = RoundedCornerShape(bottomEnd = 10.dp),
                shadowElevation = 4.dp,
                modifier = Modifier.align(Alignment.TopStart)
            ) {
                Icon(
                    imageVector = Icons.Rounded.DownloadDone,
                    contentDescription = "Downloaded for offline reading",
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 4.dp).size(15.dp)
                )
            }
        }

        // Top-Right: New Chapters Badge or Reading Progress Badge
        if (newChaptersCount > 0) {
            Surface(
                color = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
                shape = RoundedCornerShape(bottomStart = 10.dp),
                shadowElevation = 4.dp,
                modifier = Modifier.align(Alignment.TopEnd)
            ) {
                Text(
                    text = if (newChaptersCount > 99) "99+" else "+$newChaptersCount",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.ExtraBold,
                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
                )
            }
        } else if (progressFraction != null) {
            CoverProgressBadge(
                progressFraction = progressFraction,
                modifier = Modifier.align(Alignment.TopEnd).padding(5.dp)
            )
        }
    }
}


@Composable
internal fun CoverProgressBadge(
    progressFraction: Float, modifier: Modifier = Modifier
) {
    val percent = (progressFraction.coerceIn(0f, 1f) * 100).toInt()
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer,
        shape = RoundedCornerShape(50),
        shadowElevation = 2.dp,
        modifier = modifier
    ) {
        Box(
            contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp)
        ) {
            Text(
                text = if (percent >= 100) "✓" else "$percent%",
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSecondaryContainer
            )
        }
    }
}


@OptIn(DirectParsersAccess::class)
@Composable
fun SourceSelectorDropdown(
    sources: List<MangaParserSource>, lockedSource: MangaParserSource?, onSourceSelected: (MangaParserSource?) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    var filterText by remember { mutableStateOf("") }
    val filteredSources = remember(sources, filterText) {
        if (filterText.isBlank()) {
            sources.take(50)
        } else {
            sources.filter {
                it.name.contains(filterText, ignoreCase = true) || it.title.contains(filterText, ignoreCase = true)
            }.take(50)
        }
    }
    Box {
        OutlinedButton(
            onClick = {
                filterText = ""
                expanded = true
            }, modifier = Modifier.height(44.dp)
        ) {
            val label = lockedSource?.title ?: "All Sources"
            Text(
                text = "Source: $label ▼", maxLines = 1, overflow = TextOverflow.Ellipsis
            )
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            modifier = Modifier.width(280.dp).heightIn(max = 420.dp)
        ) {
            OutlinedTextField(
                value = filterText,
                onValueChange = { filterText = it },
                placeholder = { Text("Filter sources (${sources.size})...") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp)
            )
            DropdownMenuItem(text = {
                Column {
                    Text(
                        text = "All Sources (Global Search)",
                        fontWeight = if (lockedSource == null) FontWeight.Bold else FontWeight.Normal,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        text = "Searches multiple sources in parallel",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.secondary
                    )
                }
            }, onClick = {
                onSourceSelected(null)
                expanded = false
            })
            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
            filteredSources.forEach { source ->
                DropdownMenuItem(text = {
                    Column {
                        Text(
                            text = source.title,
                            fontWeight = if (source == lockedSource) FontWeight.Bold else FontWeight.Normal
                        )
                        Text(
                            text = "${source.locale.ifBlank { "MULTI" }.uppercase()} • ${source.contentType.name}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.secondary
                        )
                    }
                }, onClick = {
                    onSourceSelected(source)
                    expanded = false
                })
            }
        }
    }
}


@Composable
fun MangaCoverImage(
    coverUrl: String?,
    refererUrl: String,
    contentDescription: String,
    modifier: Modifier = Modifier
) {
    val platformContext = LocalPlatformContext.current
    val rootReferer = remember(refererUrl, coverUrl) {
        val candidate = if (refererUrl.startsWith("http", ignoreCase = true)) refererUrl else coverUrl.orEmpty()
        runCatching {
            val uri = java.net.URI(candidate)
            if (!uri.scheme.isNullOrBlank() && !uri.host.isNullOrBlank()) {
                "${uri.scheme}://${uri.host}/"
            } else null
        }.getOrNull() ?: refererUrl
    }
    val imageRequest = remember(coverUrl, rootReferer) {
        val builder = ImageRequest.Builder(platformContext).data(coverUrl)
        if (rootReferer.startsWith("http", ignoreCase = true)) {
            builder.httpHeaders(NetworkHeaders.Builder().set("Referer", rootReferer).build())
        }
        builder.build()
    }
    AsyncImage(
        model = imageRequest,
        contentDescription = contentDescription,
        contentScale = ContentScale.Crop,
        modifier = modifier.clip(RoundedCornerShape(8.dp))
    )
}
