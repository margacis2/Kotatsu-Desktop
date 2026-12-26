package com.kishore.kotatsu.companion

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.work.*
import coil3.ImageLoader
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import com.kishore.kotatsu.companion.ai.AndroidColorizationManager
import com.kishore.kotatsu.companion.data.AndroidChapterEntity
import com.kishore.kotatsu.companion.data.AndroidMangaEntity
import com.kishore.kotatsu.companion.data.CompanionDatabase
import com.kishore.kotatsu.companion.network.CompanionApiClient
import com.kishore.kotatsu.companion.network.CompanionBackgroundSyncWorker
import com.kishore.kotatsu.companion.network.TransferManager
import com.kishore.kotatsu.companion.reader.AndroidReaderScreen
import com.kishore.kotatsu.companion.ui.*
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

class KotatsuCompanionApp : Application() {
    val database: CompanionDatabase by lazy { CompanionDatabase(this) }
    val apiClient: CompanionApiClient by lazy { CompanionApiClient(this, database) }
    val transferManager: TransferManager by lazy { TransferManager(this, database, apiClient) }
    val colorizationManager: AndroidColorizationManager by lazy { AndroidColorizationManager(this, database) }

    override fun onCreate() {
        super.onCreate()
        transferManager.ensureNotificationChannel()
        val syncReq = PeriodicWorkRequestBuilder<CompanionBackgroundSyncWorker>(15, TimeUnit.MINUTES)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED).build())
            .build()
        WorkManager.getInstance(this).enqueueUniquePeriodicWork(
            "kotatsu_companion_periodic_sync",
            ExistingPeriodicWorkPolicy.KEEP,
            syncReq
        )
    }
}

private enum class CompanionNavTab(val label: String, val icon: ImageVector) {
    HOME("Home", AppIcons.Home),
    LIBRARY("Library", AppIcons.Library),
    TRANSFERS("Transfers", AppIcons.SwapTransfers),
    COLORIZE("Colorize", AppIcons.Palette),
    CONNECT("Connect", AppIcons.QrCodeScanner)
}

private sealed interface CompanionRoute {
    data object MainTabs : CompanionRoute
    data object QrScanner : CompanionRoute
    data class Details(val mangaId: Long) : CompanionRoute
    data class Reader(
        val mangaId: Long,
        val chapterIndex: Int,
        val pageIndex: Int
    ) : CompanionRoute
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val app = application as KotatsuCompanionApp

        setContent {
            val settings by app.database.settings.collectAsState()
            val pcs by app.database.pairedPcs.collectAsState()
            val mangaList by app.database.mangaList.collectAsState()
            val chaptersMap by app.database.chaptersByManga.collectAsState()
            val transfers by app.database.transfers.collectAsState()

            val context = LocalContext.current
            val scope = rememberCoroutineScope()
            val activePc = pcs.firstOrNull { it.isActive }

            // Request notification permission politely on Android 13+
            val notifPermLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
            LaunchedEffect(Unit) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                ) {
                    notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
            }

            // Live foreground sync + incoming PC transfer polling while paired
            LaunchedEffect(activePc?.pcId, activePc?.bearerToken) {
                val pc = activePc ?: return@LaunchedEffect
                runCatching { app.apiClient.syncProgressWithPc(pc) }
                while (true) {
                    try {
                        app.transferManager.pollPendingFromPc(pc)
                    } catch (ce: kotlinx.coroutines.CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        // Retry on next poll tick
                    }
                    kotlinx.coroutines.delay(3000L)
                }
            }
            val pcImageLoader = remember(activePc?.certFingerprint, activePc?.bearerToken) {
                if (activePc == null) null
                else {
                    val baseClient = app.apiClient.clientForFingerprint(activePc.certFingerprint)
                    val authedClient: OkHttpClient = baseClient.newBuilder()
                        .addInterceptor { chain ->
                            val req = chain.request().newBuilder()
                                .header("Authorization", "Bearer ${activePc.bearerToken}")
                                .build()
                            chain.proceed(req)
                        }
                        .build()
                    ImageLoader.Builder(context)
                        .components {
                            add(OkHttpNetworkFetcherFactory(callFactory = { authedClient }))
                        }
                        .build()
                }
            }

            var currentTab by remember { mutableStateOf(CompanionNavTab.HOME) }
            var currentRoute by remember { mutableStateOf<CompanionRoute>(CompanionRoute.MainTabs) }
            var colorStudioChapter by remember { mutableStateOf<AndroidChapterEntity?>(null) }
            var colorStudioPageKey by remember { mutableStateOf<String?>(null) }
            var colorStudioBytesLoader by remember { mutableStateOf<(suspend () -> ByteArray)?>(null) }
            var pairingToast by remember { mutableStateOf<String?>(null) }

            val activeTransferCount = transfers.count {
                it.state in setOf("QUEUED", "TRANSFERRING", "DUPLICATE_PROMPT")
            }

            KotatsuCompanionTheme(settings = settings) {
                val animMs = effectiveAnimDuration(settings, context, 210)
                AnimatedContent(
                    targetState = currentRoute,
                    contentKey = { r ->
                        when (r) {
                            CompanionRoute.MainTabs -> "TABS"
                            CompanionRoute.QrScanner -> "QR"
                            is CompanionRoute.Details -> "DETAILS_${r.mangaId}"
                            is CompanionRoute.Reader -> "READER_${r.mangaId}"
                        }
                    },
                    transitionSpec = {
                        fadeIn(tween(animMs)).togetherWith(fadeOut(tween(animMs)))
                    },
                    label = "RootCompanionRoute"
                ) { route ->
                    when (route) {
                        CompanionRoute.QrScanner -> {
                            QrScannerScreen(
                                onQrScanned = { rawUri ->
                                    currentRoute = CompanionRoute.MainTabs
                                    currentTab = CompanionNavTab.CONNECT
                                    scope.launch {
                                        app.apiClient.pairWithQrUri(rawUri)
                                            .onSuccess { paired ->
                                                pairingToast = "Paired with ${paired.pcName}!"
                                                app.apiClient.syncProgressWithPc(paired)
                                                app.transferManager.pollPendingFromPc(paired)
                                            }
                                            .onFailure { err ->
                                                pairingToast = "QR pairing failed: ${err.message}"
                                            }
                                    }
                                },
                                onClose = { currentRoute = CompanionRoute.MainTabs }
                            )
                        }

                        is CompanionRoute.Reader -> {
                            val manga = mangaList.firstOrNull { it.mangaId == route.mangaId }
                            val chs = chaptersMap[route.mangaId].orEmpty()
                            if (manga != null && chs.isNotEmpty()) {
                                AndroidReaderScreen(
                                    manga = manga,
                                    chapters = chs,
                                    initialChapterIndex = route.chapterIndex,
                                    initialPageIndex = route.pageIndex,
                                    db = app.database,
                                    colorManager = app.colorizationManager,
                                    onOpenColorizationStudio = { pageKey, loader ->
                                        colorStudioChapter = chs.getOrNull(route.chapterIndex)
                                        colorStudioPageKey = pageKey
                                        colorStudioBytesLoader = loader
                                        currentTab = CompanionNavTab.COLORIZE
                                        currentRoute = CompanionRoute.MainTabs
                                    },
                                    onBack = { _, _ ->
                                        currentRoute = CompanionRoute.Details(route.mangaId)
                                        activePc?.let { pc ->
                                            scope.launch { app.apiClient.syncProgressWithPc(pc) }
                                        }
                                    }
                                )
                            } else {
                                currentRoute = CompanionRoute.MainTabs
                            }
                        }

                        is CompanionRoute.Details -> {
                            val manga = mangaList.firstOrNull { it.mangaId == route.mangaId }
                            if (manga != null) {
                                AndroidMangaDetailsScreen(
                                    manga = manga,
                                    db = app.database,
                                    transferManager = app.transferManager,
                                    colorManager = app.colorizationManager,
                                    onOpenReader = { chIdx, pIdx ->
                                        currentRoute = CompanionRoute.Reader(manga.mangaId, chIdx, pIdx)
                                    },
                                    onOpenColorizeChapter = { ch ->
                                        colorStudioChapter = ch
                                        colorStudioPageKey = null
                                        colorStudioBytesLoader = null
                                        currentTab = CompanionNavTab.COLORIZE
                                        currentRoute = CompanionRoute.MainTabs
                                    },
                                    onBack = { currentRoute = CompanionRoute.MainTabs }
                                )
                            } else {
                                currentRoute = CompanionRoute.MainTabs
                            }
                        }

                        CompanionRoute.MainTabs -> {
                            Scaffold(
                                bottomBar = {
                                    NavigationBar(containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
                                        CompanionNavTab.entries.forEach { tab ->
                                            NavigationBarItem(
                                                selected = currentTab == tab,
                                                onClick = {
                                                    currentTab = tab
                                                    if (tab == CompanionNavTab.TRANSFERS && activePc != null) {
                                                        scope.launch { runCatching { app.transferManager.pollPendingFromPc(activePc) } }
                                                    }
                                                },
                                                icon = {
                                                    if (tab == CompanionNavTab.TRANSFERS && activeTransferCount > 0) {
                                                        BadgedBox(badge = { Badge { Text("$activeTransferCount") } }) {
                                                            Icon(tab.icon, contentDescription = tab.label)
                                                        }
                                                    } else {
                                                        Icon(tab.icon, contentDescription = tab.label)
                                                    }
                                                },
                                                label = { Text(tab.label, maxLines = 1) }
                                            )
                                        }
                                    }
                                }
                            ) { innerPadding ->
                                Box(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
                                    AnimatedContent(
                                        targetState = currentTab,
                                        transitionSpec = { fadeIn(tween(animMs)).togetherWith(fadeOut(tween(animMs))) },
                                        label = "TabContent"
                                    ) { tab ->
                                        when (tab) {
                                            CompanionNavTab.HOME -> HomeScreen(
                                                db = app.database,
                                                api = app.apiClient,
                                                transferManager = app.transferManager,
                                                onOpenManga = { m -> currentRoute = CompanionRoute.Details(m.mangaId) },
                                                onContinueReading = { m, ch, p ->
                                                    val idx = chaptersMap[m.mangaId]?.indexOfFirst { it.chapterId == ch.chapterId }?.coerceAtLeast(0) ?: 0
                                                    currentRoute = CompanionRoute.Reader(m.mangaId, idx, p)
                                                },
                                                onOpenConnect = { currentTab = CompanionNavTab.CONNECT },
                                                onOpenTransfers = { currentTab = CompanionNavTab.TRANSFERS },
                                                onOpenLibrary = { currentTab = CompanionNavTab.LIBRARY }
                                            )

                                            CompanionNavTab.LIBRARY -> LibraryScreen(
                                                db = app.database,
                                                api = app.apiClient,
                                                transferManager = app.transferManager,
                                                pcImageLoader = pcImageLoader,
                                                onOpenManga = { m -> currentRoute = CompanionRoute.Details(m.mangaId) },
                                                onOpenConnect = { currentTab = CompanionNavTab.CONNECT }
                                            )

                                            CompanionNavTab.TRANSFERS -> TransfersScreen(
                                                db = app.database,
                                                transferManager = app.transferManager,
                                                onOpenConnect = { currentTab = CompanionNavTab.CONNECT }
                                            )

                                            CompanionNavTab.COLORIZE -> ColorizationStudioScreen(
                                                db = app.database,
                                                colorManager = app.colorizationManager,
                                                preselectedChapter = colorStudioChapter,
                                                activePageKey = colorStudioPageKey,
                                                activePageBytesLoader = colorStudioBytesLoader
                                            )

                                            CompanionNavTab.CONNECT -> ConnectAndSettingsScreen(
                                                db = app.database,
                                                api = app.apiClient,
                                                transferManager = app.transferManager,
                                                colorManager = app.colorizationManager,
                                                onLaunchQrScanner = { currentRoute = CompanionRoute.QrScanner }
                                            )
                                        }
                                    }
                                    pairingToast?.let { toast ->
                                        Snackbar(
                                            action = { TextButton(onClick = { pairingToast = null }) { Text("OK") } }
                                        ) { Text(toast) }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
