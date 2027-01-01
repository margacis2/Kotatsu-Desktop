package com.margacis2.kotatsu.companion

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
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
import com.margacis2.kotatsu.android.core.network.InAppBrowserCoordinator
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
import com.margacis2.kotatsu.android.feature.discovery.TrendingScreen
import com.margacis2.kotatsu.android.feature.downloads.DownloadsScreen
import com.margacis2.kotatsu.android.feature.history.HistoryScreen
import com.margacis2.kotatsu.android.feature.home.HomeScreen
import com.margacis2.kotatsu.android.feature.library.LibraryScreen
import com.margacis2.kotatsu.android.feature.mangadetails.MangaDetailsScreen
import com.margacis2.kotatsu.android.feature.reader.ReaderScreen
import com.margacis2.kotatsu.android.feature.search.SearchScreen
import com.margacis2.kotatsu.android.feature.settings.AboutScreen
import com.margacis2.kotatsu.android.feature.settings.FeedbackAndBugReportDialog
import com.margacis2.kotatsu.android.feature.settings.FeedbackMode
import com.margacis2.kotatsu.android.feature.settings.FeedbackReopenPromptDialog
import com.margacis2.kotatsu.android.feature.settings.SettingsScreen
import kotlinx.coroutines.launch

sealed interface AppRoute {
    data object Home : AppRoute
    data object Browse : AppRoute
    data object Discover : AppRoute
    data object Trending : AppRoute
    data class SourceCatalog(val sourceName: String, val tagFilter: String? = null) : AppRoute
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
    private val shortcutMangaIdFlow = kotlinx.coroutines.flow.MutableStateFlow<Long?>(null)

    fun setReaderVolumeKeyHandler(handler: ((Int) -> Boolean)?) {
        readerVolumeKeyHandler = handler
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val scId = intent.getLongExtra("shortcut_manga_id", -1L)
        if (scId > 0L) shortcutMangaIdFlow.value = scId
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
        val scId = intent?.getLongExtra("shortcut_manga_id", -1L) ?: -1L
        if (scId > 0L) shortcutMangaIdFlow.value = scId
        val app = application as KotatsuAndroidApp
        setContent {
            val settings by app.database.settings.collectAsState()
            var sharedLoader by remember { mutableStateOf<coil3.ImageLoader?>(null) }
            val shortcutMangaId by shortcutMangaIdFlow.collectAsState()
            LaunchedEffect(Unit) {
                sharedLoader = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    app.imageLoader
                }
            }
            KotatsuAndroidTheme(settings = settings, imageLoader = sharedLoader) {
                KotatsuAndroidRoot(
                    app = app,
                    shortcutMangaId = shortcutMangaId,
                    onConsumeShortcut = { shortcutMangaIdFlow.value = null },
                    onExitApp = { finishAndRemoveTask() },
                    onBindReaderVolumeKeyHandler = ::setReaderVolumeKeyHandler
                )
            }
        }
    }
}

@OptIn(org.koitharu.kotatsu.parsers.DirectParsersAccess::class)
@Composable
private fun KotatsuAndroidRoot(
    app: KotatsuAndroidApp,
    shortcutMangaId: Long? = null,
    onConsumeShortcut: () -> Unit = {},
    onExitApp: () -> Unit = {},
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
    val activeBrowserRequest by InAppBrowserCoordinator.activeRequest.collectAsState()
    val rootScope = rememberCoroutineScope()

    var dbReady by remember { mutableStateOf(false) }
    var nsfwSessionUnlocked by remember { mutableStateOf(false) }
    var pendingNsfwAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    var showNsfwSetupFlow by remember { mutableStateOf(false) }
    var launchCountRecorded by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    var showFeedbackPrompt by remember { mutableStateOf(false) }
    var showFeedbackDialog by remember { mutableStateOf(false) }
    var feedbackDialogMode by remember { mutableStateOf(FeedbackMode.APP_REVIEW) }
    var feedbackDialogRating by remember { mutableIntStateOf(5) }

    LaunchedEffect(dbReady) {
        if (dbReady && !launchCountRecorded) {
            launchCountRecorded = true
            val cur = app.database.settings.value
            val nextCount = cur.appLaunchCount + 1
            val shouldPrompt = nextCount == 2 &&
                cur.feedbackPromptEnabled &&
                !cur.feedbackPromptShown &&
                !cur.feedbackSubmitted
            app.database.updateSettings(
                cur.copy(
                    appLaunchCount = nextCount,
                    feedbackPromptShown = if (shouldPrompt) true else cur.feedbackPromptShown
                )
            )
            if (shouldPrompt) {
                showFeedbackPrompt = true
            }
        }
    }

    LaunchedEffect(settings.autoSyncEnabled, settings.syncTargetModeName, settings.cloudSyncEnabled) {
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            app.database.awaitInitialLoad()
        }
        dbReady = true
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
    var discoverSourceOverride by remember { mutableStateOf<String?>(null) }
    var discoverTagOverride by remember { mutableStateOf<String?>(null) }
    var discoverSourceNonce by remember { mutableIntStateOf(0) }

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

    fun isMangaNsfw(manga: AndroidMangaEntity): Boolean {
        if (manga.isNsfw) return true
        return runCatching {
            val src = app.mangaRepo.getFilteredSources(hideNsfw = false).firstOrNull {
                it.name.equals(manga.sourceName, ignoreCase = true) ||
                    it.title.equals(manga.sourceName, ignoreCase = true)
            }
            src != null && app.mangaRepo.isNsfwSource(src)
        }.getOrDefault(false)
    }

    val requestNsfwAccess: ((() -> Unit) -> Unit) = { onAllowed ->
        val cur = app.database.settings.value
        when {
            !cur.age18Verified || !cur.appLockConfigured -> {
                pendingNsfwAction = onAllowed
                showNsfwSetupFlow = true
            }
            !nsfwSessionUnlocked -> {
                pendingNsfwAction = onAllowed
            }
            else -> onAllowed()
        }
    }

    fun guardNsfwOpen(manga: AndroidMangaEntity, action: () -> Unit) {
        if (!nsfwSessionUnlocked && isMangaNsfw(manga)) {
            requestNsfwAccess(action)
        } else {
            action()
        }
    }

    val openDetails: (AndroidMangaEntity) -> Unit = { manga ->
        guardNsfwOpen(manga) {
            app.database.upsertManga(manga)
            navigateTo(AppRoute.MangaDetails(manga.mangaId))
        }
    }

    val openReader: (AndroidMangaEntity, AndroidChapterEntity, Int) -> Unit = { manga, ch, page ->
        guardNsfwOpen(manga) {
            app.database.upsertMangaAndChapter(manga, ch)
            navigateTo(AppRoute.Reader(manga.mangaId, ch.chapterId, page))
        }
    }

    LaunchedEffect(shortcutMangaId, dbReady) {
        if (dbReady && shortcutMangaId != null && shortcutMangaId > 0L) {
            val found = app.database.mangaList.value.firstOrNull { it.mangaId == shortcutMangaId }
            if (found != null) {
                openDetails(found)
            }
            onConsumeShortcut()
        }
    }

    if (showNsfwSetupFlow) {
        FirstTimeSecuritySetupScreen(
            db = app.database,
            onCompleted = {
                nsfwSessionUnlocked = true
                showNsfwSetupFlow = false
                val act = pendingNsfwAction
                pendingNsfwAction = null
                act?.invoke()
            },
            onExitApp = {
                showNsfwSetupFlow = false
                pendingNsfwAction = null
            }
        )
        return
    }

    val activeQueueBadge = downloadTasks.count { it.state in setOf("QUEUED", "DOWNLOADING") } +
        transfers.count { it.state in setOf("QUEUED", "TRANSFERRING") }

    val primaryTabRoute: AppRoute? = when (currentRoute) {
        AppRoute.Home, AppRoute.Browse, AppRoute.Discover, AppRoute.Library, AppRoute.History, AppRoute.Settings -> currentRoute
        else -> null
    }
    val hideChrome = currentRoute is AppRoute.Reader || currentRoute is AppRoute.QrScanner
    val saveableStateHolder = androidx.compose.runtime.saveable.rememberSaveableStateHolder()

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
                            label = { Text("Home", maxLines = 1, softWrap = false, style = MaterialTheme.typography.labelSmall) }
                        )
                        NavigationBarItem(
                            selected = currentRoute == AppRoute.Browse,
                            onClick = {
                                discoverTabOverride = 0
                                navigateTo(AppRoute.Browse, asRootTab = true)
                            },
                            icon = { Icon(AppIcons.BookOpen, "Browse") },
                            label = { Text("Browse", maxLines = 1, softWrap = false, style = MaterialTheme.typography.labelSmall) }
                        )
                        NavigationBarItem(
                            selected = currentRoute == AppRoute.Discover,
                            onClick = {
                                discoverTabOverride = 2
                                discoverTabNonce++
                                navigateTo(AppRoute.Discover, asRootTab = true)
                            },
                            icon = { Icon(AppIcons.Discover, "Discover") },
                            label = { Text("Discover", maxLines = 1, softWrap = false, style = MaterialTheme.typography.labelSmall) }
                        )
                        NavigationBarItem(
                            selected = currentRoute == AppRoute.Library,
                            onClick = { navigateTo(AppRoute.Library, asRootTab = true) },
                            icon = { Icon(AppIcons.Library, "Library") },
                            label = { Text("Library", maxLines = 1, softWrap = false, style = MaterialTheme.typography.labelSmall) }
                        )
                        NavigationBarItem(
                            selected = currentRoute is AppRoute.AiStudio,
                            onClick = { navigateTo(AppRoute.AiStudio()) },
                            icon = { Icon(AppIcons.Palette, "AI Studio") },
                            label = { Text("AI", maxLines = 1, softWrap = false, style = MaterialTheme.typography.labelSmall) }
                        )
                        NavigationBarItem(
                            selected = currentRoute == AppRoute.Settings,
                            onClick = { navigateTo(AppRoute.Settings, asRootTab = true) },
                            icon = { Icon(AppIcons.Settings, "Settings") },
                            label = { Text("Settings", maxLines = 1, softWrap = false, style = MaterialTheme.typography.labelSmall) }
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
                            selected = currentRoute == AppRoute.Browse,
                            onClick = {
                                discoverTabOverride = 0
                                navigateTo(AppRoute.Browse, asRootTab = true)
                            },
                            icon = { Icon(AppIcons.BookOpen, "Browse") },
                            label = { Text("Browse") }
                        )
                        NavigationRailItem(
                            selected = currentRoute == AppRoute.Discover,
                            onClick = {
                                discoverTabOverride = 2
                                discoverTabNonce++
                                navigateTo(AppRoute.Discover, asRootTab = true)
                            },
                            icon = { Icon(AppIcons.Discover, "Discover") },
                            label = { Text("Discover") }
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
                        saveableStateHolder.SaveableStateProvider(key = route.toString()) {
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
                                onOpenTrending = { navigateTo(AppRoute.Trending) },
                                onOpenDevices = { navigateTo(AppRoute.Devices) },
                                onOpenDownloads = { navigateTo(AppRoute.Downloads) },
                                onOpenHistory = { navigateTo(AppRoute.History, asRootTab = true) },
                                onOpenBookmarks = { navigateTo(AppRoute.Bookmarks) }
                            )

                            AppRoute.Browse -> DiscoveryScreen(
                                db = app.database,
                                mangaRepo = app.mangaRepo,
                                initialTab = 0,
                                tabSelectionNonce = discoverTabNonce,
                                initialSourceName = discoverSourceOverride,
                                initialTagFilter = discoverTagOverride,
                                sourceNavNonce = discoverSourceNonce,
                                onOpenDownloads = { navigateTo(AppRoute.Downloads) },
                                onOpenMangaDetails = openDetails,
                                onOpenGlobalSearch = { navigateTo(AppRoute.Search()) },
                                onRequestNsfwAccess = requestNsfwAccess
                            )

                            AppRoute.Discover -> DiscoveryScreen(
                                db = app.database,
                                mangaRepo = app.mangaRepo,
                                initialTab = 2,
                                tabSelectionNonce = discoverTabNonce,
                                initialSourceName = discoverSourceOverride,
                                initialTagFilter = discoverTagOverride,
                                sourceNavNonce = discoverSourceNonce,
                                onOpenDownloads = { navigateTo(AppRoute.Downloads) },
                                onOpenMangaDetails = openDetails,
                                onOpenGlobalSearch = { navigateTo(AppRoute.Search()) },
                                onRequestNsfwAccess = requestNsfwAccess
                            )

                            AppRoute.Trending -> TrendingScreen(
                                db = app.database,
                                mangaRepo = app.mangaRepo,
                                onOpenMangaDetails = openDetails,
                                onOpenGlobalSearch = { navigateTo(AppRoute.Search()) },
                                onBack = ::popBack
                            )

                            is AppRoute.SourceCatalog -> DiscoveryScreen(
                                db = app.database,
                                mangaRepo = app.mangaRepo,
                                initialTab = 0,
                                tabSelectionNonce = 0,
                                initialSourceName = route.sourceName,
                                initialTagFilter = route.tagFilter,
                                sourceNavNonce = route.hashCode(),
                                onOpenDownloads = { navigateTo(AppRoute.Downloads) },
                                onOpenMangaDetails = openDetails,
                                onOpenGlobalSearch = { navigateTo(AppRoute.Search()) },
                                onRequestNsfwAccess = requestNsfwAccess,
                                onBack = ::popBack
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
                                onOpenSourceCatalog = { sourceName ->
                                    navigateTo(AppRoute.SourceCatalog(sourceName = sourceName))
                                },
                                onRequestNsfwAccess = requestNsfwAccess,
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
                                onOpenSourceMigrationSearch = { title -> navigateTo(AppRoute.Search(title)) },
                                onOpenSourceCatalog = { sourceName ->
                                    navigateTo(AppRoute.SourceCatalog(sourceName = sourceName))
                                },
                                onOpenAuthorSearch = { author -> navigateTo(AppRoute.Search(author)) },
                                onOpenTagCatalog = { sourceName, tag ->
                                    discoverSourceOverride = sourceName
                                    discoverTagOverride = tag
                                    discoverSourceNonce++
                                    discoverTabOverride = 0
                                    discoverTabNonce++
                                    navigateTo(AppRoute.Browse, asRootTab = true)
                                },
                                onOpenTagGlobalSearch = { tag -> navigateTo(AppRoute.Search(tag)) }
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
                                builtInFeedbackEndpoint = BuildConfig.FEEDBACK_ENDPOINT,
                                onOpenAbout = { navigateTo(AppRoute.About) },
                                onRequestNsfwAccess = requestNsfwAccess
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
                                val uri = Uri.parse(target)
                                if (uri.scheme.equals("https", ignoreCase = true)) {
                                    context.startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                }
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
                                        this.getSettings().allowFileAccess = false
                                        this.getSettings().allowContentAccess = false
                                        @Suppress("DEPRECATION")
                                        this.getSettings().allowFileAccessFromFileURLs = false
                                        @Suppress("DEPRECATION")
                                        this.getSettings().allowUniversalAccessFromFileURLs = false
                                        this.getSettings().setGeolocationEnabled(false)
                                        if (req.userAgent.isNotBlank()) this.getSettings().userAgentString = req.userAgent
                                        CookieManager.getInstance().setAcceptCookie(true)
                                        CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                                        webViewClient = object : WebViewClient() {
                                            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                                                val target = request?.url?.toString().orEmpty()
                                                val allowed = runCatching {
                                                    com.margacis2.kotatsu.android.core.network.NetworkSecurityValidator.validateRemoteUrlString(target, allowPrivateLan = false)
                                                }.isSuccess
                                                return !allowed
                                            }
                                            override fun onPageFinished(view: WebView?, url: String?) {
                                                if (!url.isNullOrBlank()) latestLoadedUrl = url
                                            }
                                        }
                                        val initialAllowed = runCatching {
                                            com.margacis2.kotatsu.android.core.network.NetworkSecurityValidator.validateRemoteUrlString(req.url, allowPrivateLan = false)
                                        }.isSuccess
                                        if (initialAllowed) loadUrl(req.url)
                                    }
                                },
                                update = { }
                            )
                        }
                    }
                }
            }

    if (showFeedbackPrompt) {
        FeedbackReopenPromptDialog(
            onDismissLater = {
                showFeedbackPrompt = false
            },
            onTurnOffForever = {
                showFeedbackPrompt = false
                app.database.updateSettings(
                    app.database.settings.value.copy(
                        feedbackPromptEnabled = false,
                        feedbackPromptShown = true
                    )
                )
            },
            onStartReview = { pickedRating ->
                showFeedbackPrompt = false
                feedbackDialogRating = pickedRating
                feedbackDialogMode = FeedbackMode.APP_REVIEW
                showFeedbackDialog = true
            },
            onReportBug = {
                showFeedbackPrompt = false
                feedbackDialogMode = FeedbackMode.BUG_REPORT
                showFeedbackDialog = true
            }
        )
    }

    if (showFeedbackDialog) {
        FeedbackAndBugReportDialog(
            db = app.database,
            initialMode = feedbackDialogMode,
            initialRating = feedbackDialogRating,
            defaultEndpoint = BuildConfig.FEEDBACK_ENDPOINT,
            onDismiss = { showFeedbackDialog = false }
        )
    }

            activeBrowserRequest?.let { req ->
                var latestUrl by remember(req.id) { mutableStateOf(req.url) }
                var pageTitle by remember(req.id) { mutableStateOf(req.title) }
                var loadProgress by remember(req.id) { mutableIntStateOf(0) }
                var isLoadingPage by remember(req.id) { mutableStateOf(true) }
                var canGoBack by remember(req.id) { mutableStateOf(false) }
                var canGoForward by remember(req.id) { mutableStateOf(false) }
                var desktopMode by remember(req.id) { mutableStateOf(false) }
                var showBrowserMenu by remember(req.id) { mutableStateOf(false) }
                var webViewRef by remember(req.id) { mutableStateOf<WebView?>(null) }
                var effectiveUa by remember(req.id) { mutableStateOf(settings.customUserAgent) }
                val isHttps = latestUrl.startsWith("https://", ignoreCase = true)
                val hostLabel = remember(latestUrl) {
                    runCatching { Uri.parse(latestUrl).host.orEmpty() }.getOrDefault("").ifBlank { latestUrl }
                }

                fun persistAndClose() {
                    runCatching { CookieManager.getInstance().flush() }
                    val cookies = runCatching { CookieManager.getInstance().getCookie(latestUrl) }.getOrNull().orEmpty()
                    if (cookies.isNotBlank()) {
                        latestUrl.toHttpUrlOrNull()?.let { app.networkStack.saveWebViewCookies(it, cookies, effectiveUa) }
                    }
                    InAppBrowserCoordinator.dismiss()
                }

                Dialog(
                    onDismissRequest = ::persistAndClose,
                    properties = DialogProperties(usePlatformDefaultWidth = false)
                ) {
                    Surface(
                        modifier = Modifier.fillMaxSize(),
                        color = MaterialTheme.colorScheme.surface
                    ) {
                        Column(Modifier.fillMaxSize()) {
                            // Professional Chrome-Custom-Tab-style top bar
                            Surface(
                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                tonalElevation = 2.dp
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .statusBarsPadding()
                                        .padding(horizontal = 4.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    IconButton(onClick = ::persistAndClose) {
                                        Icon(AppIcons.Close, contentDescription = "Close browser")
                                    }
                                    Surface(
                                        shape = androidx.compose.foundation.shape.RoundedCornerShape(12.dp),
                                        color = MaterialTheme.colorScheme.surfaceContainerLowest,
                                        modifier = Modifier.weight(1f).padding(horizontal = 4.dp)
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                                        ) {
                                            Icon(
                                                imageVector = if (isHttps) AppIcons.Lock else AppIcons.LockOpen,
                                                contentDescription = if (isHttps) "Secure HTTPS" else "Not HTTPS",
                                                tint = if (isHttps) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                                                modifier = Modifier.size(16.dp)
                                            )
                                            Column(Modifier.weight(1f)) {
                                                Text(
                                                    pageTitle,
                                                    style = MaterialTheme.typography.titleSmall,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                                Text(
                                                    hostLabel,
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            }
                                        }
                                    }
                                    IconButton(onClick = {
                                        runCatching {
                                            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                                                type = "text/plain"
                                                putExtra(Intent.EXTRA_SUBJECT, pageTitle)
                                                putExtra(Intent.EXTRA_TEXT, latestUrl)
                                            }
                                            context.startActivity(Intent.createChooser(shareIntent, "Share link").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                        }
                                    }) {
                                        Icon(AppIcons.Share, contentDescription = "Share link")
                                    }
                                    Box {
                                        IconButton(onClick = { showBrowserMenu = true }) {
                                            Icon(AppIcons.MoreVert, contentDescription = "More options")
                                        }
                                        DropdownMenu(
                                            expanded = showBrowserMenu,
                                            onDismissRequest = { showBrowserMenu = false }
                                        ) {
                                            DropdownMenuItem(
                                                text = { Text("Copy link") },
                                                onClick = {
                                                    showBrowserMenu = false
                                                    clipboard.setText(AnnotatedString(latestUrl))
                                                }
                                            )
                                            DropdownMenuItem(
                                                text = { Text(if (desktopMode) "Switch to mobile site" else "Request desktop site") },
                                                onClick = {
                                                    showBrowserMenu = false
                                                    desktopMode = !desktopMode
                                                    webViewRef?.apply {
                                                        val newUa = if (desktopMode) {
                                                            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
                                                        } else {
                                                            settings.customUserAgent
                                                        }
                                                        this.getSettings().userAgentString = newUa
                                                        this.getSettings().useWideViewPort = desktopMode
                                                        this.getSettings().loadWithOverviewMode = desktopMode
                                                        effectiveUa = newUa
                                                        reload()
                                                    }
                                                }
                                            )
                                            DropdownMenuItem(
                                                text = { Text("Open in external browser") },
                                                onClick = {
                                                    showBrowserMenu = false
                                                    runCatching {
                                                        com.margacis2.kotatsu.android.core.network.NetworkSecurityValidator.validateRemoteUrlString(latestUrl, allowPrivateLan = false)
                                                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(latestUrl)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                                    }
                                                }
                                            )
                                            DropdownMenuItem(
                                                text = { Text("Clear site cookies") },
                                                onClick = {
                                                    showBrowserMenu = false
                                                    runCatching {
                                                        CookieManager.getInstance().removeAllCookies(null)
                                                        CookieManager.getInstance().flush()
                                                        webViewRef?.reload()
                                                    }
                                                }
                                            )
                                        }
                                    }
                                }
                            }

                            // Smooth loading progress bar
                            if (isLoadingPage && loadProgress in 1..99) {
                                LinearProgressIndicator(
                                    progress = { loadProgress / 100f },
                                    modifier = Modifier.fillMaxWidth().height(3.dp)
                                )
                            } else {
                                HorizontalDivider()
                            }

                            AndroidView(
                                modifier = Modifier.weight(1f).fillMaxWidth(),
                                factory = { ctx ->
                                    WebView(ctx).apply {
                                        webViewRef = this
                                        this.getSettings().javaScriptEnabled = true
                                        this.getSettings().domStorageEnabled = true
                                        this.getSettings().builtInZoomControls = true
                                        this.getSettings().displayZoomControls = false
                                        this.getSettings().allowFileAccess = false
                                        this.getSettings().allowContentAccess = false
                                        @Suppress("DEPRECATION")
                                        this.getSettings().allowFileAccessFromFileURLs = false
                                        @Suppress("DEPRECATION")
                                        this.getSettings().allowUniversalAccessFromFileURLs = false
                                        this.getSettings().setGeolocationEnabled(false)
                                        if (settings.customUserAgent.isNotBlank()) {
                                            this.getSettings().userAgentString = settings.customUserAgent
                                        }
                                        effectiveUa = this.getSettings().userAgentString ?: settings.customUserAgent
                                        CookieManager.getInstance().setAcceptCookie(true)
                                        CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                                        webChromeClient = object : android.webkit.WebChromeClient() {
                                            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                                loadProgress = newProgress
                                                isLoadingPage = newProgress < 100
                                            }
                                            override fun onReceivedTitle(view: WebView?, title: String?) {
                                                if (!title.isNullOrBlank()) pageTitle = title
                                            }
                                        }
                                        webViewClient = object : WebViewClient() {
                                            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                                                val target = request?.url?.toString().orEmpty()
                                                val allowed = runCatching {
                                                    com.margacis2.kotatsu.android.core.network.NetworkSecurityValidator.validateRemoteUrlString(target, allowPrivateLan = false)
                                                }.isSuccess
                                                return !allowed
                                            }
                                            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                                                isLoadingPage = true
                                                if (!url.isNullOrBlank()) latestUrl = url
                                                canGoBack = view?.canGoBack() == true
                                                canGoForward = view?.canGoForward() == true
                                            }
                                            override fun onPageFinished(view: WebView?, url: String?) {
                                                isLoadingPage = false
                                                loadProgress = 100
                                                canGoBack = view?.canGoBack() == true
                                                canGoForward = view?.canGoForward() == true
                                                if (!url.isNullOrBlank()) {
                                                    latestUrl = url
                                                    val cookies = runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull().orEmpty()
                                                    if (cookies.isNotBlank()) {
                                                        url.toHttpUrlOrNull()?.let { app.networkStack.saveWebViewCookies(it, cookies, effectiveUa) }
                                                    }
                                                }
                                                view?.title?.takeIf { it.isNotBlank() }?.let { pageTitle = it }
                                            }
                                        }
                                        val initialAllowed = runCatching {
                                            com.margacis2.kotatsu.android.core.network.NetworkSecurityValidator.validateRemoteUrlString(req.url, allowPrivateLan = false)
                                        }.isSuccess
                                        if (initialAllowed) loadUrl(req.url)
                                    }
                                },
                                update = { }
                            )

                            // Bottom browser navigation bar
                            Surface(
                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                tonalElevation = 3.dp
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .navigationBarsPadding()
                                        .padding(horizontal = 8.dp, vertical = 4.dp),
                                    horizontalArrangement = Arrangement.SpaceEvenly,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    IconButton(
                                        enabled = canGoBack,
                                        onClick = { webViewRef?.goBack() }
                                    ) {
                                        Icon(AppIcons.ArrowBack, contentDescription = "Back")
                                    }
                                    IconButton(
                                        enabled = canGoForward,
                                        onClick = { webViewRef?.goForward() }
                                    ) {
                                        Icon(AppIcons.ArrowForward, contentDescription = "Forward")
                                    }
                                    IconButton(
                                        onClick = {
                                            if (isLoadingPage) webViewRef?.stopLoading()
                                            else webViewRef?.reload()
                                        }
                                    ) {
                                        Icon(
                                            if (isLoadingPage) AppIcons.Close else AppIcons.Refresh,
                                            contentDescription = if (isLoadingPage) "Stop" else "Reload"
                                        )
                                    }
                                    IconButton(
                                        onClick = {
                                            runCatching {
                                                com.margacis2.kotatsu.android.core.network.NetworkSecurityValidator.validateRemoteUrlString(req.url, allowPrivateLan = false)
                                                webViewRef?.loadUrl(req.url)
                                            }
                                        }
                                    ) {
                                        Icon(AppIcons.Home, contentDescription = "Initial page")
                                    }
                                    FilterChip(
                                        selected = desktopMode,
                                        onClick = {
                                            desktopMode = !desktopMode
                                            webViewRef?.apply {
                                                val newUa = if (desktopMode) {
                                                    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
                                                } else {
                                                    settings.customUserAgent
                                                }
                                                this.getSettings().userAgentString = newUa
                                                this.getSettings().useWideViewPort = desktopMode
                                                this.getSettings().loadWithOverviewMode = desktopMode
                                                effectiveUa = newUa
                                                reload()
                                            }
                                        },
                                        label = { Text(if (desktopMode) "Desktop" else "Mobile", maxLines = 1) }
                                    )
                                }
                            }
                        }
                    }
                }
            }

            pendingNsfwAction?.let { action ->
        if (!showNsfwSetupFlow) {
            NsfwSessionUnlockDialog(
                db = app.database,
                settings = settings,
                onUnlocked = {
                    nsfwSessionUnlocked = true
                    pendingNsfwAction = null
                    action()
                },
                onDismiss = {
                    pendingNsfwAction = null
                }
            )
        }
    }
    }
}
