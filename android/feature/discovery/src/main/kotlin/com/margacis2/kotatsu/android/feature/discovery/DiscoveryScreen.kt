package com.margacis2.kotatsu.android.feature.discovery

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.margacis2.kotatsu.android.core.common.AndroidMangaEntity
import com.margacis2.kotatsu.android.core.database.KotatsuAndroidDatabase
import com.margacis2.kotatsu.android.core.design.*
import com.margacis2.kotatsu.android.core.parser.AndroidMangaRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.koitharu.kotatsu.parsers.DirectParsersAccess
import org.koitharu.kotatsu.parsers.InternalParsersApi
import org.koitharu.kotatsu.parsers.model.ContentType
import org.koitharu.kotatsu.parsers.model.Manga
import org.koitharu.kotatsu.parsers.model.MangaListFilter
import org.koitharu.kotatsu.parsers.model.MangaListFilterOptions
import org.koitharu.kotatsu.parsers.model.MangaParserSource
import org.koitharu.kotatsu.parsers.model.MangaTag
import org.koitharu.kotatsu.parsers.model.SortOrder
import kotlin.math.absoluteValue

private enum class SourceSortMode(val label: String) {
    RECOMMENDED("Recommended"),
    NAME_ASC("Name A-Z"),
    LANGUAGE("Language"),
    FAVORITES("Favorites First")
}

private enum class SourceQuickCategory(val label: String) {
    ALL("All"),
    FAVORITES("Favorites"),
    RECENT("Recent"),
    MANGA("Manga"),
    MANHWA("Manhwa"),
    MANHUA("Manhua"),
    COMICS("Comics"),
    NSFW("NSFW / 18+"),
    ENABLED("Enabled")
}

private data class CachedCatalogPage(
    val items: List<Manga>,
    val endReached: Boolean,
    val filterOptions: MangaListFilterOptions,
    val savedAtMs: Long
)

private object DiscoveryMemoryCache {
    val catalogByKey = java.util.concurrent.ConcurrentHashMap<String, CachedCatalogPage>()
    const val TTL_MS = 15L * 60L * 1000L
    @Volatile var lastSelectedSourceName: String? = null
}

@OptIn(ExperimentalMaterial3Api::class, DirectParsersAccess::class, InternalParsersApi::class)
@Composable
fun DiscoveryScreen(
    db: KotatsuAndroidDatabase,
    mangaRepo: AndroidMangaRepository,
    initialTab: Int = 0,
    tabSelectionNonce: Int = 0,
    initialSourceName: String? = null,
    initialTagFilter: String? = null,
    sourceNavNonce: Int = 0,
    onOpenMangaDetails: (AndroidMangaEntity) -> Unit,
    onOpenGlobalSearch: () -> Unit,
    onOpenDownloads: (() -> Unit)? = null,
    onRequestNsfwAccess: ((() -> Unit) -> Unit)? = null,
    onBack: (() -> Unit)? = null
) {
    val scope = rememberCoroutineScope()
    val settings by db.settings.collectAsState()
    val healthMap by mangaRepo.healthRecords.collectAsState()

    val availableLanguages = remember(settings.hideNsfw) {
        runCatching { mangaRepo.getAvailableLanguages(hideNsfw = settings.hideNsfw) }.getOrDefault(emptyList())
    }
    val selectedLangs = settings.selectedBrowseLanguages

    val allCatalogSources = remember(selectedLangs, settings.hideNsfw) {
        runCatching {
            mangaRepo.getCatalogSources(
                selectedLanguages = selectedLangs,
                hideNsfw = settings.hideNsfw,
                includeDisabled = true
            )
        }.getOrDefault(emptyList())
    }
    val enabledCatalogSources = remember(allCatalogSources, settings.disabledSourceNames) {
        allCatalogSources.filter { it.name !in settings.disabledSourceNames }
    }

    var browseTab by remember { mutableIntStateOf(initialTab.coerceIn(0, 2)) } // 0 = Catalog, 1 = Sources Directory, 2 = Discover
    LaunchedEffect(initialTab, tabSelectionNonce) {
        browseTab = initialTab.coerceIn(0, 2)
    }
    var selectedSource by remember {
        mutableStateOf(
            runCatching {
                val cachedName = DiscoveryMemoryCache.lastSelectedSourceName
                enabledCatalogSources.firstOrNull { it.name == cachedName }
                    ?: allCatalogSources.firstOrNull { it.name == cachedName }
                    ?: enabledCatalogSources.firstOrNull { it.name == settings.recentSourceNames.firstOrNull() }
                    ?: enabledCatalogSources.firstOrNull()
                    ?: allCatalogSources.firstOrNull()
                    ?: mangaRepo.getDefaultBrowseSource()
            }.getOrElse { MangaParserSource.MANGATOWN }
        )
    }
    LaunchedEffect(selectedSource) {
        DiscoveryMemoryCache.lastSelectedSourceName = selectedSource.name
    }
    // Keep selectedSource valid whenever language/disabled filters change (unless explicitly navigated via See more)
    LaunchedEffect(enabledCatalogSources, allCatalogSources, sourceNavNonce) {
        if (sourceNavNonce == 0 && allCatalogSources.isNotEmpty() && selectedSource !in enabledCatalogSources && selectedSource !in allCatalogSources) {
            selectedSource = enabledCatalogSources.firstOrNull() ?: allCatalogSources.first()
        }
    }

    var sortOrders by remember(selectedSource) {
        mutableStateOf(
            runCatching { mangaRepo.getAvailableSortOrders(selectedSource) }
                .getOrElse { listOf(SortOrder.NEWEST, SortOrder.UPDATED, SortOrder.POPULARITY) }
        )
    }
    var selectedSort by remember(selectedSource, settings.defaultCatalogSortName) {
        val pref = mangaRepo.resolvePreferredSortOrder(settings.defaultCatalogSortName)
        val fallback = when (pref) {
            SortOrder.NEWEST -> sortOrders.firstOrNull { it == SortOrder.UPDATED }
            SortOrder.UPDATED -> sortOrders.firstOrNull { it == SortOrder.NEWEST }
            else -> null
        }
        mutableStateOf(
            sortOrders.firstOrNull { it == pref }
                ?: fallback
                ?: sortOrders.firstOrNull()
                ?: pref
        )
    }
    var filterOptions by remember(selectedSource) { mutableStateOf(MangaListFilterOptions()) }
    var selectedTags by remember(selectedSource) { mutableStateOf<Set<MangaTag>>(emptySet()) }
    var pendingSourceTagNav by remember { mutableStateOf<Pair<MangaParserSource, String?>?>(null) }

    LaunchedEffect(sourceNavNonce, initialSourceName, initialTagFilter) {
        if (sourceNavNonce > 0 && !initialSourceName.isNullOrBlank()) {
            val target = allCatalogSources.firstOrNull {
                it.name.equals(initialSourceName, ignoreCase = true) ||
                    it.title.equals(initialSourceName, ignoreCase = true)
            } ?: runCatching {
                mangaRepo.getFilteredSources(hideNsfw = false).firstOrNull {
                    it.name.equals(initialSourceName, ignoreCase = true) ||
                        it.title.equals(initialSourceName, ignoreCase = true)
                }
            }.getOrNull()
            if (target != null) {
                pendingSourceTagNav = target to initialTagFilter?.trim()?.takeIf { it.isNotBlank() }
                selectedSource = target
                browseTab = 0
            }
        }
    }

    LaunchedEffect(selectedSource, pendingSourceTagNav) {
        val pending = pendingSourceTagNav ?: return@LaunchedEffect
        if (selectedSource == pending.first) {
            val tagText = pending.second
            if (tagText != null) {
                val matched = runCatching { mangaRepo.getFilterOptions(selectedSource) }.getOrNull()
                    ?.getOrNull()
                    ?.availableTags
                    ?.firstOrNull {
                        it.title.equals(tagText, ignoreCase = true) ||
                            it.key.equals(tagText, ignoreCase = true) ||
                            it.title.contains(tagText, ignoreCase = true)
                    }
                selectedTags = if (matched != null) {
                    setOf(matched)
                } else {
                    setOf(MangaTag(title = tagText, key = tagText.lowercase().replace(' ', '_'), source = selectedSource))
                }
            } else {
                selectedTags = emptySet()
            }
            pendingSourceTagNav = null
        }
    }
    var items by remember { mutableStateOf<List<Manga>>(emptyList()) }
    var isLoading by remember { mutableStateOf(false) }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    var paginationError by remember { mutableStateOf<String?>(null) }
    var endReached by remember { mutableStateOf(false) }
    var activeLoadJob by remember { mutableStateOf<Job?>(null) }
    val screenMaxHeight = androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp.dp

    var showLanguageDialog by remember { mutableStateOf(false) }
    var showFilterSheet by remember { mutableStateOf(false) }
    var showNsfwUnlockDialog by remember { mutableStateOf(false) }
    var discoverForceTick by remember { mutableIntStateOf(0) }
    var discoverState by remember {
        mutableStateOf(com.margacis2.kotatsu.android.core.parser.DiscoverFeedState())
    }
    var sourceQuery by remember { mutableStateOf("") }
    var quickCat by remember { mutableStateOf(SourceQuickCategory.ALL) }
    var sourceSort by remember { mutableStateOf(SourceSortMode.RECOMMENDED) }

    fun resetAllBrowseFilters() {
        selectedTags = emptySet()
        sourceQuery = ""
        quickCat = SourceQuickCategory.ALL
        sourceSort = SourceSortMode.RECOMMENDED
        errorMsg = null
        if (settings.selectedBrowseLanguages.isNotEmpty()) {
            db.updateSettings(settings.copy(selectedBrowseLanguages = emptySet()))
        }
        val fallback = runCatching { mangaRepo.getDefaultBrowseSource() }.getOrElse { MangaParserSource.MANGATOWN }
        selectedSource = fallback
        selectedSort = SortOrder.POPULARITY
    }

    fun cancelActiveLoad() {
        activeLoadJob?.cancel()
        activeLoadJob = null
        isLoading = false
    }

    fun catalogCacheKey(src: MangaParserSource, sort: SortOrder, tags: Set<MangaTag>): String {
        val tagKey = tags.map { it.key.ifBlank { it.title } }.sorted().joinToString(",")
        return "${src.name}|${sort.name}|$tagKey|${settings.hideNsfw}"
    }

    fun loadPage(offset: Int, append: Boolean, forceRefresh: Boolean = false) {
        activeLoadJob?.cancel()
        val src = selectedSource
        val sort = selectedSort
        val tagsSnapshot = selectedTags.toSet()
        val cacheKey = catalogCacheKey(src, sort, tagsSnapshot)
        if (!append && !forceRefresh) {
            val cached = DiscoveryMemoryCache.catalogByKey[cacheKey]
            if (cached != null && cached.items.isNotEmpty() && (System.currentTimeMillis() - cached.savedAtMs) < DiscoveryMemoryCache.TTL_MS) {
                items = cached.items
                endReached = cached.endReached
                if (cached.filterOptions.availableTags.isNotEmpty()) filterOptions = cached.filterOptions
                errorMsg = null
                paginationError = null
                isLoading = false
                return
            }
        }
        activeLoadJob = scope.launch {
            isLoading = true
            if (append) paginationError = null else {
                errorMsg = null
                paginationError = null
                endReached = false
            }
            try {
                val res = mangaRepo.browseManga(
                    source = src,
                    offset = offset,
                    sortOrder = sort,
                    filter = MangaListFilter(tags = tagsSnapshot)
                )
                if (res.sourceError != null) {
                    if (append && items.isNotEmpty()) {
                        paginationError = res.sourceError
                    } else {
                        errorMsg = res.sourceError
                        items = emptyList()
                    }
                } else {
                    if (append && res.items.isEmpty()) {
                        endReached = true
                        DiscoveryMemoryCache.catalogByKey[cacheKey] = CachedCatalogPage(
                            items = items,
                            endReached = true,
                            filterOptions = filterOptions,
                            savedAtMs = System.currentTimeMillis()
                        )
                    } else {
                        val combined = if (append) items + res.items else res.items
                        val distinct = combined.distinctBy { it.id }
                        items = distinct
                        DiscoveryMemoryCache.catalogByKey[cacheKey] = CachedCatalogPage(
                            items = distinct,
                            endReached = endReached,
                            filterOptions = filterOptions,
                            savedAtMs = System.currentTimeMillis()
                        )
                    }
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                val msg = mangaRepo.classifySourceError(t, src.title)
                if (append && items.isNotEmpty()) {
                    paginationError = msg
                } else {
                    errorMsg = msg
                    items = emptyList()
                }
            } finally {
                isLoading = false
            }
        }
    }

    LaunchedEffect(selectedSource, selectedSort, selectedTags, browseTab) {
        if (browseTab == 0) {
            val src = selectedSource
            val cacheKey = catalogCacheKey(src, selectedSort, selectedTags)
            val cached = DiscoveryMemoryCache.catalogByKey[cacheKey]
            if (cached != null && cached.items.isNotEmpty() && (System.currentTimeMillis() - cached.savedAtMs) < DiscoveryMemoryCache.TTL_MS) {
                items = cached.items
                endReached = cached.endReached
                if (cached.filterOptions.availableTags.isNotEmpty()) filterOptions = cached.filterOptions
                errorMsg = null
                isLoading = false
                return@LaunchedEffect
            }
            val orders = runCatching { mangaRepo.getAvailableSortOrdersSafe(src) }
                .getOrElse { listOf(SortOrder.NEWEST, SortOrder.UPDATED, SortOrder.POPULARITY) }
            sortOrders = orders
            if (selectedSort !in orders && orders.isNotEmpty()) {
                val pref = mangaRepo.resolvePreferredSortOrder(settings.defaultCatalogSortName)
                selectedSort = orders.firstOrNull { it == pref }
                    ?: orders.firstOrNull { it == SortOrder.NEWEST }
                    ?: orders.firstOrNull { it == SortOrder.UPDATED }
                    ?: orders.first()
            }
            loadPage(offset = 0, append = false)
            mangaRepo.getFilterOptions(src)
                .onSuccess { opts ->
                    val safeTags = opts.availableTags
                        .filter { it.title.isNotBlank() || it.key.isNotBlank() }
                        .distinctBy { "${it.key}|${it.title}" }
                        .toSet()
                    val cleaned = opts.copy(availableTags = safeTags)
                    filterOptions = cleaned
                    DiscoveryMemoryCache.catalogByKey[cacheKey]?.let { cur ->
                        DiscoveryMemoryCache.catalogByKey[cacheKey] = cur.copy(filterOptions = cleaned)
                    }
                }
                .onFailure {
                    filterOptions = MangaListFilterOptions()
                }
        }
    }

    LaunchedEffect(selectedLangs, settings.hideNsfw, settings.disabledSourceNames, discoverForceTick, browseTab) {
        if (browseTab == 2) {
            mangaRepo.observeDiscoverFeed(
                selectedLanguages = selectedLangs,
                hideNsfw = settings.hideNsfw,
                forceRefresh = discoverForceTick > 0
            ).collect { state ->
                discoverState = state
            }
        }
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val isTablet = maxWidth >= 600.dp
        val isWide = maxWidth >= 840.dp
        val isLandscape = maxWidth > maxHeight && maxHeight < 560.dp

        Column(modifier = Modifier.fillMaxSize()) {
            if (isLandscape) {
                Surface(color = MaterialTheme.colorScheme.surface, tonalElevation = 2.dp) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (onBack != null) {
                            IconButton(onClick = onBack, modifier = Modifier.size(36.dp)) {
                                Icon(AppIcons.ArrowBack, contentDescription = "Back")
                            }
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                when (browseTab) {
                                    0 -> selectedSource.title
                                    2 -> "Discover"
                                    else -> "Source Directory (${allCatalogSources.size})"
                                },
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            val langBadge = if (selectedLangs.isEmpty()) "All" else selectedLangs.joinToString(",") { it.uppercase() }
                            Text(
                                when (browseTab) {
                                    0 -> "${selectedSource.locale.uppercase().ifBlank { "MULTI" }} • $langBadge"
                                    2 -> "Top ranked sources • $langBadge"
                                    else -> "${enabledCatalogSources.size}/${allCatalogSources.size} active • $langBadge"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1
                            )
                        }
                        if (settings.showBrowseIncognitoButton) {
                            IconButton(onClick = { db.updateSettings(settings.copy(incognitoMode = !settings.incognitoMode)) }, modifier = Modifier.size(36.dp)) {
                                Icon(
                                    imageVector = if (settings.incognitoMode) AppIcons.VisibilityOff else AppIcons.Visibility,
                                    contentDescription = "Toggle Incognito",
                                    tint = if (settings.incognitoMode) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        TextButton(onClick = { showLanguageDialog = true }, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)) {
                            Text(if (selectedLangs.isEmpty()) "Lang: All" else "Lang (${selectedLangs.size})", maxLines = 1)
                        }
                        if (browseTab == 0) {
                            IconButton(onClick = { loadPage(offset = 0, append = false, forceRefresh = true) }, modifier = Modifier.size(36.dp)) {
                                Icon(AppIcons.Refresh, contentDescription = "Refresh Catalog")
                            }
                            IconButton(onClick = { showFilterSheet = true }, modifier = Modifier.size(36.dp)) {
                                Icon(AppIcons.Filter, contentDescription = "Genres & Tags")
                            }
                        } else if (browseTab == 2) {
                            IconButton(
                                onClick = {
                                    mangaRepo.clearDiscoverCache()
                                    discoverForceTick++
                                },
                                modifier = Modifier.size(36.dp)
                            ) {
                                Icon(AppIcons.Refresh, contentDescription = "Refresh Discover")
                            }
                        }
                        IconButton(onClick = onOpenGlobalSearch, modifier = Modifier.size(36.dp)) {
                            Icon(AppIcons.Search, contentDescription = "Global Search")
                        }
                        if (onOpenDownloads != null) {
                            IconButton(onClick = onOpenDownloads, modifier = Modifier.size(36.dp)) {
                                Icon(AppIcons.Download, contentDescription = "Downloads & Queue")
                            }
                        }
                    }
                }
            } else {
                TopAppBar(
                    windowInsets = WindowInsets(0, 0, 0, 0),
                    navigationIcon = {
                        if (onBack != null) {
                            IconButton(onClick = onBack) {
                                Icon(AppIcons.ArrowBack, contentDescription = "Back")
                            }
                        }
                    },
                    title = {
                        Column {
                            Text(
                                when (browseTab) {
                                    0 -> selectedSource.title
                                    2 -> "Discover"
                                    else -> "Source Directory (${allCatalogSources.size})"
                                },
                                style = MaterialTheme.typography.titleLarge,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            val langBadge = if (selectedLangs.isEmpty()) "All Languages"
                            else selectedLangs.joinToString(", ") { it.uppercase() }
                            Text(
                                when (browseTab) {
                                    0 -> "${selectedSource.locale.uppercase().ifBlank { "MULTI" }} • ${selectedSort.name.lowercase().replace('_', ' ')} • $langBadge"
                                    2 -> "Fast multi-source feed • $langBadge"
                                    else -> "${enabledCatalogSources.size} active of ${allCatalogSources.size} sources • $langBadge"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    },
                    actions = {
                        if (settings.showBrowseIncognitoButton) {
                            IconButton(onClick = { db.updateSettings(settings.copy(incognitoMode = !settings.incognitoMode)) }) {
                                Icon(
                                    imageVector = if (settings.incognitoMode) AppIcons.VisibilityOff else AppIcons.Visibility,
                                    contentDescription = if (settings.incognitoMode) "Incognito On (Tap to turn off)" else "Incognito Off (Tap to turn on)",
                                    tint = if (settings.incognitoMode) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        TextButton(onClick = { showLanguageDialog = true }) {
                            Text(
                                if (selectedLangs.isEmpty()) "Lang: All" else "Lang (${selectedLangs.size})",
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                        if (browseTab == 0) {
                            IconButton(onClick = { loadPage(offset = 0, append = false, forceRefresh = true) }) {
                                Icon(AppIcons.Refresh, contentDescription = "Refresh Catalog")
                            }
                            IconButton(onClick = { showFilterSheet = true }) {
                                Icon(AppIcons.Filter, contentDescription = "Genres & Tags")
                            }
                        } else if (browseTab == 2) {
                            IconButton(
                                onClick = {
                                    mangaRepo.clearDiscoverCache()
                                    discoverForceTick++
                                }
                            ) {
                                Icon(AppIcons.Refresh, contentDescription = "Refresh Discover")
                            }
                        }
                        IconButton(onClick = onOpenGlobalSearch) {
                            Icon(AppIcons.Search, contentDescription = "Global Search")
                        }
                        if (onOpenDownloads != null) {
                            IconButton(onClick = onOpenDownloads) {
                                Icon(AppIcons.Download, contentDescription = "Downloads & Queue")
                            }
                        }
                    }
                )
            }

            // Primary navigation strip: Catalog vs Sources Directory + Quick Language & Sort Chips
            LazyRow(
                contentPadding = PaddingValues(horizontal = if (isLandscape) 12.dp else 16.dp, vertical = if (isLandscape) 2.dp else 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                item {
                    FilterChip(
                        selected = browseTab == 0,
                        onClick = { browseTab = 0 },
                        label = { Text("Catalog", maxLines = 1) }
                    )
                }
                item {
                    FilterChip(
                        selected = browseTab == 2,
                        onClick = { browseTab = 2 },
                        label = { Text("Discover", maxLines = 1) }
                    )
                }
                item {
                    FilterChip(
                        selected = browseTab == 1,
                        onClick = { browseTab = 1 },
                        label = { Text("Sources (${allCatalogSources.size})", maxLines = 1) }
                    )
                }
                if (isLandscape && browseTab == 0 && sortOrders.isNotEmpty()) {
                    items(sortOrders) { order ->
                        FilterChip(
                            selected = order == selectedSort,
                            onClick = { selectedSort = order },
                            label = { Text(order.name.lowercase().replace('_', ' ').replaceFirstChar { it.uppercase() }, maxLines = 1) }
                        )
                    }
                }
                if (!isLandscape) {
                    item {
                        AssistChip(
                            onClick = { showLanguageDialog = true },
                            label = {
                                Text(
                                    if (selectedLangs.isEmpty()) "All Languages"
                                    else selectedLangs.take(3).joinToString("+") { it.uppercase() } +
                                        if (selectedLangs.size > 3) " +${selectedLangs.size - 3}" else ""
                                )
                            }
                        )
                    }
                }
                if (selectedLangs.isNotEmpty()) {
                    item {
                        InputChip(
                            selected = true,
                            onClick = { db.updateSettings(settings.copy(selectedBrowseLanguages = emptySet())) },
                            label = { Text("Reset Lang", maxLines = 1) },
                            trailingIcon = { Icon(AppIcons.Close, null, Modifier.size(14.dp)) }
                        )
                    }
                }
            }

            if (browseTab == 0) {
                // Catalog Mode
                if (!isLandscape && sortOrders.isNotEmpty()) {
                    LazyRow(
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 2.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items(sortOrders) { order ->
                            FilterChip(
                                selected = order == selectedSort,
                                onClick = { selectedSort = order },
                                label = { Text(order.name.lowercase().replace('_', ' ').replaceFirstChar { it.uppercase() }) }
                            )
                        }
                    }
                }

                if (selectedTags.isNotEmpty()) {
                    val tagList = remember(selectedTags) { selectedTags.toList() }
                    LazyRow(
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 2.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        itemsIndexed(tagList, key = { idx, tag -> "sel_${tag.key}_${tag.title}_$idx" }) { _, tag ->
                            InputChip(
                                selected = true,
                                onClick = { selectedTags = selectedTags - tag },
                                label = { Text(tag.title.ifBlank { tag.key }) },
                                trailingIcon = { Icon(AppIcons.Close, null, Modifier.size(14.dp)) }
                            )
                        }
                        item {
                            InputChip(
                                selected = false,
                                onClick = { selectedTags = emptySet() },
                                label = { Text("Clear Tags") }
                            )
                        }
                    }
                }

                Box(modifier = Modifier.fillMaxSize()) {
                    when {
                        isLoading && items.isEmpty() -> {
                            Column(modifier = Modifier.fillMaxSize()) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text("Loading ${selectedSource.title}...", style = MaterialTheme.typography.labelMedium)
                                    TextButton(onClick = { cancelActiveLoad() }) { Text("Cancel") }
                                }
                                LazyVerticalGrid(
                                    columns = GridCells.Adaptive(if (isTablet) 138.dp else if (isLandscape) 122.dp else 112.dp),
                                    contentPadding = PaddingValues(12.dp),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    verticalArrangement = Arrangement.spacedBy(12.dp),
                                    modifier = Modifier.fillMaxSize()
                                ) {
                                    items(12) {
                                        ShimmerBox(
                                            shape = RoundedCornerShape(12.dp),
                                            modifier = Modifier.fillMaxWidth().height(if (isLandscape) 144.dp else 172.dp)
                                        )
                                    }
                                }
                            }
                        }
                        errorMsg != null && items.isEmpty() -> {
                            Box(modifier = Modifier.fillMaxSize().padding(16.dp), contentAlignment = Alignment.Center) {
                                Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    StatePlaceholderCard(
                                        title = "Source Load Failed",
                                        subtitle = errorMsg.orEmpty(),
                                        actionLabel = "Retry ${selectedSource.title}",
                                        onAction = { loadPage(0, append = false) }
                                    )
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        OutlinedButton(onClick = { browseTab = 1 }) {
                                            Text("Switch Source")
                                        }
                                        if (selectedTags.isNotEmpty() || selectedLangs.isNotEmpty()) {
                                            OutlinedButton(onClick = { resetAllBrowseFilters() }) {
                                                Text("Reset Filters")
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        items.isEmpty() -> {
                            Box(modifier = Modifier.fillMaxSize().padding(16.dp), contentAlignment = Alignment.Center) {
                                StatePlaceholderCard(
                                    title = "No Manga Found",
                                    subtitle = "Try clearing active genre filters or switching to another source.",
                                    actionLabel = if (selectedTags.isNotEmpty() || selectedLangs.isNotEmpty()) "Reset Filters" else "Browse Sources",
                                    onAction = {
                                        if (selectedTags.isNotEmpty() || selectedLangs.isNotEmpty()) resetAllBrowseFilters()
                                        else browseTab = 1
                                    }
                                )
                            }
                        }
                        else -> {
                            val safeGridItems = remember(items) { items.distinctBy { it.id } }
                            LazyVerticalGrid(
                                columns = GridCells.Adaptive(if (isTablet) 138.dp else if (isLandscape) 122.dp else 112.dp),
                                contentPadding = PaddingValues(12.dp),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                                modifier = Modifier.fillMaxSize()
                            ) {
                                itemsIndexed(safeGridItems, key = { idx, m -> "${selectedSource.name}_${m.id}_$idx" }) { _, m ->
                                    Column(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        EditorialCard(
                                            onClick = {
                                                runCatching {
                                                    val existing = db.mangaList.value.firstOrNull { it.mangaId == m.id }
                                                    val entity = mangaRepo.toAndroidMangaEntity(m, existing)
                                                    db.upsertManga(entity)
                                                    onOpenMangaDetails(entity)
                                                }.onFailure { err ->
                                                    errorMsg = "Unable to open manga: ${err.message ?: err.javaClass.simpleName}"
                                                }
                                            },
                                            cornerRadius = 12.dp
                                        ) {
                                            MangaCoverArtwork(
                                                localCoverPath = null,
                                                remoteCoverUrl = m.largeCoverUrl ?: m.coverUrl,
                                                title = m.title,
                                                refererUrl = m.publicUrl,
                                                blurNsfw = settings.blurNsfwThumbnails && (mangaRepo.isNsfwSource(selectedSource) || mangaRepo.isNsfwManga(m)),
                                                modifier = Modifier.fillMaxWidth().height(if (isTablet) 196.dp else if (isLandscape) 150.dp else 168.dp)
                                            )
                                        }
                                        Text(
                                            m.title,
                                            style = MaterialTheme.typography.labelMedium,
                                            fontWeight = FontWeight.Medium,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }

                                item(span = { GridItemSpan(maxLineSpan) }) {
                                    Box(
                                        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        when {
                                            isLoading -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                                CircularProgressIndicator(modifier = Modifier.size(24.dp))
                                                TextButton(onClick = { cancelActiveLoad() }) { Text("Cancel") }
                                            }
                                            paginationError != null -> Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                                Text(paginationError.orEmpty(), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                                                OutlinedButton(onClick = { loadPage(offset = items.size, append = true) }) {
                                                    Text("Retry Page")
                                                }
                                            }
                                            endReached -> Text("End of catalog (${items.size} loaded)", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                            else -> OutlinedButton(onClick = { loadPage(offset = items.size, append = true) }) {
                                                Text("Load More (${items.size} loaded)")
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            } else if (browseTab == 2) {
                Column(modifier = Modifier.fillMaxSize()) {
                    if (discoverState.isRefreshing) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = if (isLandscape) 12.dp else 16.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            modifier = Modifier.weight(1f),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                "${discoverState.sections.count { it.items.isNotEmpty() }} sites",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold
                            )
                            if (discoverState.isRefreshing) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(14.dp),
                                    strokeWidth = 2.dp
                                )
                                Text(
                                    "• Loading ${discoverState.liveUpdatedCount}/${discoverState.totalSources.coerceAtLeast(1)}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            } else if (discoverState.cachedCount > 0) {
                                Text(
                                    "• Cached",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        TextButton(
                            onClick = {
                                mangaRepo.clearDiscoverCache()
                                discoverForceTick++
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                            modifier = Modifier.defaultMinSize(minHeight = 28.dp)
                        ) {
                            Text(
                                if (discoverState.isRefreshing) "Refreshing..." else "Refresh",
                                style = MaterialTheme.typography.labelMedium
                            )
                        }
                    }

                    val activeShelves = remember(discoverState.sections) {
                        discoverState.sections.filter { it.items.isNotEmpty() }
                    }

                    if (activeShelves.isEmpty() && discoverState.isRefreshing) {
                        androidx.compose.foundation.lazy.LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(horizontal = if (isLandscape) 12.dp else 16.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(16.dp)
                        ) {
                            items(4) {
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    ShimmerBox(
                                        shape = RoundedCornerShape(6.dp),
                                        modifier = Modifier.width(140.dp).height(18.dp)
                                    )
                                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                        repeat(4) {
                                            ShimmerBox(
                                                shape = RoundedCornerShape(12.dp),
                                                modifier = Modifier
                                                    .width(if (isTablet) 132.dp else if (isLandscape) 104.dp else 112.dp)
                                                    .height(if (isTablet) 186.dp else if (isLandscape) 142.dp else 156.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    } else if (activeShelves.isEmpty() && !discoverState.isRefreshing) {
                        Box(Modifier.fillMaxSize().padding(16.dp), contentAlignment = Alignment.Center) {
                            StatePlaceholderCard(
                                title = "No Discover Shelves Yet",
                                subtitle = "Enable one or more sources or adjust language filters to load popular shelves.",
                                actionLabel = "Refresh Discover",
                                onAction = {
                                    mangaRepo.clearDiscoverCache()
                                    discoverForceTick++
                                }
                            )
                        }
                    } else {
                        androidx.compose.foundation.lazy.LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(14.dp)
                        ) {
                            items(activeShelves, key = { it.source.name }) { shelf ->
                                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = if (isLandscape) 12.dp else 16.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Row(
                                            modifier = Modifier.weight(1f),
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text(
                                                shelf.source.title,
                                                style = MaterialTheme.typography.titleMedium,
                                                fontWeight = FontWeight.Bold,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            Badge(
                                                containerColor = MaterialTheme.colorScheme.secondaryContainer,
                                                contentColor = MaterialTheme.colorScheme.onSecondaryContainer
                                            ) {
                                                Text(
                                                    if (shelf.isFromCache) "Cached"
                                                    else if (shelf.latencyMs > 0L) "${shelf.latencyMs}ms"
                                                    else "Live"
                                                )
                                            }
                                        }
                                        TextButton(
                                            onClick = {
                                                selectedSource = shelf.source
                                                mangaRepo.recordSourceUsed(shelf.source.name)
                                                browseTab = 0
                                            },
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                                        ) {
                                            Text("View All")
                                        }
                                    }

                                    LazyRow(
                                        contentPadding = PaddingValues(horizontal = if (isLandscape) 12.dp else 16.dp),
                                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                                    ) {
                                        items(shelf.items, key = { "${shelf.source.name}_${it.id}" }) { m ->
                                            Column(
                                                modifier = Modifier.width(if (isTablet) 132.dp else if (isLandscape) 104.dp else 112.dp),
                                                verticalArrangement = Arrangement.spacedBy(4.dp)
                                            ) {
                                                EditorialCard(
                                                    onClick = {
                                                        runCatching {
                                                            val existing = db.mangaList.value.firstOrNull { it.mangaId == m.id }
                                                            val entity = mangaRepo.toAndroidMangaEntity(m, existing)
                                                            db.upsertManga(entity)
                                                            onOpenMangaDetails(entity)
                                                        }.onFailure { err ->
                                                            errorMsg = "Unable to open manga: ${err.message ?: err.javaClass.simpleName}"
                                                        }
                                                    },
                                                    cornerRadius = 12.dp
                                                ) {
                                                    MangaCoverArtwork(
                                                        localCoverPath = null,
                                                        remoteCoverUrl = m.largeCoverUrl ?: m.coverUrl,
                                                        title = m.title,
                                                        refererUrl = m.publicUrl,
                                                        blurNsfw = settings.blurNsfwThumbnails && (mangaRepo.isNsfwSource(shelf.source) || mangaRepo.isNsfwManga(m)),
                                                        modifier = Modifier
                                                            .fillMaxWidth()
                                                            .height(if (isTablet) 186.dp else if (isLandscape) 142.dp else 156.dp)
                                                    )
                                                }
                                                Text(
                                                    m.title,
                                                    style = MaterialTheme.typography.labelMedium,
                                                    fontWeight = FontWeight.Medium,
                                                    maxLines = 2,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            } else {
                // Full Multi-Language Source Directory
                val displayedSources = remember(
                    allCatalogSources,
                    sourceQuery,
                    quickCat,
                    sourceSort,
                    settings.favoriteSourceNames,
                    settings.recentSourceNames,
                    settings.disabledSourceNames
                ) {
                    val q = sourceQuery.trim()
                    val filtered = allCatalogSources.filter { src ->
                        val catOk = when (quickCat) {
                            SourceQuickCategory.ALL -> true
                            SourceQuickCategory.FAVORITES -> src.name in settings.favoriteSourceNames
                            SourceQuickCategory.RECENT -> src.name in settings.recentSourceNames
                            SourceQuickCategory.MANGA -> src.contentType == ContentType.MANGA
                            SourceQuickCategory.MANHWA -> src.contentType == ContentType.MANHWA
                            SourceQuickCategory.MANHUA -> src.contentType == ContentType.MANHUA
                            SourceQuickCategory.COMICS -> src.contentType == ContentType.COMICS
                            SourceQuickCategory.NSFW -> mangaRepo.isNsfwSource(src)
                            SourceQuickCategory.ENABLED -> src.name !in settings.disabledSourceNames
                        }
                        val queryOk = q.isBlank() ||
                            src.title.contains(q, ignoreCase = true) ||
                            src.locale.contains(q, ignoreCase = true) ||
                            src.contentType.name.contains(q, ignoreCase = true)
                        catOk && queryOk
                    }
                    when (sourceSort) {
                        SourceSortMode.RECOMMENDED -> mangaRepo.rankSources(filtered)
                        SourceSortMode.NAME_ASC -> filtered.sortedBy { it.title.lowercase() }
                        SourceSortMode.LANGUAGE -> filtered.sortedWith(compareBy<MangaParserSource> { it.locale.lowercase().ifBlank { "zz" } }.thenBy { it.title.lowercase() })
                        SourceSortMode.FAVORITES -> filtered.sortedWith(
                            compareByDescending<MangaParserSource> { it.name in settings.favoriteSourceNames }
                                .thenBy { it.title.lowercase() }
                        )
                    }
                }

                Column(Modifier.fillMaxSize()) {
                    if (!isLandscape) {
                        OutlinedTextField(
                            value = sourceQuery,
                            onValueChange = { sourceQuery = it },
                            placeholder = { Text("Search ${allCatalogSources.size} sources (English, Tamil, MangaDex...)") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)
                        )
                        LazyRow(
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            items(SourceQuickCategory.entries) { cat ->
                                FilterChip(
                                    selected = quickCat == cat,
                                    onClick = {
                                        if (cat == SourceQuickCategory.NSFW && settings.hideNsfw) {
                                            showNsfwUnlockDialog = true
                                        } else {
                                            quickCat = cat
                                        }
                                    },
                                    label = { Text(cat.label) }
                                )
                            }
                        }
                        LazyRow(
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 2.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            items(SourceSortMode.entries) { sm ->
                                AssistChip(
                                    onClick = { sourceSort = sm },
                                    label = { Text(if (sourceSort == sm) "✓ ${sm.label}" else sm.label) }
                                )
                            }
                        }
                    }

                    if (displayedSources.isEmpty()) {
                        Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (isLandscape) {
                                OutlinedTextField(
                                    value = sourceQuery,
                                    onValueChange = { sourceQuery = it },
                                    placeholder = { Text("Search ${allCatalogSources.size} sources...") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                                StatePlaceholderCard(
                                    title = "No Matching Sources",
                                    subtitle = "Try selecting more languages or clearing category filters.",
                                    actionLabel = if (sourceQuery.isNotBlank() || quickCat != SourceQuickCategory.ALL) "Reset Source Filters" else "Select Languages",
                                    onAction = {
                                        if (sourceQuery.isNotBlank() || quickCat != SourceQuickCategory.ALL) {
                                            sourceQuery = ""
                                            quickCat = SourceQuickCategory.ALL
                                        } else {
                                            showLanguageDialog = true
                                        }
                                    }
                                )
                            }
                        }
                    } else {
                        LazyVerticalGrid(
                            columns = GridCells.Fixed(if (isWide) 3 else if (isTablet || isLandscape) 2 else 1),
                            contentPadding = PaddingValues(if (isLandscape) 10.dp else 16.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier.fillMaxSize()
                        ) {
                            if (isLandscape) {
                                item(span = { GridItemSpan(maxLineSpan) }) {
                                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        OutlinedTextField(
                                            value = sourceQuery,
                                            onValueChange = { sourceQuery = it },
                                            placeholder = { Text("Search ${allCatalogSources.size} sources (English, Tamil, MangaDex...)") },
                                            singleLine = true,
                                            modifier = Modifier.fillMaxWidth()
                                        )
                                        LazyRow(
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            items(SourceQuickCategory.entries) { cat ->
                                                FilterChip(
                                                    selected = quickCat == cat,
                                                    onClick = {
                                                        if (cat == SourceQuickCategory.NSFW && settings.hideNsfw) {
                                                            showNsfwUnlockDialog = true
                                                        } else {
                                                            quickCat = cat
                                                        }
                                                    },
                                                    label = { Text(cat.label, maxLines = 1) }
                                                )
                                            }
                                            items(SourceSortMode.entries) { sm ->
                                                AssistChip(
                                                    onClick = { sourceSort = sm },
                                                    label = { Text(if (sourceSort == sm) "✓ ${sm.label}" else sm.label, maxLines = 1) }
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                            itemsIndexed(displayedSources, key = { idx, src -> "${src.name}_$idx" }) { _, src ->
                                val isDisabled = src.name in settings.disabledSourceNames
                                val isFav = src.name in settings.favoriteSourceNames
                                val isSelected = src == selectedSource
                                val h = healthMap[src.name]
                                val hueColor = remember(src.name) {
                                    val palette = listOf(
                                        Color(0xFFE05A47), Color(0xFF3E8EF7), Color(0xFF2AA876),
                                        Color(0xFF8B5CF6), Color(0xFFD97706), Color(0xFFEC4899)
                                    )
                                    palette[Math.floorMod(src.name.hashCode(), palette.size)]
                                }

                                EditorialCard(
                                    onClick = {
                                        if (!isDisabled) {
                                            selectedSource = src
                                            mangaRepo.recordSourceUsed(src.name)
                                            browseTab = 0
                                        }
                                    }
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 10.dp),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(38.dp)
                                                .clip(RoundedCornerShape(10.dp))
                                                .background(hueColor.copy(alpha = 0.2f)),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Text(
                                                src.title.take(2).uppercase(),
                                                style = MaterialTheme.typography.titleSmall,
                                                fontWeight = FontWeight.Bold,
                                                color = hueColor
                                            )
                                        }
                                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                            Text(
                                                src.title,
                                                style = MaterialTheme.typography.titleSmall,
                                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.SemiBold,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(5.dp)
                                            ) {
                                                Text(
                                                    buildString {
                                                        append(src.contentType.name)
                                                        append(" • ${src.locale.uppercase().ifBlank { "MULTI" }}")
                                                        if (h != null && h.lastLatencyMs > 0) append(" • ${h.lastLatencyMs}ms")
                                                        if ((h?.consecutiveFailures ?: 0) > 0) append(" • Error")
                                                    },
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = if ((h?.consecutiveFailures ?: 0) > 0) MaterialTheme.colorScheme.error
                                                    else MaterialTheme.colorScheme.onSurfaceVariant,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                    modifier = Modifier.weight(1f, fill = false)
                                                )
                                                if (isSelected) {
                                                    Badge { Text("Active") }
                                                }
                                                if (mangaRepo.isNsfwSource(src)) {
                                                    Badge(
                                                        containerColor = MaterialTheme.colorScheme.errorContainer,
                                                        contentColor = MaterialTheme.colorScheme.onErrorContainer
                                                    ) { Text("18+") }
                                                }
                                            }
                                        }
                                        IconButton(
                                            onClick = { mangaRepo.toggleFavoriteSource(src.name) },
                                            modifier = Modifier.size(34.dp)
                                        ) {
                                            Text(
                                                if (isFav) "★" else "☆",
                                                style = MaterialTheme.typography.titleMedium,
                                                color = if (isFav) Color(0xFFFFB300) else MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                        TextButton(
                                            onClick = { scope.launch { mangaRepo.testSourceHealth(src) } },
                                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                            modifier = Modifier.defaultMinSize(minWidth = 36.dp, minHeight = 32.dp)
                                        ) {
                                            Text("Test", maxLines = 1, softWrap = false)
                                        }
                                        Switch(
                                            checked = !isDisabled,
                                            onCheckedChange = { enabled ->
                                                val updated = if (enabled) settings.disabledSourceNames - src.name
                                                else settings.disabledSourceNames + src.name
                                                db.updateSettings(settings.copy(disabledSourceNames = updated))
                                            }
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

    if (showLanguageDialog) {
        var langSearch by remember { mutableStateOf("") }
        var draftLangs by remember(selectedLangs) { mutableStateOf(selectedLangs) }
        AlertDialog(
            onDismissRequest = { showLanguageDialog = false },
            title = { Text("Source Languages (${availableLanguages.size})") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = langSearch,
                        onValueChange = { langSearch = it },
                        placeholder = { Text("Search language (e.g. English, Tamil, ta)...") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        FilterChip(
                            selected = draftLangs.isEmpty(),
                            onClick = { draftLangs = emptySet() },
                            label = { Text("All Languages") }
                        )
                        if (draftLangs.isNotEmpty()) {
                            Text("${draftLangs.size} selected", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                    val matchingLangs = remember(availableLanguages, langSearch) {
                        val q = langSearch.trim()
                        if (q.isBlank()) availableLanguages
                        else availableLanguages.filter {
                            it.displayName.contains(q, ignoreCase = true) || it.code.contains(q, ignoreCase = true)
                        }
                    }
                    LazyColumn(modifier = Modifier.heightIn(max = (screenMaxHeight * 0.48f).coerceIn(140.dp, 320.dp))) {
                        itemsIndexed(matchingLangs, key = { idx, lang -> "${lang.code}_$idx" }) { _, lang ->
                            val checked = lang.code in draftLangs
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        draftLangs = if (checked) draftLangs - lang.code else draftLangs + lang.code
                                    }
                                    .padding(vertical = 4.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("${lang.displayName} (${lang.code.uppercase()})", style = MaterialTheme.typography.bodyMedium)
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text("${lang.sourceCount}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    Checkbox(
                                        checked = checked,
                                        onCheckedChange = { on ->
                                            draftLangs = if (on) draftLangs + lang.code else draftLangs - lang.code
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                Button(onClick = {
                    db.updateSettings(settings.copy(selectedBrowseLanguages = draftLangs))
                    showLanguageDialog = false
                }) { Text("Apply") }
            },
            dismissButton = {
                TextButton(onClick = { showLanguageDialog = false }) { Text("Cancel") }
            }
        )
    }

    if (showNsfwUnlockDialog) {
        AlertDialog(
            onDismissRequest = { showNsfwUnlockDialog = false },
            title = { Text("NSFW / 18+ Sources Hidden") },
            text = {
                Text(
                    "Adult manga, doujinshi, and hentai sources are hidden by default. " +
                        "Enable NSFW sources now? You can turn Hide NSFW back on anytime in Settings."
                )
            },
            confirmButton = {
                Button(onClick = {
                    showNsfwUnlockDialog = false
                    val unlockAction = {
                        db.updateSettings(db.settings.value.copy(hideNsfw = false))
                        quickCat = SourceQuickCategory.NSFW
                    }
                    if (onRequestNsfwAccess != null) onRequestNsfwAccess(unlockAction)
                    else unlockAction()
                }) { Text("Show NSFW Sources") }
            },
            dismissButton = {
                TextButton(onClick = { showNsfwUnlockDialog = false }) { Text("Keep Hidden") }
            }
        )
    }

    if (showFilterSheet) {
        val filterSheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        val safeTagsList = remember(filterOptions.availableTags, selectedSource) {
            val fromSource = filterOptions.availableTags
                .filter { it.title.isNotBlank() || it.key.isNotBlank() }
                .distinctBy { "${it.key}|${it.title}" }
                .sortedBy { it.title.lowercase() }
            if (fromSource.isNotEmpty()) {
                fromSource
            } else {
                listOf(
                    "Action", "Adventure", "Comedy", "Drama", "Fantasy",
                    "Horror", "Isekai", "Martial Arts", "Mystery", "Romance",
                    "Sci-Fi", "Slice of Life", "Sports", "Supernatural", "Thriller"
                ).map { g -> MangaTag(title = g, key = g.lowercase().replace(' ', '-'), source = selectedSource) }
            }
        }
        val usingFallbackTags = filterOptions.availableTags.none { it.title.isNotBlank() || it.key.isNotBlank() }
        ModalBottomSheet(onDismissRequest = { showFilterSheet = false }, sheetState = filterSheetState) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column {
                        Text("Genres & Tags (${safeTagsList.size})", style = MaterialTheme.typography.titleMedium)
                        if (usingFallbackTags) {
                            Text(
                                "Showing common genres (source did not list tags)",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    TextButton(onClick = { selectedTags = emptySet() }) { Text("Clear") }
                }
                LazyColumn(
                    modifier = Modifier.heightIn(max = (screenMaxHeight * 0.52f).coerceIn(140.dp, 360.dp)),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    itemsIndexed(safeTagsList, key = { idx, tag -> "opt_${tag.key}_${tag.title}_$idx" }) { _, tag ->
                        val picked = tag in selectedTags
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    selectedTags = if (picked) selectedTags - tag else selectedTags + tag
                                }
                                .padding(vertical = 2.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(tag.title.ifBlank { tag.key }, style = MaterialTheme.typography.bodyMedium)
                            Checkbox(
                                checked = picked,
                                onCheckedChange = { on ->
                                    selectedTags = if (on) selectedTags + tag else selectedTags - tag
                                }
                            )
                        }
                    }
                }
                Button(onClick = { showFilterSheet = false }, modifier = Modifier.fillMaxWidth()) {
                    Text("Apply Filters")
                }
                Spacer(Modifier.height(16.dp))
            }
        }
    }
}
