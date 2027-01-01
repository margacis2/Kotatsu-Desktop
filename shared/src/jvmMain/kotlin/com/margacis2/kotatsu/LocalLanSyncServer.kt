package com.margacis2.kotatsu

import com.margacis2.kotatsu.companion.core.CompanionCrypto
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

data class LanSyncStatus(
    val isRunning: Boolean = false,
    val hostIp: String = "127.0.0.1",
    val port: Int = 8765,
    val pairingToken: String = "",
    val bindLan: Boolean = false,
    val lastClientSyncAt: Long = 0L,
    val lastClientAddress: String? = null,
    val lastError: String? = null
) {
    val endpointUrl: String get() = "http://$hostIp:$port"
    val pairingUri: String get() = "kotatsu-sync://pair?url=$endpointUrl&token=$pairingToken"
}

/**
 * Legacy Local Wi-Fi (LAN) HTTP synchronization server implementing Kotatsu-compatible
 * /resource/favourites, /resource/history, /resource/bookmarks, and /status endpoints.
 * Modern deployments should prefer [WindowsCompanionServer] over cert-pinned HTTPS.
 */
class LocalLanSyncServer(
    private val userStore: UserDataStore,
    private val onDataSynced: () -> Unit = {}
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private var server: HttpServer? = null
    private var executor: ExecutorService? = null

    private val _status = MutableStateFlow(LanSyncStatus(hostIp = detectLanIp(), pairingToken = generateToken()))
    val status: StateFlow<LanSyncStatus> = _status.asStateFlow()

    @Synchronized
    fun start(port: Int = 8765, bindLan: Boolean = false) {
        if (server != null) return
        runCatching {
            val token = _status.value.pairingToken.ifBlank { generateToken() }
            val bindHost = if (bindLan) "0.0.0.0" else "127.0.0.1"
            val srv = HttpServer.create(InetSocketAddress(bindHost, port), 16)
            val exec = ThreadPoolExecutor(
                2,
                4,
                60L,
                TimeUnit.SECONDS,
                ArrayBlockingQueue(32),
                ThreadPoolExecutor.AbortPolicy()
            )
            srv.executor = exec

            srv.createContext("/status") { ex ->
                if (!checkAuth(ex, token)) return@createContext
                if (!ex.requestMethod.equals("GET", ignoreCase = true)) {
                    sendJson(ex, 405, """{"error":"Method not allowed"}""")
                    return@createContext
                }
                val payload = buildJsonObject {
                    put("app", "KotatsuDesktop")
                    put("protocol", "kotatsu-lan-sync-v1")
                    put("mode", "legacy-http")
                    put("timestamp", System.currentTimeMillis())
                    put("favoritesCount", userStore.getFavorites().size)
                    put("historyCount", userStore.getHistory().size)
                    put("bookmarksCount", userStore.getBookmarks().size)
                }.toString()
                sendJson(ex, 200, payload)
            }

            srv.createContext("/resource/favourites") { ex ->
                if (!checkAuth(ex, token)) return@createContext
                handleSyncExchange(ex) { reqObj ->
                    val merged = userStore.mergeAndBuildKotatsuSyncFavouritesPayload(reqObj)
                    recordClientHit(ex)
                    merged.toString()
                }
            }

            srv.createContext("/resource/history") { ex ->
                if (!checkAuth(ex, token)) return@createContext
                handleSyncExchange(ex) { reqObj ->
                    val merged = userStore.mergeAndBuildKotatsuSyncHistoryPayload(reqObj)
                    recordClientHit(ex)
                    merged.toString()
                }
            }

            srv.createContext("/resource/bookmarks") { ex ->
                if (!checkAuth(ex, token)) return@createContext
                if (!ex.requestMethod.equals("GET", ignoreCase = true)) {
                    sendJson(ex, 405, """{"error":"Method not allowed"}""")
                    return@createContext
                }
                val listJson = json.encodeToString(userStore.getBookmarks())
                recordClientHit(ex)
                sendJson(ex, 200, listJson)
            }

            srv.start()
            server = srv
            executor = exec
            val actualPort = srv.address.port
            _status.value = _status.value.copy(
                isRunning = true,
                hostIp = if (bindLan) detectLanIp() else "127.0.0.1",
                port = actualPort,
                pairingToken = token,
                bindLan = bindLan,
                lastError = null
            )
        }.onFailure { err ->
            stop()
            _status.value = _status.value.copy(isRunning = false, lastError = err.message ?: "Failed to start LAN sync")
        }
    }

    @Synchronized
    fun stop() {
        runCatching { server?.stop(0) }
        server = null
        runCatching { executor?.shutdownNow() }
        executor = null
        _status.value = _status.value.copy(isRunning = false)
    }

    fun regenerateToken() {
        val newTok = generateToken()
        val wasBindLan = _status.value.bindLan
        val port = _status.value.port
        _status.value = _status.value.copy(pairingToken = newTok)
        if (server != null) {
            stop()
            start(port, wasBindLan)
        }
    }

    private fun checkAuth(ex: HttpExchange, expectedToken: String): Boolean {
        val origin = ex.requestHeaders.getFirst("Origin")?.trim().orEmpty()
        if (origin.isNotEmpty() &&
            !origin.startsWith("http://127.0.0.1", ignoreCase = true) &&
            !origin.startsWith("http://localhost", ignoreCase = true)
        ) {
            sendJson(ex, 403, """{"error":"Forbidden cross-origin browser request"}""")
            return false
        }
        val secFetchSite = ex.requestHeaders.getFirst("Sec-Fetch-Site")?.trim().orEmpty()
        if (secFetchSite.equals("cross-site", ignoreCase = true) ||
            secFetchSite.equals("same-site", ignoreCase = true)
        ) {
            sendJson(ex, 403, """{"error":"Forbidden cross-site browser request"}""")
            return false
        }
        if (ex.requestMethod.equals("POST", ignoreCase = true)) {
            val contentType = ex.requestHeaders.getFirst("Content-Type")?.trim().orEmpty()
            if (contentType.isNotBlank() && !contentType.contains("application/json", ignoreCase = true)) {
                sendJson(ex, 415, """{"error":"Content-Type must be application/json"}""")
                return false
            }
        }
        val expected = expectedToken.trim()
        if (expected.isEmpty()) {
            sendJson(ex, 401, """{"error":"Unauthorized: pairing token not configured"}""")
            return false
        }
        val auth = ex.requestHeaders.getFirst("Authorization").orEmpty().trim()
        val provided = if (auth.startsWith("Bearer ", ignoreCase = true)) auth.substring(7).trim() else ""
        if (provided.isEmpty() || !CompanionCrypto.constantTimeEquals(provided, expected)) {
            sendJson(ex, 401, """{"error":"Unauthorized: invalid pairing token"}""")
            return false
        }
        return true
    }

    private fun handleSyncExchange(ex: HttpExchange, processor: (JsonObject) -> String) {
        runCatching {
            val method = ex.requestMethod.uppercase()
            if (method != "GET" && method != "POST") {
                sendJson(ex, 405, """{"error":"Method not allowed"}""")
                return
            }
            val bodyStr = if (method == "POST") {
                readBoundedBody(ex, MAX_SYNC_BODY_BYTES) ?: return
            } else "{}"
            val reqObj = if (bodyStr.isBlank()) {
                JsonObject(emptyMap())
            } else {
                val elem = try {
                    json.parseToJsonElement(bodyStr)
                } catch (_: Throwable) {
                    sendJson(ex, 400, """{"error":"Invalid JSON sync payload"}""")
                    return
                }
                if (elem !is JsonObject) {
                    sendJson(ex, 400, """{"error":"Sync payload must be a JSON object"}""")
                    return
                }
                elem
            }
            val out = processor(reqObj)
            sendJson(ex, 200, out)
        }.onFailure { err ->
            val safeMsg = (err.message ?: "Sync error").replace("\\", "\\\\").replace("\"", "'").replace("\n", " ")
            sendJson(ex, 500, """{"error":"$safeMsg"}""")
        }
    }

    private fun readBoundedBody(ex: HttpExchange, maxBytes: Int): String? {
        val len = ex.requestHeaders.getFirst("Content-Length")?.trim()?.toLongOrNull()
        if (len != null && len > maxBytes.toLong()) {
            sendJson(ex, 413, """{"error":"Payload too large"}""")
            return null
        }
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0L
        ex.requestBody.use { input ->
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                total += n
                if (total > maxBytes.toLong()) {
                    sendJson(ex, 413, """{"error":"Payload too large"}""")
                    return null
                }
                out.write(buf, 0, n)
            }
        }
        return out.toString(Charsets.UTF_8.name())
    }

    private fun recordClientHit(ex: HttpExchange) {
        _status.value = _status.value.copy(
            lastClientSyncAt = System.currentTimeMillis(),
            lastClientAddress = ex.remoteAddress?.address?.hostAddress
        )
        onDataSynced()
    }

    private fun sendJson(ex: HttpExchange, code: Int, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        ex.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
        ex.sendResponseHeaders(code, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    private fun generateToken(): String = CompanionCrypto.generateSecureTokenHex(24)

    companion object {
        const val MAX_SYNC_BODY_BYTES = 8 * 1024 * 1024
    }

    private fun detectLanIp(): String {
        return runCatching {
            NetworkInterface.getNetworkInterfaces().asSequence()
                .filter { it.isUp && !it.isLoopback && !it.isVirtual }
                .flatMap { it.inetAddresses.asSequence() }
                .filterIsInstance<Inet4Address>()
                .firstOrNull { !it.isLoopbackAddress && it.isSiteLocalAddress }
                ?.hostAddress ?: "127.0.0.1"
        }.getOrDefault("127.0.0.1")
    }
}
