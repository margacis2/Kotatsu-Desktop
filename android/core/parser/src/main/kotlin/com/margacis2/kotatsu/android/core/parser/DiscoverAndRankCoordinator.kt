package com.margacis2.kotatsu.android.core.parser

import com.margacis2.kotatsu.companion.core.SourceRank
import com.margacis2.kotatsu.companion.core.SourceRankStats
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import org.koitharu.kotatsu.parsers.DirectParsersAccess
import org.koitharu.kotatsu.parsers.model.ContentRating
import org.koitharu.kotatsu.parsers.model.Manga
import org.koitharu.kotatsu.parsers.model.MangaListFilter
import org.koitharu.kotatsu.parsers.model.MangaParserSource
import org.koitharu.kotatsu.parsers.model.SortOrder
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

data class DiscoverSourceSection @OptIn(DirectParsersAccess::class) constructor(
    val source: MangaParserSource,
    val items: List<Manga>,
    val isFromCache: Boolean,
    val fetchedAtMs: Long,
    val latencyMs: Long = 0L,
    val errorMessage: String? = null
)

data class DiscoverFeedState(
    val sections: List<DiscoverSourceSection> = emptyList(),
    val isRefreshing: Boolean = false,
    val cachedCount: Int = 0,
    val liveUpdatedCount: Int = 0,
    val totalSources: Int = 0
)

@OptIn(DirectParsersAccess::class)
internal class DiscoverAndRankCoordinator(
    cacheDir: File
) {
    val discoverCache = DiscoverCache(cacheDir)
    val rankStats = ConcurrentHashMap<String, SourceRankStats>()
    val detailsCache = InFlightContentCache<Long, LoadedMangaDetails>(defaultTtlMs = 90_000L)
    val pagesCache = InFlightContentCache<String, List<org.koitharu.kotatsu.parsers.model.MangaPage>>(defaultTtlMs = 180_000L)

    fun recordResult(
        sourceName: String,
        success: Boolean,
        latencyMs: Long,
        isEmpty: Boolean = false,
        isCloudflare: Boolean = false
    ): SourceRankStats {
        val now = System.currentTimeMillis()
        return rankStats.compute(sourceName) { _, prev ->
            when {
                !success -> SourceRank.recordFailure(prev, latencyMs, isCloudflare = isCloudflare, nowMs = now)
                isEmpty -> SourceRank.recordEmpty(prev, latencyMs, nowMs = now)
                else -> SourceRank.recordSuccess(prev, latencyMs, nowMs = now)
            }
        } ?: SourceRankStats()
    }

    fun getStats(sourceName: String): SourceRankStats? = rankStats[sourceName]

    fun orderSources(
        sources: List<MangaParserSource>,
        skipOpenCircuits: Boolean = false
    ): List<MangaParserSource> = SourceRank.orderSources(
        candidates = sources,
        statsByKey = rankStats,
        keyOf = { it.name },
        skipOpenCircuits = skipOpenCircuits
    )

    private data class SnapshotEntry(val key: String, val state: DiscoverFeedState, val createdAtMs: Long)
    private val inMemorySnapshots = java.util.concurrent.ConcurrentHashMap<String, SnapshotEntry>()

    fun clearInMemorySnapshots() {
        inMemorySnapshots.clear()
    }

    fun streamMultiSourceDiscover(
        repo: AndroidMangaRepository,
        sources: List<MangaParserSource>,
        hideNsfw: Boolean,
        preferredSort: SortOrder = SortOrder.NEWEST,
        feedKey: String = "",
        forceRefresh: Boolean = false,
        ttlMs: Long = 20L * 60L * 1000L,
        maxSources: Int = 48,
        maxConcurrent: Int = 8
    ): Flow<DiscoverFeedState> = channelFlow {
        val snapshotKey = "$feedKey|$hideNsfw|${preferredSort.name}|${sources.size}"
        val nowCheck = System.currentTimeMillis()
        if (!forceRefresh) {
            val snap = inMemorySnapshots[snapshotKey]
            if (snap != null && snap.state.sections.isNotEmpty() && (nowCheck - snap.createdAtMs) < ttlMs) {
                // Emit exact stable cached snapshot so switching tabs or returning to Home/Search never flickers or re-shuffles
                send(snap.state.copy(isRefreshing = false))
                return@channelFlow
            }
        }

        val ordered = orderSources(sources, skipOpenCircuits = true)
            .ifEmpty { orderSources(sources, skipOpenCircuits = false) }
            .take(maxSources.coerceIn(1, 64))

        if (ordered.isEmpty()) {
            send(DiscoverFeedState(sections = emptyList(), isRefreshing = false, totalSources = 0))
            return@channelFlow
        }

        val currentSections = LinkedHashMap<String, DiscoverSourceSection>()
        val sourcesToFetch = mutableListOf<MangaParserSource>()
        var cachedCount = 0
        val now = System.currentTimeMillis()

        for (src in ordered) {
            if (hideNsfw && repo.isNsfwSource(src)) continue
            val cacheKey = "${discoverCacheKey(src, hideNsfw)}|${preferredSort.name}"
            val cached = discoverCache.read(cacheKey, ttlMs = ttlMs, nowMs = now)
            val hydrated = cached?.entry?.items?.mapNotNull { dto ->
                dtoToManga(dto, src)
            }.orEmpty()
            if (hydrated.isNotEmpty()) {
                cachedCount++
                hydrated.forEach { m ->
                    repo.registerImageHostFromCache(m.coverUrl, src)
                    repo.registerImageHostFromCache(m.largeCoverUrl, src)
                }
                currentSections[src.name] = DiscoverSourceSection(
                    source = src,
                    items = if (hideNsfw) hydrated.filterNot { repo.isNsfwManga(it) } else hydrated,
                    isFromCache = true,
                    fetchedAtMs = cached!!.entry.fetchedAtMs
                )
            }
            if (forceRefresh || cached == null || !cached.isFresh || hydrated.isEmpty()) {
                sourcesToFetch.add(src)
            }
        }

        // Emit cached content immediately (stale-while-revalidate)
        val initialState = DiscoverFeedState(
            sections = ordered.mapNotNull { currentSections[it.name] },
            isRefreshing = sourcesToFetch.isNotEmpty(),
            cachedCount = cachedCount,
            liveUpdatedCount = 0,
            totalSources = ordered.size
        )
        if (initialState.sections.isNotEmpty() && sourcesToFetch.isEmpty()) {
            inMemorySnapshots[snapshotKey] = SnapshotEntry(snapshotKey, initialState, now)
        }
        send(initialState)

        if (sourcesToFetch.isEmpty()) return@channelFlow

        val lock = Any()
        val dirty = AtomicBoolean(false)
        var liveUpdated = 0
        val semaphore = Semaphore(maxConcurrent.coerceIn(1, 8))

        val emitterJob = launch {
            while (true) {
                delay(120L)
                if (dirty.getAndSet(false)) {
                    val snapshot = synchronized(lock) {
                        DiscoverFeedState(
                            sections = ordered.mapNotNull { currentSections[it.name] },
                            isRefreshing = true,
                            cachedCount = cachedCount,
                            liveUpdatedCount = liveUpdated,
                            totalSources = ordered.size
                        )
                    }
                    send(snapshot)
                }
            }
        }

        try {
            val workerJobs = sourcesToFetch.map { src ->
                launch(Dispatchers.IO) {
                    semaphore.withPermit {
                        currentCoroutineContext().ensureActive()
                        val res = withTimeoutOrNull(10_000L) {
                            val srcSorts = runCatching { repo.getAvailableSortOrdersSafe(src) }.getOrDefault(emptyList())
                            val resolvedSort = if (preferredSort in srcSorts) preferredSort
                            else when (preferredSort) {
                                SortOrder.NEWEST -> srcSorts.firstOrNull { it == SortOrder.UPDATED } ?: srcSorts.firstOrNull() ?: SortOrder.NEWEST
                                SortOrder.UPDATED -> srcSorts.firstOrNull { it == SortOrder.NEWEST } ?: srcSorts.firstOrNull() ?: SortOrder.UPDATED
                                else -> srcSorts.firstOrNull() ?: preferredSort
                            }
                            repo.browseManga(
                                source = src,
                                offset = 0,
                                sortOrder = resolvedSort,
                                filter = MangaListFilter.EMPTY,
                                hideNsfw = hideNsfw
                            )
                        }
                        if (res != null && res.sourceError == null && res.items.isNotEmpty()) {
                            val topItems = res.items.take(18)
                            val fetchedAt = System.currentTimeMillis()
                            discoverCache.write(
                                CachedDiscoverEntry(
                                    key = "${discoverCacheKey(src, hideNsfw)}|${preferredSort.name}",
                                    sourceName = src.name,
                                    fetchedAtMs = fetchedAt,
                                    items = topItems.map { mangaToDto(it) }
                                )
                            )
                            synchronized(lock) {
                                currentSections[src.name] = DiscoverSourceSection(
                                    source = src,
                                    items = topItems,
                                    isFromCache = false,
                                    fetchedAtMs = fetchedAt,
                                    latencyMs = res.latencyMs
                                )
                                liveUpdated++
                                dirty.set(true)
                            }
                        } else if (res != null && res.sourceError != null && !currentSections.containsKey(src.name)) {
                            synchronized(lock) {
                                currentSections[src.name] = DiscoverSourceSection(
                                    source = src,
                                    items = emptyList(),
                                    isFromCache = false,
                                    fetchedAtMs = System.currentTimeMillis(),
                                    latencyMs = res.latencyMs,
                                    errorMessage = res.sourceError
                                )
                                dirty.set(true)
                            }
                        }
                    }
                }
            }
            workerJobs.forEach { it.join() }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
        } finally {
            emitterJob.cancel()
        }

        val finalState = synchronized(lock) {
            DiscoverFeedState(
                sections = ordered.mapNotNull { currentSections[it.name] },
                isRefreshing = false,
                cachedCount = cachedCount,
                liveUpdatedCount = liveUpdated,
                totalSources = ordered.size
            )
        }
        if (finalState.sections.isNotEmpty()) {
            inMemorySnapshots[snapshotKey] = SnapshotEntry(snapshotKey, finalState, System.currentTimeMillis())
        }
        send(finalState)
    }

    private fun discoverCacheKey(source: MangaParserSource, hideNsfw: Boolean): String =
        "discover_v1_${source.name}_nsfw_${if (hideNsfw) 0 else 1}"

    private fun mangaToDto(manga: Manga): CachedDiscoverMangaDto = CachedDiscoverMangaDto(
        id = manga.id,
        title = manga.title,
        altTitles = manga.altTitles.toList(),
        url = manga.url,
        publicUrl = manga.publicUrl,
        coverUrl = manga.coverUrl.orEmpty(),
        largeCoverUrl = manga.largeCoverUrl,
        rating = manga.rating,
        isNsfw = manga.isNsfw || manga.contentRating == ContentRating.ADULT,
        authors = manga.authors.toList(),
        sourceName = manga.source.name
    )

    private fun dtoToManga(dto: CachedDiscoverMangaDto, source: MangaParserSource): Manga? {
        if (dto.title.isBlank() && dto.url.isBlank()) return null
        return Manga(
            id = dto.id,
            title = dto.title,
            altTitles = dto.altTitles.toSet(),
            url = dto.url,
            publicUrl = dto.publicUrl.ifBlank { dto.url },
            rating = dto.rating,
            contentRating = if (dto.isNsfw) ContentRating.ADULT else ContentRating.SAFE,
            coverUrl = dto.coverUrl,
            tags = emptySet(),
            state = null,
            authors = dto.authors.toSet(),
            largeCoverUrl = dto.largeCoverUrl,
            description = null,
            chapters = null,
            source = source
        )
    }
}
