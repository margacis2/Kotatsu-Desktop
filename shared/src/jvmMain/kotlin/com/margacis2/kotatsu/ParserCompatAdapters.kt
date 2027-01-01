package com.margacis2.kotatsu

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Headers
import okhttp3.Request
import org.json.JSONObject
import org.jsoup.Jsoup
import org.koitharu.kotatsu.parsers.DirectParsersAccess
import org.koitharu.kotatsu.parsers.InternalParsersApi
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaParser
import org.koitharu.kotatsu.parsers.model.ContentRating
import org.koitharu.kotatsu.parsers.model.Manga
import org.koitharu.kotatsu.parsers.model.MangaChapter
import org.koitharu.kotatsu.parsers.model.MangaListFilter
import org.koitharu.kotatsu.parsers.model.MangaListFilterOptions
import org.koitharu.kotatsu.parsers.model.MangaPage
import org.koitharu.kotatsu.parsers.model.MangaParserSource
import org.koitharu.kotatsu.parsers.model.MangaTag
import org.koitharu.kotatsu.parsers.model.SortOrder
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

/**
 * Targeted compatibility wrappers for specific upstream parsers in kotatsu-parsers-redo
 * whose live site markup, domain, or CDN layout changed since snapshot e3c7c00ce8.
 * Preserves the MangaParser interface and only touches publicly accessible endpoints.
 */
@OptIn(DirectParsersAccess::class, InternalParsersApi::class)
object ParserCompatAdapters {

    fun wrapIfNeeded(
        source: MangaParserSource,
        delegate: MangaParser,
        context: MangaLoaderContext
    ): MangaParser = when (source.name) {
        "HITOMILA" -> HitomiCompatParser(delegate, context)
        "ALLPORN_COMIC" -> AllPornComicCompatParser(delegate, context)
        "TOPCOMICPORNO" -> TopComicPornoCompatParser(delegate, context)
        else -> delegate
    }

    private fun stableId(key: String): Long {
        var h = 1125899906842597L
        for (c in key) h = 31L * h + c.code
        return abs(if (h == Long.MIN_VALUE) 1L else h)
    }

    private fun fetchString(
        context: MangaLoaderContext,
        url: String,
        referer: String,
        range: String? = null
    ): String {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", context.getDefaultUserAgent())
            .header("Referer", referer)
            .apply { if (range != null) header("Range", range) }
            .get()
            .build()
        context.httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful && resp.code != 206) error("HTTP ${resp.code} at $url")
            return resp.body.string()
        }
    }

    private fun fetchBytes(
        context: MangaLoaderContext,
        url: String,
        referer: String,
        range: String? = null
    ): ByteArray {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", context.getDefaultUserAgent())
            .header("Referer", referer)
            .apply { if (range != null) header("Range", range) }
            .get()
            .build()
        context.httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful && resp.code != 206) error("HTTP ${resp.code} at $url")
            return resp.body.bytes()
        }
    }

    private class HitomiCompatParser(
        private val delegate: MangaParser,
        private val ctx: MangaLoaderContext
    ) : MangaParser by delegate {

        private val ltnBase = "https://ltn.gold-usergeneratedcontent.net"
        private val siteBase = "https://hitomi.la/"
        private val pageSize = 20

        private data class GgConfig(
            val fetchedAt: Long,
            val bPath: String,
            val defaultZero: Boolean,
            val flippedCases: Set<Int>
        )

        private val ggCache = AtomicReference<GgConfig?>(null)

        override val domain: String
            get() = "hitomi.la"

        override fun getRequestHeaders(): Headers {
            val base = runCatching { delegate.getRequestHeaders() }.getOrNull() ?: Headers.Builder().build()
            val b = base.newBuilder()
            if (base["Referer"].isNullOrBlank()) b.set("Referer", siteBase)
            if (base["User-Agent"].isNullOrBlank()) b.set("User-Agent", ctx.getDefaultUserAgent())
            return b.build()
        }

        private fun getGgConfig(): GgConfig {
            val now = System.currentTimeMillis()
            ggCache.get()?.takeIf { now - it.fetchedAt < 30 * 60_000L }?.let { return it }
            val js = fetchString(ctx, "$ltnBase/gg.js", siteBase)
            val bPath = Regex("""b:\s*'([^']+)'""").find(js)?.groupValues?.get(1) ?: ""
            val defaultZero = js.contains("var o = 0;")
            val cases = Regex("""case\s+(\d+):""").findAll(js).mapNotNull { it.groupValues[1].toIntOrNull() }.toSet()
            return GgConfig(now, bPath, defaultZero, cases).also { ggCache.set(it) }
        }

        private fun buildCdnImageUrl(hash: String, hasWebp: Boolean, extFallback: String, gg: GgConfig): String {
            if (hash.length < 3) return ""
            val last3 = hash.takeLast(3)
            val g = (last3.substring(2) + last3.substring(0, 2)).toIntOrNull(16) ?: return ""
            val o = if (gg.defaultZero) (if (g in gg.flippedCases) 1 else 0) else (if (g in gg.flippedCases) 0 else 1)
            val sub = 1 + o
            return if (hasWebp) {
                "https://w$sub.gold-usergeneratedcontent.net/${gg.bPath}$g/$hash.webp"
            } else {
                "https://a$sub.gold-usergeneratedcontent.net/${gg.bPath}$g/$hash.$extFallback"
            }
        }

        private fun encodeSeg(s: String): String =
            URLEncoder.encode(s.trim(), "UTF-8").replace("+", "%20")

        private fun resolveLanguageSlug(filter: MangaListFilter): String {
            val code = filter.locale?.language?.lowercase().orEmpty()
            return when (code) {
                "en" -> "english"
                "ja" -> "japanese"
                "ko" -> "korean"
                "zh" -> "chinese"
                "es" -> "spanish"
                "fr" -> "french"
                "de" -> "german"
                "it" -> "italian"
                "pt" -> "portuguese"
                "ru" -> "russian"
                "id" -> "indonesian"
                "vi" -> "vietnamese"
                "th" -> "thai"
                "pl" -> "polish"
                else -> "all"
            }
        }

        private fun readNozomiIds(path: String, offset: Int, count: Int): List<Int> {
            val startByte = offset.toLong() * 4L
            val endByte = startByte + (count.toLong() * 4L) - 1L
            val bytes = fetchBytes(ctx, "$ltnBase/$path", siteBase, range = "bytes=$startByte-$endByte")
            val out = ArrayList<Int>(bytes.size / 4)
            var i = 0
            while (i + 3 < bytes.size) {
                val id = ((bytes[i].toInt() and 0xff) shl 24) or
                    ((bytes[i + 1].toInt() and 0xff) shl 16) or
                    ((bytes[i + 2].toInt() and 0xff) shl 8) or
                    (bytes[i + 3].toInt() and 0xff)
                if (id > 0) out.add(id)
                i += 4
            }
            return out
        }

        private fun parseGalleryBlock(id: Int, html: String): Manga? {
            val doc = Jsoup.parse(html, siteBase)
            val titleAnchor = doc.selectFirst("h1.lillie a") ?: return null
            val title = titleAnchor.text().trim().ifBlank { titleAnchor.attr("title").trim() }
            if (title.isBlank()) return null
            val relUrl = titleAnchor.attr("href").ifBlank { "/galleries/$id.html" }
            val publicUrl = if (relUrl.startsWith("http")) relUrl else "https://hitomi.la$relUrl"
            val rawCover = doc.selectFirst("div.dj-img1 img")?.attr("data-src").orEmpty()
                .ifBlank { doc.selectFirst("div.dj-img1 img")?.attr("src").orEmpty() }
            val coverUrl = when {
                rawCover.startsWith("//") -> "https:$rawCover"
                rawCover.startsWith("http") -> rawCover
                else -> ""
            }
            val authors = doc.select("div.artist-list li a").map { it.text().trim() }.filter { it.isNotBlank() }.toSet()
            val tags = doc.select("td.relatedtags li a").mapNotNull { el ->
                val t = el.text().replace(Regex("[♀♂]"), "").trim()
                val href = el.attr("href").substringAfter("/tag/").substringBefore("-all.html")
                if (t.isBlank()) null else MangaTag(title = t, key = href.ifBlank { t.lowercase() }, source = source)
            }.toSet()
            return Manga(
                id = id.toLong(),
                title = title,
                altTitles = emptySet(),
                url = id.toString(),
                publicUrl = publicUrl,
                rating = -1f,
                contentRating = ContentRating.ADULT,
                coverUrl = coverUrl,
                tags = tags,
                state = null,
                authors = authors,
                largeCoverUrl = coverUrl.ifBlank { null },
                description = null,
                chapters = null,
                source = source
            )
        }

        private suspend fun fetchGalleries(ids: List<Int>): List<Manga> = coroutineScope {
            val sem = Semaphore(5)
            ids.distinct().map { id ->
                async(Dispatchers.IO) {
                    sem.withPermit {
                        runCatching {
                            val html = fetchString(ctx, "$ltnBase/galleryblock/$id.html", siteBase)
                            parseGalleryBlock(id, html)
                        }.getOrNull()
                    }
                }
            }.awaitAll().filterNotNull()
        }

        private fun parseGalleryJson(id: Int): JSONObject {
            val js = fetchString(ctx, "$ltnBase/galleries/$id.js", siteBase)
            val idx = js.indexOf('{')
            if (idx < 0) error("Invalid gallery metadata for Hitomi #$id")
            return JSONObject(js.substring(idx))
        }

        private fun extractGalleryId(url: String): Int? =
            url.trim().toIntOrNull() ?: Regex("""(\d+)(?:\.html)?/?$""").find(url)?.groupValues?.get(1)?.toIntOrNull()

        override suspend fun getList(offset: Int, order: SortOrder, filter: MangaListFilter): List<Manga> =
            withContext(Dispatchers.IO) {
                val lang = resolveLanguageSlug(filter)
                val baseNozomi = when (order) {
                    SortOrder.POPULARITY_TODAY -> "popular/today-$lang.nozomi"
                    SortOrder.POPULARITY_WEEK -> "popular/week-$lang.nozomi"
                    SortOrder.POPULARITY_MONTH -> "popular/month-$lang.nozomi"
                    SortOrder.POPULARITY_YEAR -> "popular/year-$lang.nozomi"
                    else -> "index-$lang.nozomi"
                }
                val q = filter.query?.trim()?.lowercase().orEmpty()
                if (q.isNotBlank()) {
                    val enc = encodeSeg(q)
                    val tagPaths = listOf(
                        "tag/${encodeSeg("female:$q")}-$lang.nozomi",
                        "tag/${encodeSeg("male:$q")}-$lang.nozomi",
                        "tag/$enc-$lang.nozomi",
                        "artist/$enc-$lang.nozomi",
                        "series/$enc-$lang.nozomi",
                        "character/$enc-$lang.nozomi"
                    )
                    for (path in tagPaths) {
                        val ids = runCatching { readNozomiIds(path, offset, pageSize) }.getOrDefault(emptyList())
                        if (ids.isNotEmpty()) return@withContext fetchGalleries(ids)
                    }
                    // Fallback: filter recent/popular gallery blocks by title/artist/tag substring
                    if (offset > 0) return@withContext emptyList()
                    val candidateIds = runCatching { readNozomiIds(baseNozomi, 0, 60) }.getOrDefault(emptyList())
                    val fetched = fetchGalleries(candidateIds)
                    return@withContext fetched.filter { m ->
                        m.title.contains(q, ignoreCase = true) ||
                            m.authors.any { it.contains(q, ignoreCase = true) } ||
                            m.tags.any { it.title.contains(q, ignoreCase = true) }
                    }
                }

                val selectedTag = filter.tags.firstOrNull()
                if (selectedTag != null) {
                    val key = selectedTag.key.trim().removePrefix("/tag/").removeSuffix(".nozomi").removeSuffix(".html")
                    val path = "tag/${encodeSeg(key)}-$lang.nozomi"
                    val ids = runCatching { readNozomiIds(path, offset, pageSize) }
                        .getOrElse { emptyList() }
                    if (ids.isNotEmpty()) return@withContext fetchGalleries(ids)
                }

                val ids = readNozomiIds(baseNozomi, offset, pageSize)
                fetchGalleries(ids)
            }

        override suspend fun getDetails(manga: Manga): Manga = withContext(Dispatchers.IO) {
            val id = extractGalleryId(manga.url) ?: extractGalleryId(manga.publicUrl)
                ?: return@withContext manga
            val obj = parseGalleryJson(id)
            val title = obj.optString("title").ifBlank { manga.title }
            val jpTitle = obj.optString("japanese_title").takeIf { it.isNotBlank() && it != title }
            val artists = buildSet {
                val arr = obj.optJSONArray("artists") ?: return@buildSet
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.optString("artist")?.takeIf { it.isNotBlank() }?.let(::add)
                }
            }
            val tags = buildSet {
                val arr = obj.optJSONArray("tags") ?: return@buildSet
                for (i in 0 until arr.length()) {
                    val tObj = arr.optJSONObject(i) ?: continue
                    val raw = tObj.optString("tag").trim()
                    if (raw.isBlank()) continue
                    val prefix = when {
                        tObj.optString("female") == "1" -> "female:"
                        tObj.optString("male") == "1" -> "male:"
                        else -> ""
                    }
                    add(MangaTag(title = raw, key = "$prefix$raw", source = source))
                }
            }
            val galleryUrl = obj.optString("galleryurl").let {
                when {
                    it.startsWith("http") -> it
                    it.isNotBlank() -> "https://hitomi.la$it"
                    else -> manga.publicUrl
                }
            }
            val filesCount = obj.optJSONArray("files")?.length() ?: 0
            val chapter = MangaChapter(
                id = id.toLong(),
                title = if (filesCount > 0) "Gallery ($filesCount pages)" else "Gallery",
                number = 1f,
                volume = 0,
                url = id.toString(),
                scanlator = artists.firstOrNull(),
                uploadDate = 0L,
                branch = null,
                source = source
            )
            manga.copy(
                title = title,
                altTitles = if (jpTitle != null) setOf(jpTitle) else manga.altTitles,
                publicUrl = galleryUrl,
                authors = artists.ifEmpty { manga.authors },
                tags = tags.ifEmpty { manga.tags },
                contentRating = ContentRating.ADULT,
                chapters = listOf(chapter)
            )
        }

        override suspend fun getPages(chapter: MangaChapter): List<MangaPage> = withContext(Dispatchers.IO) {
            val id = extractGalleryId(chapter.url) ?: chapter.id.toInt()
            val obj = parseGalleryJson(id)
            val files = obj.optJSONArray("files") ?: return@withContext emptyList()
            val gg = getGgConfig()
            val out = ArrayList<MangaPage>(files.length())
            for (i in 0 until files.length()) {
                val f = files.optJSONObject(i) ?: continue
                val hash = f.optString("hash")
                val hasWebp = f.optInt("haswebp", 1) == 1 || f.optInt("hasavif", 0) == 1
                val extFallback = f.optString("name").substringAfterLast('.', "jpg").lowercase().ifBlank { "jpg" }
                val imgUrl = buildCdnImageUrl(hash, hasWebp, extFallback, gg)
                if (imgUrl.isNotBlank()) {
                    out.add(MangaPage(id = (id.toLong() * 10000L) + i, url = imgUrl, preview = null, source = source))
                }
            }
            out
        }

        override suspend fun getPageUrl(page: MangaPage): String = page.url
    }

    @OptIn(InternalParsersApi::class)
    private class AllPornComicCompatParser(
        private val delegate: MangaParser,
        private val ctx: MangaLoaderContext
    ) : MangaParser by delegate {

        private val baseUrl = "https://allporncomic.com"
        private val pageSize = 24

        override val domain: String
            get() = "allporncomic.com"

        private fun orderParam(order: SortOrder): String = when (order) {
            SortOrder.POPULARITY -> "views"
            SortOrder.RATING -> "rating"
            SortOrder.ALPHABETICAL -> "alphabet"
            SortOrder.NEWEST -> "new-manga"
            else -> "latest"
        }

        private fun extractImgUrl(el: org.jsoup.nodes.Element?): String {
            if (el == null) return ""
            for (attr in listOf("data-src", "data-lazy-src", "data-full-url", "src")) {
                val v = el.attr(attr).trim()
                if (v.startsWith("http") && !v.contains("dflazy", ignoreCase = true)) return v
                if (v.startsWith("//")) return "https:$v"
            }
            return ""
        }

        override suspend fun getFilterOptions(): MangaListFilterOptions = withContext(Dispatchers.IO) {
            val base = runCatching { delegate.getFilterOptions() }.getOrNull()
            if (base != null && base.availableTags.isNotEmpty()) return@withContext base
            runCatching {
                val html = fetchString(ctx, "$baseUrl/porncomic/", "$baseUrl/")
                val doc = Jsoup.parse(html, baseUrl)
                val tags = doc.select("a[href*=/porncomic-genre/], a[href*=/porncomic-cat/]").mapNotNull { a ->
                    val label = a.text().trim()
                    val key = a.attr("href").trimEnd('/').substringAfterLast('/')
                    if (label.isBlank() || key.isBlank()) null else MangaTag(label, key, source)
                }.distinctBy { it.key }.toSet()
                MangaListFilterOptions(availableTags = tags)
            }.getOrDefault(MangaListFilterOptions())
        }

        override suspend fun getList(offset: Int, order: SortOrder, filter: MangaListFilter): List<Manga> =
            withContext(Dispatchers.IO) {
                val delegated = runCatching { delegate.getList(offset, order, filter) }.getOrNull().orEmpty()
                if (delegated.isNotEmpty()) return@withContext delegated

                val page = (offset / pageSize) + 1
                val sort = orderParam(order)
                val q = filter.query?.trim().orEmpty()
                val tag = filter.tags.firstOrNull()
                val url = when {
                    q.isNotBlank() -> {
                        val enc = URLEncoder.encode(q, "UTF-8")
                        if (page <= 1) "$baseUrl/?s=$enc&post_type=wp-manga&m_orderby=$sort"
                        else "$baseUrl/page/$page/?s=$enc&post_type=wp-manga&m_orderby=$sort"
                    }
                    tag != null -> "$baseUrl/porncomic-genre/${tag.key}/page/$page/?m_orderby=$sort"
                    page <= 1 -> "$baseUrl/porncomic/?m_orderby=$sort"
                    else -> "$baseUrl/porncomic/page/$page/?m_orderby=$sort"
                }
                val html = fetchString(ctx, url, "$baseUrl/")
                val doc = Jsoup.parse(html, baseUrl)
                val gridCards = doc.select("div.page-item-detail")
                val parsed = if (gridCards.isNotEmpty()) {
                    gridCards.mapNotNull { card ->
                        val a = card.selectFirst("h3.mdr-cg-title a, div.post-title h3 a, div.post-title h5 a, div.post-title a")
                            ?: return@mapNotNull null
                        val href = a.attr("abs:href").ifBlank { a.attr("href") }
                        val title = a.text().trim()
                        if (href.isBlank() || title.isBlank()) return@mapNotNull null
                        val cover = extractImgUrl(card.selectFirst("img"))
                        Manga(
                            id = stableId("apc:$href"),
                            title = title,
                            altTitles = emptySet(),
                            url = href.removePrefix(baseUrl).ifBlank { href },
                            publicUrl = if (href.startsWith("http")) href else "$baseUrl$href",
                            rating = -1f,
                            contentRating = ContentRating.ADULT,
                            coverUrl = cover,
                            tags = emptySet(),
                            state = null,
                            authors = emptySet(),
                            largeCoverUrl = cover.ifBlank { null },
                            description = null,
                            chapters = null,
                            source = source
                        )
                    }
                } else {
                    doc.select("h2.mdr-sr-title a").mapNotNull { a ->
                        val href = a.attr("abs:href").ifBlank { a.attr("href") }
                        val title = a.text().trim()
                        if (href.isBlank() || title.isBlank()) return@mapNotNull null
                        val container = a.parent()?.parent() ?: a.parent()
                        val cover = extractImgUrl(container?.selectFirst("img"))
                        Manga(
                            id = stableId("apc:$href"),
                            title = title,
                            altTitles = emptySet(),
                            url = href.removePrefix(baseUrl).ifBlank { href },
                            publicUrl = if (href.startsWith("http")) href else "$baseUrl$href",
                            rating = -1f,
                            contentRating = ContentRating.ADULT,
                            coverUrl = cover,
                            tags = emptySet(),
                            state = null,
                            authors = emptySet(),
                            largeCoverUrl = cover.ifBlank { null },
                            description = null,
                            chapters = null,
                            source = source
                        )
                    }
                }
                parsed.distinctBy { it.id }
            }

        override suspend fun getDetails(manga: Manga): Manga = withContext(Dispatchers.IO) {
            val delegated = runCatching { delegate.getDetails(manga) }.getOrNull()
            if (delegated != null && !delegated.chapters.isNullOrEmpty()) return@withContext delegated

            val url = if (manga.url.startsWith("http")) manga.url else "$baseUrl${manga.url}"
            val html = fetchString(ctx, url, "$baseUrl/")
            val doc = Jsoup.parse(html, url)
            val title = doc.selectFirst("div.post-title h1")?.text()?.trim()?.ifBlank { null } ?: manga.title
            val desc = doc.selectFirst("div.summary__content, div.description-summary p")?.text()?.trim()
            val tags = doc.select("div.genres-content a").mapNotNull { a ->
                val t = a.text().trim()
                val k = a.attr("href").trimEnd('/').substringAfterLast('/')
                if (t.isBlank()) null else MangaTag(t, k.ifBlank { t.lowercase() }, source)
            }.toSet()
            val authors = doc.select("div.author-content a, div.artist-content a").map { it.text().trim() }.filter { it.isNotBlank() }.toSet()
            val rawChapters = doc.select("li.wp-manga-chapter a").mapNotNull { a ->
                val href = a.attr("abs:href").ifBlank { a.attr("href") }
                val chTitle = a.text().trim()
                if (href.isBlank() || chTitle.isBlank()) null else href to chTitle
            }.reversed()
            val chapters = rawChapters.mapIndexed { idx, (href, chTitle) ->
                val num = Regex("""(\d+(?:\.\d+)?)""").find(chTitle)?.groupValues?.get(1)?.toFloatOrNull() ?: (idx + 1).toFloat()
                MangaChapter(
                    id = stableId("apc_ch:$href"),
                    title = chTitle,
                    number = num,
                    volume = 0,
                    url = href.removePrefix(baseUrl).ifBlank { href },
                    scanlator = null,
                    uploadDate = 0L,
                    branch = null,
                    source = source
                )
            }
            manga.copy(
                title = title,
                description = desc ?: manga.description,
                tags = tags.ifEmpty { manga.tags },
                authors = authors.ifEmpty { manga.authors },
                contentRating = ContentRating.ADULT,
                chapters = chapters
            )
        }

        override suspend fun getPages(chapter: MangaChapter): List<MangaPage> = withContext(Dispatchers.IO) {
            val delegated = runCatching { delegate.getPages(chapter) }.getOrNull().orEmpty()
            if (delegated.isNotEmpty()) return@withContext delegated

            val url = if (chapter.url.startsWith("http")) chapter.url else "$baseUrl${chapter.url}"
            val html = fetchString(ctx, url, "$baseUrl/")
            val doc = Jsoup.parse(html, url)
            doc.select("div.reading-content img.wp-manga-chapter-img, div.reading-content img").mapIndexedNotNull { idx, img ->
                val src = extractImgUrl(img)
                if (src.isBlank()) null else MangaPage(
                    id = stableId("apc_p:${chapter.id}:$idx:$src"),
                    url = src,
                    preview = null,
                    source = source
                )
            }
        }
    }

    @OptIn(InternalParsersApi::class)
    private class TopComicPornoCompatParser(
        private val delegate: MangaParser,
        private val ctx: MangaLoaderContext
    ) : MangaParser by delegate {

        private val baseUrl = "https://topcomicporno.com"

        override val domain: String
            get() = "topcomicporno.com"

        override suspend fun getFilterOptions(): MangaListFilterOptions = withContext(Dispatchers.IO) {
            runCatching { delegate.getFilterOptions() }.getOrElse {
                runCatching {
                    val html = fetchString(ctx, "$baseUrl/manga/", "$baseUrl/")
                    val doc = Jsoup.parse(html, baseUrl)
                    val tags = doc.select("a[href*=/manga-genre/], a[href*=/genero/]").mapNotNull { a ->
                        val t = a.text().trim()
                        val k = a.attr("href").trimEnd('/').substringAfterLast('/')
                        if (t.isBlank() || k.isBlank()) null else MangaTag(t, k, source)
                    }.distinctBy { it.key }.toSet()
                    MangaListFilterOptions(availableTags = tags)
                }.getOrDefault(MangaListFilterOptions())
            }
        }

        override suspend fun getPages(chapter: MangaChapter): List<MangaPage> = withContext(Dispatchers.IO) {
            val delegated = runCatching { delegate.getPages(chapter) }.getOrNull().orEmpty()
            if (delegated.isNotEmpty()) return@withContext delegated

            val url = if (chapter.url.startsWith("http")) chapter.url else "$baseUrl${chapter.url}"
            val html = fetchString(ctx, url, "$baseUrl/")
            val doc = Jsoup.parse(html, url)
            doc.select("div.reading-content img.wp-manga-chapter-img, div.reading-content img").mapIndexedNotNull { idx, img ->
                val src = listOf("src", "data-src", "data-lazy-src")
                    .map { img.attr(it).trim() }
                    .firstOrNull { it.startsWith("http") && !it.startsWith("data:") }
                    ?: return@mapIndexedNotNull null
                MangaPage(
                    id = stableId("tcp_p:${chapter.id}:$idx:$src"),
                    url = src,
                    preview = null,
                    source = source
                )
            }
        }
    }
}
