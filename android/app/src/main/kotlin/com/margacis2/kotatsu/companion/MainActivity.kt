package com.margacis2.kotatsu.companion

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.margacis2.kotatsu.android.core.common.AndroidChapterEntity
import com.margacis2.kotatsu.android.core.common.AndroidMangaEntity
import com.margacis2.kotatsu.android.core.design.AppIcons
import com.margacis2.kotatsu.android.core.design.KotatsuAndroidTheme
import com.margacis2.kotatsu.android.core.design.LocalThemeExtras
import com.margacis2.kotatsu.android.core.design.effectiveAnimDuration
import com.margacis2.kotatsu.android.feature.ai.ColorizationStudioScreen
import com.margacis2.kotatsu.android.feature.bookmarks.BookmarksScreen
import com.margacis2.kotatsu.android.feature.categories.CategoriesScreen
import com.margacis2.kotatsu.android.feature.devices.DevicesScreen
import com.margacis2.kotatsu.android.feature.devices.QrScannerScreen
import com.margacis2.kotatsu.android.feature.discovery.DiscoveryScreen
import com.margacis2.kotatsu.android.feature.downloads.DownloadsScreen
import com.margacis2.kotatsu.android.feature.history.HistoryScreen
import com.margacis2.kotatsu.android.feature.home.HomeScreen
import com.margacis2.kotatsu.android.feature.library.LibraryScreen
import com.margacis2.kotatsu.android.feature.mangadetails.MangaDetailsScreen
import com.margacis2.kotatsu.android.feature.reader.ReaderScreen
import com.margacis2.kotatsu.android.feature.search.SearchScreen
import com.margacis2.kotatsu.android.feature.settings.AboutScreen
import com.margacis2.kotatsu.android.feature.settings.SettingsScreen
import kotlinx.coroutines.launch

sealed interface AppRoute {
    data object Home : AppRoute
    data object Discover : AppRoute
    data object Library : AppRoute
    data object History : AppRoute
    data object Settings : AppRoute
    data class Search(val initialQuery: String = "") : AppRoute
    data class MangaDetails(val mangaId: Long) : AppRoute
    data class Reader(val mangaId: Long, val chapterId: Long, val pageIndex: Int) : AppRoute
    data object Downloads : AppRoute
    data object Bookmarks : AppRoute
    data object Categories : AppRoute
    data object Devices : AppRoute
    data object QrScanner : AppRoute
    data class AiStudio(val initialTab: Int = 0) : AppRoute
    data object About : AppRoute
}

class MainActivity : ComponentActivity() {
    @Volatile
    private var readerVolumeKeyHandler: ((Int) -> Boolean)? = null

    fun setReaderVolumeKeyHandler(handler: ((Int) -> Boolean)?) {
        readerVolumeKeyHandler = handler
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val handler = readerVolumeKeyHandler
        if (handler != null && (event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || event.keyCode == KeyEvent.KEYCODE_VOLUME_UP)) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                val delta = if (event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) 1 else -1
                if (handler(delta)) return true
            } else if (event.action == KeyEvent.ACTION_UP || event.repeatCount > 0) {
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val app = application as KotatsuAndroidApp
        setContent {
            val settings by app.database.settings.collectAsState()
            KotatsuAndroidTheme(settings = settings, imageLoader = app.imageLoader) {
                KotatsuAndroidRoot(
                    app = app,
                    onBindReaderVolumeKeyHandler = ::setReaderVolumeKeyHandler
                )
            }
        }
    }
}

@Composable
private fun KotatsuAndroidRoot(
    app: KotatsuAndroidApp,
    onBindReaderVolumeKeyHandler: (((Int) -> Boolean)?) -> Unit
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    var lastCrashReport by remember { mutableStateOf(app.readLastCrashReport()) }
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
        onResult = { }
    )
    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
    val settings by app.database.settings.collectAsState()
    val downloadTasks by app.database.downloadTasks.collectAsState()
    val transfers by app.database.transfers.collectAsState()

    LaunchedEffect(settings.autoSyncEnabled, settings.syncTargetModeName, settings.cloudSyncEnabled) {
        if (settings.autoSyncEnabled && settings.syncTargetMode != com.margacis2.kotatsu.android.core.common.AndroidSyncTargetMode.LOCAL_ONLY) {
            val activePc = app.database.pairedPcs.value.firstOrNull { it.isActive }
            if (activePc != null) {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    runCatching { app.transferManager.api.syncProgressWithPc(activePc) }
                    if (settings.cloudSyncDeviceEncryptedShare) {
                        runCatching { app.transferManager.api.pullEncryptedBundleFromPc(activePc) }
                    }
                }
            }
            if (settings.cloudSyncEnabled) {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    runCatching {
                        com.margacis2.kotatsu.android.core.sync.AndroidCloudSyncClient(app.database)
                            .syncAll(app.transferManager.api)
                    }
                }
            }
        }
    }

    val backStack = remember { mutableStateListOf<AppRoute>(AppRoute.Home) }
    val currentRoute = backStack.lastOrNull() ?: AppRoute.Home
    var pendingScannedQrUri by remember { mutableStateOf<String?>(null) }

    fun navigateTo(route: AppRoute, asRootTab: Boolean = false) {
        if (asRootTab) {
            backStack.clear()
            backStack.add(route)
        } else if (backStack.lastOrNull() != route) {
            backStack.add(route)
        }
    }

    fun popBack() {
        if (backStack.size > 1) {
            backStack.removeAt(backStack.lastIndex)
        }
    }

    BackHandler(enabled = backStack.size > 1) {
        popBack()
    }

    val openDetails: (AndroidMangaEntity) -> Unit = { manga ->
        app.database.upsertManga(manga)
        navigateTo(AppRoute.MangaDetails(manga.mangaId))
    }

    val openReader: (AndroidMangaEntity, AndroidChapterEntity, Int) -> Unit = { manga, ch, page ->
        app.database.upsertMangaAndChapter(manga, ch)
        navigateTo(AppRoute.Reader(manga.mangaId, ch.chapterId, page))
    }

    val activeQueueBadge = downloadTasks.count { it.state in setOf("QUEUED", "DOWNLOADING") } +
        transfers.count { it.state in setOf("QUEUED", "TRANSFERRING") }

    val primaryTabRoute: AppRoute? = when (currentRoute) {
        AppRoute.Home, AppRoute.Discover, AppRoute.Library, AppRoute.History, AppRoute.Settings -> currentRoute
        else -> null
    }
    val hideChrome = currentRoute is AppRoute.Reader || currentRoute is AppRoute.QrScanner

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val useRail = maxWidth >= 600.dp
        val navContainerColor = LocalThemeExtras.current.navBarColor
        val animDuration = effectiveAnimDuration(settings, context)

        Scaffold(
            bottomBar = {
                if (!hideChrome && !useRail && primaryTabRoute != null) {
                    NavigationBar(containerColor = navContainerColor) {
                        NavigationBarItem(
                            selected = currentRoute == AppRoute.Home,
                            onClick = { navigateTo(AppRoute.Home, asRootTab = true) },
                            icon = { Icon(AppIcons.Home, "Home") },
                            label = { Text("Home") }
                        )
                        NavigationBarItem(
                            selected = currentRoute == AppRoute.Discover,
                            onClick = { navigateTo(AppRoute.Discover, asRootTab = true) },
                            icon = { Icon(AppIcons.Discover, "Browse") },
                            label = { Text("Browse") }
                        )
                        NavigationBarItem(
                            selected = currentRoute == AppRoute.Library,
                            onClick = { navigateTo(AppRoute.Library, asRootTab = true) },
                            icon = { Icon(AppIcons.Library, "Library") },
                            label = { Text("Library") }
                        )
                        NavigationBarItem(
                            selected = currentRoute is AppRoute.AiStudio,
                            onClick = { navigateTo(AppRoute.AiStudio()) },
                            icon = { Icon(AppIcons.Palette, "AI Studio") },
                            label = { Text("AI", maxLines = 1, softWrap = false) }
                        )
                        NavigationBarItem(
                            selected = currentRoute == AppRoute.Settings,
                            onClick = { navigateTo(AppRoute.Settings, asRootTab = true) },
                            icon = { Icon(AppIcons.Settings, "Settings") },
                            label = { Text("Settings") }
                        )
                    }
                }
            }
        ) { scaffoldPadding ->
            Row(modifier = Modifier.fillMaxSize().padding(if (hideChrome) PaddingValues(0.dp) else scaffoldPadding)) {
                if (!hideChrome && useRail) {
                    NavigationRail(containerColor = navContainerColor) {
                        Column(
                            modifier = Modifier.fillMaxHeight().verticalScroll(rememberScrollState()),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                        NavigationRailItem(
                            selected = currentRoute == AppRoute.Home,
                            onClick = { navigateTo(AppRoute.Home, asRootTab = true) },
                            icon = { Icon(AppIcons.Home, "Home") },
                            label = { Text("Home") }
                        )
                        NavigationRailItem(
                            selected = currentRoute == AppRoute.Discover,
                            onClick = { navigateTo(AppRoute.Discover, asRootTab = true) },
                            icon = { Icon(AppIcons.Discover, "Browse") },
                            label = { Text("Browse") }
                        )
                        NavigationRailItem(
                            selected = currentRoute == AppRoute.Library,
                            onClick = { navigateTo(AppRoute.Library, asRootTab = true) },
                            icon = { Icon(AppIcons.Library, "Library") },
                            label = { Text("Library") }
                        )
                        NavigationRailItem(
                            selected = currentRoute == AppRoute.History,
                            onClick = { navigateTo(AppRoute.History, asRootTab = true) },
                            icon = { Icon(AppIcons.History, "History") },
                            label = { Text("History") }
                        )
                        NavigationRailItem(
                            selected = currentRoute == AppRoute.Downloads,
                            onClick = { navigateTo(AppRoute.Downloads) },
                            icon = {
                                BadgedBox(badge = { if (activeQueueBadge > 0) Badge { Text("$activeQueueBadge") } }) {
                                    Icon(AppIcons.Download, "Downloads")
                                }
                            },
                            label = { Text("Queue") }
                        )
                        NavigationRailItem(
                            selected = currentRoute is AppRoute.AiStudio,
                            onClick = { navigateTo(AppRoute.AiStudio()) },
                            icon = { Icon(AppIcons.Palette, "AI") },
                            label = { Text("AI") }
                        )
                        NavigationRailItem(
                            selected = currentRoute == AppRoute.Devices,
                            onClick = { navigateTo(AppRoute.Devices) },
                            icon = { Icon(AppIcons.Desktop, "Sync") },
                            label = { Text("Sync") }
                        )
                        NavigationRailItem(
                            selected = currentRoute == AppRoute.Settings,
                            onClick = { navigateTo(AppRoute.Settings, asRootTab = true) },
                            icon = { Icon(AppIcons.Settings, "Settings") },
                            label = { Text("Settings") }
                        )
                        }
                    }
                }

                Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
                    Column(modifier = Modifier.fillMaxSize()) {
                        lastCrashReport?.let { crashText ->
                            Surface(
                                color = MaterialTheme.colorScheme.errorContainer,
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                                shape = androidx.compose.foundation.shape.RoundedCornerShape(12.dp)
                            ) {
                                Column(
                                    modifier = Modifier.padding(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Text(
                                        "Recovered from an unexpected error",
                                        style = MaterialTheme.typography.titleSmall,
                                        color = MaterialTheme.colorScheme.onErrorContainer
                                    )
                                    Text(
                                        crashText.lineSequence().firstOrNull { it.startsWith("Error:") } ?: crashText.take(140),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onErrorContainer,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        TextButton(onClick = {
                                            app.database.updateSettings(
                                                app.database.settings.value.copy(
                                                    selectedBrowseLanguages = emptySet(),
                                                    recentSourceNames = emptyList()
                                                )
                                            )
                                            app.clearLastCrashReport()
                                            lastCrashReport = null
                                        }) { Text("Reset Browse Filters") }
                                        TextButton(onClick = {
                                            clipboard.setText(AnnotatedString(crashText))
                                        }) { Text("Copy Log") }
                                        TextButton(onClick = {
                                            app.clearLastCrashReport()
                                            lastCrashReport = null
                                        }) { Text("Dismiss") }
                                    }
                                }
                            }
                        }
                        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    Crossfade(
                        targetState = currentRoute,
                        animationSpec = tween(durationMillis = animDuration),
                        label = "route_crossfade"
                    ) { route ->
                        when (route) {
                            AppRoute.Home -> HomeScreen(
                                db = app.database,
                                mangaRepo = app.mangaRepo,
                                transferManager = app.transferManager,
                                colorManager = app.colorManager,
                                onOpenMangaDetails = openDetails,
                                onOpenReader = openReader,
                                onOpenSearch = { navigateTo(AppRoute.Search()) },
                                onOpenDiscover = { navigateTo(AppRoute.Discover, asRootTab = true) },
                                onOpenDevices = { navigateTo(AppRoute.Devices) },
                                onOpenDownloads = { navigateTo(AppRoute.Downloads) },
                                onOpenHistory = { navigateTo(AppRoute.History, asRootTab = true) },
                                onOpenBookmarks = { navigateTo(AppRoute.Bookmarks) }
                            )

                            AppRoute.Discover -> DiscoveryScreen(
                                db = app.database,
                                mangaRepo = app.mangaRepo,
                                onOpenMangaDetails = openDetails,
                                onOpenGlobalSearch = { navigateTo(AppRoute.Search()) }
                            )

                            AppRoute.Library -> LibraryScreen(
                                db = app.database,
                                downloadRepo = app.downloadRepo,
                                transferManager = app.transferManager,
                                colorManager = app.colorManager,
                                onOpenMangaDetails = openDetails,
                                onManageCategories = { navigateTo(AppRoute.Categories) },
                                onOpenDownloads = { navigateTo(AppRoute.Downloads) }
                            )

                            AppRoute.History -> HistoryScreen(
                                db = app.database,
                                onOpenMangaDetails = openDetails,
                                onOpenReader = openReader,
                                onBack = if (!useRail) ::popBack else null
                            )

                            is AppRoute.Search -> SearchScreen(
                                initialQuery = route.initialQuery,
                                db = app.database,
                                mangaRepo = app.mangaRepo,
                                onOpenMangaDetails = openDetails,
                                onBack = ::popBack
                            )

                            is AppRoute.MangaDetails -> MangaDetailsScreen(
                                mangaId = route.mangaId,
                                db = app.database,
                                mangaRepo = app.mangaRepo,
                                downloadRepo = app.downloadRepo,
                                transferManager = app.transferManager,
                                colorManager = app.colorManager,
                                onBack = ::popBack,
                                onOpenReader = openReader,
                                onOpenRelatedManga = openDetails,
                                onOpenSourceMigrationSearch = { title -> navigateTo(AppRoute.Search(title)) }
                            )

                            is AppRoute.Reader -> ReaderScreen(
                                mangaId = route.mangaId,
                                initialChapterId = route.chapterId,
                                initialPageIndex = route.pageIndex,
                                db = app.database,
                                networkStack = app.networkStack,
                                mangaRepo = app.mangaRepo,
                                colorManager = app.colorManager,
                                panelDetector = app.panelDetector,
                                translationManager = app.translationManager,
                                onOpenTranslationModels = { navigateTo(AppRoute.AiStudio(initialTab = 2)) },
                                onRegisterVolumeKeyHandler = onBindReaderVolumeKeyHandler,
                                onClose = ::popBack
                            )

                            AppRoute.Downloads -> DownloadsScreen(
                                db = app.database,
                                downloadRepo = app.downloadRepo,
                                transferManager = app.transferManager,
                                onBack = ::popBack
                            )

                            AppRoute.Bookmarks -> BookmarksScreen(
                                db = app.database,
                                onOpenReader = openReader,
                                onOpenMangaDetails = openDetails,
                                onBack = ::popBack
                            )

                            AppRoute.Categories -> CategoriesScreen(
                                db = app.database,
                                onBack = ::popBack
                            )

                            AppRoute.Devices -> DevicesScreen(
                                db = app.database,
                                transferManager = app.transferManager,
                                pendingScannedQrUri = pendingScannedQrUri,
                                onConsumeScannedQrUri = { pendingScannedQrUri = null },
                                onOpenQrScanner = { navigateTo(AppRoute.QrScanner) },
                                onBack = ::popBack
                            )

                            AppRoute.QrScanner -> QrScannerScreen(
                                onQrDetected = { qr ->
                                    pendingScannedQrUri = qr
                                    popBack()
                                },
                                onClose = ::popBack
                            )

                            is AppRoute.AiStudio -> ColorizationStudioScreen(
                                db = app.database,
                                networkStack = app.networkStack,
                                mangaRepo = app.mangaRepo,
                                colorManager = app.colorManager,
                                panelDetector = app.panelDetector,
                                translationManager = app.translationManager,
                                initialTab = route.initialTab,
                                onBack = ::popBack
                            )

                            AppRoute.Settings -> SettingsScreen(
                                db = app.database,
                                networkStack = app.networkStack,
                                downloadRepo = app.downloadRepo,
                                colorManager = app.colorManager,
                                translationManager = app.translationManager,
                                transferManager = app.transferManager,
                                onOpenCategories = { navigateTo(AppRoute.Categories) },
                                onOpenDevices = { navigateTo(AppRoute.Devices) },
                                onOpenTranslationModels = { navigateTo(AppRoute.AiStudio(initialTab = 2)) },
                                onOpenAbout = { navigateTo(AppRoute.About) }
                            )

                            AppRoute.About -> AboutScreen(onBack = ::popBack)
                        }
                    }
                        }
                    }
                }
            }
        }
    }
}
