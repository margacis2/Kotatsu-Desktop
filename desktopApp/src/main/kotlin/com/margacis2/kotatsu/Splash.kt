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
internal fun rememberIcoPainter(resourceName: String = "app_icon.ico"): Painter? {
    return remember(resourceName) {
        runCatching {
            val bytes = (Thread.currentThread().contextClassLoader?.getResourceAsStream(resourceName)
                ?: object {}.javaClass.classLoader?.getResourceAsStream(resourceName))
                ?.use { it.readBytes() }
                ?: return@runCatching null

            // Parse ICO directory table and decode the highest-resolution frame (PNG or 32-bit BGRA BMP)
            if (bytes.size >= 22) {
                val bb = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                val count = bb.getShort(4).toInt() and 0xFFFF
                if (count > 0 && bytes.size >= 6 + count * 16) {
                    data class IcoEntry(val width: Int, val height: Int, val size: Int, val offset: Int)
                    val entries = (0 until count).mapNotNull { i ->
                        val base = 6 + i * 16
                        val w = (bytes[base].toInt() and 0xFF).let { if (it == 0) 256 else it }
                        val h = (bytes[base + 1].toInt() and 0xFF).let { if (it == 0) 256 else it }
                        val sz = bb.getInt(base + 8)
                        val off = bb.getInt(base + 12)
                        if (off >= 0 && sz > 0 && off + sz <= bytes.size) IcoEntry(w, h, sz, off) else null
                    }.sortedByDescending { it.width * it.height }

                    val pngSig = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
                    for (entry in entries) {
                        val isPng = entry.size >= pngSig.size &&
                            pngSig.indices.all { j -> bytes[entry.offset + j] == pngSig[j] }
                        if (isPng) {
                            val img = javax.imageio.ImageIO.read(
                                bytes.copyOfRange(entry.offset, entry.offset + entry.size).inputStream()
                            )
                            if (img != null) return@runCatching img.toPainter()
                        } else if (entry.offset + 40 <= bytes.size) {
                            val dibHeaderSize = bb.getInt(entry.offset)
                            val bpp = bb.getShort(entry.offset + 14).toInt() and 0xFFFF
                            val pixelOffset = entry.offset + dibHeaderSize
                            if (bpp == 32 && pixelOffset + entry.width * entry.height * 4 <= bytes.size) {
                                val buffered = java.awt.image.BufferedImage(
                                    entry.width,
                                    entry.height,
                                    java.awt.image.BufferedImage.TYPE_INT_ARGB
                                )
                                for (y in 0 until entry.height) {
                                    val srcRow = pixelOffset + (entry.height - 1 - y) * entry.width * 4
                                    for (x in 0 until entry.width) {
                                        val p = srcRow + x * 4
                                        val b = bytes[p].toInt() and 0xFF
                                        val g = bytes[p + 1].toInt() and 0xFF
                                        val r = bytes[p + 2].toInt() and 0xFF
                                        val a = bytes[p + 3].toInt() and 0xFF
                                        buffered.setRGB(x, y, (a shl 24) or (r shl 16) or (g shl 8) or b)
                                    }
                                }
                                return@runCatching buffered.toPainter()
                            }
                        }
                    }
                }
            }

            javax.imageio.ImageIO.read(bytes.inputStream())?.toPainter()
        }.getOrNull()
    }
}


@Composable
internal fun AppSplashScreen(
    appIcon: Painter?,
    statusText: String
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
            modifier = Modifier.padding(24.dp)
        ) {
            if (appIcon != null) {
                Image(
                    painter = appIcon,
                    contentDescription = "Kotatsu-Redo (Fork) Logo",
                    modifier = Modifier
                        .size(84.dp)
                        .clip(RoundedCornerShape(18.dp))
                )
            } else {
                Surface(
                    color = MaterialTheme.colorScheme.primaryContainer,
                    shape = RoundedCornerShape(18.dp),
                    modifier = Modifier.size(84.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.MenuBook,
                            contentDescription = "Kotatsu-Redo (Fork) Logo",
                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.size(44.dp)
                        )
                    }
                }
            }

            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = "Kotatsu-Redo (Fork)",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onBackground
                )
                Text(
                    text = "v${AppUpdateChecker.CURRENT_VERSION}",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.SemiBold
                )
            }

            LinearProgressIndicator(
                modifier = Modifier
                    .width(220.dp)
                    .height(4.dp)
                    .clip(RoundedCornerShape(2.dp))
            )

            Text(
                text = statusText,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.secondary
            )
        }
    }
}


internal fun startNativeSplashAnimation(): Thread? {
    val splash = runCatching { java.awt.SplashScreen.getSplashScreen() }.getOrNull() ?: return null
    return Thread {
        val bounds = splash.bounds
        val g = splash.createGraphics() ?: return@Thread
        g.setRenderingHint(
            java.awt.RenderingHints.KEY_ANTIALIASING,
            java.awt.RenderingHints.VALUE_ANTIALIAS_ON
        )
        val barWidth = 220
        val barHeight = 4
        val barX = (bounds.width - barWidth) / 2
        val barY = bounds.height - 32
        var step = 0

        try {
            while (!Thread.currentThread().isInterrupted && splash.isVisible) {
                // Track background
                g.color = java.awt.Color(48, 50, 62)
                g.fillRoundRect(barX, barY, barWidth, barHeight, 4, 4)

                // Smooth sweeping indicator
                val indicatorWidth = 70
                val travel = barWidth - indicatorWidth
                val phase = (step % 60) / 60.0
                val eased = if (phase < 0.5) 2 * phase * phase else 1 - (-2 * phase + 2).pow(2.0) / 2
                val offsetX = (eased * travel).toInt()

                g.color = java.awt.Color(130, 177, 255)
                g.fillRoundRect(barX + offsetX, barY, indicatorWidth, barHeight, 4, 4)

                splash.update()
                step++
                Thread.sleep(16L) // ~60 FPS animation
            }
        } catch (_: InterruptedException) {
            // Normal exit when Compose window takes over
        } finally {
            g.dispose()
        }
    }.apply {
        isDaemon = true
        start()
    }
}
