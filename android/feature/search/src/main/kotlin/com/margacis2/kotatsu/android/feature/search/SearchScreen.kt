package com.margacis2.kotatsu.android.feature.search

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.margacis2.kotatsu.android.core.common.AndroidMangaEntity
import com.margacis2.kotatsu.android.core.database.KotatsuAndroidDatabase
import com.margacis2.kotatsu.android.core.design.*
import com.margacis2.kotatsu.android.core.parser.AndroidMangaRepository
import com.margacis2.kotatsu.android.core.parser.SourceSearchResult
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.koitharu.kotatsu.parsers.DirectParsersAccess
import org.koitharu.kotatsu.parsers.model.ContentType

@OptIn(ExperimentalMaterial3Api::class, DirectParsersAccess::class)
@Composable
fun SearchScreen(
    initialQuery: String = "",
    db: KotatsuAndroidDatabase,
    mangaRepo: AndroidMangaRepository,
    onOpenMangaDetails: (AndroidMangaEntity) -> Unit,
    onBack: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val settings by db.settings.collectAsState()

    var query by remember(initialQuery) { mutableStateOf(initialQuery) }
    var contentFilter by remember { mutableStateOf<ContentType?>(null) }
    var showNsfwUnlockDialog by remember { mutableStateOf(false) }
    var isSearching by remember { mutableStateOf(false) }
    var searchJob by remember { mutableStateOf<Job?>(null) }
    var resultsBySource by remember { mutableStateOf<List<SourceSearchResult>>(emptyList()) }

    fun triggerSearch() {
        val clean = query.trim()
        if (clean.isBlank()) return
        searchJob?.cancel()
        resultsBySource = emptyList()
        isSearching = true
        searchJob = scope.launch {
            val effectiveHideNsfw = if (contentFilter == ContentType.HENTAI) settings.hideNsfw else settings.hideNsfw
            val baseSources = mangaRepo.getFilteredSources(hideNsfw = effectiveHideNsfw)
            val scoped = when (contentFilter) {
                null -> baseSources
                ContentType.HENTAI -> baseSources.filter { mangaRepo.isNsfwSource(it) }
                else -> baseSources.filter { it.contentType == contentFilter }
            }.take(settings.maxSearchSources.coerceIn(5, 40))

            try {
                mangaRepo.searchAcrossSources(
                    clean,
                    scoped,
                    maxConcurrent = 5,
                    hideNsfw = effectiveHideNsfw
                ).collect { chunk ->
                    resultsBySource = (resultsBySource.filterNot { it.source == chunk.source } + chunk)
                        .sortedByDescending { it.results.size }
                }
            } finally {
                isSearching = false
            }
        }
    }

    LaunchedEffect(initialQuery) {
        if (initialQuery.isNotBlank()) triggerSearch()
    }

    Column(modifier = Modifier.fillMaxSize()) {
        TopAppBar(
            title = {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = { Text("Search manga across sources...") },
                    singleLine = true,
                    trailingIcon = {
                        IconButton(onClick = ::triggerSearch) {
                            Icon(AppIcons.Search, contentDescription = "Run Search")
                        }
                    },
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)
                )
            },
            navigationIcon = {
                IconButton(onClick = onBack) {
                    Icon(AppIcons.ArrowBack, contentDescription = "Back")
                }
            }
        )

        LazyRow(
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            val types = listOf<Pair<String, ContentType?>>(
                "All Types" to null,
                "Manga" to ContentType.MANGA,
                "Manhwa" to ContentType.MANHWA,
                "Manhua" to ContentType.MANHUA,
                "Comics" to ContentType.COMICS,
                "NSFW / 18+" to ContentType.HENTAI
            )
            items(types) { (label, ct) ->
                FilterChip(
                    selected = contentFilter == ct,
                    onClick = {
                        if (ct == ContentType.HENTAI && settings.hideNsfw) {
                            showNsfwUnlockDialog = true
                        } else {
                            contentFilter = ct
                        }
                    },
                    label = { Text(label) }
                )
            }
        }

        if (isSearching) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }

        val hitsOnly = remember(resultsBySource) { resultsBySource.filter { it.results.isNotEmpty() } }
        val failures = remember(resultsBySource) { resultsBySource.filter { it.errorMessage != null } }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            if (resultsBySource.isEmpty() && !isSearching) {
                item {
                    StatePlaceholderCard(
                        title = "Multi-Source Search",
                        subtitle = "Enter a manga title and tap Search to query enabled sources concurrently.",
                        actionLabel = "Search Popular",
                        onAction = {
                            query = "Solo Leveling"
                            triggerSearch()
                        }
                    )
                }
            }

            items(hitsOnly, key = { it.source.name }) { bucket ->
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "${bucket.source.title} (${bucket.results.size})",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    val safeResults = remember(bucket.results) { bucket.results.distinctBy { it.id } }
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        items(safeResults, key = { "${bucket.source.name}_${it.id}" }) { m ->
                            Column(
                                modifier = Modifier.width(114.dp).clickable {
                                    val entity = mangaRepo.toAndroidMangaEntity(
                                        m,
                                        db.mangaList.value.firstOrNull { it.mangaId == m.id }
                                    )
                                    db.upsertManga(entity)
                                    onOpenMangaDetails(entity)
                                },
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                MangaCoverArtwork(
                                    localCoverPath = null,
                                    remoteCoverUrl = m.largeCoverUrl ?: m.coverUrl,
                                    title = m.title,
                                    refererUrl = m.publicUrl,
                                    modifier = Modifier.fillMaxWidth().height(160.dp)
                                )
                                Text(
                                    m.title,
                                    style = MaterialTheme.typography.labelMedium,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
            }

            if (failures.isNotEmpty()) {
                item {
                    EditorialCard(modifier = Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                "Sources that failed to respond (${failures.size})",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.error
                            )
                            failures.forEach { fail ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        "${fail.source.title}: ${fail.errorMessage}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f)
                                    )
                                    TextButton(onClick = {
                                        scope.launch {
                                            mangaRepo.searchAcrossSources(query, listOf(fail.source), maxConcurrent = 1).collect { retried ->
                                                resultsBySource = resultsBySource.filterNot { it.source == retried.source } + retried
                                            }
                                        }
                                    }) { Text("Retry") }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showNsfwUnlockDialog) {
        AlertDialog(
            onDismissRequest = { showNsfwUnlockDialog = false },
            title = { Text("NSFW / 18+ Sources Hidden") },
            text = {
                Text(
                    "Adult manga, doujinshi, and hentai sources are hidden by default. " +
                        "Enable NSFW sources to search them? You can re-enable Hide NSFW anytime in Settings."
                )
            },
            confirmButton = {
                Button(onClick = {
                    db.updateSettings(settings.copy(hideNsfw = false))
                    contentFilter = ContentType.HENTAI
                    showNsfwUnlockDialog = false
                }) { Text("Show NSFW Sources") }
            },
            dismissButton = {
                TextButton(onClick = { showNsfwUnlockDialog = false }) { Text("Keep Hidden") }
            }
        )
    }
}
