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
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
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

@OptIn(DirectParsersAccess::class, ExperimentalComposeUiApi::class)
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
    autoCropBorders: Boolean = false,
    splitHalfRight: Boolean? = null,
    enableTiledSubsampling: Boolean = true,
    magnifyingGlassEnabled: Boolean = false,
    magnifyingGlassZoom: Float = 2.6f,
    aspectCacheKey: String = "${source.name}:${page.id}:${page.url}",
    initialResolvedUrl: String? = null,
    onResolvedUrlReady: ((String) -> Unit)? = null,
    onResolvedImageReady: ((Any) -> Unit)? = null,
    onImageDimensionsMeasured: ((width: Int, height: Int) -> Unit)? = null,
    onSmartBackgroundSampled: ((Color) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    var resolvedUrl by remember(page.id, page.url) {
        mutableStateOf<String?>(
            when {
                page.url.startsWith("file:", ignoreCase = true) -> page.url
                !initialResolvedUrl.isNullOrBlank() -> initialResolvedUrl
                else -> null
            }
        )
    }
    var resolveError by remember(page.id, page.url) { mutableStateOf<String?>(null) }
    LaunchedEffect(page.id, page.url) {
        if (!resolvedUrl.isNullOrBlank()) {
            onResolvedUrlReady?.invoke(resolvedUrl!!)
            return@LaunchedEffect
        }
        resolveError = null
        if (page.url.startsWith("file:", ignoreCase = true)) {
            resolvedUrl = page.url
            onResolvedUrlReady?.invoke(page.url)
            return@LaunchedEffect
        }
        try {
            val u = withTimeoutOrNull(15_000L.milliseconds) {
                service.resolvePageImageUrl(source, page)
            } ?: throw IllegalStateException("Timed out resolving page URL")
            resolvedUrl = u
            onResolvedUrlReady?.invoke(u)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            resolveError = e.message ?: "Failed to resolve page URL"
        }
    }

    val platformContext = LocalPlatformContext.current
    val finalUrl = resolvedUrl
    val cachedRatio = remember(aspectCacheKey) { ReaderGeometry.getCachedAspectRatio(aspectCacheKey) }
    val placeholderModifier = if (contentScale == ContentScale.FillWidth && cachedRatio != null) {
        modifier.fillMaxWidth().aspectRatio(cachedRatio)
    } else if (contentScale == ContentScale.FillWidth) {
        modifier.fillMaxWidth().height(360.dp)
    } else {
        modifier.height(300.dp)
    }

    when {
        resolveError != null -> {
            Box(modifier = placeholderModifier, contentAlignment = Alignment.Center) {
                Text("Page error: $resolveError", color = MaterialTheme.colorScheme.error)
            }
        }

        finalUrl == null -> {
            Box(modifier = placeholderModifier, contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
        }

        else -> {
            var imageLoadError by remember(finalUrl) { mutableStateOf<String?>(null) }
            var isImageLoading by remember(finalUrl) { mutableStateOf(false) }
            var retryAttempt by remember(finalUrl) { mutableStateOf(0) }
            var rawSkiaBitmap by remember(finalUrl) {
                mutableStateOf<org.jetbrains.skia.Bitmap?>(null)
            }
            var slicedTiles by remember(finalUrl) {
                mutableStateOf<List<androidx.compose.ui.graphics.ImageBitmap>?>(null)
            }
            var processedSingleBitmap by remember(finalUrl) {
                mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null)
            }
            var tiled2DGrid by remember(finalUrl) {
                mutableStateOf<Pair<Float, List<Pair<androidx.compose.ui.graphics.ImageBitmap, org.jetbrains.skia.IRect>>>?>(null)
            }
            var effectiveSourceForLoupe by remember(finalUrl) {
                mutableStateOf<org.jetbrains.skia.Bitmap?>(null)
            }

            val baseReferer = remember(source, refererUrl) {
                runCatching { service.getSourceBaseUrl(source) }.getOrDefault(refererUrl)
            }
            val parserHeaders = remember(source) {
                runCatching { service.getParserRequestHeaders(source) }.getOrNull()
            }
            val isLocalFile = finalUrl.startsWith("file:", ignoreCase = true)
            val effectiveUrl = remember(finalUrl, appSettings.imageProxyMode, appSettings.customImageProxyUrl, appSettings.dataSaverEnabled) {
                if (isLocalFile) finalUrl else service.applyImageProxy(finalUrl, appSettings)
            }
            LaunchedEffect(effectiveUrl) {
                if (!isLocalFile) service.registerImageHost(effectiveUrl, source, baseReferer)
                val resolvedData: Any = if (isLocalFile) File(java.net.URI(effectiveUrl)) else effectiveUrl
                onResolvedImageReady?.invoke(resolvedData)
            }
            val use32BitColor = appSettings.trueColor32Bit && !appSettings.dataSaverEnabled
            val targetSize = if (appSettings.dataSaverEnabled) {
                Size(coil3.size.Dimension.Pixels(1080), coil3.size.Dimension.Undefined)
            } else {
                Size.ORIGINAL
            }

            val overrideKey = overrideImageFile?.takeIf { it.exists() }?.let { "${it.absolutePath}|${it.lastModified()}|${it.length()}" } ?: ""
            val request = remember(effectiveUrl, baseReferer, parserHeaders, retryAttempt, appSettings.dataSaverEnabled, overrideKey) {
                val builder = if (overrideImageFile != null && overrideImageFile.exists()) {
                    ImageRequest.Builder(platformContext).data(overrideImageFile)
                } else if (isLocalFile) {
                    ImageRequest.Builder(platformContext).data(File(java.net.URI(effectiveUrl)))
                } else {
                    val hdrBuilder = NetworkHeaders.Builder()
                    var hasReferer = false
                    if (parserHeaders != null) {
                        for (i in 0 until parserHeaders.size) {
                            val name = parserHeaders.name(i)
                            if (name.equals("Referer", ignoreCase = true)) hasReferer = true
                            hdrBuilder.set(name, parserHeaders.value(i))
                        }
                    }
                    if (!hasReferer && baseReferer.startsWith("http", ignoreCase = true)) {
                        hdrBuilder.set("Referer", baseReferer)
                    }
                    ImageRequest.Builder(platformContext)
                        .data(effectiveUrl)
                        .httpHeaders(hdrBuilder.build())
                }
                builder
                    .size(targetSize)
                    .maxBitmapSize(Size.ORIGINAL)
                    .build()
            }

            // When switching override variants (Original/Color/Translated/Trans+Color) while sliced/tiled
            // layers are active (where AsyncImage isn't mounted), decode via ImageLoader without blanking UI.
            val loader = remember(platformContext) { SingletonImageLoader.get(platformContext) }
            LaunchedEffect(request) {
                if (slicedTiles != null || tiled2DGrid != null || processedSingleBitmap != null) {
                    val res = loader.execute(request)
                    if (res is coil3.request.SuccessResult) {
                        val bmp = (res.image as? coil3.BitmapImage)?.bitmap
                        if (bmp != null) {
                            rawSkiaBitmap = bmp
                        }
                    }
                }
            }

            LaunchedEffect(imageLoadError) {
                if (imageLoadError != null && retryAttempt < 2) {
                    delay(600L.milliseconds)
                    imageLoadError = null
                    isImageLoading = true
                    retryAttempt++
                }
            }

            // Off-UI Skia post-processing: smart edge sampling, border crop, split-wide half, 4096px strip slicing & 2D tile grid
            LaunchedEffect(rawSkiaBitmap, autoCropBorders, splitHalfRight, contentScale, enableTiledSubsampling) {
                val base = rawSkiaBitmap ?: return@LaunchedEffect
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                    if (onSmartBackgroundSampled != null) {
                        val pixels = ReaderGeometry.readSkiaArgbPixels(base)
                        if (pixels != null) {
                            val argb = ReaderGeometry.sampleSmartBackgroundArgb(pixels, base.width, base.height)
                            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                                onSmartBackgroundSampled(Color(argb))
                            }
                        }
                    }

                    var working = if (autoCropBorders && contentScale != ContentScale.FillWidth) {
                        ReaderGeometry.cropSkiaBitmapBorders(base) ?: base
                    } else {
                        base
                    }

                    if (splitHalfRight != null && working.width >= working.height * ReaderGeometry.WIDE_PAGE_ASPECT_THRESHOLD) {
                        working = ReaderGeometry.extractSplitHalf(working, splitHalfRight) ?: working
                    }

                    if (working.height > 4096 && contentScale == ContentScale.FillWidth) {
                        val chunkHeight = 2048
                        val chunks = mutableListOf<androidx.compose.ui.graphics.ImageBitmap>()
                        var y = 0
                        while (y < working.height) {
                            val h = minOf(chunkHeight, working.height - y)
                            val sub = org.jetbrains.skia.Bitmap()
                            if (working.extractSubset(sub, org.jetbrains.skia.IRect.makeXYWH(0, y, working.width, h))) {
                                sub.setImmutable()
                                chunks.add(sub.asComposeImageBitmap())
                            }
                            y += h
                        }
                        if (chunks.isNotEmpty()) {
                            slicedTiles = chunks
                            processedSingleBitmap = null
                            tiled2DGrid = null
                            effectiveSourceForLoupe = working
                            return@withContext
                        }
                    }

                    slicedTiles = null
                    if (enableTiledSubsampling && contentScale != ContentScale.FillWidth &&
                        (working.width > 2048 || working.height > 2048)
                    ) {
                        val grid = ReaderGeometry.build2DTileGrid(working, maxTileSize = 1024)
                        if (grid != null) {
                            tiled2DGrid = (grid.totalWidth.toFloat() / grid.totalHeight.toFloat()) to
                                grid.tiles.map { it.bitmap.asComposeImageBitmap() to it.rect }
                            processedSingleBitmap = null
                            effectiveSourceForLoupe = working
                            return@withContext
                        }
                    }

                    tiled2DGrid = null
                    processedSingleBitmap = if (working !== base) working.asComposeImageBitmap() else null
                    effectiveSourceForLoupe = working
                }
            }

            var loupeHoverOffset by remember(finalUrl, magnifyingGlassEnabled) { mutableStateOf<Offset?>(null) }
            var containerSize by remember { mutableStateOf(androidx.compose.ui.unit.IntSize.Zero) }
            val density = androidx.compose.ui.platform.LocalDensity.current

            val loupeModifier = if (magnifyingGlassEnabled && contentScale != ContentScale.FillWidth) {
                Modifier
                    .onPointerEvent(PointerEventType.Move) { ev ->
                        loupeHoverOffset = ev.changes.firstOrNull()?.position
                    }
                    .onPointerEvent(PointerEventType.Exit) {
                        loupeHoverOffset = null
                    }
            } else {
                Modifier
            }

            val tiles = slicedTiles
            val grid2D = tiled2DGrid
            val customSingle = processedSingleBitmap

            Box(
                modifier = modifier
                    .onSizeChanged { containerSize = it }
                    .then(
                        if (isImageLoading && contentScale == ContentScale.FillWidth) {
                            if (cachedRatio != null) Modifier.aspectRatio(cachedRatio) else Modifier.defaultMinSize(minHeight = 360.dp)
                        } else Modifier
                    )
                    .then(loupeModifier)
                    .rotatePageLayout(rotationDegrees),
                contentAlignment = alignment
            ) {
                if (tiles != null) {
                    Column(modifier = Modifier.fillMaxWidth()) {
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
                } else if (grid2D != null) {
                    val (gridAspect, tileList) = grid2D
                    val totalW = effectiveSourceForLoupe?.width?.coerceAtLeast(1) ?: 1
                    val totalH = effectiveSourceForLoupe?.height?.coerceAtLeast(1) ?: 1
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = alignment) {
                        Box(modifier = Modifier.aspectRatio(gridAspect, matchHeightConstraintsFirst = true)) {
                            androidx.compose.ui.layout.Layout(
                                content = {
                                    tileList.forEach { (bmp, _) ->
                                        Image(
                                            bitmap = bmp,
                                            contentDescription = "Tiled Manga Page Region",
                                            contentScale = ContentScale.FillBounds,
                                            colorFilter = colorFilter,
                                            filterQuality = FilterQuality.High
                                        )
                                    }
                                },
                                modifier = Modifier.fillMaxSize()
                            ) { measurables, constraints ->
                                val w = constraints.maxWidth.coerceAtLeast(1)
                                val h = constraints.maxHeight.coerceAtLeast(1)
                                val placeables = measurables.mapIndexed { idx, measurable ->
                                    val rect = tileList[idx].second
                                    val leftPx = (rect.left.toFloat() / totalW * w).toInt()
                                    val topPx = (rect.top.toFloat() / totalH * h).toInt()
                                    val rightPx = (rect.right.toFloat() / totalW * w).toInt()
                                    val bottomPx = (rect.bottom.toFloat() / totalH * h).toInt()
                                    val pw = (rightPx - leftPx).coerceAtLeast(1)
                                    val ph = (bottomPx - topPx).coerceAtLeast(1)
                                    Triple(measurable.measure(androidx.compose.ui.unit.Constraints.fixed(pw, ph)), leftPx, topPx)
                                }
                                layout(w, h) {
                                    placeables.forEach { (p, x, y) -> p.place(x, y) }
                                }
                            }
                        }
                    }
                } else if (customSingle != null) {
                    Image(
                        bitmap = customSingle,
                        contentDescription = "Manga Page",
                        contentScale = contentScale,
                        alignment = alignment,
                        colorFilter = colorFilter,
                        filterQuality = FilterQuality.High,
                        modifier = if (contentScale == ContentScale.FillWidth) Modifier.fillMaxWidth() else Modifier.fillMaxSize()
                    )
                } else {
                    AsyncImage(
                        model = request,
                        contentDescription = "Manga Page",
                        contentScale = contentScale,
                        alignment = alignment,
                        colorFilter = colorFilter,
                        filterQuality = if (use32BitColor || contentScale == ContentScale.Fit) FilterQuality.High else FilterQuality.Medium,
                        onLoading = {
                            isImageLoading = true
                            imageLoadError = null
                        },
                        onSuccess = { state ->
                            isImageLoading = false
                            imageLoadError = null
                            val bmpImage = state.result.image as? coil3.BitmapImage
                            val skiaBitmap = bmpImage?.bitmap
                            val measuredW = skiaBitmap?.width ?: state.result.image.width
                            val measuredH = skiaBitmap?.height ?: state.result.image.height
                            if (measuredW > 0 && measuredH > 0) {
                                ReaderGeometry.recordAspectRatio(aspectCacheKey, measuredW, measuredH)
                                onImageDimensionsMeasured?.invoke(measuredW, measuredH)
                            }
                            if (skiaBitmap != null) {
                                rawSkiaBitmap = skiaBitmap
                            }
                        },
                        onError = { state ->
                            isImageLoading = false
                            val err = state.result.throwable
                            imageLoadError = err.message?.takeIf { it.isNotBlank() } ?: err.javaClass.simpleName
                        },
                        modifier = if (contentScale == ContentScale.FillWidth) {
                            Modifier.fillMaxWidth()
                        } else {
                            Modifier.fillMaxSize()
                        }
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

                // YACReader-style Magnifying Glass Hover Loupe
                val loupePos = loupeHoverOffset
                val loupeBmp = effectiveSourceForLoupe
                if (magnifyingGlassEnabled && loupePos != null && loupeBmp != null &&
                    containerSize.width > 40 && containerSize.height > 40
                ) {
                    val imgAspect = loupeBmp.width.toFloat() / loupeBmp.height.coerceAtLeast(1).toFloat()
                    val boxW = containerSize.width.toFloat()
                    val boxH = containerSize.height.toFloat()
                    val boxAspect = boxW / boxH
                    val renderedW: Float
                    val renderedH: Float
                    if (imgAspect < boxAspect) {
                        renderedH = boxH
                        renderedW = boxH * imgAspect
                    } else {
                        renderedW = boxW
                        renderedH = boxW / imgAspect
                    }
                    val imgLeft = when (alignment) {
                        Alignment.CenterEnd -> boxW - renderedW
                        Alignment.CenterStart -> 0f
                        else -> (boxW - renderedW) / 2f
                    }
                    val imgTop = (boxH - renderedH) / 2f
                    if (loupePos.x in imgLeft..(imgLeft + renderedW) && loupePos.y in imgTop..(imgTop + renderedH)) {
                        val normX = ((loupePos.x - imgLeft) / renderedW).coerceIn(0f, 1f)
                        val normY = ((loupePos.y - imgTop) / renderedH).coerceIn(0f, 1f)
                        val loupeDp = 196.dp
                        val loupePx = with(density) { loupeDp.toPx() }
                        val patch = remember(loupeBmp, normX, normY, renderedW, renderedH, magnifyingGlassZoom) {
                            ReaderGeometry.extractMagnifierPatch(
                                src = loupeBmp,
                                normX = normX,
                                normY = normY,
                                displayWidthPx = renderedW,
                                displayHeightPx = renderedH,
                                loupeDiameterPx = loupePx,
                                zoomFactor = magnifyingGlassZoom
                            )?.asComposeImageBitmap()
                        }
                        if (patch != null) {
                            val halfPx = loupePx / 2f
                            val drawX = (loupePos.x - halfPx).coerceIn(0f, (boxW - loupePx).coerceAtLeast(0f))
                            val drawY = (loupePos.y - halfPx).coerceIn(0f, (boxH - loupePx).coerceAtLeast(0f))
                            Box(
                                modifier = Modifier
                                    .align(Alignment.TopStart)
                                    .offset { androidx.compose.ui.unit.IntOffset(drawX.toInt(), drawY.toInt()) }
                                    .size(loupeDp)
                                    .clip(androidx.compose.foundation.shape.CircleShape)
                                    .background(Color.Black)
                            ) {
                                Image(
                                    bitmap = patch,
                                    contentDescription = "Magnifying Glass Lens",
                                    contentScale = ContentScale.Crop,
                                    colorFilter = colorFilter,
                                    filterQuality = FilterQuality.High,
                                    modifier = Modifier.fillMaxSize()
                                )
                                Surface(
                                    shape = androidx.compose.foundation.shape.CircleShape,
                                    color = Color.Transparent,
                                    border = androidx.compose.foundation.BorderStroke(2.5.dp, MaterialTheme.colorScheme.primary),
                                    modifier = Modifier.fillMaxSize()
                                ) {}
                                Surface(
                                    color = Color(0xBB10131A),
                                    shape = RoundedCornerShape(6.dp),
                                    modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp)
                                ) {
                                    Text(
                                        text = "${String.format("%.1f", magnifyingGlassZoom)}× Loupe",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = Color.White,
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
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
