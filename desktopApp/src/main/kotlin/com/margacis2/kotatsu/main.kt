package com.margacis2.kotatsu

import androidx.compose.ui.window.Tray
import kotlinx.coroutines.async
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


private fun resolveStartupLogFile(): java.io.File {
    val homeDir = java.io.File(System.getProperty("user.home", "."), ".kotatsu-desktop.fork/logs")
    val ready = runCatching { (homeDir.exists() || homeDir.mkdirs()) && homeDir.canWrite() }.getOrDefault(false)
    return if (ready) {
        java.io.File(homeDir, "startup.log")
    } else {
        java.io.File(System.getProperty("java.io.tmpdir", "."), "kotatsu-startup.log")
    }
}

private fun appendStartupLog(message: String, error: Throwable? = null): java.io.File {
    val logFile = resolveStartupLogFile()
    runCatching {
        if (logFile.exists() && logFile.length() > 512L * 1024L) {
            logFile.writeText("")
        }
        val ts = java.time.LocalDateTime.now().toString()
        val sb = StringBuilder()
        sb.append("[$ts] ").appendLine(message)
        if (error != null) {
            val sw = java.io.StringWriter()
            error.printStackTrace(java.io.PrintWriter(sw))
            sb.appendLine(sw.toString())
        }
        logFile.appendText(sb.toString())
    }
    return logFile
}

private fun showStartupErrorDialog(title: String, error: Throwable, logFile: java.io.File) {
    runCatching {
        val detail = "${error::class.java.simpleName}: ${error.message ?: "No details"}"
        val msg = "Kotatsu-Redo (Fork) failed to start.\n\n$detail\n\n" +
            "Java: ${System.getProperty("java.version")} (${System.getProperty("os.arch")})\n" +
            "Runtime: ${System.getProperty("java.home")}\n" +
            "Diagnostic log saved to:\n${logFile.absolutePath}"
        javax.swing.JOptionPane.showMessageDialog(null, msg, title, javax.swing.JOptionPane.ERROR_MESSAGE)
    }
}

private fun installStartupDiagnostics() {
    val info = buildString {
        append("Startup v").append(AppUpdateChecker.CURRENT_VERSION)
        append(" | java=").append(System.getProperty("java.version"))
        append(" (").append(System.getProperty("java.vendor")).append(")")
        append(" | os=").append(System.getProperty("os.name"))
        append(" ").append(System.getProperty("os.arch"))
        append(" | java.home=").append(System.getProperty("java.home"))
        append(" | skiko=").append(System.getProperty("skiko.library.path", ""))
        append(" | dir=").append(System.getProperty("user.dir"))
    }
    appendStartupLog(info)
    Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
        val logFile = appendStartupLog("Uncaught exception on thread '${thread.name}'", throwable)
        if (thread.name.equals("main", ignoreCase = true) || thread.name.contains("AWT-EventQueue", ignoreCase = true)) {
            showStartupErrorDialog("Kotatsu-Redo (Fork) Error", throwable, logFile)
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
fun main(args: Array<String>) {
    installStartupDiagnostics()
    try {
        launchKotatsuApplication(args)
    } catch (t: Throwable) {
        val logFile = appendStartupLog("Fatal startup failure", t)
        showStartupErrorDialog("Kotatsu-Redo (Fork) Startup Failed", t, logFile)
        throw t
    }
}

@OptIn(ExperimentalComposeUiApi::class)
private fun launchKotatsuApplication(args: Array<String>) = application {
    val startMinimized = remember { args.any { it.equals("--minimized", ignoreCase = true) } }
    val splashAnimThread = remember { if (startMinimized) null else startNativeSplashAnimation() }
    var userStore by remember { mutableStateOf<UserDataStore?>(null) }
    var preloadedService by remember { mutableStateOf<MangaService?>(null) }
    var appSettings by remember { mutableStateOf(AppSettings()) }
    var startupStatus by remember { mutableStateOf("Loading library & settings...") }
    val windowState = rememberWindowState(
        width = 1280.dp,
        height = 820.dp
    )
    var isWindowVisible by remember { mutableStateOf(!startMinimized) }
    var awtWindowRef by remember { mutableStateOf<java.awt.Window?>(null) }

    fun restoreMainWindow() {
        windowState.isMinimized = false
        isWindowVisible = true
        java.awt.EventQueue.invokeLater {
            awtWindowRef?.apply {
                isVisible = true
                if (this is java.awt.Frame && (extendedState and java.awt.Frame.ICONIFIED != 0)) {
                    extendedState = java.awt.Frame.NORMAL
                }
                toFront()
                requestFocus()
            }
        }
    }


    var isReadingChapter by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            kotlinx.coroutines.coroutineScope {
                val storeDeferred = async { UserDataStore() }
                val serviceDeferred = async { MangaService() }
                val loadedStore = storeDeferred.await()
                val loadedSettings = loadedStore.getSettings()
                userStore = loadedStore
                appSettings = loadedSettings
                val inSeason = isChristmasSeason()
                val normalizedSettings = when {
                    // Auto-revert once Christmas season ends (after Jan 5)
                    loadedSettings.appThemeMode == AppThemeMode.CHRISTMAS.name && !inSeason -> {
                        loadedSettings.copy(appThemeMode = loadedSettings.previousThemeMode.ifBlank { AppThemeMode.DARK.name })
                    }
                    // Auto-enable Christmas theme once in December (user can switch back anytime)
                    inSeason && !loadedSettings.christmasAutoOffered2026 -> {
                        loadedSettings.copy(
                            previousThemeMode = loadedSettings.appThemeMode,
                            appThemeMode = AppThemeMode.CHRISTMAS.name,
                            christmasAutoOffered2026 = true
                        )
                    }
                    else -> loadedSettings
                }
                if (normalizedSettings != loadedSettings) {
                    loadedStore.updateSettings(normalizedSettings)
                }
                appSettings = normalizedSettings
                // Restore saved window geometry
                val w = normalizedSettings.windowWidth.coerceIn(420, 3840)
                val h = normalizedSettings.windowHeight.coerceIn(420, 2160)
                windowState.size = androidx.compose.ui.unit.DpSize(w.dp, h.dp)
                if (normalizedSettings.windowX >= 0 && normalizedSettings.windowY >= 0) {
                    windowState.position = androidx.compose.ui.window.WindowPosition(
                        normalizedSettings.windowX.dp,
                        normalizedSettings.windowY.dp
                    )
                }

                startupStatus = "Initializing manga sources..."
                val loadedService = serviceDeferred.await().apply {
                    applyNetworkSettings(normalizedSettings)
                }
                preloadedService = loadedService
                // Initialize Coil ImageLoader ONCE at startup instead of on every recomposition
                SingletonImageLoader.setSafe { context ->
                    val cacheDir = File(System.getProperty("user.home"), ".kotatsu-desktop.fork/image_cache").apply { mkdirs() }
                    val cacheBytes = normalizedSettings.imageCacheSizeMb.coerceIn(128, 4096).toLong() * 1024L * 1024L
                    ImageLoader.Builder(context)
                        .maxBitmapSize(Size.ORIGINAL)
                        .components {
                            add(OkHttpNetworkFetcherFactory(callFactory = { loadedService.imageHttpClient }))
                        }
                        .memoryCache {
                            MemoryCache.Builder()
                                .maxSizePercent(context, 0.25)
                                .build()
                        }
                        .diskCache {
                            DiskCache.Builder()
                                .directory(cacheDir.toOkioPath())
                                .maxSizeBytes(cacheBytes)
                                .build()
                        }
                        .build()
                }
            }
        }
    }


    val appIcon = rememberIcoPainter("app_icon.ico")

    // On Windows with undecorated = true, Maximized gives true borderless fullscreen without AWT exclusive-mode lockups!
    var isWindowMaximized by remember { mutableStateOf(false) }
    var isTrueFullscreen by remember { mutableStateOf(false) }
    var savedFloatingPos by remember { mutableStateOf(windowState.position) }
    var savedFloatingSize by remember { mutableStateOf(windowState.size) }
    val isBorderlessFullscreen = isWindowMaximized || isTrueFullscreen

    val trayState = androidx.compose.ui.window.rememberTrayState()
    LaunchedEffect(trayState, appSettings.runInBackgroundTray, startMinimized) {
        DesktopNotifier.composeTrayState = if (appSettings.runInBackgroundTray || startMinimized) trayState else null
    }

    if (appSettings.runInBackgroundTray || startMinimized) {
        val fallbackTrayIcon = androidx.compose.ui.graphics.vector.rememberVectorPainter(Icons.AutoMirrored.Rounded.MenuBook)
        Tray(
            state = trayState,
            icon = appIcon ?: fallbackTrayIcon,
            tooltip = "Kotatsu-Redo (Fork) (Background Updates Active)",
            onAction = { restoreMainWindow() },
            menu = {
                Item("Open Kotatsu-Redo (Fork)", onClick = { restoreMainWindow() })
                Separator()
                Item("Quit Completely", onClick = {
                    exitApplication()
                    kotlin.system.exitProcess(0)
                })
            }
        )
    }

    Window(
        visible = isWindowVisible,
        onCloseRequest = {
            if (appSettings.runInBackgroundTray) {
                isWindowVisible = false
            } else {
                exitApplication()
            }
        },
        state = windowState,
        undecorated = true,
        icon = appIcon,
        title = "Kotatsu-Redo (Fork)",
    ) {
        SideEffect { awtWindowRef = window }
        var availableAppUpdate by remember { mutableStateOf<AppReleaseInfo?>(null) }
        var showAppUpdateDialog by remember { mutableStateOf(false) }
        var isInstallingUpdate by remember { mutableStateOf(false) }
        var updateInstallStatus by remember { mutableStateOf("") }
        val appUpdateScope = rememberCoroutineScope()

        LaunchedEffect(windowState.size, windowState.position, isBorderlessFullscreen) {
            if (!isBorderlessFullscreen && userStore != null) {
                delay(600L)
                val w = windowState.size.width.value.toInt().coerceIn(420, 3840)
                val h = windowState.size.height.value.toInt().coerceIn(420, 2160)
                val x = windowState.position.x.value.toInt()
                val y = windowState.position.y.value.toInt()
                if (w != appSettings.windowWidth || h != appSettings.windowHeight || x != appSettings.windowX || y != appSettings.windowY) {
                    val updated = appSettings.copy(windowWidth = w, windowHeight = h, windowX = x, windowY = y)
                    appSettings = updated
                    userStore?.updateSettings(updated)
                }
            }
        }


        fun applyMaximizedBounds(fullscreen: Boolean) {
            val ge = java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment()
            val screenConfig = window.graphicsConfiguration ?: ge.defaultScreenDevice.defaultConfiguration
            val bounds = if (fullscreen) {
                screenConfig.bounds
            } else {
                // Respects Windows taskbar cleanly without AWT undecorated bugs
                val insets = java.awt.Toolkit.getDefaultToolkit().getScreenInsets(screenConfig)
                val b = screenConfig.bounds
                java.awt.Rectangle(
                    b.x + insets.left,
                    b.y + insets.top,
                    b.width - insets.left - insets.right,
                    b.height - insets.top - insets.bottom
                )
                ge.maximumWindowBounds
            }
            windowState.position = androidx.compose.ui.window.WindowPosition(bounds.x.dp, bounds.y.dp)
            windowState.size = androidx.compose.ui.unit.DpSize(bounds.width.dp, bounds.height.dp)
            window.setBounds(bounds.x, bounds.y, bounds.width, bounds.height)
        }

        fun toggleMaximizeWindow() {
            if (isWindowMaximized || isTrueFullscreen) {
                isWindowMaximized = false
                isTrueFullscreen = false
                windowState.position = savedFloatingPos
                windowState.size = savedFloatingSize
            } else {
                savedFloatingPos = windowState.position
                savedFloatingSize = windowState.size
                isWindowMaximized = true
                applyMaximizedBounds(fullscreen = false)
            }
        }

        fun toggleTrueFullscreen() {
            if (isTrueFullscreen) {
                isTrueFullscreen = false
                if (isWindowMaximized) {
                    applyMaximizedBounds(fullscreen = false)
                } else {
                    windowState.position = savedFloatingPos
                    windowState.size = savedFloatingSize
                }
            } else {
                if (!isWindowMaximized) {
                    savedFloatingPos = windowState.position
                    savedFloatingSize = windowState.size
                }
                isTrueFullscreen = true
                applyMaximizedBounds(fullscreen = true)
            }
        }




        LaunchedEffect(Unit) {
            if (appSettings.checkAppUpdatesOnStartup) {
                val update = AppUpdateChecker.checkForUpdate().getOrNull()
                if (update != null && update.versionTag != appSettings.skippedAppVersion) {
                    availableAppUpdate = update
                    DesktopNotifier.notifyNewChapters(
                        title = "Kotatsu-Redo (Fork) Update Available",
                        message = "${update.title} (${update.versionTag}) is ready to download!"
                    )
                }
            }
        }

        val rootFocusRequester = remember { FocusRequester() }
        LaunchedEffect(isBorderlessFullscreen) {
            runCatching { rootFocusRequester.requestFocus() }
        }

        val activeThemeMode = remember(appSettings.appThemeMode, appSettings.darkTheme) {
            runCatching { AppThemeMode.valueOf(appSettings.appThemeMode) }
                .getOrDefault(if (appSettings.darkTheme) AppThemeMode.DARK else AppThemeMode.LIGHT)
        }
        MaterialTheme(
            colorScheme = resolveColorScheme(activeThemeMode, appSettings)
        ) {
            Surface(
                modifier = Modifier
                    .fillMaxSize()
                    .focusRequester(rootFocusRequester)
                    .focusable()
                    .onPreviewKeyEvent { event ->
                        if (event.type == KeyEventType.KeyDown) {
                            when {
                                event.key == Key.F11 -> {
                                    toggleTrueFullscreen()
                                    true
                                }
                                event.key == Key.Escape && isTrueFullscreen -> {
                                    toggleTrueFullscreen()
                                    true
                                }
                                else -> false
                            }
                        } else {
                            false
                        }
                    },
                color = MaterialTheme.colorScheme.background
            ) {
            LaunchedEffect(Unit) {
                    withFrameNanos { } // Wait until Compose renders frame 1
                    splashAnimThread?.interrupt()
                    runCatching { java.awt.SplashScreen.getSplashScreen()?.close() }
                }

                Box(modifier = Modifier.fillMaxSize()) {
                    Column(modifier = Modifier.fillMaxSize()) {
                        //Dark Title Bar
                        if (!isTrueFullscreen) {
                            var lastTitleClickMillis by remember { mutableStateOf(0L) }
                            val titleBarContent: @Composable () -> Unit = {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(34.dp)
                                        .background(MaterialTheme.colorScheme.surfaceContainer)
                                        .padding(horizontal = 12.dp)
                                        .onPointerEvent(
                                            eventType = PointerEventType.Press,
                                            pass = androidx.compose.ui.input.pointer.PointerEventPass.Initial
                                        ) { event ->
                                            if (event.buttons.isPrimaryPressed) {
                                                val now = System.currentTimeMillis()
                                                if (now - lastTitleClickMillis in 40L..350L) {
                                                    lastTitleClickMillis = 0L
                                                    toggleMaximizeWindow()
                                                } else {
                                                    lastTitleClickMillis = now
                                                }
                                            }
                                        },
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Box(
                                        modifier = Modifier.size(width = 24.dp, height = 24.dp),
                                        contentAlignment = Alignment.BottomStart
                                    ) {
                                        if (appIcon != null) {
                                            Image(
                                                painter = appIcon,
                                                contentDescription = "Kotatsu-Redo (Fork) Logo",
                                                modifier = Modifier.size(18.dp).clip(RoundedCornerShape(4.dp))
                                            )
                                        } else {
                                            Icon(
                                                imageVector = Icons.AutoMirrored.Rounded.MenuBook,
                                                contentDescription = "Kotatsu-Redo (Fork) Logo",
                                                tint = MaterialTheme.colorScheme.primary,
                                                modifier = Modifier.size(18.dp)
                                            )
                                        }
                                        if (activeThemeMode == AppThemeMode.CHRISTMAS) {
                                            SantaHatBadge(
                                                modifier = Modifier
                                                    .size(13.dp)
                                                    .align(Alignment.TopEnd)
                                                    .offset(x = (-6).dp, y = 0.dp)
                                            )
                                        }
                                    }
                                    Text(
                                        text = "Kotatsu-Redo (Fork)",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.weight(1f)
                                    )
                                    IconButton(
                                        onClick = { windowState.isMinimized = true },
                                        modifier = Modifier.size(28.dp)
                                    ) {
                                        Icon(Icons.Rounded.Remove, contentDescription = "Minimize", modifier = Modifier.size(16.dp))
                                    }
                                    IconButton(
                                        onClick = { toggleMaximizeWindow() },
                                        modifier = Modifier.size(28.dp)
                                    ) {
                                        Icon(
                                            imageVector = if (isWindowMaximized) {
                                                Icons.Rounded.FilterNone
                                            } else {
                                                Icons.Rounded.CropSquare
                                            },
                                            contentDescription = if (isWindowMaximized) "Restore" else "Maximize",
                                            modifier = Modifier.size(15.dp)
                                        )
                                    }
                                    IconButton(
                                        onClick = {
                                            if (appSettings.runInBackgroundTray) isWindowVisible = false else exitApplication()
                                        },
                                        modifier = Modifier.size(28.dp)
                                    ) {
                                        Icon(Icons.Rounded.Close, contentDescription = "Close", modifier = Modifier.size(16.dp))
                                    }
                                }
                            }
                            if (isWindowMaximized) {
                                titleBarContent()
                            } else {
                                WindowDraggableArea {
                                    titleBarContent()
                                }
                            }
                        }

                    availableAppUpdate?.let { update ->
                        Surface(
                            color = MaterialTheme.colorScheme.primaryContainer,
                            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Icon(Icons.Rounded.SystemUpdateAlt, contentDescription = null)
                                Text(
                                    text = "New update available: ${update.title} (${update.versionTag})",
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.weight(1f)
                                )
                                TextButton(onClick = { showAppUpdateDialog = true }) {
                                    Text("What's New")
                                }
                                if (isInstallingUpdate) {
                                    Text(
                                        text = updateInstallStatus,
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.Bold
                                    )
                                } else {
                                    Button(
                                        onClick = {
                                            isInstallingUpdate = true
                                            appUpdateScope.launch {
                                                AppUpdateChecker.downloadAndInstallUpdate(update) { _, status ->
                                                    updateInstallStatus = status
                                                }.onSuccess {
                                                    isWindowVisible = false
                                                    appSettings = appSettings.copy(runInBackgroundTray = false)
                                                    exitApplication()
                                                    kotlin.system.exitProcess(0)
                                                }.onFailure {
                                                    isInstallingUpdate = false
                                                    openUrlCrossPlatform(update.releasePageUrl)
                                                }
                                            }
                                        }
                                    ) {
                                        Text("Install & Restart")
                                    }
                                }
                                IconButton(
                                    onClick = { availableAppUpdate = null },
                                    modifier = Modifier.size(28.dp)
                                ) {
                                    Icon(Icons.Rounded.Close, contentDescription = "Dismiss", modifier = Modifier.size(16.dp))
                                }
                            }
                        }
                    }

                    Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                        val readyPair = if (userStore != null && preloadedService != null) {
                            userStore!! to preloadedService!!
                        } else null
                        androidx.compose.animation.Crossfade(
                            targetState = readyPair,
                            animationSpec = androidx.compose.animation.core.tween(durationMillis = 220),
                            label = "StartupCrossfade"
                        ) { pair ->
                            if (pair == null) {
                                AppSplashScreen(
                                    appIcon = appIcon,
                                    statusText = startupStatus
                                )
                            } else {
                                KotatsuApp(
                                    userStore = pair.first,
                                    preloadedService = pair.second,
                                    appSettings = appSettings,
                                    isFullscreen = isBorderlessFullscreen,
                                    onToggleFullscreen = { toggleTrueFullscreen() },
                                    onReadingStateChanged = { isReadingChapter = it },
                                    onSettingsChanged = { updated ->
                                        pair.first.updateSettings(updated)
                                        appSettings = updated
                                    }
                                )
                            }
                        }
                    }

                    }
                    // Edge & Corner Resize Handles when floating (not maximized/fullscreen)
                    if (!isWindowMaximized && !isTrueFullscreen) {
                        val edgeSize = 7.dp
                        val minW = 420.dp
                        val minH = 420.dp

                        // Right edge
                        Box(
                            modifier = Modifier
                                .align(Alignment.CenterEnd)
                                .fillMaxHeight()
                                .width(edgeSize)
                                .pointerInput(Unit) {
                                    detectDragGestures { change, dragAmount ->
                                        change.consume()
                                        val newW = (windowState.size.width + dragAmount.x.toDp()).coerceAtLeast(minW)
                                        windowState.size = windowState.size.copy(width = newW)
                                    }
                                }
                        )
                        // Bottom edge
                        Box(
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .fillMaxWidth()
                                .height(edgeSize)
                                .pointerInput(Unit) {
                                    detectDragGestures { change, dragAmount ->
                                        change.consume()
                                        val newH = (windowState.size.height + dragAmount.y.toDp()).coerceAtLeast(minH)
                                        windowState.size = windowState.size.copy(height = newH)
                                    }
                                }
                        )
                        // Bottom-Right corner
                        Box(
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .size(14.dp)
                                .pointerInput(Unit) {
                                    detectDragGestures { change, dragAmount ->
                                        change.consume()
                                        val newW = (windowState.size.width + dragAmount.x.toDp()).coerceAtLeast(minW)
                                        val newH = (windowState.size.height + dragAmount.y.toDp()).coerceAtLeast(minH)
                                        windowState.size = androidx.compose.ui.unit.DpSize(newW, newH)
                                    }
                                }
                        )
                        // Left edge
                        Box(
                            modifier = Modifier
                                .align(Alignment.CenterStart)
                                .fillMaxHeight()
                                .width(edgeSize)
                                .pointerInput(Unit) {
                                    detectDragGestures { change, dragAmount ->
                                        change.consume()
                                        val dx = dragAmount.x.toDp()
                                        val newW = (windowState.size.width - dx).coerceAtLeast(minW)
                                        if (newW > minW) {
                                            windowState.size = windowState.size.copy(width = newW)
                                            windowState.position = androidx.compose.ui.window.WindowPosition(
                                                x = windowState.position.x + dx,
                                                y = windowState.position.y
                                            )
                                        }
                                    }
                                }
                        )
//                        // Top edge
//                        Box(
//                            modifier = Modifier
//                                .align(Alignment.TopCenter)
//                                .fillMaxWidth()
//                                .height(edgeSize)
//                                .pointerInput(Unit) {
//                                    detectDragGestures { change, dragAmount ->
//                                        change.consume()
//                                        val dy = dragAmount.y.toDp()
//                                        val newH = (windowState.size.height - dy).coerceAtLeast(minH)
//                                        if (newH > minH) {
//                                            windowState.size = windowState.size.copy(height = newH)
//                                            windowState.position = androidx.compose.ui.window.WindowPosition(
//                                                x = windowState.position.x,
//                                                y = windowState.position.y + dy
//                                            )
//                                        }
//                                    }
//                                }
//                        )
                    }

                }
            AnimatedVisibility(
                visible = appSettings.christmasSnowEnabled && !isReadingChapter,
                enter = fadeIn(animationSpec = androidx.compose.animation.core.tween(durationMillis = 500)),
                exit = fadeOut(animationSpec = androidx.compose.animation.core.tween(durationMillis = 450))
            ) {
                ChristmasSnowOverlay()
            }
        }
                availableAppUpdate?.takeIf { showAppUpdateDialog }?.let { update ->
                    AlertDialog(
                        onDismissRequest = { showAppUpdateDialog = false },
                        title = {
                            Column {
                                Text(update.title, style = MaterialTheme.typography.titleLarge)
                                Text(
                                    text = "Current: v${AppUpdateChecker.CURRENT_VERSION} → Latest: ${update.versionTag}",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                        },
                        text = {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 360.dp)
                                    .verticalScroll(rememberScrollState()),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    text = update.changelog.ifBlank { "Bug fixes and performance improvements." },
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }
                        },
                        confirmButton = {
                            if (isInstallingUpdate) {
                                Text(
                                    text = updateInstallStatus,
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.padding(end = 8.dp)
                                )
                            } else {
                                Button(
                                    onClick = {
                                        isInstallingUpdate = true
                                        appUpdateScope.launch {
                                            AppUpdateChecker.downloadAndInstallUpdate(update) { _, status ->
                                                updateInstallStatus = status
                                            }.onSuccess {
                                                isWindowVisible = false
                                                appSettings = appSettings.copy(runInBackgroundTray = false)
                                                showAppUpdateDialog = false
                                                exitApplication()
                                                kotlin.system.exitProcess(0)
                                            }.onFailure {
                                                isInstallingUpdate = false
                                                openUrlCrossPlatform(update.releasePageUrl)
                                                showAppUpdateDialog = false
                                            }
                                        }
                                    }
                                ) {
                                    Text("Install & Restart")
                                }
                            }
                        },
                        dismissButton = {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                TextButton(
                                    onClick = {
                                        val updated = appSettings.copy(skippedAppVersion = update.versionTag)
                                        userStore?.updateSettings(updated)
                                        appSettings = updated
                                        availableAppUpdate = null
                                        showAppUpdateDialog = false
                                    }
                                ) {
                                    Text("Skip Version")
                                }
                                TextButton(onClick = { showAppUpdateDialog = false }) {
                                    Text("Later")
                                }
                            }
                        }
                    )
                }

                }
            }

}
