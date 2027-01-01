package com.margacis2.kotatsu.companion.core

import kotlinx.serialization.Serializable
import java.net.URLDecoder
import java.net.URLEncoder

const val COMPANION_PROTOCOL_VERSION = 1
const val DEFAULT_COMPANION_HTTPS_PORT = 8443
const val DEFAULT_DISCOVERY_UDP_PORT = 8766
const val DEFAULT_CHUNK_SIZE_BYTES = 256 * 1024

sealed interface QrPayloadValidation {
    data class Valid(val payload: CompanionPairingPayload) : QrPayloadValidation
    data class Invalid(val reason: String) : QrPayloadValidation
}

@Serializable
data class CompanionPairingPayload(
    val version: Int = COMPANION_PROTOCOL_VERSION,
    val hosts: List<String> = emptyList(),
    val port: Int = DEFAULT_COMPANION_HTTPS_PORT,
    val fingerprint: String = "",
    val code: String = "",
    val expiresAt: Long = 0L,
    val pcName: String = "Kotatsu-Redo (Fork)"
) {
    fun primaryHost(): String = hosts.firstOrNull().orEmpty()

    fun isExpired(nowMs: Long = System.currentTimeMillis()): Boolean =
        expiresAt > 0L && nowMs > expiresAt

    fun toQrUri(): String {
        val encHosts = URLEncoder.encode(hosts.joinToString(","), "UTF-8")
        val encName = URLEncoder.encode(pcName, "UTF-8")
        val encCode = URLEncoder.encode(code, "UTF-8")
        return "kotatsu-pair://v$version?h=$encHosts&p=$port&fp=$fingerprint&c=$encCode&e=$expiresAt&n=$encName"
    }

    companion object {
        fun parseQrWithDiagnostics(
            raw: String,
            nowMs: Long = System.currentTimeMillis()
        ): QrPayloadValidation {
            val trimmed = raw.trim()
            if (!trimmed.startsWith("kotatsu-pair://", ignoreCase = true)) {
                return QrPayloadValidation.Invalid("Invalid QR format (expected a kotatsu-pair:// pairing code).")
            }
            val afterScheme = trimmed.substringAfter("://")
            val versionSegment = afterScheme.substringBefore('?').trim()
            val versionNum = versionSegment.removePrefix("v").removePrefix("V").toIntOrNull()
            if (versionNum == null) {
                return QrPayloadValidation.Invalid("Unsupported QR format (missing protocol version).")
            }
            if (versionNum != COMPANION_PROTOCOL_VERSION) {
                return QrPayloadValidation.Invalid("Unsupported pairing protocol v$versionNum (expected v$COMPANION_PROTOCOL_VERSION).")
            }
            val queryIdx = trimmed.indexOf('?')
            if (queryIdx < 0) {
                return QrPayloadValidation.Invalid("Invalid pairing QR payload (missing query parameters).")
            }
            val query = trimmed.substring(queryIdx + 1)
            val params = LinkedHashMap<String, String>()
            query.split('&').forEach { pair ->
                val eq = pair.indexOf('=')
                if (eq > 0) {
                    val k = pair.substring(0, eq)
                    val v = runCatching { URLDecoder.decode(pair.substring(eq + 1), "UTF-8") }.getOrDefault("")
                    params[k] = v
                }
            }
            val hosts = params["h"].orEmpty()
                .split(',')
                .map { it.trim() }
                .filter { it.isNotBlank() }
            if (hosts.isEmpty()) {
                return QrPayloadValidation.Invalid("Pairing QR code contains no PC IP address.")
            }
            val port = params["p"]?.toIntOrNull()?.takeIf { it in 1..65535 }
                ?: return QrPayloadValidation.Invalid("Pairing QR code has an invalid port.")
            val fp = params["fp"].orEmpty().trim().lowercase().replace(":", "")
            val validHexFp = fp.length >= 32 && fp.all { it in '0'..'9' || it in 'a'..'f' }
            if (!validHexFp) {
                return QrPayloadValidation.Invalid("Invalid certificate SHA-256 fingerprint in QR code.")
            }
            val code = params["c"].orEmpty().trim()
            if (code.isBlank()) {
                return QrPayloadValidation.Invalid("Pairing QR code is missing the pairing code.")
            }
            val exp = params["e"]?.toLongOrNull() ?: 0L
            val name = params["n"].orEmpty().ifBlank { "Windows PC" }
            val payload = CompanionPairingPayload(
                version = versionNum,
                hosts = hosts,
                port = port,
                fingerprint = fp,
                code = code,
                expiresAt = exp,
                pcName = name
            )
            if (payload.isExpired(nowMs)) {
                return QrPayloadValidation.Invalid("Pairing code expired. Regenerate the QR code on Windows.")
            }
            return QrPayloadValidation.Valid(payload)
        }

        fun fromQrUri(raw: String): CompanionPairingPayload? {
            val trimmed = raw.trim()
            if (!trimmed.startsWith("kotatsu-pair://", ignoreCase = true)) return null
            val queryIdx = trimmed.indexOf('?')
            if (queryIdx < 0) return null
            val query = trimmed.substring(queryIdx + 1)
            val params = LinkedHashMap<String, String>()
            query.split('&').forEach { pair ->
                val eq = pair.indexOf('=')
                if (eq > 0) {
                    val k = pair.substring(0, eq)
                    val v = runCatching { URLDecoder.decode(pair.substring(eq + 1), "UTF-8") }.getOrDefault("")
                    params[k] = v
                }
            }
            val hosts = params["h"].orEmpty()
                .split(',')
                .map { it.trim() }
                .filter { it.isNotBlank() }
            val port = params["p"]?.toIntOrNull() ?: return null
            val fp = params["fp"].orEmpty().trim().lowercase()
            val code = params["c"].orEmpty().trim()
            val exp = params["e"]?.toLongOrNull() ?: 0L
            val name = params["n"].orEmpty().ifBlank { "Windows PC" }
            if (hosts.isEmpty() || fp.length < 32 || !fp.all { it in '0'..'9' || it in 'a'..'f' } || code.isBlank()) return null
            return CompanionPairingPayload(
                version = 1,
                hosts = hosts,
                port = port,
                fingerprint = fp,
                code = code,
                expiresAt = exp,
                pcName = name
            )
        }
    }
}

@Serializable
data class CompanionDiscoveryBeacon(
    val app: String = "kotatsu-companion",
    val version: Int = COMPANION_PROTOCOL_VERSION,
    val pcName: String,
    val host: String,
    val port: Int,
    val fingerprint: String,
    val hasActiveCode: Boolean = true
)

@Serializable
data class PairChallengeResponse(
    val challengeId: String,
    val nonce: String,
    val serverEphemeralPubKey: String,
    val certSha256: String
)

@Serializable
data class PairExchangeRequest(
    val code: String = "",
    val deviceId: String,
    val deviceName: String,
    val platform: String = "ANDROID",
    val appVersion: String = "1.0.3",
    val challengeId: String = "",
    val clientEphemeralPubKey: String = "",
    val pairingProofHmac: String = ""
)

@Serializable
data class PairExchangeResponse(
    val protocolVersion: Int = COMPANION_PROTOCOL_VERSION,
    val accepted: Boolean,
    val deviceId: String = "",
    val deviceToken: String = "",
    val encryptedDeviceToken: String = "",
    val pcName: String = "",
    val serverCertSha256: String = "",
    val errorMessage: String? = null,
    val translationServerRunning: Boolean = false,
    val translationServerPort: Int = 8780,
    val translationServerToken: String = "",
    val pcAiColorizeReady: Boolean = false,
    val pcAiTranslateReady: Boolean = false
)

@Serializable
data class PairedDeviceInfo(
    val deviceId: String,
    val deviceName: String,
    val platform: String = "ANDROID",
    val pairedAt: Long = System.currentTimeMillis(),
    val lastSeenAt: Long = System.currentTimeMillis(),
    val lastAddress: String? = null,
    val isRevoked: Boolean = false
)

@Serializable
data class CompanionThemeDto(
    val themeMode: String = "DARK",
    val accentColorHex: Long = 0xFF0078D4,
    val primaryColorHex: Long = 0xFF82B1FF,
    val secondaryColorHex: Long = 0xFF80CBC4,
    val backgroundColorHex: Long = 0xFF14161A,
    val surfaceColorHex: Long = 0xFF191C22,
    val cardColorHex: Long = 0xFF1F232B,
    val visualStyle: String = "MATERIAL",
    val isSystemDark: Boolean = true,
    val updatedAt: Long = System.currentTimeMillis()
)

@Serializable
data class CompanionServerStatusDto(
    val protocolVersion: Int = COMPANION_PROTOCOL_VERSION,
    val pcName: String,
    val serverTime: Long = System.currentTimeMillis(),
    val certSha256: String,
    val favoritesCount: Int = 0,
    val historyCount: Int = 0,
    val downloadedMangaCount: Int = 0,
    val pendingOutgoingCount: Int = 0,
    val theme: CompanionThemeDto? = null,
    val translationServerRunning: Boolean = false,
    val translationServerPort: Int = 8780,
    val translationServerToken: String = "",
    val translationServerLanIps: List<String> = emptyList(),
    val pcAiColorizeReady: Boolean = false,
    val pcAiTranslateReady: Boolean = false
)

@Serializable
data class PcAiCapabilitiesDto(
    val pcName: String = "Windows PC",
    val colorizationReady: Boolean = false,
    val installedColorModels: List<String> = emptyList(),
    val activeColorModelId: String = "",
    val translationReady: Boolean = false,
    val hardwareSummary: String = "PC CPU / DirectML",
    val translationServerRunning: Boolean = false,
    val translationServerPort: Int = 8780,
    val translationServerToken: String = "",
    val lanIps: List<String> = emptyList(),
    val cpuName: String = "",
    val cpuCores: Int = 0,
    val cpuLoadPercent: Int = 0,
    val totalRamMb: Long = 0L,
    val usedRamMb: Long = 0L,
    val jvmUsedMb: Long = 0L,
    val jvmMaxMb: Long = 0L,
    val gpuName: String = "",
    val gpuVramMb: Long = 0L,
    val gpuUsedVramMb: Long = -1L,
    val gpuLoadPercent: Int = -1,
    val directMlAvailable: Boolean = false,
    val installedTranslationModels: List<String> = emptyList(),
    val activeTranslationModels: List<String> = emptyList(),
    val installedPanelModels: List<String> = emptyList(),
    val activePanelModelId: String = "",
    val installedEnhancementModels: List<String> = emptyList(),
    val activeEnhancementModelId: String = "",
    val pcModelDetails: List<PcModelEntryDto> = emptyList(),
    val capabilityProfile: String = "BALANCED",
    val availableRamMb: Long = 0L,
    val availableStorageMb: Long = 0L,
    val detectedBackends: List<String> = emptyList(),
    val cudaAvailable: Boolean = false
)

@Serializable
data class PcModelEntryDto(
    val id: String,
    val name: String,
    val category: String, // COLOR, PANEL, TRANSLATE, ENHANCE
    val stage: String = "",
    val sizeMb: Int = 0,
    val isActive: Boolean = false
)

@Serializable
data class PcModelToggleRequest(
    val category: String,
    val modelId: String,
    val active: Boolean
)

@Serializable
data class PcModelToggleResponse(
    val success: Boolean,
    val category: String = "",
    val modelId: String = "",
    val active: Boolean = false,
    val message: String = ""
)

@Serializable
data class PcColorizePageRequest(
    val mangaId: Long = 0L,
    val chapterId: Long = 0L,
    val pageIndex: Int = 0,
    val pageSha256: String = "",
    val modelId: String = "",
    val presetName: String = "AUTO",
    val styleName: String = "NATURAL_ANIME",
    val longSideResolution: Int = 512,
    val preserveLineArt: Boolean = true,
    val descreenBeforeColorize: Boolean = false,
    val sourceVariant: String = "ORIGINAL",
    val imageWidth: Int = 0,
    val imageHeight: Int = 0,
    val imageBase64: String,
    val jobId: String = ""
)

@Serializable
data class PcRemoteAiJobStatusDto(
    val jobId: String,
    val kind: String, // COLORIZE or TRANSLATE
    val state: String, // QUEUED, RUNNING, COMPLETED, CANCELLED, FAILED
    val stage: String = "",
    val modelId: String = "",
    val executionProvider: String = "",
    val deviceName: String = "",
    val progress: Float = 0f,
    val errorMessage: String? = null,
    val updatedAt: Long = System.currentTimeMillis()
)

@Serializable
data class PcColorizePageResponse(
    val success: Boolean,
    val modelUsed: String = "",
    val executionProvider: String = "",
    val processingMs: Long = 0L,
    val imageWidth: Int = 0,
    val imageHeight: Int = 0,
    val colorizedImageBase64: String = "",
    val errorMessage: String? = null
)

@Serializable
data class CompanionCatalogChapterDto(
    val chapterId: Long,
    val title: String,
    val number: Float = 0f,
    val volume: Int = 0,
    val branch: String? = null,
    val archiveSha256: String = "",
    val sizeBytes: Long = 0L,
    val pageCount: Int = 0,
    val isCbzFile: Boolean = false,
    val hasColorizedPages: Boolean = false
)

@Serializable
data class CompanionCatalogMangaDto(
    val mangaId: Long,
    val title: String,
    val altTitles: List<String> = emptyList(),
    val authors: List<String> = emptyList(),
    val sourceName: String,
    val url: String = "",
    val publicUrl: String = "",
    val stateName: String? = null,
    val coverAvailable: Boolean = false,
    val totalChaptersDownloaded: Int = 0,
    val totalSizeBytes: Long = 0L,
    val chapters: List<CompanionCatalogChapterDto> = emptyList()
)

@Serializable
data class CompanionMangaMetaDto(
    val mangaId: Long,
    val title: String,
    val altTitles: List<String> = emptyList(),
    val authors: List<String> = emptyList(),
    val sourceName: String = "LOCAL_CBZ",
    val url: String = "",
    val publicUrl: String = "",
    val stateName: String? = null,
    val isNsfw: Boolean = false,
    val coverEntryName: String = ""
)

@Serializable
data class CompanionChapterMetaDto(
    val chapterId: Long,
    val title: String,
    val number: Float = 0f,
    val volume: Int = 0,
    val branch: String? = null,
    val pageCount: Int = 0,
    val sourceName: String = "LOCAL_CBZ"
)

@Serializable
data class CbzPackageMeta(
    val version: Int = COMPANION_PROTOCOL_VERSION,
    val manga: CompanionMangaMetaDto,
    val chapter: CompanionChapterMetaDto,
    val readingDirection: String = "LTR",
    val lastPageIndex: Int = 0,
    val exportedAt: Long = System.currentTimeMillis(),
    val hasColorizedPages: Boolean = false,
    val defaultShowColorized: Boolean = false,
    val colorizedModelName: String = "",
    val colorizedPresetName: String = "",
    val colorizedStyleName: String = ""
)

@Serializable
data class CbzTransferManifest(
    val protocolVersion: Int = COMPANION_PROTOCOL_VERSION,
    val transferId: String,
    val fileName: String,
    val fileSizeBytes: Long,
    val sha256: String,
    val chunkSizeBytes: Int = DEFAULT_CHUNK_SIZE_BYTES,
    val totalChunks: Int,
    val mangaMeta: CompanionMangaMetaDto,
    val chapterMeta: CompanionChapterMetaDto
)

@Serializable
data class CompanionPrepareRequest(
    val mangaId: Long,
    val chapterId: Long
)

@Serializable
data class OutgoingTransferItemDto(
    val transferId: String,
    val targetDeviceId: String,
    val manifest: CbzTransferManifest,
    val duplicatePolicy: String = "ASK", // ASK, REPLACE, SKIP
    val createdAt: Long = System.currentTimeMillis()
)

@Serializable
data class TransferStatusReportDto(
    val transferId: String,
    val state: String, // QUEUED, TRANSFERRING, PAUSED, COMPLETED, FAILED, CANCELLED, SKIPPED_DUPLICATE
    val bytesTransferred: Long = 0L,
    val totalBytes: Long = 0L,
    val speedBytesPerSec: Long = 0L,
    val message: String? = null
)

@Serializable
data class UploadInitRequest(
    val transferId: String,
    val fileName: String,
    val fileSizeBytes: Long,
    val sha256: String,
    val chunkSizeBytes: Int = DEFAULT_CHUNK_SIZE_BYTES,
    val totalChunks: Int,
    val duplicatePolicy: String = "ASK", // ASK, REPLACE, SKIP
    val mangaMeta: CompanionMangaMetaDto,
    val chapterMeta: CompanionChapterMetaDto
)

@Serializable
data class UploadInitResponse(
    val uploadId: String,
    val status: String, // READY, DUPLICATE_EXISTS, SKIPPED, INSUFFICIENT_STORAGE
    val existingFileSha256: String? = null,
    val receivedChunkIndices: List<Int> = emptyList(),
    val freeStorageBytes: Long = 0L,
    val message: String? = null
)

@Serializable
data class UploadCommitResponse(
    val success: Boolean,
    val mangaId: Long = 0L,
    val chapterId: Long = 0L,
    val sha256Verified: Boolean = false,
    val importedAsDuplicateReplaced: Boolean = false,
    val message: String? = null
)

@Serializable
data class CompanionBookmarkDto(
    val id: String,
    val syncKey: String,
    val mangaId: Long,
    val mangaTitle: String,
    val sourceName: String,
    val chapterId: Long,
    val chapterTitle: String,
    val chapterNumber: Float = 0f,
    val pageIndex: Int = 0,
    val note: String = "",
    val createdAt: Long = System.currentTimeMillis()
)

@Serializable
data class CompanionProgressRecord(
    val version: Int = COMPANION_PROTOCOL_VERSION,
    val syncKey: String,
    val seriesKey: String,
    val archiveSha256: String = "",
    val mangaId: Long,
    val mangaTitle: String,
    val sourceName: String,
    val mangaUrl: String = "",
    val publicUrl: String = "",
    val coverUrl: String? = null,
    val authors: List<String> = emptyList(),
    val chapterId: Long,
    val chapterNumber: Float = 0f,
    val chapterTitle: String = "",
    val pageIndex: Int = 0,
    val totalPages: Int = 0,
    val readingDirection: String = "LTR",
    val isCompleted: Boolean = false,
    val updatedAt: Long = System.currentTimeMillis(),
    val deviceId: String = "",
    val deviceName: String = "",
    val readChapterKeys: Set<String> = emptySet(),
    val isDeleted: Boolean = false
)

@Serializable
data class SyncConflictRecord(
    val conflictId: String,
    val seriesKey: String,
    val mangaTitle: String,
    val localRecord: CompanionProgressRecord,
    val remoteRecord: CompanionProgressRecord,
    val winnerSide: String, // "LOCAL" or "REMOTE"
    val detectedAt: Long = System.currentTimeMillis(),
    val resolved: Boolean = false
)

@Serializable
data class CompanionSyncRequest(
    val protocolVersion: Int = COMPANION_PROTOCOL_VERSION,
    val deviceId: String,
    val deviceName: String,
    val exportedAt: Long = System.currentTimeMillis(),
    val records: List<CompanionProgressRecord> = emptyList(),
    val bookmarks: List<CompanionBookmarkDto> = emptyList()
)

@Serializable
data class CompanionSyncResponse(
    val protocolVersion: Int = COMPANION_PROTOCOL_VERSION,
    val serverTime: Long = System.currentTimeMillis(),
    val mergedRecords: List<CompanionProgressRecord> = emptyList(),
    val bookmarks: List<CompanionBookmarkDto> = emptyList(),
    val conflicts: List<SyncConflictRecord> = emptyList()
)

@Serializable
data class CompanionEncryptedBundleDto(
    val version: Int = COMPANION_PROTOCOL_VERSION,
    val senderDeviceId: String = "",
    val senderDeviceName: String = "",
    val accountEmail: String = "",
    val syncServerUrl: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    val encryptedPayloadBase64: String = ""
)

@Serializable
data class CompanionEncryptedPullResponse(
    val available: Boolean = false,
    val bundle: CompanionEncryptedBundleDto? = null
)
