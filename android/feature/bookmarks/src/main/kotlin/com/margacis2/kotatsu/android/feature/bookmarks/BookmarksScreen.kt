package com.margacis2.kotatsu.android.feature.bookmarks

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.margacis2.kotatsu.android.core.common.AndroidChapterEntity
import com.margacis2.kotatsu.android.core.common.AndroidMangaEntity
import com.margacis2.kotatsu.android.core.common.FormatUtils
import com.margacis2.kotatsu.android.core.database.KotatsuAndroidDatabase
import com.margacis2.kotatsu.android.core.design.*

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BookmarksScreen(
    db: KotatsuAndroidDatabase,
    onOpenReader: (AndroidMangaEntity, AndroidChapterEntity, Int) -> Unit,
    onOpenMangaDetails: (AndroidMangaEntity) -> Unit,
    onBack: () -> Unit
) {
    val bookmarks by db.bookmarks.collectAsState()
    val mangaList by db.mangaList.collectAsState()
    val chaptersMap by db.chaptersByManga.collectAsState()
    var query by remember { mutableStateOf("") }

    val filtered = remember(bookmarks, query) {
        val q = query.trim()
        if (q.isBlank()) bookmarks
        else bookmarks.filter {
            it.mangaTitle.contains(q, ignoreCase = true) ||
                it.chapterTitle.contains(q, ignoreCase = true) ||
                it.note.contains(q, ignoreCase = true)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Bookmarks (${filtered.size})") },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(AppIcons.ArrowBack, "Back") }
                }
            )
        }
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = { Text("Filter bookmarks...") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)
            )
            if (filtered.isEmpty()) {
                Box(Modifier.fillMaxSize().padding(16.dp), contentAlignment = Alignment.Center) {
                    StatePlaceholderCard(
                        title = "No Page Bookmarks",
                        subtitle = "Tap the bookmark icon while reading any page to save exact page shortcuts."
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    items(filtered, key = { it.id }) { bm ->
                        val manga = mangaList.firstOrNull { it.mangaId == bm.mangaId }
                        val chapter = chaptersMap[bm.mangaId]?.firstOrNull { it.chapterId == bm.chapterId }
                        EditorialCard(
                            onClick = {
                                if (manga != null && chapter != null) {
                                    onOpenReader(manga, chapter, bm.pageIndex)
                                } else if (manga != null) {
                                    onOpenMangaDetails(manga)
                                }
                            }
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(12.dp),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                MangaCoverArtwork(
                                    localCoverPath = manga?.coverPath,
                                    remoteCoverUrl = manga?.remoteCoverUrl,
                                    title = bm.mangaTitle,
                                    modifier = Modifier.size(width = 48.dp, height = 68.dp)
                                )
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(bm.mangaTitle, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text("${bm.chapterTitle} • Page ${bm.pageIndex + 1}", style = MaterialTheme.typography.bodySmall)
                                    Text(FormatUtils.formatTimestamp(bm.createdAt), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                IconButton(onClick = { db.toggleBookmark(bm) }) {
                                    Icon(AppIcons.Delete, "Delete Bookmark")
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
