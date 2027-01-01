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
fun SavedLibraryScreen(
    title: String,
    emptyMessage: String,
    items: List<SavedManga>,
    isCompactGrid: Boolean = false,
    service: MangaService,
    userStore: UserDataStore,
    appSettings: AppSettings = AppSettings(),
    downloadManager: ChapterDownloadManager,
    companionServer: WindowsCompanionServer? = null,
    isCheckingUpdates: Boolean = false,
    updateStatusText: String? = null,
    onCheckUpdates: () -> Unit = {},
    onDataChanged: () -> Unit,
    onOpenManga: (SavedManga) -> Unit,
    showSnowCap: Boolean = false
) {
    var cacheRefreshTick by remember { mutableStateOf(0) }
    val downloadTasks by downloadManager.tasks.collectAsState()
    val scope = rememberCoroutineScope()


    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)

            if (items.isNotEmpty()) {
                Button(
                    enabled = !isCheckingUpdates,
                    onClick = { onCheckUpdates() }
                ) {
                    Text(if (isCheckingUpdates) "Checking..." else "Check for Updates")
                }
            }
        }

        var selectedCategoryId by remember { mutableStateOf<String?>(null) } // null = All, "__UNCATEGORIZED__" = Uncategorized
        var showNewCategoryDialog by remember { mutableStateOf(false) }
        var assignCategoriesTarget by remember { mutableStateOf<SavedManga?>(null) }
        var previewImage by remember { mutableStateOf<PreviewImageItem?>(null) }
        val categories = remember(cacheRefreshTick) { userStore.getCategories() }
        val categoryNameMap = remember(categories) { categories.associate { it.id to it.name } }
        val uncategorizedCount = remember(items, categoryNameMap) {
            items.count { saved -> saved.categoryIds.none { it in categoryNameMap } }
        }
        val filteredItems = remember(items, selectedCategoryId, categoryNameMap) {
            when (selectedCategoryId) {
                null -> items
                "__UNCATEGORIZED__" -> items.filter { saved -> saved.categoryIds.none { it in categoryNameMap } }
                else -> items.filter { selectedCategoryId in it.categoryIds }
            }
        }

        updateStatusText?.let { msg ->
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = msg,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.SemiBold
            )
        }

        Spacer(modifier = Modifier.height(12.dp))

        LazyRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)
        ) {
            item {
                FilterChip(
                    selected = selectedCategoryId == null,
                    onClick = { selectedCategoryId = null },
                    label = { Text("All (${items.size})") }
                )
            }
            if (categories.isNotEmpty()) {
                item {
                    FilterChip(
                        selected = selectedCategoryId == "__UNCATEGORIZED__",
                        onClick = { selectedCategoryId = "__UNCATEGORIZED__" },
                        label = { Text("Uncategorized ($uncategorizedCount)") }
                    )
                }
            }

            items(categories, key = { it.id }) { cat ->
                val count = items.count { cat.id in it.categoryIds }
                FilterChip(
                    selected = selectedCategoryId == cat.id,
                    onClick = { selectedCategoryId = cat.id },
                    label = { Text("${cat.name} ($count)") }
                )
            }
            item {
                AssistChip(
                    onClick = { showNewCategoryDialog = true },
                    leadingIcon = {
                        Icon(
                            Icons.Rounded.Add,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                    },
                    label = { Text("New Category") }
                )
            }
        }


        val gridState = androidx.compose.foundation.lazy.grid.rememberLazyGridState()
        val listState = rememberLazyListState()
        var sendToAndroidTarget by remember { mutableStateOf<Triple<Long, String, List<Long>>?>(null) }
        var companionNotice by remember { mutableStateOf<String?>(null) }

        if (items.isEmpty()) {
            Text(emptyMessage, style = MaterialTheme.typography.bodyMedium)
        } else if (isCompactGrid) {
            LazyVerticalGrid(
                state = gridState,
                modifier = Modifier.fillMaxSize().smoothScroll(gridState, appSettings),
                columns = GridCells.Adaptive(minSize = 150.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ){
                items(filteredItems, key = { it.id }) { saved ->
                    val cached = remember(saved.id, cacheRefreshTick) { userStore.getCachedDetails(saved.id) }
                    val newCount = maxOf(saved.newChaptersCount, cached?.newChaptersCount ?: 0)
                    val cachedChapters = cached?.chapters.orEmpty()
                    val historyEntry = remember(saved.id, cacheRefreshTick) {
                        userStore.getHistoryForManga(saved.id)
                    }
                    val (_, _, favProgress) = remember(cachedChapters, historyEntry) {
                        val pairs = cachedChapters.map { it.id to extractChapterNumber(it.number, it.title) }
                        computeSeriesProgress(
                            chaptersIdAndNum = pairs,
                            explicitReadIds = historyEntry?.readChapterIds ?: emptySet(),
                            lastChapterId = historyEntry?.lastChapterId
                        )
                    }

                    var showContextMenu by remember { mutableStateOf(false) }
                    val isDownloaded = remember(saved.id, downloadTasks) {
                        downloadManager.hasDownloadedChapters(saved.id)
                    }



                    Box {
                        Card(
                            modifier = Modifier.fillMaxWidth().onPointerEvent(PointerEventType.Press) { event ->
                                when {
                                    event.buttons.isSecondaryPressed -> showContextMenu = true
                                    event.buttons.isPrimaryPressed -> {
                                        userStore.clearFavoriteNewChapterBadge(saved.id)
                                        cacheRefreshTick++
                                        onDataChanged()
                                        onOpenManga(saved)
                                    }
                                }
                            }
                        ) {
                            Column(modifier = Modifier.padding(8.dp)) {
                                MangaCoverWithBadge(
                                    coverUrl = saved.coverUrl,
                                    title = saved.title,
                                    newChaptersCount = newCount,
                                    isDownloaded = isDownloaded,
                                    refererUrl = saved.publicUrl,
                                    progressFraction = if (cachedChapters.isNotEmpty()) favProgress else null,
                                    showSnowCap = showSnowCap,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(190.dp)
                                        .clip(RoundedCornerShape(8.dp)),

                                )
                                Spacer(modifier = Modifier.height(6.dp))
                                Text(
                                    text = saved.title,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = saved.sourceName,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.secondary
                                )
                                val assignedNames = remember(saved.categoryIds, categoryNameMap) {
                                    saved.categoryIds.mapNotNull { categoryNameMap[it] }
                                }
                                if (selectedCategoryId == null && assignedNames.isNotEmpty()) {
                                    Spacer(modifier = Modifier.height(4.dp))
                                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                        assignedNames.take(2).forEach { catLabel ->
                                            Surface(
                                                color = MaterialTheme.colorScheme.secondaryContainer,
                                                shape = RoundedCornerShape(6.dp)
                                            ) {
                                                Text(
                                                    text = catLabel,
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                                )
                                            }
                                        }
                                        if (assignedNames.size > 2) {
                                            Text(
                                                text = "+${assignedNames.size - 2}",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.secondary
                                            )
                                        }
                                    }
                                }

                            }
                        }
                        FavoriteItemContextMenu(
                            expanded = showContextMenu,
                            saved = saved,
                            userStore = userStore,
                            onDismiss = { showContextMenu = false },
                            onOpen = {
                                userStore.clearNewChaptersBadge(saved.id)
                                cacheRefreshTick++
                                onOpenManga(saved)
                            },
                            onViewCover = {
                                val url = saved.largeCoverUrl ?: saved.coverUrl
                                if (!url.isNullOrBlank()) {
                                    previewImage = PreviewImageItem(saved.title, url, saved.publicUrl)
                                }
                            },
                            onDataChanged = {
                                cacheRefreshTick++
                                onDataChanged()
                            },
                            onManageCategories = { assignCategoriesTarget = saved },
                            hasDownloads = isDownloaded,
                            onSendToAndroid = if (companionServer != null && isDownloaded) {
                                {
                                    val chIds = downloadManager.getCompanionCatalog(userStore)
                                        .find { it.mangaId == saved.id }
                                        ?.chapters?.map { it.chapterId }.orEmpty()
                                    if (chIds.isNotEmpty()) {
                                        sendToAndroidTarget = Triple(saved.id, saved.title, chIds)
                                    }
                                }
                            } else null
                        )

                    }
                }
            }
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize().smoothScroll(listState, appSettings),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                items(filteredItems, key = { it.id }) { saved ->
                    val cached = remember(saved.id, cacheRefreshTick) { userStore.getCachedDetails(saved.id) }
                    val newCount = maxOf(saved.newChaptersCount, cached?.newChaptersCount ?: 0)
                    val cachedChapters = cached?.chapters.orEmpty()
                    val historyEntry = remember(saved.id, cacheRefreshTick) {
                        userStore.getHistoryForManga(saved.id)
                    }
                    val (_, _, favProgress) = remember(cachedChapters, historyEntry) {
                        val pairs = cachedChapters.map { it.id to extractChapterNumber(it.number, it.title) }
                        computeSeriesProgress(
                            chaptersIdAndNum = pairs,
                            explicitReadIds = historyEntry?.readChapterIds ?: emptySet(),
                            lastChapterId = historyEntry?.lastChapterId
                        )
                    }
                    var showContextMenu by remember { mutableStateOf(false) }

                    Box {
                        Card(
                            modifier = Modifier.fillMaxWidth().onPointerEvent(PointerEventType.Press) { event ->
                                when {
                                    event.buttons.isSecondaryPressed -> showContextMenu = true
                                    event.buttons.isPrimaryPressed -> {
                                        userStore.clearNewChaptersBadge(saved.id)
                                        cacheRefreshTick++
                                        onOpenManga(saved)
                                    }
                                }
                            }) {
                            Row(
                                modifier = Modifier.padding(12.dp),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                MangaCoverWithBadge(
                                    coverUrl = saved.coverUrl,
                                    title = saved.title,
                                    newChaptersCount = newCount,
                                    refererUrl = saved.publicUrl,
                                    progressFraction = if (cachedChapters.isNotEmpty()) favProgress else null,
                                    showSnowCap = showSnowCap,
                                    modifier = Modifier
                                        .width(65.dp)
                                        .height(95.dp)
                                        .clip(RoundedCornerShape(8.dp))
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        saved.title,
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.Bold
                                    )
                                    Text(
                                        text = "Source: ${saved.sourceName} • ${cached?.chapters?.size ?: 0} cached chapters",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.secondary
                                    )
                                    val assignedNames = remember(saved.categoryIds, categoryNameMap) {
                                        saved.categoryIds.mapNotNull { categoryNameMap[it] }
                                    }
                                    if (selectedCategoryId == null && assignedNames.isNotEmpty()) {
                                        Spacer(modifier = Modifier.height(4.dp))
                                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                            assignedNames.take(2).forEach { catLabel ->
                                                Surface(
                                                    color = MaterialTheme.colorScheme.secondaryContainer,
                                                    shape = RoundedCornerShape(6.dp)
                                                ) {
                                                    Text(
                                                        text = catLabel,
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis,
                                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                                    )
                                                }
                                            }
                                            if (assignedNames.size > 2) {
                                                Text(
                                                    text = "+${assignedNames.size - 2}",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.secondary
                                                )
                                            }
                                        }
                                    }

                                }
                                if (newCount > 0) {
                                    Surface(
                                        color = MaterialTheme.colorScheme.primary, shape = RoundedCornerShape(12.dp)
                                    ) {
                                        Text(
                                            text = "+$newCount NEW",
                                            color = MaterialTheme.colorScheme.onPrimary,
                                            style = MaterialTheme.typography.labelMedium,
                                            fontWeight = FontWeight.Bold,
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                                        )
                                    }
                                }
                            }
                        }
                        FavoriteItemContextMenu(
                            expanded = showContextMenu,
                            saved = saved,
                            userStore = userStore,
                            onDismiss = { showContextMenu = false },
                            onOpen = {
                                userStore.clearNewChaptersBadge(saved.id)
                                cacheRefreshTick++
                                onOpenManga(saved)
                            },
                            onViewCover = {
                                val url = saved.largeCoverUrl ?: saved.coverUrl
                                if (!url.isNullOrBlank()) {
                                    previewImage = PreviewImageItem(saved.title, url, saved.publicUrl)
                                }
                            },
                            onDataChanged = {
                                cacheRefreshTick++
                                onDataChanged()
                            },
                            onManageCategories = { assignCategoriesTarget = saved },
                            hasDownloads = downloadManager.hasDownloadedChapters(saved.id),
                            onSendToAndroid = if (companionServer != null && downloadManager.hasDownloadedChapters(saved.id)) {
                                {
                                    val chIds = downloadManager.getCompanionCatalog(userStore)
                                        .find { it.mangaId == saved.id }
                                        ?.chapters?.map { it.chapterId }.orEmpty()
                                    if (chIds.isNotEmpty()) {
                                        sendToAndroidTarget = Triple(saved.id, saved.title, chIds)
                                    }
                                }
                            } else null
                        )
                    }
                }
            }
        }

        if (showNewCategoryDialog) {
            var catName by remember { mutableStateOf("") }
            AlertDialog(
                onDismissRequest = { showNewCategoryDialog = false },
                title = { Text("Create Favorites Category", fontWeight = FontWeight.Bold) },
                text = {
                    OutlinedTextField(
                        value = catName,
                        onValueChange = { catName = it },
                        label = { Text("Category Name (e.g. Reading, Completed)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                },
                confirmButton = {
                    Button(
                        enabled = catName.isNotBlank(),
                        onClick = {
                            userStore.createCategory(catName)
                            cacheRefreshTick++
                            showNewCategoryDialog = false
                        }
                    ) { Text("Create") }
                },
                dismissButton = {
                    TextButton(onClick = { showNewCategoryDialog = false }) { Text("Cancel") }
                }
            )
        }

        assignCategoriesTarget?.let { targetManga ->
            var chosenIds by remember(targetManga.id) { mutableStateOf(targetManga.categoryIds) }
            AlertDialog(
                onDismissRequest = { assignCategoriesTarget = null },
                title = { Text("Categories for ${targetManga.title}", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (categories.isEmpty()) {
                            Text("No categories created yet. Click '+ New Category' at the top of Favorites first.")
                        } else {
                            categories.forEach { cat ->
                                Row(
                                    modifier = Modifier.fillMaxWidth().clickable {
                                        chosenIds = if (cat.id in chosenIds) chosenIds - cat.id else chosenIds + cat.id
                                    },
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Checkbox(
                                        checked = cat.id in chosenIds,
                                        onCheckedChange = { checked ->
                                            chosenIds = if (checked) chosenIds + cat.id else chosenIds - cat.id
                                        }
                                    )
                                    Text(cat.name, modifier = Modifier.padding(start = 8.dp))
                                }
                            }
                        }
                    }
                },
                confirmButton = {
                    Button(onClick = {
                        userStore.setFavoriteCategories(targetManga.id, chosenIds)
                        cacheRefreshTick++
                        onDataChanged()
                        assignCategoriesTarget = null
                    }) { Text("Save") }
                },
                dismissButton = {
                    TextButton(onClick = { assignCategoriesTarget = null }) { Text("Cancel") }
                }
            )
        }
        previewImage?.let { item ->
            ImagePreviewDialog(images = listOf(item), onDismiss = { previewImage = null })
        }
        val srv = companionServer
        val sendTarget = sendToAndroidTarget
        if (srv != null && sendTarget != null) {
            SendToAndroidDialog(
                mangaId = sendTarget.first,
                mangaTitle = sendTarget.second,
                chapterIds = sendTarget.third,
                companionServer = srv,
                duplicatePolicy = appSettings.companionDuplicatePolicy,
                onDismiss = { sendToAndroidTarget = null },
                onSent = { msg -> companionNotice = msg }
            )
        }
        companionNotice?.let { msg ->
            Snackbar(modifier = Modifier.padding(16.dp), action = {
                TextButton(onClick = { companionNotice = null }) { Text("OK") }
            }) { Text(msg) }
        }
    }
}

@Composable
internal fun FavoriteItemContextMenu(
    expanded: Boolean,
    saved: SavedManga,
    userStore: UserDataStore,
    onDismiss: () -> Unit,
    onOpen: () -> Unit,
    onViewCover: () -> Unit = {},
    onDataChanged: () -> Unit,
    onManageCategories: () -> Unit,
    hasDownloads: Boolean = false,
    onSendToAndroid: (() -> Unit)? = null
) {
    DropdownMenu(
        expanded = expanded, onDismissRequest = onDismiss, modifier = Modifier.width(230.dp)
    ) {
        DropdownMenuItem(
            leadingIcon = { Icon(Icons.AutoMirrored.Rounded.OpenInNew, contentDescription = null) },
            text = { Text("Open Manga") },
            onClick = {
                onDismiss()
                onOpen()
            })
        val cover = saved.largeCoverUrl ?: saved.coverUrl
        if (!cover.isNullOrBlank()) {
            DropdownMenuItem(
                leadingIcon = { Icon(Icons.Rounded.Image, contentDescription = null) },
                text = { Text("View Cover Image") },
                onClick = {
                    onDismiss()
                    onViewCover()
                }
            )
        }
        DropdownMenuItem(
            leadingIcon = { Icon(Icons.Rounded.DoneAll, contentDescription = null) },
            text = { Text("Clear NEW Badge") },
            onClick = {
                userStore.clearNewChaptersBadge(saved.id)
                onDataChanged()
                onDismiss()
            })
        DropdownMenuItem(
            leadingIcon = {
                Icon(
                    if (saved.notifyOnUpdates) Icons.Rounded.NotificationsActive else Icons.Rounded.NotificationsOff,
                    contentDescription = null
                )
            },
            text = {
                Text(
                    if (saved.notifyOnUpdates) "New chapter alerts: ON" else "Check for new chapters & notify"
                )
            },
            onClick = {
                userStore.toggleFavoriteNotify(saved.id)
                onDataChanged()
                onDismiss()
            }
        )
        DropdownMenuItem(
            leadingIcon = { Icon(Icons.AutoMirrored.Rounded.Label, contentDescription = null) },
            text = { Text("Assign Categories") },
            onClick = {
                onDismiss()
                onManageCategories()
            }
        )
        if (hasDownloads && onSendToAndroid != null) {
            DropdownMenuItem(
                leadingIcon = { Icon(Icons.Rounded.PhoneAndroid, contentDescription = null) },
                text = { Text("Send to Android") },
                onClick = {
                    onDismiss()
                    onSendToAndroid()
                }
            )
        }

        HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
        DropdownMenuItem(leadingIcon = {
            Icon(
                Icons.Rounded.DeleteOutline, contentDescription = null, tint = MaterialTheme.colorScheme.error
            )
        }, text = { Text("Remove from Favorites", color = MaterialTheme.colorScheme.error) }, onClick = {
            userStore.removeFavorite(saved.id)
            onDataChanged()
            onDismiss()
        })
    }


}
