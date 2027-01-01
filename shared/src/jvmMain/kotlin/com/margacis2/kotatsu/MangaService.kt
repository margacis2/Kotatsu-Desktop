package com.margacis2.kotatsu

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.dnsoverhttps.DnsOverHttps
import org.koitharu.kotatsu.parsers.DirectParsersAccess
import org.koitharu.kotatsu.parsers.MangaParser
import org.koitharu.kotatsu.parsers.model.*
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.milliseconds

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
    val lastErrorMessage: String? = null
) {
    val isHealthy: Boolean
        get() = consecutiveFailures == 0 && lastSuccessAt > 0L
}

class MangaService internal constructor(
    private val allowPrivateLanForTesting: Boolean
) {
    constructor() : this(allowPrivateLanForTesting = false)
    private val context = DesktopMangaContext()
    @OptIn(DirectParsersAccess::class)
    private val parserCache = ConcurrentHashMap<MangaParserSource, MangaParser>()
    @Volatile
    private var activeProxy: Proxy = Proxy.NO_PROXY
    @Volatile
    private var activeClearanceCookie: String = ""
    @Volatile
    private var activeDns: Dns = Dns.SYSTEM
    private var preferredChapterLanguage: String = "en"
    private val bootstrapClient = NetworkConfig.sharedBaseClient.newBuilder().build()

    private val cloudflareDns = DnsOverHttps.Builder()
        .client(bootstrapClient)
        .url("https://1.1.1".toHttpUrl())
        .bootstrapDnsHosts(
            InetAddress.getByName("1.1.1.1"),
            InetAddress.getByName("1.0.0.1")
        )
        .includeIPv6(false)
        .build()




    private val cookieJar = object : CookieJar {
        private val store = mutableMapOf<String, MutableList<Cookie>>()

        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            val hostCookies = store.getOrPut(url.host) { mutableListOf() }
            cookies.forEach { newCookie ->
                hostCookies.removeAll { it.name == newCookie.name }
                hostCookies.add(newCookie)
            }
        }

        override fun loadForRequest(url: HttpUrl): List<Cookie> {
            val now = System.currentTimeMillis()
            val hostCookies = store[url.host] ?: return emptyList()
            hostCookies.removeAll { it.expiresAt < now }
            return hostCookies.toList()
        }
    }

    // Inside MangaService class / object:
    val httpClient: OkHttpClient = NetworkConfig.sharedBaseClient.newBuilder()
        .cookieJar(cookieJar)
        .dns(NetworkConfig.smartDns)
        .proxySelector(NetworkConfig.dynamicProxySelector)
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .addInterceptor { chain ->
        val original = chain.request()
        com.margacis2.kotatsu.companion.core.RemoteUrlSecurityValidator.validateUriOrThrowIo(original.url.toUri(), allowPrivateLan = allowPrivateLanForTesting)
        fun buildWithClearance(req: Request): Request {
            val isMangaDex = req.url.host.contains("mangadex", ignoreCase = true)
            val builder = req.newBuilder()
            val clearedUa = NetworkConfig.getClearedUserAgent(req.url.host)
            val clearedCookies = NetworkConfig.getClearedCookiesForHost(req.url.host)
            val cf = NetworkConfig.activeClearanceCookie

            if (isMangaDex) {
                builder
                    .header("User-Agent", clearedUa ?: "Kotatsu/8.0 (Windows NT 10.0; Win64; x64)")
                    .header("Accept", "application/json, text/plain, */*")
                    .header("Referer", "https://mangadex" + ".org")
                    .header("Origin", "https://mangadex" + ".org")
            } else {
                if (req.header("User-Agent") == null) {
                    builder.header(
                        "User-Agent",
                        clearedUa ?: "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
                    )
                }
                if (req.header("Referer") == null) {
                    builder.header("Referer", "${req.url.scheme}://${req.url.host}/")
                }
            }
            val cookiePairs = mutableListOf<String>()
            if (clearedCookies.isNotEmpty()) {
                clearedCookies.forEach { cookiePairs.add("${it.name}=${it.value}") }
            } else if (cf.isNotBlank()) {
                cookiePairs.add(if (cf.contains("=")) cf else "cf_clearance=$cf")
            }
            if (cookiePairs.isNotEmpty()) {
                val existing = req.header("Cookie").orEmpty()
                val joined = (listOf(existing).filter { it.isNotBlank() } + cookiePairs).joinToString("; ")
                builder.header("Cookie", joined)
            }
            return builder.build()
        }

        fun followValidatedRedirects(initialResp: Response): Response {
            var resp = initialResp
            var hops = 0
            while (resp.isRedirect && hops < 8) {
                val loc = resp.header("Location")?.trim()
                if (loc.isNullOrBlank()) break
                val prevReq = resp.request
                val resolved = prevReq.url.resolve(loc) ?: run {
                    resp.close()
                    throw com.margacis2.kotatsu.companion.core.RemoteUrlSecurityValidator.NetworkSecurityBlockedException("Blocked malformed redirect target.")
                }
                com.margacis2.kotatsu.companion.core.RemoteUrlSecurityValidator.validateUriOrThrowIo(resolved.toUri(), allowPrivateLan = allowPrivateLanForTesting)
                val code = resp.code
                resp.close()
                val nb = prevReq.newBuilder().url(resolved)
                if (!resolved.host.equals(prevReq.url.host, ignoreCase = true)) {
                    nb.removeHeader("Authorization")
                    nb.removeHeader("Cookie")
                    nb.removeHeader("Referer")
                }
                if (code != 307 && code != 308 && prevReq.method != "GET" && prevReq.method != "HEAD") {
                    nb.method("GET", null)
                    nb.removeHeader("Transfer-Encoding")
                    nb.removeHeader("Content-Length")
                    nb.removeHeader("Content-Type")
                }
                resp = chain.proceed(buildWithClearance(nb.build()))
                hops++
            }
            if (resp.isRedirect) {
                resp.close()
                throw com.margacis2.kotatsu.companion.core.RemoteUrlSecurityValidator.NetworkSecurityBlockedException("Blocked excessive HTTP redirects.")
            }
            return resp
        }

        var response = followValidatedRedirects(chain.proceed(buildWithClearance(original)))
        val contentLen = response.header("Content-Length")?.trim()?.toLongOrNull()
        if (contentLen != null && contentLen > com.margacis2.kotatsu.companion.core.RemoteUrlSecurityValidator.MAX_REMOTE_RESPONSE_BYTES) {
            response.close()
            throw com.margacis2.kotatsu.companion.core.RemoteUrlSecurityValidator.NetworkSecurityBlockedException("Blocked oversized remote response ($contentLen bytes).")
        }
        if (NetworkConfig.flareSolverrEnabled && FlareSolverrClient.isCloudflareChallenge(response)) {
            val solved = FlareSolverrClient.solveForUrl(original.url, NetworkConfig.flareSolverrUrl)
            if (solved.isSuccess) {
                response.close()
                response = followValidatedRedirects(chain.proceed(buildWithClearance(original)))
            }
        }
        response
    }
        .addNetworkInterceptor { chain ->
            val remoteAddr = chain.connection()?.socket()?.inetAddress
            if (!allowPrivateLanForTesting && remoteAddr != null && NetworkConfig.activeProxy == Proxy.NO_PROXY &&
                com.margacis2.kotatsu.companion.core.RemoteUrlSecurityValidator.isPrivateOrLocalAddress(remoteAddr)
            ) {
                throw com.margacis2.kotatsu.companion.core.RemoteUrlSecurityValidator.NetworkSecurityBlockedException("Blocked untrusted access to local/private IP address.")
            }
            chain.proceed(chain.request())
        }
        .build()

    @OptIn(DirectParsersAccess::class)
    private val imageHostOrigins = ConcurrentHashMap<String, Pair<MangaParserSource, String>>()

    @OptIn(DirectParsersAccess::class)
    fun registerImageHost(url: String?, source: MangaParserSource, refererOverride: String? = null) {
        if (url.isNullOrBlank() || !url.startsWith("http", ignoreCase = true)) return
        val host = runCatching { url.toHttpUrl().host.lowercase() }.getOrNull() ?: return
        val fallbackRef = refererOverride?.takeIf { it.startsWith("http", ignoreCase = true) }
            ?: runCatching { getSourceBaseUrl(source) }.getOrNull()
            ?: return
        imageHostOrigins[host] = source to fallbackRef
    }

    @OptIn(DirectParsersAccess::class)
    fun getParserRequestHeaders(source: MangaParserSource): Headers {
        val raw = runCatching { getParser(source).getRequestHeaders() }.getOrNull()
            ?: Headers.Builder().build()
        val builder = raw.newBuilder()
        if (raw["Referer"].isNullOrBlank()) {
            runCatching { getSourceBaseUrl(source) }.getOrNull()
                ?.takeIf { it.startsWith("http", ignoreCase = true) }
                ?.let { builder.set("Referer", it) }
        }
        return builder.build()
    }

    /**
     * Dedicated OkHttpClient for image loading (Coil) and chapter page downloads.
     * Shares connectionPool, dispatcher, cookieJar, DoH DNS, and proxySelector with [httpClient],
     * while applying parser.getRequestHeaders() and parser.intercept() WITHOUT causing recursion
     * through DesktopMangaContext.httpClient.
     */
    @OptIn(DirectParsersAccess::class)
    val imageHttpClient: OkHttpClient = OkHttpClient.Builder()
        .connectionPool(httpClient.connectionPool)
        .dispatcher(httpClient.dispatcher)
        .cookieJar(cookieJar)
        .dns(NetworkConfig.smartDns)
        .proxySelector(NetworkConfig.dynamicProxySelector)
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(35, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .addInterceptor { chain ->
            val validatingChain = object : Interceptor.Chain by chain {
                override fun proceed(request: Request): Response {
                    com.margacis2.kotatsu.companion.core.RemoteUrlSecurityValidator.validateUriOrThrowIo(
                        request.url.toUri(),
                        allowPrivateLan = allowPrivateLanForTesting
                    )
                    return chain.proceed(request)
                }
            }
            val original = chain.request()
            com.margacis2.kotatsu.companion.core.RemoteUrlSecurityValidator.validateUriOrThrowIo(
                original.url.toUri(),
                allowPrivateLan = allowPrivateLanForTesting
            )
            val host = original.url.host.lowercase()
            val taggedSource = original.tag(MangaParserSource::class.java)
            val resolvedEntry = if (taggedSource != null) {
                taggedSource to (runCatching { getSourceBaseUrl(taggedSource) }.getOrNull()
                    ?: "${original.url.scheme}://$host/")
            } else {
                imageHostOrigins[host]
            }

            fun applyHeaders(req: Request, parser: MangaParser?, fallbackRef: String?): Request {
                val h = req.url.host.lowercase()
                val builder = req.newBuilder()
                val clearedUa = NetworkConfig.getClearedUserAgent(h)
                val clearedCookies = NetworkConfig.getClearedCookiesForHost(h)
                val cf = NetworkConfig.activeClearanceCookie
                val parserHeaders = parser?.let { runCatching { it.getRequestHeaders() }.getOrNull() }
                if (parserHeaders != null) {
                    for (i in 0 until parserHeaders.size) {
                        val name = parserHeaders.name(i)
                        if (req.header(name) == null) {
                            builder.header(name, parserHeaders.value(i))
                        }
                    }
                }
                val interim = builder.build()
                if (interim.header("User-Agent") == null) {
                    builder.header(
                        "User-Agent",
                        clearedUa ?: "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
                    )
                }
                if (interim.header("Referer") == null) {
                    val ref = fallbackRef?.takeIf { it.startsWith("http", ignoreCase = true) }
                        ?: "${req.url.scheme}://$h/"
                    builder.header("Referer", ref)
                }
                val cookiePairs = mutableListOf<String>()
                if (clearedCookies.isNotEmpty()) {
                    clearedCookies.forEach { cookiePairs.add("${it.name}=${it.value}") }
                } else if (cf.isNotBlank()) {
                    cookiePairs.add(if (cf.contains("=")) cf else "cf_clearance=$cf")
                }
                if (cookiePairs.isNotEmpty()) {
                    val existing = req.header("Cookie").orEmpty()
                    val joined = (listOf(existing).filter { it.isNotBlank() } + cookiePairs).joinToString("; ")
                    builder.header("Cookie", joined)
                }
                return builder.build()
            }

            val parser = resolvedEntry?.first?.let { runCatching { getParser(it) }.getOrNull() }
            fun executeImageOne(req: Request, hopChain: Interceptor.Chain): Response {
                val preparedReq = applyHeaders(req, parser, resolvedEntry?.second)
                val wrapped = if (preparedReq !== hopChain.request()) {
                    object : Interceptor.Chain by hopChain {
                        override fun request(): Request = preparedReq
                    }
                } else hopChain
                return if (parser != null) {
                    runCatching { parser.intercept(wrapped) }
                        .getOrElse { ex ->
                            if (ex is SecurityException || ex is com.margacis2.kotatsu.companion.core.RemoteUrlSecurityValidator.NetworkSecurityBlockedException) throw ex
                            hopChain.proceed(preparedReq)
                        }
                } else {
                    hopChain.proceed(preparedReq)
                }
            }

            fun followImageRedirects(initialResp: Response): Response {
                var resp = initialResp
                var hops = 0
                while (resp.isRedirect && hops < 8) {
                    val loc = resp.header("Location")?.trim()
                    if (loc.isNullOrBlank()) break
                    val prevReq = resp.request
                    val resolved = prevReq.url.resolve(loc) ?: run {
                        resp.close()
                        throw com.margacis2.kotatsu.companion.core.RemoteUrlSecurityValidator.NetworkSecurityBlockedException("Blocked malformed image redirect target.")
                    }
                    com.margacis2.kotatsu.companion.core.RemoteUrlSecurityValidator.validateUriOrThrowIo(
                        resolved.toUri(),
                        allowPrivateLan = allowPrivateLanForTesting
                    )
                    val code = resp.code
                    resp.close()
                    val nb = prevReq.newBuilder().url(resolved)
                    if (!resolved.host.equals(prevReq.url.host, ignoreCase = true)) {
                        nb.removeHeader("Authorization")
                        nb.removeHeader("Cookie")
                        nb.removeHeader("Referer")
                    }
                    if (code != 307 && code != 308 && prevReq.method != "GET" && prevReq.method != "HEAD") {
                        nb.method("GET", null)
                    }
                    val nextReq = nb.build()
                    val hopChain = object : Interceptor.Chain by validatingChain {
                        override fun request(): Request = nextReq
                    }
                    resp = executeImageOne(nextReq, hopChain)
                    hops++
                }
                if (resp.isRedirect) {
                    resp.close()
                    throw com.margacis2.kotatsu.companion.core.RemoteUrlSecurityValidator.NetworkSecurityBlockedException("Blocked excessive image HTTP redirects.")
                }
                return resp
            }

            var response = followImageRedirects(executeImageOne(original, validatingChain))
            val imgLen = response.header("Content-Length")?.trim()?.toLongOrNull()
            if (imgLen != null && imgLen > com.margacis2.kotatsu.companion.core.RemoteUrlSecurityValidator.MAX_REMOTE_RESPONSE_BYTES) {
                response.close()
                throw com.margacis2.kotatsu.companion.core.RemoteUrlSecurityValidator.NetworkSecurityBlockedException("Blocked oversized remote image response ($imgLen bytes).")
            }
            if (NetworkConfig.flareSolverrEnabled && FlareSolverrClient.isCloudflareChallenge(response)) {
                val solved = FlareSolverrClient.solveForUrl(original.url, NetworkConfig.flareSolverrUrl)
                if (solved.isSuccess) {
                    response.close()
                    response = followImageRedirects(executeImageOne(original, validatingChain))
                }
            }
            response
        }
        .addNetworkInterceptor { chain ->
            val remoteAddr = chain.connection()?.socket()?.inetAddress
            if (!allowPrivateLanForTesting && remoteAddr != null && NetworkConfig.activeProxy == Proxy.NO_PROXY &&
                com.margacis2.kotatsu.companion.core.RemoteUrlSecurityValidator.isPrivateOrLocalAddress(remoteAddr)
            ) {
                throw com.margacis2.kotatsu.companion.core.RemoteUrlSecurityValidator.NetworkSecurityBlockedException("Blocked untrusted image request to local/private IP address.")
            }
            chain.proceed(chain.request())
        }
        .build()



    fun applyNetworkSettings(settings: AppSettings) {
        preferredChapterLanguage = settings.defaultLanguage.lowercase().trim()
        NetworkConfig.applySettings(settings)
        activeDns = when (settings.dohProvider) {
            "CLOUDFLARE" -> DohDnsResolver("https://1.1.1" + ".1/dns-query")
            "GOOGLE" -> DohDnsResolver("https://8.8.8" + ".8/resolve")
            "ADGUARD" -> DohDnsResolver("https://94.140.14" + ".14/dns-query")
            "ZEROMS" -> DohDnsResolver("https://0.0.0ms" + ".dev/dns-query")
            else -> Dns.SYSTEM
        }
    }

    @OptIn(DirectParsersAccess::class)
    private fun filterChaptersByLanguage(
        source: MangaParserSource,
        chapters: List<MangaChapter>?
    ): List<MangaChapter>? {
        if (chapters.isNullOrEmpty()) return chapters
        val lang = preferredChapterLanguage
        if (lang.isBlank() || lang == "all") return chapters

        // Only filter sources that mix multiple languages inside a single manga's chapter list (like MangaDex)
        val isMultiLangSource = source.name.contains("MANGADEX", ignoreCase = true) ||
                source.locale.isBlank()
        if (!isMultiLangSource) return chapters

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

        val matching = chapters.filter { ch ->
            val branch = ch.branch?.trim()?.lowercase().orEmpty()
            if (branch.isBlank()) return@filter true
            keywords.any { kw ->
                branch == kw || branch.startsWith("$kw ") || branch.startsWith("$kw-") || branch.contains("($kw)")
            }
        }

        // Fall back to all chapters only if this manga has zero chapters in the preferred language
        return matching.ifEmpty { chapters }
    }


    @OptIn(DirectParsersAccess::class)
    fun getSourceBaseUrl(source: MangaParserSource): String {
        val domain = getParser(source).domain
        return "https://$domain/"
    }

    private val nsfwKeywords = listOf(
        "hentai", "18+", "nsfw", "adult", "smut", "erotica", "porn", "xxx", "doujin", "ecchi"
    )

    private val nsfwOverrideSourceNames = setOf(
        "DOUJINDESU",
        "DOUJINDESU_MANHWA",
        "MANGAWORLDADULT",
        "PORNHWASCANS",
        "LUNARHENTAI"
    )

    @OptIn(DirectParsersAccess::class)
    fun isNsfwSource(source: MangaParserSource): Boolean {
        if (source.contentType == ContentType.HENTAI) return true
        if (source.name in nsfwOverrideSourceNames) return true
        val combined = "${source.name} ${source.title}".lowercase()
        return nsfwKeywords.any { keyword -> combined.contains(keyword) }
    }

    private fun isNsfwManga(manga: Manga): Boolean {
        if (manga.isNsfw || manga.contentRating == ContentRating.ADULT) return true
        val titleLower = manga.title.lowercase()
        if (nsfwKeywords.any { titleLower.contains(it) }) return true
        return manga.tags.any { tag ->
            val tagLower = tag.title.lowercase()
            nsfwKeywords.any { tagLower.contains(it) }
        }
    }

    @OptIn(DirectParsersAccess::class)
    fun getFilteredSources(
        language: String = "en",
        hideNsfw: Boolean = true,
        includeBroken: Boolean = false
    ): List<MangaParserSource> {
        val recommended = listOf(
            MangaParserSource.MANGATOWN,
            MangaParserSource.MANGAFOXFULL,
            MangaParserSource.MANGADEX,
            MangaParserSource.WEEBCENTRAL
        )

        val validEntries = MangaParserSource.entries
            .distinctBy { it.name }
            .filter { source ->
                val brokenOk = includeBroken || !source.isBroken
                val nsfwOk = !hideNsfw || !isNsfwSource(source)
                val langOk = language.equals("all", ignoreCase = true) ||
                        source.locale.equals(language, ignoreCase = true) ||
                        source.locale.isBlank()
                brokenOk && nsfwOk && langOk
            }

        val top = recommended.filter { it in validEntries }
        val rest = validEntries.filterNot { it in top }.sortedBy { it.title }
        return top + rest
    }

    @OptIn(DirectParsersAccess::class)
    private fun getParser(source: MangaParserSource): MangaParser {
        return parserCache.getOrPut(source) {
            val base = context.createParser(source)
            ParserCompatAdapters.wrapIfNeeded(source, base, context)
        }
    }

    @OptIn(DirectParsersAccess::class)
    suspend fun getSourceFilterOptions(source: MangaParserSource): MangaListFilterOptions =
        withContext(Dispatchers.IO) {
            getParser(source).getFilterOptions()
        }

    @OptIn(DirectParsersAccess::class)
    suspend fun searchManga(
        source: MangaParserSource,
        query: String,
        selectedTags: Set<MangaTag> = emptySet(),
        sortOrder: SortOrder = SortOrder.POPULARITY,
        hideNsfw: Boolean = true,
        offset: Int = 0
    ): List<Manga> = withContext(Dispatchers.IO) {
        val start = System.currentTimeMillis()
        try {
            val parser = getParser(source)
            val filter = MangaListFilter(
                query = query.takeIf { it.isNotBlank() },
                tags = selectedTags,
                contentRating = emptySet()
            )
            val results = withTimeoutOrNull(18_000L.milliseconds) {
                parser.getList(offset = offset, order = sortOrder, filter = filter)
            } ?: error("Source '${source.title}' timed out after 18s.")
            results.forEach { m ->
                registerImageHost(m.coverUrl, source)
                registerImageHost(m.largeCoverUrl, source)
            }
            recordSourceSuccess(source.name, System.currentTimeMillis() - start)
            if (hideNsfw) {
                results.filterNot { isNsfwManga(it) }
            } else {
                results
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            recordSourceFailure(source.name, e)
            throw e
        }
    }

    @OptIn(DirectParsersAccess::class)
    fun searchAcrossSources(
        sourcesToSearch: List<MangaParserSource>,
        query: String,
        sortOrder: SortOrder = SortOrder.POPULARITY,
        hideNsfw: Boolean = true
    ): Flow<SourceSearchResult> = channelFlow {
        val semaphore = Semaphore(permits = 8)

        for (source in sourcesToSearch) {
            launch(Dispatchers.IO) {
                semaphore.withPermit {
                    try {
                        val matches = withTimeoutOrNull(10_000L.milliseconds) {
                            searchManga(
                                source = source,
                                query = query,
                                sortOrder = sortOrder,
                                hideNsfw = hideNsfw,
                                offset = 0
                            )
                        }
                        if (matches == null) {
                            val timeoutErr = java.util.concurrent.TimeoutException("Timed out after 10s")
                            recordSourceFailure(source.name, timeoutErr)
                            send(SourceSearchResult(source = source, results = emptyList(), errorMessage = "Timed out after 10s"))
                        } else if (matches.isNotEmpty()) {
                            send(SourceSearchResult(source = source, results = matches))
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        send(
                            SourceSearchResult(
                                source = source,
                                results = emptyList(),
                                errorMessage = e.message ?: e.javaClass.simpleName
                            )
                        )
                    }
                }
            }
        }
    }

    @OptIn(DirectParsersAccess::class)
    suspend fun getMangaDetails(source: MangaParserSource, manga: Manga): Manga = withContext(Dispatchers.IO) {
        val parser = getParser(source)
        val details = withTimeoutOrNull(20_000L.milliseconds) { parser.getDetails(manga) }
            ?: error("Timed out loading manga details from ${source.title}.")
        registerImageHost(details.coverUrl, source)
        registerImageHost(details.largeCoverUrl, source)
        val filteredChapters = filterChaptersByLanguage(source, details.chapters)
        details.copy(chapters = filteredChapters)
    }

    @OptIn(DirectParsersAccess::class)
    suspend fun getChapterPages(
        source: MangaParserSource,
        chapter: MangaChapter
    ): List<MangaPage> = withContext(Dispatchers.IO) {
        val pages = withTimeoutOrNull(18_000L.milliseconds) { getParser(source).getPages(chapter) }
            ?: error("Timed out loading pages from ${source.title}.")
        pages.forEach { p ->
            registerImageHost(p.url, source)
            registerImageHost(p.preview, source)
        }
        pages
    }
    private val pageUrlCache = ConcurrentHashMap<String, String>()
    @OptIn(DirectParsersAccess::class)
    suspend fun resolvePageImageUrl(source: MangaParserSource, page: MangaPage): String {
        val cacheKey = "${source.name}:${page.id}:${page.url}"
        pageUrlCache[cacheKey]?.let {
            registerImageHost(it, source)
            return it
        }
        val parser = getParser(source)
        val resolved = withContext(Dispatchers.IO) {
            parser.getPageUrl(page)
        }
        if (resolved.isNotBlank()) {
            registerImageHost(resolved, source)
            pageUrlCache[cacheKey] = resolved
        }
        return resolved
    }
    data class MangaUpdateResult @OptIn(DirectParsersAccess::class) constructor(
        val savedManga: SavedManga,
        val freshDetails: Manga,
        val source: MangaParserSource
    )
    @OptIn(DirectParsersAccess::class)
    fun checkFavoritesForUpdates(
        favorites: List<SavedManga>,
        onProgress: ((checked: Int, total: Int) -> Unit)? = null
    ): Flow<MangaUpdateResult> = channelFlow {
        if (favorites.isEmpty()) return@channelFlow

        val total = favorites.size
        val checkedCount = java.util.concurrent.atomic.AtomicInteger(0)

        // Group by sourceName so requests to the same site are spaced out while different sources run in parallel
        val bySource = favorites.groupBy { it.sourceName }
        val semaphore = Semaphore(permits = 4) // Max 4 sources at once

        kotlinx.coroutines.coroutineScope {
            bySource.forEach { (sourceName, sourceMangaList) ->
                launch(Dispatchers.IO) {
                    semaphore.withPermit {
                        val source = runCatching { MangaParserSource.valueOf(sourceName) }.getOrNull()
                        if (source == null) {
                            sourceMangaList.forEach { onProgress?.invoke(checkedCount.incrementAndGet(), total) }
                            return@withPermit
                        }

                        for ((index, saved) in sourceMangaList.withIndex()) {
                            // Polite cooldown between consecutive requests to the SAME domain
                            if (index > 0) kotlinx.coroutines.delay(750L)

                            val outcome = runCatching {
                                val stubManga = Manga(
                                    id = saved.id,
                                    title = saved.title,
                                    altTitles = emptySet(),
                                    url = saved.url,
                                    publicUrl = saved.publicUrl,
                                    rating = -1f,
                                    contentRating = ContentRating.SAFE,
                                    coverUrl = saved.coverUrl,
                                    tags = emptySet(),
                                    state = null,
                                    authors = emptySet(),
                                    largeCoverUrl = null,
                                    description = null,
                                    chapters = null,
                                    source = source
                                )
                                getMangaDetails(source, stubManga)
                            }

                            outcome.onSuccess { freshDetails ->
                                send(
                                    MangaUpdateResult(
                                        savedManga = saved,
                                        freshDetails = freshDetails,
                                        source = source
                                    )
                                )
                            }.onFailure { err ->
                                // If this domain returns HTTP 429 (Too Many Requests), stop hitting it for the rest of this scan
                                if (err.message?.contains("429") == true) {
                                    val remaining = sourceMangaList.size - index
                                    repeat(remaining) {
                                        onProgress?.invoke(checkedCount.incrementAndGet(), total)
                                    }
                                    return@withPermit
                                }
                            }

                            onProgress?.invoke(checkedCount.incrementAndGet(), total)
                        }
                    }
                }
            }
        }
    }

    @OptIn(DirectParsersAccess::class)
    suspend fun testMangaDexConnection(): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val apiPingUrl = HttpUrl.Builder()
                .scheme("https")
                .host("api.mangadex" + ".org")
                .addPathSegment("ping")
                .build()
            val apiPingReq = Request.Builder()
                .url(apiPingUrl)
                .header("Accept", "application/json")
                .build()
            val statusCode = httpClient.newCall(apiPingReq).execute().use { resp ->
                val body = resp.body?.string().orEmpty().trimStart()
                if (!resp.isSuccessful || body.startsWith("<")) {
                    val plainText = body
                        .replace(Regex("<style[^>]*>.*?</style>", RegexOption.DOT_MATCHES_ALL), "")
                        .replace(Regex("<script[^>]*>.*?</script>", RegexOption.DOT_MATCHES_ALL), "")
                        .replace(Regex("<[^>]+>"), " ")
                        .replace(Regex("\\s+"), " ")
                        .trim()
                        .take(220)
                    throw IllegalStateException(
                        "HTTP ${resp.code} — HTML returned: $plainText"
                    )
                }
                resp.code
            }
            val results = searchManga(
                source = MangaParserSource.MANGADEX,
                query = "Naruto",
                hideNsfw = true
            )
            "Connected (HTTP $statusCode)! MangaDex parser returned ${results.size} result(s)."
        }.onFailure { err ->
            FeedbackHelper.logError("MANGADEX", "Connection test failed", err)
        }
    }

    class DohDnsResolver(private val dohEndpoint: String) : okhttp3.Dns {
        private val bootstrapClient = NetworkConfig.sharedBaseClient.newBuilder()
            .connectTimeout(6, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(6, java.util.concurrent.TimeUnit.SECONDS)
            .build()

        private val cache = java.util.concurrent.ConcurrentHashMap<String, Pair<List<java.net.InetAddress>, Long>>()

        override fun lookup(hostname: String): List<java.net.InetAddress> {
            if (hostname == "127.0.0.1" || hostname == "localhost" || hostname.all { it.isDigit() || it == '.' }) {
                return okhttp3.Dns.SYSTEM.lookup(hostname)
            }
            val now = System.currentTimeMillis()
            cache[hostname]?.let { (addrs, expiresAt) ->
                if (now < expiresAt && addrs.isNotEmpty()) return addrs
            }

            val resolved = runCatching {
                val encoded = java.net.URLEncoder.encode(hostname, "UTF-8")
                val url = "$dohEndpoint?name=$encoded&type=A"
                val req = okhttp3.Request.Builder()
                    .url(url)
                    .header("Accept", "application/dns-json")
                    .get()
                    .build()
                bootstrapClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) error("DoH HTTP ${resp.code}")
                    val body = resp.body?.string().orEmpty()
                    val regex = Regex("\"data\"\\s*:\\s*\"(\\d+\\.\\d+\\.\\d+\\.\\d+)\"")
                    regex.findAll(body)
                        .mapNotNull { m -> runCatching { java.net.InetAddress.getByName(m.groupValues[1]) }.getOrNull() }
                        .toList()
                }
            }.getOrDefault(emptyList())

            return if (resolved.isNotEmpty()) {
                cache[hostname] = resolved to (now + 5 * 60_000L)
                resolved
            } else {
                okhttp3.Dns.SYSTEM.lookup(hostname)
            }
        }
    }

    fun applyImageProxy(url: String, appSettings: AppSettings): String {
        if (!url.startsWith("http", ignoreCase = true)) return url
        return when (appSettings.imageProxyMode) {
            "WSRV_NL" -> {
                val builder = HttpUrl.Builder()
                    .scheme("https")
                    .host("wsrv" + ".nl")
                    .addQueryParameter("url", url)
                    .addQueryParameter("q", if (appSettings.dataSaverEnabled) "75" else "90")
                if (appSettings.dataSaverEnabled) {
                    builder.addQueryParameter("w", "1080")
                }
                builder.build().toString()
            }
            "CUSTOM" -> {
                val base = appSettings.customImageProxyUrl.trim().trimEnd('/')
                if (base.isBlank()) url
                else {
                    val encoded = java.net.URLEncoder.encode(url, "UTF-8")
                    "$base/?url=$encoded"
                }
            }
            else -> url
        }
    }

    private val sourceHealth = ConcurrentHashMap<String, SourceHealthRecord>()

    fun getSourceHealthSnapshot(): Map<String, SourceHealthRecord> = sourceHealth.toMap()

    fun recordSourceSuccess(sourceName: String, latencyMs: Long) {
        val now = System.currentTimeMillis()
        sourceHealth[sourceName] = SourceHealthRecord(
            sourceName = sourceName,
            lastSuccessAt = now,
            lastErrorAt = sourceHealth[sourceName]?.lastErrorAt ?: 0L,
            lastLatencyMs = latencyMs,
            consecutiveFailures = 0,
            lastErrorMessage = null
        )
    }

    fun recordSourceFailure(sourceName: String, error: Throwable) {
        val now = System.currentTimeMillis()
        val prev = sourceHealth[sourceName]
        sourceHealth[sourceName] = SourceHealthRecord(
            sourceName = sourceName,
            lastSuccessAt = prev?.lastSuccessAt ?: 0L,
            lastErrorAt = now,
            lastLatencyMs = prev?.lastLatencyMs ?: -1L,
            consecutiveFailures = (prev?.consecutiveFailures ?: 0) + 1,
            lastErrorMessage = error.message ?: error.javaClass.simpleName
        )
    }

    @OptIn(DirectParsersAccess::class)
    suspend fun probeSourceHealth(source: MangaParserSource): SourceHealthRecord = withContext(Dispatchers.IO) {
        val start = System.currentTimeMillis()
        runCatching {
            val parser = getParser(source)
            withTimeoutOrNull(12_000L) {
                parser.getList(0, SortOrder.POPULARITY, MangaListFilter.EMPTY)
            } ?: error("Timed out after 12s")
        }.fold(
            onSuccess = {
                val elapsed = System.currentTimeMillis() - start
                recordSourceSuccess(source.name, elapsed)
                sourceHealth[source.name]!!
            },
            onFailure = { err ->
                recordSourceFailure(source.name, err)
                sourceHealth[source.name]!!
            }
        )
    }

    suspend fun testDohResolution(provider: String, testHost: String = "api.mangadex.org"): Result<String> =
        withContext(Dispatchers.IO) {
            runCatching {
                val resolver: Dns = when (provider) {
                    "CLOUDFLARE" -> DohDnsResolver("https://1.1.1" + ".1/dns-query")
                    "GOOGLE" -> DohDnsResolver("https://8.8.8" + ".8/resolve")
                    "ADGUARD" -> DohDnsResolver("https://94.140.14" + ".14/dns-query")
                    "ZEROMS" -> DohDnsResolver("https://0.0.0ms" + ".dev/dns-query")
                    else -> Dns.SYSTEM
                }
                val start = System.currentTimeMillis()
                val ips = resolver.lookup(testHost)
                val elapsed = System.currentTimeMillis() - start
                if (ips.isEmpty()) error("No IP returned for $testHost")
                "Resolved $testHost → ${ips.joinToString { it.hostAddress }} (${elapsed}ms)"
            }
        }


}