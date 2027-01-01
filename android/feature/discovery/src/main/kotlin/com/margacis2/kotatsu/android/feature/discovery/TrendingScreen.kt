package com.margacis2.kotatsu.android.feature.discovery

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.margacis2.kotatsu.android.core.common.AndroidMangaEntity
import com.margacis2.kotatsu.android.core.database.KotatsuAndroidDatabase
import com.margacis2.kotatsu.android.core.design.*
import com.margacis2.kotatsu.android.core.parser.AndroidMangaRepository
import com.margacis2.kotatsu.android.core.parser.DiscoverFeedState
import org.koitharu.kotatsu.parsers.DirectParsersAccess
import org.koitharu.kotatsu.parsers.model.Manga
import org.koitharu.kotatsu.parsers.model.MangaParserSource
import org.koitharu.kotatsu.parsers.model.SortOrder

private val defaultTrendingGenres = listOf(
    "All",
    "Action",
    "Adventure",
    "Comedy",
    "Drama",
    "Fantasy",
    "Isekai",
    "Romance",
    "Martial Arts",
    "Sci-Fi",
    "Horror",
    "Mystery",
    "Slice of Life",
    "Supernatural",
    "Sports",
    "Thriller"
)

@OptIn(ExperimentalMaterial3Api::class, DirectParsersAccess::class)
@Composable
fun TrendingScreen(
    db: KotatsuAndroidDatabase,
    mangaRepo: AndroidMangaRepository,
    onOpenMangaDetails: (AndroidMangaEntity) -> Unit,
    onOpenGlobalSearch: () -> Unit,
    onBack: () -> Unit
) {
    val settings by db.settings.collectAsState()
    var selectedGenre by rememberSaveable { mutableStateOf("All") }
    var refreshTick by remember { mutableIntStateOf(0) }
    var feedState by remember { mutableStateOf(DiscoverFeedState()) }
    var errorMsg by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(
        settings.selectedBrowseLanguages,
        settings.hideNsfw,
        settings.disabledSourceNames,
        refreshTick
    ) {
        errorMsg = null
        runCatching {
            mangaRepo.observeDiscoverFeed(
                selectedLanguages = settings.selectedBrowseLanguages,
                hideNsfw = settings.hideNsfw,
                preferredSort = SortOrder.POPULARITY,
                forceRefresh = refreshTick > 0
            ).collect { state ->
                feedState = state
            }
        }.onFailure { err ->
            errorMsg = err.message ?: "Failed to load trending manga"
        }
    }

    val activeShelves = remember(feedState.sections, settings.hideNsfw) {
        feedState.sections.filter { shelf ->
            shelf.items.isNotEmpty() && (!settings.hideNsfw || !mangaRepo.isNsfwSource(shelf.source))
        }
    }

    // Round-robin interleave across all healthy sources for fast Tsukimi-style variety
    val allTrending = remember(activeShelves) {
        val merged = ArrayList<Pair<MangaParserSource, Manga>>(120)
        val seen = HashSet<String>()
        val maxDepth = activeShelves.maxOfOrNull { it.items.size } ?: 0
        for (i in 0 until maxDepth) {
            for (shelf in activeShelves) {
                val item = shelf.items.getOrNull(i) ?: continue
                val key = "${shelf.source.name}:${item.id}"
                if (seen.add(key)) {
                    merged.add(shelf.source to item)
                }
            }
        }
        merged
    }

    val genreChips = remember(allTrending) {
        val dynamicCounts = LinkedHashMap<String, Int>()
        allTrending.forEach { (_, manga) ->
            manga.tags.forEach { tag ->
                val title = tag.title.trim()
                if (title.isNotBlank() && title.length <= 24) {
                    dynamicCounts[title] = (dynamicCounts[title] ?: 0) + 1
                }
            }
        }
        val dynamicTop = dynamicCounts.entries
            .sortedByDescending { it.value }
            .map { it.key }
            .filter { cand -> defaultTrendingGenres.none { it.equals(cand, ignoreCase = true) } }
            .take(10)
        defaultTrendingGenres + dynamicTop
    }

    val filteredItems = remember(allTrending, selectedGenre) {
        if (selectedGenre == "All") {
            allTrending
        } else {
            val q = selectedGenre.lowercase()
            allTrending.filter { (_, manga) ->
                manga.tags.any {
                    it.title.equals(selectedGenre, ignoreCase = true) ||
                        it.key.equals(q, ignoreCase = true) ||
                        it.title.contains(selectedGenre, ignoreCase = true)
                } || manga.title.contains(selectedGenre, ignoreCase = true) ||
                    manga.description.orEmpty().contains(selectedGenre, ignoreCase = true)
            }
        }
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val isTablet = maxWidth >= 600.dp
        val isLandscape = maxWidth > maxHeight && maxHeight < 560.dp

        Column(modifier = Modifier.fillMaxSize()) {
            TopAppBar(
                windowInsets = WindowInsets(0, 0, 0, 0),
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(AppIcons.ArrowBack, contentDescription = "Back")
                    }
                },
                title = {
                    Column {
                        Text(
                            "Trending Across Sources",
                            style = MaterialTheme.typography.titleLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        val countText = if (selectedGenre == "All") {
                            "${allTrending.size} titles • ${activeShelves.size} sources"
                        } else {
                            "${filteredItems.size} $selectedGenre titles • ${activeShelves.size} sources"
                        }
                        Text(
                            countText,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1
                        )
                    }
                },
                actions = {
                    IconButton(
                        onClick = {
                            mangaRepo.clearDiscoverCache()
                            refreshTick++
                        }
                    ) {
                        Icon(AppIcons.Refresh, contentDescription = "Refresh Trending")
                    }
                    IconButton(onClick = onOpenGlobalSearch) {
                        Icon(AppIcons.Search, contentDescription = "Global Search")
                    }
                }
            )

            if (feedState.isRefreshing) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }

            LazyRow(
                contentPadding = PaddingValues(
                    horizontal = if (isLandscape) 12.dp else 16.dp,
                    vertical = 6.dp
                ),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(genreChips, key = { it }) { genre ->
                    FilterChip(
                        selected = selectedGenre == genre,
                        onClick = { selectedGenre = genre },
                        label = { Text(genre, maxLines = 1) }
                    )
                }
            }

            when {
                feedState.isRefreshing && allTrending.isEmpty() -> {
                    LazyVerticalGrid(
                        columns = GridCells.Adaptive(if (isTablet) 138.dp else if (isLandscape) 120.dp else 110.dp),
                        contentPadding = PaddingValues(12.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier.fillMaxSize()
                    ) {
                        items(12) {
                            ShimmerBox(
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(if (isLandscape) 144.dp else 168.dp)
                            )
                        }
                    }
                }

                errorMsg != null && allTrending.isEmpty() -> {
                    Box(Modifier.fillMaxSize().padding(16.dp), contentAlignment = Alignment.Center) {
                        StatePlaceholderCard(
                            title = "Trending Load Failed",
                            subtitle = errorMsg.orEmpty(),
                            actionLabel = "Retry",
                            onAction = {
                                mangaRepo.clearDiscoverCache()
                                refreshTick++
                            }
                        )
                    }
                }

                filteredItems.isEmpty() -> {
                    Box(Modifier.fillMaxSize().padding(16.dp), contentAlignment = Alignment.Center) {
                        StatePlaceholderCard(
                            title = if (selectedGenre == "All") "No Trending Manga Yet" else "No $selectedGenre Matches",
                            subtitle = if (selectedGenre == "All") {
                                "Tap Refresh to fetch popular manga across your enabled sources."
                            } else {
                                "No loaded trending titles matched '$selectedGenre' yet. Try All or Refresh."
                            },
                            actionLabel = if (selectedGenre == "All") "Refresh" else "Show All Genres",
                            onAction = {
                                if (selectedGenre == "All") {
                                    mangaRepo.clearDiscoverCache()
                                    refreshTick++
                                } else {
                                    selectedGenre = "All"
                                }
                            }
                        )
                    }
                }

                else -> {
                    LazyVerticalGrid(
                        columns = GridCells.Adaptive(if (isTablet) 138.dp else if (isLandscape) 120.dp else 110.dp),
                        contentPadding = PaddingValues(12.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier.fillMaxSize()
                    ) {
                        items(filteredItems, key = { (src, m) -> "tr_${src.name}_${m.id}" }) { (src, m) ->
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
                                        }
                                    },
                                    cornerRadius = 12.dp
                                ) {
                                    MangaCoverArtwork(
                                        localCoverPath = null,
                                        remoteCoverUrl = m.largeCoverUrl ?: m.coverUrl,
                                        title = m.title,
                                        refererUrl = m.publicUrl,
                                        blurNsfw = settings.blurNsfwThumbnails && (mangaRepo.isNsfwSource(src) || mangaRepo.isNsfwManga(m)),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(if (isTablet) 196.dp else if (isLandscape) 148.dp else 168.dp)
                                    )
                                }
                                Text(
                                    m.title,
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    src.title,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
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
