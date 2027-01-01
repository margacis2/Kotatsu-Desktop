package com.margacis2.kotatsu.android.core.parser

import android.content.Context
import com.margacis2.kotatsu.android.core.common.AndroidChapterEntity
import com.margacis2.kotatsu.android.core.common.AndroidMangaEntity
import com.margacis2.kotatsu.android.core.common.UpdateFeedItemEntity
import com.margacis2.kotatsu.android.core.database.KotatsuAndroidDatabase
import com.margacis2.kotatsu.android.core.network.AndroidNetworkStack
import com.margacis2.kotatsu.companion.core.CompanionSyncMerger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import org.koitharu.kotatsu.parsers.DirectParsersAccess
import org.koitharu.kotatsu.parsers.MangaParser
import org.koitharu.kotatsu.parsers.model.ContentRating
import org.koitharu.kotatsu.parsers.model.ContentType
import org.koitharu.kotatsu.parsers.model.Manga
import org.koitharu.kotatsu.parsers.model.MangaChapter
import org.koitharu.kotatsu.parsers.model.MangaListFilter
import org.koitharu.kotatsu.parsers.model.MangaListFilterOptions
import org.koitharu.kotatsu.parsers.model.MangaPage
import org.koitharu.kotatsu.parsers.model.MangaParserSource
import org.koitharu.kotatsu.parsers.model.MangaSource
import org.koitharu.kotatsu.parsers.model.SortOrder
import java.util.concurrent.ConcurrentHashMap

data class SourceSearchResult @OptIn(DirectParsersAccess::class) constructor(
    val source: MangaParserSource,
    val results: List<Manga>,
    val errorMessage: String? = null
)

data class SourceHealthRecord(
    val sourceName: String,
    val lastSuccessAt: Long = 0L,
    val lastErrorAt: Long = 0L,
    val lastLatencyMs: Long = -1L,
    val consecutiveFailures: Int = 0,
    val lastErrorMessage: String? = null,
    val totalOk: Int = 0,
    val totalFail: Int = 0,
    val latencyEmaMs: Double = -1.0,
    val rankScore: Double = 0.50,
    val circuitOpenUntilMs: Long = 0L
) {
    val isHealthy: Boolean
        get() = consecutiveFailures == 0 && lastSuccessAt > 0L

    val isCircuitOpen: Boolean
        get() = circuitOpenUntilMs > System.currentTimeMillis()
}

data class RegisteredLanguageSummary(
    val code: String,
    val displayName: String,
    val sourceCount: Int
)

data class MangaBrowsePage(
    val items: List<Manga>,
    val sourceError: String? = null,
    val latencyMs: Long = 0L
)

data class LoadedMangaDetails(
    val parserManga: Manga,
    val entity: AndroidMangaEntity,
    val chapters: List<AndroidChapterEntity>,
    val parserChapters: List<MangaChapter>,
    val branches: List<String>,
    val relatedManga: List<Manga>
)

@OptIn(DirectParsersAccess::class)
class AndroidMangaRepository(
    context: Context,
    private val db: KotatsuAndroidDatabase,
    private val networkStack: AndroidNetworkStack
) {
    private val loaderContext = AndroidMangaContext(context.applicationContext, networkStack)
    private val parserCache = ConcurrentHashMap<MangaParserSource, MangaParser>()
    private val imageHostOrigins = ConcurrentHashMap<String, Pair<MangaParserSource, String>>()
    private val browseInFlight = ConcurrentHashMap<String, kotlinx.coroutines.CompletableDeferred<MangaBrowsePage>>()

    private val _healthRecords = MutableStateFlow<Map<String, SourceHealthRecord>>(emptyMap())
    val healthRecords: StateFlow<Map<String, SourceHealthRecord>> = _healthRecords.asStateFlow()

    private val nsfwKeywords = listOf(
        "hentai", "18+", "nsfw", "adult", "smut", "erotica", "porn", "xxx", "doujin", "ecchi"
    )

    private val nsfwOverrideSourceNames = setOf(
        "DOUJINDESU",
        "DOUJINDESU_MANHWA",
        "MANGAWORLDADULT",
        "PORNHWASCANS",
        "LUNARHENTAI",
        "TOONILY",
        "TOONILYME",
        "TOONILYNET",
        "TOONILY_NET"
    )

    init {
        networkStack.imageRequestHook = ::interceptImageRequest
    }

    fun getSourceBaseUrl(source: MangaParserSource): String {
        val domain = runCatching { getParser(source).domain }.getOrNull()?.trim().orEmpty()
        return if (domain.isNotBlank()) "https://$domain/" else ""
    }

    fun registerImageHost(url: String?, source: MangaParserSource, refererOverride: String? = null) {
        if (url.isNullOrBlank() || !url.startsWith("http", ignoreCase = true)) return
        val host = url.toHttpUrlOrNull()?.host?.lowercase() ?: return
        val fallbackRef = refererOverride?.takeIf { it.startsWith("http", ignoreCase = true) }
            ?: getSourceBaseUrl(source).takeIf { it.startsWith("http", ignoreCase = true) }
            ?: return
        imageHostOrigins[host] = source to fallbackRef
    }

    fun getParserRequestHeaders(source: MangaParserSource): Headers {
        val raw = runCatching { getParser(source).getRequestHeaders() }.getOrNull()
            ?: Headers.Builder().build()
        val builder = raw.newBuilder()
        if (raw["Referer"].isNullOrBlank()) {
            val baseRef = getSourceBaseUrl(source)
            if (baseRef.startsWith("http", ignoreCase = true)) builder.set("Referer", baseRef)
        }
        return builder.build()
    }

    private fun interceptImageRequest(chain: Interceptor.Chain): Response {
        val original = chain.request()
        val host = original.url.host.lowercase()
        val taggedSource = original.tag(MangaParserSource::class.java)
        val entry = if (taggedSource != null) {
            taggedSource to getSourceBaseUrl(taggedSource).ifBlank { "${original.url.scheme}://$host/" }
        } else {
            imageHostOrigins[host]
        }
        val parser = entry?.first?.let { runCatching { getParser(it) }.getOrNull() }
        val builder = original.newBuilder()
        val settings = db.settings.value
        val parserHeaders = parser?.let { runCatching { it.getRequestHeaders() }.getOrNull() }
        if (parserHeaders != null) {
            for (i in 0 until parserHeaders.size) {
                val name = parserHeaders.name(i)
                if (original.header(name) == null) builder.header(name, parserHeaders.value(i))
            }
        }
        val interim = builder.build()
        if (interim.header("User-Agent") == null) {
            builder.header("User-Agent", settings.customUserAgent)
        }
        if (interim.header("Referer") == null) {
            val ref = entry?.second?.takeIf { it.startsWith("http", ignoreCase = true) }
                ?: "${original.url.scheme}://$host/"
            builder.header("Referer", ref)
        }
        val cf = settings.cfClearanceCookie.trim()
        if (cf.isNotBlank() && interim.header("Cookie").isNullOrBlank()) {
            builder.header("Cookie", if (cf.contains("=")) cf else "cf_clearance=$cf")
        }
        val prepared = builder.build()
        val wrappedChain = if (prepared !== original) {
            object : Interceptor.Chain by chain {
                override fun request(): Request = prepared
                override fun proceed(request: Request): Response = chain.proceed(request)
            }
        } else {
            chain
        }
        return if (parser != null) {
            runCatching { parser.intercept(wrappedChain) }.getOrElse { chain.proceed(prepared) }
        } else {
            chain.proceed(prepared)
        }
    }

    fun refreshUserAgentFromSettings() {
        loaderContext.updateDefaultUserAgent(db.settings.value.customUserAgent)
    }

    fun resolveParserSource(source: MangaSource): MangaParserSource? {
        if (source is MangaParserSource) return source
        return runCatching { MangaParserSource.valueOf(source.name) }.getOrNull()
    }

    fun findSourceByName(name: String): MangaParserSource? =
        runCatching { MangaParserSource.valueOf(name) }.getOrNull()

    fun getParser(source: MangaParserSource): MangaParser {
        refreshUserAgentFromSettings()
        return parserCache.getOrPut(source) {
            val base = loaderContext.newParserInstance(source)
            AndroidParserCompatAdapters.wrapIfNeeded(source, base, loaderContext)
        }
    }

    fun isNsfwSource(source: MangaParserSource): Boolean {
        if (source.contentType == ContentType.HENTAI) return true
        if (source.name in nsfwOverrideSourceNames) return true
        if (source.name.contains("TOONILY", ignoreCase = true)) return true
        val combined = "${source.name} ${source.title}".lowercase()
        return nsfwKeywords.any { combined.contains(it) } || combined.contains("toonily")
    }

    fun isNsfwManga(manga: Manga): Boolean {
        if (manga.isNsfw || manga.contentRating == ContentRating.ADULT) return true
        val titleLower = manga.title.lowercase()
        if (nsfwKeywords.any { titleLower.contains(it) }) return true
        return manga.tags.any { tag ->
            val lower = tag.title.lowercase()
            nsfwKeywords.any { lower.contains(it) }
        }
    }

    fun getAvailableLanguages(
        hideNsfw: Boolean = db.settings.value.hideNsfw
    ): List<RegisteredLanguageSummary> {
        val counts = LinkedHashMap<String, Int>()
        MangaParserSource.entries.forEach { src ->
            runCatching {
                if (src.isBroken) return@runCatching
                if (hideNsfw && isNsfwSource(src)) return@runCatching
                val code = src.locale.trim().lowercase().substringBefore('-').ifBlank { "multi" }
                counts[code] = (counts[code] ?: 0) + 1
            }
        }
        val priority = listOf("en", "ta", "ja", "ko", "zh", "id", "es", "pt", "fr", "de", "it", "ru", "vi", "th", "ar", "multi")
        return counts.entries
            .map { (code, count) ->
                val label = when (code) {
                    "multi" -> "Multi / Global"
                    else -> runCatching {
                        java.util.Locale.forLanguageTag(code).getDisplayLanguage(java.util.Locale.ENGLISH)
                            .takeIf { it.isNotBlank() && !it.equals(code, ignoreCase = true) }
                            ?.replaceFirstChar { it.uppercase() }
                    }.getOrNull() ?: code.uppercase()
                }
                RegisteredLanguageSummary(code = code, displayName = label, sourceCount = count)
            }
            .distinctBy { it.code }
            .sortedWith(
                compareBy<RegisteredLanguageSummary> { item ->
                    val idx = priority.indexOf(item.code)
                    if (idx >= 0) idx else Int.MAX_VALUE
                }.thenByDescending { it.sourceCount }.thenBy { it.displayName }
            )
    }

    fun getCatalogSources(
        selectedLanguages: Set<String> = db.settings.value.selectedBrowseLanguages,
        hideNsfw: Boolean = db.settings.value.hideNsfw,
        contentType: ContentType? = null,
        disabledSourceNames: Set<String> = db.settings.value.disabledSourceNames,
        includeDisabled: Boolean = true
    ): List<MangaParserSource> {
        val recommendedNames = listOf(
            "MANGATOWN",
            "WEEBCENTRAL",
            "MANGADEX",
            "MANGAFOXFULL",
            "MANGABUDDY",
            "MANGAPILL",
            "MANGAFIRE",
            "MANGAKAKALOT",
            "MANGANELO",
            "MANGAHERE",
            "MANGAREADER",
            "MANGALIFE",
            "MANGASEE",
            "BATOTO",
            "COMICK",
            "ASURASCANS",
            "REAPERSCANS",
            "FLAMESCANS",
            "WEBTOON",
            "WEBTOONS",
            "DYNASTYSCANS",
            "ACOMICS",
            "TAPAS",
            "MANGAPLUS",
            "READM",
            "TOONILY",
            "MANHWACLAN"
        )
        val normLangs = selectedLanguages.map { it.trim().lowercase() }.filter { it.isNotBlank() && it != "all" }.toSet()
        val entries = MangaParserSource.entries.filter { source ->
            runCatching {
                val nsfwOk = !hideNsfw || !isNsfwSource(source)
                val srcLang = source.locale.trim().lowercase().substringBefore('-').ifBlank { "multi" }
                val langOk = normLangs.isEmpty() || srcLang in normLangs || (normLangs.contains("multi") && source.locale.isBlank())
                val typeOk = contentType == null || source.contentType == contentType
                val enabledOk = includeDisabled || source.name !in disabledSourceNames
                nsfwOk && langOk && typeOk && enabledOk && !source.isBroken
            }.getOrDefault(false)
        }
        return entries.distinctBy { it.name }.sortedWith(
            compareBy<MangaParserSource> { src ->
                val exactIdx = recommendedNames.indexOfFirst { src.name.equals(it, ignoreCase = true) }
                if (exactIdx >= 0) exactIdx else Int.MAX_VALUE
            }.thenBy { src ->
                val loc = src.locale.trim().lowercase()
                when {
                    loc.startsWith("en") -> 0
                    loc.isBlank() -> 1
                    else -> 2
                }
            }.thenBy { it.title.lowercase() }
        )
    }

    fun recordSourceUsed(sourceName: String) {
        val cur = db.settings.value
        val next = (listOf(sourceName) + cur.recentSourceNames.filter { it != sourceName }).take(20)
        if (next != cur.recentSourceNames) {
            db.updateSettings(cur.copy(recentSourceNames = next))
        }
    }

    fun toggleFavoriteSource(sourceName: String) {
        val cur = db.settings.value
        val next = if (sourceName in cur.favoriteSourceNames) cur.favoriteSourceNames - sourceName
        else cur.favoriteSourceNames + sourceName
        db.updateSettings(cur.copy(favoriteSourceNames = next))
    }

    fun getFilteredSources(
        language: String = db.settings.value.defaultLanguage,
        hideNsfw: Boolean = db.settings.value.hideNsfw,
        disabledSourceNames: Set<String> = db.settings.value.disabledSourceNames,
        includeDisabled: Boolean = false
    ): List<MangaParserSource> {
        val langSet = if (language.equals("all", ignoreCase = true) || language.isBlank()) emptySet()
        else setOf(language)
        return getCatalogSources(
            selectedLanguages = langSet,
            hideNsfw = hideNsfw,
            disabledSourceNames = disabledSourceNames,
            includeDisabled = includeDisabled
        )
    }

    fun getDefaultBrowseSource(): MangaParserSource {
        val active = getFilteredSources()
        return active.firstOrNull { it == MangaParserSource.MANGATOWN }
            ?: active.firstOrNull { it == MangaParserSource.MANGAFOXFULL }
            ?: active.firstOrNull { it == MangaParserSource.MANGADEX }
            ?: active.firstOrNull()
            ?: MangaParserSource.MANGATOWN
    }

    suspend fun getFilterOptions(source: MangaParserSource): Result<MangaListFilterOptions> = withContext(Dispatchers.IO) {
        try {
            val opts = withTimeoutOrNull(12_000L) {
                val parser = getParser(source)
                parser.getFilterOptions()
            } ?: return@withContext Result.failure(IllegalStateException("Timed out loading filters for ${source.title}"))
            val safeTags = opts.availableTags.filter { it.title.isNotBlank() || it.key.isNotBlank() }.distinctBy { "${it.key}|${it.title}" }.toSet()
            Result.success(opts.copy(availableTags = safeTags))
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            Result.failure(t)
        }
    }

    suspend fun getAvailableSortOrdersSafe(source: MangaParserSource): List<SortOrder> = withContext(Dispatchers.IO) {
        try {
            val raw = getParser(source).availableSortOrders
            if (raw.isEmpty()) listOf(SortOrder.POPULARITY, SortOrder.UPDATED) else raw.distinct()
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            listOf(SortOrder.POPULARITY, SortOrder.UPDATED)
        }
    }

    fun getAvailableSortOrders(source: MangaParserSource): List<SortOrder> {
        val raw = runCatching { parserCache[source]?.availableSortOrders }.getOrNull().orEmpty()
        return if (raw.isEmpty()) listOf(SortOrder.POPULARITY, SortOrder.UPDATED) else raw.distinct()
    }

    fun classifySourceError(t: Throwable, sourceName: String): String {
        val raw = t.message.orEmpty()
        val low = raw.lowercase()
        val rootCause = t.cause ?: t
        return when {
            t is kotlinx.coroutines.TimeoutCancellationException || low.contains("timed out") || rootCause is java.net.SocketTimeoutException ->
                "Timeout connecting to $sourceName. Server took too long to respond."
            rootCause is java.net.UnknownHostException || rootCause is java.net.NoRouteToHostException || low.contains("failed to connect") || low.contains("unable to resolve host") ->
                "Offline or DNS unreachable for $sourceName. Check Wi-Fi or mobile data."
            rootCause is javax.net.ssl.SSLException || low.contains("ssl") || low.contains("certificate") ->
                "TLS/SSL error from $sourceName. Check network proxy or DoH settings."
            low.contains("403") || low.contains("cloudflare") ->
                "Access blocked (HTTP 403 / Cloudflare) by $sourceName."
            low.contains("401") ->
                "Authentication required (HTTP 401) for $sourceName."
            low.contains("429") ->
                "Rate limited (HTTP 429) by $sourceName. Wait a moment and retry."
            Regex("\\b5\\d{2}\\b").containsMatchIn(low) ->
                "Server error on $sourceName (${raw.take(60)})."
            t is kotlinx.serialization.SerializationException || t is IndexOutOfBoundsException || t is NullPointerException || low.contains("parse") || low.contains("selector") ->
                "Parsing error from $sourceName: site layout may have changed."
            raw.isNotBlank() -> "$sourceName: ${raw.take(120)}"
            else -> "$sourceName failed (${t.javaClass.simpleName})"
        }
    }

    suspend fun browseManga(
        source: MangaParserSource,
        offset: Int = 0,
        sortOrder: SortOrder? = null,
        filter: MangaListFilter = MangaListFilter.EMPTY,
        hideNsfw: Boolean = db.settings.value.hideNsfw
    ): MangaBrowsePage {
        val filterKey = "${filter.query.orEmpty()}|${filter.tags.joinToString(",") { it.key }}|${filter.states.joinToString(",")}|${filter.types.joinToString(",")}"
        val reqKey = "${source.name}|$offset|${sortOrder?.name.orEmpty()}|$hideNsfw|$filterKey"
        browseInFlight[reqKey]?.let { existing ->
            if (!existing.isCompleted && !existing.isCancelled) {
                return existing.await()
            }
        }
        val deferred = kotlinx.coroutines.CompletableDeferred<MangaBrowsePage>()
        val prev = browseInFlight.putIfAbsent(reqKey, deferred)
        if (prev != null && !prev.isCompleted && !prev.isCancelled) {
            return prev.await()
        }
        return try {
            val page = withContext(Dispatchers.IO) {
                val startedAt = System.currentTimeMillis()
                try {
                    val parser = getParser(source)
                    val orders = runCatching { parser.availableSortOrders }.getOrDefault(emptySet())
                    val effectiveOrder = when {
                        sortOrder != null && sortOrder in orders -> sortOrder
                        SortOrder.POPULARITY in orders -> SortOrder.POPULARITY
                        SortOrder.UPDATED in orders -> SortOrder.UPDATED
                        else -> orders.firstOrNull() ?: SortOrder.POPULARITY
                    }
                    val list = withTimeoutOrNull(18_000L) {
                        parser.getList(offset = offset, order = effectiveOrder, filter = filter)
                    } ?: error("Source '${source.title}' timed out after 18s.")

                    val safeList = list.filter { it.title.isNotBlank() || it.url.isNotBlank() }.distinctBy { it.id }
                    safeList.forEach { m ->
                        registerImageHost(m.coverUrl, source)
                        registerImageHost(m.largeCoverUrl, source)
                    }
                    val filtered = if (hideNsfw) safeList.filterNot { isNsfwManga(it) } else safeList
                    val elapsed = System.currentTimeMillis() - startedAt
                    recordHealth(
                        sourceName = source.name,
                        success = true,
                        latencyMs = elapsed,
                        err = null,
                        isEmpty = safeList.isEmpty()
                    )
                    MangaBrowsePage(items = filtered, sourceError = null, latencyMs = elapsed)
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    val elapsed = System.currentTimeMillis() - startedAt
                    val msg = classifySourceError(t, source.title)
                    android.util.Log.w("KotatsuBrowse", "browseManga(${source.name}, offset=$offset) failed in ${elapsed}ms: ${t.javaClass.simpleName}: ${t.message?.take(120)}")
                    recordHealth(source.name, success = false, latencyMs = elapsed, err = msg)
                    MangaBrowsePage(items = emptyList(), sourceError = msg, latencyMs = elapsed)
                }
            }
            deferred.complete(page)
            page
        } catch (t: Throwable) {
            deferred.cancel()
            throw t
        } finally {
            browseInFlight.remove(reqKey, deferred)
        }
    }

    suspend fun checkSignedParserManifest(): Result<com.margacis2.kotatsu.companion.core.ParserUpdateStateRecord> =
        withContext(Dispatchers.IO) {
            runCatching {
                val stateFile = java.io.File(db.appFilesDir, "parsers_state.json")
                val prev = com.margacis2.kotatsu.companion.core.SignedParserManifestVerifier.loadState(stateFile)
                val url = "https://github.com/Kotatsu-Redo/kotatsu-parsers-redo/releases/download/parsers-bundle/parsers-v2.json"
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", "Kotatsu-Redo-Fork-Android")
                    .get()
                    .build()
                val bodyBytes = networkStack.okHttpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) error("Parser manifest HTTP ${resp.code}")
                    resp.body.bytes()
                }
                val manifest = com.margacis2.kotatsu.companion.core.SignedParserManifestVerifier.verifyAndParse(
                    envelopeBytes = bodyBytes,
                    androidSdkInt = android.os.Build.VERSION.SDK_INT
                ).getOrThrow()
                val next = prev.copy(
                    bundledRevision = com.margacis2.kotatsu.companion.core.SignedParserManifestVerifier.BUNDLED_PARSER_REVISION,
                    previousGoodRevision = prev.activeRevision,
                    lastKnownGoodManifestVersion = manifest.version,
                    lastCheckedAtMs = System.currentTimeMillis(),
                    lastError = ""
                )
                com.margacis2.kotatsu.companion.core.SignedParserManifestVerifier.saveState(stateFile, next)
                next
            }
        }

    fun getParserDiagnosticsSummary(): String {
        val stateFile = java.io.File(db.appFilesDir, "parsers_state.json")
        val st = com.margacis2.kotatsu.companion.core.SignedParserManifestVerifier.loadState(stateFile)
        val total = MangaParserSource.entries.distinctBy { it.name }.size
        val unhealthy = _healthRecords.value.values.count { it.consecutiveFailures > 0 }
        return "Bundled rev: ${st.bundledRevision} • Sources: $total ($unhealthy unhealthy)"
    }

    suspend fun testSourceHealth(source: MangaParserSource): SourceHealthRecord = withContext(Dispatchers.IO) {
        val res = browseManga(source, offset = 0)
        _healthRecords.value[source.name] ?: SourceHealthRecord(
            sourceName = source.name,
            lastSuccessAt = if (res.sourceError == null) System.currentTimeMillis() else 0L,
            lastErrorAt = if (res.sourceError != null) System.currentTimeMillis() else 0L,
            lastLatencyMs = res.latencyMs,
            consecutiveFailures = if (res.sourceError == null) 0 else 1,
            lastErrorMessage = res.sourceError
        )
    }

    fun searchAcrossSources(
        query: String,
        sources: List<MangaParserSource>,
        maxConcurrent: Int = 5,
        filter: MangaListFilter = MangaListFilter.EMPTY,
        hideNsfw: Boolean = db.settings.value.hideNsfw
    ): Flow<SourceSearchResult> = channelFlow {
        val cleanQuery = query.trim()
        if (cleanQuery.isBlank() && filter.isEmpty()) return@channelFlow
        val orderedSources = coordinator.orderSources(sources, skipOpenCircuits = false)
        val semaphore = Semaphore(maxConcurrent.coerceIn(1, 8))
        orderedSources.forEach { source ->
            launch(Dispatchers.IO) {
                semaphore.withPermit {
                    currentCoroutineContext().ensureActive()
                    val t0 = System.currentTimeMillis()
                    try {
                        val parser = getParser(source)
                        val order = if (SortOrder.RELEVANCE in parser.availableSortOrders) {
                            SortOrder.RELEVANCE
                        } else {
                            parser.availableSortOrders.firstOrNull() ?: SortOrder.POPULARITY
                        }
                        val effectiveFilter = filter.copy(query = cleanQuery.takeIf { it.isNotBlank() })
                        val list = withTimeoutOrNull(14_000L) {
                            parser.getList(offset = 0, order = order, filter = effectiveFilter)
                        } ?: error("Timed out after 14s")
                        val deduped = list.filter { it.title.isNotBlank() || it.url.isNotBlank() }.distinctBy { it.id }
                        deduped.forEach { m ->
                            registerImageHost(m.coverUrl, source)
                            registerImageHost(m.largeCoverUrl, source)
                        }
                        val safeList = if (hideNsfw) deduped.filterNot { isNsfwManga(it) } else deduped
                        recordHealth(source.name, success = true, latencyMs = System.currentTimeMillis() - t0, err = null)
                        send(SourceSearchResult(source = source, results = safeList))
                    } catch (t: Throwable) {
                        if (t is CancellationException) throw t
                        val msg = classifySourceError(t, source.title)
                        android.util.Log.w("KotatsuBrowse", "search(${source.name}) failed: ${t.javaClass.simpleName}: ${t.message?.take(120)}")
                        recordHealth(source.name, success = false, latencyMs = System.currentTimeMillis() - t0, err = msg)
                        send(SourceSearchResult(source = source, results = emptyList(), errorMessage = msg))
                    }
                }
            }
        }
    }

    suspend fun getMangaDetails(
        parserManga: Manga,
        forceRefresh: Boolean = false
    ): Result<LoadedMangaDetails> = withContext(Dispatchers.IO) {
        runCatching {
            coordinator.detailsCache.getOrLoad(
                key = parserManga.id,
                forceRefresh = forceRefresh
            ) {
                val source = resolveParserSource(parserManga.source)
                    ?: error("Unsupported manga source '${parserManga.source.name}'")
                val parser = getParser(source)
                val detailed = withTimeoutOrNull(20_000L) { parser.getDetails(parserManga) } ?: parserManga
                registerImageHost(detailed.coverUrl, source)
                registerImageHost(detailed.largeCoverUrl, source)
                val rawChapters = detailed.chapters.orEmpty()
                val langFiltered = filterChaptersByLanguage(source, rawChapters)
                val entities = toAndroidChapters(detailed.id, source.name, langFiltered)
                val existing = db.mangaList.value.firstOrNull { it.mangaId == detailed.id }
                val mangaEntity = toAndroidMangaEntity(detailed, existing)
                db.saveOnlineChapters(mangaEntity, entities)

                val related = runCatching {
                    withTimeoutOrNull(8_000L) { parser.getRelatedManga(detailed) }.orEmpty()
                }.getOrDefault(emptyList())

                val branches = langFiltered.mapNotNull { it.branch?.trim()?.takeIf { b -> b.isNotBlank() } }.distinct()
                LoadedMangaDetails(
                    parserManga = detailed,
                    entity = db.mangaList.value.firstOrNull { it.mangaId == detailed.id } ?: mangaEntity,
                    chapters = db.chaptersByManga.value[detailed.id].orEmpty().ifEmpty { entities },
                    parserChapters = langFiltered,
                    branches = branches,
                    relatedManga = if (db.settings.value.hideNsfw) related.filterNot { isNsfwManga(it) } else related
                )
            }
        }
    }

    suspend fun refreshMangaDetailsFromEntity(entity: AndroidMangaEntity): Result<LoadedMangaDetails> {
        val stub = toParserManga(entity)
            ?: return Result.failure(IllegalStateException("Source '${entity.sourceName}' is offline/local."))
        return getMangaDetails(stub, forceRefresh = true)
    }

    suspend fun getChapterPages(chapter: AndroidChapterEntity): Result<List<MangaPage>> = withContext(Dispatchers.IO) {
        runCatching {
            val cacheKey = "${chapter.sourceName}|${chapter.chapterId}|${chapter.url}"
            coordinator.pagesCache.getOrLoad(key = cacheKey) {
                val source = findSourceByName(chapter.sourceName)
                    ?: error("Local-only chapter '${chapter.title}' has no online source '${chapter.sourceName}'.")
                val parser = getParser(source)
                val pChapter = MangaChapter(
                    id = chapter.chapterId,
                    title = chapter.title,
                    number = chapter.number,
                    volume = chapter.volume,
                    url = chapter.url,
                    scanlator = chapter.scanlator,
                    uploadDate = chapter.uploadDate,
                    branch = chapter.branch,
                    source = source
                )
                val pages = withTimeoutOrNull(18_000L) { parser.getPages(pChapter) }
                    ?: error("Timed out loading chapter pages from ${source.title}")
                pages.forEach { p ->
                    registerImageHost(p.url, source)
                    registerImageHost(p.preview, source)
                }
                pages
            }
        }
    }

    suspend fun resolvePageUrl(page: MangaPage): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val source = resolveParserSource(page.source)
                ?: return@runCatching networkStack.applyImageProxy(page.url)
            val parser = getParser(source)
            val rawUrl = withTimeoutOrNull(12_000L) { parser.getPageUrl(page) } ?: page.url
            registerImageHost(rawUrl, source)
            networkStack.applyImageProxy(rawUrl)
        }
    }

    suspend fun checkFavoritesForUpdates(
        favorites: List<AndroidMangaEntity> = db.mangaList.value.filter { it.isFavorite && it.url.isNotBlank() && it.sourceName != "LOCAL_CBZ" },
        onProgress: (checked: Int, total: Int) -> Unit = { _, _ -> }
    ): Int = withContext(Dispatchers.IO) {
        val targets = favorites.distinctBy { it.mangaId }
        if (targets.isEmpty()) return@withContext 0
        val semaphore = Semaphore(3)
        var newUpdates = 0
        var doneCount = 0
        targets.forEach { entity ->
            currentCoroutineContext().ensureActive()
            semaphore.withPermit {
                val res = refreshMangaDetailsFromEntity(entity)
                doneCount++
                onProgress(doneCount, targets.size)
                val loaded = res.getOrNull() ?: return@withPermit
                val newTotal = loaded.chapters.size
                val prevTotal = entity.lastCheckedChapterCount.takeIf { it > 0 } ?: newTotal
                if (newTotal > prevTotal) {
                    val delta = newTotal - prevTotal
                    newUpdates++
                    val latestTitle = loaded.chapters.lastOrNull()?.title ?: "Chapter ${loaded.chapters.lastOrNull()?.number ?: ""}"
                    db.recordUpdateFeedItem(
                        item = UpdateFeedItemEntity(
                            id = "upd_${entity.mangaId}_${System.currentTimeMillis()}",
                            mangaId = entity.mangaId,
                            mangaTitle = entity.title,
                            coverUrl = entity.remoteCoverUrl ?: entity.coverPath,
                            sourceName = entity.sourceName,
                            newChaptersCount = delta,
                            latestChapterTitle = latestTitle
                        ),
                        mangaNewCount = delta,
                        totalCount = newTotal
                    )
                } else if (entity.lastCheckedChapterCount != newTotal) {
                    db.upsertManga(entity.copy(lastCheckedChapterCount = newTotal))
                }
            }
        }
        newUpdates
    }

    fun toAndroidMangaEntity(manga: Manga, existing: AndroidMangaEntity? = null): AndroidMangaEntity {
        val srcName = manga.source.name
        val seriesKey = CompanionSyncMerger.buildSeriesKey(
            mangaId = manga.id,
            mangaTitle = manga.title,
            sourceName = srcName
        )
        return AndroidMangaEntity(
            mangaId = manga.id,
            seriesKey = existing?.seriesKey ?: seriesKey,
            title = manga.title,
            altTitles = manga.altTitles.toList(),
            authors = manga.authors.toList(),
            sourceName = srcName,
            url = manga.url,
            publicUrl = manga.publicUrl,
            coverPath = existing?.coverPath,
            categories = existing?.categories ?: emptyList(),
            addedAt = existing?.addedAt ?: System.currentTimeMillis(),
            updatedAt = System.currentTimeMillis(),
            remoteCoverUrl = manga.largeCoverUrl ?: manga.coverUrl,
            description = manga.description,
            tags = manga.tags.map { it.title },
            stateName = manga.state?.name,
            rating = manga.rating,
            isNsfw = manga.isNsfw || manga.contentRating == ContentRating.ADULT,
            isFavorite = existing?.isFavorite ?: false,
            newChaptersCount = existing?.newChaptersCount ?: 0,
            lastCheckedChapterCount = existing?.lastCheckedChapterCount ?: manga.chapters.orEmpty().size
        )
    }

    fun toParserManga(entity: AndroidMangaEntity): Manga? {
        val src = findSourceByName(entity.sourceName) ?: return null
        if (entity.url.isBlank()) return null
        return Manga(
            id = entity.mangaId,
            title = entity.title,
            altTitles = entity.altTitles.toSet(),
            url = entity.url,
            publicUrl = entity.publicUrl.ifBlank { entity.url },
            rating = entity.rating,
            contentRating = if (entity.isNsfw) ContentRating.ADULT else ContentRating.SAFE,
            coverUrl = entity.remoteCoverUrl.orEmpty(),
            tags = emptySet(),
            state = null,
            authors = entity.authors.toSet(),
            largeCoverUrl = entity.remoteCoverUrl,
            description = entity.description,
            chapters = null,
            source = src
        )
    }

    fun toAndroidChapters(
        mangaId: Long,
        sourceName: String,
        chapters: List<MangaChapter>
    ): List<AndroidChapterEntity> = chapters.map { ch ->
        AndroidChapterEntity(
            chapterId = ch.id,
            mangaId = mangaId,
            syncKey = CompanionSyncMerger.buildChapterSyncKey(
                mangaId = mangaId,
                sourceName = sourceName,
                chapterId = ch.id,
                chapterNumber = ch.number,
                chapterTitle = ch.name
            ),
            title = ch.name,
            number = ch.number,
            volume = ch.volume,
            branch = ch.branch,
            url = ch.url,
            scanlator = ch.scanlator,
            uploadDate = ch.uploadDate,
            sourceName = sourceName
        )
    }

    private fun filterChaptersByLanguage(
        source: MangaParserSource,
        chapters: List<MangaChapter>
    ): List<MangaChapter> {
        if (chapters.isEmpty()) return chapters
        val lang = db.settings.value.defaultLanguage.trim().lowercase()
        if (lang.isBlank() || lang == "all") return chapters
        val isMultiLang = source.name.contains("MANGADEX", ignoreCase = true) || source.locale.isBlank()
        if (!isMultiLang) return chapters
        val keywords = when (lang) {
            "en" -> listOf("english", "en")
            "ja" -> listOf("japanese", "ja", "jp")
            "ko" -> listOf("korean", "ko", "kr")
            "zh" -> listOf("chinese", "zh", "cn")
            "es" -> listOf("spanish", "español", "es")
            "fr" -> listOf("french", "français", "fr")
            "pt" -> listOf("portuguese", "português", "pt")
            else -> listOf(lang)
        }
        val filtered = chapters.filter { ch ->
            val b = ch.branch?.trim()?.lowercase().orEmpty()
            b.isBlank() || keywords.any { kw -> b == kw || b.startsWith("$kw ") || b.startsWith("$kw-") || b.contains("($kw)") }
        }
        return filtered.ifEmpty { chapters }
    }

    private val coordinator by lazy {
        DiscoverAndRankCoordinator(java.io.File(db.appFilesDir, "discover_cache_root").apply { mkdirs() })
    }

    internal fun registerImageHostFromCache(url: String?, source: MangaParserSource) {
        registerImageHost(url, source)
    }

    fun rankSources(
        sources: List<MangaParserSource>,
        skipOpenCircuits: Boolean = false
    ): List<MangaParserSource> = coordinator.orderSources(sources, skipOpenCircuits = skipOpenCircuits)

    fun resolvePreferredSortOrder(rawName: String = db.settings.value.defaultCatalogSortName): SortOrder =
        when (rawName.trim().uppercase()) {
            "NEWEST" -> SortOrder.NEWEST
            "UPDATED" -> SortOrder.UPDATED
            "POPULARITY" -> SortOrder.POPULARITY
            "RATING" -> SortOrder.RATING
            "ALPHABETICAL" -> SortOrder.ALPHABETICAL
            "RELEVANCE" -> SortOrder.RELEVANCE
            else -> SortOrder.NEWEST
        }

    fun observeDiscoverFeed(
        selectedLanguages: Set<String> = db.settings.value.selectedBrowseLanguages,
        hideNsfw: Boolean = db.settings.value.hideNsfw,
        contentTypeFilter: ContentType? = null,
        preferredSort: SortOrder = resolvePreferredSortOrder(),
        forceRefresh: Boolean = false
    ): Flow<DiscoverFeedState> {
        val basePool = getCatalogSources(
            selectedLanguages = selectedLanguages,
            hideNsfw = hideNsfw,
            includeDisabled = false
        )
        val pool = when (contentTypeFilter) {
            null -> basePool
            ContentType.HENTAI -> basePool.filter { isNsfwSource(it) }
            else -> basePool.filter { it.contentType == contentTypeFilter }
        }
        val feedKey = "${selectedLanguages.sorted().joinToString(",")}|${contentTypeFilter?.name ?: "ALL"}"
        return coordinator.streamMultiSourceDiscover(
            repo = this,
            sources = pool,
            hideNsfw = hideNsfw,
            preferredSort = preferredSort,
            feedKey = feedKey,
            forceRefresh = forceRefresh,
            maxSources = if (contentTypeFilter != null) 48 else 40
        )
    }

    fun clearDiscoverCache() {
        coordinator.clearInMemorySnapshots()
        coordinator.discoverCache.clearAll()
        coordinator.detailsCache.clear()
        coordinator.pagesCache.clear()
    }

    private fun recordHealth(
        sourceName: String,
        success: Boolean,
        latencyMs: Long,
        err: String?,
        isEmpty: Boolean = false
    ) {
        val now = System.currentTimeMillis()
        val isCf = err != null && (err.contains("Cloudflare", ignoreCase = true) || err.contains("403"))
        val rankStats = coordinator.recordResult(
            sourceName = sourceName,
            success = success,
            latencyMs = latencyMs,
            isEmpty = isEmpty,
            isCloudflare = isCf
        )
        val score = com.margacis2.kotatsu.companion.core.SourceRank.compositeScore(rankStats, now)
        val prev = _healthRecords.value[sourceName] ?: SourceHealthRecord(sourceName)
        val updated = if (success) {
            prev.copy(
                lastSuccessAt = now,
                lastLatencyMs = latencyMs,
                consecutiveFailures = 0,
                lastErrorMessage = null,
                totalOk = rankStats.okCount,
                totalFail = rankStats.failCount,
                latencyEmaMs = rankStats.latencyEmaMs,
                rankScore = score,
                circuitOpenUntilMs = rankStats.breakerOpenUntilMs
            )
        } else {
            prev.copy(
                lastErrorAt = now,
                lastLatencyMs = latencyMs,
                consecutiveFailures = rankStats.consecutiveFails,
                lastErrorMessage = err,
                totalOk = rankStats.okCount,
                totalFail = rankStats.failCount,
                latencyEmaMs = rankStats.latencyEmaMs,
                rankScore = score,
                circuitOpenUntilMs = rankStats.breakerOpenUntilMs
            )
        }
        _healthRecords.value = _healthRecords.value + (sourceName to updated)
    }

    companion object {
        @Volatile
        private var instance: AndroidMangaRepository? = null

        fun getInstance(
            context: Context,
            db: KotatsuAndroidDatabase = KotatsuAndroidDatabase.getInstance(context),
            networkStack: AndroidNetworkStack = AndroidNetworkStack.getInstance(context, db)
        ): AndroidMangaRepository =
            instance ?: synchronized(this) {
                instance ?: AndroidMangaRepository(context.applicationContext, db, networkStack).also { instance = it }
            }
    }
}
