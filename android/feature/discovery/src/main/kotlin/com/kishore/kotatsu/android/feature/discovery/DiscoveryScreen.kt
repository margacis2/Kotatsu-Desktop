package com.kishore.kotatsu.android.feature.discovery

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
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
import com.kishore.kotatsu.android.core.common.AndroidMangaEntity
import com.kishore.kotatsu.android.core.database.KotatsuAndroidDatabase
import com.kishore.kotatsu.android.core.design.*
import com.kishore.kotatsu.android.core.parser.AndroidMangaRepository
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
    ENABLED("Enabled")
}

@OptIn(ExperimentalMaterial3Api::class, DirectParsersAccess::class, InternalParsersApi::class)
@Composable
fun DiscoveryScreen(
    db: KotatsuAndroidDatabase,
    mangaRepo: AndroidMangaRepository,
    onOpenMangaDetails: (AndroidMangaEntity) -> Unit,
    onOpenGlobalSearch: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val settings by db.settings.collectAsState()
    val healthMap by mangaRepo.healthRecords.collectAsState()

    val availableLanguages = remember(settings.hideNsfw) {
        mangaRepo.getAvailableLanguages(hideNsfw = settings.hideNsfw)
    }
    val selectedLangs = settings.selectedBrowseLanguages

    val allCatalogSources = remember(selectedLangs, settings.hideNsfw) {
        mangaRepo.getCatalogSources(
            selectedLanguages = selectedLangs,
            hideNsfw = settings.hideNsfw,
            includeDisabled = true
        )
    }
    val enabledCatalogSources = remember(allCatalogSources, settings.disabledSourceNames) {
        allCatalogSources.filter { it.name !in settings.disabledSourceNames }
    }

    var browseTab by remember { mutableIntStateOf(0) } // 0 = Catalog, 1 = Sources Directory
    var selectedSource by remember {
        mutableStateOf(
            enabledCatalogSources.firstOrNull { it.name == settings.recentSourceNames.firstOrNull() }
                ?: enabledCatalogSources.firstOrNull()
                ?: mangaRepo.getDefaultBrowseSource()
        )
    }
    var sortOrders by remember(selectedSource) {
        mutableStateOf(mangaRepo.getAvailableSortOrders(selectedSource))
    }
    var selectedSort by remember(selectedSource) {
        mutableStateOf(
            sortOrders.firstOrNull { it == SortOrder.POPULARITY }
                ?: sortOrders.firstOrNull()
                ?: SortOrder.POPULARITY
        )
    }
    var filterOptions by remember(selectedSource) { mutableStateOf(MangaListFilterOptions()) }
    var selectedTags by remember(selectedSource) { mutableStateOf<Set<MangaTag>>(emptySet()) }
    var items by remember { mutableStateOf<List<Manga>>(emptyList()) }
    var isLoading by remember { mutableStateOf(false) }
    var errorMsg by remember { mutableStateOf<String?>(null) }

    var showLanguageDialog by remember { mutableStateOf(false) }
    var showFilterSheet by remember { mutableStateOf(false) }
    var sourceQuery by remember { mutableStateOf("") }
    var quickCat by remember { mutableStateOf(SourceQuickCategory.ALL) }
    var sourceSort by remember { mutableStateOf(SourceSortMode.RECOMMENDED) }

    fun loadPage(offset: Int, append: Boolean) {
        scope.launch {
            isLoading = true
            errorMsg = null
            val res = mangaRepo.browseManga(
                source = selectedSource,
                offset = offset,
                sortOrder = selectedSort,
                filter = MangaListFilter(tags = selectedTags)
            )
            if (res.sourceError != null) {
                errorMsg = "${selectedSource.title}: ${res.sourceError}"
                if (!append) items = emptyList()
            } else {
                items = if (append) (items + res.items).distinctBy { it.id } else res.items
            }
            isLoading = false
        }
    }

    LaunchedEffect(selectedSource, selectedSort, selectedTags) {
        if (browseTab == 0) {
            loadPage(offset = 0, append = false)
            mangaRepo.getFilterOptions(selectedSource).onSuccess { filterOptions = it }
        }
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val isTablet = maxWidth >= 600.dp
        val isWide = maxWidth >= 840.dp

        Column(modifier = Modifier.fillMaxSize()) {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            if (browseTab == 0) selectedSource.title else "Source Directory (${allCatalogSources.size})",
                            style = MaterialTheme.typography.titleLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        val langBadge = if (selectedLangs.isEmpty()) "All Languages"
                        else selectedLangs.joinToString(", ") { it.uppercase() }
                        Text(
                            if (browseTab == 0) {
                                "${selectedSource.locale.uppercase().ifBlank { "MULTI" }} • ${selectedSort.name.lowercase().replace('_', ' ')} • $langBadge"
                            } else {
                                "${enabledCatalogSources.size} active of ${allCatalogSources.size} sources • $langBadge"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                },
                actions = {
                    TextButton(onClick = { showLanguageDialog = true }) {
                        Text(
                            if (selectedLangs.isEmpty()) "Lang: All" else "Lang (${selectedLangs.size})",
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                    if (browseTab == 0) {
                        IconButton(onClick = { showFilterSheet = true }) {
                            Icon(AppIcons.Filter, contentDescription = "Genres & Tags")
                        }
                    }
                    IconButton(onClick = onOpenGlobalSearch) {
                        Icon(AppIcons.Search, contentDescription = "Global Search")
                    }
                }
            )

            // Primary navigation strip: Catalog vs Sources Directory + Quick Language Chips
            LazyRow(
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                item {
                    FilterChip(
                        selected = browseTab == 0,
                        onClick = { browseTab = 0 },
                        label = { Text("Catalog") }
                    )
                }
                item {
                    FilterChip(
                        selected = browseTab == 1,
                        onClick = { browseTab = 1 },
                        label = { Text("All Sources (${allCatalogSources.size})") }
                    )
                }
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
                if (selectedLangs.isNotEmpty()) {
                    item {
                        InputChip(
                            selected = true,
                            onClick = { db.updateSettings(settings.copy(selectedBrowseLanguages = emptySet())) },
                            label = { Text("Reset Lang") },
                            trailingIcon = { Icon(AppIcons.Close, null, Modifier.size(14.dp)) }
                        )
                    }
                }
            }

            if (browseTab == 0) {
                // Catalog Mode
                if (sortOrders.isNotEmpty()) {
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
                    LazyRow(
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 2.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        items(selectedTags.toList(), key = { it.key }) { tag ->
                            InputChip(
                                selected = true,
                                onClick = { selectedTags = selectedTags - tag },
                                label = { Text(tag.title) },
                                trailingIcon = { Icon(AppIcons.Close, null, Modifier.size(14.dp)) }
                            )
                        }
                    }
                }

                Box(modifier = Modifier.fillMaxSize()) {
                    when {
                        isLoading && items.isEmpty() -> {
                            LazyVerticalGrid(
                                columns = GridCells.Adaptive(if (isTablet) 138.dp else 112.dp),
                                contentPadding = PaddingValues(12.dp),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                                modifier = Modifier.fillMaxSize()
                            ) {
                                items(12) {
                                    Surface(
                                        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.65f),
                                        shape = RoundedCornerShape(12.dp),
                                        modifier = Modifier.fillMaxWidth().height(172.dp)
                                    ) {}
                                }
                            }
                        }
                        errorMsg != null && items.isEmpty() -> {
                            Box(modifier = Modifier.fillMaxSize().padding(16.dp), contentAlignment = Alignment.Center) {
                                StatePlaceholderCard(
                                    title = "Source Load Failed",
                                    subtitle = errorMsg.orEmpty(),
                                    actionLabel = "Retry ${selectedSource.title}",
                                    onAction = { loadPage(0, append = false) }
                                )
                            }
                        }
                        items.isEmpty() -> {
                            Box(modifier = Modifier.fillMaxSize().padding(16.dp), contentAlignment = Alignment.Center) {
                                StatePlaceholderCard(
                                    title = "No Manga Found",
                                    subtitle = "Try clearing active genre filters or switching to another source.",
                                    actionLabel = "Browse Sources",
                                    onAction = { browseTab = 1 }
                                )
                            }
                        }
                        else -> {
                            LazyVerticalGrid(
                                columns = GridCells.Adaptive(if (isTablet) 138.dp else 112.dp),
                                contentPadding = PaddingValues(12.dp),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                                modifier = Modifier.fillMaxSize()
                            ) {
                                items(items, key = { it.id }) { m ->
                                    Column(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        EditorialCard(
                                            onClick = {
                                                val existing = db.mangaList.value.firstOrNull { it.mangaId == m.id }
                                                val entity = mangaRepo.toAndroidMangaEntity(m, existing)
                                                db.upsertManga(entity)
                                                onOpenMangaDetails(entity)
                                            },
                                            cornerRadius = 12.dp
                                        ) {
                                            MangaCoverArtwork(
                                                localCoverPath = null,
                                                remoteCoverUrl = m.largeCoverUrl ?: m.coverUrl,
                                                title = m.title,
                                                refererUrl = m.publicUrl,
                                                modifier = Modifier.fillMaxWidth().height(if (isTablet) 196.dp else 168.dp)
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
                                        if (isLoading) {
                                            CircularProgressIndicator(modifier = Modifier.size(28.dp))
                                        } else {
                                            OutlinedButton(onClick = { loadPage(offset = items.size, append = true) }) {
                                                Text("Load More (${items.size} loaded)")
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
                            SourceQuickCategory.ENABLED -> src.name !in settings.disabledSourceNames
                        }
                        val queryOk = q.isBlank() ||
                            src.title.contains(q, ignoreCase = true) ||
                            src.locale.contains(q, ignoreCase = true) ||
                            src.contentType.name.contains(q, ignoreCase = true)
                        catOk && queryOk
                    }
                    when (sourceSort) {
                        SourceSortMode.RECOMMENDED -> filtered
                        SourceSortMode.NAME_ASC -> filtered.sortedBy { it.title.lowercase() }
                        SourceSortMode.LANGUAGE -> filtered.sortedWith(compareBy<MangaParserSource> { it.locale.lowercase().ifBlank { "zz" } }.thenBy { it.title.lowercase() })
                        SourceSortMode.FAVORITES -> filtered.sortedWith(
                            compareByDescending<MangaParserSource> { it.name in settings.favoriteSourceNames }
                                .thenBy { it.title.lowercase() }
                        )
                    }
                }

                Column(Modifier.fillMaxSize()) {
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
                                onClick = { quickCat = cat },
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

                    if (displayedSources.isEmpty()) {
                        Box(Modifier.fillMaxSize().padding(16.dp), contentAlignment = Alignment.Center) {
                            StatePlaceholderCard(
                                title = "No Matching Sources",
                                subtitle = "Try selecting more languages or clearing category filters.",
                                actionLabel = "Select Languages",
                                onAction = { showLanguageDialog = true }
                            )
                        }
                    } else {
                        LazyVerticalGrid(
                            columns = GridCells.Fixed(if (isWide) 3 else if (isTablet) 2 else 1),
                            contentPadding = PaddingValues(16.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier.fillMaxSize()
                        ) {
                            items(displayedSources, key = { it.name }) { src ->
                                val isDisabled = src.name in settings.disabledSourceNames
                                val isFav = src.name in settings.favoriteSourceNames
                                val isSelected = src == selectedSource
                                val h = healthMap[src.name]
                                val hueColor = remember(src.name) {
                                    val palette = listOf(
                                        Color(0xFFE05A47), Color(0xFF3E8EF7), Color(0xFF2AA876),
                                        Color(0xFF8B5CF6), Color(0xFFD97706), Color(0xFFEC4899)
                                    )
                                    palette[(src.name.hashCode().absoluteValue) % palette.size]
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
                                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(42.dp)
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
                                        Column(Modifier.weight(1f)) {
                                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                                Text(
                                                    src.title,
                                                    style = MaterialTheme.typography.titleSmall,
                                                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.SemiBold,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                    modifier = Modifier.weight(1f, fill = false)
                                                )
                                                if (isSelected) {
                                                    Badge { Text("Active") }
                                                }
                                            }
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
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                        IconButton(onClick = { mangaRepo.toggleFavoriteSource(src.name) }) {
                                            Text(
                                                if (isFav) "★" else "☆",
                                                style = MaterialTheme.typography.titleMedium,
                                                color = if (isFav) Color(0xFFFFB300) else MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                        TextButton(onClick = { scope.launch { mangaRepo.testSourceHealth(src) } }) {
                                            Text("Test")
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
                    LazyColumn(modifier = Modifier.heightIn(max = 320.dp)) {
                        items(matchingLangs, key = { it.code }) { lang ->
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

    if (showFilterSheet) {
        ModalBottomSheet(onDismissRequest = { showFilterSheet = false }) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Genres & Tags (${filterOptions.availableTags.size})", style = MaterialTheme.typography.titleMedium)
                    TextButton(onClick = { selectedTags = emptySet() }) { Text("Clear") }
                }
                if (filterOptions.availableTags.isEmpty()) {
                    Text(
                        "No genre tags reported by ${selectedSource.title}.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier.heightIn(max = 360.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        items(filterOptions.availableTags.toList(), key = { it.key }) { tag ->
                            val picked = tag in selectedTags
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(tag.title, style = MaterialTheme.typography.bodyMedium)
                                Checkbox(
                                    checked = picked,
                                    onCheckedChange = { on ->
                                        selectedTags = if (on) selectedTags + tag else selectedTags - tag
                                    }
                                )
                            }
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
