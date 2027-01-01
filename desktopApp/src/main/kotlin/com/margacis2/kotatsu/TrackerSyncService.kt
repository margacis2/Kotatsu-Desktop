package com.margacis2.kotatsu

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URLEncoder
import java.time.Instant
import java.util.concurrent.TimeUnit

data class TrackerSearchHit(
    val trackerId: String,
    val remoteSeriesId: String,
    val title: String,
    val coverUrl: String?,
    val totalChapters: Int?,
    val siteUrl: String
)

data class MangaBakaTokenBundle(
    val accessToken: String,
    val refreshToken: String,
    val expiresAt: Long // Epoch seconds
)

data class MalTokenBundle(
    val accessToken: String,
    val refreshToken: String,
    val expiresAt: Long,
    val username: String
)

data class KitsuTokenBundle(
    val accessToken: String,
    val refreshToken: String,
    val username: String
)

data class MangaUpdatesSessionBundle(
    val sessionToken: String,
    val username: String
)

object TrackerSyncService {

    private const val ANILIST_OAUTH_AUTHORIZE_URL = "https://" + "anilist.co" + "/api/v2/oauth/authorize"
    private const val ANILIST_CLIENT_ID = "58848"
    private const val ANILIST_GRAPHQL_URL = "https://" + "graphql.anilist.co"
    private const val MANGABAKA_API_BASE = "https://" + "api.mangabaka.org/v2"
    private const val MANGABAKA_OAUTH_AUTHORIZE_URL = "https://" + "mangabaka.org" + "/auth/oauth2/authorize"
    private const val MANGABAKA_OAUTH_TOKEN_URL = "https://" + "mangabaka.org" + "/auth/oauth2/token"
    private const val MANGABAKA_CLIENT_ID = "iendkHMjyIYUpFHzYIJPLpxZguQeEiIk"
    private const val MAL_AUTH_BASE = "https://myanimelist.net"
    private const val MAL_API_BASE = "https://api.myanimelist.net/v2"
    private const val JIKAN_API_BASE = "https://api.jikan.moe/v4"
    private const val KITSU_BASE = "https://kitsu.app"
    private const val KITSU_VND_JSON = "application/vnd.api+json"
    private const val MANGAUPDATES_API_BASE = "https://api.mangaupdates.com/v1"
    private const val MU_USER_AGENT = "Kotatsu-Redo-Fork/${FeedbackHelper.APP_VERSION} (+https://github.com/margacis2/Kotatsu-Desktop)"

    private val client = NetworkConfig.sharedBaseClient.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    private val json = Json { ignoreUnknownKeys = true }
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val kitsuMediaType = "$KITSU_VND_JSON; charset=utf-8".toMediaType()
    private val mbRefreshMutex = Mutex()
    private val malRefreshMutex = Mutex()
    private val kitsuRefreshMutex = Mutex()

    // --- 1. VERIFY TOKENS & OAUTH LOGIN ---

    suspend fun verifyAniListToken(token: String): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val payload = buildJsonObject {
                put("query", "query { Viewer { id name } }")
            }.toString()

            val req = Request.Builder()
                .url(ANILIST_GRAPHQL_URL)
                .header("Authorization", "Bearer ${token.trim()}")
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .post(payload.toRequestBody(jsonMediaType))
                .build()

            client.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) error("AniList HTTP ${resp.code}")
                val viewer = json.parseToJsonElement(body).jsonObject["data"]
                    ?.jsonObject?.get("Viewer")?.jsonObject
                    ?: error("Invalid AniList token")
                viewer["name"]?.jsonPrimitive?.content ?: "Connected"
            }
        }
    }

    suspend fun loginAniListOAuth(
        openBrowser: (String) -> Unit
    ): Result<Pair<String, String>> = withContext(Dispatchers.IO) {
        runCatching {
            val tokenDeferred = kotlinx.coroutines.CompletableDeferred<String>()
            val nonceBytes = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
            val callbackNonce = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(nonceBytes)
            val server = com.sun.net.httpserver.HttpServer.create(
                java.net.InetSocketAddress(java.net.InetAddress.getByName("127.0.0.1"), 43822),
                0
            )

            // 1. Browser hits /callback#access_token=... -> JS extracts hash and POSTs with per-session SOP nonce
            server.createContext("/callback") { exchange ->
                val html = """
                    <!DOCTYPE html>
                    <html>
                    <body style="font-family:sans-serif;background:#121212;color:#eee;text-align:center;padding-top:60px;">
                        <h2 id="msg">Completing AniList login...</h2>
                        <script>
                            const p = new URLSearchParams(window.location.hash.substring(1));
                            const t = p.get('access_token');
                            const nonce = '$callbackNonce';
                            if (t) {
                                fetch('/token', {
                                    method: 'POST',
                                    headers: { 'Content-Type': 'application/json' },
                                    body: JSON.stringify({ access_token: t, nonce: nonce })
                                }).then(r => {
                                    document.getElementById('msg').innerText = r.ok
                                        ? 'Connected to Kotatsu-Redo (Fork)! You can close this tab.'
                                        : 'AniList login verification failed.';
                                });
                            } else {
                                fetch('/token', {
                                    method: 'POST',
                                    headers: { 'Content-Type': 'application/json' },
                                    body: JSON.stringify({ error: 'missing_token', nonce: nonce })
                                });
                                document.getElementById('msg').innerText = 'AniList login canceled or failed.';
                            }
                        </script>
                    </body>
                    </html>
                """.trimIndent().toByteArray(Charsets.UTF_8)
                exchange.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
                exchange.sendResponseHeaders(200, html.size.toLong())
                exchange.responseBody.use { it.write(html) }
            }

            // 2. Receive access_token only via same-origin POST carrying the embedded nonce
            server.createContext("/token") { exchange ->
                val origin = exchange.requestHeaders.getFirst("Origin").orEmpty().trim()
                val sameOrigin = origin.isEmpty() ||
                    origin.equals("http://127.0.0.1:43822", ignoreCase = true) ||
                    origin.equals("http://localhost:43822", ignoreCase = true)
                val secFetch = exchange.requestHeaders.getFirst("Sec-Fetch-Site").orEmpty()
                if (!exchange.requestMethod.equals("POST", ignoreCase = true) ||
                    !sameOrigin ||
                    secFetch.equals("cross-site", ignoreCase = true)
                ) {
                    val rej = "Forbidden".toByteArray(Charsets.UTF_8)
                    exchange.sendResponseHeaders(403, rej.size.toLong())
                    exchange.responseBody.use { it.write(rej) }
                    return@createContext
                }

                val bodyBytes = exchange.requestBody.readNBytes(16 * 1024)
                val bodyObj = runCatching {
                    json.parseToJsonElement(bodyBytes.toString(Charsets.UTF_8)).jsonObject
                }.getOrNull()
                val reqNonce = bodyObj?.get("nonce")?.jsonPrimitive?.contentOrNull.orEmpty()
                val nonceOk = reqNonce.isNotBlank() && java.security.MessageDigest.isEqual(
                    reqNonce.toByteArray(Charsets.UTF_8),
                    callbackNonce.toByteArray(Charsets.UTF_8)
                )
                if (!nonceOk) {
                    val rej = "Invalid OAuth nonce".toByteArray(Charsets.UTF_8)
                    exchange.sendResponseHeaders(403, rej.size.toLong())
                    exchange.responseBody.use { it.write(rej) }
                    return@createContext
                }

                val token = bodyObj?.get("access_token")?.jsonPrimitive?.contentOrNull
                val ok = "OK".toByteArray(Charsets.UTF_8)
                exchange.sendResponseHeaders(200, ok.size.toLong())
                exchange.responseBody.use { it.write(ok) }

                if (!token.isNullOrBlank()) {
                    tokenDeferred.complete(token)
                } else {
                    tokenDeferred.completeExceptionally(IllegalStateException("AniList authorization canceled or no token returned"))
                }
            }

            server.executor = java.util.concurrent.Executors.newSingleThreadExecutor()
            server.start()

            try {
                val authUrl = "$ANILIST_OAUTH_AUTHORIZE_URL?client_id=$ANILIST_CLIENT_ID&response_type=token"
                openBrowser(authUrl)

                val accessToken = kotlinx.coroutines.withTimeout(180_000L) {
                    tokenDeferred.await()
                }
                val username = verifyAniListToken(accessToken).getOrThrow()
                accessToken to username
            } finally {
                server.stop(0)
            }
        }
    }


    suspend fun verifyMangaBakaToken(token: String): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val clean = token.trim().removePrefix("Bearer ").trim()
            val req = Request.Builder()
                .url("$MANGABAKA_API_BASE/my/library?limit=1")
                .header("Authorization", "Bearer $clean")
                .header("Accept", "application/json")
                .get()
                .build()

            client.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    error("MangaBaka HTTP ${resp.code}: ${body.take(180)}")
                }
                "Connected to MangaBaka!"
            }
        }
    }

    suspend fun loginMangaBakaOAuth(
        openBrowser: (String) -> Unit
    ): Result<MangaBakaTokenBundle> = withContext(Dispatchers.IO) {
        runCatching {
            val serverSocket = java.net.ServerSocket(8765, 8, java.net.InetAddress.getByName("127.0.0.1"))
            serverSocket.soTimeout = 120_000
            val redirectUri = "http://" + "127.0.0.1" + ":8765/callback"

            val verifierBytes = ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }
            val codeVerifier = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(verifierBytes)
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(codeVerifier.toByteArray())
            val codeChallenge = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(digest)

            val stateBytes = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
            val expectedState = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(stateBytes)

            val scopes = "openid profile library.read library.write offline_access"
            val authUrl = MANGABAKA_OAUTH_AUTHORIZE_URL +
                    "?response_type=code" +
                    "&client_id=$MANGABAKA_CLIENT_ID" +
                    "&redirect_uri=${URLEncoder.encode(redirectUri, "UTF-8")}" +
                    "&scope=${URLEncoder.encode(scopes, "UTF-8").replace("+", "%20")}" +
                    "&state=$expectedState" +
                    "&code_challenge=$codeChallenge" +
                    "&code_challenge_method=S256"

            openBrowser(authUrl)

            val authCode = serverSocket.use { server ->
                server.accept().use { socket ->
                    val requestLine = socket.getInputStream().bufferedReader().readLine().orEmpty()
                    val html = "HTTP/1.1 200 OK\r\nContent-Type: text/html\r\n\r\n" +
                            "<h2>Connected to Kotatsu-Redo (Fork)! You can close this tab.</h2>"
                    socket.getOutputStream().write(html.toByteArray())
                    socket.getOutputStream().flush()

                    val returnedState = Regex("[?&]state=([^&\\s]+)").find(requestLine)?.groupValues?.get(1)
                        ?.let { runCatching { java.net.URLDecoder.decode(it, "UTF-8") }.getOrNull() }
                    val stateOk = !returnedState.isNullOrBlank() && java.security.MessageDigest.isEqual(
                        returnedState.toByteArray(Charsets.UTF_8),
                        expectedState.toByteArray(Charsets.UTF_8)
                    )
                    if (!stateOk) {
                        error("OAuth state validation failed")
                    }
                    Regex("[?&]code=([^&\\s]+)").find(requestLine)?.groupValues?.get(1)
                        ?.let { runCatching { java.net.URLDecoder.decode(it, "UTF-8") }.getOrNull() }
                        ?: error("Authorization canceled or missing code")
                }
            }

            val formBody = FormBody.Builder()
                .add("grant_type", "authorization_code")
                .add("code", authCode)
                .add("redirect_uri", redirectUri)
                .add("client_id", MANGABAKA_CLIENT_ID)
                .add("code_verifier", codeVerifier)
                .build()

            exchangeMangaBakaToken(formBody)
        }
    }

    /**
     * Thread-safe token rotation: returns a valid access token, refreshing and
     * immediately persisting the rotated refresh_token if within 5 minutes of expiry.
     */
    suspend fun ensureValidMangaBakaToken(
        appSettings: AppSettings,
        onSaveSettings: (AppSettings) -> Unit
    ): String = mbRefreshMutex.withLock {
        val currentAccess = appSettings.mangabakaAccessToken.trim().removePrefix("Bearer ").trim()
        val currentRefresh = appSettings.mangabakaRefreshToken.trim()
        if (currentAccess.isBlank()) error("MangaBaka not logged in")

        val nowEpoch = Instant.now().epochSecond
        val needsRefresh = appSettings.mangabakaExpiresAt > 0L &&
                (nowEpoch + 300L) >= appSettings.mangabakaExpiresAt

        if (!needsRefresh || currentRefresh.isBlank()) {
            return@withLock currentAccess
        }

        val formBody = FormBody.Builder()
            .add("grant_type", "refresh_token")
            .add("refresh_token", currentRefresh)
            .add("client_id", MANGABAKA_CLIENT_ID)
            .build()

        val rotated = withContext(Dispatchers.IO) {
            runCatching { exchangeMangaBakaToken(formBody) }
        }.getOrElse { err ->
            // If refresh token was revoked/invalid_grant, clear tokens so user knows to re-login
            if (err.message?.contains("invalid_grant", ignoreCase = true) == true) {
                onSaveSettings(
                    appSettings.copy(
                        mangabakaAccessToken = "",
                        mangabakaRefreshToken = "",
                        mangabakaExpiresAt = 0L
                    )
                )
                error("MangaBaka session expired. Please sign in again.")
            }
            throw err
        }

        onSaveSettings(
            appSettings.copy(
                mangabakaAccessToken = rotated.accessToken,
                mangabakaRefreshToken = rotated.refreshToken.ifBlank { currentRefresh },
                mangabakaExpiresAt = rotated.expiresAt
            )
        )
        rotated.accessToken
    }

    private fun exchangeMangaBakaToken(formBody: FormBody): MangaBakaTokenBundle {
        val tokenReq = Request.Builder()
            .url(MANGABAKA_OAUTH_TOKEN_URL)
            .header("Accept", "application/json")
            .post(formBody)
            .build()

        return client.newCall(tokenReq).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) error("Token exchange failed (${resp.code}): $body")
            val obj = json.parseToJsonElement(body).jsonObject
            val access = obj["access_token"]?.jsonPrimitive?.content
                ?: error("No access_token in response")
            val refresh = obj["refresh_token"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val expiresAt = obj["expires_at"]?.jsonPrimitive?.longOrNull
                ?: (Instant.now().epochSecond + (obj["expires_in"]?.jsonPrimitive?.longOrNull ?: 604800L))
            MangaBakaTokenBundle(access, refresh, expiresAt)
        }
    }

    // --- 1B. MYANIMELIST (MAL API v2 PKCE + Bearer) ---

    suspend fun verifyMalToken(token: String): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val clean = token.trim().removePrefix("Bearer ").trim()
            val req = Request.Builder()
                .url("$MAL_API_BASE/users/@me")
                .header("Authorization", "Bearer $clean")
                .header("Accept", "application/json")
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) error("MyAnimeList HTTP ${resp.code}: ${body.take(160)}")
                json.parseToJsonElement(body).jsonObject["name"]?.jsonPrimitive?.contentOrNull ?: "Connected"
            }
        }
    }

    suspend fun loginMalOAuth(
        clientId: String,
        openBrowser: (String) -> Unit
    ): Result<MalTokenBundle> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanId = clientId.trim()
            require(cleanId.isNotBlank()) { "Enter your MyAnimeList Client ID first (myanimelist.net/apiconfig)." }
            val verifierBytes = ByteArray(48).also { java.security.SecureRandom().nextBytes(it) }
            val codeVerifier = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(verifierBytes).take(96)
            val stateBytes = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
            val expectedState = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(stateBytes)

            val serverSocket = java.net.ServerSocket(43824, 8, java.net.InetAddress.getByName("127.0.0.1"))
            serverSocket.soTimeout = 150_000
            val redirectUri = "http://127.0.0.1:43824/callback"
            val authUrl = "$MAL_AUTH_BASE/v1/oauth2/authorize" +
                "?response_type=code" +
                "&client_id=${URLEncoder.encode(cleanId, "UTF-8")}" +
                "&redirect_uri=${URLEncoder.encode(redirectUri, "UTF-8")}" +
                "&state=$expectedState" +
                "&code_challenge=$codeVerifier" +
                "&code_challenge_method=plain"

            openBrowser(authUrl)

            val authCode = serverSocket.use { srv ->
                srv.accept().use { sock ->
                    val line = sock.getInputStream().bufferedReader().readLine().orEmpty()
                    val html = "HTTP/1.1 200 OK\r\nContent-Type: text/html\r\n\r\n" +
                        "<h2>Connected to MyAnimeList! You can close this tab.</h2>"
                    sock.getOutputStream().write(html.toByteArray())
                    sock.getOutputStream().flush()
                    val returnedState = Regex("[?&]state=([^&\\s]+)").find(line)?.groupValues?.get(1)
                        ?.let { runCatching { java.net.URLDecoder.decode(it, "UTF-8") }.getOrNull() }
                    val stateOk = !returnedState.isNullOrBlank() && java.security.MessageDigest.isEqual(
                        returnedState.toByteArray(Charsets.UTF_8),
                        expectedState.toByteArray(Charsets.UTF_8)
                    )
                    if (!stateOk) error("MAL OAuth state validation failed")
                    Regex("[?&]code=([^&\\s]+)").find(line)?.groupValues?.get(1)
                        ?.let { runCatching { java.net.URLDecoder.decode(it, "UTF-8") }.getOrNull() }
                        ?: error("MAL authorization canceled or missing code")
                }
            }

            val form = FormBody.Builder()
                .add("client_id", cleanId)
                .add("grant_type", "authorization_code")
                .add("code", authCode)
                .add("redirect_uri", redirectUri)
                .add("code_verifier", codeVerifier)
                .build()
            exchangeMalToken(form)
        }
    }

    private fun exchangeMalToken(form: FormBody): MalTokenBundle {
        val req = Request.Builder()
            .url("$MAL_AUTH_BASE/v1/oauth2/token")
            .header("Accept", "application/json")
            .post(form)
            .build()
        val (access, refresh, expiresAt) = client.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) error("MAL token exchange HTTP ${resp.code}: ${body.take(180)}")
            val obj = json.parseToJsonElement(body).jsonObject
            val a = obj["access_token"]?.jsonPrimitive?.contentOrNull ?: error("Missing MAL access_token")
            val r = obj["refresh_token"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val exp = Instant.now().epochSecond + (obj["expires_in"]?.jsonPrimitive?.longOrNull ?: 2_592_000L)
            Triple(a, r, exp)
        }
        val userReq = Request.Builder()
            .url("$MAL_API_BASE/users/@me")
            .header("Authorization", "Bearer $access")
            .get()
            .build()
        val name = runCatching {
            client.newCall(userReq).execute().use { ur ->
                if (!ur.isSuccessful) "MAL User"
                else json.parseToJsonElement(ur.body?.string().orEmpty()).jsonObject["name"]?.jsonPrimitive?.contentOrNull ?: "MAL User"
            }
        }.getOrDefault("MAL User")
        return MalTokenBundle(access, refresh, expiresAt, name)
    }

    suspend fun ensureValidMalToken(
        appSettings: AppSettings,
        onSaveSettings: (AppSettings) -> Unit
    ): String = malRefreshMutex.withLock {
        val access = appSettings.malAccessToken.trim().removePrefix("Bearer ").trim()
        if (access.isBlank()) error("MyAnimeList not logged in")
        val now = Instant.now().epochSecond
        val needsRefresh = appSettings.malExpiresAt > 0L && (now + 300L) >= appSettings.malExpiresAt
        val refresh = appSettings.malRefreshToken.trim()
        val cid = appSettings.malClientId.trim()
        if (!needsRefresh || refresh.isBlank() || cid.isBlank()) return@withLock access

        val rotated = withContext(Dispatchers.IO) {
            exchangeMalToken(
                FormBody.Builder()
                    .add("client_id", cid)
                    .add("grant_type", "refresh_token")
                    .add("refresh_token", refresh)
                    .build()
            )
        }
        onSaveSettings(
            appSettings.copy(
                malAccessToken = rotated.accessToken,
                malRefreshToken = rotated.refreshToken.ifBlank { refresh },
                malExpiresAt = rotated.expiresAt,
                malUsername = rotated.username.ifBlank { appSettings.malUsername }
            )
        )
        rotated.accessToken
    }

    // --- 1C. KITSU (kitsu.app JSON:API + OAuth password/refresh) ---

    suspend fun loginKitsu(usernameOrEmail: String, password: String): Result<KitsuTokenBundle> = withContext(Dispatchers.IO) {
        runCatching {
            val form = FormBody.Builder()
                .add("grant_type", "password")
                .add("username", usernameOrEmail.trim())
                .add("password", password)
                .build()
            val req = Request.Builder()
                .url("$KITSU_BASE/api/oauth/token")
                .header("Accept", "application/json")
                .post(form)
                .build()
            val (access, refresh) = client.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) error("Kitsu login failed (HTTP ${resp.code}): ${body.take(180)}")
                val obj = json.parseToJsonElement(body).jsonObject
                val a = obj["access_token"]?.jsonPrimitive?.contentOrNull ?: error("Missing Kitsu access_token")
                val r = obj["refresh_token"]?.jsonPrimitive?.contentOrNull.orEmpty()
                a to r
            }
            val user = verifyKitsuToken(access).getOrDefault(usernameOrEmail.trim())
            KitsuTokenBundle(access, refresh, user)
        }
    }

    suspend fun verifyKitsuToken(token: String): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val clean = token.trim().removePrefix("Bearer ").trim()
            val req = Request.Builder()
                .url("$KITSU_BASE/api/edge/users?filter[self]=true")
                .header("Authorization", "Bearer $clean")
                .header("Accept", KITSU_VND_JSON)
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) error("Kitsu HTTP ${resp.code}: ${body.take(160)}")
                val first = json.parseToJsonElement(body).jsonObject["data"]?.jsonArray?.firstOrNull()?.jsonObject
                    ?: error("Kitsu user not found")
                first["attributes"]?.jsonObject?.get("name")?.jsonPrimitive?.contentOrNull ?: "Kitsu User"
            }
        }
    }

    private fun kitsuUserId(token: String): String {
        val req = Request.Builder()
            .url("$KITSU_BASE/api/edge/users?filter[self]=true")
            .header("Authorization", "Bearer $token")
            .header("Accept", KITSU_VND_JSON)
            .get()
            .build()
        return client.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) error("Kitsu user lookup failed (HTTP ${resp.code})")
            json.parseToJsonElement(body).jsonObject["data"]?.jsonArray?.firstOrNull()
                ?.jsonObject?.get("id")?.jsonPrimitive?.contentOrNull
                ?: error("Kitsu user ID missing")
        }
    }

    private suspend fun ensureValidKitsuToken(
        appSettings: AppSettings,
        onSaveSettings: (AppSettings) -> Unit,
        forceRefresh: Boolean = false
    ): String = kitsuRefreshMutex.withLock {
        val access = appSettings.kitsuAccessToken.trim().removePrefix("Bearer ").trim()
        if (!forceRefresh && access.isNotBlank()) return@withLock access
        val refresh = appSettings.kitsuRefreshToken.trim()
        if (refresh.isBlank()) error("Kitsu not logged in")
        val form = FormBody.Builder()
            .add("grant_type", "refresh_token")
            .add("refresh_token", refresh)
            .build()
        val req = Request.Builder()
            .url("$KITSU_BASE/api/oauth/token")
            .header("Accept", "application/json")
            .post(form)
            .build()
        val (newAccess, newRefresh) = withContext(Dispatchers.IO) {
            client.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) error("Kitsu token refresh failed (HTTP ${resp.code})")
                val obj = json.parseToJsonElement(body).jsonObject
                val a = obj["access_token"]?.jsonPrimitive?.contentOrNull ?: error("Missing refreshed Kitsu token")
                val r = obj["refresh_token"]?.jsonPrimitive?.contentOrNull.orEmpty()
                a to r
            }
        }
        onSaveSettings(
            appSettings.copy(
                kitsuAccessToken = newAccess,
                kitsuRefreshToken = newRefresh.ifBlank { refresh }
            )
        )
        newAccess
    }

    // --- 1D. MANGAUPDATES (REST API v1 session_token) ---

    suspend fun loginMangaUpdates(username: String, password: String): Result<MangaUpdatesSessionBundle> =
        withContext(Dispatchers.IO) {
            runCatching {
                val payload = buildJsonObject {
                    put("username", username.trim())
                    put("password", password)
                }.toString()
                val req = Request.Builder()
                    .url("$MANGAUPDATES_API_BASE/account/login")
                    .header("User-Agent", MU_USER_AGENT)
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .put(payload.toRequestBody(jsonMediaType))
                    .build()
                client.newCall(req).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) error("MangaUpdates login failed (HTTP ${resp.code}): ${body.take(180)}")
                    val obj = json.parseToJsonElement(body).jsonObject
                    val ctx = obj["context"]?.jsonObject ?: error("Missing MangaUpdates context")
                    val tok = ctx["session_token"]?.jsonPrimitive?.contentOrNull
                        ?: error("Missing MangaUpdates session_token")
                    val uname = ctx["username"]?.jsonPrimitive?.contentOrNull ?: username.trim()
                    MangaUpdatesSessionBundle(tok, uname)
                }
            }
        }

    suspend fun verifyMangaUpdatesToken(token: String): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val clean = token.trim().removePrefix("Bearer ").trim()
            val req = Request.Builder()
                .url("$MANGAUPDATES_API_BASE/account/profile")
                .header("User-Agent", MU_USER_AGENT)
                .header("Authorization", "Bearer $clean")
                .header("Accept", "application/json")
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) error("MangaUpdates HTTP ${resp.code}: ${body.take(160)}")
                json.parseToJsonElement(body).jsonObject["username"]?.jsonPrimitive?.contentOrNull ?: "Connected"
            }
        }
    }

    // --- 2. SEARCH SERIES ACROSS ANILIST, MANGABAKA, MAL, KITSU & MANGAUPDATES ---

    suspend fun searchSeries(
        trackerId: String,
        query: String,
        token: String
    ): Result<List<TrackerSearchHit>> = withContext(Dispatchers.IO) {
        runCatching {
            when (trackerId) {
                "ANILIST" -> {
                    val gql = """
                        query (${"$"}search: String) {
                          Page(page: 1, perPage: 10) {
                            media(search: ${"$"}search, type: MANGA) {
                              id
                              chapters
                              siteUrl
                              title { romaji english }
                              coverImage { medium }
                            }
                          }
                        }
                    """.trimIndent()
                    val payload = buildJsonObject {
                        put("query", gql)
                        put("variables", buildJsonObject { put("search", query) })
                    }.toString()
                    val reqBuilder = Request.Builder()
                        .url(ANILIST_GRAPHQL_URL)
                        .header("Content-Type", "application/json")
                        .header("Accept", "application/json")
                        .post(payload.toRequestBody(jsonMediaType))
                    if (token.isNotBlank()) {
                        reqBuilder.header("Authorization", "Bearer ${token.trim()}")
                    }
                    client.newCall(reqBuilder.build()).execute().use { resp ->
                        val body = resp.body?.string().orEmpty()
                        if (!resp.isSuccessful) error("AniList search failed (${resp.code})")
                        val items = json.parseToJsonElement(body).jsonObject["data"]
                            ?.jsonObject?.get("Page")?.jsonObject?.get("media")?.jsonArray.orEmpty()
                        items.mapNotNull { el ->
                            val obj = el.jsonObject
                            val id = obj["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                            val titleObj = obj["title"]?.jsonObject
                            val title = titleObj?.get("english")?.jsonPrimitive?.contentOrNull
                                ?: titleObj?.get("romaji")?.jsonPrimitive?.contentOrNull
                                ?: "Unknown"
                            val cover = obj["coverImage"]?.jsonObject?.get("medium")?.jsonPrimitive?.contentOrNull
                            val chapters = obj["chapters"]?.jsonPrimitive?.intOrNull
                            val url = obj["siteUrl"]?.jsonPrimitive?.contentOrNull
                                ?: "https://anilist.co"
                            TrackerSearchHit("ANILIST", id, title, cover, chapters, url)
                        }
                    }
                }
                "MANGABAKA" -> {
                    val encoded = URLEncoder.encode(query, "UTF-8")
                    val reqBuilder = Request.Builder()
                        .url("https://" + "api.mangabaka.org/v1/series/search?q=$encoded&limit=10")
                        .header("Accept", "application/json")
                        .get()
                    val clean = token.trim().removePrefix("Bearer ").trim()
                    if (clean.isNotBlank()) {
                        reqBuilder.header("Authorization", "Bearer $clean")
                    }
                    client.newCall(reqBuilder.build()).execute().use { resp ->
                        val body = resp.body?.string().orEmpty()
                        if (!resp.isSuccessful) error("MangaBaka search failed (${resp.code})")
                        val root = json.parseToJsonElement(body).jsonObject
                        val dataArr = root["data"]?.jsonArray ?: root["results"]?.jsonArray.orEmpty()
                        dataArr.mapNotNull { el ->
                            val obj = el.jsonObject
                            val id = obj["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                            val title = obj["title"]?.jsonPrimitive?.contentOrNull
                                ?: obj["titles"]?.jsonObject?.get("en")?.jsonPrimitive?.contentOrNull
                                ?: "Series #$id"
                            val cover = obj["cover"]?.jsonObject?.get("small")?.jsonPrimitive?.contentOrNull
                                ?: obj["cover_url"]?.jsonPrimitive?.contentOrNull
                            val chapters = obj["total_chapters"]?.jsonPrimitive?.intOrNull
                                ?: obj["chapters"]?.jsonPrimitive?.intOrNull
                            TrackerSearchHit(
                                trackerId = "MANGABAKA",
                                remoteSeriesId = id,
                                title = title,
                                coverUrl = cover,
                                totalChapters = chapters,
                                siteUrl = "https://" + "mangabaka.org/series/$id"
                            )
                        }
                    }
                }
                "MAL" -> searchMalSeries(query, token)
                "KITSU" -> searchKitsuSeries(query, token)
                "MANGAUPDATES" -> searchMangaUpdatesSeries(query)
                "SHIKIMORI" -> com.margacis2.kotatsu.companion.core.SharedTrackersClient
                    .searchManga("SHIKIMORI", query, token)
                    .getOrThrow()
                    .map { TrackerSearchHit("SHIKIMORI", it.remoteSeriesId, it.title, it.coverUrl, it.totalChapters, it.siteUrl) }
                else -> emptyList()
            }
        }
    }

    private fun searchMalSeries(query: String, bearerOrClientId: String): List<TrackerSearchHit> {
        val clean = bearerOrClientId.trim()
        val encoded = URLEncoder.encode(query.take(64), "UTF-8")
        if (clean.isNotBlank()) {
            val req = Request.Builder()
                .url("$MAL_API_BASE/manga?q=$encoded&limit=12&nsfw=true&fields=alternative_titles,main_picture,num_chapters")
                .header("Accept", "application/json")
                .apply {
                    if (clean.startsWith("CLIENT_ID:")) {
                        header("X-MAL-CLIENT-ID", clean.removePrefix("CLIENT_ID:").trim())
                    } else {
                        header("Authorization", "Bearer ${clean.removePrefix("Bearer ").trim()}")
                    }
                }
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    val body = resp.body?.string().orEmpty()
                    val dataArr = json.parseToJsonElement(body).jsonObject["data"]?.jsonArray.orEmpty()
                    return dataArr.mapNotNull { el ->
                        val node = el.jsonObject["node"]?.jsonObject ?: return@mapNotNull null
                        val id = node["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                        val title = node["title"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                        val pic = node["main_picture"]?.jsonObject
                        val cover = pic?.get("medium")?.jsonPrimitive?.contentOrNull
                            ?: pic?.get("large")?.jsonPrimitive?.contentOrNull
                        val chapters = node["num_chapters"]?.jsonPrimitive?.intOrNull?.takeIf { it > 0 }
                        TrackerSearchHit("MAL", id, title, cover, chapters, "$MAL_AUTH_BASE/manga/$id")
                    }
                }
            }
        }
        val jikanReq = Request.Builder()
            .url("$JIKAN_API_BASE/manga?q=$encoded&limit=10")
            .header("Accept", "application/json")
            .get()
            .build()
        return client.newCall(jikanReq).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) error("MyAnimeList search failed (HTTP ${resp.code})")
            val arr = json.parseToJsonElement(body).jsonObject["data"]?.jsonArray.orEmpty()
            arr.mapNotNull { el ->
                val obj = el.jsonObject
                val id = obj["mal_id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                val title = obj["title"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                val cover = obj["images"]?.jsonObject?.get("jpg")?.jsonObject?.get("small_image_url")?.jsonPrimitive?.contentOrNull
                val ch = obj["chapters"]?.jsonPrimitive?.intOrNull?.takeIf { it > 0 }
                val url = obj["url"]?.jsonPrimitive?.contentOrNull ?: "$MAL_AUTH_BASE/manga/$id"
                TrackerSearchHit("MAL", id, title, cover, ch, url)
            }
        }
    }

    private fun searchKitsuSeries(query: String, token: String): List<TrackerSearchHit> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val req = Request.Builder()
            .url("$KITSU_BASE/api/edge/manga?page[limit]=12&filter[text]=$encoded")
            .header("Accept", KITSU_VND_JSON)
            .apply {
                val clean = token.trim().removePrefix("Bearer ").trim()
                if (clean.isNotBlank()) header("Authorization", "Bearer $clean")
            }
            .get()
            .build()
        return client.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) error("Kitsu search failed (HTTP ${resp.code})")
            val arr = json.parseToJsonElement(body).jsonObject["data"]?.jsonArray.orEmpty()
            arr.mapNotNull { el ->
                val obj = el.jsonObject
                val id = obj["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                val attrs = obj["attributes"]?.jsonObject ?: return@mapNotNull null
                val title = attrs["canonicalTitle"]?.jsonPrimitive?.contentOrNull
                    ?: attrs["titles"]?.jsonObject?.get("en")?.jsonPrimitive?.contentOrNull
                    ?: "Kitsu #$id"
                val cover = attrs["posterImage"]?.jsonObject?.get("small")?.jsonPrimitive?.contentOrNull
                val chapters = attrs["chapterCount"]?.jsonPrimitive?.intOrNull?.takeIf { it > 0 }
                val slug = attrs["slug"]?.jsonPrimitive?.contentOrNull.orEmpty()
                TrackerSearchHit("KITSU", id, title, cover, chapters, if (slug.isNotBlank()) "$KITSU_BASE/manga/$slug" else "$KITSU_BASE/manga/$id")
            }
        }
    }

    private fun searchMangaUpdatesSeries(query: String): List<TrackerSearchHit> {
        val payload = buildJsonObject {
            put("search", query)
            put("perpage", 12)
        }.toString()
        val req = Request.Builder()
            .url("$MANGAUPDATES_API_BASE/series/search")
            .header("User-Agent", MU_USER_AGENT)
            .header("Content-Type", "application/json")
            .header("Accept", "application/json")
            .post(payload.toRequestBody(jsonMediaType))
            .build()
        return client.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) error("MangaUpdates search failed (HTTP ${resp.code})")
            val results = json.parseToJsonElement(body).jsonObject["results"]?.jsonArray.orEmpty()
            results.mapNotNull { el ->
                val rec = el.jsonObject["record"]?.jsonObject ?: return@mapNotNull null
                val id = rec["series_id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                val title = rec["title"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                val cover = rec["image"]?.jsonObject?.get("url")?.jsonObject?.get("thumb")?.jsonPrimitive?.contentOrNull
                val ch = rec["latest_chapter"]?.jsonPrimitive?.intOrNull?.takeIf { it > 0 }
                val url = rec["url"]?.jsonPrimitive?.contentOrNull ?: "https://www.mangaupdates.com/series.html?id=$id"
                TrackerSearchHit("MANGAUPDATES", id, title, cover, ch, url)
            }
        }
    }
    // --- 3. SYNC CHAPTER PROGRESS TO REMOTE TRACKER ---
    suspend fun updateProgress(
        binding: TrackedMangaBinding,
        chapterNumber: Int,
        appSettings: AppSettings,
        onSaveSettings: (AppSettings) -> Unit = {}
    ): Result<TrackedMangaBinding> = withContext(Dispatchers.IO) {
        runCatching {
            val safeChapter = chapterNumber.coerceAtLeast(1)
            val newStatus = if (binding.totalRemoteChapters != null && safeChapter >= binding.totalRemoteChapters!!) {
                "COMPLETED"
            } else {
                "CURRENT"
            }
            if (binding.trackerId == "ANILIST") {
                val token = appSettings.anilistAccessToken.trim()
                if (token.isBlank()) error("AniList not logged in")
                val mutation = """
mutation (${"$"}mediaId: Int, ${"$"}progress: Int, ${"$"}status: MediaListStatus) {
SaveMediaListEntry(mediaId: ${"$"}mediaId, progress: ${"$"}progress, status: ${"$"}status) {
id
progress
status
}
}
""".trimIndent()
                val payload = buildJsonObject {
                    put("query", mutation)
                    put("variables", buildJsonObject {
                        put("mediaId", binding.remoteSeriesId.toInt())
                        put("progress", safeChapter)
                        put("status", newStatus)
                    })
                }.toString()
                val req = Request.Builder()
                    .url(ANILIST_GRAPHQL_URL)
                    .header("Authorization", "Bearer $token")
                    .header("Content-Type", "application/json")
                    .post(payload.toRequestBody(jsonMediaType))
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) error("AniList sync failed (${resp.code})")
                }
            } else if (binding.trackerId == "MANGABAKA") {
                val validToken = ensureValidMangaBakaToken(appSettings, onSaveSettings)
                val mbState = when (newStatus) {
                    "COMPLETED" -> "completed"
                    else -> "reading"
                }
                val payload = buildJsonObject {
                    put("progress_chapter", safeChapter)
                    put("state", mbState)
                }.toString()
                val req = Request.Builder()
                    .url("$MANGABAKA_API_BASE/my/library/${binding.remoteSeriesId}")
                    .header("Authorization", "Bearer $validToken")
                    .header("Content-Type", "application/json")
                    .patch(payload.toRequestBody(jsonMediaType))
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) error("MangaBaka sync failed (${resp.code})")
                }
            } else if (binding.trackerId == "MAL") {
                val validToken = ensureValidMalToken(appSettings, onSaveSettings)
                val malStatus = if (newStatus == "COMPLETED") "completed" else "reading"
                val form = FormBody.Builder()
                    .add("status", malStatus)
                    .add("num_chapters_read", safeChapter.toString())
                    .build()
                val req = Request.Builder()
                    .url("$MAL_API_BASE/manga/${binding.remoteSeriesId}/my_list_status")
                    .header("Authorization", "Bearer $validToken")
                    .header("Accept", "application/json")
                    .patch(form)
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) error("MyAnimeList sync failed (${resp.code})")
                }
            } else if (binding.trackerId == "KITSU") {
                var token = ensureValidKitsuToken(appSettings, onSaveSettings)
                val kitsuStatus = if (newStatus == "COMPLETED") "completed" else "current"
                fun syncWithToken(tok: String): Int {
                    val uid = kitsuUserId(tok)
                    val findReq = Request.Builder()
                        .url("$KITSU_BASE/api/edge/library-entries?filter[manga_id]=${binding.remoteSeriesId}&filter[userId]=$uid")
                        .header("Authorization", "Bearer $tok")
                        .header("Accept", KITSU_VND_JSON)
                        .get()
                        .build()
                    val existingId = client.newCall(findReq).execute().use { findResp ->
                        if (findResp.code == 401) return 401
                        if (!findResp.isSuccessful) return findResp.code
                        json.parseToJsonElement(findResp.body?.string().orEmpty())
                            .jsonObject["data"]?.jsonArray?.firstOrNull()?.jsonObject?.get("id")?.jsonPrimitive?.contentOrNull
                    }
                    if (existingId != null) {
                        val patchPayload = buildJsonObject {
                            put("data", buildJsonObject {
                                put("type", "libraryEntries")
                                put("id", existingId)
                                put("attributes", buildJsonObject {
                                    put("progress", safeChapter)
                                    put("status", kitsuStatus)
                                })
                            })
                        }.toString()
                        val patchReq = Request.Builder()
                            .url("$KITSU_BASE/api/edge/library-entries/$existingId")
                            .header("Authorization", "Bearer $tok")
                            .header("Accept", KITSU_VND_JSON)
                            .patch(patchPayload.toRequestBody(kitsuMediaType))
                            .build()
                        return client.newCall(patchReq).execute().use { it.code }
                    } else {
                        val postPayload = buildJsonObject {
                            put("data", buildJsonObject {
                                put("type", "libraryEntries")
                                put("attributes", buildJsonObject {
                                    put("progress", safeChapter)
                                    put("status", kitsuStatus)
                                })
                                put("relationships", buildJsonObject {
                                    put("manga", buildJsonObject {
                                        put("data", buildJsonObject {
                                            put("type", "manga")
                                            put("id", binding.remoteSeriesId)
                                        })
                                    })
                                    put("user", buildJsonObject {
                                        put("data", buildJsonObject {
                                            put("type", "users")
                                            put("id", uid)
                                        })
                                    })
                                })
                            })
                        }.toString()
                        val postReq = Request.Builder()
                            .url("$KITSU_BASE/api/edge/library-entries")
                            .header("Authorization", "Bearer $tok")
                            .header("Accept", KITSU_VND_JSON)
                            .post(postPayload.toRequestBody(kitsuMediaType))
                            .build()
                        return client.newCall(postReq).execute().use { it.code }
                    }
                }
                var statusCode = syncWithToken(token)
                if (statusCode == 401 && appSettings.kitsuRefreshToken.isNotBlank()) {
                    token = ensureValidKitsuToken(appSettings, onSaveSettings, forceRefresh = true)
                    statusCode = syncWithToken(token)
                }
                if (statusCode !in 200..299) error("Kitsu sync failed ($statusCode)")
            } else if (binding.trackerId == "MANGAUPDATES") {
                val tok = appSettings.mangaUpdatesSessionToken.trim().removePrefix("Bearer ").trim()
                if (tok.isBlank()) error("MangaUpdates not logged in")
                val seriesIdLong = binding.remoteSeriesId.toLongOrNull() ?: error("Invalid MangaUpdates series ID")
                val getReq = Request.Builder()
                    .url("$MANGAUPDATES_API_BASE/lists/series/$seriesIdLong")
                    .header("User-Agent", MU_USER_AGENT)
                    .header("Authorization", "Bearer $tok")
                    .header("Accept", "application/json")
                    .get()
                    .build()
                val existingListId = client.newCall(getReq).execute().use { resp ->
                    if (resp.code == 404) null
                    else if (!resp.isSuccessful) error("MangaUpdates lookup failed (${resp.code})")
                    else json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject["list_id"]?.jsonPrimitive?.intOrNull ?: 0
                }
                val entryArr = buildJsonArray {
                    add(buildJsonObject {
                        put("series", buildJsonObject { put("id", seriesIdLong) })
                        put("list_id", existingListId ?: 0)
                        put("status", buildJsonObject {
                            put("volume", 0)
                            put("chapter", safeChapter)
                        })
                    })
                }.toString()
                val endpoint = if (existingListId == null) "$MANGAUPDATES_API_BASE/lists/series" else "$MANGAUPDATES_API_BASE/lists/series/update"
                val syncReq = Request.Builder()
                    .url(endpoint)
                    .header("User-Agent", MU_USER_AGENT)
                    .header("Authorization", "Bearer $tok")
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .post(entryArr.toRequestBody(jsonMediaType))
                    .build()
                client.newCall(syncReq).execute().use { resp ->
                    if (!resp.isSuccessful) error("MangaUpdates sync failed (${resp.code})")
                }
            } else if (binding.trackerId == "SHIKIMORI") {
                val tok = appSettings.shikimoriAccessToken.trim()
                if (tok.isBlank()) error("Shikimori not logged in")
                com.margacis2.kotatsu.companion.core.SharedTrackersClient.pushProgress(
                    trackerId = "SHIKIMORI",
                    remoteSeriesId = binding.remoteSeriesId,
                    chapter = safeChapter,
                    statusName = if (newStatus == "COMPLETED") "COMPLETED" else "READING",
                    rawToken = tok
                ).getOrThrow()
            }
            binding.copy(lastSyncedChapter = safeChapter, status = newStatus)
        }
    }

    // --- 4. PULL REMOTE CHAPTER PROGRESS FROM TRACKER ---

    suspend fun fetchRemoteProgress(
        binding: TrackedMangaBinding,
        appSettings: AppSettings,
        onSaveSettings: (AppSettings) -> Unit = {}
    ): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            if (binding.trackerId == "ANILIST") {
                val token = appSettings.anilistAccessToken.trim()
                if (token.isBlank()) error("AniList not logged in")

                val query = """
                    query (${"$"}mediaId: Int) {
                      Media(id: ${"$"}mediaId, type: MANGA) {
                        mediaListEntry {
                          progress
                        }
                      }
                    }
                """.trimIndent()

                val payload = buildJsonObject {
                    put("query", query)
                    put("variables", buildJsonObject {
                        put("mediaId", binding.remoteSeriesId.toInt())
                    })
                }.toString()

                val req = Request.Builder()
                    .url(ANILIST_GRAPHQL_URL)
                    .header("Authorization", "Bearer $token")
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .post(payload.toRequestBody(jsonMediaType))
                    .build()

                client.newCall(req).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) error("AniList pull failed (${resp.code})")
                    val mediaObj = json.parseToJsonElement(body).jsonObject["data"]
                        ?.jsonObject?.get("Media")?.jsonObject
                    val entryEl = mediaObj?.get("mediaListEntry")
                    if (entryEl == null || entryEl is JsonNull) {
                        0
                    } else {
                        entryEl.jsonObject["progress"]?.jsonPrimitive?.intOrNull ?: 0
                    }
                }
            } else if (binding.trackerId == "MANGABAKA") {
                val validToken = ensureValidMangaBakaToken(appSettings, onSaveSettings)
                val req = Request.Builder()
                    .url("$MANGABAKA_API_BASE/my/library/${binding.remoteSeriesId}")
                    .header("Authorization", "Bearer $validToken")
                    .header("Accept", "application/json")
                    .get()
                    .build()

                client.newCall(req).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    if (resp.code == 404) return@runCatching 0
                    if (!resp.isSuccessful) error("MangaBaka pull failed (${resp.code})")
                    val root = json.parseToJsonElement(body).jsonObject
                    val dataObj = root["data"]?.jsonObject ?: root
                    dataObj["progress_chapter"]?.jsonPrimitive?.intOrNull
                        ?: dataObj["progress"]?.jsonPrimitive?.intOrNull
                        ?: 0
                }
            } else if (binding.trackerId == "MAL") {
                val validToken = ensureValidMalToken(appSettings, onSaveSettings)
                val req = Request.Builder()
                    .url("$MAL_API_BASE/manga/${binding.remoteSeriesId}?fields=my_list_status")
                    .header("Authorization", "Bearer $validToken")
                    .header("Accept", "application/json")
                    .get()
                    .build()
                client.newCall(req).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) error("MyAnimeList pull failed (${resp.code})")
                    json.parseToJsonElement(body).jsonObject["my_list_status"]?.jsonObject
                        ?.get("num_chapters_read")?.jsonPrimitive?.intOrNull ?: 0
                }
            } else if (binding.trackerId == "KITSU") {
                val token = ensureValidKitsuToken(appSettings, onSaveSettings)
                val uid = kitsuUserId(token)
                val req = Request.Builder()
                    .url("$KITSU_BASE/api/edge/library-entries?filter[manga_id]=${binding.remoteSeriesId}&filter[userId]=$uid")
                    .header("Authorization", "Bearer $token")
                    .header("Accept", KITSU_VND_JSON)
                    .get()
                    .build()
                client.newCall(req).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) error("Kitsu pull failed (${resp.code})")
                    json.parseToJsonElement(body).jsonObject["data"]?.jsonArray?.firstOrNull()
                        ?.jsonObject?.get("attributes")?.jsonObject?.get("progress")?.jsonPrimitive?.intOrNull ?: 0
                }
            } else if (binding.trackerId == "MANGAUPDATES") {
                val tok = appSettings.mangaUpdatesSessionToken.trim().removePrefix("Bearer ").trim()
                if (tok.isBlank()) error("MangaUpdates not logged in")
                val req = Request.Builder()
                    .url("$MANGAUPDATES_API_BASE/lists/series/${binding.remoteSeriesId}")
                    .header("User-Agent", MU_USER_AGENT)
                    .header("Authorization", "Bearer $tok")
                    .header("Accept", "application/json")
                    .get()
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (resp.code == 404) return@runCatching 0
                    val body = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) error("MangaUpdates pull failed (${resp.code})")
                    json.parseToJsonElement(body).jsonObject["status"]?.jsonObject
                        ?.get("chapter")?.jsonPrimitive?.intOrNull ?: 0
                }
            } else if (binding.trackerId == "SHIKIMORI") {
                val tok = appSettings.shikimoriAccessToken.trim()
                if (tok.isBlank()) error("Shikimori not logged in")
                com.margacis2.kotatsu.companion.core.SharedTrackersClient.pullProgress(
                    trackerId = "SHIKIMORI",
                    remoteSeriesId = binding.remoteSeriesId,
                    rawToken = tok
                ).getOrThrow()
            } else {
                0
            }
        }
    }
    private fun normalizeTitle(raw: String): String =
        raw.lowercase()
            .replace(Regex("[^a-z0-9\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

    suspend fun findBestAutoMatch(
        trackerId: String,
        titles: List<String>,
        token: String
    ): TrackerSearchHit? {
        val cleanTitles = titles.map { it.trim() }.filter { it.isNotBlank() }.distinct()
        if (cleanTitles.isEmpty()) return null
        val normalizedTargets = cleanTitles.map { normalizeTitle(it) }.toSet()

        for (query in cleanTitles.take(2)) {
            val hits = searchSeries(trackerId, query, token).getOrNull().orEmpty()
            // 1. Exact normalized match
            val exact = hits.firstOrNull { normalizeTitle(it.title) in normalizedTargets }
            if (exact != null) return exact

            // 2. Prefix/contains match if lengths are reasonably close (avoids binding spinoffs)
            val close = hits.firstOrNull { hit ->
                val normHit = normalizeTitle(hit.title)
                normalizedTargets.any { target ->
                    normHit.isNotEmpty() && target.isNotEmpty() &&
                            (normHit.startsWith(target) || target.startsWith(normHit)) &&
                            kotlin.math.abs(normHit.length - target.length) <= 8
                }
            }
            if (close != null) return close
        }
        return null
    }


}