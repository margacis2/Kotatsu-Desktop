package com.kishore.kotatsu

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
import androidx.compose.ui.layout.layout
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


internal fun buildReaderColorFilter(
    invert: Boolean,
    grayscale: Boolean,
    brightness: Float,
    contrast: Float,
    blueFilter: Boolean
): ColorFilter? {
    if (!invert && !grayscale && brightness == 0f && contrast == 1f && !blueFilter) {
        return null
    }
    val matrix = ColorMatrix()

    if (grayscale) {
        val sat = ColorMatrix().apply { setToSaturation(0f) }
        matrix.timesAssign(sat)
    }

    if (invert) {
        val inv = ColorMatrix(
            floatArrayOf(
                -1f, 0f, 0f, 0f, 255f,
                0f, -1f, 0f, 0f, 255f,
                0f, 0f, -1f, 0f, 255f,
                0f, 0f, 0f, 1f, 0f
            )
        )
        matrix.timesAssign(inv)
    }

    if (contrast != 1f || brightness != 0f) {
        val t = (1f - contrast) / 2f * 255f + (brightness * 255f)
        val bc = ColorMatrix(
            floatArrayOf(
                contrast, 0f, 0f, 0f, t,
                0f, contrast, 0f, 0f, t,
                0f, 0f, contrast, 0f, t,
                0f, 0f, 0f, 1f, 0f
            )
        )
        matrix.timesAssign(bc)
    }

    if (blueFilter) {
        val warm = ColorMatrix(
            floatArrayOf(
                1.05f, 0f, 0f, 0f, 12f,
                0f, 0.98f, 0f, 0f, 6f,
                0f, 0f, 0.78f, 0f, 0f,
                0f, 0f, 0f, 1f, 0f
            )
        )
        matrix.timesAssign(warm)
    }

    return ColorFilter.colorMatrix(matrix)
}


private fun Modifier.rotatePageLayout(rotationDegrees: Int): Modifier {
    val norm = ((rotationDegrees % 360) + 360) % 360
    if (norm == 0) return this
    if (norm == 180) return this.graphicsLayer { rotationZ = 180f }
    return this.layout { measurable, constraints ->
        val childMaxW = if (constraints.hasBoundedHeight) constraints.maxHeight else constraints.maxWidth
        val childMaxH = if (constraints.hasBoundedWidth) constraints.maxWidth else constraints.maxHeight
        val childConstraints = constraints.copy(
            minWidth = 0,
            minHeight = 0,
            maxWidth = if (childMaxW == androidx.compose.ui.unit.Constraints.Infinity) androidx.compose.ui.unit.Constraints.Infinity else childMaxW,
            maxHeight = if (childMaxH == androidx.compose.ui.unit.Constraints.Infinity) androidx.compose.ui.unit.Constraints.Infinity else childMaxH
        )
        val placeable = measurable.measure(childConstraints)
        val rawRotW = placeable.height
        val rawRotH = placeable.width
        val fitScale = if (constraints.hasBoundedWidth && rawRotW > constraints.maxWidth && rawRotW > 0) {
            constraints.maxWidth.toFloat() / rawRotW.toFloat()
        } else 1f
        val finalW = (rawRotW * fitScale).toInt().coerceAtLeast(1)
        val finalH = (rawRotH * fitScale).toInt().coerceAtLeast(1)
        layout(finalW, finalH) {
            val x = (finalW - placeable.width) / 2
            val y = (finalH - placeable.height) / 2
            placeable.placeWithLayer(x, y) {
                rotationZ = norm.toFloat()
                scaleX = fitScale
                scaleY = fitScale
            }
        }
    }
}

@OptIn(DirectParsersAccess::class)
@Composable
fun MangaPageImage(
    page: MangaPage,
    source: MangaParserSource,
    refererUrl: String,
    service: MangaService,
    contentScale: ContentScale,
    appSettings: AppSettings,
    alignment: Alignment = Alignment.Center,
    colorFilter: ColorFilter? = null,
    overrideImageFile: File? = null,
    rotationDegrees: Int = 0,
    onResolvedImageReady: ((Any) -> Unit)? = null,
    onImageDimensionsMeasured: ((width: Int, height: Int) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    var resolvedUrl by remember(page) { mutableStateOf<String?>(null) }
    var resolveError by remember(page) { mutableStateOf<String?>(null) }
    LaunchedEffect(page) {
        resolvedUrl = null
        resolveError = null
        if (page.url.startsWith("file:", ignoreCase = true)) {
            resolvedUrl = page.url
            return@LaunchedEffect
        }
        try {
            resolvedUrl = withTimeoutOrNull(15_000L.milliseconds) {
                service.resolvePageImageUrl(source, page)
            } ?: throw IllegalStateException("Timed out resolving page URL")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            resolveError = e.message ?: "Failed to resolve page URL"
        }
    }

    val platformContext = LocalPlatformContext.current
    val finalUrl = resolvedUrl
    when {
        resolveError != null -> {
            Box(modifier = modifier.height(200.dp), contentAlignment = Alignment.Center) {
                Text("Page error: $resolveError", color = MaterialTheme.colorScheme.error)
            }
        }

        finalUrl == null -> {
            Box(modifier = modifier.height(300.dp), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
        }

        else -> {
            var imageLoadError by remember(finalUrl) { mutableStateOf<String?>(null) }
            var isImageLoading by remember(finalUrl) { mutableStateOf(true) }
            var retryAttempt by remember(finalUrl) { mutableStateOf(0) }
            var slicedTiles by remember(finalUrl) { mutableStateOf<List<androidx.compose.ui.graphics.ImageBitmap>?>(null) }

            val baseReferer = remember(source, refererUrl) {
                runCatching { service.getSourceBaseUrl(source) }.getOrDefault(refererUrl)
            }
            val isLocalFile = finalUrl.startsWith("file:", ignoreCase = true)
            val effectiveUrl = remember(finalUrl, appSettings.imageProxyMode, appSettings.customImageProxyUrl, appSettings.dataSaverEnabled) {
                if (isLocalFile) finalUrl else service.applyImageProxy(finalUrl, appSettings)
            }
            LaunchedEffect(effectiveUrl) {
                val resolvedData: Any = if (isLocalFile) File(java.net.URI(effectiveUrl)) else effectiveUrl
                onResolvedImageReady?.invoke(resolvedData)
            }
            val use32BitColor = appSettings.trueColor32Bit && !appSettings.dataSaverEnabled
            val targetSize = if (appSettings.dataSaverEnabled) {
                Size(coil3.size.Dimension.Pixels(1080), coil3.size.Dimension.Undefined)
            } else {
                Size.ORIGINAL
            }

            val request = remember(effectiveUrl, baseReferer, retryAttempt, appSettings.dataSaverEnabled, overrideImageFile?.absolutePath) {
                val builder = if (overrideImageFile != null && overrideImageFile.exists()) {
                    ImageRequest.Builder(platformContext).data(overrideImageFile)
                } else if (isLocalFile) {
                    ImageRequest.Builder(platformContext).data(File(java.net.URI(effectiveUrl)))
                } else {
                    ImageRequest.Builder(platformContext)
                        .data(effectiveUrl)
                        .httpHeaders(NetworkHeaders.Builder().set("Referer", baseReferer).build())
                }
                builder
                    .size(targetSize)
                    .maxBitmapSize(Size.ORIGINAL)
                    .build()
            }

            LaunchedEffect(imageLoadError) {
                if (imageLoadError != null && retryAttempt < 2) {
                    delay(600L.milliseconds)
                    imageLoadError = null
                    isImageLoading = true
                    retryAttempt++
                }
            }

            val tiles = slicedTiles
            if (tiles != null) {
                // Render each <=2048px vertical slice at full horizontal resolution (bypasses 4096px GPU texture cap)
                Column(modifier = modifier.rotatePageLayout(rotationDegrees)) {
                    tiles.forEach { tileBitmap ->
                        Image(
                            bitmap = tileBitmap,
                            contentDescription = "Manga Page Slice",
                            contentScale = ContentScale.FillWidth,
                            colorFilter = colorFilter,
                            filterQuality = FilterQuality.High,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            } else {
                Box(modifier = modifier.rotatePageLayout(rotationDegrees), contentAlignment = Alignment.Center) {
                    AsyncImage(
                        model = request,
                        contentDescription = "Manga Page",
                        contentScale = contentScale,
                        alignment = alignment,
                        colorFilter = colorFilter,
                        filterQuality = if (use32BitColor || contentScale == ContentScale.Fit) FilterQuality.High else FilterQuality.Low,
                        onLoading = {
                            isImageLoading = true
                            imageLoadError = null
                        },
                        onSuccess = { state ->
                            isImageLoading = false
                            imageLoadError = null
                            // Slice tall webtoon strips (> 4096px) into crisp 2048px vertical chunks
                            val bmpImage = state.result.image as? coil3.BitmapImage
                            val skiaBitmap = bmpImage?.bitmap
                            val measuredW = skiaBitmap?.width ?: state.result.image.width
                            val measuredH = skiaBitmap?.height ?: state.result.image.height
                            if (measuredW > 0 && measuredH > 0) {
                                onImageDimensionsMeasured?.invoke(measuredW, measuredH)
                            }
                            if (skiaBitmap != null && skiaBitmap.height > 4096 && contentScale == ContentScale.FillWidth) {
                                val chunkHeight = 2048
                                val chunks = mutableListOf<androidx.compose.ui.graphics.ImageBitmap>()
                                var y = 0
                                while (y < skiaBitmap.height) {
                                    val h = minOf(chunkHeight, skiaBitmap.height - y)
                                    val sub = org.jetbrains.skia.Bitmap()
                                    if (skiaBitmap.extractSubset(sub, org.jetbrains.skia.IRect.makeXYWH(0, y, skiaBitmap.width, h))) {
                                        sub.setImmutable()
                                        chunks.add(sub.asComposeImageBitmap())
                                    }
                                    y += h
                                }
                                if (chunks.isNotEmpty()) {
                                    slicedTiles = chunks
                                }
                            }
                        },
                        onError = { state ->
                            isImageLoading = false
                            val err = state.result.throwable
                            imageLoadError = err.message?.takeIf { it.isNotBlank() } ?: err.javaClass.simpleName
                        },
                        modifier = if (contentScale == ContentScale.FillWidth) Modifier.fillMaxWidth() else Modifier.fillMaxSize(),
                    )

                    if (isImageLoading) {
                        CircularProgressIndicator(color = Color.White)
                    } else if (imageLoadError != null && retryAttempt >= 2) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(
                                text = "Failed to load page: $imageLoadError",
                                color = MaterialTheme.colorScheme.error
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            OutlinedButton(onClick = {
                                imageLoadError = null
                                isImageLoading = true
                                retryAttempt++
                            }) {
                                Text("Retry Page", color = Color.White)
                            }
                        }
                    }
                }
            }
        }
    }
}
