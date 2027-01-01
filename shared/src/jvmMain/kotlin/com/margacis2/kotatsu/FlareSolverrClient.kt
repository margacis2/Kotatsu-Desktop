package com.margacis2.kotatsu

import kotlinx.serialization.json.*
import okhttp3.Cookie
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

data class FlareSolverrSolution(
    val userAgent: String,
    val cookies: List<Cookie>,
    val statusCode: Int
)

/**
 * Optional local FlareSolverr v1 integration (matching Suwayomi-Server architecture) for
 * solving Cloudflare challenges automatically when enabled in Settings -> Network.
 */
object FlareSolverrClient {

    private val json = Json { ignoreUnknownKeys = true }
    private val jsonType = "application/json; charset=utf-8".toMediaType()
    private val solveClient = NetworkConfig.sharedBaseClient.newBuilder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(55, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    private val hostLocks = ConcurrentHashMap<String, Any>()
    private val lastFailureMsByHost = ConcurrentHashMap<String, Long>()

    fun testConnection(flareSolverrUrl: String): Result<String> = runCatching {
        val cleanUrl = flareSolverrUrl.trim().ifBlank { "http://localhost:8191/v1" }
        val baseUri = cleanUrl.substringBeforeLast("/v1").ifBlank { cleanUrl }
        val pingReq = Request.Builder().url(baseUri).get().build()
        solveClient.newCall(pingReq).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) error("HTTP ${resp.code} from FlareSolverr")
            val parsed = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull()
            val version = parsed?.get("version")?.jsonPrimitive?.contentOrNull
            if (version != null) "Connected to FlareSolverr v$version"
            else "FlareSolverr reachable (HTTP ${resp.code})"
        }
    }

    fun isCloudflareChallenge(response: Response): Boolean {
        if (response.code !in setOf(403, 503, 429)) return false
        if (response.header("cf-mitigated")?.contains("challenge", ignoreCase = true) == true) {
            return true
        }
        val contentType = response.header("Content-Type").orEmpty()
        if (!contentType.contains("html", ignoreCase = true) && contentType.isNotBlank()) {
            return false
        }
        val snippet = runCatching { response.peekBody(4096).string() }.getOrDefault("")
        return snippet.contains("Just a moment", ignoreCase = true) ||
            snippet.contains("_cf_chl_opt", ignoreCase = true) ||
            snippet.contains("challenge-platform", ignoreCase = true) ||
            snippet.contains("cf-browser-verification", ignoreCase = true)
    }

    fun solveForUrl(targetUrl: HttpUrl, flareSolverrUrl: String): Result<FlareSolverrSolution> {
        val host = targetUrl.host.lowercase()
        val lock = hostLocks.computeIfAbsent(host) { Any() }
        synchronized(lock) {
            // If another thread just solved this host within the last 10 seconds, reuse cached cookies
            val recentOk = NetworkConfig.getClearedCookiesForHost(host).isNotEmpty() &&
                (System.currentTimeMillis() - NetworkConfig.getHostSolvedTimestamp(host) < 10_000L)
            if (recentOk) {
                return Result.success(
                    FlareSolverrSolution(
                        userAgent = NetworkConfig.getClearedUserAgent(host).orEmpty(),
                        cookies = NetworkConfig.getClearedCookiesForHost(host),
                        statusCode = 200
                    )
                )
            }

            val lastFail = lastFailureMsByHost[host] ?: 0L
            if (System.currentTimeMillis() - lastFail < 20_000L) {
                return Result.failure(IllegalStateException("FlareSolverr cooldown active for $host"))
            }

            return runCatching {
                val endpoint = flareSolverrUrl.trim().ifBlank { "http://localhost:8191/v1" }
                val payload = buildJsonObject {
                    put("cmd", "request.get")
                    put("url", targetUrl.toString())
                    put("maxTimeout", 45000)
                }.toString()

                val req = Request.Builder()
                    .url(endpoint)
                    .header("Content-Type", "application/json")
                    .post(payload.toRequestBody(jsonType))
                    .build()

                solveClient.newCall(req).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) error("FlareSolverr HTTP ${resp.code}: ${raw.take(180)}")
                    val obj = json.parseToJsonElement(raw).jsonObject
                    val status = obj["status"]?.jsonPrimitive?.contentOrNull
                    if (!status.equals("ok", ignoreCase = true)) {
                        val errMsg = obj["message"]?.jsonPrimitive?.contentOrNull ?: "Challenge solve failed"
                        error("FlareSolverr error: $errMsg")
                    }
                    val sol = obj["solution"]?.jsonObject ?: error("Missing solution object")
                    val ua = sol["userAgent"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val code = sol["status"]?.jsonPrimitive?.intOrNull ?: 200
                    val rawCookies = sol["cookies"]?.jsonArray.orEmpty()
                    val parsedCookies = rawCookies.mapNotNull { el ->
                        val cObj = el.jsonObject
                        val name = cObj["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                        val value = cObj["value"]?.jsonPrimitive?.contentOrNull ?: ""
                        val domain = (cObj["domain"]?.jsonPrimitive?.contentOrNull ?: host).trimStart('.')
                        val path = cObj["path"]?.jsonPrimitive?.contentOrNull ?: "/"
                        val expiresSec = cObj["expires"]?.jsonPrimitive?.doubleOrNull
                        val httpOnly = cObj["httpOnly"]?.jsonPrimitive?.booleanOrNull ?: false
                        val secure = cObj["secure"]?.jsonPrimitive?.booleanOrNull ?: true
                        Cookie.Builder()
                            .name(name)
                            .value(value)
                            .domain(domain)
                            .path(path)
                            .apply {
                                if (expiresSec != null && expiresSec > 0.0) {
                                    expiresAt((expiresSec * 1000.0).toLong())
                                }
                                if (httpOnly) httpOnly()
                                if (secure) secure()
                            }
                            .build()
                    }
                    NetworkConfig.storeFlareSolverrSolution(host, ua, parsedCookies)
                    FlareSolverrSolution(ua, parsedCookies, code)
                }
            }.onFailure {
                lastFailureMsByHost[host] = System.currentTimeMillis()
            }
        }
    }
}
