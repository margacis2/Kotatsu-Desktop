package com.kishore.kotatsu.companion.network

import android.content.Context
import android.net.Uri
import android.net.wifi.WifiManager
import android.provider.OpenableColumns
import com.kishore.kotatsu.companion.core.*
import com.kishore.kotatsu.companion.data.AndroidChapterEntity
import com.kishore.kotatsu.companion.data.AndroidMangaEntity
import com.kishore.kotatsu.companion.data.CompanionDatabase
import com.kishore.kotatsu.companion.data.PairedPcEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import kotlin.math.abs

class CompanionApiClient(
    private val context: Context,
    private val db: CompanionDatabase
) {
    val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val pinnedClients = ConcurrentHashMap<String, OkHttpClient>()

    fun clientForFingerprint(fingerprintSha256: String): OkHttpClient {
        val norm = fingerprintSha256.trim().lowercase()
        return pinnedClients.getOrPut(norm) {
            val sslCtx = CompanionCrypto.buildPinnedSslContext(norm)
            val tm = CompanionCrypto.buildPinnedTrustManager(norm)
            OkHttpClient.Builder()
                .sslSocketFactory(sslCtx.socketFactory, tm)
                .hostnameVerifier { _, session ->
                    val peerCert = runCatching { session.peerCertificates.firstOrNull() as? X509Certificate }.getOrNull()
                    peerCert != null && CompanionCrypto.constantTimeEquals(
                        CompanionCrypto.certificateFingerprintSha256(peerCert),
                        norm
                    )
                }
                .connectTimeout(6, TimeUnit.SECONDS)
                .readTimeout(25, TimeUnit.SECONDS)
                .writeTimeout(25, TimeUnit.SECONDS)
                .build()
        }
    }

    suspend fun discoverLanPcs(timeoutMs: Int = 1400): List<CompanionDiscoveryBeacon> = withContext(Dispatchers.IO) {
        val results = LinkedHashMap<String, CompanionDiscoveryBeacon>()
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val lock = runCatching { wifi?.createMulticastLock("kotatsu_lan_discover")?.apply { acquire() } }.getOrNull()
        try {
            DatagramSocket().use { sock ->
                sock.broadcast = true
                sock.soTimeout = 350
                val probe = "KOTATSU_DISCOVER_V1".toByteArray(Charsets.UTF_8)
                val targets = linkedSetOf(InetAddress.getByName("255.255.255.255"))
                runCatching {
                    NetworkInterface.getNetworkInterfaces().asSequence()
                        .filter { it.isUp && !it.isLoopback }
                        .flatMap { it.interfaceAddresses.asSequence() }
                        .mapNotNull { it.broadcast }
                        .forEach { targets.add(it) }
                }
                targets.forEach { addr ->
                    runCatching { sock.send(DatagramPacket(probe, probe.size, addr, DEFAULT_DISCOVERY_UDP_PORT)) }
                }

                val deadline = System.currentTimeMillis() + timeoutMs
                val buf = ByteArray(1024)
                while (System.currentTimeMillis() < deadline) {
                    try {
                        val pkt = DatagramPacket(buf, buf.size)
                        sock.receive(pkt)
                        val str = String(pkt.data, 0, pkt.length, Charsets.UTF_8).trim()
                        val beacon = runCatching { json.decodeFromString<CompanionDiscoveryBeacon>(str) }.getOrNull()
                        if (beacon != null && beacon.app == "kotatsu-companion") {
                            results["${beacon.host}:${beacon.port}"] = beacon
                        }
                    } catch (_: SocketTimeoutException) {
                        // poll until deadline
                    }
                }
            }
        } finally {
            runCatching { if (lock?.isHeld == true) lock.release() }
        }
        results.values.toList()
    }

    suspend fun pairWithQrUri(qrUri: String): Result<PairedPcEntity> = withContext(Dispatchers.IO) {
        runCatching {
            val payload = CompanionPairingPayload.fromQrUri(qrUri)
                ?: error("Invalid Kotatsu pairing QR code.")
            if (payload.isExpired()) {
                error("This pairing QR code has expired. Tap Regenerate on Windows.")
            }
            val client = clientForFingerprint(payload.fingerprint)
            val workingHost = payload.hosts.firstOrNull { host ->
                probeAndPairHost(client, host, payload.port, payload.fingerprint, payload.code).isSuccess
            }
            val selectedHost = workingHost ?: payload.primaryHost()
            val paired = probeAndPairHost(client, selectedHost, payload.port, payload.fingerprint, payload.code)
                .getOrThrow()
            db.upsertPairedPc(paired)
            paired
        }
    }

    suspend fun pairWithManualCode(
        hostInput: String,
        portInput: Int,
        pairingCode: String,
        knownFingerprint: String = ""
    ): Result<PairedPcEntity> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanCode = CompanionCrypto.normalizePairingCode(pairingCode)
            require(cleanCode.isNotBlank()) { "Enter the pairing code displayed on Windows." }

            var resolvedHost = hostInput.trim()
            var resolvedPort = portInput.coerceIn(1, 65535)
            var resolvedFp = knownFingerprint.trim().lowercase()

            if (resolvedHost.isBlank() || resolvedFp.isBlank()) {
                val discovered = discoverLanPcs()
                val match = if (resolvedHost.isNotBlank()) {
                    discovered.firstOrNull { it.host == resolvedHost && it.port == resolvedPort }
                        ?: discovered.firstOrNull { it.host == resolvedHost }
                } else {
                    discovered.firstOrNull { it.hasActiveCode } ?: discovered.firstOrNull()
                }
                if (match != null) {
                    if (resolvedHost.isBlank()) resolvedHost = match.host
                    resolvedPort = match.port
                    if (resolvedFp.isBlank()) resolvedFp = match.fingerprint.lowercase()
                }
            }

            require(resolvedHost.isNotBlank()) {
                "Could not auto-discover your Windows PC on Wi-Fi. Enter its IP address manually (e.g. 192.168.1.x)."
            }

            if (resolvedFp.isBlank()) {
                // Capture leaf TLS certificate fingerprint cleanly during first-time manual IP pairing
                resolvedFp = captureServerLeafFingerprint(resolvedHost, resolvedPort)
            }
            val client = clientForFingerprint(resolvedFp)
            val paired = probeAndPairHost(client, resolvedHost, resolvedPort, resolvedFp, cleanCode).getOrThrow()
            db.upsertPairedPc(paired)
            paired
        }
    }

    private fun captureServerLeafFingerprint(host: String, port: Int): String {
        var captured: X509Certificate? = null
        val tm = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                captured = chain?.firstOrNull()
            }
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val ssl = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf<TrustManager>(tm), SecureRandom())
        }
        val probeClient = OkHttpClient.Builder()
            .sslSocketFactory(ssl.socketFactory, tm)
            .hostnameVerifier { _, _ -> true }
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build()
        runCatching {
            probeClient.newCall(Request.Builder().url("https://$host:$port/api/v1/status").get().build()).execute().close()
        }
        val cert = captured ?: error("No Windows companion server reachable at https://$host:$port")
        return CompanionCrypto.certificateFingerprintSha256(cert)
    }

    private fun probeAndPairHost(
        client: OkHttpClient,
        host: String,
        port: Int,
        fingerprint: String,
        code: String
    ): Result<PairedPcEntity> = runCatching {
        val s = db.settings.value
        val reqBody = json.encodeToString(
            PairExchangeRequest(
                code = code,
                deviceId = s.deviceId,
                deviceName = s.deviceName,
                platform = "ANDROID",
                appVersion = "0.4.8"
            )
        )
        val req = Request.Builder()
            .url("https://$host:$port/api/v1/pair")
            .post(reqBody.toRequestBody(jsonMedia))
            .build()

        client.newCall(req).execute().use { resp ->
            val raw = resp.body.string()
            val parsed = runCatching { json.decodeFromString<PairExchangeResponse>(raw) }.getOrNull()
            if (!resp.isSuccessful || parsed?.accepted != true) {
                error(parsed?.errorMessage ?: "Pairing rejected (HTTP ${resp.code})")
            }
            val now = System.currentTimeMillis()
            PairedPcEntity(
                pcId = "pc_${fingerprint.take(16)}",
                pcName = parsed.pcName.ifBlank { "Windows PC" },
                primaryHost = host,
                hosts = listOf(host).distinct(),
                port = port,
                certFingerprint = fingerprint,
                clientDeviceId = parsed.deviceId.ifBlank { s.deviceId },
                bearerToken = parsed.deviceToken,
                pairedAt = now,
                lastSeenAt = now,
                isActive = true
            )
        }
    }

    fun resolveBaseUrl(pc: PairedPcEntity): Pair<String, OkHttpClient> {
        val client = clientForFingerprint(pc.certFingerprint)
        val candidates = (listOf(pc.primaryHost) + pc.hosts).distinct().filter { it.isNotBlank() }
        for (h in candidates) {
            val base = "https://$h:${pc.port}"
            val req = Request.Builder()
                .url("$base/api/v1/status")
                .header("Authorization", "Bearer ${pc.bearerToken}")
                .get()
                .build()
            val reachable = runCatching {
                client.newCall(req).execute().use { it.code != 0 }
            }.getOrDefault(false)
            if (reachable) {
                if (h != pc.primaryHost) {
                    db.upsertPairedPc(pc.copy(primaryHost = h, lastSeenAt = System.currentTimeMillis()))
                }
                return base to client
            }
        }
        return "https://${pc.primaryHost}:${pc.port}" to client
    }

    suspend fun fetchStatus(pc: PairedPcEntity): Result<CompanionServerStatusDto> = withContext(Dispatchers.IO) {
        runCatching {
            val (base, client) = resolveBaseUrl(pc)
            val req = Request.Builder()
                .url("$base/api/v1/status")
                .header("Authorization", "Bearer ${pc.bearerToken}")
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                if (resp.code == 401) error("Device token revoked or expired. Pair this phone again.")
                if (!resp.isSuccessful) error("PC unreachable (HTTP ${resp.code})")
                val dto = json.decodeFromString<CompanionServerStatusDto>(resp.body.string())
                db.upsertPairedPc(pc.copy(pcName = dto.pcName, lastSeenAt = System.currentTimeMillis()))
                dto
            }
        }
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
                if (!resp.isSuccessful) error("Failed fetching PC library (HTTP ${resp.code})")
                json.decodeFromString<List<CompanionCatalogMangaDto>>(resp.body.string())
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
                if (!resp.isSuccessful) error("Failed polling transfers (HTTP ${resp.code})")
                json.decodeFromString<List<OutgoingTransferItemDto>>(resp.body.string())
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
                    if (!resp.isSuccessful) error("Failed preparing chapter on PC (HTTP ${resp.code})")
                    json.decodeFromString<CbzTransferManifest>(resp.body.string())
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
                if (resp.code == 401) error("Unauthorized — this device was disconnected from PC.")
                if (!resp.isSuccessful) error("Sync failed (HTTP ${resp.code})")
                val syncResp = json.decodeFromString<CompanionSyncResponse>(resp.body.string())
                db.applyMergedSyncResults(
                    mergedRecords = syncResp.mergedRecords,
                    remoteBookmarks = syncResp.bookmarks,
                    remoteConflicts = syncResp.conflicts
                )
                db.upsertPairedPc(pc.copy(lastSeenAt = System.currentTimeMillis()))
                syncResp
            }
        }
    }

    /**
     * Imports a user-selected CBZ via Android Storage Access Framework into app library storage via streaming I/O.
     */
    suspend fun importLocalCbzFromUri(uri: Uri): Result<Pair<AndroidMangaEntity, AndroidChapterEntity>> =
        withContext(Dispatchers.IO) {
            runCatching {
                val cr = context.contentResolver
                val displayName = cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst()) c.getString(0) else null
                } ?: "Imported_${System.currentTimeMillis()}.cbz"

                val tmpDir = File(db.appFilesDir, "tmp_import").apply { mkdirs() }
                val tmpCbz = File(tmpDir, "import_${System.currentTimeMillis()}.cbz")
                try {
                    cr.openInputStream(uri)?.use { input ->
                        BufferedOutputStream(FileOutputStream(tmpCbz), 64 * 1024).use { out ->
                            input.copyTo(out, 64 * 1024)
                        }
                    } ?: error("Cannot read selected file.")

                    val sha = CompanionCbzArchive.computeFileSha256(tmpCbz)
                    val (meta, pageCount) = CompanionCbzArchive.inspectCbzMetadata(tmpCbz)
                    require(pageCount > 0) { "No valid manga page images found inside $displayName" }

                    val title = meta?.manga?.title?.takeIf { it.isNotBlank() }
                        ?: displayName.substringBeforeLast('.')
                    val mangaId = meta?.manga?.mangaId?.takeIf { it != 0L }
                        ?: -(abs((title.lowercase() + "|" + sha.take(12)).hashCode().toLong()) + 50_000L)
                    val chId = meta?.chapter?.chapterId?.takeIf { it != 0L }
                        ?: (mangaId * 10L - 1L)
                    val chNumber = meta?.chapter?.number ?: 1f
                    val chTitle = meta?.chapter?.title?.takeIf { it.isNotBlank() } ?: displayName.substringBeforeLast('.')

                    val mangaDir = File(db.appFilesDir, "library_cbz/$mangaId").apply { mkdirs() }
                    val destCbz = File(mangaDir, "$chId.cbz")
                    tmpCbz.copyTo(destCbz, overwrite = true)
                    val coverOut = File(mangaDir, "cover.jpg")
                    val coverResolved = CompanionCbzArchive.extractCoverIfPresent(destCbz, coverOut)

                    val sourceName = meta?.manga?.sourceName ?: "LOCAL_CBZ"
                    val seriesKey = CompanionSyncMerger.buildSeriesKey(mangaId, title, sourceName, sha)
                    val syncKey = CompanionSyncMerger.buildChapterSyncKey(mangaId, sourceName, chId, chNumber, chTitle, sha)

                    val manga = AndroidMangaEntity(
                        mangaId = mangaId,
                        seriesKey = seriesKey,
                        title = title,
                        altTitles = meta?.manga?.altTitles.orEmpty(),
                        authors = meta?.manga?.authors.orEmpty(),
                        sourceName = sourceName,
                        url = meta?.manga?.url.orEmpty(),
                        publicUrl = meta?.manga?.publicUrl.orEmpty(),
                        coverPath = coverResolved?.absolutePath
                    )
                    val chapter = AndroidChapterEntity(
                        chapterId = chId,
                        mangaId = mangaId,
                        syncKey = syncKey,
                        title = chTitle,
                        number = chNumber,
                        volume = meta?.chapter?.volume ?: 0,
                        branch = meta?.chapter?.branch,
                        pageCount = pageCount,
                        cbzPath = destCbz.absolutePath,
                        archiveSha256 = sha,
                        fileSizeBytes = destCbz.length()
                    )
                    db.upsertMangaAndChapter(manga, chapter)
                    manga to chapter
                } finally {
                    tmpCbz.delete()
                }
            }
        }
}
