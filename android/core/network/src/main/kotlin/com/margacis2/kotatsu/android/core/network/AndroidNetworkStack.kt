package com.margacis2.kotatsu.android.core.network

import android.app.ActivityManager
import android.content.Context
import coil3.ImageLoader
import coil3.disk.DiskCache
import coil3.memory.MemoryCache
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import com.margacis2.kotatsu.android.core.common.AndroidSettings
import com.margacis2.kotatsu.android.core.database.KotatsuAndroidDatabase
import com.margacis2.kotatsu.android.core.database.StoredCookieRecord
import com.margacis2.kotatsu.companion.core.CompanionCrypto
import com.margacis2.kotatsu.companion.core.RemoteUrlSecurityValidator
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.dnsoverhttps.DnsOverHttps
import okio.Path.Companion.toOkioPath
import java.io.File
import java.io.IOException
import java.net.*
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

class AndroidNetworkStack(
    private val context: Context,
    private val db: KotatsuAndroidDatabase
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val memoryCookies = ConcurrentHashMap<String, MutableList<Cookie>>()
    private val clearedUaByHost = ConcurrentHashMap<String, String>()
    private val solvedAtByHost = ConcurrentHashMap<String, Long>()
    private val hostLocks = ConcurrentHashMap<String, Any>()
    private val pinnedClients = ConcurrentHashMap<String, OkHttpClient>()
    private val hostDnsOverride = ConcurrentHashMap<String, String>()
    private val dnsRotationOrder = listOf("CLOUDFLARE", "GOOGLE", "ADGUARD", "SYSTEM")

    /**
     * Optional hook wired by AndroidMangaRepository so image requests (Coil covers, reader pages,
     * and downloads) apply parser.getRequestHeaders() and parser.intercept() without creating a
     * circular Gradle dependency or recursion through [okHttpClient].
     */
    @Volatile
    var imageRequestHook: ((Interceptor.Chain) -> Response)? = null

    private val bootstrapClient by lazy {
        sharedPoolClient.newBuilder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .build()
    }

    private val cloudflareDoh: Dns by lazy {
        DnsOverHttps.Builder()
            .client(bootstrapClient)
            .url("https://cloudflare-dns.com/dns-query".toHttpUrl())
            .bootstrapDnsHosts(InetAddress.getByName("1.1.1.1"), InetAddress.getByName("1.0.0.1"))
            .includeIPv6(false)
            .build()
    }

    private val googleDoh: Dns by lazy {
        DnsOverHttps.Builder()
            .client(bootstrapClient)
            .url("https://dns.google/dns-query".toHttpUrl())
            .bootstrapDnsHosts(InetAddress.getByName("8.8.8.8"), InetAddress.getByName("8.8.4.4"))
            .includeIPv6(false)
            .build()
    }

    private val adguardDoh: Dns by lazy {
        DnsOverHttps.Builder()
            .client(bootstrapClient)
            .url("https://dns.adguard-dns.com/dns-query".toHttpUrl())
            .bootstrapDnsHosts(InetAddress.getByName("94.140.14.14"), InetAddress.getByName("94.140.15.15"))
            .includeIPv6(false)
            .build()
    }

    fun getHostDnsProvider(hostname: String): String? =
        hostDnsOverride[hostname.trim().lowercase()]

    fun clearHostDnsCache() {
        hostDnsOverride.clear()
    }

    private fun orderedDnsCandidates(host: String): List<String> {
        val preferred = hostDnsOverride[host]
            ?: db.settings.value.dohProvider.trim().uppercase().ifBlank { "SYSTEM" }
        return buildList {
            add(preferred)
            dnsRotationOrder.forEach { if (it != preferred) add(it) }
        }
    }

    private fun rotateHostDns(hostname: String): String? {
        val host = hostname.trim().lowercase()
        if (host.isBlank() || host == "127.0.0.1" || host == "localhost" || host.all { it.isDigit() || it == '.' }) {
            return null
        }
        val current = hostDnsOverride[host]
            ?: db.settings.value.dohProvider.trim().uppercase().ifBlank { "SYSTEM" }
        val idx = dnsRotationOrder.indexOf(current)
        val next = dnsRotationOrder[(idx + 1).mod(dnsRotationOrder.size)]
        hostDnsOverride[host] = next
        return next
    }

    private fun lookupWithProvider(provider: String, hostname: String): List<InetAddress> {
        return when (provider) {
            "CLOUDFLARE" -> cloudflareDoh.lookup(hostname)
            "GOOGLE" -> googleDoh.lookup(hostname)
            "ADGUARD" -> adguardDoh.lookup(hostname)
            else -> Dns.SYSTEM.lookup(hostname)
        }
    }

    val smartDns: Dns = Dns { hostname ->
        val host = hostname.trim().lowercase()
        if (host == "127.0.0.1" || host == "localhost" || host.all { it.isDigit() || it == '.' }) {
            return@Dns Dns.SYSTEM.lookup(hostname)
        }
        val candidates = orderedDnsCandidates(host)
        var lastError: UnknownHostException? = null
        for (provider in candidates) {
            try {
                val addrs = lookupWithProvider(provider, hostname)
                if (addrs.isNotEmpty()) {
                    // Pin the winning DNS provider per host so subsequent loads are faster
                    hostDnsOverride[host] = provider
                    return@Dns addrs
                }
            } catch (e: UnknownHostException) {
                lastError = e
            } catch (e: IOException) {
                lastError = UnknownHostException("DNS lookup failed via $provider for $hostname: ${e.message}").apply { initCause(e) }
            } catch (e: Exception) {
                lastError = UnknownHostException("DNS lookup error via $provider for $hostname").apply { initCause(e) }
            }
        }
        throw lastError ?: UnknownHostException("Unable to resolve host $hostname via any DNS provider")
    }

    val dynamicProxySelector: ProxySelector = object : ProxySelector() {
        override fun select(uri: URI?): List<Proxy> {
            val s = db.settings.value
            if (!s.proxyEnabled || s.proxyHost.isBlank() || s.proxyPort !in 1..65535) {
                return listOf(Proxy.NO_PROXY)
            }
            val type = if (s.proxyType.equals("SOCKS", ignoreCase = true)) Proxy.Type.SOCKS else Proxy.Type.HTTP
            return listOf(Proxy(type, InetSocketAddress(s.proxyHost.trim(), s.proxyPort)))
        }

        override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) = Unit
    }

    val cookieJar: CookieJar = object : CookieJar {
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            if (cookies.isEmpty()) return
            val host = url.host.lowercase()
            val list = memoryCookies.getOrPut(host) { loadPersistedCookies(host).toMutableList() }
            synchronized(list) {
                cookies.forEach { c ->
                    list.removeAll { it.name == c.name }
                    list.add(c)
                }
                val records = list.map {
                    StoredCookieRecord(it.name, it.value, it.domain, it.path, it.expiresAt)
                }
                db.saveHostCookies(host, records, clearedUaByHost[host].orEmpty())
            }
        }

        override fun loadForRequest(url: HttpUrl): List<Cookie> {
            val host = url.host.lowercase()
            val now = System.currentTimeMillis()
            val list = memoryCookies.getOrPut(host) { loadPersistedCookies(host).toMutableList() }
            return synchronized(list) {
                list.removeAll { it.expiresAt < now }
                list.toList()
            }
        }
    }

    private fun loadPersistedCookies(host: String): List<Cookie> {
        val (records, ua) = db.loadHostCookies(host)
        if (ua.isNotBlank()) clearedUaByHost[host] = ua
        return records.mapNotNull { rec ->
            runCatching {
                Cookie.Builder()
                    .name(rec.name)
                    .value(rec.value)
                    .domain(rec.domain.ifBlank { host })
                    .path(rec.path.ifBlank { "/" })
                    .expiresAt(rec.expiresAt)
                    .build()
            }.getOrNull()
        }
    }

        val okHttpClient: OkHttpClient = OkHttpClient.Builder()
        .cookieJar(cookieJar)
        .dns(smartDns)
        .proxySelector(dynamicProxySelector)
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(35, TimeUnit.SECONDS)
        .writeTimeout(25, TimeUnit.SECONDS)
        .addInterceptor { chain ->
            val original = chain.request()
            NetworkSecurityValidator.validateRemoteHttpUrlOrThrowIo(original.url, allowPrivateLan = false)
            fun decorate(req: Request): Request {
                val s = db.settings.value
                val host = req.url.host.lowercase()
                val isMangaDex = host.contains("mangadex")
                val b = req.newBuilder()
                val ua = clearedUaByHost[host]
                    ?: if (isMangaDex) "Kotatsu/8.0 (Android ${android.os.Build.VERSION.RELEASE})" else s.customUserAgent
                if (req.header("User-Agent") == null) b.header("User-Agent", ua)
                if (isMangaDex) {
                    b.header("Accept", "application/json, text/plain, */*")
                    if (req.header("Referer") == null) b.header("Referer", "https://mangadex.org")
                    if (req.header("Origin") == null) b.header("Origin", "https://mangadex.org")
                } else {
                    if (req.header("Accept") == null) b.header("Accept", "application/json, text/html;q=0.9, */*;q=0.8")
                    if (req.header("Referer") == null) b.header("Referer", "${req.url.scheme}://$host/")
                }
                val cf = s.cfClearanceCookie.trim()
                if (cf.isNotBlank() && req.header("Cookie").isNullOrBlank()) {
                    b.header("Cookie", if (cf.contains("=")) cf else "cf_clearance=$cf")
                }
                return b.build()
            }

            fun followValidatedRedirects(initialReq: Request, initialResp: Response): Response {
                var resp = initialResp
                var hops = 0
                while (resp.isRedirect && hops < 8) {
                    val loc = resp.header("Location")?.trim()
                    if (loc.isNullOrBlank()) break
                    val prevReq = resp.request
                    val resolved = prevReq.url.resolve(loc) ?: run {
                        resp.close()
                        throw RemoteUrlSecurityValidator.NetworkSecurityBlockedException("Blocked malformed redirect target.")
                    }
                    NetworkSecurityValidator.validateRemoteHttpUrlOrThrowIo(resolved, allowPrivateLan = false)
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
                    resp = chain.proceed(decorate(nb.build()))
                    hops++
                }
                if (resp.isRedirect) {
                    resp.close()
                    throw RemoteUrlSecurityValidator.NetworkSecurityBlockedException("Blocked excessive HTTP redirects.")
                }
                return resp
            }

            var response = try {
                followValidatedRedirects(original, chain.proceed(decorate(original)))
            } catch (io: IOException) {
                val isDnsOrConn = io is UnknownHostException || io is ConnectException || io is SocketTimeoutException
                val isIdempotent = original.method.equals("GET", ignoreCase = true) || original.method.equals("HEAD", ignoreCase = true)
                if (isDnsOrConn && isIdempotent && io !is RemoteUrlSecurityValidator.NetworkSecurityBlockedException) {
                    val rotated = rotateHostDns(original.url.host)
                    if (rotated != null) {
                        followValidatedRedirects(original, chain.proceed(decorate(original)))
                    } else {
                        throw io
                    }
                } else {
                    throw io
                }
            }
            val contentLen = response.header("Content-Length")?.trim()?.toLongOrNull()
            if (contentLen != null && contentLen > NetworkSecurityValidator.MAX_REMOTE_RESPONSE_BYTES) {
                response.close()
                throw RemoteUrlSecurityValidator.NetworkSecurityBlockedException("Blocked oversized remote response ($contentLen bytes).")
            }
            val s = db.settings.value
            if (isCloudflareChallenge(response)) {
                val solved = if (s.flareSolverrEnabled && solveWithFlareSolverr(original.url, s.flareSolverrUrl)) {
                    true
                } else {
                    tryWebViewChallenge(original.url, allowInteractiveUi = false)
                }
                if (solved) {
                    response.close()
                    response = followValidatedRedirects(original, chain.proceed(decorate(original)))
                }
            }
            response
        }
        .addNetworkInterceptor { chain ->
            val conn = chain.connection()
            val remoteAddr = conn?.socket()?.inetAddress
            if (remoteAddr != null && !db.settings.value.proxyEnabled && NetworkSecurityValidator.isPrivateOrLocalAddress(remoteAddr)) {
                throw RemoteUrlSecurityValidator.NetworkSecurityBlockedException("Blocked untrusted connection to local/private network IP.")
            }
            chain.proceed(chain.request())
        }
        .build()

    val imageHttpClient: OkHttpClient = OkHttpClient.Builder()
        .connectionPool(okHttpClient.connectionPool)
        .dispatcher(okHttpClient.dispatcher)
        .cookieJar(cookieJar)
        .dns(smartDns)
        .proxySelector(dynamicProxySelector)
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(35, TimeUnit.SECONDS)
        .writeTimeout(25, TimeUnit.SECONDS)
        .addInterceptor { chain ->
            NetworkSecurityValidator.validateRemoteHttpUrlOrThrowIo(chain.request().url, allowPrivateLan = false)
            val validatingChain = object : Interceptor.Chain by chain {
                override fun proceed(request: Request): Response {
                    NetworkSecurityValidator.validateRemoteHttpUrlOrThrowIo(request.url, allowPrivateLan = false)
                    return chain.proceed(request)
                }
            }
            val hook = imageRequestHook
            fun executeOne(targetChain: Interceptor.Chain): Response = if (hook != null) {
                hook(targetChain)
            } else {
                val original = targetChain.request()
                val s = db.settings.value
                val host = original.url.host.lowercase()
                val b = original.newBuilder()
                if (original.header("User-Agent") == null) b.header("User-Agent", clearedUaByHost[host] ?: s.customUserAgent)
                if (original.header("Referer") == null) b.header("Referer", "${original.url.scheme}://$host/")
                targetChain.proceed(b.build())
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
                        throw RemoteUrlSecurityValidator.NetworkSecurityBlockedException("Blocked malformed image redirect target.")
                    }
                    NetworkSecurityValidator.validateRemoteHttpUrlOrThrowIo(resolved, allowPrivateLan = false)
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
                    resp = executeOne(hopChain)
                    hops++
                }
                if (resp.isRedirect) {
                    resp.close()
                    throw RemoteUrlSecurityValidator.NetworkSecurityBlockedException("Blocked excessive image HTTP redirects.")
                }
                return resp
            }

            var response = followImageRedirects(executeOne(validatingChain))
            val imgLen = response.header("Content-Length")?.trim()?.toLongOrNull()
            if (imgLen != null && imgLen > NetworkSecurityValidator.MAX_REMOTE_RESPONSE_BYTES) {
                response.close()
                throw RemoteUrlSecurityValidator.NetworkSecurityBlockedException("Blocked oversized remote image response ($imgLen bytes).")
            }
            val s = db.settings.value
            if (isCloudflareChallenge(response)) {
                val reqUrl = chain.request().url
                val solved = if (s.flareSolverrEnabled && solveWithFlareSolverr(reqUrl, s.flareSolverrUrl)) {
                    true
                } else {
                    tryWebViewChallenge(reqUrl, allowInteractiveUi = false)
                }
                if (solved) {
                    response.close()
                    response = followImageRedirects(executeOne(validatingChain))
                }
            }
            response
        }
        .addNetworkInterceptor { chain ->
            val conn = chain.connection()
            val remoteAddr = conn?.socket()?.inetAddress
            if (remoteAddr != null && !db.settings.value.proxyEnabled && NetworkSecurityValidator.isPrivateOrLocalAddress(remoteAddr)) {
                throw RemoteUrlSecurityValidator.NetworkSecurityBlockedException("Blocked untrusted image request to local/private network IP.")
            }
            chain.proceed(chain.request())
        }
        .build()

    fun buildCoilImageLoader(): ImageLoader {
        val plan = com.margacis2.kotatsu.android.core.common.AndroidHardwareDetector.buildExecutionPlan(
            context = context,
            settings = db.settings.value
        )
        val memBytes = (plan.imageMemoryCacheMb.toLong().coerceIn(16L, 256L)) * 1024L * 1024L
        val diskBytes = (plan.imageDiskCacheMb.toLong().coerceIn(64L, 1024L)) * 1024L * 1024L

        val cacheDir = File(context.cacheDir, "kotatsu_image_cache").apply { mkdirs() }
        // Disable OkHttp's own HTTP disk cache on the Coil copy so images aren't cached twice
        // on disk while preserving imageRequestHook, smartDns, and security interceptors.
        val coilHttpClient = imageHttpClient.newBuilder()
            .cache(null)
            .build()
        return ImageLoader.Builder(context.applicationContext)
            .components {
                add(OkHttpNetworkFetcherFactory(callFactory = { coilHttpClient }))
            }
            .memoryCache {
                MemoryCache.Builder()
                    .maxSizeBytes(memBytes)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(cacheDir.toOkioPath())
                    .maxSizeBytes(diskBytes)
                    .build()
            }
            .build()
    }

    fun pinnedClientForFingerprint(fingerprintSha256: String): OkHttpClient {
        val norm = fingerprintSha256.trim().lowercase()
        return pinnedClients.getOrPut(norm) {
            val sslCtx = CompanionCrypto.buildPinnedSslContext(norm)
            val tm = CompanionCrypto.buildPinnedTrustManager(norm)
            sharedPoolClient.newBuilder()
                .sslSocketFactory(sslCtx.socketFactory, tm)
                .hostnameVerifier { _, session ->
                    val peerCert = runCatching { session.peerCertificates.firstOrNull() as? X509Certificate }.getOrNull()
                    peerCert != null && CompanionCrypto.constantTimeEquals(
                        CompanionCrypto.certificateFingerprintSha256(peerCert),
                        norm
                    )
                }
                .connectTimeout(6, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
                .build()
        }
    }

    fun applyImageProxy(url: String, settings: AndroidSettings = db.settings.value): String {
        if (!url.startsWith("http", ignoreCase = true)) return url
        return when (settings.imageProxyMode) {
            "WSRV_NL" -> {
                HttpUrl.Builder()
                    .scheme("https")
                    .host("wsrv.nl")
                    .addQueryParameter("url", url)
                    .addQueryParameter("q", if (settings.dataSaverEnabled) "72" else "90")
                    .apply { if (settings.dataSaverEnabled) addQueryParameter("w", "1080") }
                    .build()
                    .toString()
            }
            "CUSTOM" -> {
                val base = settings.customImageProxyUrl.trim().trimEnd('/')
                if (base.isBlank()) url
                else "$base/?url=${URLEncoder.encode(url, "UTF-8")}"
            }
            else -> url
        }
    }

    fun clearAllHostCookies() {
        memoryCookies.clear()
        clearedUaByHost.clear()
        solvedAtByHost.clear()
        db.clearSourceCookies()
    }

    fun testFlareSolverr(endpointUrl: String): Result<String> = runCatching {
        val clean = endpointUrl.trim().ifBlank { "http://localhost:8191/v1" }
        val base = clean.substringBeforeLast("/v1").ifBlank { clean }
        val req = Request.Builder().url(base).get().build()
        bootstrapClient.newBuilder().connectTimeout(8, TimeUnit.SECONDS).readTimeout(10, TimeUnit.SECONDS).build()
            .newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("HTTP ${resp.code}")
                "FlareSolverr reachable (HTTP ${resp.code})"
            }
    }

    fun saveWebViewCookies(url: HttpUrl, rawCookieHeader: String, userAgent: String) {
        val host = url.host.lowercase()
        if (userAgent.isNotBlank()) clearedUaByHost[host] = userAgent
        val parsed = rawCookieHeader.split(';')
            .mapNotNull { part ->
                val eq = part.indexOf('=')
                if (eq <= 0) return@mapNotNull null
                val name = part.substring(0, eq).trim()
                val value = part.substring(eq + 1).trim()
                if (name.isBlank()) return@mapNotNull null
                runCatching {
                    Cookie.Builder()
                        .name(name)
                        .value(value)
                        .domain(host)
                        .path("/")
                        .expiresAt(System.currentTimeMillis() + 7L * 24 * 60 * 60 * 1000)
                        .build()
                }.getOrNull()
            }
        if (parsed.isNotEmpty()) {
            cookieJar.saveFromResponse(url, parsed)
            solvedAtByHost[host] = System.currentTimeMillis()
        }
    }

    fun tryWebViewChallenge(targetUrl: HttpUrl, allowInteractiveUi: Boolean = true): Boolean {
        val host = targetUrl.host.lowercase()
        val ua = clearedUaByHost[host] ?: db.settings.value.customUserAgent
        return WebViewChallengeCoordinator.attemptResolveBlocking(
            context = context,
            targetUrl = targetUrl,
            userAgent = ua,
            allowInteractiveUi = allowInteractiveUi
        ) { rawCookies, effectiveUa ->
            saveWebViewCookies(targetUrl, rawCookies, effectiveUa)
        }
    }

    fun tryResolveChallenge(urlStr: String, allowInteractiveUi: Boolean = true): Boolean {
        val parsed = runCatching { urlStr.toHttpUrl() }.getOrNull() ?: return false
        val s = db.settings.value
        if (s.flareSolverrEnabled && solveWithFlareSolverr(parsed, s.flareSolverrUrl)) return true
        return tryWebViewChallenge(parsed, allowInteractiveUi = allowInteractiveUi)
    }

    fun isCloudflareChallenge(response: Response): Boolean {
        if (response.code !in setOf(403, 503, 429)) return false
        if (response.header("cf-mitigated")?.contains("challenge", ignoreCase = true) == true) return true
        val cType = response.header("Content-Type").orEmpty()
        if (!cType.contains("html", ignoreCase = true) && cType.isNotBlank()) return false
        val body = runCatching { response.peekBody(4096).string() }.getOrDefault("")
        return body.contains("Just a moment...", ignoreCase = true) ||
            body.contains("cf-chl-", ignoreCase = true) ||
            body.contains("challenge-platform", ignoreCase = true) ||
            body.contains("hcaptcha", ignoreCase = true) ||
            body.contains("turnstile", ignoreCase = true) ||
            body.contains("verify you are human", ignoreCase = true)
    }

    private fun solveWithFlareSolverr(targetUrl: HttpUrl, endpointUrl: String): Boolean {
        val host = targetUrl.host.lowercase()
        val lock = hostLocks.computeIfAbsent(host) { Any() }
        synchronized(lock) {
            val prevSolved = solvedAtByHost[host] ?: 0L
            if (System.currentTimeMillis() - prevSolved < 10_000L && !memoryCookies[host].isNullOrEmpty()) {
                return true
            }
            val clean = endpointUrl.trim().ifBlank { "http://localhost:8191/v1" }
            val bodyJson = """{"cmd":"request.get","url":"${targetUrl.toString().replace("\"", "\\\"")}","maxTimeout":45000}"""
            val req = Request.Builder()
                .url(clean)
                .post(bodyJson.toRequestBody(jsonMedia))
                .build()
            return runCatching {
                bootstrapClient.newBuilder()
                    .connectTimeout(10, TimeUnit.SECONDS)
                    .readTimeout(55, TimeUnit.SECONDS)
                    .build()
                    .newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) return false
                        val obj = json.parseToJsonElement(resp.body.string()).jsonObject
                        if (!obj["status"]?.jsonPrimitive?.content.equals("ok", ignoreCase = true)) return false
                        val sol = obj["solution"]?.jsonObject ?: return false
                        val ua = sol["userAgent"]?.jsonPrimitive?.content.orEmpty()
                        if (ua.isNotBlank()) clearedUaByHost[host] = ua
                        val arr = sol["cookies"]?.jsonArray.orEmpty()
                        val cookies = arr.mapNotNull { el ->
                            val o = el.jsonObject
                            val name = o["name"]?.jsonPrimitive?.content ?: return@mapNotNull null
                            val value = o["value"]?.jsonPrimitive?.content ?: ""
                            Cookie.Builder().name(name).value(value).domain(host).path("/").build()
                        }
                        if (cookies.isNotEmpty()) {
                            memoryCookies[host] = cookies.toMutableList()
                            val records = cookies.map { StoredCookieRecord(it.name, it.value, it.domain, it.path, it.expiresAt) }
                            db.saveHostCookies(host, records, ua)
                        }
                        solvedAtByHost[host] = System.currentTimeMillis()
                        true
                    }
            }.getOrDefault(false)
        }
    }

    companion object {
        /**
         * Shared base OkHttpClient providing one unified Dispatcher thread pool and
         * ConnectionPool across Android networking, AI downloads, translators, and Cloud Sync.
         */
        val sharedPoolClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectionPool(ConnectionPool(8, 5, TimeUnit.MINUTES))
                .build()
        }

        @Volatile
        private var instance: AndroidNetworkStack? = null

        fun getInstance(context: Context, db: KotatsuAndroidDatabase = KotatsuAndroidDatabase.getInstance(context)): AndroidNetworkStack =
            instance ?: synchronized(this) {
                instance ?: AndroidNetworkStack(context.applicationContext, db).also { instance = it }
            }
    }
}
