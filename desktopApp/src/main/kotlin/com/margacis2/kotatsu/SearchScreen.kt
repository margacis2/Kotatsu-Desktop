package com.margacis2.kotatsu

import androidx.compose.ui.window.Tray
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


@OptIn(DirectParsersAccess::class, ExperimentalComposeUiApi::class)
@Composable
fun MangaSearchScreen(
    service: MangaService,
    appSettings: AppSettings,
    onSettingsChanged: (AppSettings) -> Unit,
    searchQuery: String,
    searchTriggerTick: Int,
    lockedSource: MangaParserSource?,
    onLockedSourceChanged: (MangaParserSource?) -> Unit,
    onMangaClick: (Manga, MangaParserSource) -> Unit
) {
    val scope = rememberCoroutineScope()
    var selectedLanguage by remember(appSettings.defaultLanguage) { mutableStateOf(appSettings.defaultLanguage) }

    val hideNsfw = appSettings.hideNsfw
    var selectedSort by remember { mutableStateOf(SortOrder.POPULARITY) }
    var selectedTags by remember { mutableStateOf<Set<MangaTag>>(emptySet()) }
    var selectedTypeFilter by remember { mutableStateOf("ALL") } // ALL, MANGA, COMICS, MANHWA, MANHUA, NSFW
    var selectedGenreName by remember { mutableStateOf<String?>(null) }
    var filterOptions by remember { mutableStateOf<MangaListFilterOptions?>(null) }
    val effectiveHideNsfw = if (selectedTypeFilter == "NSFW") {
        false
    } else hideNsfw
    val availableSources = remember(selectedLanguage, effectiveHideNsfw, selectedTypeFilter, appSettings.enableAllSources, appSettings.disabledSourceNames) {
        val base = if (selectedLanguage == "multi") {
            service.getFilteredSources(language = "all", hideNsfw = effectiveHideNsfw)
                .filter { it.locale.isBlank() }
        } else {
            service.getFilteredSources(language = selectedLanguage, hideNsfw = effectiveHideNsfw)
        }
        base.filter { src ->
            val enabledOk = appSettings.enableAllSources || src.name !in appSettings.disabledSourceNames
            val isNsfwSrc = service.isNsfwSource(src)
            val typeOk = when (selectedTypeFilter) {
                "ALL" -> true
                "NSFW" -> isNsfwSrc
                "MANGA" -> src.contentType.name == "MANGA"
                "COMICS" -> src.contentType.name == "COMICS"
                "MANHWA" -> src.locale.equals("ko", ignoreCase = true) ||
                        src.title.contains("manhwa", ignoreCase = true) ||
                        src.title.contains("webtoon", ignoreCase = true) ||
                        src.title.contains("toon", ignoreCase = true)
                "MANHUA" -> src.locale.equals("zh", ignoreCase = true) ||
                        src.title.contains("manhua", ignoreCase = true)
                else -> true
            }
            enabledOk && typeOk
        }
    }
    var multiSourceResults by remember { mutableStateOf<Map<MangaParserSource, List<Manga>>>(emptyMap()) }
    var failedSources by remember { mutableStateOf<Map<MangaParserSource, String>>(emptyMap()) }
    var viewedSource by remember { mutableStateOf(lockedSource) }
    var statusText by remember { mutableStateOf("Loading catalog...") }
    var isLoading by remember { mutableStateOf(false) }
    var isLoadingMore by remember { mutableStateOf(false) }
    var canLoadMore by remember { mutableStateOf(true) }
    var activeSearchJob by remember { mutableStateOf<Job?>(null) }
    var showSearchLangDialog by remember { mutableStateOf(false) }
    var previewImage by remember { mutableStateOf<PreviewImageItem?>(null) }

    val dynamicLanguageOptions = remember(appSettings.enableAllSources, appSettings.disabledSourceNames, effectiveHideNsfw) {
        val activeSources = MangaParserSource.entries
            .distinctBy { it.name }
            .filter { src ->
                val brokenOk = !src.isBroken
                val enabledOk = appSettings.enableAllSources || src.name !in appSettings.disabledSourceNames
                val nsfwOk = !effectiveHideNsfw || !service.isNsfwSource(src)
                brokenOk && enabledOk && nsfwOk
            }
        val countsByCode = activeSources
            .groupingBy { it.locale.trim().lowercase().ifBlank { "multi" } }
            .eachCount()

        val sortedEntries = countsByCode.entries
            .map { (code, count) ->
                val readableName = when (code) {
                    "multi" -> "Multi-language"
                    else -> java.util.Locale.forLanguageTag(code)
                        .getDisplayLanguage(java.util.Locale.ENGLISH)
                        .replaceFirstChar { it.uppercase() }
                        .ifBlank { code.uppercase() }
                }
                code to "$readableName (${code.uppercase()}) • $count"
            }
            .sortedBy { it.second }

        listOf("all" to "All Languages (${activeSources.size})") + sortedEntries
    }

    LaunchedEffect(viewedSource) {
        selectedTags = emptySet()
        val target = viewedSource
        filterOptions = if (target != null) {
            try {
                service.getSourceFilterOptions(target)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        } else {
            null
        }
    }
    fun triggerGlobalSearch() {
        activeSearchJob?.cancel()
        activeSearchJob = scope.launch {
            isLoading = true
            canLoadMore = false
            multiSourceResults = emptyMap()
            failedSources = emptyMap()
            viewedSource = null
            val targets = availableSources.take(appSettings.maxSearchSources)
            statusText = if (searchQuery.isBlank()) {
                "Browsing ${targets.size} sources..."
            } else {
                "Searching ${targets.size} sources for \"$searchQuery\"..."
            }
            try {
                service.searchAcrossSources(
                    sourcesToSearch = targets, query = searchQuery, sortOrder = selectedSort, hideNsfw = effectiveHideNsfw
                ).collect { hit ->
                    val hitError = hit.errorMessage
                    if (hitError != null) {
                        failedSources = failedSources + (hit.source to hitError)
                    } else if (hit.results.isNotEmpty()) {
                        val wasEmpty = multiSourceResults.isEmpty()
                        multiSourceResults = multiSourceResults + (hit.source to hit.results)
                        if (wasEmpty) {
                            viewedSource = hit.source
                        }
                    }
                    statusText = "Found matches in ${multiSourceResults.size} source(s) (${failedSources.size} failed)..."
                }
                statusText = if (multiSourceResults.isEmpty()) {
                    "No results found across ${targets.size} sources (${failedSources.size} failed)."
                } else {
                    "Done! ${multiSourceResults.size} source(s) loaded" +
                        if (failedSources.isNotEmpty()) " (${failedSources.size} failed)" else "."
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                statusText = "Search error: ${e.message}"
            } finally {
                isLoading = false
            }
        }
    }

    fun triggerSingleSourceSearch(
        targetSource: MangaParserSource, tagsToUse: Set<MangaTag> = selectedTags, sortToUse: SortOrder = selectedSort
    ) {
        activeSearchJob?.cancel()
        activeSearchJob = scope.launch {
            isLoading = true
            canLoadMore = true
            failedSources = emptyMap()
            statusText = "Loading ${targetSource.title}..."
            try {
                val results = service.searchManga(
                    source = targetSource,
                    query = searchQuery,
                    selectedTags = tagsToUse,
                    sortOrder = sortToUse,
                    hideNsfw = effectiveHideNsfw,
                    offset = 0
                )
                multiSourceResults = mapOf(targetSource to results)
                viewedSource = targetSource
                canLoadMore = results.isNotEmpty()
                statusText = "Found ${results.size} results on ${targetSource.title}"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                multiSourceResults = emptyMap()
                viewedSource = targetSource
                failedSources = mapOf(targetSource to (e.message ?: e.javaClass.simpleName))
                statusText = "Error on ${targetSource.title}: ${e.message}"
            } finally {
                isLoading = false
            }
        }
    }

    fun loadMoreForCurrentSource() {
        val target = viewedSource ?: return
        if (isLoading || isLoadingMore || !canLoadMore) return
        val existing = multiSourceResults[target].orEmpty()
        scope.launch {
            isLoadingMore = true
            runCatching {
                service.searchManga(
                    source = target,
                    query = searchQuery,
                    selectedTags = selectedTags,
                    sortOrder = selectedSort,
                    hideNsfw = effectiveHideNsfw,
                    offset = existing.size
                )
            }.onSuccess { more ->
                val existingIds = existing.map { it.id }.toHashSet()
                val uniqueNew = more.filterNot { it.id in existingIds }
                if (uniqueNew.isEmpty()) {
                    canLoadMore = false
                } else {
                    multiSourceResults = multiSourceResults + (target to (existing + uniqueNew))
                    statusText = "Loaded ${existing.size + uniqueNew.size} results on ${target.title}"
                }
            }.onFailure { err ->
                failedSources = failedSources + (target to (err.message ?: "Pagination failed"))
            }
            isLoadingMore = false
        }
    }

    fun executeSearch() {
        val target = lockedSource
        if (target == null) {
            if (searchQuery.isBlank()) {
                val defaultSrc = availableSources.firstOrNull { it.name.contains("MANGADEX", ignoreCase = true) }
                    ?: availableSources.firstOrNull()
                if (defaultSrc != null) {
                    triggerSingleSourceSearch(defaultSrc)
                } else {
                    triggerGlobalSearch()
                }
            } else {
                triggerGlobalSearch()
            }
        } else {
            triggerSingleSourceSearch(target)
        }
    }

    // Auto-load on initial open or when lockedSource changes
    LaunchedEffect(lockedSource) {
        executeSearch()
    }
    // Trigger search automatically whenever the user submits the top search bar
    LaunchedEffect(searchTriggerTick) {
        if (searchTriggerTick > 0) {
            if (lockedSource == null && searchQuery.isNotBlank()) {
                triggerGlobalSearch()
            } else {
                executeSearch()
            }
        }
    }
    val currentSource = viewedSource
    val sourceTags = filterOptions?.availableTags?.toList().orEmpty()
    val rawManga = if (currentSource != null) multiSourceResults[currentSource].orEmpty() else emptyList()
    val displayedManga = remember(rawManga, selectedGenreName, sourceTags) {
        val activeGenre = selectedGenreName
        if (activeGenre.isNullOrBlank() || sourceTags.isNotEmpty()) {
            rawManga
        } else {
            rawManga.filter { manga ->
                manga.tags.any { it.title.equals(activeGenre, ignoreCase = true) }
            }
        }
    }

    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
// Filter & Source Bar (Search input lives in the top header!)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            SourceSelectorDropdown(
                sources = availableSources, lockedSource = lockedSource, onSourceSelected = { newSelection ->
                    onLockedSourceChanged(newSelection)
                    if (newSelection == null) {
                        if (searchQuery.isNotBlank()) triggerGlobalSearch()
                    } else {
                        triggerSingleSourceSearch(targetSource = newSelection, tagsToUse = emptySet())
                    }
                })
            val selectedLangShortLabel = remember(selectedLanguage) {
                if (selectedLanguage == "all") "All Languages"
                else if (selectedLanguage == "multi") "Multi-language"
                else {
                    val name = java.util.Locale.forLanguageTag(selectedLanguage)
                        .getDisplayLanguage(java.util.Locale.ENGLISH)
                        .replaceFirstChar { it.uppercase() }
                    if (name.isNotBlank()) "$name (${selectedLanguage.uppercase()})" else selectedLanguage.uppercase()
                }
            }
            FilterChip(
                selected = selectedLanguage != "all",
                onClick = { showSearchLangDialog = true },
                leadingIcon = {
                    Icon(Icons.Rounded.Language, contentDescription = null, modifier = Modifier.size(18.dp))
                },
                label = { Text("Lang: $selectedLangShortLabel") }
            )
            Spacer(modifier = Modifier.weight(1f))
            listOf(
                SortOrder.POPULARITY to "Popular",
                SortOrder.UPDATED to "Latest",
                SortOrder.NEWEST to "New",
                SortOrder.RATING to "Top Rated"
            ).forEach { (order, label) ->
                FilterChip(selected = selectedSort == order, onClick = {
                    selectedSort = order
                    executeSearch()
                }, label = { Text(label) })
            }
        }
        // Content Type Filter Bar: All, Manga, Comics, Manhwa, Manhua, NSFW
        Spacer(modifier = Modifier.height(6.dp))
        LazyRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth()
        ) {
            item {
                Text("Type:", style = MaterialTheme.typography.labelLarge)
            }
            val typeChips = listOf(
                "ALL" to "All",
                "MANGA" to "Manga",
                "COMICS" to "Comics",
                "MANHWA" to "Manhwa",
                "MANHUA" to "Manhua",
                "NSFW" to "NSFW"
            )
            items(typeChips) { (key, label) ->
                FilterChip(
                    selected = selectedTypeFilter == key,
                    onClick = {
                        selectedTypeFilter = key
                        if (searchQuery.isNotBlank() || lockedSource != null) {
                            executeSearch()
                        }
                    },
                    label = { Text(label) }
                )
            }
        }
        if (multiSourceResults.isNotEmpty()) {
            Spacer(modifier = Modifier.height(8.dp))
            val sourcesListState = rememberLazyListState()
            val entries = remember(multiSourceResults) { multiSourceResults.entries.toList() }
            Column(modifier = Modifier.fillMaxWidth()) {
                LazyRow(
                    state = sourcesListState,
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalMouseWheelScroll(sourcesListState),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    item {
                        Text(
                            text = "Matched Sources (${multiSourceResults.size}):",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    items(entries) { (source, list) ->
                        FilterChip(
                            selected = source == viewedSource,
                            onClick = { viewedSource = source },
                            label = { Text("${source.title} (${list.size})") })
                    }
                }
                HorizontalScrollbar(
                    adapter = rememberScrollbarAdapter(sourcesListState),
                    style = rememberVisibleScrollbarStyle(),
                    interactionSource = remember { MutableInteractionSource() },
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp)
                )
            }
        }
        val globalGenreNames = remember(multiSourceResults) {
            val discovered = multiSourceResults.values.flatten()
                .flatMap { it.tags }
                .map { it.title.trim() }
                .filter { it.isNotBlank() }
                .groupingBy { it }
                .eachCount()
                .entries
                .sortedByDescending { it.value }
                .map { it.key }
            if (discovered.isNotEmpty()) discovered.take(25)
            else listOf("Action", "Adventure", "Comedy", "Drama", "Fantasy", "Isekai", "Martial Arts", "Romance", "Sci-Fi", "Slice of Life")
        }

        Spacer(modifier = Modifier.height(6.dp))
        val genresListState = rememberLazyListState()
        Column(modifier = Modifier.fillMaxWidth()) {
            LazyRow(
                state = genresListState,
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalMouseWheelScroll(genresListState),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                item {
                    Text(
                        text = if (sourceTags.isNotEmpty() && currentSource != null) "Genres (${currentSource.title}):" else "Genres:",
                        style = MaterialTheme.typography.labelMedium
                    )
                }
                if (sourceTags.isNotEmpty() && currentSource != null) {
                    items(sourceTags.take(30)) { tag ->
                        val isSelected = tag in selectedTags
                        FilterChip(
                            selected = isSelected,
                            onClick = {
                                val updatedTags = if (isSelected) selectedTags - tag else selectedTags + tag
                                selectedTags = updatedTags
                                triggerSingleSourceSearch(targetSource = currentSource, tagsToUse = updatedTags)
                            },
                            label = { Text(tag.title) }
                        )
                    }
                } else {
                    items(globalGenreNames) { genre ->
                        val isSelected = selectedGenreName.equals(genre, ignoreCase = true)
                        FilterChip(
                            selected = isSelected,
                            onClick = {
                                selectedGenreName = if (isSelected) null else genre
                            },
                            label = { Text(genre) }
                        )
                    }
                }
            }
            HorizontalScrollbar(
                adapter = rememberScrollbarAdapter(genresListState),
                style = rememberVisibleScrollbarStyle(),
                interactionSource = remember { MutableInteractionSource() },
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp)
            )
        }
        Spacer(modifier = Modifier.height(8.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (isLoading) {
                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
            }
            Text(text = statusText, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
            currentSource?.let { src ->
                val health = service.getSourceHealthSnapshot()[src.name]
                if (health != null) {
                    val hText = if (health.isHealthy) "${src.title}: ${health.lastLatencyMs}ms" else "${src.title}: Error"
                    Text(
                        text = hText,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (health.isHealthy) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                    )
                }
            }
            if (lockedSource == null && searchQuery.isNotBlank()) {
                TextButton(onClick = { triggerGlobalSearch() }) {
                    Text("Search All")
                }
            }
        }
        val currentError = currentSource?.let { failedSources[it] }
        if (currentError != null || (failedSources.isNotEmpty() && displayedManga.isEmpty() && !isLoading)) {
            Spacer(Modifier.height(6.dp))
            Surface(
                color = MaterialTheme.colorScheme.errorContainer,
                shape = RoundedCornerShape(8.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(Icons.Rounded.Warning, null, tint = MaterialTheme.colorScheme.onErrorContainer, modifier = Modifier.size(18.dp))
                    val errSummary = currentError?.let { "${currentSource?.title}: $it" }
                        ?: failedSources.entries.take(3).joinToString(" • ") { "${it.key.title}: ${it.value}" }
                    Text(
                        text = errSummary,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.weight(1f),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    TextButton(onClick = {
                        if (currentSource != null) triggerSingleSourceSearch(currentSource) else executeSearch()
                    }) {
                        Text("Retry", color = MaterialTheme.colorScheme.onErrorContainer)
                    }
                }
            }
        }
        Spacer(modifier = Modifier.height(10.dp))
        val searchListState = rememberLazyListState()

        LazyColumn(
            state = searchListState,
            modifier = Modifier
                .fillMaxSize()
                .smoothScroll(searchListState,appSettings),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            items(displayedManga) { manga ->
                var showContextMenu by remember { mutableStateOf(false) }
                Box {
                    Card(
                        modifier = Modifier.fillMaxWidth().onPointerEvent(PointerEventType.Press) { event ->
                            when {
                                event.buttons.isSecondaryPressed -> showContextMenu = true
                                event.buttons.isPrimaryPressed -> {
                                    if (currentSource != null) {
                                        onMangaClick(manga, currentSource)
                                    }
                                }
                            }
                        }
                    ) {
                        Row(
                            modifier = Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            MangaCoverImage(
                                coverUrl = manga.coverUrl,
                                refererUrl = manga.publicUrl,
                                contentDescription = manga.title,
                                modifier = Modifier.width(70.dp).height(100.dp)
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = manga.title,
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Spacer(modifier = Modifier.height(4.dp))
                                val authorText = if (manga.authors.isEmpty()) "Unknown" else manga.authors.joinToString()
                                Text(
                                    text = "Author: $authorText", style = MaterialTheme.typography.bodySmall
                                )
                                if (manga.tags.isNotEmpty()) {
                                    Spacer(modifier = Modifier.height(4.dp))
                                    Text(
                                        text = manga.tags.take(4).joinToString(" • ") { it.title },
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }
                            }
                        }
                    }

                    DropdownMenu(
                        expanded = showContextMenu,
                        onDismissRequest = { showContextMenu = false },
                        modifier = Modifier.width(220.dp)
                    ) {
                        DropdownMenuItem(
                            leadingIcon = { Icon(Icons.AutoMirrored.Rounded.OpenInNew, null) },
                            text = { Text("Open Manga") },
                            onClick = {
                                showContextMenu = false
                                if (currentSource != null) onMangaClick(manga, currentSource)
                            }
                        )
                        val coverToView = manga.largeCoverUrl ?: manga.coverUrl
                        if (!coverToView.isNullOrBlank()) {
                            DropdownMenuItem(
                                leadingIcon = { Icon(Icons.Rounded.Image, null) },
                                text = { Text("View Cover Image") },
                                onClick = {
                                    showContextMenu = false
                                    previewImage = PreviewImageItem(manga.title, coverToView, manga.publicUrl)
                                }
                            )
                        }
                        if (manga.publicUrl.isNotBlank()) {
                            DropdownMenuItem(
                                leadingIcon = { Icon(Icons.Rounded.Language, null) },
                                text = { Text("Open in Browser") },
                                onClick = {
                                    showContextMenu = false
                                    runCatching {
                                        if (java.awt.Desktop.isDesktopSupported()) {
                                            java.awt.Desktop.getDesktop().browse(java.net.URI(manga.publicUrl))
                                        }
                                    }
                                }
                            )
                        }
                    }
                }
            }
            if (currentSource != null && displayedManga.isNotEmpty() && canLoadMore && multiSourceResults.size == 1) {
                item(key = "load_more") {
                    Box(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp), contentAlignment = Alignment.Center) {
                        if (isLoadingMore) {
                            CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                        } else {
                            OutlinedButton(onClick = { loadMoreForCurrentSource() }) {
                                Text("Load More from ${currentSource.title}")
                            }
                        }
                    }
                }
            }
        }
    }
    if (showSearchLangDialog) {
        AlertDialog(
            onDismissRequest = { showSearchLangDialog = false },
            title = { Text("Search Source Language", style = MaterialTheme.typography.headlineSmall) },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 420.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    dynamicLanguageOptions.forEach { (code, label) ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .clickable {
                                    selectedLanguage = code
                                    onSettingsChanged(appSettings.copy(defaultLanguage = code))
                                    showSearchLangDialog = false
                                    if (searchQuery.isNotBlank() || lockedSource != null) {
                                        executeSearch()
                                    }
                                }
                                .padding(vertical = 8.dp, horizontal = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            RadioButton(
                                selected = selectedLanguage == code,
                                onClick = {
                                    selectedLanguage = code
                                    onSettingsChanged(appSettings.copy(defaultLanguage = code))
                                    showSearchLangDialog = false
                                    if (searchQuery.isNotBlank() || lockedSource != null) {
                                        executeSearch()
                                    }
                                }
                            )
                            Text(text = label, style = MaterialTheme.typography.bodyLarge)
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { showSearchLangDialog = false }) { Text("Cancel") }
            }
        )
    }

    previewImage?.let { item ->
        ImagePreviewDialog(images = listOf(item), onDismiss = { previewImage = null })
    }
}
