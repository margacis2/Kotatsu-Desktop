package com.margacis2.kotatsu

import com.margacis2.kotatsu.companion.core.CompanionCrypto
import com.margacis2.kotatsu.companion.core.PcAiCapabilitiesDto
import com.margacis2.kotatsu.companion.core.PcColorizePageRequest
import com.margacis2.kotatsu.companion.core.PcColorizePageResponse
import com.margacis2.kotatsu.companion.core.translation.PcTranslateCapabilitiesDto
import com.margacis2.kotatsu.companion.core.translation.PcTranslateChapterRequest
import com.margacis2.kotatsu.companion.core.translation.PcTranslateJobStatusDto
import com.margacis2.kotatsu.companion.core.translation.PcTranslatePageRequest
import com.margacis2.kotatsu.companion.core.translation.PcTranslatePageResponse
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayInputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.imageio.ImageIO

data class PcTranslationServerConfig(
    val bindLan: Boolean = false, // default false => 127.0.0.1 loopback only for safety
    val port: Int = DEFAULT_PORT,
    val authToken: String = "",
    val backendEndpoint: String = "", // optional OpenAI-compatible URL (e.g. Ollama http://127.0.0.1:11434/v1/chat/completions)
    val backendModel: String = "gpt-4o-mini",
    val backendApiKey: String = ""
) {
    val bindHost: String get() = if (bindLan) "0.0.0.0" else "127.0.0.1"

    companion object {
        const val DEFAULT_PORT = 8780
    }
}

data class PcTranslationServerState(
    val isRunning: Boolean = false,
    val bindHost: String = "127.0.0.1",
    val port: Int = PcTranslationServerConfig.DEFAULT_PORT,
    val bindLan: Boolean = false,
    val lanIps: List<String> = emptyList(),
    val authRequired: Boolean = false,
    val backendConfigured: Boolean = false,
    val requestCount: Long = 0L,
    val lastRequestAt: Long = 0L,
    val activeJobs: List<PcTranslateJobStatusDto> = emptyList(),
    val lastError: String? = null
)

/**
 * Lightweight local HTTP server implementing the documented `/api/v1/translate` endpoints
 * consumed by Android's [PcServerTranslationClient].
 *
 * Security notes:
 * - Binds to `127.0.0.1` by default; LAN (`0.0.0.0`) requires explicit opt-in.
 * - Supports constant-time Bearer token authentication when a token is configured.
 * - Never exposes auth tokens or API keys in logs or HTTP error responses.
 * - Never fabricates fake translations: if no backend (e.g. local Ollama / OpenAI-compatible API)
 *   is configured, translation endpoints return an honest HTTP 503 with setup instructions.
 */
interface PcAiOffloadHandler {
    fun capabilities(): PcAiCapabilitiesDto
    suspend fun colorizePage(req: PcColorizePageRequest): PcColorizePageResponse
    suspend fun translatePage(req: PcTranslatePageRequest): PcTranslatePageResponse
    suspend fun translateText(sourceLang: String, targetLang: String, items: List<Pair<Int, String>>): Map<Int, String>?
    fun listProcessedArtifacts(chapterIdFilter: Long? = null): List<com.margacis2.kotatsu.companion.core.ProcessedArtifactDescriptorDto> = emptyList()
    fun readProcessedArtifactBytes(artifactId: String): ByteArray? = null
    fun saveIncomingProcessedArtifact(
        descriptor: com.margacis2.kotatsu.companion.core.ProcessedArtifactDescriptorDto,
        imageBytes: ByteArray
    ): com.margacis2.kotatsu.companion.core.ArtifactUploadResponseDto? = null
    fun toggleModelActive(req: com.margacis2.kotatsu.companion.core.PcModelToggleRequest): com.margacis2.kotatsu.companion.core.PcModelToggleResponse =
        com.margacis2.kotatsu.companion.core.PcModelToggleResponse(false, req.category, req.modelId, false, "Model toggling unavailable")
}

class PcTranslationServer(
    private val userStore: UserDataStore? = null,
    private val customPageHandler: (suspend (PcTranslatePageRequest) -> PcTranslatePageResponse)? = null,
    private val customTextHandler: (suspend (sourceLang: String, targetLang: String, items: List<Pair<Int, String>>) -> Map<Int, String>)? = null,
    private val customChapterJobRunner: (suspend (jobId: String, req: PcTranslateChapterRequest, isCancelled: () -> Boolean, reportProgress: (Int, String) -> Unit) -> Unit)? = null,
    private val customColorizeHandler: (suspend (PcColorizePageRequest) -> PcColorizePageResponse)? = null,
    private val customAiCapabilitiesProvider: (() -> PcAiCapabilitiesDto)? = null
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val mediaJson = "application/json; charset=utf-8".toMediaType()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val httpClient = NetworkConfig.sharedBaseClient.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .callTimeout(75, TimeUnit.SECONDS)
        .build()

    private var server: HttpServer? = null
    private var serverExecutor: java.util.concurrent.ExecutorService? = null
    @Volatile
    private var activeConfig: PcTranslationServerConfig = PcTranslationServerConfig()

    private val requestCounter = AtomicLong(0L)
    private val jobs = ConcurrentHashMap<String, PcTranslateJobStatusDto>()
    private val jobCancelled = ConcurrentHashMap.newKeySet<String>()
    private val jobCoroutines = ConcurrentHashMap<String, Job>()

    private val _state = MutableStateFlow(PcTranslationServerState())
    val state: StateFlow<PcTranslationServerState> = _state.asStateFlow()

    private fun enforceLanAuthToken(config: PcTranslationServerConfig): PcTranslationServerConfig {
        if (!config.bindLan || config.authToken.isNotBlank()) return config
        val generated = generateToken()
        userStore?.let { store ->
            runCatching {
                val cur = store.getSettings()
                store.updateSettings(cur.copy(translationServerToken = generated))
            }
        }
        return config.copy(authToken = generated)
    }

    @Synchronized
    fun start(config: PcTranslationServerConfig = loadConfigFromStore()): Result<PcTranslationServerState> = runCatching {
        stop()
        val securedConfig = enforceLanAuthToken(config)
        val bindPort = securedConfig.port.coerceIn(1024, 65000)
        val srv = HttpServer.create(InetSocketAddress(securedConfig.bindHost, bindPort), 32)
        val exec = ThreadPoolExecutor(
            4,
            8,
            60L,
            TimeUnit.SECONDS,
            ArrayBlockingQueue(64),
            ThreadPoolExecutor.AbortPolicy()
        )
        srv.executor = exec
        registerRoutes(srv)
        srv.start()

        val actualPort = srv.address.port
        val applied = securedConfig.copy(port = actualPort)
        server = srv
        serverExecutor = exec
        activeConfig = applied
        val next = buildUiState(running = true, error = null)
        _state.value = next
        next
    }.onFailure { err ->
        stop()
        _state.value = _state.value.copy(
            isRunning = false,
            lastError = err.message ?: "Failed to start PC translation server"
        )
    }

    @Synchronized
    fun stop() {
        jobCoroutines.values.forEach { it.cancel() }
        jobCoroutines.clear()
        runCatching { server?.stop(0) }
        server = null
        runCatching { serverExecutor?.shutdownNow() }
        serverExecutor = null
        _state.value = _state.value.copy(isRunning = false)
    }

    @Synchronized
    fun updateConfigWhileRunning(config: PcTranslationServerConfig) {
        val secured = enforceLanAuthToken(config)
        val wasRunning = server != null
        if (wasRunning && (secured.bindLan != activeConfig.bindLan || secured.port != activeConfig.port)) {
            start(secured)
        } else {
            activeConfig = secured
            if (wasRunning) {
                _state.value = buildUiState(running = true, error = null)
            }
        }
    }

    @Synchronized
    fun regenerateToken(): String {
        val nextToken = generateToken()
        activeConfig = activeConfig.copy(authToken = nextToken)
        userStore?.let { store ->
            runCatching {
                val cur = store.getSettings()
                store.updateSettings(cur.copy(translationServerToken = nextToken))
            }
        }
        if (server != null) {
            _state.value = buildUiState(running = true, error = null)
        }
        return nextToken
    }

    @Synchronized
    fun revokeToken() {
        if (activeConfig.bindLan) {
            regenerateToken()
        } else {
            activeConfig = activeConfig.copy(authToken = "")
            userStore?.let { store ->
                runCatching {
                    val cur = store.getSettings()
                    store.updateSettings(cur.copy(translationServerToken = ""))
                }
            }
            if (server != null) {
                _state.value = buildUiState(running = true, error = null)
            }
        }
    }

    fun currentActiveToken(): String = activeConfig.authToken

    fun loadConfigFromStore(): PcTranslationServerConfig {
        val s = userStore?.getSettings() ?: return PcTranslationServerConfig()
        return PcTranslationServerConfig(
            bindLan = s.translationServerBindLan,
            port = s.translationServerPort,
            authToken = s.translationServerToken,
            backendEndpoint = s.translationServerBackendUrl,
            backendModel = s.translationServerBackendModel,
            backendApiKey = s.translationServerBackendApiKey
        )
    }

    fun cancelJob(jobId: String): PcTranslateJobStatusDto? {
        val current = jobs[jobId] ?: return null
        if (current.state == "COMPLETED" || current.state == "FAILED" || current.state == "CANCELLED") {
            return current
        }
        jobCancelled.add(jobId)
        jobCoroutines.remove(jobId)?.cancel()
        val updated = current.copy(state = "CANCELLED", currentStage = "CANCELLED")
        jobs[jobId] = updated
        refreshState()
        return updated
    }

    private fun registerRoutes(srv: HttpServer) {
        srv.createContext("/api/v1/ai/capabilities") { ex -> handleAiCapabilities(ex) }
        srv.createContext("/api/v1/ai/colorize/page") { ex -> handleColorizePage(ex) }
        srv.createContext("/api/v1/translate/capabilities") { ex -> handleCapabilities(ex) }
        srv.createContext("/api/v1/translate/text") { ex -> handleTextBatch(ex) }
        srv.createContext("/api/v1/translate/page") { ex -> handlePage(ex) }
        srv.createContext("/api/v1/translate/chapter") { ex -> handleChapterStart(ex) }
        srv.createContext("/api/v1/translate/jobs/") { ex -> handleJobRoute(ex) }
        srv.createContext("/health") { ex -> handleCapabilities(ex) }
    }

    private fun handleAiCapabilities(ex: HttpExchange) {
        recordRequest()
        if (!checkOriginAndContentType(ex, requireJsonBody = false)) return
        if (!checkAuth(ex)) return
        if (!ex.requestMethod.equals("GET", ignoreCase = true)) {
            sendJson(ex, 405, """{"error":"Method not allowed"}""")
            return
        }
        val baseCap = customAiCapabilitiesProvider?.invoke() ?: PcAiCapabilitiesDto(
            translationReady = isBackendReady(),
            colorizationReady = customColorizeHandler != null
        )
        val merged = baseCap.copy(
            translationServerRunning = server != null,
            translationServerPort = activeConfig.port,
            translationServerToken = "",
            lanIps = detectLanIpv4Addresses()
        )
        sendJson(ex, 200, json.encodeToString(merged))
    }

    private fun handleColorizePage(ex: HttpExchange) {
        recordRequest()
        if (!checkOriginAndContentType(ex, requireJsonBody = true)) return
        if (!checkAuth(ex)) return
        if (!ex.requestMethod.equals("POST", ignoreCase = true)) {
            sendJson(ex, 405, """{"error":"Method not allowed"}""")
            return
        }
        val body = readBoundedBodyString(ex, MAX_IMAGE_REQUEST_BYTES) ?: return
        val req = try {
            json.decodeFromString<PcColorizePageRequest>(body)
        } catch (_: Throwable) {
            sendJson(ex, 400, """{"error":"Invalid PcColorizePageRequest JSON"}""")
            return
        }
        val handler = customColorizeHandler
        if (handler == null) {
            sendJson(
                ex,
                503,
                json.encodeToString(
                    PcColorizePageResponse(
                        success = false,
                        errorMessage = "PC colorization handler is not active on this server."
                    )
                )
            )
            return
        }
        val res = runCatching { runBlocking { handler.invoke(req) } }
        res.onSuccess { resp ->
            sendJson(ex, if (resp.success) 200 else 500, json.encodeToString(resp))
        }.onFailure { err ->
            sendJson(
                ex,
                500,
                json.encodeToString(
                    PcColorizePageResponse(
                        success = false,
                        errorMessage = err.message ?: "PC colorization failed"
                    )
                )
            )
        }
    }

    private fun handleCapabilities(ex: HttpExchange) {
        recordRequest()
        if (!checkOriginAndContentType(ex, requireJsonBody = false)) return
        if (!checkAuth(ex)) return
        if (!ex.requestMethod.equals("GET", ignoreCase = true)) {
            sendJson(ex, 405, """{"error":"Method not allowed"}""")
            return
        }
        val backendReady = isBackendReady()
        val cap = PcTranslateCapabilitiesDto(
            available = true,
            engineName = if (backendReady) "Kotatsu PC Translation Server (Backend Ready)" else "Kotatsu PC Translation Server (Setup Needed)",
            version = "1.0",
            supportsPageTranslation = backendReady || customPageHandler != null,
            supportsChapterBatch = true,
            supportsInpainting = false,
            supportedSourceLanguages = listOf("ja", "ko", "zh", "zh-Hant", "en")
        )
        sendJson(ex, 200, json.encodeToString(cap))
    }

    private fun handleTextBatch(ex: HttpExchange) {
        recordRequest()
        if (!checkOriginAndContentType(ex, requireJsonBody = true)) return
        if (!checkAuth(ex)) return
        if (!ex.requestMethod.equals("POST", ignoreCase = true)) {
            sendJson(ex, 405, """{"error":"Method not allowed"}""")
            return
        }
        val body = readBoundedBodyString(ex, MAX_JSON_REQUEST_BYTES) ?: return
        val root = try {
            json.parseToJsonElement(body).jsonObject
        } catch (_: Throwable) {
            sendJson(ex, 400, """{"error":"Invalid JSON request body"}""")
            return
        }
        val srcLang = root["sourceLanguage"]?.jsonPrimitive?.contentOrNull ?: "ja"
        val tgtLang = root["targetLanguage"]?.jsonPrimitive?.contentOrNull ?: "en"
        val rawItems = root["items"]?.jsonArray?.mapNotNull { el ->
            val o = el.jsonObject
            val idx = o["index"]?.jsonPrimitive?.intOrNull ?: return@mapNotNull null
            val txt = o["text"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            idx to txt
        }.orEmpty()
        if (rawItems.isEmpty()) {
            sendJson(ex, 400, """{"error":"Request 'items' array must not be empty"}""")
            return
        }

        val textHandler = customTextHandler
        val result = runCatching {
            runBlocking {
                when {
                    textHandler != null -> textHandler.invoke(srcLang, tgtLang, rawItems)
                    activeConfig.backendEndpoint.isNotBlank() -> callDesktopOpenAiBackend(srcLang, tgtLang, rawItems)
                    else -> null
                }
            }
        }
        result.onSuccess { map ->
            if (map == null) {
                sendJson(
                    ex,
                    503,
                    """{"error":"No translation backend configured on PC. Set an OpenAI-compatible or local Ollama endpoint in Desktop Companion -> PC Translation Server."}"""
                )
            } else {
                val payload = buildJsonObject {
                    put("provider", if (customTextHandler != null) "pc_custom" else "pc_backend_${activeConfig.backendModel}")
                    putJsonArray("translations") {
                        map.forEach { (idx, text) ->
                            add(buildJsonObject {
                                put("index", idx)
                                put("text", text)
                            })
                        }
                    }
                }
                sendJson(ex, 200, json.encodeToString(JsonObject.serializer(), payload))
            }
        }.onFailure { err ->
            val msg = err.message ?: "PC translation backend failed"
            _state.value = _state.value.copy(lastError = msg)
            sendJson(ex, 502, json.encodeToString(buildJsonObject { put("error", msg) }))
        }
    }

    private fun handlePage(ex: HttpExchange) {
        recordRequest()
        if (!checkOriginAndContentType(ex, requireJsonBody = true)) return
        if (!checkAuth(ex)) return
        if (!ex.requestMethod.equals("POST", ignoreCase = true)) {
            sendJson(ex, 405, """{"error":"Method not allowed"}""")
            return
        }
        val body = readBoundedBodyString(ex, MAX_IMAGE_REQUEST_BYTES) ?: return
        val req = try {
            json.decodeFromString<PcTranslatePageRequest>(body)
        } catch (_: Throwable) {
            sendJson(ex, 400, """{"error":"Invalid PcTranslatePageRequest JSON"}""")
            return
        }

        // Validate image payload & dimensions cleanly before processing
        val imgBytes = try {
            Base64.getDecoder().decode(req.imageBase64)
        } catch (_: Throwable) {
            sendJson(ex, 400, """{"error":"Invalid Base64 image data"}""")
            return
        }
        if (imgBytes.isEmpty()) {
            sendJson(ex, 400, """{"error":"Image payload is empty"}""")
            return
        }
        val decoded = runCatching { ImageIO.read(ByteArrayInputStream(imgBytes)) }.getOrNull()
        if (decoded == null) {
            sendJson(ex, 400, """{"error":"Unable to decode image payload"}""")
            return
        }
        if (req.imageWidth > 0 && req.imageHeight > 0 &&
            (decoded.width != req.imageWidth || decoded.height != req.imageHeight)
        ) {
            sendJson(
                ex,
                400,
                json.encodeToString(
                    PcTranslatePageResponse(
                        success = false,
                        imageWidth = decoded.width,
                        imageHeight = decoded.height,
                        errorMessage = "Image dimension mismatch: declared ${req.imageWidth}x${req.imageHeight}, actual ${decoded.width}x${decoded.height}"
                    )
                )
            )
            return
        }

        val pageHandler = customPageHandler
        if (pageHandler != null) {
            val res = runCatching { runBlocking { pageHandler.invoke(req) } }
            res.onSuccess { resp ->
                sendJson(ex, if (resp.success) 200 else 500, json.encodeToString(resp))
            }.onFailure { err ->
                sendJson(
                    ex,
                    500,
                    json.encodeToString(
                        PcTranslatePageResponse(
                            success = false,
                            imageWidth = decoded.width,
                            imageHeight = decoded.height,
                            errorMessage = err.message ?: "Page handler failed"
                        )
                    )
                )
            }
            return
        }

        // Honest error when no Desktop vision/OCR/inpainting model is installed on Windows host
        val msg = if (activeConfig.backendEndpoint.isNotBlank()) {
            "PC text backend is configured (POST /api/v1/translate/text), so keep OCR & LaMa inpainting on Android or install a PC vision handler. Full-page image OCR on Windows is not bundled in this build."
        } else {
            "No PC translation backend is configured yet. Configure a local Ollama or OpenAI-compatible endpoint in Desktop Devices -> PC Translation Server, or run Hybrid/Offline mode on Android."
        }
        sendJson(
            ex,
            503,
            json.encodeToString(
                PcTranslatePageResponse(
                    success = false,
                    imageWidth = decoded.width,
                    imageHeight = decoded.height,
                    inpaintingApplied = false,
                    errorMessage = msg
                )
            )
        )
    }

    private fun handleChapterStart(ex: HttpExchange) {
        recordRequest()
        if (!checkOriginAndContentType(ex, requireJsonBody = true)) return
        if (!checkAuth(ex)) return
        if (!ex.requestMethod.equals("POST", ignoreCase = true)) {
            sendJson(ex, 405, """{"error":"Method not allowed"}""")
            return
        }
        val body = readBoundedBodyString(ex, MAX_JSON_REQUEST_BYTES) ?: return
        val req = try {
            json.decodeFromString<PcTranslateChapterRequest>(body)
        } catch (_: Throwable) {
            sendJson(ex, 400, """{"error":"Invalid PcTranslateChapterRequest JSON"}""")
            return
        }
        if (req.pageCount <= 0) {
            sendJson(ex, 400, """{"error":"pageCount must be positive"}""")
            return
        }

        val jobId = "job-" + UUID.randomUUID().toString().take(12)
        val initial = PcTranslateJobStatusDto(
            jobId = jobId,
            state = "QUEUED",
            completedPages = 0,
            totalPages = req.pageCount,
            currentStage = "QUEUED"
        )
        jobs[jobId] = initial
        refreshState()

        val runner = scope.launch {
            val current = jobs[jobId] ?: return@launch
            jobs[jobId] = current.copy(state = "RUNNING", currentStage = "PREPARING")
            refreshState()
            try {
                if (customChapterJobRunner != null) {
                    customChapterJobRunner.invoke(
                        jobId,
                        req,
                        { jobCancelled.contains(jobId) },
                        { done, stage ->
                            if (!jobCancelled.contains(jobId)) {
                                jobs[jobId] = PcTranslateJobStatusDto(
                                    jobId = jobId,
                                    state = "RUNNING",
                                    completedPages = done.coerceIn(0, req.pageCount),
                                    totalPages = req.pageCount,
                                    currentStage = stage
                                )
                                refreshState()
                            }
                        }
                    )
                    if (!jobCancelled.contains(jobId)) {
                        jobs[jobId] = PcTranslateJobStatusDto(
                            jobId = jobId,
                            state = "COMPLETED",
                            completedPages = req.pageCount,
                            totalPages = req.pageCount,
                            currentStage = "COMPLETED"
                        )
                    }
                } else if (!isBackendReady()) {
                    jobs[jobId] = PcTranslateJobStatusDto(
                        jobId = jobId,
                        state = "FAILED",
                        completedPages = 0,
                        totalPages = req.pageCount,
                        currentStage = "FAILED",
                        errorMessage = "No Desktop translation backend configured. Use Android Hybrid/Offline mode for full chapter translation."
                    )
                } else {
                    // Ready state waiting for client-submitted pages via /api/v1/translate/text
                    jobs[jobId] = PcTranslateJobStatusDto(
                        jobId = jobId,
                        state = "RUNNING",
                        completedPages = 0,
                        totalPages = req.pageCount,
                        currentStage = "READY_FOR_PAGES"
                    )
                }
            } catch (_: CancellationException) {
                jobs[jobId] = PcTranslateJobStatusDto(
                    jobId = jobId,
                    state = "CANCELLED",
                    completedPages = jobs[jobId]?.completedPages ?: 0,
                    totalPages = req.pageCount,
                    currentStage = "CANCELLED"
                )
            } catch (t: Throwable) {
                jobs[jobId] = PcTranslateJobStatusDto(
                    jobId = jobId,
                    state = "FAILED",
                    completedPages = jobs[jobId]?.completedPages ?: 0,
                    totalPages = req.pageCount,
                    currentStage = "FAILED",
                    errorMessage = t.message ?: "Chapter job failed"
                )
            } finally {
                jobCoroutines.remove(jobId)
                refreshState()
            }
        }
        jobCoroutines[jobId] = runner
        sendJson(ex, 202, json.encodeToString(initial))
    }

    private fun handleJobRoute(ex: HttpExchange) {
        recordRequest()
        if (!checkOriginAndContentType(ex, requireJsonBody = false)) return
        if (!checkAuth(ex)) return
        val path = ex.requestURI.path
        val jobId = path.removePrefix("/api/v1/translate/jobs/").trim().trim('/')
        if (jobId.isBlank()) {
            sendJson(ex, 400, """{"error":"Missing jobId"}""")
            return
        }
        when (ex.requestMethod.uppercase()) {
            "GET" -> {
                val st = jobs[jobId]
                if (st == null) sendJson(ex, 404, """{"error":"Job not found"}""")
                else sendJson(ex, 200, json.encodeToString(st))
            }
            "DELETE" -> {
                val st = cancelJob(jobId)
                if (st == null) sendJson(ex, 404, """{"error":"Job not found"}""")
                else sendJson(ex, 200, json.encodeToString(st))
            }
            else -> sendJson(ex, 405, """{"error":"Method not allowed"}""")
        }
    }

    private fun callDesktopOpenAiBackend(
        sourceLang: String,
        targetLang: String,
        items: List<Pair<Int, String>>
    ): Map<Int, String> {
        val raw = activeConfig.backendEndpoint.trim().trimEnd('/')
        val url = when {
            raw.endsWith("/chat/completions") -> raw
            raw.endsWith("/v1") -> "$raw/chat/completions"
            else -> raw
        }
        val model = activeConfig.backendModel.trim().ifBlank { "gpt-4o-mini" }
        val payloadObj = buildJsonObject {
            put("model", model)
            put("temperature", 0.2)
            putJsonArray("messages") {
                add(buildJsonObject {
                    put("role", "system")
                    put("content", "Translate manga dialogue from $sourceLang into natural $targetLang. Reply strictly as JSON: {\"translations\":[{\"index\":0,\"text\":\"...\"}]}")
                })
                add(buildJsonObject {
                    put("role", "user")
                    put("content", items.joinToString("\n") { "${it.first}: ${it.second}" })
                })
            }
        }
        val reqBuilder = Request.Builder()
            .url(url)
            .header("Content-Type", "application/json")
            .post(json.encodeToString(JsonObject.serializer(), payloadObj).toRequestBody(mediaJson))
        val key = activeConfig.backendApiKey.trim()
        if (key.isNotBlank()) reqBuilder.header("Authorization", "Bearer $key")

        httpClient.newCall(reqBuilder.build()).execute().use { resp ->
            val body = resp.body.string()
            if (!resp.isSuccessful) error("Desktop backend HTTP ${resp.code}")
            val root = json.parseToJsonElement(body).jsonObject
            val content = root["choices"]?.jsonArray?.firstOrNull()?.jsonObject
                ?.get("message")?.jsonObject?.get("content")?.jsonPrimitive?.content.orEmpty()
                .trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
            val out = LinkedHashMap<Int, String>()
            runCatching {
                val obj = json.parseToJsonElement(content).jsonObject
                obj["translations"]?.jsonArray?.forEach { el ->
                    val o = el.jsonObject
                    val idx = o["index"]?.jsonPrimitive?.intOrNull ?: return@forEach
                    val txt = o["text"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    if (txt.isNotBlank()) out[idx] = txt
                }
            }
            if (out.isEmpty()) error("Desktop backend returned unrecognized translation JSON.")
            return out
        }
    }

    private fun readBoundedBodyString(ex: HttpExchange, maxBytes: Int): String? {
        val contentLength = ex.requestHeaders.getFirst("Content-Length")?.trim()?.toLongOrNull()
        if (contentLength != null && contentLength > maxBytes.toLong()) {
            sendJson(ex, 413, """{"error":"Payload too large (limit ${maxBytes / (1024 * 1024)} MB)"}""")
            return null
        }
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0L
        ex.requestBody.use { input ->
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                total += n
                if (total > maxBytes.toLong()) {
                    sendJson(ex, 413, """{"error":"Payload too large (limit ${maxBytes / (1024 * 1024)} MB)"}""")
                    return null
                }
                out.write(buf, 0, n)
            }
        }
        return out.toString(Charsets.UTF_8.name())
    }

    private fun checkOriginAndContentType(ex: HttpExchange, requireJsonBody: Boolean): Boolean {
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
        if (requireJsonBody && ex.requestMethod.equals("POST", ignoreCase = true)) {
            val contentType = ex.requestHeaders.getFirst("Content-Type")?.trim().orEmpty()
            if (!contentType.contains("application/json", ignoreCase = true)) {
                sendJson(ex, 415, """{"error":"Content-Type must be application/json"}""")
                return false
            }
        }
        return true
    }

    private fun checkAuth(ex: HttpExchange): Boolean {
        val expected = activeConfig.authToken.trim()
        if (expected.isEmpty()) {
            if (activeConfig.bindLan) {
                sendJson(ex, 401, """{"error":"Unauthorized: LAN authentication token not configured"}""")
                return false
            }
            return true
        }
        val auth = ex.requestHeaders.getFirst("Authorization")?.trim().orEmpty()
        val provided = if (auth.startsWith("Bearer ", ignoreCase = true)) auth.substring(7).trim() else ""
        val ok = provided.isNotEmpty() && MessageDigest.isEqual(
            provided.toByteArray(Charsets.UTF_8),
            expected.toByteArray(Charsets.UTF_8)
        )
        if (!ok) {
            sendJson(ex, 401, """{"error":"Unauthorized: invalid or missing Bearer token"}""")
        }
        return ok
    }

    private fun isBackendReady(): Boolean =
        customTextHandler != null || customPageHandler != null || activeConfig.backendEndpoint.isNotBlank()

    private fun recordRequest() {
        requestCounter.incrementAndGet()
        refreshState()
    }

    private fun refreshState() {
        _state.value = buildUiState(running = server != null, error = _state.value.lastError)
    }

    private fun buildUiState(running: Boolean, error: String?): PcTranslationServerState {
        val cfg = activeConfig
        return PcTranslationServerState(
            isRunning = running,
            bindHost = cfg.bindHost,
            port = cfg.port,
            bindLan = cfg.bindLan,
            lanIps = detectLanIpv4Addresses(),
            authRequired = cfg.authToken.isNotBlank(),
            backendConfigured = isBackendReady(),
            requestCount = requestCounter.get(),
            lastRequestAt = System.currentTimeMillis(),
            activeJobs = jobs.values.toList().sortedByDescending { it.state == "RUNNING" },
            lastError = error
        )
    }

    private fun sendJson(ex: HttpExchange, code: Int, jsonBody: String) {
        val bytes = jsonBody.toByteArray(Charsets.UTF_8)
        ex.responseHeaders.set("Content-Type", "application/json; charset=utf-8")
        if (code == 413) ex.responseHeaders.set("Connection", "close")
        ex.sendResponseHeaders(code, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    companion object {
        const val MAX_JSON_REQUEST_BYTES = 2 * 1024 * 1024
        const val MAX_IMAGE_REQUEST_BYTES = 24 * 1024 * 1024

        fun generateToken(): String = CompanionCrypto.generateSecureTokenHex(24)

        fun detectLanIpv4Addresses(): List<String> = runCatching {
            val virtualHints = listOf(
                "wsl", "vethernet", "virtualbox", "vbox", "vmware", "hyper-v",
                "tailscale", "zerotier", "loopback", "host-only", "tun", "tap", "bluetooth", "docker"
            )
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback && !it.isVirtual }
                .flatMap { iface ->
                    val label = "${iface.name} ${iface.displayName}".lowercase()
                    val isVirtualAdapter = virtualHints.any { label.contains(it) }
                    val isWifi = label.contains("wi-fi") || label.contains("wifi") || label.contains("wlan") || label.contains("wireless") || label.contains("local area connection*")
                    iface.inetAddresses.toList()
                        .filterIsInstance<Inet4Address>()
                        .mapNotNull { it.hostAddress }
                        .filter { !it.startsWith("127.") && !it.startsWith("169.254.") }
                        .map { ip ->
                            val priority = when {
                                ip == "192.168.137.1" -> 0 // Windows Mobile Hotspot gateway
                                isVirtualAdapter -> 100
                                isWifi && ip.startsWith("192.168.") -> 1
                                ip.startsWith("192.168.") -> 2
                                else -> 10
                            }
                            ip to priority
                        }
                }
                .sortedWith(compareBy<Pair<String, Int>> { it.second }.thenBy { it.first })
                .map { it.first }
                .distinct()
        }.getOrDefault(emptyList())
    }
}
