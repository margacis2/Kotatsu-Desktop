package com.margacis2.kotatsu.companion

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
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
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.margacis2.kotatsu.android.core.network.WebViewChallengeCoordinator
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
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
        AndroidAppUpdateChecker.checkForUpdate(context, app.database, force = false)
    }
    val settings by app.database.settings.collectAsState()
    val downloadTasks by app.database.downloadTasks.collectAsState()
    val transfers by app.database.transfers.collectAsState()
    val availableAppUpdate by AndroidAppUpdateChecker.availableUpdate.collectAsState()
    val updateStatusMessage by AndroidAppUpdateChecker.statusMessage.collectAsState()
    val activeWebViewChallenge by WebViewChallengeCoordinator.activeChallenge.collectAsState()
    val rootScope = rememberCoroutineScope()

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
    var navMotionKind by remember { mutableStateOf(0) } // 0 = tab crossfade, 1 = push forward, -1 = pop back
    var pendingScannedQrUri by remember { mutableStateOf<String?>(null) }
    var discoverTabOverride by remember { mutableIntStateOf(0) }
    var discoverTabNonce by remember { mutableIntStateOf(0) }

    fun navigateTo(route: AppRoute, asRootTab: Boolean = false) {
        if (asRootTab) {
            navMotionKind = 0
            backStack.clear()
            backStack.add(route)
        } else if (backStack.lastOrNull() != route) {
            navMotionKind = 1
            backStack.add(route)
        }
    }

    fun popBack() {
        if (backStack.size > 1) {
            navMotionKind = -1
            backStack.removeAt(backStack.lastIndex)
        }
    }

    BackHandler(enabled = backStack.size > 1 || currentRoute != AppRoute.Home) {
        if (backStack.size > 1) {
            popBack()
        } else if (currentRoute != AppRoute.Home) {
            navigateTo(AppRoute.Home, asRootTab = true)
        }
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
        val isCompactLandscape = maxWidth > maxHeight && maxHeight < 520.dp
        val useRail = maxWidth >= 600.dp || isCompactLandscape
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
                            onClick = {
                                discoverTabOverride = 0
                                navigateTo(AppRoute.Discover, asRootTab = true)
                            },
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
                            onClick = {
                                discoverTabOverride = 0
                                navigateTo(AppRoute.Discover, asRootTab = true)
                            },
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
                    AnimatedContent(
                        targetState = currentRoute,
                        transitionSpec = {
                            if (animDuration <= 0 || targetState is AppRoute.Reader || initialState is AppRoute.Reader || targetState is AppRoute.QrScanner) {
                                fadeIn(tween(animDuration.coerceAtMost(140))) togetherWith fadeOut(tween(animDuration.coerceAtMost(110)))
                            } else if (navMotionKind > 0) {
                                (slideInHorizontally(tween(animDuration, easing = FastOutSlowInEasing)) { it / 6 } +
                                    fadeIn(tween(animDuration))) togetherWith
                                    (slideOutHorizontally(tween(animDuration, easing = FastOutSlowInEasing)) { -it / 8 } +
                                        fadeOut(tween((animDuration * 0.8f).toInt())))
                            } else if (navMotionKind < 0) {
                                (slideInHorizontally(tween(animDuration, easing = FastOutSlowInEasing)) { -it / 8 } +
                                    fadeIn(tween(animDuration))) togetherWith
                                    (slideOutHorizontally(tween(animDuration, easing = FastOutSlowInEasing)) { it / 6 } +
                                        fadeOut(tween((animDuration * 0.8f).toInt())))
                            } else {
                                fadeIn(tween(animDuration.coerceAtMost(170))) togetherWith fadeOut(tween((animDuration * 0.7f).toInt()))
                            }
                        },
                        label = "route_animated_nav"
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
                                onOpenDiscover = {
                                    discoverTabOverride = 2
                                    discoverTabNonce++
                                    navigateTo(AppRoute.Discover, asRootTab = true)
                                },
                                onOpenDevices = { navigateTo(AppRoute.Devices) },
                                onOpenDownloads = { navigateTo(AppRoute.Downloads) },
                                onOpenHistory = { navigateTo(AppRoute.History, asRootTab = true) },
                                onOpenBookmarks = { navigateTo(AppRoute.Bookmarks) }
                            )

                            AppRoute.Discover -> DiscoveryScreen(
                                db = app.database,
                                mangaRepo = app.mangaRepo,
                                initialTab = discoverTabOverride,
                                tabSelectionNonce = discoverTabNonce,
                                onOpenDownloads = { navigateTo(AppRoute.Downloads) },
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
                                onOpenDownloads = { navigateTo(AppRoute.Downloads) },
                                onOpenDevices = { navigateTo(AppRoute.Devices) },
                                onOpenTrackersSettings = { navigateTo(AppRoute.Settings) }
                            )

                            AppRoute.History -> HistoryScreen(
                                db = app.database,
                                transferManager = app.transferManager,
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
                                onOpenDownloads = { navigateTo(AppRoute.Downloads) },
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
                                transferManager = app.transferManager,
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
                                onCheckAppUpdates = {
                                    rootScope.launch {
                                        AndroidAppUpdateChecker.checkForUpdate(context, app.database, force = true)
                                    }
                                },
                                latestUpdateTag = settings.lastCheckedAppVersionTag,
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

            if (activeWebViewChallenge == null && availableAppUpdate != null) {
                val rel = availableAppUpdate!!
                Surface(
                    shape = androidx.compose.foundation.shape.RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    shadowElevation = 6.dp,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(horizontal = 14.dp, vertical = 12.dp)
                        .widthIn(max = 520.dp)
                        .fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                "Update ${rel.versionTag} Available",
                                style = MaterialTheme.typography.titleSmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                "Tap Get Update to open GitHub Release (Current: v${BuildConfig.VERSION_NAME})",
                                style = MaterialTheme.typography.labelSmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        TextButton(onClick = {
                            AndroidAppUpdateChecker.dismissPrompt()
                            AndroidAppUpdateChecker.clearStatusMessage()
                        }) { Text("Later") }
                        Button(onClick = {
                            val target = rel.apkUrl ?: rel.releasePageUrl
                            runCatching {
                                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(target)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            }
                            AndroidAppUpdateChecker.dismissPrompt()
                        }) { Text("Get Update") }
                    }
                }
            } else if (activeWebViewChallenge == null && updateStatusMessage != null) {
                Surface(
                    shape = androidx.compose.foundation.shape.RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    shadowElevation = 4.dp,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(horizontal = 16.dp, vertical = 14.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(updateStatusMessage.orEmpty(), style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f, fill = false))
                        TextButton(onClick = { AndroidAppUpdateChecker.clearStatusMessage() }) { Text("OK") }
                    }
                }
            }

            FeatureTooltipsOverlay(
                settings = settings,
                isHomeOrMainChromeVisible = !hideChrome && primaryTabRoute != null && activeWebViewChallenge == null && availableAppUpdate == null,
                onMarkFeatureSeen = { key ->
                    app.database.updateSettings(
                        settings.copy(seenTooltipFeatureKeys = settings.seenTooltipFeatureKeys + key)
                    )
                },
                onSkipAllTutorials = {
                    val allKeys = KOTATSU_FEATURE_TOOLTIPS.map { it.featureKey }.toSet()
                    app.database.updateSettings(
                        settings.copy(
                            onboardingTooltipsSkipped = true,
                            seenTooltipFeatureKeys = settings.seenTooltipFeatureKeys + allKeys
                        )
                    )
                }
            )

            activeWebViewChallenge?.let { req ->
                var latestLoadedUrl by remember(req.id) { mutableStateOf(req.url) }
                Dialog(
                    onDismissRequest = {
                        WebViewChallengeCoordinator.completeInteractiveChallenge(
                            requestId = req.id,
                            url = latestLoadedUrl,
                            userAgent = req.userAgent,
                            succeeded = false
                        ) { cookies, ua ->
                            latestLoadedUrl.toHttpUrlOrNull()?.let { app.networkStack.saveWebViewCookies(it, cookies, ua) }
                        }
                    },
                    properties = DialogProperties(usePlatformDefaultWidth = false)
                ) {
                    Surface(
                        modifier = Modifier.fillMaxSize().padding(12.dp),
                        shape = androidx.compose.foundation.shape.RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.surface
                    ) {
                        Column(Modifier.fillMaxSize()) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text("Site Verification (${req.host})", style = MaterialTheme.typography.titleMedium)
                                    Text(
                                        "Complete any verification below, then tap Done to resume queued chapters.",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                TextButton(onClick = {
                                    WebViewChallengeCoordinator.completeInteractiveChallenge(
                                        requestId = req.id,
                                        url = latestLoadedUrl,
                                        userAgent = req.userAgent,
                                        succeeded = false
                                    ) { cookies, ua ->
                                        latestLoadedUrl.toHttpUrlOrNull()?.let { app.networkStack.saveWebViewCookies(it, cookies, ua) }
                                    }
                                }) { Text("Cancel") }
                                Button(onClick = {
                                    WebViewChallengeCoordinator.completeInteractiveChallenge(
                                        requestId = req.id,
                                        url = latestLoadedUrl,
                                        userAgent = req.userAgent,
                                        succeeded = true
                                    ) { cookies, ua ->
                                        latestLoadedUrl.toHttpUrlOrNull()?.let { app.networkStack.saveWebViewCookies(it, cookies, ua) }
                                    }
                                }) { Text("Done") }
                            }
                            HorizontalDivider()
                            AndroidView(
                                modifier = Modifier.weight(1f).fillMaxWidth(),
                                factory = { ctx ->
                                    WebView(ctx).apply {
                                        this.getSettings().javaScriptEnabled = true
                                        this.getSettings().domStorageEnabled = true
                                        if (req.userAgent.isNotBlank()) this.getSettings().userAgentString = req.userAgent
                                        CookieManager.getInstance().setAcceptCookie(true)
                                        CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                                        webViewClient = object : WebViewClient() {
                                            override fun onPageFinished(view: WebView?, url: String?) {
                                                if (!url.isNullOrBlank()) latestLoadedUrl = url
                                            }
                                        }
                                        loadUrl(req.url)
                                    }
                                },
                                update = { }
                            )
                        }
                    }
                }
            }
    }
}
