package com.kishore.kotatsu.companion.reader

import android.app.Activity
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.kishore.kotatsu.companion.ai.AndroidColorizationManager
import com.kishore.kotatsu.companion.core.CompanionBookmarkDto
import com.kishore.kotatsu.companion.core.CompanionProgressRecord
import com.kishore.kotatsu.companion.core.CompanionSyncMerger
import com.kishore.kotatsu.companion.data.*
import com.kishore.kotatsu.companion.ui.AppIcons
import kotlinx.coroutines.launch
import java.io.File
import kotlin.math.ceil

@Composable
fun AndroidReaderScreen(
    manga: AndroidMangaEntity,
    chapters: List<AndroidChapterEntity>,
    initialChapterIndex: Int,
    initialPageIndex: Int,
    db: CompanionDatabase,
    colorManager: AndroidColorizationManager,
    onOpenColorizationStudio: (pageKey: String, pageBytesLoader: suspend () -> ByteArray) -> Unit,
    onBack: (latestChapter: AndroidChapterEntity, latestPage: Int) -> Unit
) {
    val context = LocalContext.current
    val activity = context as? Activity
    val view = LocalView.current
    val settings by db.settings.collectAsState()
    val bookmarks by db.bookmarks.collectAsState()
    val colorizedPagesMap by db.colorizedPages.collectAsState()
    val chapterProgressMap by colorManager.chapterProgress.collectAsState()

    var currentChapterIdx by remember(manga.mangaId) {
        mutableIntStateOf(initialChapterIndex.coerceIn(0, (chapters.size - 1).coerceAtLeast(0)))
    }
    val currentChapter = chapters.getOrNull(currentChapterIdx) ?: return

    var readerMode by remember(manga.mangaId) {
        mutableStateOf(runCatching { AndroidReaderMode.valueOf(settings.defaultReaderMode) }.getOrDefault(AndroidReaderMode.WEBTOON))
    }
    var direction by remember(manga.mangaId) {
        mutableStateOf(runCatching { AndroidReadingDirection.valueOf(settings.defaultDirection) }.getOrDefault(AndroidReadingDirection.LTR))
    }
    var currentPageIndex by remember(currentChapter.chapterId) {
        mutableIntStateOf(if (currentChapterIdx == initialChapterIndex) initialPageIndex.coerceAtLeast(0) else 0)
    }
    var hudVisible by remember { mutableStateOf(false) }
    var showColorized by remember(settings.showColorizedInReader) { mutableStateOf(settings.showColorizedInReader) }
    var brightnessOverride by remember(settings.readerBrightness) { mutableFloatStateOf(settings.readerBrightness) }
    var orientationLock by remember(settings.orientationLock) { mutableStateOf(settings.orientationLock) }
    var colorizeBusy by remember { mutableStateOf(false) }
    var statusSnack by remember { mutableStateOf<String?>(null) }

    val pageSource = remember(currentChapter.cbzPath) {
        val f = File(currentChapter.cbzPath)
        if (f.exists()) AndroidCbzPageSource(f) else null
    }
    DisposableEffect(pageSource) {
        onDispose { pageSource?.close() }
    }

    val totalPages = pageSource?.pageCount ?: currentChapter.pageCount.coerceAtLeast(1)
    if (currentPageIndex >= totalPages && totalPages > 0) {
        currentPageIndex = totalPages - 1
    }

    // Apply immersive fullscreen & orientation & brightness
    DisposableEffect(hudVisible, orientationLock, brightnessOverride) {
        val win = activity?.window
        if (win != null) {
            val ctrl = WindowCompat.getInsetsController(win, view)
            ctrl.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            if (hudVisible) {
                ctrl.show(WindowInsetsCompat.Type.systemBars())
            } else {
                ctrl.hide(WindowInsetsCompat.Type.systemBars())
            }
            val lp = win.attributes
            lp.screenBrightness = brightnessOverride
            win.attributes = lp
        }
        activity?.requestedOrientation = when (orientationLock) {
            "PORTRAIT" -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            "LANDSCAPE" -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            else -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
        onDispose { }
    }

    DisposableEffect(Unit) {
        onDispose {
            val win = activity?.window
            if (win != null) {
                val ctrl = WindowCompat.getInsetsController(win, view)
                ctrl.show(WindowInsetsCompat.Type.systemBars())
                val lp = win.attributes
                lp.screenBrightness = -1f
                win.attributes = lp
            }
            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    fun persistProgress(ch: AndroidChapterEntity, pageIdx: Int) {
        val existing = db.getProgressForManga(manga)
        val readKeys = (existing?.readChapterKeys ?: emptySet()) + ch.syncKey
        db.saveReadingProgress(
            CompanionProgressRecord(
                syncKey = ch.syncKey,
                seriesKey = manga.seriesKey,
                archiveSha256 = ch.archiveSha256,
                mangaId = manga.mangaId,
                mangaTitle = manga.title,
                sourceName = manga.sourceName,
                mangaUrl = manga.url,
                publicUrl = manga.publicUrl,
                authors = manga.authors,
                chapterId = ch.chapterId,
                chapterNumber = ch.number,
                chapterTitle = ch.title,
                pageIndex = pageIdx.coerceIn(0, maxOf(0, totalPages - 1)),
                totalPages = totalPages,
                readingDirection = direction.name,
                isCompleted = pageIdx >= totalPages - 1 && totalPages > 0,
                updatedAt = System.currentTimeMillis(),
                deviceId = settings.deviceId,
                deviceName = settings.deviceName,
                readChapterKeys = readKeys
            ),
            pendingSync = true
        )
    }

    LaunchedEffect(currentChapter.chapterId, currentPageIndex) {
        persistProgress(currentChapter, currentPageIndex)
    }

    DisposableEffect(currentChapter.chapterId) {
        onDispose {
            persistProgress(currentChapter, currentPageIndex)
        }
    }

    BackHandler {
        persistProgress(currentChapter, currentPageIndex)
        onBack(currentChapter, currentPageIndex)
    }

    val scope = rememberCoroutineScope()
    val currentPageKey = "${currentChapter.syncKey}:p$currentPageIndex"
    val isBookmarked = remember(bookmarks, currentChapter.chapterId, currentPageIndex) {
        bookmarks.any {
            it.mangaId == manga.mangaId && it.chapterId == currentChapter.chapterId && it.pageIndex == currentPageIndex
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .onPreviewKeyEvent { ev ->
                if (!settings.volumeKeyNavigation || ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (ev.key) {
                    Key.VolumeDown -> {
                        if (currentPageIndex < totalPages - 1) currentPageIndex++
                        true
                    }
                    Key.VolumeUp -> {
                        if (currentPageIndex > 0) currentPageIndex--
                        true
                    }
                    else -> false
                }
            }
    ) {
        if (pageSource == null || totalPages == 0) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("Unable to load CBZ archive", color = Color.White, style = MaterialTheme.typography.titleMedium)
                    Button(onClick = { onBack(currentChapter, currentPageIndex) }) { Text("Go Back") }
                }
            }
        } else {
            when (readerMode) {
                AndroidReaderMode.WEBTOON -> {
                    val listState = rememberLazyListState(initialFirstVisibleItemIndex = currentPageIndex.coerceIn(0, totalPages - 1))
                    LaunchedEffect(listState.firstVisibleItemIndex) {
                        currentPageIndex = listState.firstVisibleItemIndex.coerceIn(0, totalPages - 1)
                    }
                    ZoomableReaderContainer(
                        allowChildHorizontalDrag = true,
                        onTapZone = { relX ->
                            if (settings.tapNavigationEnabled) {
                                when {
                                    relX < 0.28f -> scope.launch {
                                        listState.animateScrollToItem((currentPageIndex - 1).coerceAtLeast(0))
                                    }
                                    relX > 0.72f -> scope.launch {
                                        listState.animateScrollToItem((currentPageIndex + 1).coerceAtMost(totalPages - 1))
                                    }
                                    else -> hudVisible = !hudVisible
                                }
                            } else hudVisible = !hudVisible
                        }
                    ) {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier.fillMaxSize()
                        ) {
                            items(totalPages, key = { "${currentChapter.chapterId}_$it" }) { idx ->
                                val pKey = "${currentChapter.syncKey}:p$idx"
                                val colorFile = if (showColorized) {
                                    colorManager.getCachedColorizedFile(pKey)
                                } else null
                                var bmp by remember(currentChapter.chapterId, idx, colorFile?.absolutePath, showColorized) {
                                    mutableStateOf<Bitmap?>(null)
                                }
                                LaunchedEffect(currentChapter.chapterId, idx, colorFile?.absolutePath, showColorized) {
                                    bmp = pageSource.loadPageBitmap(idx, colorFile)
                                }
                                val currentBmp = bmp
                                if (currentBmp != null) {
                                    Image(
                                        bitmap = currentBmp.asImageBitmap(),
                                        contentDescription = "Page ${idx + 1}",
                                        contentScale = ContentScale.FillWidth,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                } else {
                                    Box(
                                        modifier = Modifier.fillMaxWidth().height(360.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        CircularProgressIndicator(color = Color.White.copy(alpha = 0.6f))
                                    }
                                }
                            }
                        }
                    }
                }

                AndroidReaderMode.SINGLE_PAGE -> {
                    val pagerState = rememberPagerState(
                        initialPage = currentPageIndex.coerceIn(0, totalPages - 1),
                        pageCount = { totalPages }
                    )
                    LaunchedEffect(pagerState.currentPage) {
                        currentPageIndex = pagerState.currentPage
                    }
                    LaunchedEffect(currentPageIndex) {
                        if (pagerState.currentPage != currentPageIndex) {
                            pagerState.scrollToPage(currentPageIndex.coerceIn(0, totalPages - 1))
                        }
                    }
                    HorizontalPager(
                        state = pagerState,
                        reverseLayout = direction == AndroidReadingDirection.RTL,
                        beyondViewportPageCount = 1,
                        modifier = Modifier.fillMaxSize()
                    ) { idx ->
                        val pKey = "${currentChapter.syncKey}:p$idx"
                        val colorFile = if (showColorized) colorManager.getCachedColorizedFile(pKey) else null
                        var bmp by remember(currentChapter.chapterId, idx, colorFile?.absolutePath, showColorized) {
                            mutableStateOf<Bitmap?>(null)
                        }
                        LaunchedEffect(currentChapter.chapterId, idx, colorFile?.absolutePath, showColorized) {
                            bmp = pageSource.loadPageBitmap(idx, colorFile)
                        }
                        ZoomableReaderContainer(
                            allowChildHorizontalDrag = true,
                            onTapZone = { relX ->
                                val isForward = if (direction == AndroidReadingDirection.RTL) relX < 0.28f else relX > 0.72f
                                val isBackward = if (direction == AndroidReadingDirection.RTL) relX > 0.72f else relX < 0.28f
                                when {
                                    settings.tapNavigationEnabled && isForward -> scope.launch {
                                        if (pagerState.currentPage < totalPages - 1) pagerState.animateScrollToPage(pagerState.currentPage + 1)
                                    }
                                    settings.tapNavigationEnabled && isBackward -> scope.launch {
                                        if (pagerState.currentPage > 0) pagerState.animateScrollToPage(pagerState.currentPage - 1)
                                    }
                                    else -> hudVisible = !hudVisible
                                }
                            }
                        ) {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                val currentBmp = bmp
                                if (currentBmp != null) {
                                    Image(
                                        bitmap = currentBmp.asImageBitmap(),
                                        contentDescription = "Page ${idx + 1}",
                                        contentScale = ContentScale.Fit,
                                        modifier = Modifier.fillMaxSize()
                                    )
                                } else {
                                    CircularProgressIndicator(color = Color.White.copy(alpha = 0.6f))
                                }
                            }
                        }
                    }
                }

                AndroidReaderMode.TWO_PAGE -> {
                    val spreadCount = ceil(totalPages / 2.0).toInt().coerceAtLeast(1)
                    val pagerState = rememberPagerState(
                        initialPage = (currentPageIndex / 2).coerceIn(0, spreadCount - 1),
                        pageCount = { spreadCount }
                    )
                    LaunchedEffect(pagerState.currentPage) {
                        currentPageIndex = (pagerState.currentPage * 2).coerceIn(0, totalPages - 1)
                    }
                    HorizontalPager(
                        state = pagerState,
                        reverseLayout = direction == AndroidReadingDirection.RTL,
                        modifier = Modifier.fillMaxSize()
                    ) { spreadIdx ->
                        val leftIdx = spreadIdx * 2
                        val rightIdx = (leftIdx + 1).takeIf { it < totalPages }
                        val firstIdx = if (direction == AndroidReadingDirection.RTL) rightIdx ?: leftIdx else leftIdx
                        val secondIdx = if (direction == AndroidReadingDirection.RTL) {
                            if (rightIdx != null) leftIdx else null
                        } else rightIdx

                        ZoomableReaderContainer(
                            allowChildHorizontalDrag = true,
                            onTapZone = { relX ->
                                if (relX in 0.3f..0.7f) hudVisible = !hudVisible
                            }
                        ) {
                            Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
                                listOfNotNull(firstIdx, secondIdx).forEach { pIdx ->
                                    val pKey = "${currentChapter.syncKey}:p$pIdx"
                                    val colorFile = if (showColorized) colorManager.getCachedColorizedFile(pKey) else null
                                    var bmp by remember(currentChapter.chapterId, pIdx, colorFile?.absolutePath, showColorized) {
                                        mutableStateOf<Bitmap?>(null)
                                    }
                                    LaunchedEffect(currentChapter.chapterId, pIdx, colorFile?.absolutePath, showColorized) {
                                        bmp = pageSource.loadPageBitmap(pIdx, colorFile)
                                    }
                                    Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.Center) {
                                        bmp?.let { b ->
                                            Image(
                                                bitmap = b.asImageBitmap(),
                                                contentDescription = "Page ${pIdx + 1}",
                                                contentScale = ContentScale.Fit,
                                                modifier = Modifier.fillMaxSize()
                                            )
                                        } ?: CircularProgressIndicator(color = Color.White.copy(alpha = 0.5f))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // Always-subtle bottom corner progress pill when HUD hidden
        if (!hudVisible && totalPages > 0) {
            Surface(
                color = Color.Black.copy(alpha = 0.55f),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 12.dp)
            ) {
                Text(
                    text = "${currentPageIndex + 1} / $totalPages" +
                        if (colorizedPagesMap[currentPageKey].orEmpty().isNotEmpty() && showColorized) " • AI" else "",
                    color = Color.White.copy(alpha = 0.85f),
                    style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                )
            }
        }

        // Top Translucent HUD
        AnimatedVisibility(
            visible = hudVisible,
            enter = fadeIn() + slideInVertically { -it },
            exit = fadeOut() + slideOutVertically { -it },
            modifier = Modifier.align(Alignment.TopCenter)
        ) {
            Surface(
                color = Color(0xD910141C),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.statusBarsPadding().padding(horizontal = 12.dp, vertical = 8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        IconButton(onClick = {
                            persistProgress(currentChapter, currentPageIndex)
                            onBack(currentChapter, currentPageIndex)
                        }) {
                            Icon(AppIcons.ArrowBack, contentDescription = "Back", tint = Color.White)
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(manga.title, color = Color.White, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(currentChapter.title, color = Color(0xFFB5C4D8), style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        IconButton(onClick = {
                            db.toggleBookmark(
                                CompanionBookmarkDto(
                                    id = "${manga.mangaId}_${currentChapter.chapterId}_$currentPageIndex",
                                    syncKey = currentPageKey,
                                    mangaId = manga.mangaId,
                                    mangaTitle = manga.title,
                                    sourceName = manga.sourceName,
                                    chapterId = currentChapter.chapterId,
                                    chapterTitle = currentChapter.title,
                                    chapterNumber = currentChapter.number,
                                    pageIndex = currentPageIndex
                                )
                            )
                        }) {
                            Icon(
                                if (isBookmarked) AppIcons.BookmarkFilled else AppIcons.BookmarkOutline,
                                contentDescription = "Bookmark",
                                tint = if (isBookmarked) Color(0xFFFFB74D) else Color.White
                            )
                        }
                        TextButton(
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                            onClick = {
                                val nextLock = when (orientationLock) {
                                    "AUTO" -> "PORTRAIT"
                                    "PORTRAIT" -> "LANDSCAPE"
                                    else -> "AUTO"
                                }
                                orientationLock = nextLock
                                db.updateSettings(settings.copy(orientationLock = nextLock))
                                statusSnack = "Orientation: $nextLock"
                            }
                        ) {
                            val label = when (orientationLock) {
                                "PORTRAIT" -> "Port"
                                "LANDSCAPE" -> "Land"
                                else -> "Auto"
                            }
                            Text(label, color = Color.White, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.labelMedium, maxLines = 1, softWrap = false)
                        }
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(top = 4.dp)) {
                        FilterChip(
                            selected = showColorized,
                            onClick = {
                                showColorized = !showColorized
                                db.updateSettings(settings.copy(showColorizedInReader = showColorized))
                            },
                            label = { Text(if (showColorized) "AI Colorized" else "Original B&W", style = MaterialTheme.typography.labelSmall) }
                        )
                        FilledTonalButton(
                            enabled = !colorizeBusy && pageSource != null,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            onClick = {
                                val src = pageSource ?: return@FilledTonalButton
                                if (colorManager.isModelReady(settings.activeColorModelId)) {
                                    colorizeBusy = true
                                    scope.launch {
                                        val bytes = src.loadPageBytes(currentPageIndex)
                                        colorManager.colorizePage(currentPageKey, bytes)
                                            .onSuccess { (_, diag) ->
                                                showColorized = true
                                                statusSnack = "Colorized in ${diag.inferenceMs}ms (${diag.executionProvider})"
                                            }
                                            .onFailure { err ->
                                                statusSnack = err.message ?: "Colorization failed"
                                            }
                                        colorizeBusy = false
                                    }
                                } else {
                                    onOpenColorizationStudio(currentPageKey) { src.loadPageBytes(currentPageIndex) }
                                }
                            }
                        ) {
                            Icon(AppIcons.Palette, null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(if (colorizeBusy) "Colorizing..." else "Colorize", style = MaterialTheme.typography.labelSmall)
                        }
                        chapterProgressMap[currentChapter.chapterId]?.takeIf { it.isRunning }?.let { prog ->
                            Text(
                                "Batch ${prog.completed}/${prog.total}",
                                color = Color(0xFF80CBC4),
                                style = MaterialTheme.typography.labelSmall,
                                modifier = Modifier.align(Alignment.CenterVertically)
                            )
                        }
                    }
                }
            }
        }

        statusSnack?.let { msg ->
            Surface(
                color = MaterialTheme.colorScheme.secondaryContainer,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 108.dp, start = 20.dp, end = 20.dp)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(msg, style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f, fill = false))
                    TextButton(onClick = { statusSnack = null }) { Text("OK") }
                }
            }
        }

        // Bottom Translucent HUD
        AnimatedVisibility(
            visible = hudVisible,
            enter = fadeIn() + slideInVertically { it },
            exit = fadeOut() + slideOutVertically { it },
            modifier = Modifier.align(Alignment.BottomCenter)
        ) {
            Surface(
                color = Color(0xD910141C),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.navigationBarsPadding().padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        IconButton(
                            enabled = currentChapterIdx > 0,
                            onClick = {
                                persistProgress(currentChapter, currentPageIndex)
                                currentChapterIdx--
                            }
                        ) {
                            Icon(AppIcons.ArrowBack, contentDescription = "Previous chapter", tint = Color.White)
                        }
                        Text("${currentPageIndex + 1}", color = Color.White, style = MaterialTheme.typography.labelMedium)
                        Slider(
                            value = currentPageIndex.toFloat(),
                            onValueChange = { currentPageIndex = it.toInt().coerceIn(0, (totalPages - 1).coerceAtLeast(0)) },
                            valueRange = 0f..(totalPages - 1).coerceAtLeast(1).toFloat(),
                            modifier = Modifier.weight(1f)
                        )
                        Text("$totalPages", color = Color(0xFFB5C4D8), style = MaterialTheme.typography.labelMedium)
                        IconButton(
                            enabled = currentChapterIdx < chapters.lastIndex,
                            onClick = {
                                persistProgress(currentChapter, currentPageIndex)
                                currentChapterIdx++
                            }
                        ) {
                            Icon(AppIcons.ArrowForward, contentDescription = "Next chapter", tint = Color.White)
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            AndroidReaderMode.entries.forEach { mode ->
                                FilterChip(
                                    selected = readerMode == mode,
                                    onClick = {
                                        readerMode = mode
                                        db.updateSettings(settings.copy(defaultReaderMode = mode.name))
                                    },
                                    label = {
                                        val short = when (mode) {
                                            AndroidReaderMode.WEBTOON -> "Webtoon"
                                            AndroidReaderMode.SINGLE_PAGE -> "Single"
                                            AndroidReaderMode.TWO_PAGE -> "Spread"
                                        }
                                        Text(short, style = MaterialTheme.typography.labelSmall)
                                    }
                                )
                            }
                            if (readerMode != AndroidReaderMode.WEBTOON) {
                                FilterChip(
                                    selected = direction == AndroidReadingDirection.RTL,
                                    onClick = {
                                        val nextDir = if (direction == AndroidReadingDirection.RTL) AndroidReadingDirection.LTR
                                        else AndroidReadingDirection.RTL
                                        direction = nextDir
                                        db.updateSettings(settings.copy(defaultDirection = nextDir.name))
                                    },
                                    label = { Text(direction.name, style = MaterialTheme.typography.labelSmall) }
                                )
                            }
                        }
                    }

                    // Brightness slider
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(AppIcons.Sun, null, tint = Color.White, modifier = Modifier.size(16.dp))
                        Slider(
                            value = if (brightnessOverride < 0f) 0.5f else brightnessOverride,
                            onValueChange = {
                                brightnessOverride = it.coerceIn(0.05f, 1f)
                                db.updateSettings(settings.copy(readerBrightness = brightnessOverride))
                            },
                            valueRange = 0.05f..1f,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = {
                            brightnessOverride = -1f
                            db.updateSettings(settings.copy(readerBrightness = -1f))
                        }) {
                            Text("Auto", color = Color.White, style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ZoomableReaderContainer(
    allowChildHorizontalDrag: Boolean,
    onTapZone: (Float) -> Unit,
    content: @Composable () -> Unit
) {
    var scale by remember { mutableFloatStateOf(1f) }
    var pan by remember { mutableStateOf(Offset.Zero) }
    var size by remember { mutableStateOf(IntSize.Zero) }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .onSizeChanged { size = it }
            .pointerInput(Unit) {
                detectTapGestures(
                    onDoubleTap = { tapOffset ->
                        if (scale > 1.05f) {
                            scale = 1f
                            pan = Offset.Zero
                        } else {
                            scale = 2.2f
                            if (size.width > 0 && size.height > 0) {
                                val c = Offset(size.width / 2f, size.height / 2f)
                                pan = (c - tapOffset) * 1.2f
                            }
                        }
                    },
                    onTap = { tapOffset ->
                        val relX = if (size.width > 0) tapOffset.x / size.width.toFloat() else 0.5f
                        onTapZone(relX)
                    }
                )
            }
            .pointerInput(allowChildHorizontalDrag) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    do {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val pointerCount = event.changes.count { it.pressed }
                        val zoomChange = event.calculateZoom()
                        val panChange = event.calculatePan()

                        if (pointerCount >= 2) {
                            val newScale = (scale * zoomChange).coerceIn(1f, 4.5f)
                            scale = newScale
                            if (newScale <= 1.01f) {
                                scale = 1f
                                pan = Offset.Zero
                            } else {
                                val maxX = (size.width * (newScale - 1f)) / 2f
                                val maxY = (size.height * (newScale - 1f)) / 2f
                                pan = Offset(
                                    x = (pan.x + panChange.x).coerceIn(-maxX, maxX),
                                    y = (pan.y + panChange.y).coerceIn(-maxY, maxY)
                                )
                            }
                            event.changes.forEach { if (it.positionChanged()) it.consume() }
                        } else if (scale > 1.02f) {
                            val maxX = (size.width * (scale - 1f)) / 2f
                            val maxY = (size.height * (scale - 1f)) / 2f
                            pan = Offset(
                                x = (pan.x + panChange.x).coerceIn(-maxX, maxX),
                                y = (pan.y + panChange.y).coerceIn(-maxY, maxY)
                            )
                            event.changes.forEach { if (it.positionChanged()) it.consume() }
                        }
                    } while (event.changes.any { it.pressed })
                }
            }
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
                translationX = pan.x
                translationY = pan.y
            }
    ) {
        content()
    }
}
