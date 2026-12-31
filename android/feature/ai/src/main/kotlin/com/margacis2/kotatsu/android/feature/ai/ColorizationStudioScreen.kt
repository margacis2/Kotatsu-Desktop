package com.margacis2.kotatsu.android.feature.ai

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.margacis2.kotatsu.android.core.ai.*
import com.margacis2.kotatsu.android.core.common.*
import com.margacis2.kotatsu.android.core.database.KotatsuAndroidDatabase
import com.margacis2.kotatsu.android.core.design.*
import com.margacis2.kotatsu.android.core.network.AndroidNetworkStack
import com.margacis2.kotatsu.android.core.parser.AndroidMangaRepository
import com.margacis2.kotatsu.android.core.reader.ReaderPageSource
import com.margacis2.kotatsu.android.core.sync.TransferManager

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ColorizationStudioScreen(
    db: KotatsuAndroidDatabase,
    networkStack: AndroidNetworkStack,
    mangaRepo: AndroidMangaRepository,
    colorManager: AndroidColorizationManager,
    panelDetector: AndroidPanelDetector,
    translationManager: MangaTranslationManager? = null,
    transferManager: TransferManager? = null,
    initialTab: Int = 0,
    onBack: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val resolvedTranslationManager = remember(translationManager) {
        translationManager ?: MangaTranslationManager.getInstance(context)
    }
    val settings by db.settings.collectAsState()
    val mangaList by db.mangaList.collectAsState()
    val chaptersMap by db.chaptersByManga.collectAsState()

    // Map legacy initialTab indices (2 -> Models, 3 -> Benchmark; 0 -> Models, 1 -> Benchmark)
    var activeTab by remember(initialTab) {
        mutableIntStateOf(if (initialTab == 1 || initialTab == 3) 1 else 0)
    }
    val requestedModelsFilter = remember(initialTab) {
        if (initialTab == 2) ModelUsageFilter.TRANSLATION else ModelUsageFilter.ALL
    }

    val sampleChapters = remember(chaptersMap, settings.hiddenStudioChapterIds, settings.hiddenStudioMangaIds) {
        chaptersMap.entries
            .filter { (mId, _) -> mId !in settings.hiddenStudioMangaIds }
            .flatMap { (_, list) ->
                val clean = list.filter { it.chapterId !in settings.hiddenStudioChapterIds }
                (clean.filter { it.isLocallyAvailable } + clean.filter { !it.isLocallyAvailable })
                    .distinctBy { it.title.ifBlank { "${it.number}" } }
                    .take(2)
            }
            .take(20)
    }
    var selectedChapterId by remember {
        val offlineCh = sampleChapters.firstOrNull { it.isLocallyAvailable }
        mutableLongStateOf(offlineCh?.chapterId ?: sampleChapters.firstOrNull()?.chapterId ?: 0L)
    }
    var pageIndex by remember { mutableIntStateOf(0) }
    var pageCount by remember { mutableIntStateOf(0) }
    var activePageSource by remember { mutableStateOf<ReaderPageSource?>(null) }

    LaunchedEffect(sampleChapters) {
        if (sampleChapters.none { it.chapterId == selectedChapterId }) {
            selectedChapterId = sampleChapters.firstOrNull { it.isLocallyAvailable }?.chapterId
                ?: sampleChapters.firstOrNull()?.chapterId ?: 0L
            pageIndex = 0
        }
    }

    val selectedPair = remember(mangaList, chaptersMap, selectedChapterId) {
        chaptersMap.entries.firstNotNullOfOrNull { (mId, list) ->
            val ch = list.firstOrNull { it.chapterId == selectedChapterId } ?: return@firstNotNullOfOrNull null
            val m = mangaList.firstOrNull { it.mangaId == mId } ?: return@firstNotNullOfOrNull null
            m to ch
        }
    }

    LaunchedEffect(selectedPair?.second?.chapterId) {
        activePageSource?.close()
        activePageSource = null
        val ch = selectedPair?.second ?: return@LaunchedEffect
        ReaderPageSource.open(context, ch, networkStack, mangaRepo).onSuccess { src ->
            activePageSource = src
            pageCount = src.pageCount
            pageIndex = pageIndex.coerceIn(0, (src.pageCount - 1).coerceAtLeast(0))
        }
    }

    DisposableEffect(Unit) {
        onDispose { activePageSource?.close() }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                windowInsets = WindowInsets(0, 0, 0, 0),
                title = { Text("AI Models & Benchmark") },
                navigationIcon = {
                    if (onBack != null) IconButton(onClick = onBack) { Icon(AppIcons.ArrowBack, "Back") }
                }
            )
        }
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            SecondaryTabRow(selectedTabIndex = activeTab) {
                Tab(
                    selected = activeTab == 0,
                    onClick = { activeTab = 0 },
                    text = { Text("Models", style = MaterialTheme.typography.labelLarge, maxLines = 1, softWrap = false) }
                )
                Tab(
                    selected = activeTab == 1,
                    onClick = { activeTab = 1 },
                    text = { Text("Benchmark", style = MaterialTheme.typography.labelLarge, maxLines = 1, softWrap = false) }
                )
            }

            if (activeTab == 0) {
                UnifiedAiModelsTab(
                    db = db,
                    colorManager = colorManager,
                    panelDetector = panelDetector,
                    translationManager = resolvedTranslationManager,
                    initialUsageFilter = requestedModelsFilter
                )
            } else {
                AiBenchmarkTab(
                    db = db,
                    colorManager = colorManager,
                    panelDetector = panelDetector,
                    translationManager = resolvedTranslationManager,
                    transferManager = transferManager,
                    activePageSource = activePageSource,
                    selectedPair = selectedPair,
                    sampleChapters = sampleChapters,
                    mangaList = mangaList,
                    onSelectChapter = { chId -> selectedChapterId = chId; pageIndex = 0 },
                    pageIndex = pageIndex,
                    pageCount = pageCount,
                    onPageIndexChange = { pageIndex = it }
                )
            }
        }
    }
}
