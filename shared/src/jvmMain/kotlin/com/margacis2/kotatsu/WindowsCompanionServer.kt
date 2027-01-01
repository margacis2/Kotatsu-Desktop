package com.margacis2.kotatsu

import com.margacis2.kotatsu.companion.core.*
import com.margacis2.kotatsu.companion.core.translation.PcTranslateCapabilitiesDto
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
import java.io.File
import java.io.RandomAccessFile
import java.net.*
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Semaphore
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket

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
    val manifest: CbzTransferManifest,
    val targetDeviceId: String = ""
)

private data class ActivePairChallenge(
    val keyPair: java.security.KeyPair,
    val serverPubB64: String,
    val nonce: String,
    val expiresAt: Long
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
    private val pcAiHandler: PcAiOffloadHandler? = null,
    private val translationServer: PcTranslationServer? = null,
    private val onDataChanged: () -> Unit = {}
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val serverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var httpBackend: HttpServer? = null
    private var tlsServerSocket: SSLServerSocket? = null
    private var tlsAcceptJob: Job? = null
    private var bridgeExecutor: ExecutorService? = null
    @Volatile
    private var publicPort: Int = 0
    private val loopbackRemoteIps = ConcurrentHashMap<Int, String>()
    private var udpSocket: DatagramSocket? = null
    private var udpJob: Job? = null

    private val shareCacheDir = File(userStore.getAppDir(), "companion_share_cache").apply { mkdirs() }
    private val uploadStagingDir = File(userStore.getAppDir(), "companion_uploads").apply { mkdirs() }
    private val sharedArtifactsDir = File(userStore.getAppDir(), "companion_artifacts").apply { mkdirs() }
    private val sharedArtifactIndex = ConcurrentHashMap<String, ProcessedArtifactDescriptorDto>()

    private var tlsIdentity: CompanionCrypto.TlsIdentity? = null
    private var currentPairingCode: String = ""
    private var currentPairingExpiresAt: Long = 0L
    private var failedPairAttempts = 0
    private var pairLockoutUntilMs = 0L

    private val preparedShares = ConcurrentHashMap<String, PreparedShareEntry>()
    private val outgoingQueue = ConcurrentHashMap<String, OutgoingTransferItemDto>()
    private val outgoingControlFlags = ConcurrentHashMap<String, String>() // ACTIVE, PAUSED, CANCELLED
    private val uploadSessions = ConcurrentHashMap<String, ActiveUploadSession>()
    private val pairChallenges = ConcurrentHashMap<String, ActivePairChallenge>()
    private val transfersById = ConcurrentHashMap<String, DesktopCompanionTransferItem>()
    private val aiJobs = ConcurrentHashMap<String, PcRemoteAiJobStatusDto>()
    private val aiJobCoroutines = ConcurrentHashMap<String, Job>()
    private val aiInFlight = ConcurrentHashMap<String, Pair<String, Deferred<Any>>>()
    private val aiPerDeviceActive = ConcurrentHashMap<String, AtomicInteger>()
    private val aiGlobalAdmissions = Semaphore(MAX_GLOBAL_AI_QUEUE, true)

    private val _uiState = MutableStateFlow(CompanionServerUiState())
    val uiState: StateFlow<CompanionServerUiState> = _uiState.asStateFlow()

    @Synchronized
    fun start(preferredPort: Int = userStore.getSettings().companionPort) {
        if (tlsServerSocket != null && httpBackend != null) {
            refreshUiState()
            return
        }
        val (pcId, pcName) = userStore.ensureCompanionDeviceIdentity()
        runCatching {
            val identity = CompanionCrypto.loadOrCreateIdentity(userStore.getAppDir(), pcName)
            tlsIdentity = identity
            val sslContext = identity.buildServerSslContext()

            val backend = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 64)
            // Keep maxPool=corePool with allowCoreThreadTimeOut(true): ArrayBlockingQueue only creates
            // extra threads after the queue fills, which would otherwise pin HTTP handlers to 4 threads
            // and starve /api/v1/status or /cancel behind 4 in-flight remote AI requests.
            backend.executor = ThreadPoolExecutor(
                32,
                32,
                60L,
                TimeUnit.SECONDS,
                ArrayBlockingQueue(64),
                ThreadPoolExecutor.AbortPolicy()
            ).apply {
                allowCoreThreadTimeOut(true)
            }
            registerContexts(backend, pcName, identity)
            backend.start()
            val backendPort = backend.address.port

            val ssf = sslContext.serverSocketFactory
            var boundSslSocket: SSLServerSocket? = null
            var boundPort = preferredPort.coerceIn(1024, 65000)
            for (candidate in boundPort..(boundPort + 10)) {
                val attempt = runCatching {
                    (ssf.createServerSocket() as SSLServerSocket).apply {
                        reuseAddress = true
                        bind(InetSocketAddress("0.0.0.0", candidate), 64)
                    }
                }
                if (attempt.isSuccess) {
                    boundSslSocket = attempt.getOrThrow()
                    boundPort = candidate
                    break
                }
            }
            val srvSocket = boundSslSocket ?: run {
                runCatching { backend.stop(0) }
                error("No available local port in range $boundPort..${boundPort + 10}")
            }
            srvSocket.useClientMode = false
            srvSocket.needClientAuth = false
            val preferredProtocols = sslContext.supportedSSLParameters.protocols
                ?.filter { it == "TLSv1.3" || it == "TLSv1.2" }
                ?.toTypedArray()
            if (!preferredProtocols.isNullOrEmpty()) {
                srvSocket.enabledProtocols = preferredProtocols
            }

            // Bounded synchronous-handoff pool for TLS socket relays (up + down pairs): avoids
            // ArrayBlockingQueue deadlock where queued upstream tasks wait for blocked downstream
            // threads, while still capping max concurrent relay workers at 128 via AbortPolicy.
            val executor = ThreadPoolExecutor(
                4,
                128,
                60L,
                TimeUnit.SECONDS,
                SynchronousQueue(),
                ThreadPoolExecutor.AbortPolicy()
            )
            httpBackend = backend
            tlsServerSocket = srvSocket
            bridgeExecutor = executor
            publicPort = boundPort

            // Terminate TLS on SSLServerSocket and relay bytes to 127.0.0.1 HttpServer so
            // jdk.httpserver's SSLStreams never stalls on Windows reverse-DNS (getHostByAddr).
            startTlsRelayAcceptLoop(srvSocket, backendPort, executor)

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
        runCatching { tlsAcceptJob?.cancel() }
        tlsAcceptJob = null
        runCatching { tlsServerSocket?.close() }
        tlsServerSocket = null
        runCatching { httpBackend?.stop(0) }
        httpBackend = null
        runCatching { bridgeExecutor?.shutdownNow() }
        bridgeExecutor = null
        aiJobCoroutines.values.forEach { runCatching { it.cancel() } }
        aiJobCoroutines.clear()
        aiInFlight.clear()
        aiPerDeviceActive.clear()
        publicPort = 0
        loopbackRemoteIps.clear()
        _uiState.value = _uiState.value.copy(isRunning = false)
    }

    @Synchronized
    fun regeneratePairingCode() {
        val port = publicPort.takeIf { it > 0 } ?: userStore.getSettings().companionPort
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
        val port = publicPort.takeIf { it > 0 } ?: current.companionPort
        if (tlsServerSocket != null) {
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
                preparedShares[transferId] = PreparedShareEntry(transferId, cbzFile, manifest, targetDeviceId)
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

    private fun registerContexts(srv: HttpServer, pcName: String, identity: CompanionCrypto.TlsIdentity) {
        // 1a. Channel-bound ECDH challenge so manual pairing never sends plaintext codes over unpinned TLS
        srv.createContext("/api/v1/pair/challenge") { ex ->
            runCatching {
                if (!ex.requestMethod.equals("GET", ignoreCase = true)) {
                    sendJson(ex, 405, """{"error":"Method not allowed"}""")
                    return@createContext
                }
                val now = System.currentTimeMillis()
                if (now < pairLockoutUntilMs) {
                    val waitSec = ((pairLockoutUntilMs - now) / 1000L).coerceAtLeast(1L)
                    sendJson(ex, 429, """{"error":"Too many failed pairing attempts. Try again in ${waitSec}s."}""")
                    return@createContext
                }
                pairChallenges.entries.removeIf { it.value.expiresAt <= now }
                if (pairChallenges.size >= 32) {
                    val oldest = pairChallenges.entries.minByOrNull { it.value.expiresAt }?.key
                    if (oldest != null) pairChallenges.remove(oldest)
                }
                val kp = CompanionCrypto.generateEcdhP256KeyPair()
                val pubB64 = java.util.Base64.getEncoder().encodeToString(kp.public.encoded)
                val challengeId = "ch_" + CompanionCrypto.generateSecureTokenHex(12)
                val nonce = CompanionCrypto.generateSecureTokenHex(16)
                pairChallenges[challengeId] = ActivePairChallenge(kp, pubB64, nonce, now + 90_000L)
                sendJson(
                    ex,
                    200,
                    json.encodeToString(
                        PairChallengeResponse(
                            challengeId = challengeId,
                            nonce = nonce,
                            serverEphemeralPubKey = pubB64,
                            certSha256 = identity.sha256Fingerprint
                        )
                    )
                )
            }.onFailure { err ->
                sendJson(ex, 500, """{"error":"${escapeJson(err.message ?: "Challenge error")}"}""")
            }
        }

        // 1b. Pairing exchange (V2 channel-bound ECDH proof or V1 QR-pinned exchange)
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

                val reqBody = readBoundedBody(ex, 4 * 1024 * 1024) ?: return@createContext
                val req = json.decodeFromString<PairExchangeRequest>(reqBody)
                val normExpected = CompanionCrypto.normalizePairingCode(currentPairingCode)

                if (normExpected.isBlank() || currentPairingExpiresAt <= now) {
                    val err = PairExchangeResponse(
                        accepted = false,
                        errorMessage = "Pairing code expired. Regenerate the QR/pairing code on Windows."
                    )
                    sendJson(ex, 403, json.encodeToString(err))
                    return@createContext
                }

                val deviceId = req.deviceId.trim().take(64).ifBlank {
                    "android-" + CompanionCrypto.generateSecureTokenHex(8)
                }

                var derivedWrappingKey: ByteArray? = null
                val verified = if (req.challengeId.isNotBlank()) {
                    val challenge = pairChallenges.remove(req.challengeId)
                    if (challenge == null || challenge.expiresAt <= now ||
                        req.clientEphemeralPubKey.isBlank() || req.pairingProofHmac.isBlank()
                    ) {
                        false
                    } else {
                        runCatching {
                            val key = CompanionCrypto.deriveChannelBoundPairingKey(
                                privateKey = challenge.keyPair.private,
                                peerPublicKeyDerBase64 = req.clientEphemeralPubKey,
                                normalizedCode = normExpected,
                                serverCertSha256 = identity.sha256Fingerprint,
                                challengeNonce = challenge.nonce
                            )
                            val expectedProof = CompanionCrypto.computePairingProofHmac(
                                pairingKey = key,
                                challengeId = req.challengeId,
                                deviceId = deviceId,
                                clientPublicKeyBase64 = req.clientEphemeralPubKey,
                                serverPublicKeyBase64 = challenge.serverPubB64,
                                serverCertSha256 = identity.sha256Fingerprint,
                                challengeNonce = challenge.nonce
                            )
                            val ok = CompanionCrypto.constantTimeEquals(req.pairingProofHmac, expectedProof)
                            if (ok) derivedWrappingKey = key else key.fill(0)
                            ok
                        }.getOrDefault(false)
                    }
                } else {
                    val normProvided = CompanionCrypto.normalizePairingCode(req.code)
                    CompanionCrypto.constantTimeEquals(normProvided, normExpected)
                }

                if (!verified) {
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
                val bearerToken = CompanionCrypto.generateSecureTokenHex(32)
                val wrappedToken = derivedWrappingKey?.let { key ->
                    try {
                        CompanionCrypto.wrapSecretWithKey(key, bearerToken)
                    } finally {
                        key.fill(0)
                    }
                }.orEmpty()
                val remoteAddr = resolveRemoteIp(ex)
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
                generateNewPairingCodeInternal(publicPort.takeIf { it > 0 } ?: userStore.getSettings().companionPort)
                refreshUiState()

                val aiCaps = pcAiHandler?.capabilities()
                val trSt = translationServer?.state?.value
                val okResp = PairExchangeResponse(
                    accepted = true,
                    deviceId = deviceId,
                    deviceToken = if (wrappedToken.isNotBlank()) "" else bearerToken,
                    encryptedDeviceToken = wrappedToken,
                    pcName = userStore.ensureCompanionDeviceIdentity().second,
                    serverCertSha256 = identity.sha256Fingerprint,
                    translationServerRunning = trSt?.isRunning == true,
                    translationServerPort = trSt?.port ?: userStore.getSettings().translationServerPort,
                    translationServerToken = "",
                    pcAiColorizeReady = aiCaps?.colorizationReady == true,
                    pcAiTranslateReady = aiCaps?.translationReady == true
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
            val aiCaps = pcAiHandler?.capabilities()
            val trSt = translationServer?.state?.value
            val dto = CompanionServerStatusDto(
                pcName = currentName,
                certSha256 = identity.sha256Fingerprint,
                favoritesCount = userStore.getFavorites().size,
                historyCount = userStore.getHistory().size,
                downloadedMangaCount = downloadManager.getAllDownloadedManga(userStore).size,
                pendingOutgoingCount = pendingForDevice,
                theme = resolveCurrentThemeDto(),
                translationServerRunning = trSt?.isRunning == true,
                translationServerPort = trSt?.port ?: userStore.getSettings().translationServerPort,
                translationServerToken = "",
                translationServerLanIps = trSt?.lanIps ?: detectLanIpv4Addresses(),
                pcAiColorizeReady = aiCaps?.colorizationReady == true,
                pcAiTranslateReady = aiCaps?.translationReady == true
            )
            sendJson(ex, 200, json.encodeToString(dto))
        }

        // 2b. Synchronized Windows theme configuration
        srv.createContext("/api/v1/theme") { ex ->
            requireAuthenticatedDevice(ex) ?: return@createContext
            sendJson(ex, 200, json.encodeToString(resolveCurrentThemeDto()))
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
                val baseDir = runCatching { downloadManager.defaultDownloadsDir.canonicalFile.toPath().normalize() }.getOrNull()
                val candPath = runCatching { localFile.canonicalFile.toPath().normalize() }.getOrNull()
                if (baseDir == null || candPath == null || !candPath.startsWith(baseDir) ||
                    java.nio.file.Files.isSymbolicLink(candPath)
                ) {
                    sendJson(ex, 403, """{"error":"Blocked cover file path outside downloads directory"}""")
                    return@createContext
                }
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
                val body = readBoundedBody(ex, 1 * 1024 * 1024) ?: return@createContext
                val req = json.decodeFromString<CompanionPrepareRequest>(body)
                val transferId = "pull_${req.mangaId}_${req.chapterId}_${System.currentTimeMillis()}"
                val (cbzFile, manifest) = downloadManager.prepareChapterCbzForShare(
                    mangaId = req.mangaId,
                    chapterId = req.chapterId,
                    store = userStore,
                    shareCacheDir = shareCacheDir,
                    transferId = transferId
                )
                preparedShares[transferId] = PreparedShareEntry(transferId, cbzFile, manifest, dev.deviceId)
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
            val dev = requireAuthenticatedDevice(ex) ?: return@createContext
            runCatching {
                val transferId = ex.requestURI.path.substringAfterLast('/')
                val prepared = preparedShares[transferId]
                if (prepared == null || !prepared.file.exists()) {
                    sendJson(ex, 404, """{"error":"Transfer archive not found"}""")
                    return@createContext
                }
                if (prepared.targetDeviceId.isNotBlank() && prepared.targetDeviceId != dev.deviceId) {
                    sendJson(ex, 403, """{"error":"Transfer archive belongs to another device"}""")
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
                val reportBody = readBoundedBody(ex, 1 * 1024 * 1024) ?: return@createContext
                val report = json.decodeFromString<TransferStatusReportDto>(reportBody)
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
                val reqBody = readBoundedBody(ex, 4 * 1024 * 1024) ?: return@createContext
                val req = json.decodeFromString<UploadInitRequest>(reqBody)
                require(req.chunkSizeBytes in 4096..(16 * 1024 * 1024)) { "Invalid chunkSizeBytes" }
                require(req.totalChunks in 1..200_000) { "Invalid totalChunks" }
                require(req.fileSizeBytes in 1L..(2L * 1024L * 1024L * 1024L)) { "Invalid fileSizeBytes" }
                val minLastOffset = (req.totalChunks.toLong() - 1L) * req.chunkSizeBytes.toLong()
                val maxCapacity = req.totalChunks.toLong() * req.chunkSizeBytes.toLong()
                require(minLastOffset < req.fileSizeBytes && maxCapacity >= req.fileSizeBytes) {
                    "Inconsistent totalChunks/chunkSizeBytes for declared fileSizeBytes"
                }

                // Prune abandoned upload sessions idle > 2 hours so staging disk cannot fill unboundedly
                val staleCutoff = System.currentTimeMillis() - 2L * 60L * 60L * 1000L
                uploadSessions.entries.filter { it.value.lastUpdatedAt < staleCutoff }.forEach { (sid, sess) ->
                    if (uploadSessions.remove(sid, sess)) {
                        runCatching { sess.dir.deleteRecursively() }
                    }
                }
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

                val uploadId = req.transferId.replace(Regex("[^a-zA-Z0-9_-]"), "_").take(80).ifBlank {
                    "up_${System.currentTimeMillis()}"
                }
                uploadSessions[uploadId]?.let { existingSess ->
                    if (existingSess.deviceId != dev.deviceId) {
                        sendJson(ex, 403, """{"status":"FORBIDDEN","message":"Upload ID belongs to another device."}""")
                        return@createContext
                    }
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
            val dev = requireAuthenticatedDevice(ex) ?: return@createContext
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
                if (session.deviceId != dev.deviceId) {
                    sendJson(ex, 403, """{"error":"Upload session belongs to another device"}""")
                    return@createContext
                }

                val maxChunkRead = session.initReq.chunkSizeBytes.toLong() + 4096L
                val offset = chunkIdx.toLong() * session.initReq.chunkSizeBytes.toLong()
                if (offset >= session.initReq.fileSizeBytes) {
                    sendJson(ex, 400, """{"error":"Chunk offset exceeds declared fileSizeBytes"}""")
                    return@createContext
                }
                val remainingAllowed = session.initReq.fileSizeBytes - offset
                var bytesWritten = 0L
                synchronized(session.partFile) {
                    RandomAccessFile(session.partFile, "rw").use { raf ->
                        raf.seek(offset)
                        val buf = ByteArray(64 * 1024)
                        ex.requestBody.use { input ->
                            while (true) {
                                val n = input.read(buf)
                                if (n <= 0) break
                                bytesWritten += n
                                if (bytesWritten > maxChunkRead || bytesWritten > remainingAllowed) {
                                    error("Chunk exceeds declared file or chunk size limits")
                                }
                                raf.write(buf, 0, n)
                            }
                        }
                    }
                    if (session.receivedChunks.add(chunkIdx)) {
                        File(session.dir, "chunks.idx").appendText("$chunkIdx\n")
                    }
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
            val dev = requireAuthenticatedDevice(ex) ?: return@createContext
            runCatching {
                val uploadId = ex.requestURI.path.trimEnd('/').substringAfterLast('/')
                val session = uploadSessions[uploadId]
                    ?: error("Upload session '$uploadId' not found")
                if (session.deviceId != dev.deviceId) {
                    sendJson(ex, 403, json.encodeToString(UploadCommitResponse(success = false, message = "Upload session belongs to another device")))
                    return@createContext
                }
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
            val dev = requireAuthenticatedDevice(ex) ?: return@createContext
            runCatching {
                val reqBody = readBoundedBody(ex, 8 * 1024 * 1024) ?: return@createContext
                val req = if (reqBody.isBlank()) {
                    CompanionSyncRequest(deviceId = dev.deviceId, deviceName = dev.deviceName)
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

        // 9b. AES-256-GCM Encrypted Sync Bundle Exchange (Cloud/Login + Progress/Favorites)
        srv.createContext("/api/v1/sync/encrypted-bundle") { ex ->
            requireAuthenticatedDevice(ex) ?: return@createContext
            val authHeader = ex.requestHeaders.getFirst("Authorization").orEmpty()
            val bearer = authHeader.removePrefix("Bearer ").trim()
            val customSecret = ex.requestHeaders.getFirst("X-Sync-Secret")?.trim().orEmpty()
            val secret = customSecret.ifBlank { bearer }
            if (secret.isBlank()) {
                sendJson(ex, 401, """{"error":"Missing sync encryption secret"}""")
                return@createContext
            }
            val allowCloudShare = userStore.getSettings().encryptedCloudShareOnPair
            runCatching {
                if (ex.requestMethod.equals("GET", ignoreCase = true)) {
                    val bundle = userStore.exportEncryptedSyncBundle(secret, includeCloudAuth = allowCloudShare)
                    sendJson(ex, 200, json.encodeToString(CompanionEncryptedPullResponse(available = true, bundle = bundle)))
                } else if (ex.requestMethod.equals("POST", ignoreCase = true)) {
                    val reqBody = readBoundedBody(ex, 24 * 1024 * 1024) ?: return@createContext
                    val bundle = json.decodeFromString<CompanionEncryptedBundleDto>(reqBody)
                    val importedCount = userStore.importEncryptedSyncBundle(bundle, secret).getOrThrow()
                    refreshUiState(lastSyncAtOverride = System.currentTimeMillis())
                    onDataChanged()
                    sendJson(ex, 200, """{"accepted":true,"mergedRecords":$importedCount}""")
                } else {
                    sendJson(ex, 405, """{"error":"Method not allowed"}""")
                }
            }.onFailure { err ->
                sendJson(ex, 400, """{"error":"${escapeJson(err.message ?: "Encrypted sync failed")}"}""")
            }
        }

        // 10. Authenticated LAN / Hotspot PC Hardware AI Offloading (Colorization + Translation)
        srv.createContext("/api/v1/ai/capabilities") { ex ->
            requireAuthenticatedDevice(ex) ?: return@createContext
            val trSt = translationServer?.state?.value
            val baseCaps = pcAiHandler?.capabilities() ?: PcAiCapabilitiesDto(
                pcName = userStore.ensureCompanionDeviceIdentity().second
            )
            val merged = baseCaps.copy(
                pcName = userStore.ensureCompanionDeviceIdentity().second,
                translationServerRunning = trSt?.isRunning == true,
                translationServerPort = trSt?.port ?: userStore.getSettings().translationServerPort,
                translationServerToken = "",
                lanIps = detectLanIpv4Addresses()
            )
            sendJson(ex, 200, json.encodeToString(merged))
        }

        srv.createContext("/api/v1/ai/models/toggle") { ex ->
            requireAuthenticatedDevice(ex) ?: return@createContext
            if (!ex.requestMethod.equals("POST", ignoreCase = true)) {
                sendJson(ex, 405, """{"error":"Method not allowed"}""")
                return@createContext
            }
            val handler = pcAiHandler
            if (handler == null) {
                sendJson(ex, 503, json.encodeToString(PcModelToggleResponse(false, message = "PC AI engine unavailable")))
                return@createContext
            }
            runCatching {
                val body = readBoundedBody(ex, 256 * 1024) ?: return@createContext
                val req = json.decodeFromString<PcModelToggleRequest>(body)
                val res = handler.toggleModelActive(req)
                if (res.success) onDataChanged()
                sendJson(ex, if (res.success) 200 else 400, json.encodeToString(res))
            }.onFailure { err ->
                sendJson(ex, 400, json.encodeToString(PcModelToggleResponse(false, message = err.message ?: "Toggle failed")))
            }
        }

        srv.createContext("/api/v1/ai/jobs") { ex ->
            requireAuthenticatedDevice(ex) ?: return@createContext
            val path = ex.requestURI.path.trimEnd('/')
            val segments = path.split('/').filter { it.isNotBlank() }
            if (ex.requestMethod.equals("GET", ignoreCase = true)) {
                if (segments.size == 4) {
                    val list = aiJobs.values.sortedByDescending { it.updatedAt }.take(20)
                    sendJson(ex, 200, json.encodeToString(list))
                } else if (segments.size == 5) {
                    val job = aiJobs[segments[4]]
                    if (job == null) {
                        sendJson(ex, 404, """{"error":"AI job not found"}""")
                    } else {
                        sendJson(ex, 200, json.encodeToString(job))
                    }
                } else {
                    sendJson(ex, 404, """{"error":"Invalid AI jobs route"}""")
                }
                return@createContext
            }
            if (ex.requestMethod.equals("POST", ignoreCase = true) && segments.size == 6 && segments[5] == "cancel") {
                val jobId = segments[4]
                val existing = aiJobs[jobId]
                if (existing == null) {
                    sendJson(ex, 404, """{"error":"AI job not found"}""")
                } else {
                    aiJobCoroutines.remove(jobId)?.cancel()
                    val cancelled = existing.copy(
                        state = "CANCELLED",
                        stage = "Cancelled by Android",
                        updatedAt = System.currentTimeMillis()
                    )
                    aiJobs[jobId] = cancelled
                    sendJson(ex, 200, json.encodeToString(cancelled))
                }
                return@createContext
            }
            sendJson(ex, 405, """{"error":"Method not allowed"}""")
        }

        srv.createContext("/api/v1/ai/colorize/page") { ex ->
            val dev = requireAuthenticatedDevice(ex) ?: return@createContext
            if (!ex.requestMethod.equals("POST", ignoreCase = true)) {
                sendJson(ex, 405, """{"error":"Method not allowed"}""")
                return@createContext
            }
            val handler = pcAiHandler
            if (handler == null) {
                sendJson(ex, 503, json.encodeToString(PcColorizePageResponse(success = false, errorMessage = "PC AI colorizer unavailable.")))
                return@createContext
            }
            var trackedJobId = ""
            runCatching {
                val reqBody = readBoundedBody(ex, 24 * 1024 * 1024) ?: return@createContext
                val req = json.decodeFromString<PcColorizePageRequest>(reqBody)
                val decodedImg = runCatching { java.util.Base64.getDecoder().decode(req.imageBase64) }.getOrNull()
                if (decodedImg == null) {
                    sendJson(ex, 400, json.encodeToString(PcColorizePageResponse(success = false, errorMessage = "Invalid base64 image payload.")))
                    return@createContext
                }
                runCatching { ImageSecurityValidator.validateImageBytes(decodedImg) }.onFailure { secErr ->
                    sendJson(ex, 400, json.encodeToString(PcColorizePageResponse(success = false, errorMessage = secErr.message ?: "Rejected image payload.")))
                    return@createContext
                }
                trackedJobId = req.jobId.ifBlank { "col_${System.currentTimeMillis()}" }
                println("[CompanionAI] Colorize request from '${dev.deviceName}' (${dev.deviceId}) job=$trackedJobId page=${req.pageIndex + 1} requestedModel=${req.modelId.ifBlank { "auto" }}")
                val resp = runQueuedRemoteAi(
                    ex = ex,
                    device = dev,
                    trackedJobId = trackedJobId,
                    initialStatus = PcRemoteAiJobStatusDto(
                        jobId = trackedJobId,
                        kind = "COLORIZE",
                        state = "RUNNING",
                        stage = "Colorizing page ${req.pageIndex + 1}...",
                        modelId = req.modelId,
                        deviceName = dev.deviceName,
                        progress = 0.25f
                    ),
                    busyResponse = { msg -> json.encodeToString(PcColorizePageResponse(success = false, errorMessage = msg)) },
                    conflictResponse = { msg -> json.encodeToString(PcColorizePageResponse(success = false, errorMessage = msg)) }
                ) { handler.colorizePage(req) } ?: return@createContext
                recordAiJobStatus(
                    PcRemoteAiJobStatusDto(
                        jobId = trackedJobId,
                        kind = "COLORIZE",
                        state = if (resp.success) "COMPLETED" else "FAILED",
                        stage = if (resp.success) "Completed" else "Failed",
                        modelId = resp.modelUsed.ifBlank { req.modelId },
                        executionProvider = resp.executionProvider,
                        deviceName = dev.deviceName,
                        progress = if (resp.success) 1f else 0f,
                        errorMessage = resp.errorMessage
                    )
                )
                println("[CompanionAI] Colorize result job=$trackedJobId success=${resp.success} model=${resp.modelUsed} backend=${resp.executionProvider} ms=${resp.processingMs} err=${resp.errorMessage ?: "none"}")
                sendJson(ex, if (resp.success) 200 else 500, json.encodeToString(resp))
            }.onFailure { err ->
                val isCancel = err is CancellationException
                if (trackedJobId.isNotBlank()) {
                    recordAiJobStatus(
                        PcRemoteAiJobStatusDto(
                            jobId = trackedJobId,
                            kind = "COLORIZE",
                            state = if (isCancel) "CANCELLED" else "FAILED",
                            stage = if (isCancel) "Cancelled" else "Failed",
                            deviceName = dev.deviceName,
                            errorMessage = err.message
                        )
                    )
                }
                println("[CompanionAI] Colorize failed job=$trackedJobId cancelled=$isCancel err=${err.message}")
                sendJson(ex, if (isCancel) 499 else 500, json.encodeToString(PcColorizePageResponse(success = false, errorMessage = err.message ?: "PC colorization failed")))
            }
        }

        srv.createContext("/api/v1/translate/capabilities") { ex ->
            requireAuthenticatedDevice(ex) ?: return@createContext
            val caps = pcAiHandler?.capabilities()
            val dto = PcTranslateCapabilitiesDto(
                available = caps?.translationReady == true || translationServer?.state?.value?.backendConfigured == true,
                engineName = "PC Paired Companion (${caps?.hardwareSummary ?: "ONNX"})",
                version = "1.0",
                supportsPageTranslation = caps?.translationReady == true,
                supportsChapterBatch = true,
                supportsInpainting = true,
                supportedSourceLanguages = listOf("ja", "ko", "zh", "zh-Hant", "en")
            )
            sendJson(ex, 200, json.encodeToString(dto))
        }

        srv.createContext("/api/v1/translate/page") { ex ->
            val dev = requireAuthenticatedDevice(ex) ?: return@createContext
            if (!ex.requestMethod.equals("POST", ignoreCase = true)) {
                sendJson(ex, 405, """{"error":"Method not allowed"}""")
                return@createContext
            }
            val handler = pcAiHandler
            if (handler == null) {
                sendJson(ex, 503, json.encodeToString(PcTranslatePageResponse(success = false, errorMessage = "PC translation engine unavailable.")))
                return@createContext
            }
            var trackedJobId = ""
            runCatching {
                val reqBody = readBoundedBody(ex, 24 * 1024 * 1024) ?: return@createContext
                val req = json.decodeFromString<PcTranslatePageRequest>(reqBody)
                val decodedImg = runCatching { java.util.Base64.getDecoder().decode(req.imageBase64) }.getOrNull()
                if (decodedImg == null) {
                    sendJson(ex, 400, json.encodeToString(PcTranslatePageResponse(success = false, errorMessage = "Invalid base64 image payload.")))
                    return@createContext
                }
                runCatching { ImageSecurityValidator.validateImageBytes(decodedImg) }.onFailure { secErr ->
                    sendJson(ex, 400, json.encodeToString(PcTranslatePageResponse(success = false, errorMessage = secErr.message ?: "Rejected image payload.")))
                    return@createContext
                }
                trackedJobId = req.jobId.ifBlank { "tr_${System.currentTimeMillis()}" }
                println("[CompanionAI] Translate request from '${dev.deviceName}' (${dev.deviceId}) job=$trackedJobId page=${req.pageIndex + 1} lang=${req.sourceLanguageHint}->${req.targetLanguage}")
                val resp = runQueuedRemoteAi(
                    ex = ex,
                    device = dev,
                    trackedJobId = trackedJobId,
                    initialStatus = PcRemoteAiJobStatusDto(
                        jobId = trackedJobId,
                        kind = "TRANSLATE",
                        state = "RUNNING",
                        stage = "Detecting & translating page ${req.pageIndex + 1}...",
                        deviceName = dev.deviceName,
                        progress = 0.25f
                    ),
                    busyResponse = { msg -> json.encodeToString(PcTranslatePageResponse(success = false, errorMessage = msg)) },
                    conflictResponse = { msg -> json.encodeToString(PcTranslatePageResponse(success = false, errorMessage = msg)) }
                ) { handler.translatePage(req) } ?: return@createContext
                recordAiJobStatus(
                    PcRemoteAiJobStatusDto(
                        jobId = trackedJobId,
                        kind = "TRANSLATE",
                        state = if (resp.success) "COMPLETED" else "FAILED",
                        stage = if (resp.success) "Completed (${resp.blocks.size} blocks)" else "Failed",
                        modelId = resp.providerName,
                        executionProvider = resp.executionProvider,
                        deviceName = dev.deviceName,
                        progress = if (resp.success) 1f else 0f,
                        errorMessage = resp.errorMessage
                    )
                )
                println("[CompanionAI] Translate result job=$trackedJobId success=${resp.success} blocks=${resp.blocks.size} provider=${resp.providerName} backend=${resp.executionProvider} ms=${resp.processingMs} err=${resp.errorMessage ?: "none"}")
                sendJson(ex, if (resp.success) 200 else 500, json.encodeToString(resp))
            }.onFailure { err ->
                val isCancel = err is CancellationException
                if (trackedJobId.isNotBlank()) {
                    recordAiJobStatus(
                        PcRemoteAiJobStatusDto(
                            jobId = trackedJobId,
                            kind = "TRANSLATE",
                            state = if (isCancel) "CANCELLED" else "FAILED",
                            stage = if (isCancel) "Cancelled" else "Failed",
                            deviceName = dev.deviceName,
                            errorMessage = err.message
                        )
                    )
                }
                println("[CompanionAI] Translate failed job=$trackedJobId cancelled=$isCancel err=${err.message}")
                sendJson(ex, if (isCancel) 499 else 500, json.encodeToString(PcTranslatePageResponse(success = false, errorMessage = err.message ?: "PC translation failed")))
            }
        }

        srv.createContext("/api/v1/translate/text") { ex ->
            requireAuthenticatedDevice(ex) ?: return@createContext
            if (!ex.requestMethod.equals("POST", ignoreCase = true)) {
                sendJson(ex, 405, """{"error":"Method not allowed"}""")
                return@createContext
            }
            val handler = pcAiHandler
            if (handler == null) {
                sendJson(ex, 503, """{"error":"PC text translator unavailable."}""")
                return@createContext
            }
            runCatching {
                val reqBody = readBoundedBody(ex, 2 * 1024 * 1024) ?: return@createContext
                val root = json.parseToJsonElement(reqBody).jsonObject
                val srcLang = root["sourceLanguage"]?.jsonPrimitive?.contentOrNull ?: "ja"
                val tgtLang = root["targetLanguage"]?.jsonPrimitive?.contentOrNull ?: "en"
                val items = root["items"]?.jsonArray?.mapNotNull { el ->
                    val o = el.jsonObject
                    val idx = o["index"]?.jsonPrimitive?.intOrNull ?: return@mapNotNull null
                    val txt = o["text"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                    idx to txt
                }.orEmpty()
                val mapped = runBlocking { handler.translateText(srcLang, tgtLang, items) }
                    ?: error("PC translation backend not ready.")
                val payload = buildJsonObject {
                    put("provider", "pc_paired_companion")
                    putJsonArray("translations") {
                        mapped.forEach { (idx, text) ->
                            add(buildJsonObject {
                                put("index", idx)
                                put("text", text)
                            })
                        }
                    }
                }
                sendJson(ex, 200, json.encodeToString(JsonObject.serializer(), payload))
            }.onFailure { err ->
                sendJson(ex, 502, json.encodeToString(buildJsonObject { put("error", err.message ?: "PC translation error") }))
            }
        }

        // 11. Universal Processed Manga Artifact Synchronization (Original+Color, Translated, Translated+Color)
        srv.createContext("/api/v1/artifacts/manifest") { ex ->
            requireAuthenticatedDevice(ex) ?: return@createContext
            if (!ex.requestMethod.equals("GET", ignoreCase = true)) {
                sendJson(ex, 405, """{"error":"Method not allowed"}""")
                return@createContext
            }
            val query = parseQuery(ex.requestURI.rawQuery.orEmpty())
            val chFilter = query["chapterId"]?.toLongOrNull()
            val handlerItems = pcAiHandler?.listProcessedArtifacts(chFilter).orEmpty()
            val storedItems = sharedArtifactIndex.values.filter { chFilter == null || it.chapterId == chFilter }
            val merged = (handlerItems + storedItems)
                .groupBy { "${it.seriesKey}|${it.chapterId}|${it.pageIndex}|${it.variant.name}|${it.targetLanguage}" }
                .values
                .map { it.maxBy { d -> d.updatedAt } }
                .sortedWith(compareBy({ it.chapterId }, { it.pageIndex }))
            val (_, pcName) = userStore.ensureCompanionDeviceIdentity()
            val dto = ProcessedArtifactManifestDto(
                deviceId = userStore.getSettings().companionDeviceId,
                deviceName = pcName,
                artifacts = merged
            )
            sendJson(ex, 200, json.encodeToString(dto))
        }

        srv.createContext("/api/v1/artifacts/download") { ex ->
            requireAuthenticatedDevice(ex) ?: return@createContext
            if (!ex.requestMethod.equals("GET", ignoreCase = true)) {
                sendJson(ex, 405, """{"error":"Method not allowed"}""")
                return@createContext
            }
            val artifactId = parseQuery(ex.requestURI.rawQuery.orEmpty())["artifactId"].orEmpty().trim()
            if (artifactId.isBlank() || artifactId.length > 96 || !artifactId.all { it.isLetterOrDigit() || it == '_' || it == '-' }) {
                sendJson(ex, 400, """{"error":"Invalid artifact identifier"}""")
                return@createContext
            }
            val bytes = pcAiHandler?.readProcessedArtifactBytes(artifactId)
                ?: File(sharedArtifactsDir, "$artifactId.png").takeIf { it.exists() && it.length() > 128L }?.readBytes()
            if (bytes == null) {
                sendJson(ex, 404, """{"error":"Artifact not found"}""")
                return@createContext
            }
            ex.responseHeaders.add("Content-Type", "image/png")
            ex.responseHeaders.add("Content-Length", bytes.size.toString())
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }

        srv.createContext("/api/v1/artifacts/upload") { ex ->
            requireAuthenticatedDevice(ex) ?: return@createContext
            if (!ex.requestMethod.equals("POST", ignoreCase = true)) {
                sendJson(ex, 405, """{"error":"Method not allowed"}""")
                return@createContext
            }
            runCatching {
                val reqBody = readBoundedBody(ex, 24 * 1024 * 1024) ?: return@createContext
                val root = json.parseToJsonElement(reqBody).jsonObject
                val desc = json.decodeFromJsonElement<ProcessedArtifactDescriptorDto>(root["descriptor"]!!)
                val b64 = root["imageBase64"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val imgBytes = java.util.Base64.getDecoder().decode(b64)
                ImageSecurityValidator.validateImageBytes(imgBytes)
                val actualSha = java.security.MessageDigest.getInstance("SHA-256").digest(imgBytes)
                    .joinToString("") { "%02x".format(it) }
                require(CompanionCrypto.constantTimeEquals(actualSha.lowercase(), desc.artifactSha256.lowercase())) {
                    "Uploaded artifact SHA-256 mismatch"
                }
                val safeId = desc.artifactId.replace(Regex("[^a-zA-Z0-9_-]"), "_").take(80)
                val existing = sharedArtifactIndex[safeId]
                if (existing != null && existing.updatedAt >= desc.updatedAt) {
                    sendJson(
                        ex,
                        200,
                        json.encodeToString(
                            ArtifactUploadResponseDto(
                                accepted = true,
                                artifactId = safeId,
                                skippedAsStaleOrDuplicate = true,
                                message = "Kept newer or identical PC artifact"
                            )
                        )
                    )
                    return@createContext
                }
                if (sharedArtifactsDir.usableSpace < imgBytes.size + 64L * 1024L * 1024L) {
                    sendJson(
                        ex,
                        507,
                        json.encodeToString(ArtifactUploadResponseDto(accepted = false, artifactId = safeId, message = "Insufficient PC disk space"))
                    )
                    return@createContext
                }
                val handlerResp = pcAiHandler?.saveIncomingProcessedArtifact(desc.copy(artifactId = safeId), imgBytes)
                if (handlerResp != null) {
                    sharedArtifactIndex[safeId] = desc.copy(artifactId = safeId, artifactSha256 = actualSha, sizeBytes = imgBytes.size.toLong())
                    sendJson(ex, 200, json.encodeToString(handlerResp))
                    return@createContext
                }
                val dest = File(sharedArtifactsDir, "$safeId.png")
                val tmp = File(sharedArtifactsDir, "$safeId.png.tmp")
                tmp.writeBytes(imgBytes)
                if (dest.exists()) dest.delete()
                if (!tmp.renameTo(dest)) {
                    tmp.copyTo(dest, overwrite = true)
                    tmp.delete()
                }
                sharedArtifactIndex[safeId] = desc.copy(artifactId = safeId, artifactSha256 = actualSha, sizeBytes = imgBytes.size.toLong())
                sendJson(
                    ex,
                    200,
                    json.encodeToString(ArtifactUploadResponseDto(accepted = true, artifactId = safeId, replacedOlder = existing != null))
                )
            }.onFailure { err ->
                sendJson(ex, 400, json.encodeToString(ArtifactUploadResponseDto(accepted = false, message = err.message ?: "Artifact upload rejected")))
            }
        }
    }

    private fun resolveRemoteIp(ex: HttpExchange): String? {
        val remote = ex.remoteAddress ?: return null
        return loopbackRemoteIps[remote.port] ?: remote.address?.hostAddress
    }

    private fun startTlsRelayAcceptLoop(
        srvSocket: SSLServerSocket,
        backendPort: Int,
        executor: ExecutorService
    ) {
        tlsAcceptJob?.cancel()
        tlsAcceptJob = serverScope.launch {
            while (isActive && !srvSocket.isClosed) {
                val client = try {
                    srvSocket.accept() as SSLSocket
                } catch (_: Throwable) {
                    if (srvSocket.isClosed || !isActive) break
                    continue
                }
                runCatching {
                    executor.execute {
                        relayTlsConnection(client, backendPort, executor)
                    }
                }.onFailure {
                    runCatching { client.close() }
                }.onFailure {
                    runCatching { client.close() }
                }
            }
        }
    }

    private fun relayTlsConnection(
        client: SSLSocket,
        backendPort: Int,
        executor: ExecutorService
    ) {
        var backend: Socket? = null
        var localBridgePort = -1
        var upFuture: java.util.concurrent.Future<*>? = null
        try {
            client.soTimeout = 15_000
            client.startHandshake()
            client.soTimeout = 120_000

            val clientIp = client.inetAddress?.hostAddress
            backend = Socket().apply {
                tcpNoDelay = true
                bind(InetSocketAddress("127.0.0.1", 0))
            }
            localBridgePort = backend.localPort
            if (!clientIp.isNullOrBlank() && localBridgePort > 0) {
                loopbackRemoteIps[localBridgePort] = clientIp
            }
            backend.connect(InetSocketAddress("127.0.0.1", backendPort), 5_000)

            val cIn = client.inputStream
            val cOut = client.outputStream
            val bIn = backend.getInputStream()
            val bOut = backend.getOutputStream()

            upFuture = executor.submit {
                runCatching {
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = cIn.read(buf)
                        if (n <= 0) break
                        bOut.write(buf, 0, n)
                        bOut.flush()
                    }
                    runCatching { backend.shutdownOutput() }
                }
            }

            runCatching {
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = bIn.read(buf)
                    if (n <= 0) break
                    cOut.write(buf, 0, n)
                    cOut.flush()
                }
            }
        } catch (_: Throwable) {
        } finally {
            if (localBridgePort > 0) loopbackRemoteIps.remove(localBridgePort)
            runCatching { backend?.close() }
            runCatching { client.close() }
            runCatching { upFuture?.cancel(true) }
        }
    }

    private fun readBoundedBody(ex: HttpExchange, maxBytes: Int): String? {
        val len = ex.requestHeaders.getFirst("Content-Length")?.trim()?.toLongOrNull()
        if (len != null && len > maxBytes.toLong()) {
            ex.responseHeaders.set("Connection", "close")
            sendJson(ex, 413, """{"error":"Payload too large"}""")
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
                    ex.responseHeaders.set("Connection", "close")
                    sendJson(ex, 413, """{"error":"Payload too large"}""")
                    return null
                }
                out.write(buf, 0, n)
            }
        }
        return out.toString(Charsets.UTF_8.name())
    }

    private fun requireAuthenticatedDevice(ex: HttpExchange): PairedDeviceInfo? {
        val auth = ex.requestHeaders.getFirst("Authorization").orEmpty()
        val token = auth.removePrefix("Bearer ").trim()
        val device = userStore.authenticateCompanionToken(token)
        if (device == null) {
            sendJson(ex, 401, """{"error":"Unauthorized or revoked device token"}""")
            return null
        }
        val remoteIp = resolveRemoteIp(ex)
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
        val port = portOverride ?: publicPort.takeIf { it > 0 } ?: userStore.getSettings().companionPort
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
            isRunning = tlsServerSocket != null && httpBackend != null,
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
                val sock = DatagramSocket(null).apply {
                    reuseAddress = true
                    broadcast = true
                    soTimeout = 1500
                    bind(InetSocketAddress("0.0.0.0", DEFAULT_DISCOVERY_UDP_PORT))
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

    private fun resolveCurrentThemeDto(): CompanionThemeDto {
        val s = userStore.getSettings()
        val sysDark = isWindowsSystemDarkMode()
        val effectiveMode = if (s.appThemeMode == "SYSTEM") {
            if (sysDark) "DARK" else "LIGHT"
        } else {
            s.appThemeMode
        }
        val (bgHex, surfaceHex, cardHex) = when (effectiveMode) {
            "LIGHT" -> Triple(0xFFF6F7F9L, 0xFFF0F2F5L, 0xFFE9ECF0L)
            "AMOLED" -> Triple(0xFF000000L, 0xFF050505L, 0xFF0A0A0AL)
            "MIDNIGHT_BLUE" -> Triple(0xFF0B132BL, 0xFF111A36L, 0xFF1C2541L)
            "SAKURA" -> Triple(0xFF1A1016L, 0xFF20131BL, 0xFF281922L)
            "CUSTOM" -> Triple(s.customBackgroundColor, s.customBackgroundColor, s.customCardColor)
            else -> Triple(0xFF14161AL, 0xFF191C22L, 0xFF1F232BL)
        }
        val primaryHex = if (effectiveMode == "CUSTOM") s.customPrimaryColor else when (effectiveMode) {
            "MIDNIGHT_BLUE" -> 0xFF82B1FFL
            "SAKURA" -> 0xFFFF80ABL
            else -> s.accentColorHex
        }
        val secondaryHex = if (effectiveMode == "CUSTOM") s.customSecondaryColor else when (effectiveMode) {
            "MIDNIGHT_BLUE" -> 0xFF90CAF9L
            "SAKURA" -> 0xFFF48FB1L
            else -> s.accentColorHex
        }
        return CompanionThemeDto(
            themeMode = s.appThemeMode,
            accentColorHex = s.accentColorHex,
            primaryColorHex = primaryHex,
            secondaryColorHex = secondaryHex,
            backgroundColorHex = bgHex,
            surfaceColorHex = surfaceHex,
            cardColorHex = cardHex,
            visualStyle = "MATERIAL",
            isSystemDark = sysDark,
            updatedAt = System.currentTimeMillis()
        )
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
        data class RankedIp(val ip: String, val priority: Int)
        val candidates = mutableListOf<RankedIp>()
        val virtualHints = listOf(
            "wsl", "vethernet", "virtualbox", "vbox", "vmware", "hyper-v",
            "tailscale", "zerotier", "loopback", "host-only", "tun", "tap", "bluetooth", "docker"
        )
        runCatching {
            NetworkInterface.getNetworkInterfaces().asSequence()
                .filter { it.isUp && !it.isLoopback && !it.isVirtual }
                .forEach { iface ->
                    val label = "${iface.name} ${iface.displayName}".lowercase()
                    val isVirtualAdapter = virtualHints.any { label.contains(it) }
                    val isWifi = label.contains("wi-fi") || label.contains("wifi") || label.contains("wlan") || label.contains("wireless") || label.contains("local area connection*")
                    val isPhysicalEthernet = !isVirtualAdapter && (label.contains("ethernet") || label.startsWith("eth") || label.startsWith("en"))
                    iface.inetAddresses.asSequence()
                        .filterIsInstance<Inet4Address>()
                        .filter { !it.isLoopbackAddress && !it.isLinkLocalAddress }
                        .forEach { addr ->
                            val ip = addr.hostAddress
                            if (ip.startsWith("169.254.")) return@forEach
                            val isPrivateLan = addr.isSiteLocalAddress ||
                                ip.startsWith("192.168.") || ip.startsWith("10.") || ip.startsWith("172.")
                            if (!isPrivateLan) return@forEach
                            val score = when {
                                ip == "192.168.137.1" -> 0 // Windows Mobile Hotspot gateway
                                isVirtualAdapter -> 100
                                isWifi && ip.startsWith("192.168.") -> 1
                                isWifi -> 2
                                isPhysicalEthernet && ip.startsWith("192.168.") -> 3
                                isPhysicalEthernet -> 4
                                ip.startsWith("192.168.") -> 10
                                else -> 20
                            }
                            candidates.add(RankedIp(ip, score))
                        }
                }
        }
        return candidates
            .sortedWith(compareBy<RankedIp> { it.priority }.thenBy { it.ip })
            .map { it.ip }
            .distinct()
            .ifEmpty { listOf("127.0.0.1") }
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

    private fun recordAiJobStatus(status: PcRemoteAiJobStatusDto) {
        aiJobs[status.jobId] = status
        if (aiJobs.size <= 128) return
        val cutoff = System.currentTimeMillis() - AI_JOB_RETENTION_MS
        val iter = aiJobs.entries.iterator()
        while (iter.hasNext()) {
            val e = iter.next().value
            if (e.state != "RUNNING" && e.updatedAt < cutoff) {
                iter.remove()
            }
        }
        if (aiJobs.size > 256) {
            aiJobs.values
                .filter { it.state != "RUNNING" }
                .sortedBy { it.updatedAt }
                .take(aiJobs.size - 256)
                .forEach { aiJobs.remove(it.jobId) }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T : Any> runQueuedRemoteAi(
        ex: HttpExchange,
        device: PairedDeviceInfo,
        trackedJobId: String,
        initialStatus: PcRemoteAiJobStatusDto,
        busyResponse: (String) -> String,
        conflictResponse: (String) -> String,
        block: suspend () -> T
    ): T? {
        aiInFlight[trackedJobId]?.let { (ownerId, existing) ->
            if (ownerId != device.deviceId) {
                sendJson(ex, 409, conflictResponse("AI job ID belongs to another paired device."))
                return null
            }
            return runBlocking { existing.await() as T }
        }

        val perDev = aiPerDeviceActive.computeIfAbsent(device.deviceId) { AtomicInteger(0) }
        val devSlotCount = perDev.incrementAndGet()
        if (devSlotCount > MAX_PER_DEVICE_AI_INFLIGHT) {
            perDev.decrementAndGet()
            ex.responseHeaders.add("Retry-After", "2")
            sendJson(ex, 429, busyResponse("Too many concurrent AI requests from ${device.deviceName}. Retrying shortly."))
            return null
        }

        if (!aiGlobalAdmissions.tryAcquire(250, TimeUnit.MILLISECONDS)) {
            perDev.decrementAndGet()
            ex.responseHeaders.add("Retry-After", "2")
            sendJson(ex, 429, busyResponse("PC AI worker queue is busy. Retrying shortly."))
            return null
        }

        var deferredCreated: Deferred<Any>? = null
        return try {
            recordAiJobStatus(initialStatus)
            val deferred = serverScope.async<Any> { block() }
            deferredCreated = deferred
            val raced = aiInFlight.putIfAbsent(trackedJobId, device.deviceId to deferred)
            if (raced != null) {
                deferred.cancel()
                if (raced.first != device.deviceId) {
                    sendJson(ex, 409, conflictResponse("AI job ID belongs to another paired device."))
                    return null
                }
                return runBlocking { raced.second.await() as T }
            }
            aiJobCoroutines[trackedJobId] = deferred
            runBlocking { deferred.await() as T }
        } finally {
            if (deferredCreated != null) {
                aiInFlight.remove(trackedJobId, device.deviceId to deferredCreated)
                aiJobCoroutines.remove(trackedJobId, deferredCreated)
            }
            if (perDev.decrementAndGet() <= 0) {
                aiPerDeviceActive.remove(device.deviceId, perDev)
            }
            aiGlobalAdmissions.release()
        }
    }

    companion object {
        private const val MAX_GLOBAL_AI_QUEUE = 6
        private const val MAX_PER_DEVICE_AI_INFLIGHT = 3
        private const val AI_JOB_RETENTION_MS = 15L * 60L * 1000L
    }
}
