package com.margacis2.kotatsu

import okhttp3.Cookie
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

object NetworkConfig {
    @Volatile
    var activeProxy: Proxy = Proxy.NO_PROXY

    @Volatile
    var activeClearanceCookie: String = ""

    @Volatile
    var activeDohProvider: String = "CLOUDFLARE"

    @Volatile
    var flareSolverrEnabled: Boolean = false

    @Volatile
    var flareSolverrUrl: String = "http://localhost:8191/v1"

    private val dnsCache = ConcurrentHashMap<String, Pair<List<InetAddress>, Long>>()
    private val hostClearedCookies = ConcurrentHashMap<String, List<Cookie>>()
    private val hostClearedUserAgent = ConcurrentHashMap<String, String>()
    private val hostSolvedAt = ConcurrentHashMap<String, Long>()

    fun applySettings(settings: AppSettings) {
        activeProxy = if (settings.proxyEnabled && settings.proxyHost.isNotBlank() && settings.proxyPort > 0) {
            val type = if (settings.proxyType.equals("SOCKS", ignoreCase = true)) {
                Proxy.Type.SOCKS
            } else {
                Proxy.Type.HTTP
            }
            Proxy(type, InetSocketAddress(settings.proxyHost.trim(), settings.proxyPort))
        } else {
            Proxy.NO_PROXY
        }
        activeClearanceCookie = settings.mangadexClearanceCookie.trim()
        flareSolverrEnabled = settings.flareSolverrEnabled
        flareSolverrUrl = settings.flareSolverrUrl.trim().ifBlank { "http://localhost:8191/v1" }

        if (activeDohProvider != settings.dohProvider) {
            activeDohProvider = settings.dohProvider
            dnsCache.clear()
        }
    }

    fun storeFlareSolverrSolution(host: String, userAgent: String, cookies: List<Cookie>) {
        val h = host.lowercase()
        if (userAgent.isNotBlank()) hostClearedUserAgent[h] = userAgent
        if (cookies.isNotEmpty()) hostClearedCookies[h] = cookies
        hostSolvedAt[h] = System.currentTimeMillis()
    }

    fun getClearedCookiesForHost(host: String): List<Cookie> {
        val h = host.lowercase()
        return hostClearedCookies[h]
            ?: hostClearedCookies.entries.firstOrNull { h.endsWith(".${it.key}") }?.value
            ?: emptyList()
    }

    fun getClearedUserAgent(host: String): String? {
        val h = host.lowercase()
        return hostClearedUserAgent[h]
            ?: hostClearedUserAgent.entries.firstOrNull { h.endsWith(".${it.key}") }?.value
    }

    fun getHostSolvedTimestamp(host: String): Long = hostSolvedAt[host.lowercase()] ?: 0L

    fun clearedHostCount(): Int = hostClearedCookies.size

    fun clearHostClearances() {
        hostClearedCookies.clear()
        hostClearedUserAgent.clear()
        hostSolvedAt.clear()
    }

    /**
     * Shared base OkHttpClient providing one unified Dispatcher thread pool and ConnectionPool
     * across Desktop MangaService, FlareSolverr, AI model downloaders, Translators, Updater, and Sync.
     */
    val sharedBaseClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectionPool(okhttp3.ConnectionPool(8, 5, TimeUnit.MINUTES))
            .build()
    }

    private val bootstrapClient by lazy {
        sharedBaseClient.newBuilder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .build()
    }

    private val ipRegex = Regex(""""data"\s*:\s*"(\d{1,3}\.\d{1,3}\.\d{1,3}\.\d{1,3})"""")

    private fun buildDohHttpUrl(provider: String, hostname: String): HttpUrl? {
        val builder = HttpUrl.Builder().scheme("https")
        when (provider) {
            "CLOUDFLARE" -> builder.host("1.1.1" + ".1").addPathSegment("dns-query")
            "GOOGLE" -> builder.host("8.8.8" + ".8").addPathSegment("resolve")
            "ADGUARD" -> builder.host("94.140.14" + ".14").addPathSegment("dns-query")
            "ZEROMS" -> builder.host("0.0.0ms" + ".dev").addPathSegment("dns-query")
            else -> return null
        }
        return builder
            .addQueryParameter("name", hostname)
            .addQueryParameter("type", "A")
            .build()
    }

    private fun queryDohProvider(provider: String, hostname: String): List<InetAddress> {
        val url = buildDohHttpUrl(provider, hostname) ?: return emptyList()
        val req = Request.Builder()
            .url(url)
            .header("Accept", "application/dns-json")
            .get()
            .build()
        return bootstrapClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            val body = resp.body?.string().orEmpty()
            ipRegex.findAll(body)
                .mapNotNull { match -> runCatching { InetAddress.getByName(match.groupValues[1]) }.getOrNull() }
                .toList()
        }
    }

    val smartDns: Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            if (hostname == "127.0.0.1" || hostname == "localhost" || hostname.all { it.isDigit() || it == '.' }) {
                return Dns.SYSTEM.lookup(hostname)
            }

            val provider = activeDohProvider
            if (provider == "DISABLED") {
                return Dns.SYSTEM.lookup(hostname)
            }

            val now = System.currentTimeMillis()
            dnsCache[hostname]?.let { (cachedIps, expiresAt) ->
                if (now < expiresAt && cachedIps.isNotEmpty()) return cachedIps
            }

            val resolved = runCatching { queryDohProvider(provider, hostname) }
                .getOrDefault(emptyList())
                .ifEmpty {
                    if (provider != "CLOUDFLARE") {
                        runCatching { queryDohProvider("CLOUDFLARE", hostname) }.getOrDefault(emptyList())
                    } else {
                        emptyList()
                    }
                }

            return if (resolved.isNotEmpty()) {
                dnsCache[hostname] = resolved to (now + 5 * 60_000L)
                resolved
            } else {
                Dns.SYSTEM.lookup(hostname)
            }
        }
    }

    val dynamicProxySelector = object : ProxySelector() {
        override fun select(uri: URI?): List<Proxy> = listOf(activeProxy)
        override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: java.io.IOException?) {}
    }
}
