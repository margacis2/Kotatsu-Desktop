package com.kishore.kotatsu

import com.kishore.kotatsu.companion.core.*
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsParameters
import com.sun.net.httpserver.HttpsServer
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.RandomAccessFile
import java.net.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

enum class DesktopTransferDirection {
    WINDOWS_TO_ANDROID,
    ANDROID_TO_WINDOWS
}

data class DesktopCompanionTransferItem(
    val transferId: String,
    val direction: DesktopTransferDirection,
    val deviceId: String,
    val deviceName: String,
    val mangaId: Long,
    val chapterId: Long,
    val title: String,
    val fileName: String,
    val totalBytes: Long,
    val transferredBytes: Long = 0L,
    val speedBytesPerSec: Long = 0L,
    val state: String = "QUEUED", // QUEUED, PREPARING, TRANSFERRING, PAUSED, COMPLETED, FAILED, CANCELLED, SKIPPED_DUPLICATE
    val duplicatePolicy: String = "ASK",
    val sha256: String = "",
    val errorMessage: String? = null,
    val updatedAt: Long = System.currentTimeMillis(),
    val explicitSourceFile: File? = null
) {
    val progress: Float
        get() = if (totalBytes <= 0L) 0f else (transferredBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
    val etaSeconds: Long
        get() = if (speedBytesPerSec <= 0L || totalBytes <= transferredBytes) -1L
        else (totalBytes - transferredBytes) / speedBytesPerSec
}

data class CompanionServerUiState(
    val isRunning: Boolean = false,
    val pcDeviceId: String = "",
    val pcName: String = "Windows PC",
    val hostIps: List<String> = emptyList(),
    val port: Int = DEFAULT_COMPANION_HTTPS_PORT,
    val certFingerprint: String = "",
    val pairingCode: String = "",
    val pairingExpiresAt: Long = 0L,
    val pairingQrUri: String = "",
    val pairedDevices: List<PairedDeviceInfo> = emptyList(),
    val transfers: List<DesktopCompanionTransferItem> = emptyList(),
    val conflicts: List<SyncConflictRecord> = emptyList(),
    val lastError: String? = null,
    val lastSyncAt: Long = 0L
)

private data class PreparedShareEntry(
    val transferId: String,
    val file: File,
    val manifest: CbzTransferManifest
)

private data class ActiveUploadSession(
    val uploadId: String,
    val initReq: UploadInitRequest,
    val deviceId: String,
    val deviceName: String,
    val dir: File,
    val partFile: File,
    val receivedChunks: MutableSet<Int> = ConcurrentHashMap.newKeySet(),
    @Volatile var lastUpdatedAt: Long = System.currentTimeMillis()
)

class WindowsCompanionServer(
    private val userStore: UserDataStore,
    private val downloadManager: ChapterDownloadManager,
    private val service: MangaService? = null,
    private val onDataChanged: () -> Unit = {}
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val serverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var httpsServer: HttpsServer? = null
    private var udpSocket: DatagramSocket? = null
    private var udpJob: Job? = null

    private val shareCacheDir = File(userStore.getAppDir(), "companion_share_cache").apply { mkdirs() }
    private val uploadStagingDir = File(userStore.getAppDir(), "companion_uploads").apply { mkdirs() }

    private var tlsIdentity: CompanionCrypto.TlsIdentity? = null
    private var currentPairingCode: String = ""
    private var currentPairingExpiresAt: Long = 0L
    private var failedPairAttempts = 0
    private var pairLockoutUntilMs = 0L

    private val preparedShares = ConcurrentHashMap<String, PreparedShareEntry>()
    private val outgoingQueue = ConcurrentHashMap<String, OutgoingTransferItemDto>()
    private val outgoingControlFlags = ConcurrentHashMap<String, String>() // ACTIVE, PAUSED, CANCELLED
    private val uploadSessions = ConcurrentHashMap<String, ActiveUploadSession>()
    private val transfersById = ConcurrentHashMap<String, DesktopCompanionTransferItem>()

    private val _uiState = MutableStateFlow(CompanionServerUiState())
    val uiState: StateFlow<CompanionServerUiState> = _uiState.asStateFlow()

    @Synchronized
    fun start(preferredPort: Int = userStore.getSettings().companionPort) {
        if (httpsServer != null) {
            refreshUiState()
            return
        }
        val (pcId, pcName) = userStore.ensureCompanionDeviceIdentity()
        runCatching {
            val identity = CompanionCrypto.loadOrCreateIdentity(userStore.getAppDir(), pcName)
            tlsIdentity = identity
            val sslContext = identity.buildServerSslContext()

            var boundServer: HttpsServer? = null
            var boundPort = preferredPort.coerceIn(1024, 65000)
            for (candidate in boundPort..(boundPort + 10)) {
                val attempt = runCatching {
                    HttpsServer.create(InetSocketAddress("0.0.0.0", candidate), 32)
                }
                if (attempt.isSuccess) {
                    boundServer = attempt.getOrThrow()
                    boundPort = candidate
                    break
                }
            }
            val srv = boundServer ?: error("No available local port in range $boundPort..${boundPort + 10}")
            srv.httpsConfigurator = object : HttpsConfigurator(sslContext) {
                override fun configure(params: HttpsParameters) {
                    val sslParams = sslContext.defaultSSLParameters
                    params.cipherSuites = sslParams.cipherSuites
                    params.protocols = sslParams.protocols
                    params.setSSLParameters(sslParams)
                }
            }
            srv.executor = Executors.newCachedThreadPool()
            registerContexts(srv, pcName, identity)
            srv.start()
            httpsServer = srv

            generateNewPairingCodeInternal(boundPort)
            startUdpDiscoveryResponder(pcName, boundPort, identity.sha256Fingerprint)
            refreshUiState(lastError = null, portOverride = boundPort, pcIdOverride = pcId, pcNameOverride = pcName)
        }.onFailure { err ->
            stop()
            _uiState.value = _uiState.value.copy(
                isRunning = false,
                pcDeviceId = pcId,
                pcName = pcName,
                lastError = err.message ?: "Failed to start Companion HTTPS server"
            )
        }
    }

    @Synchronized
    fun stop() {
        runCatching { udpJob?.cancel() }
        udpJob = null
        runCatching { udpSocket?.close() }
        udpSocket = null
        runCatching { httpsServer?.stop(0) }
        httpsServer = null
        _uiState.value = _uiState.value.copy(isRunning = false)
    }

    @Synchronized
    fun regeneratePairingCode() {
        val port = httpsServer?.address?.port ?: userStore.getSettings().companionPort
        generateNewPairingCodeInternal(port)
        failedPairAttempts = 0
        pairLockoutUntilMs = 0L
        refreshUiState()
    }

    fun updatePcName(newName: String) {
        val clean = newName.trim().take(48)
        if (clean.isBlank()) return
        val current = userStore.getSettings()
        userStore.updateSettings(current.copy(companionDeviceName = clean))
        val port = httpsServer?.address?.port ?: current.companionPort
        if (httpsServer != null) {
            generateNewPairingCodeInternal(port)
        }
        refreshUiState()
    }

    fun disconnectDevice(deviceId: String) {
        userStore.revokePairedDevice(deviceId)
        refreshUiState()
    }

    fun forgetDevice(deviceId: String) {
        userStore.removePairedDevice(deviceId)
        refreshUiState()
    }

    fun resolveConflict(conflictId: String, useAndroidRemote: Boolean) {
        userStore.resolveCompanionConflict(conflictId, useRemote = useAndroidRemote)
        refreshUiState()
        onDataChanged()
    }

    fun refreshStateFromStore() {
        refreshUiState()
    }

    fun queueSendChapterToDevice(
        mangaId: Long,
        chapterId: Long,
        targetDeviceId: String,
        duplicatePolicy: String = userStore.getSettings().companionDuplicatePolicy,
        explicitSourceFile: File? = null
    ): String {
        val transferId = "w2a_${mangaId}_${chapterId}_${System.currentTimeMillis()}"
        val dev = userStore.getPairedDevices().find { it.deviceId == targetDeviceId && !it.isRevoked }
        val saved = userStore.getFavorites().find { it.id == mangaId }
            ?: userStore.getHistory().find { it.manga.id == mangaId }?.manga
        val ch = userStore.getCachedDetails(mangaId)?.chapters?.find { it.id == chapterId }
        val displayTitle = listOfNotNull(
            saved?.title ?: explicitSourceFile?.nameWithoutExtension,
            ch?.title?.takeIf { it.isNotBlank() }
        ).joinToString(" — ").ifBlank { "Chapter #$chapterId" }

        transfersById[transferId] = DesktopCompanionTransferItem(
            transferId = transferId,
            direction = DesktopTransferDirection.WINDOWS_TO_ANDROID,
            deviceId = targetDeviceId,
            deviceName = dev?.deviceName ?: "Android Device",
            mangaId = mangaId,
            chapterId = chapterId,
            title = displayTitle,
            fileName = explicitSourceFile?.name ?: "chapter_$chapterId.cbz",
            totalBytes = explicitSourceFile?.length() ?: 0L,
            state = "PREPARING",
            duplicatePolicy = duplicatePolicy,
            explicitSourceFile = explicitSourceFile
        )
        refreshUiState()

        serverScope.launch {
            runCatching {
                val (cbzFile, manifest) = downloadManager.prepareChapterCbzForShare(
                    mangaId = mangaId,
                    chapterId = chapterId,
                    store = userStore,
                    shareCacheDir = shareCacheDir,
                    transferId = transferId,
                    explicitSourceCbz = explicitSourceFile
                )
                preparedShares[transferId] = PreparedShareEntry(transferId, cbzFile, manifest)
                outgoingControlFlags[transferId] = "ACTIVE"
                outgoingQueue[transferId] = OutgoingTransferItemDto(
                    transferId = transferId,
                    targetDeviceId = targetDeviceId,
                    manifest = manifest,
                    duplicatePolicy = duplicatePolicy
                )
                transfersById[transferId]?.let { existing ->
                    transfersById[transferId] = existing.copy(
                        fileName = manifest.fileName,
                        totalBytes = manifest.fileSizeBytes,
                        sha256 = manifest.sha256,
                        state = "QUEUED",
                        updatedAt = System.currentTimeMillis()
                    )
                }
                refreshUiState()
            }.onFailure { err ->
                transfersById[transferId]?.let { existing ->
                    transfersById[transferId] = existing.copy(
                        state = "FAILED",
                        errorMessage = err.message ?: "Failed preparing CBZ",
                        updatedAt = System.currentTimeMillis()
                    )
                }
                refreshUiState()
            }
        }
        return transferId
    }

    fun queueExternalCbzToDevice(
        cbzFile: File,
        targetDeviceId: String,
        duplicatePolicy: String = userStore.getSettings().companionDuplicatePolicy
    ): String {
        val synthMangaId = -(kotlin.math.abs(cbzFile.absolutePath.hashCode().toLong()) + 20_000L)
        val synthChapterId = synthMangaId * 10L - 1L
        return queueSendChapterToDevice(
            mangaId = synthMangaId,
            chapterId = synthChapterId,
            targetDeviceId = targetDeviceId,
            duplicatePolicy = duplicatePolicy,
            explicitSourceFile = cbzFile
        )
    }

    fun pauseTransfer(transferId: String) {
        outgoingControlFlags[transferId] = "PAUSED"
        transfersById[transferId]?.let {
            if (it.state == "QUEUED" || it.state == "TRANSFERRING" || it.state == "PREPARING") {
                transfersById[transferId] = it.copy(state = "PAUSED", updatedAt = System.currentTimeMillis())
            }
        }
        refreshUiState()
    }

    fun resumeTransfer(transferId: String) {
        outgoingControlFlags[transferId] = "ACTIVE"
        transfersById[transferId]?.let {
            if (it.state == "PAUSED" || it.state == "FAILED") {
                if (it.direction == DesktopTransferDirection.WINDOWS_TO_ANDROID && !preparedShares.containsKey(transferId)) {
                    queueSendChapterToDevice(it.mangaId, it.chapterId, it.deviceId, it.duplicatePolicy, it.explicitSourceFile)
                    return
                }
                transfersById[transferId] = it.copy(state = "QUEUED", errorMessage = null, updatedAt = System.currentTimeMillis())
            }
        }
        refreshUiState()
    }

    fun cancelTransfer(transferId: String) {
        outgoingControlFlags[transferId] = "CANCELLED"
        outgoingQueue.remove(transferId)
        preparedShares.remove(transferId)?.let { runCatching { it.file.delete() } }
        uploadSessions.remove(transferId)?.let { runCatching { it.dir.deleteRecursively() } }
        transfersById[transferId]?.let {
            transfersById[transferId] = it.copy(state = "CANCELLED", updatedAt = System.currentTimeMillis())
        }
        refreshUiState()
    }

    fun clearFinishedTransfers() {
        val toRemove = transfersById.values
            .filter { it.state in setOf("COMPLETED", "FAILED", "CANCELLED", "SKIPPED_DUPLICATE") }
            .map { it.transferId }
        toRemove.forEach { transfersById.remove(it) }
        refreshUiState()
    }

    private fun registerContexts(srv: HttpsServer, pcName: String, identity: CompanionCrypto.TlsIdentity) {
        // 1. Pairing exchange (unauthenticated only with valid expiring code)
        srv.createContext("/api/v1/pair") { ex ->
            runCatching {
                if (!ex.requestMethod.equals("POST", ignoreCase = true)) {
                    sendJson(ex, 405, """{"error":"Method not allowed"}""")
                    return@createContext
                }
                val now = System.currentTimeMillis()
                if (now < pairLockoutUntilMs) {
                    val waitSec = ((pairLockoutUntilMs - now) / 1000L).coerceAtLeast(1L)
                    val err = PairExchangeResponse(
                        accepted = false,
                        errorMessage = "Too many failed pairing attempts. Try again in ${waitSec}s or regenerate code on PC."
                    )
                    sendJson(ex, 429, json.encodeToString(err))
                    return@createContext
                }

                val reqBody = ex.requestBody.bufferedReader(Charsets.UTF_8).readText()
                val req = json.decodeFromString<PairExchangeRequest>(reqBody)
                val normProvided = CompanionCrypto.normalizePairingCode(req.code)
                val normExpected = CompanionCrypto.normalizePairingCode(currentPairingCode)

                if (normExpected.isBlank() || currentPairingExpiresAt <= now) {
                    val err = PairExchangeResponse(
                        accepted = false,
                        errorMessage = "Pairing code expired. Regenerate the QR/pairing code on Windows."
                    )
                    sendJson(ex, 403, json.encodeToString(err))
                    return@createContext
                }

                if (!CompanionCrypto.constantTimeEquals(normProvided, normExpected)) {
                    failedPairAttempts++
                    if (failedPairAttempts >= 5) {
                        pairLockoutUntilMs = now + 60_000L
                    }
                    val err = PairExchangeResponse(
                        accepted = false,
                        errorMessage = "Invalid pairing code."
                    )
                    sendJson(ex, 403, json.encodeToString(err))
                    return@createContext
                }

                failedPairAttempts = 0
                val deviceId = req.deviceId.trim().take(64).ifBlank {
                    "android-" + CompanionCrypto.generateSecureTokenHex(8)
                }
                val bearerToken = CompanionCrypto.generateSecureTokenHex(32)
                val remoteAddr = ex.remoteAddress?.address?.hostAddress
                val deviceInfo = PairedDeviceInfo(
                    deviceId = deviceId,
                    deviceName = req.deviceName.trim().take(64).ifBlank { "Android Device" },
                    platform = req.platform.trim().take(24).ifBlank { "ANDROID" },
                    pairedAt = now,
                    lastSeenAt = now,
                    lastAddress = remoteAddr,
                    isRevoked = false
                )
                userStore.registerPairedDevice(deviceInfo, bearerToken)
                // Consume current code and auto-generate a fresh one so replay fails
                generateNewPairingCodeInternal(srv.address.port)
                refreshUiState()

                val okResp = PairExchangeResponse(
                    accepted = true,
                    deviceId = deviceId,
                    deviceToken = bearerToken,
                    pcName = userStore.ensureCompanionDeviceIdentity().second,
                    serverCertSha256 = identity.sha256Fingerprint
                )
                sendJson(ex, 200, json.encodeToString(okResp))
            }.onFailure { err ->
                sendJson(ex, 400, """{"accepted":false,"errorMessage":"${escapeJson(err.message ?: "Pairing error")}"}""")
            }
        }

        // 2. Authenticated status
        srv.createContext("/api/v1/status") { ex ->
            val device = requireAuthenticatedDevice(ex) ?: return@createContext
            val currentName = userStore.ensureCompanionDeviceIdentity().second
            val pendingForDevice = outgoingQueue.values.count { it.targetDeviceId == device.deviceId }
            val dto = CompanionServerStatusDto(
                pcName = currentName,
                certSha256 = identity.sha256Fingerprint,
                favoritesCount = userStore.getFavorites().size,
                historyCount = userStore.getHistory().size,
                downloadedMangaCount = downloadManager.getAllDownloadedManga(userStore).size,
                pendingOutgoingCount = pendingForDevice
            )
            sendJson(ex, 200, json.encodeToString(dto))
        }

        // 3. Catalog of downloadable / imported manga & chapters on Windows
        srv.createContext("/api/v1/library/catalog") { ex ->
            requireAuthenticatedDevice(ex) ?: return@createContext
            val catalog = downloadManager.getCompanionCatalog(userStore)
            sendJson(ex, 200, json.encodeToString(catalog))
        }

        // 4. Cover streaming endpoint
        srv.createContext("/api/v1/library/cover") { ex ->
            requireAuthenticatedDevice(ex) ?: return@createContext
            val mangaIdStr = ex.requestURI.path.substringAfterLast('/')
            val mangaId = mangaIdStr.toLongOrNull()
            if (mangaId == null) {
                sendJson(ex, 400, """{"error":"Invalid mangaId"}""")
                return@createContext
            }
            val saved = userStore.getFavorites().find { it.id == mangaId }
                ?: userStore.getHistory().find { it.manga.id == mangaId }?.manga
            val localFile = downloadManager.resolveLocalCoverFile(mangaId, saved)
            if (localFile != null && localFile.exists()) {
                val contentType = when (localFile.extension.lowercase()) {
                    "png" -> "image/png"
                    "webp" -> "image/webp"
                    else -> "image/jpeg"
                }
                ex.responseHeaders.add("Content-Type", contentType)
                ex.sendResponseHeaders(200, localFile.length())
                localFile.inputStream().buffered(32 * 1024).use { input ->
                    ex.responseBody.use { out -> input.copyTo(out, 32 * 1024) }
                }
                return@createContext
            }
            val remoteCover = saved?.largeCoverUrl ?: saved?.coverUrl
            val svc = service
            if (svc != null && !remoteCover.isNullOrBlank() && remoteCover.startsWith("http")) {
                val ok = runCatching {
                    val pubUrl = saved?.publicUrl.orEmpty()
                    val req = okhttp3.Request.Builder().url(remoteCover)
                        .apply { if (pubUrl.startsWith("http")) header("Referer", pubUrl) }
                        .build()
                    svc.httpClient.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) error("HTTP ${resp.code}")
                        val cType = resp.header("Content-Type") ?: "image/jpeg"
                        val len = resp.body.contentLength()
                        ex.responseHeaders.add("Content-Type", cType)
                        ex.sendResponseHeaders(200, if (len > 0) len else 0L)
                        resp.body.byteStream().use { input ->
                            ex.responseBody.use { out -> input.copyTo(out, 32 * 1024) }
                        }
                    }
                }.isSuccess
                if (ok) return@createContext
            }
            sendJson(ex, 404, """{"error":"Cover not available"}""")
        }

        // 5. Prepare CBZ on demand (Android pulling a specific chapter from Windows library)
        srv.createContext("/api/v1/cbz/prepare") { ex ->
            val dev = requireAuthenticatedDevice(ex) ?: return@createContext
            runCatching {
                val body = ex.requestBody.bufferedReader(Charsets.UTF_8).readText()
                val req = json.decodeFromString<CompanionPrepareRequest>(body)
                val transferId = "pull_${req.mangaId}_${req.chapterId}_${System.currentTimeMillis()}"
                val (cbzFile, manifest) = downloadManager.prepareChapterCbzForShare(
                    mangaId = req.mangaId,
                    chapterId = req.chapterId,
                    store = userStore,
                    shareCacheDir = shareCacheDir,
                    transferId = transferId
                )
                preparedShares[transferId] = PreparedShareEntry(transferId, cbzFile, manifest)
                outgoingControlFlags[transferId] = "ACTIVE"
                transfersById[transferId] = DesktopCompanionTransferItem(
                    transferId = transferId,
                    direction = DesktopTransferDirection.WINDOWS_TO_ANDROID,
                    deviceId = dev.deviceId,
                    deviceName = dev.deviceName,
                    mangaId = req.mangaId,
                    chapterId = req.chapterId,
                    title = "${manifest.mangaMeta.title} — ${manifest.chapterMeta.title}",
                    fileName = manifest.fileName,
                    totalBytes = manifest.fileSizeBytes,
                    sha256 = manifest.sha256,
                    state = "TRANSFERRING"
                )
                refreshUiState()
                sendJson(ex, 200, json.encodeToString(manifest))
            }.onFailure { err ->
                sendJson(ex, 400, """{"error":"${escapeJson(err.message ?: "Prepare failed")}"}""")
            }
        }

        // 6. Streaming chunked CBZ download (Range & query offset/length supported)
        srv.createContext("/api/v1/cbz/download") { ex ->
            requireAuthenticatedDevice(ex) ?: return@createContext
            runCatching {
                val transferId = ex.requestURI.path.substringAfterLast('/')
                val prepared = preparedShares[transferId]
                if (prepared == null || !prepared.file.exists()) {
                    sendJson(ex, 404, """{"error":"Transfer archive not found"}""")
                    return@createContext
                }
                val ctrl = outgoingControlFlags[transferId]
                if (ctrl == "PAUSED") {
                    sendJson(ex, 409, """{"error":"Transfer paused on PC"}""")
                    return@createContext
                }
                if (ctrl == "CANCELLED") {
                    sendJson(ex, 410, """{"error":"Transfer cancelled on PC"}""")
                    return@createContext
                }

                val file = prepared.file
                val fileLen = file.length()
                val queryParams = parseQuery(ex.requestURI.rawQuery.orEmpty())
                val rangeHeader = ex.requestHeaders.getFirst("Range")

                var start = queryParams["offset"]?.toLongOrNull() ?: 0L
                var len = queryParams["length"]?.toLongOrNull() ?: (fileLen - start)

                if (rangeHeader != null && rangeHeader.startsWith("bytes=", ignoreCase = true)) {
                    val spec = rangeHeader.substring(6).substringBefore(',')
                    val parts = spec.split('-')
                    val rStart = parts.getOrNull(0)?.toLongOrNull() ?: 0L
                    val rEnd = parts.getOrNull(1)?.toLongOrNull() ?: (fileLen - 1L)
                    start = rStart.coerceIn(0L, fileLen)
                    len = ((rEnd - start) + 1L).coerceAtLeast(0L)
                }

                start = start.coerceIn(0L, fileLen)
                val actualLen = len.coerceAtMost(fileLen - start).coerceAtLeast(0L)

                ex.responseHeaders.add("Content-Type", "application/octet-stream")
                ex.responseHeaders.add("Accept-Ranges", "bytes")
                val statusCode = if (start > 0L || actualLen < fileLen) {
                    val endByte = (start + actualLen - 1L).coerceAtLeast(start)
                    ex.responseHeaders.add("Content-Range", "bytes $start-$endByte/$fileLen")
                    206
                } else 200

                ex.sendResponseHeaders(statusCode, actualLen)
                RandomAccessFile(file, "r").use { raf ->
                    raf.seek(start)
                    ex.responseBody.use { out ->
                        val buf = ByteArray(64 * 1024)
                        var remaining = actualLen
                        while (remaining > 0L) {
                            val toRead = minOf(buf.size.toLong(), remaining).toInt()
                            val n = raf.read(buf, 0, toRead)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                            remaining -= n
                        }
                    }
                }
            }.onFailure { err ->
                runCatching { sendJson(ex, 500, """{"error":"${escapeJson(err.message ?: "Stream error")}"}""") }
            }
        }

        // 7. Pending outgoing transfers & live control feedback
        srv.createContext("/api/v1/transfers/pending") { ex ->
            val dev = requireAuthenticatedDevice(ex) ?: return@createContext
            val list = outgoingQueue.values
                .filter { it.targetDeviceId == dev.deviceId || it.targetDeviceId.isBlank() }
                .filter { outgoingControlFlags[it.transferId] != "CANCELLED" }
                .sortedBy { it.createdAt }
            sendJson(ex, 200, json.encodeToString(list))
        }

        srv.createContext("/api/v1/transfers/status") { ex ->
            val dev = requireAuthenticatedDevice(ex) ?: return@createContext
            runCatching {
                val report = json.decodeFromString<TransferStatusReportDto>(
                    ex.requestBody.bufferedReader(Charsets.UTF_8).readText()
                )
                transfersById[report.transferId]?.let { existing ->
                    transfersById[report.transferId] = existing.copy(
                        transferredBytes = report.bytesTransferred.coerceAtLeast(0L),
                        totalBytes = report.totalBytes.takeIf { it > 0L } ?: existing.totalBytes,
                        speedBytesPerSec = report.speedBytesPerSec,
                        state = report.state,
                        errorMessage = report.message,
                        deviceId = dev.deviceId,
                        deviceName = dev.deviceName,
                        updatedAt = System.currentTimeMillis()
                    )
                }
                if (report.state in setOf("COMPLETED", "CANCELLED", "SKIPPED_DUPLICATE")) {
                    outgoingQueue.remove(report.transferId)
                    preparedShares.remove(report.transferId)?.let { runCatching { it.file.delete() } }
                }
                refreshUiState()
                val desiredControl = outgoingControlFlags[report.transferId] ?: "ACTIVE"
                sendJson(ex, 200, """{"control":"$desiredControl"}""")
            }.onFailure { err ->
                sendJson(ex, 400, """{"error":"${escapeJson(err.message ?: "Invalid report")}"}""")
            }
        }

        // 8. Android -> Windows Resumable Chunked CBZ Upload
        srv.createContext("/api/v1/cbz/upload/init") { ex ->
            val dev = requireAuthenticatedDevice(ex) ?: return@createContext
            runCatching {
                val req = json.decodeFromString<UploadInitRequest>(
                    ex.requestBody.bufferedReader(Charsets.UTF_8).readText()
                )
                val freeBytes = downloadManager.defaultDownloadsDir.usableSpace
                if (freeBytes < req.fileSizeBytes + 20L * 1024L * 1024L) {
                    val out = UploadInitResponse(
                        uploadId = "",
                        status = "INSUFFICIENT_STORAGE",
                        freeStorageBytes = freeBytes,
                        message = "Not enough free disk space on PC (${freeBytes / (1024 * 1024)} MB available)."
                    )
                    sendJson(ex, 507, json.encodeToString(out))
                    return@createContext
                }

                val existingBySha = userStore.findChapterByCbzSha(req.sha256)
                val existingChapter = downloadManager.isChapterDownloaded(req.mangaMeta.mangaId, req.chapterMeta.chapterId)
                val isDuplicate = existingBySha != null || existingChapter
                val effectivePolicy = req.duplicatePolicy.ifBlank { userStore.getSettings().companionDuplicatePolicy }

                if (isDuplicate && effectivePolicy.equals("SKIP", ignoreCase = true)) {
                    val skipped = UploadInitResponse(
                        uploadId = req.transferId,
                        status = "SKIPPED",
                        existingFileSha256 = req.sha256,
                        freeStorageBytes = freeBytes,
                        message = "Skipped: matching chapter already exists on PC."
                    )
                    sendJson(ex, 200, json.encodeToString(skipped))
                    return@createContext
                }
                if (isDuplicate && effectivePolicy.equals("ASK", ignoreCase = true)) {
                    val dup = UploadInitResponse(
                        uploadId = req.transferId,
                        status = "DUPLICATE_EXISTS",
                        existingFileSha256 = req.sha256,
                        freeStorageBytes = freeBytes,
                        message = "Chapter already exists on PC."
                    )
                    sendJson(ex, 200, json.encodeToString(dup))
                    return@createContext
                }

                val uploadId = req.transferId.replace(Regex("[^a-zA-Z0-9_-]"), "_").ifBlank {
                    "up_${System.currentTimeMillis()}"
                }
                val sessDir = File(uploadStagingDir, uploadId).apply { mkdirs() }
                val metaFile = File(sessDir, "chunks.idx")
                val partFile = File(sessDir, "payload.part")

                val session = uploadSessions.getOrPut(uploadId) {
                    val existingChunks = if (metaFile.exists()) {
                        metaFile.readLines().mapNotNull { it.trim().toIntOrNull() }.toMutableSet()
                    } else ConcurrentHashMap.newKeySet()
                    ActiveUploadSession(
                        uploadId = uploadId,
                        initReq = req,
                        deviceId = dev.deviceId,
                        deviceName = dev.deviceName,
                        dir = sessDir,
                        partFile = partFile,
                        receivedChunks = existingChunks
                    )
                }

                transfersById[uploadId] = DesktopCompanionTransferItem(
                    transferId = uploadId,
                    direction = DesktopTransferDirection.ANDROID_TO_WINDOWS,
                    deviceId = dev.deviceId,
                    deviceName = dev.deviceName,
                    mangaId = req.mangaMeta.mangaId,
                    chapterId = req.chapterMeta.chapterId,
                    title = "${req.mangaMeta.title} — ${req.chapterMeta.title}",
                    fileName = req.fileName,
                    totalBytes = req.fileSizeBytes,
                    transferredBytes = (session.receivedChunks.size.toLong() * req.chunkSizeBytes).coerceAtMost(req.fileSizeBytes),
                    state = "TRANSFERRING",
                    duplicatePolicy = effectivePolicy,
                    sha256 = req.sha256
                )
                refreshUiState()

                val resp = UploadInitResponse(
                    uploadId = uploadId,
                    status = "READY",
                    receivedChunkIndices = session.receivedChunks.sorted(),
                    freeStorageBytes = freeBytes
                )
                sendJson(ex, 200, json.encodeToString(resp))
            }.onFailure { err ->
                sendJson(ex, 400, """{"status":"ERROR","message":"${escapeJson(err.message ?: "Upload init failed")}"}""")
            }
        }

        srv.createContext("/api/v1/cbz/upload/chunk") { ex ->
            requireAuthenticatedDevice(ex) ?: return@createContext
            runCatching {
                val segments = ex.requestURI.path.trimEnd('/').split('/')
                if (segments.size < 2) {
                    sendJson(ex, 400, """{"error":"Missing chunk path"}""")
                    return@createContext
                }
                val chunkIdx = segments.last().toIntOrNull()
                val uploadId = segments[segments.size - 2]
                val session = uploadSessions[uploadId]
                if (session == null || chunkIdx == null || chunkIdx < 0 || chunkIdx >= session.initReq.totalChunks) {
                    sendJson(ex, 404, """{"error":"Unknown upload session or chunk index"}""")
                    return@createContext
                }

                val offset = chunkIdx.toLong() * session.initReq.chunkSizeBytes.toLong()
                var bytesWritten = 0L
                synchronized(session.partFile) {
                    RandomAccessFile(session.partFile, "rw").use { raf ->
                        raf.seek(offset)
                        val buf = ByteArray(64 * 1024)
                        ex.requestBody.use { input ->
                            while (true) {
                                val n = input.read(buf)
                                if (n <= 0) break
                                raf.write(buf, 0, n)
                                bytesWritten += n
                            }
                        }
                    }
                    session.receivedChunks.add(chunkIdx)
                    File(session.dir, "chunks.idx").appendText("$chunkIdx\n")
                }

                val now = System.currentTimeMillis()
                val dt = ((now - session.lastUpdatedAt).coerceAtLeast(1L)) / 1000.0
                session.lastUpdatedAt = now
                val speed = (bytesWritten / dt).toLong()
                val estTotalTransferred = minOf(
                    session.initReq.fileSizeBytes,
                    session.receivedChunks.size.toLong() * session.initReq.chunkSizeBytes.toLong()
                )
                transfersById[uploadId]?.let { existing ->
                    transfersById[uploadId] = existing.copy(
                        transferredBytes = estTotalTransferred,
                        speedBytesPerSec = speed,
                        state = "TRANSFERRING",
                        updatedAt = now
                    )
                }
                refreshUiState()
                sendJson(ex, 200, """{"received":true,"chunkIndex":$chunkIdx}""")
            }.onFailure { err ->
                sendJson(ex, 500, """{"error":"${escapeJson(err.message ?: "Chunk error")}"}""")
            }
        }

        srv.createContext("/api/v1/cbz/upload/commit") { ex ->
            requireAuthenticatedDevice(ex) ?: return@createContext
            runCatching {
                val uploadId = ex.requestURI.path.trimEnd('/').substringAfterLast('/')
                val session = uploadSessions[uploadId]
                    ?: error("Upload session '$uploadId' not found")
                val req = session.initReq
                if (session.receivedChunks.size < req.totalChunks) {
                    val missing = (0 until req.totalChunks).filter { it !in session.receivedChunks }.take(10)
                    error("Missing chunks (${missing.joinToString()}); resume upload.")
                }

                val actualSize = session.partFile.length()
                if (req.fileSizeBytes > 0L && actualSize != req.fileSizeBytes) {
                    error("File size mismatch (expected ${req.fileSizeBytes}, got $actualSize)")
                }

                val actualSha = CompanionCbzArchive.computeFileSha256(session.partFile)
                if (!CompanionCrypto.constantTimeEquals(actualSha.lowercase(), req.sha256.trim().lowercase())) {
                    transfersById[uploadId]?.let {
                        transfersById[uploadId] = it.copy(state = "FAILED", errorMessage = "SHA-256 verification failed")
                    }
                    refreshUiState()
                    error("SHA-256 verification failed (expected ${req.sha256.take(12)}..., got ${actualSha.take(12)}...)")
                }

                val pkgMeta = CbzPackageMeta(
                    manga = req.mangaMeta,
                    chapter = req.chapterMeta
                )
                val commitRes = downloadManager.importCompanionCbz(
                    cbzFile = session.partFile,
                    store = userStore,
                    explicitMeta = pkgMeta,
                    sha256 = actualSha,
                    duplicatePolicy = req.duplicatePolicy.ifBlank { "REPLACE" },
                    fallbackTitle = req.mangaMeta.title.ifBlank { File(req.fileName).nameWithoutExtension }
                )

                uploadSessions.remove(uploadId)
                runCatching { session.dir.deleteRecursively() }
                transfersById[uploadId]?.let {
                    transfersById[uploadId] = it.copy(
                        transferredBytes = req.fileSizeBytes,
                        state = "COMPLETED",
                        errorMessage = null,
                        updatedAt = System.currentTimeMillis()
                    )
                }
                refreshUiState()
                onDataChanged()
                sendJson(ex, 200, json.encodeToString(commitRes))
            }.onFailure { err ->
                sendJson(ex, 400, json.encodeToString(UploadCommitResponse(success = false, message = err.message)))
            }
        }

        // 9. Exact Reading Progress & Conflict Sync
        srv.createContext("/api/v1/sync/progress") { ex ->
            requireAuthenticatedDevice(ex) ?: return@createContext
            runCatching {
                val reqBody = ex.requestBody.bufferedReader(Charsets.UTF_8).readText()
                val req = if (reqBody.isBlank()) {
                    CompanionSyncRequest(deviceId = "android", deviceName = "Android")
                } else {
                    json.decodeFromString<CompanionSyncRequest>(reqBody)
                }
                val resp = userStore.applyCompanionSync(req)
                refreshUiState(lastSyncAtOverride = System.currentTimeMillis())
                onDataChanged()
                sendJson(ex, 200, json.encodeToString(resp))
            }.onFailure { err ->
                sendJson(ex, 400, """{"error":"${escapeJson(err.message ?: "Sync failed")}"}""")
            }
        }
    }

    private fun requireAuthenticatedDevice(ex: HttpExchange): PairedDeviceInfo? {
        val auth = ex.requestHeaders.getFirst("Authorization").orEmpty()
        val token = auth.removePrefix("Bearer ").trim()
        val device = userStore.authenticateCompanionToken(token)
        if (device == null) {
            sendJson(ex, 401, """{"error":"Unauthorized or revoked device token"}""")
            return null
        }
        val remoteIp = ex.remoteAddress?.address?.hostAddress
        userStore.touchPairedDevice(device.deviceId, remoteIp)
        return device
    }

    private fun generateNewPairingCodeInternal(port: Int) {
        currentPairingCode = CompanionCrypto.generateShortPairingCode()
        currentPairingExpiresAt = System.currentTimeMillis() + 5L * 60_000L
        val ips = detectLanIpv4Addresses()
        val fp = tlsIdentity?.sha256Fingerprint.orEmpty()
        val pcName = userStore.ensureCompanionDeviceIdentity().second
        val qrPayload = CompanionPairingPayload(
            hosts = ips,
            port = port,
            fingerprint = fp,
            code = currentPairingCode,
            expiresAt = currentPairingExpiresAt,
            pcName = pcName
        )
        _uiState.value = _uiState.value.copy(
            hostIps = ips,
            port = port,
            certFingerprint = fp,
            pairingCode = currentPairingCode,
            pairingExpiresAt = currentPairingExpiresAt,
            pairingQrUri = qrPayload.toQrUri(),
            pcName = pcName
        )
    }

    private fun refreshUiState(
        lastError: String? = _uiState.value.lastError,
        portOverride: Int? = null,
        pcIdOverride: String? = null,
        pcNameOverride: String? = null,
        lastSyncAtOverride: Long? = null
    ) {
        val (pcId, pcName) = userStore.ensureCompanionDeviceIdentity()
        val port = portOverride ?: httpsServer?.address?.port ?: userStore.getSettings().companionPort
        val ips = detectLanIpv4Addresses()
        val fp = tlsIdentity?.sha256Fingerprint ?: _uiState.value.certFingerprint
        val qrUri = if (currentPairingCode.isNotBlank() && fp.isNotBlank()) {
            CompanionPairingPayload(
                hosts = ips,
                port = port,
                fingerprint = fp,
                code = currentPairingCode,
                expiresAt = currentPairingExpiresAt,
                pcName = pcNameOverride ?: pcName
            ).toQrUri()
        } else ""

        _uiState.value = _uiState.value.copy(
            isRunning = httpsServer != null,
            pcDeviceId = pcIdOverride ?: pcId,
            pcName = pcNameOverride ?: pcName,
            hostIps = ips,
            port = port,
            certFingerprint = fp,
            pairingCode = currentPairingCode,
            pairingExpiresAt = currentPairingExpiresAt,
            pairingQrUri = qrUri,
            pairedDevices = userStore.getPairedDevices(),
            transfers = transfersById.values.sortedByDescending { it.updatedAt },
            conflicts = userStore.getCompanionConflicts(),
            lastError = lastError,
            lastSyncAt = lastSyncAtOverride ?: _uiState.value.lastSyncAt
        )
    }

    private fun startUdpDiscoveryResponder(pcName: String, httpsPort: Int, fingerprint: String) {
        udpJob?.cancel()
        runCatching { udpSocket?.close() }
        udpJob = serverScope.launch {
            runCatching {
                val sock = DatagramSocket(DEFAULT_DISCOVERY_UDP_PORT, InetAddress.getByName("0.0.0.0")).apply {
                    broadcast = true
                    soTimeout = 1500
                }
                udpSocket = sock
                val buf = ByteArray(512)
                while (isActive) {
                    try {
                        val packet = DatagramPacket(buf, buf.size)
                        sock.receive(packet)
                        val msg = String(packet.data, 0, packet.length, Charsets.UTF_8).trim()
                        if (msg == "KOTATSU_DISCOVER_V1") {
                            val replyIp = detectBestLanIpForTarget(packet.address)
                            val beacon = CompanionDiscoveryBeacon(
                                pcName = userStore.ensureCompanionDeviceIdentity().second.ifBlank { pcName },
                                host = replyIp,
                                port = httpsPort,
                                fingerprint = fingerprint,
                                hasActiveCode = currentPairingExpiresAt > System.currentTimeMillis()
                            )
                            val outBytes = json.encodeToString(beacon).toByteArray(Charsets.UTF_8)
                            sock.send(DatagramPacket(outBytes, outBytes.size, packet.address, packet.port))
                        }
                    } catch (_: SocketTimeoutException) {
                        // Continue listening
                    }
                }
            }
        }
    }

    private fun detectBestLanIpForTarget(remote: InetAddress?): String {
        val ips = detectLanIpv4Addresses()
        if (remote == null) return ips.firstOrNull() ?: "127.0.0.1"
        val rBytes = remote.address
        if (rBytes.size == 4) {
            ips.firstOrNull { ip ->
                val parts = ip.split('.').mapNotNull { it.toIntOrNull()?.toByte() }
                parts.size == 4 && parts[0] == rBytes[0] && parts[1] == rBytes[1] && parts[2] == rBytes[2]
            }?.let { return it }
        }
        return ips.firstOrNull() ?: "127.0.0.1"
    }

    fun detectLanIpv4Addresses(): List<String> {
        val result = mutableListOf<String>()
        runCatching {
            NetworkInterface.getNetworkInterfaces().asSequence()
                .filter { it.isUp && !it.isLoopback && !it.isVirtual }
                .forEach { iface ->
                    iface.inetAddresses.asSequence()
                        .filterIsInstance<Inet4Address>()
                        .filter { !it.isLoopbackAddress && (it.isSiteLocalAddress || it.hostAddress.startsWith("192.168.") || it.hostAddress.startsWith("10.") || it.hostAddress.startsWith("172.")) }
                        .forEach { addr ->
                            val ip = addr.hostAddress
                            if (ip !in result) result.add(ip)
                        }
                }
        }
        return result.ifEmpty { listOf("127.0.0.1") }
    }

    private fun sendJson(ex: HttpExchange, code: Int, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        ex.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
        ex.sendResponseHeaders(code, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    private fun parseQuery(rawQuery: String): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        if (rawQuery.isBlank()) return map
        rawQuery.split('&').forEach { pair ->
            val idx = pair.indexOf('=')
            if (idx > 0) {
                val k = URLDecoder.decode(pair.substring(0, idx), "UTF-8")
                val v = URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
                map[k] = v
            }
        }
        return map
    }

    private fun escapeJson(s: String): String =
        s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ").replace("\r", " ")
}
