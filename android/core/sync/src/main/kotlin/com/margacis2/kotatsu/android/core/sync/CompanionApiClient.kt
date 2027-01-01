package com.margacis2.kotatsu.android.core.sync

import android.content.Context
import android.net.ConnectivityManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.util.Log
import com.margacis2.kotatsu.android.core.common.AndroidChapterEntity
import com.margacis2.kotatsu.android.core.common.AndroidMangaEntity
import com.margacis2.kotatsu.android.core.common.AndroidThemeMode
import com.margacis2.kotatsu.android.core.common.PairedPcEntity
import com.margacis2.kotatsu.android.core.database.KotatsuAndroidDatabase
import com.margacis2.kotatsu.android.core.downloads.AndroidArchiveExtractor
import com.margacis2.kotatsu.android.core.network.AndroidNetworkStack
import com.margacis2.kotatsu.companion.core.*
import com.margacis2.kotatsu.companion.core.translation.PcTranslatePageRequest
import com.margacis2.kotatsu.companion.core.translation.PcTranslatePageResponse
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

sealed interface CompanionConnectionState {
    data object Idle : CompanionConnectionState
    data class DiscoveringPc(val detail: String = "Discovering Kotatsu PC on local network...") : CompanionConnectionState
    data class PcFound(val pcName: String, val host: String, val port: Int) : CompanionConnectionState
    data class Connecting(val host: String, val port: Int) : CompanionConnectionState
    data class VerifyingCertificate(val host: String, val fingerprintPrefix: String) : CompanionConnectionState
    data class Pairing(val pcName: String, val host: String) : CompanionConnectionState
    data class Connected(val pcName: String, val host: String, val port: Int) : CompanionConnectionState
    data class AuthFailed(val reason: String) : CompanionConnectionState
    data class PcUnavailable(val reason: String) : CompanionConnectionState
    data class ConnectionLost(val reason: String) : CompanionConnectionState
    data class Reconnecting(val host: String, val port: Int) : CompanionConnectionState

    val displayLabel: String
        get() = when (this) {
            Idle -> "Ready to pair"
            is DiscoveringPc -> detail
            is PcFound -> "PC found: $pcName ($host:$port)"
            is Connecting -> "Connecting to $host:$port..."
            is VerifyingCertificate -> "Verifying TLS certificate ($fingerprintPrefix...)..."
            is Pairing -> "Authenticating pairing code with $pcName..."
            is Connected -> "Connected to $pcName ($host:$port)"
            is AuthFailed -> "Authentication failed: $reason"
            is PcUnavailable -> "PC unavailable: $reason"
            is ConnectionLost -> "Connection lost: $reason"
            is Reconnecting -> "Reconnecting to $host:$port..."
        }
}

class CompanionApiClient(
    private val context: Context,
    private val db: KotatsuAndroidDatabase,
    private val networkStack: AndroidNetworkStack
) {
    private data class CachedResolvedEndpoint(
        val baseUrl: String,
        val fingerprint: String,
        val verifiedAtMs: Long
    )

    private data class BackoffState(
        val consecutiveFailures: Int,
        val retryAfterMs: Long,
        val reason: String
    )

    val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val verifiedEndpoints = ConcurrentHashMap<String, CachedResolvedEndpoint>()
    private val failureBackoff = ConcurrentHashMap<String, BackoffState>()
    private val resolveMutexes = ConcurrentHashMap<String, Mutex>()
    private val aiClients = ConcurrentHashMap<String, OkHttpClient>()

    private val _connectionState = MutableStateFlow<CompanionConnectionState>(CompanionConnectionState.Idle)
    val connectionState: StateFlow<CompanionConnectionState> = _connectionState.asStateFlow()

    fun invalidateResolvedHost(pcId: String) {
        verifiedEndpoints.remove(pcId)
    }

    private fun aiClientFor(fingerprint: String, baseClient: OkHttpClient): OkHttpClient {
        val norm = fingerprint.trim().lowercase().replace(":", "")
        return aiClients.getOrPut(norm) {
            baseClient.newBuilder()
                .writeTimeout(60, TimeUnit.SECONDS)
                .readTimeout(150, TimeUnit.SECONDS)
                .callTimeout(180, TimeUnit.SECONDS)
                .build()
        }
    }

    companion object {
        private const val VERIFIED_HOST_TTL_MS = 20_000L
        private const val MAX_BACKOFF_MS = 30_000L
        private const val BASE_BACKOFF_MS = 4_000L

        @Volatile
        private var instance: CompanionApiClient? = null

        fun getInstance(
            context: Context,
            db: KotatsuAndroidDatabase = KotatsuAndroidDatabase.getInstance(context),
            networkStack: AndroidNetworkStack = AndroidNetworkStack.getInstance(context, db)
        ): CompanionApiClient {
            val appCtx = context.applicationContext
            return instance ?: synchronized(this) {
                instance ?: CompanionApiClient(appCtx, db, networkStack).also { instance = it }
            }
        }
    }

    fun resetConnectionState() {
        _connectionState.value = CompanionConnectionState.Idle
    }

    fun clearErrorConnectionState() {
        val cur = _connectionState.value
        if (cur is CompanionConnectionState.AuthFailed ||
            cur is CompanionConnectionState.PcUnavailable ||
            cur is CompanionConnectionState.ConnectionLost
        ) {
            _connectionState.value = CompanionConnectionState.Idle
        }
    }

    fun clientForFingerprint(fingerprintSha256: String): OkHttpClient =
        networkStack.pinnedClientForFingerprint(fingerprintSha256)

    suspend fun discoverLanPcs(timeoutMs: Int = 1500): List<CompanionDiscoveryBeacon> = withContext(Dispatchers.IO) {
        val results = LinkedHashMap<String, CompanionDiscoveryBeacon>()
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val lock = runCatching { wifi?.createMulticastLock("kotatsu_lan_discover")?.apply { acquire() } }.getOrNull()
        try {
            DatagramSocket().use { socket ->
                socket.broadcast = true
                socket.soTimeout = 350
                val probe = "KOTATSU_DISCOVER_V1".toByteArray(Charsets.UTF_8)
                val targets = linkedSetOf(InetAddress.getByName("255.255.255.255"))
                runCatching {
                    val en = NetworkInterface.getNetworkInterfaces()
                    while (en.hasMoreElements()) {
                        val nif = en.nextElement()
                        if (!nif.isUp || nif.isLoopback) continue
                        nif.interfaceAddresses.forEach { ia ->
                            if (ia.address is Inet4Address && ia.broadcast != null) {
                                targets.add(ia.broadcast)
                            }
                        }
                    }
                }
                targets.forEach { addr ->
                    runCatching {
                        socket.send(DatagramPacket(probe, probe.size, addr, DEFAULT_DISCOVERY_UDP_PORT))
                    }
                }
                val deadline = System.currentTimeMillis() + timeoutMs
                val buf = ByteArray(1024)
                while (System.currentTimeMillis() < deadline) {
                    try {
                        val pkt = DatagramPacket(buf, buf.size)
                        socket.receive(pkt)
                        val str = String(pkt.data, 0, pkt.length, Charsets.UTF_8).trim()
                        val beacon = runCatching { json.decodeFromString<CompanionDiscoveryBeacon>(str) }.getOrNull()
                        if (beacon != null && beacon.app == "kotatsu-companion" && beacon.host.isNotBlank()) {
                            results[beacon.fingerprint.ifBlank { beacon.host }] = beacon
                        }
                    } catch (_: Throwable) {
                        break
                    }
                }
            }
        } catch (_: Throwable) {
        } finally {
            runCatching { if (lock?.isHeld == true) lock.release() }
        }
        results.values.toList()
    }

    suspend fun pairWithQrUri(qrUri: String): Result<PairedPcEntity> {
        return when (val validation = CompanionPairingPayload.parseQrWithDiagnostics(qrUri)) {
            is QrPayloadValidation.Invalid -> {
                _connectionState.value = CompanionConnectionState.AuthFailed(validation.reason)
                Result.failure(IllegalArgumentException(validation.reason))
            }
            is QrPayloadValidation.Valid -> pairWithPayload(validation.payload)
        }
    }

    suspend fun pairWithPayload(payload: CompanionPairingPayload): Result<PairedPcEntity> = withContext(Dispatchers.IO) {
        runCatching {
            if (payload.isExpired()) {
                val msg = "This pairing QR code expired. Generate a fresh code on your Windows PC."
                _connectionState.value = CompanionConnectionState.AuthFailed(msg)
                error(msg)
            }
            if (payload.hosts.isEmpty()) {
                val msg = "QR payload does not list any PC IP address."
                _connectionState.value = CompanionConnectionState.PcUnavailable(msg)
                error(msg)
            }

            _connectionState.value = CompanionConnectionState.Connecting(payload.primaryHost(), payload.port)
            val reachableResult = probeReachablePinnedHost(payload.hosts, payload.port, payload.fingerprint)
            val selectedHost = reachableResult.getOrElse { err ->
                if (err is CertificateException) {
                    _connectionState.value = CompanionConnectionState.AuthFailed(err.message ?: "Certificate mismatch")
                } else {
                    _connectionState.value = CompanionConnectionState.PcUnavailable(
                        "Cannot reach ${payload.pcName} at ${payload.hosts.joinToString()}:${payload.port}. Check same Wi-Fi/hotspot or Windows Firewall."
                    )
                }
                throw err
            }

            _connectionState.value = CompanionConnectionState.VerifyingCertificate(selectedHost, payload.fingerprint.take(12))
            val client = clientForFingerprint(payload.fingerprint)

            _connectionState.value = CompanionConnectionState.Pairing(payload.pcName, selectedHost)
            val paired = exchangePairingCode(
                client = client,
                host = selectedHost,
                port = payload.port,
                fingerprint = payload.fingerprint,
                code = payload.code,
                allHosts = payload.hosts,
                requireChannelBoundProof = false
            ).getOrElse { err ->
                _connectionState.value = CompanionConnectionState.AuthFailed(err.message ?: "Pairing rejected")
                throw err
            }

            db.upsertPairedPc(paired)
            cacheVerifiedEndpoint(paired)
            _connectionState.value = CompanionConnectionState.Connected(paired.pcName, paired.primaryHost, paired.port)
            syncThemeOnConnectIfEnabled(paired)
            if (db.settings.value.cloudSyncDeviceEncryptedShare && db.settings.value.autoSyncEnabled) {
                runCatching { exchangeEncryptedBundleOnConnect(paired) }
            }
            paired
        }
    }

    suspend fun pairWithManualCode(
        pairingCode: String,
        hostHint: String = "",
        portHint: Int = DEFAULT_COMPANION_HTTPS_PORT
    ): Result<PairedPcEntity> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanCode = CompanionCrypto.normalizePairingCode(pairingCode)
            if (cleanCode.length < 4) {
                val msg = "Enter the 8-character pairing code shown on your Windows PC."
                _connectionState.value = CompanionConnectionState.AuthFailed(msg)
                error(msg)
            }

            var resolvedPort = portHint.takeIf { it in 1024..65535 } ?: DEFAULT_COMPANION_HTTPS_PORT
            var resolvedHost = hostHint.trim()
            var resolvedFp = ""
            var discoveredName = "Windows PC"
            val candidateHosts = linkedSetOf<String>()

            if (resolvedHost.isNotBlank()) {
                candidateHosts.add(resolvedHost)
            } else {
                _connectionState.value = CompanionConnectionState.DiscoveringPc("Discovering PC on Wi-Fi / hotspot...")
                val discovered = discoverLanPcs()
                val match = discovered.firstOrNull { it.hasActiveCode } ?: discovered.firstOrNull()
                if (match != null) {
                    resolvedHost = match.host
                    resolvedFp = match.fingerprint
                    discoveredName = match.pcName
                    if (match.port in 1024..65535) resolvedPort = match.port
                    candidateHosts.add(match.host)
                    _connectionState.value = CompanionConnectionState.PcFound(match.pcName, match.host, resolvedPort)
                } else {
                    // Fallback when UDP multicast is dropped on hotspot/enterprise Wi-Fi:
                    // probe previously paired PC hosts + active network default gateway + Windows Hotspot IP
                    db.pairedPcs.value.forEach { old ->
                        candidateHosts.add(old.primaryHost)
                        candidateHosts.addAll(old.hosts)
                    }
                    detectDefaultGatewayHost()?.let { candidateHosts.add(it) }
                    candidateHosts.add("192.168.137.1") // Windows Mobile Hotspot
                    candidateHosts.add("192.168.43.1")  // Android Hotspot
                }
            }

            if (candidateHosts.isEmpty()) {
                val msg = "Could not auto-discover your Windows PC. Enter the PC IP address shown in Companion Settings."
                _connectionState.value = CompanionConnectionState.PcUnavailable(msg)
                error(msg)
            }

            val finalPort = resolvedPort
            var probeError: Throwable? = null
            var pickedHost: String? = null
            var pickedFp: String? = null

            val cleanCandidates = candidateHosts.map { it.trim() }.filter { it.isNotBlank() }.distinct()
            _connectionState.value = CompanionConnectionState.Connecting(cleanCandidates.first(), finalPort)
            if (cleanCandidates.size == 1) {
                val probed = probeHostFingerprint(cleanCandidates.first(), finalPort)
                if (probed.isSuccess) {
                    pickedHost = cleanCandidates.first()
                    pickedFp = probed.getOrThrow()
                } else {
                    probeError = probed.exceptionOrNull()
                }
            } else {
                val raced = probeFirstReachableHostFingerprint(cleanCandidates, finalPort)
                if (raced.isSuccess) {
                    val (h, fp) = raced.getOrThrow()
                    pickedHost = h
                    pickedFp = fp
                } else {
                    probeError = raced.exceptionOrNull()
                }
            }

            if (pickedHost == null || pickedFp == null) {
                val msg = "PC unreachable (${candidateHosts.joinToString(", ")}:$finalPort). Ensure Desktop server is running & Windows Firewall allows port $finalPort."
                _connectionState.value = CompanionConnectionState.PcUnavailable(msg)
                throw (probeError ?: IllegalStateException(msg))
            }

            // If UDP beacon carried an expected fingerprint, enforce strict match
            if (resolvedFp.isNotBlank() && !CompanionCrypto.constantTimeEquals(resolvedFp.lowercase(), pickedFp.lowercase())) {
                val msg = "Certificate fingerprint mismatch between LAN beacon and server at $pickedHost:$finalPort."
                _connectionState.value = CompanionConnectionState.AuthFailed(msg)
                error(msg)
            }

            _connectionState.value = CompanionConnectionState.VerifyingCertificate(pickedHost, pickedFp.take(12))
            val client = clientForFingerprint(pickedFp)
            _connectionState.value = CompanionConnectionState.Pairing(discoveredName, pickedHost)

            val allKnownHosts = (listOf(pickedHost) + db.pairedPcs.value.firstOrNull { it.certFingerprint.equals(pickedFp, true) }?.hosts.orEmpty()).distinct()
            val paired = exchangePairingCode(
                client = client,
                host = pickedHost,
                port = finalPort,
                fingerprint = pickedFp,
                code = cleanCode,
                allHosts = allKnownHosts,
                requireChannelBoundProof = true
            ).getOrElse { err ->
                _connectionState.value = CompanionConnectionState.AuthFailed(err.message ?: "Pairing rejected")
                throw err
            }

            db.upsertPairedPc(paired)
            cacheVerifiedEndpoint(paired)
            _connectionState.value = CompanionConnectionState.Connected(paired.pcName, paired.primaryHost, paired.port)
            syncThemeOnConnectIfEnabled(paired)
            if (db.settings.value.cloudSyncDeviceEncryptedShare && db.settings.value.autoSyncEnabled) {
                runCatching { exchangeEncryptedBundleOnConnect(paired) }
            }
            paired
        }
    }

    private fun cacheVerifiedEndpoint(pc: PairedPcEntity) {
        val normFp = pc.certFingerprint.trim().lowercase().replace(":", "")
        verifiedEndpoints[pc.pcId] = CachedResolvedEndpoint(
            baseUrl = "https://${pc.primaryHost}:${pc.port}",
            fingerprint = normFp,
            verifiedAtMs = System.currentTimeMillis()
        )
        failureBackoff.remove(pc.pcId)
    }

    private suspend fun probeFirstReachableHostFingerprint(
        hosts: List<String>,
        port: Int
    ): Result<Pair<String, String>> = coroutineScope {
        val winner = CompletableDeferred<Pair<String, String>?>()
        val errors = java.util.Collections.synchronizedList(mutableListOf<Throwable>())
        val activeCalls = java.util.Collections.synchronizedList(mutableListOf<okhttp3.Call>())
        val jobs = hosts.map { host ->
            launch(Dispatchers.IO) {
                val res = probeHostFingerprint(host, port) { call -> activeCalls.add(call) }
                val fp = res.getOrNull()
                if (!fp.isNullOrBlank()) {
                    winner.complete(host to fp)
                } else {
                    res.exceptionOrNull()?.let { errors.add(it) }
                }
            }
        }
        val watcher = launch {
            jobs.forEach { it.join() }
            if (!winner.isCompleted) winner.complete(null)
        }
        val hit = winner.await()
        watcher.cancel()
        if (hit != null) {
            synchronized(activeCalls) { activeCalls.forEach { runCatching { it.cancel() } } }
            jobs.forEach { it.cancel() }
            Result.success(hit)
        } else {
            Result.failure(errors.firstOrNull() ?: IllegalStateException("No Windows companion server reachable on $hosts:$port"))
        }
    }

    private suspend fun probeReachablePinnedHost(
        hosts: List<String>,
        port: Int,
        expectedFingerprint: String
    ): Result<String> = coroutineScope {
        val cleanHosts = hosts.map { it.trim() }.filter { it.isNotBlank() }.distinct()
        if (cleanHosts.isEmpty()) return@coroutineScope Result.failure(IllegalArgumentException("No hosts"))

        val normExpected = expectedFingerprint.trim().lowercase().replace(":", "")
        val firstMatch = CompletableDeferred<String>()
        val probeResults = java.util.Collections.synchronizedList(mutableListOf<Pair<String, Result<String>>>())
        val activeCalls = java.util.Collections.synchronizedList(mutableListOf<okhttp3.Call>())

        val jobs = cleanHosts.map { host ->
            launch(Dispatchers.IO) {
                val res = probeHostFingerprint(host, port) { call -> activeCalls.add(call) }
                probeResults.add(host to res)
                val actualFp = res.getOrNull()
                if (actualFp != null && CompanionCrypto.constantTimeEquals(actualFp.lowercase(), normExpected)) {
                    firstMatch.complete(host)
                }
            }
        }

        val watcher = launch {
            jobs.forEach { it.join() }
            if (!firstMatch.isCompleted) {
                firstMatch.complete("")
            }
        }

        val winner = firstMatch.await()
        watcher.cancel()
        if (winner.isNotBlank()) {
            synchronized(activeCalls) {
                activeCalls.forEach { runCatching { it.cancel() } }
            }
            jobs.forEach { it.cancel() }
            return@coroutineScope Result.success(winner)
        }

        var certMismatch: CertificateException? = null
        var firstErr: Throwable? = null
        synchronized(probeResults) {
            for ((host, res) in probeResults) {
                val actualFp = res.getOrNull()
                if (actualFp != null) {
                    certMismatch = CertificateException(
                        "Certificate mismatch on $host (expected ${normExpected.take(12)}..., got ${actualFp.take(12)}...)."
                    )
                } else if (firstErr == null) {
                    firstErr = res.exceptionOrNull()
                }
            }
        }
        Result.failure(certMismatch ?: firstErr ?: IllegalStateException("No Windows companion server reachable on $cleanHosts:$port"))
    }

    private fun probeHostFingerprint(
        host: String,
        port: Int,
        onCallCreated: ((okhttp3.Call) -> Unit)? = null
    ): Result<String> = runCatching {
        var captured: String? = null
        val tm = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                val cert = chain?.firstOrNull() ?: return
                cert.checkValidity()
                captured = CompanionCrypto.certificateFingerprintSha256(cert)
            }
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val ssl = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf(tm), SecureRandom())
        }
        // IMPORTANT: Derive from sharedPoolClient (Dispatcher + ConnectionPool only), NOT okHttpClient,
        // so manga-source SSRF interceptors never block local LAN / hotspot Windows Companion IPs.
        val probeClient = AndroidNetworkStack.sharedPoolClient.newBuilder()
            .sslSocketFactory(ssl.socketFactory, tm)
            .hostnameVerifier { _, _ -> true }
            .connectTimeout(4000, TimeUnit.MILLISECONDS)
            .readTimeout(8500, TimeUnit.MILLISECONDS)
            .build()
        val req = Request.Builder().url("https://$host:$port/api/v1/status").get().build()
        val call = probeClient.newCall(req)
        onCallCreated?.invoke(call)
        val callOutcome = runCatching { call.execute().close() }
        captured ?: run {
            val cause = callOutcome.exceptionOrNull()
            if (cause != null && !call.isCanceled()) {
                Log.w("KotatsuCompanion", "probeHostFingerprint($host:$port) failed", cause)
            }
            val detail = cause?.let { " — ${it::class.java.simpleName}: ${it.message ?: it.toString()}" }.orEmpty()
            error("No Windows companion server reachable at https://$host:$port$detail")
        }
    }

    private fun exchangePairingCode(
        client: OkHttpClient,
        host: String,
        port: Int,
        fingerprint: String,
        code: String,
        allHosts: List<String>,
        requireChannelBoundProof: Boolean = false
    ): Result<PairedPcEntity> = runCatching {
        val s = db.settings.value
        val deviceId = s.deviceId
        val deviceName = s.deviceName.ifBlank { "Android Device" }
        val normCode = CompanionCrypto.normalizePairingCode(code)

        // Channel-bound ECDH+PBKDF2 pairing challenge ensures manual pairing never transmits
        // the plaintext pairing code or bearer token over an unverified TLS certificate.
        val challengeReq = Request.Builder()
            .url("https://$host:$port/api/v1/pair/challenge")
            .get()
            .build()
        val challenge = runCatching {
            client.newCall(challengeReq).execute().use { chResp ->
                if (!chResp.isSuccessful) error("Challenge HTTP ${chResp.code}")
                json.decodeFromString<PairChallengeResponse>(chResp.body.string())
            }
        }.getOrElse { chErr ->
            if (requireChannelBoundProof) {
                throw IllegalStateException(
                    "PC does not support channel-bound manual pairing yet; scan the QR code or update Desktop (${chErr.message})."
                )
            }
            null
        }

        var pairingKey: ByteArray? = null
        val reqDto = if (challenge != null) {
            if (!CompanionCrypto.constantTimeEquals(challenge.certSha256.lowercase(), fingerprint.lowercase())) {
                error("PC certificate fingerprint mismatch during pairing challenge.")
            }
            val kp = CompanionCrypto.generateEcdhP256KeyPair()
            val clientPubB64 = java.util.Base64.getEncoder().encodeToString(kp.public.encoded)
            val key = CompanionCrypto.deriveChannelBoundPairingKey(
                privateKey = kp.private,
                peerPublicKeyDerBase64 = challenge.serverEphemeralPubKey,
                normalizedCode = normCode,
                serverCertSha256 = fingerprint,
                challengeNonce = challenge.nonce
            )
            pairingKey = key
            val proofHmac = CompanionCrypto.computePairingProofHmac(
                pairingKey = key,
                challengeId = challenge.challengeId,
                deviceId = deviceId,
                clientPublicKeyBase64 = clientPubB64,
                serverPublicKeyBase64 = challenge.serverEphemeralPubKey,
                serverCertSha256 = fingerprint,
                challengeNonce = challenge.nonce
            )
            PairExchangeRequest(
                code = "",
                deviceId = deviceId,
                deviceName = deviceName,
                platform = "ANDROID",
                appVersion = "1.0.3",
                challengeId = challenge.challengeId,
                clientEphemeralPubKey = clientPubB64,
                pairingProofHmac = proofHmac
            )
        } else {
            PairExchangeRequest(
                code = code,
                deviceId = deviceId,
                deviceName = deviceName,
                platform = "ANDROID",
                appVersion = "1.0.3"
            )
        }

        try {
            val req = Request.Builder()
                .url("https://$host:$port/api/v1/pair")
                .post(json.encodeToString(reqDto).toRequestBody(jsonMedia))
                .build()
            client.newCall(req).execute().use { resp ->
                val raw = resp.body.string()
                val parsed = runCatching { json.decodeFromString<PairExchangeResponse>(raw) }.getOrNull()
                if (!resp.isSuccessful || parsed == null || !parsed.accepted) {
                    error(parsed?.errorMessage ?: "Pairing rejected by PC (HTTP ${resp.code})")
                }
                val resolvedToken = when {
                    parsed.encryptedDeviceToken.isNotBlank() && pairingKey != null ->
                        CompanionCrypto.unwrapSecretWithKey(pairingKey, parsed.encryptedDeviceToken)
                    parsed.deviceToken.isNotBlank() && !requireChannelBoundProof ->
                        parsed.deviceToken
                    else -> error("Pairing server returned invalid or unwrapped device token.")
                }
                val now = System.currentTimeMillis()
                PairedPcEntity(
                    pcId = parsed.serverCertSha256.ifBlank { fingerprint },
                    pcName = parsed.pcName.ifBlank { "Windows PC" },
                    primaryHost = host,
                    hosts = (listOf(host) + allHosts).distinct().filter { it.isNotBlank() },
                    port = port,
                    certFingerprint = parsed.serverCertSha256.ifBlank { fingerprint },
                    clientDeviceId = parsed.deviceId.ifBlank { s.deviceId },
                    bearerToken = resolvedToken,
                    pairedAt = now,
                    lastSeenAt = now,
                    isActive = true
                )
            }
        } finally {
            pairingKey?.fill(0)
        }
    }

    private fun detectDefaultGatewayHost(): String? {
        return runCatching {
            val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val net = cm?.activeNetwork ?: return null
            val lp = cm.getLinkProperties(net) ?: return null
            lp.routes.firstOrNull { it.isDefaultRoute && it.gateway is Inet4Address }?.gateway?.hostAddress
        }.getOrNull()
    }

    suspend fun resolveBaseUrl(
        pc: PairedPcEntity,
        forceProbe: Boolean = false,
        bypassBackoff: Boolean = true
    ): Pair<String, OkHttpClient> {
        val client = clientForFingerprint(pc.certFingerprint)
        val normFp = pc.certFingerprint.trim().lowercase().replace(":", "")
        val now = System.currentTimeMillis()
        if (!forceProbe) {
            verifiedEndpoints[pc.pcId]?.let { cached ->
                if (cached.fingerprint == normFp && now - cached.verifiedAtMs < VERIFIED_HOST_TTL_MS) {
                    return cached.baseUrl to client
                }
            }
        }

        val mutex = resolveMutexes.getOrPut(pc.pcId) { Mutex() }
        return mutex.withLock {
            val nowLocked = System.currentTimeMillis()
            if (!forceProbe) {
                verifiedEndpoints[pc.pcId]?.let { cached ->
                    if (cached.fingerprint == normFp && nowLocked - cached.verifiedAtMs < VERIFIED_HOST_TTL_MS) {
                        return@withLock cached.baseUrl to client
                    }
                }
            }

            if (!forceProbe && !bypassBackoff) {
                failureBackoff[pc.pcId]?.let { backoff ->
                    if (nowLocked < backoff.retryAfterMs) {
                        throw ConnectException("${pc.pcName} unreachable (${backoff.reason})")
                    }
                }
            }

            val probeClient = client.newBuilder()
                .connectTimeout(950, TimeUnit.MILLISECONDS)
                .readTimeout(1800, TimeUnit.MILLISECONDS)
                .build()
            val candidates = linkedSetOf<String>()
            candidates.add(pc.primaryHost)
            candidates.addAll(pc.hosts)
            detectDefaultGatewayHost()?.let { candidates.add(it) }
            candidates.add("192.168.137.1") // Windows Mobile Hotspot gateway
            candidates.add("192.168.43.1")  // Android Hotspot gateway

            suspend fun tryHostsParallel(hostList: Collection<String>, portToTry: Int): Pair<String, String>? = coroutineScope {
                val cleanHosts = hostList.map { it.trim() }.filter { it.isNotBlank() }.distinct()
                if (cleanHosts.isEmpty()) return@coroutineScope null
                val winner = CompletableDeferred<Pair<String, String>?>()
                val activeCalls = java.util.Collections.synchronizedList(mutableListOf<okhttp3.Call>())
                val jobs = cleanHosts.map { h ->
                    launch(Dispatchers.IO) {
                        val base = "https://$h:$portToTry"
                        val req = Request.Builder()
                            .url("$base/api/v1/status")
                            .header("Authorization", "Bearer ${pc.bearerToken}")
                            .get()
                            .build()
                        val call = probeClient.newCall(req)
                        activeCalls.add(call)
                        val reachable = runCatching {
                            call.execute().use { resp -> resp.isSuccessful || resp.code == 401 }
                        }.getOrDefault(false)
                        if (reachable) {
                            winner.complete(h to base)
                        }
                    }
                }
                val watcher = launch {
                    jobs.forEach { it.join() }
                    if (!winner.isCompleted) winner.complete(null)
                }
                val hit = winner.await()
                watcher.cancel()
                if (hit != null) {
                    synchronized(activeCalls) { activeCalls.forEach { runCatching { it.cancel() } } }
                    jobs.forEach { it.cancel() }
                }
                hit
            }

            fun onHostResolved(matchedHost: String, base: String, resolvedPort: Int): Pair<String, OkHttpClient> {
                verifiedEndpoints[pc.pcId] = CachedResolvedEndpoint(base, normFp, System.currentTimeMillis())
                failureBackoff.remove(pc.pcId)
                val updatedHosts = (listOf(matchedHost) + pc.hosts).distinct().take(8)
                if (matchedHost != pc.primaryHost || resolvedPort != pc.port || updatedHosts != pc.hosts) {
                    db.upsertPairedPc(
                        pc.copy(
                            primaryHost = matchedHost,
                            port = resolvedPort,
                            hosts = updatedHosts,
                            lastSeenAt = System.currentTimeMillis()
                        )
                    )
                }
                return base to client
            }

            tryHostsParallel(candidates, pc.port)?.let { (h, base) ->
                return@withLock onHostResolved(h, base, pc.port)
            }

            if (pc.port != DEFAULT_COMPANION_HTTPS_PORT) {
                tryHostsParallel(candidates, DEFAULT_COMPANION_HTTPS_PORT)?.let { (h, base) ->
                    return@withLock onHostResolved(h, base, DEFAULT_COMPANION_HTTPS_PORT)
                }
            }

            // Last resort when switching Wi-Fi <-> Hotspot or PC restarted on another port:
            // async UDP broadcast matched by pinned certFingerprint
            val discoveredBeacon = runCatching {
                discoverLanPcs(timeoutMs = 700)
                    .firstOrNull { it.fingerprint.equals(pc.certFingerprint, ignoreCase = true) }
            }.getOrNull()
            if (discoveredBeacon != null) {
                val beaconHosts = (listOf(discoveredBeacon.host) + candidates).distinct()
                tryHostsParallel(beaconHosts, discoveredBeacon.port)?.let { (h, base) ->
                    return@withLock onHostResolved(h, base, discoveredBeacon.port)
                }
            }

            val prevFails = failureBackoff[pc.pcId]?.consecutiveFailures ?: 0
            val nextFails = prevFails + 1
            val waitMs = (BASE_BACKOFF_MS shl minOf(nextFails - 1, 3)).coerceAtMost(MAX_BACKOFF_MS)
            failureBackoff[pc.pcId] = BackoffState(
                consecutiveFailures = nextFails,
                retryAfterMs = System.currentTimeMillis() + waitMs,
                reason = "no companion response on ${pc.primaryHost}:${pc.port}"
            )
            verifiedEndpoints.remove(pc.pcId)
            throw ConnectException("Windows PC (${pc.pcName}) unreachable on LAN/Hotspot")
        }
    }

    suspend fun fetchStatus(pc: PairedPcEntity): Result<CompanionServerStatusDto> = withContext(Dispatchers.IO) {
        runCatching {
            _connectionState.value = CompanionConnectionState.Reconnecting(pc.primaryHost, pc.port)
            val (base, client) = resolveBaseUrl(pc)
            val req = Request.Builder()
                .url("$base/api/v1/status")
                .header("Authorization", "Bearer ${pc.bearerToken}")
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                if (resp.code == 401) {
                    _connectionState.value = CompanionConnectionState.AuthFailed("Device token was revoked on PC. Re-pair required.")
                    error("Device revoked or unauthorized (HTTP 401)")
                }
                if (!resp.isSuccessful) {
                    _connectionState.value = CompanionConnectionState.ConnectionLost("HTTP ${resp.code}")
                    error("PC returned HTTP ${resp.code}")
                }
                val dto = json.decodeFromString<CompanionServerStatusDto>(resp.body.string())
                db.upsertPairedPc(pc.copy(pcName = dto.pcName, lastSeenAt = System.currentTimeMillis()))
                dto.theme?.let { applyWindowsThemeIfEnabled(it) }
                _connectionState.value = CompanionConnectionState.Connected(dto.pcName, pc.primaryHost, pc.port)
                dto
            }
        }.onFailure { err ->
            if (_connectionState.value !is CompanionConnectionState.AuthFailed) {
                _connectionState.value = CompanionConnectionState.PcUnavailable(err.message ?: "PC offline")
            }
        }
    }

    suspend fun fetchWindowsTheme(pc: PairedPcEntity): Result<CompanionThemeDto> = withContext(Dispatchers.IO) {
        runCatching {
            val (base, client) = resolveBaseUrl(pc)
            val req = Request.Builder()
                .url("$base/api/v1/theme")
                .header("Authorization", "Bearer ${pc.bearerToken}")
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("Theme sync failed: HTTP ${resp.code}")
                val dto = json.decodeFromString<CompanionThemeDto>(resp.body.string())
                applyWindowsThemeIfEnabled(dto, forceSaveSnapshot = true)
                dto
            }
        }
    }

    private suspend fun syncThemeOnConnectIfEnabled(pc: PairedPcEntity) {
        if (db.settings.value.followWindowsTheme || db.settings.value.syncWindowsThemeOnConnect) {
            runCatching {
                val (base, client) = resolveBaseUrl(pc)
                val req = Request.Builder()
                    .url("$base/api/v1/theme")
                    .header("Authorization", "Bearer ${pc.bearerToken}")
                    .get()
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val dto = json.decodeFromString<CompanionThemeDto>(resp.body.string())
                        applyWindowsThemeIfEnabled(dto)
                    }
                }
            }
        }
    }

    private fun applyWindowsThemeIfEnabled(dto: CompanionThemeDto, forceSaveSnapshot: Boolean = false) {
        val current = db.settings.value
        if (!current.followWindowsTheme && !forceSaveSnapshot) return
        val next = current.copy(
            syncedWindowsTheme = dto,
            themeModeName = if (current.followWindowsTheme) AndroidThemeMode.WINDOWS_SYNCED.name else current.themeModeName,
            accentColorHex = if (current.followWindowsTheme && current.syncWindowsAccent) dto.accentColorHex else current.accentColorHex
        )
        db.updateSettings(next)
    }

    suspend fun fetchPcCatalog(pc: PairedPcEntity): Result<List<CompanionCatalogMangaDto>> = withContext(Dispatchers.IO) {
        runCatching {
            val (base, client) = resolveBaseUrl(pc)
            val req = Request.Builder()
                .url("$base/api/v1/library/catalog")
                .header("Authorization", "Bearer ${pc.bearerToken}")
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("Failed to fetch PC library: HTTP ${resp.code}")
                json.decodeFromString(resp.body.string())
            }
        }
    }

    suspend fun fetchPendingTransfers(pc: PairedPcEntity): Result<List<OutgoingTransferItemDto>> = withContext(Dispatchers.IO) {
        runCatching {
            val (base, client) = resolveBaseUrl(pc)
            val devId = db.settings.value.deviceId
            val req = Request.Builder()
                .url("$base/api/v1/transfers/pending?deviceId=$devId")
                .header("Authorization", "Bearer ${pc.bearerToken}")
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("HTTP ${resp.code}")
                json.decodeFromString(resp.body.string())
            }
        }
    }

    suspend fun prepareDownloadManifest(pc: PairedPcEntity, mangaId: Long, chapterId: Long): Result<CbzTransferManifest> =
        withContext(Dispatchers.IO) {
            runCatching {
                val (base, client) = resolveBaseUrl(pc)
                val body = json.encodeToString(CompanionPrepareRequest(mangaId, chapterId))
                val req = Request.Builder()
                    .url("$base/api/v1/cbz/prepare")
                    .header("Authorization", "Bearer ${pc.bearerToken}")
                    .post(body.toRequestBody(jsonMedia))
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) error("PC could not prepare CBZ: HTTP ${resp.code}")
                    json.decodeFromString(resp.body.string())
                }
            }
        }

    suspend fun syncProgressWithPc(pc: PairedPcEntity): Result<CompanionSyncResponse> = withContext(Dispatchers.IO) {
        runCatching {
            val (base, client) = resolveBaseUrl(pc)
            val s = db.settings.value
            val localRecords = db.progressBySeriesKey.value.values.toList()
            val reqPayload = CompanionSyncRequest(
                deviceId = s.deviceId,
                deviceName = s.deviceName,
                records = localRecords,
                bookmarks = db.bookmarks.value
            )
            val req = Request.Builder()
                .url("$base/api/v1/sync/progress")
                .header("Authorization", "Bearer ${pc.bearerToken}")
                .post(json.encodeToString(reqPayload).toRequestBody(jsonMedia))
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("Sync failed: HTTP ${resp.code}")
                val syncResp = json.decodeFromString<CompanionSyncResponse>(resp.body.string())
                db.applyMergedSyncResults(
                    mergedRecords = syncResp.mergedRecords,
                    remoteBookmarks = syncResp.bookmarks,
                    remoteConflicts = syncResp.conflicts
                )
                db.upsertPairedPc(pc.copy(lastSeenAt = System.currentTimeMillis()))
                if (s.followWindowsTheme && s.autoSyncWindowsTheme) {
                    runCatching { fetchWindowsTheme(pc) }
                }
                syncResp
            }
        }
    }

    suspend fun fetchPcAiCapabilities(
        pc: PairedPcEntity,
        forceRefresh: Boolean = false
    ): Result<PcAiCapabilitiesDto> = withContext(Dispatchers.IO) {
        runCatching {
            val (base, client) = resolveBaseUrl(
                pc = pc,
                forceProbe = forceRefresh,
                bypassBackoff = forceRefresh
            )
            val req = Request.Builder()
                .url("$base/api/v1/ai/capabilities")
                .header("Authorization", "Bearer ${pc.bearerToken}")
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                if (resp.code == 401) error("PC authentication failed (HTTP 401). Please re-pair.")
                if (!resp.isSuccessful) error("PC AI capabilities failed: HTTP ${resp.code}")
                val dto = json.decodeFromString<PcAiCapabilitiesDto>(resp.body.string())
                db.upsertPairedPc(pc.copy(pcName = dto.pcName.ifBlank { pc.pcName }, lastSeenAt = System.currentTimeMillis()))
                dto
            }
        }.onFailure { err ->
            if (err is IOException) invalidateResolvedHost(pc.pcId)
        }
    }

    suspend fun togglePcModelActive(
        pc: PairedPcEntity,
        category: String,
        modelId: String,
        active: Boolean
    ): Result<com.margacis2.kotatsu.companion.core.PcModelToggleResponse> = withContext(Dispatchers.IO) {
        runCatching {
            val (base, client) = resolveBaseUrl(pc)
            val payload = com.margacis2.kotatsu.companion.core.PcModelToggleRequest(
                category = category,
                modelId = modelId,
                active = active
            )
            val req = Request.Builder()
                .url("$base/api/v1/ai/models/toggle")
                .header("Authorization", "Bearer ${pc.bearerToken}")
                .post(json.encodeToString(payload).toRequestBody(jsonMedia))
                .build()
            client.newCall(req).execute().use { resp ->
                val txt = resp.body.string()
                val res = runCatching {
                    json.decodeFromString<com.margacis2.kotatsu.companion.core.PcModelToggleResponse>(txt)
                }.getOrNull()
                if (!resp.isSuccessful) error(res?.message ?: "PC model toggle failed: HTTP ${resp.code}")
                res ?: error("Invalid PC model toggle response")
            }
        }
    }

    suspend fun fetchAiJobStatus(pc: PairedPcEntity, jobId: String): Result<PcRemoteAiJobStatusDto> = withContext(Dispatchers.IO) {
        runCatching {
            val (base, client) = resolveBaseUrl(pc)
            val req = Request.Builder()
                .url("$base/api/v1/ai/jobs/$jobId")
                .header("Authorization", "Bearer ${pc.bearerToken}")
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("Job status HTTP ${resp.code}")
                json.decodeFromString<PcRemoteAiJobStatusDto>(resp.body.string())
            }
        }
    }

    suspend fun cancelAiJob(pc: PairedPcEntity, jobId: String): Result<PcRemoteAiJobStatusDto> = withContext(Dispatchers.IO) {
        runCatching {
            val (base, client) = resolveBaseUrl(pc)
            val req = Request.Builder()
                .url("$base/api/v1/ai/jobs/$jobId/cancel")
                .header("Authorization", "Bearer ${pc.bearerToken}")
                .post("{}".toRequestBody(jsonMedia))
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("Cancel job HTTP ${resp.code}")
                json.decodeFromString<PcRemoteAiJobStatusDto>(resp.body.string())
            }
        }
    }

    private suspend fun executeCancellableCall(call: Call): Response =
        suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { runCatching { call.cancel() } }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    if (cont.isActive) {
                        cont.resume(response)
                    } else {
                        runCatching { response.close() }
                    }
                }
            })
        }

    private suspend inline fun <reified Req, reified Resp> postRemoteAiWithBackoff(
        pc: PairedPcEntity,
        endpointPath: String,
        reqDto: Req,
        crossinline extractError: (Resp?) -> String?,
        fallbackLabel: String
    ): Result<Resp> = withContext(Dispatchers.IO) {
        runCatching {
            val payloadJson = json.encodeToString(reqDto)
            var lastErr: Throwable? = null
            for (attempt in 0..1) {
                val (base, baseClient) = resolveBaseUrl(pc)
                val aiClient = aiClientFor(pc.certFingerprint, baseClient)
                val req = Request.Builder()
                    .url("$base$endpointPath")
                    .header("Authorization", "Bearer ${pc.bearerToken}")
                    .post(payloadJson.toRequestBody(jsonMedia))
                    .build()
                var retryDelayMs = 0L
                executeCancellableCall(aiClient.newCall(req)).use { resp ->
                    val bodyStr = resp.body.string()
                    val parsed = runCatching { json.decodeFromString<Resp>(bodyStr) }.getOrNull()
                    if (resp.code == 429 && attempt == 0) {
                        val retrySec = resp.header("Retry-After")?.trim()?.toLongOrNull()?.coerceIn(1L, 4L) ?: 2L
                        val jitter = java.util.concurrent.ThreadLocalRandom.current().nextLong(120L, 420L)
                        retryDelayMs = retrySec * 1000L + jitter
                        return@use
                    }
                    if (!resp.isSuccessful) {
                        error(extractError(parsed) ?: "$fallbackLabel failed: HTTP ${resp.code}")
                    }
                    return@runCatching parsed ?: error("Invalid $fallbackLabel response")
                }
                if (retryDelayMs > 0L) {
                    delay(retryDelayMs)
                    lastErr = IllegalStateException("$fallbackLabel queue busy (HTTP 429)")
                }
            }
            throw (lastErr ?: IllegalStateException("$fallbackLabel failed"))
        }.onFailure { err ->
            if (err is IOException) invalidateResolvedHost(pc.pcId)
        }
    }

    suspend fun remoteColorizePage(pc: PairedPcEntity, reqDto: PcColorizePageRequest): Result<PcColorizePageResponse> =
        postRemoteAiWithBackoff(
            pc = pc,
            endpointPath = "/api/v1/ai/colorize/page",
            reqDto = reqDto,
            extractError = { it?.errorMessage },
            fallbackLabel = "PC colorization"
        )

    suspend fun remoteTranslatePage(pc: PairedPcEntity, reqDto: PcTranslatePageRequest): Result<PcTranslatePageResponse> =
        postRemoteAiWithBackoff(
            pc = pc,
            endpointPath = "/api/v1/translate/page",
            reqDto = reqDto,
            extractError = { it?.errorMessage },
            fallbackLabel = "PC translation"
        )

    suspend fun pushEncryptedBundleToPc(pc: PairedPcEntity, customSecret: String = ""): Result<Int> =
        withContext(Dispatchers.IO) {
            runCatching {
                val (base, client) = resolveBaseUrl(pc)
                val secret = customSecret.ifBlank { pc.bearerToken }
                val bundle = db.exportEncryptedSyncBundle(secret, includeCloudAuth = db.settings.value.cloudSyncDeviceEncryptedShare)
                val req = Request.Builder()
                    .url("$base/api/v1/sync/encrypted-bundle")
                    .header("Authorization", "Bearer ${pc.bearerToken}")
                    .apply { if (customSecret.isNotBlank()) header("X-Sync-Secret", customSecret) }
                    .post(json.encodeToString(bundle).toRequestBody(jsonMedia))
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) error("Encrypted sync upload failed: HTTP ${resp.code}")
                    json.decodeFromString<kotlinx.serialization.json.JsonObject>(resp.body.string())["mergedRecords"]
                        ?.let { it.toString().toIntOrNull() } ?: 1
                }
            }
        }

    suspend fun pullEncryptedBundleFromPc(pc: PairedPcEntity, customSecret: String = ""): Result<Int> =
        withContext(Dispatchers.IO) {
            runCatching {
                val (base, client) = resolveBaseUrl(pc)
                val secret = customSecret.ifBlank { pc.bearerToken }
                val req = Request.Builder()
                    .url("$base/api/v1/sync/encrypted-bundle")
                    .header("Authorization", "Bearer ${pc.bearerToken}")
                    .apply { if (customSecret.isNotBlank()) header("X-Sync-Secret", customSecret) }
                    .get()
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) error("Encrypted sync pull failed: HTTP ${resp.code}")
                    val pulled = json.decodeFromString<CompanionEncryptedPullResponse>(resp.body.string())
                    val b = pulled.bundle ?: return@use 0
                    db.importEncryptedSyncBundle(b, secret).getOrThrow()
                }
            }
        }

    private suspend fun exchangeEncryptedBundleOnConnect(pc: PairedPcEntity) {
        pullEncryptedBundleFromPc(pc)
        pushEncryptedBundleToPc(pc)
    }

    suspend fun importLocalCbzFromUri(uri: Uri): Result<Pair<AndroidMangaEntity, AndroidChapterEntity>> =
        AndroidArchiveExtractor.importLocalArchiveFromUri(
            context = context,
            libraryRootDir = File(db.appFilesDir, "library_cbz").apply { mkdirs() },
            uri = uri
        ).onSuccess { (manga, chapter) ->
            db.upsertMangaAndChapter(manga, chapter)
        }

    suspend fun fetchRemoteArtifactManifest(pc: PairedPcEntity, chapterId: Long? = null): Result<ProcessedArtifactManifestDto> =
        withContext(Dispatchers.IO) {
            runCatching {
                val (base, client) = resolveBaseUrl(pc)
                val q = if (chapterId != null) "?chapterId=$chapterId" else ""
                val req = Request.Builder()
                    .url("$base/api/v1/artifacts/manifest$q")
                    .header("Authorization", "Bearer ${pc.bearerToken}")
                    .get()
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) error("Artifact manifest failed: HTTP ${resp.code}")
                    json.decodeFromString<ProcessedArtifactManifestDto>(resp.body.string())
                }
            }
        }

    suspend fun downloadRemoteArtifactBytes(
        pc: PairedPcEntity,
        descriptor: ProcessedArtifactDescriptorDto
    ): Result<ByteArray> = withContext(Dispatchers.IO) {
        runCatching {
            val (base, client) = resolveBaseUrl(pc)
            val req = Request.Builder()
                .url("$base/api/v1/artifacts/download?artifactId=${Uri.encode(descriptor.artifactId)}")
                .header("Authorization", "Bearer ${pc.bearerToken}")
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("Artifact download failed: HTTP ${resp.code}")
                val lenHeader = resp.header("Content-Length")?.trim()?.toLongOrNull()
                if (lenHeader != null && lenHeader > 24L * 1024L * 1024L) {
                    error("Artifact exceeds 24 MB safety limit")
                }
                val bytes = resp.body.bytes()
                if (bytes.size > 24 * 1024 * 1024) error("Artifact exceeds 24 MB safety limit")
                ImageSecurityValidator.validateImageBytes(bytes)
                val actualSha = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
                    .joinToString("") { "%02x".format(it) }
                require(CompanionCrypto.constantTimeEquals(actualSha.lowercase(), descriptor.artifactSha256.lowercase())) {
                    "Downloaded artifact SHA-256 mismatch"
                }
                bytes
            }
        }
    }

    suspend fun uploadProcessedArtifact(
        pc: PairedPcEntity,
        descriptor: ProcessedArtifactDescriptorDto,
        imageBytes: ByteArray
    ): Result<ArtifactUploadResponseDto> = withContext(Dispatchers.IO) {
        runCatching {
            ImageSecurityValidator.validateImageBytes(imageBytes)
            val (base, client) = resolveBaseUrl(pc)
            val payload = kotlinx.serialization.json.buildJsonObject {
                put("descriptor", json.encodeToJsonElement(ProcessedArtifactDescriptorDto.serializer(), descriptor))
                put("imageBase64", kotlinx.serialization.json.JsonPrimitive(android.util.Base64.encodeToString(imageBytes, android.util.Base64.NO_WRAP)))
            }.toString()
            val req = Request.Builder()
                .url("$base/api/v1/artifacts/upload")
                .header("Authorization", "Bearer ${pc.bearerToken}")
                .post(payload.toRequestBody(jsonMedia))
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("Artifact upload failed: HTTP ${resp.code}")
                json.decodeFromString<ArtifactUploadResponseDto>(resp.body.string())
            }
        }
    }
}
