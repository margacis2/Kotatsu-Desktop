package com.margacis2.kotatsu

import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Response
import org.koitharu.kotatsu.parsers.DirectParsersAccess
import org.koitharu.kotatsu.parsers.InternalParsersApi
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.ParsersBundle
import org.koitharu.kotatsu.parsers.bitmap.Bitmap
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.config.MangaSourceConfig
import org.koitharu.kotatsu.parsers.core.ParsersBundleImpl
import org.koitharu.kotatsu.parsers.model.MangaSource
import org.koitharu.kotatsu.parsers.model.ParserMangaSource
import java.io.IOException
import java.util.concurrent.TimeUnit

class DesktopMangaContext : MangaLoaderContext() {

    private val defaultUserAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    // 1. In-memory CookieJar
    override val cookieJar: CookieJar = object : CookieJar {
        private val cookieStore = mutableMapOf<String, List<Cookie>>()

        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            cookieStore[url.host] = cookies
        }

        override fun loadForRequest(url: HttpUrl): List<Cookie> {
            return cookieStore[url.host].orEmpty()
        }
    }

    // 2. Main OkHttpClient wired to NetworkConfig.smartDns (DoH), dynamicProxySelector, and optional FlareSolverr
    override val httpClient: OkHttpClient = NetworkConfig.sharedBaseClient.newBuilder()
        .cookieJar(cookieJar)
        .dns(NetworkConfig.smartDns)
        .proxySelector(NetworkConfig.dynamicProxySelector)
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .addInterceptor { chain ->
        val original = chain.request()
        fun buildWithClearance(req: okhttp3.Request): okhttp3.Request {
            val isMangaDex = req.url.host.contains("mangadex", ignoreCase = true)
            val b = req.newBuilder()
            val clearedUa = NetworkConfig.getClearedUserAgent(req.url.host)
            val clearedCookies = NetworkConfig.getClearedCookiesForHost(req.url.host)
            val cf = NetworkConfig.activeClearanceCookie

            if (isMangaDex) {
                b
                    .header("User-Agent", clearedUa ?: "Kotatsu/8.0 (Windows NT 10.0; Win64; x64)")
                    .header("Accept", "application/json, text/plain, */*")
                    .header("Referer", "https://mangadex.org")
                    .header("Origin", "https://mangadex.org")
            } else {
                b
                    .header("User-Agent", clearedUa ?: defaultUserAgent)
                    .header("Accept", "application/json, text/html;q=0.9, */*;q=0.8")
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
                b.header("Cookie", joined)
            }
            return b.build()
        }

        val firstReq = buildWithClearance(original)
        var response = chain.proceed(firstReq)

        if (NetworkConfig.flareSolverrEnabled && FlareSolverrClient.isCloudflareChallenge(response)) {
            val solved = FlareSolverrClient.solveForUrl(original.url, NetworkConfig.flareSolverrUrl)
            if (solved.isSuccess) {
                response.close()
                response = chain.proceed(buildWithClearance(original))
            }
        }

        if (original.url.host.contains("mangadex", ignoreCase = true)) {
            val peek = response.peekBody(512).string().trimStart()
            if (peek.startsWith("<")) {
                throw IOException(
                    "MangaDex returned HTML [HTTP ${response.code}] — Browser verification active."
                )
            }
        }
        response
    }
        .build()

    // 3. The bundle containing all built-in Kotatsu manga parsers
    @OptIn(InternalParsersApi::class, DirectParsersAccess::class)
    override val parsers: ParsersBundle = ParsersBundleImpl

    override fun getDefaultUserAgent(): String = defaultUserAgent

    // 4. Default configuration provider for each manga source
    // Apply verified domain migration overrides only where upstream default is blocked/stale.
    private val domainOverrides = mapOf(
        "TOPCOMICPORNO" to "topcomicporno.com"
    )

    override fun getConfig(source: MangaSource): MangaSourceConfig {
        return object : MangaSourceConfig {
            @Suppress("UNCHECKED_CAST")
            override fun <T> get(key: ConfigKey<T>): T {
                if (key is ConfigKey.Domain) {
                    domainOverrides[source.name]?.let { return it as T }
                }
                return key.defaultValue
            }
        }
    }

    // 5. JavaScript evaluation stubs
    override suspend fun evaluateJs(script: String): String? = null

    override suspend fun evaluateJs(
        baseUrl: String,
        script: String,
        timeout: Long
    ): String? = null

    // 6. Image unscrambling stubs
    override fun redrawImageResponse(
        response: Response,
        redraw: (image: Bitmap) -> Bitmap
    ): Response = response

    override fun createBitmap(width: Int, height: Int): Bitmap {
        throw NotImplementedError("Bitmap unscrambling not yet implemented on Desktop")
    }

    fun createParser(source: ParserMangaSource) = newParserInstance(source)
}
