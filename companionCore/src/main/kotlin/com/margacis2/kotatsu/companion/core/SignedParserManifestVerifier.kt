package com.margacis2.kotatsu.companion.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.File
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PublicKey
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

@Serializable
data class VerifiedParserDexEntry(
    val name: String,
    val size: Long,
    val sha256: String
)

@Serializable
data class VerifiedParserManifest(
    val format: Int,
    val api: Int,
    val version: Long,
    val revision: String,
    val minSdk: Int,
    val file: String,
    val size: Long,
    val sha256: String,
    val dex: List<VerifiedParserDexEntry>
)

@Serializable
data class ParserUpdateStateRecord(
    val bundledRevision: String,
    val activeRevision: String,
    val previousGoodRevision: String = "",
    val lastKnownGoodManifestVersion: Long = 0L,
    val lastCheckedAtMs: Long = 0L,
    val rolledBackFromRevision: String = "",
    val lastError: String = ""
)

/**
 * Verifies upstream `kotatsu-parsers-redo` `parsers-v2.json` signed envelopes using
 * `SHA256withECDSA` against the official trusted EC public key before trusting any
 * archive checksum, API version, or revision metadata, and manages rollback state.
 */
object SignedParserManifestVerifier {
    const val BUNDLED_PARSER_REVISION = "df7873874d"
    const val SUPPORTED_PARSERS_API = 2
    const val MAX_MANIFEST_ENVELOPE_BYTES = 64 * 1024
    const val MAX_BUNDLE_BYTES = 64L * 1024L * 1024L

    /** Official Kotatsu-Redo / kotatsu-parsers-redo ECDSA P-256 public key (X.509 DER Base64). */
    const val UPSTREAM_PARSERS_PUBLIC_KEY_BASE64 =
        "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEA4WroqfxGfT+ObvS1ZrFVeTv3fV5kpS6j2CofE+USn0HsGaHAe0t70RdjBlNhOEDCyF8c/49w4S2IXQYpU5paA=="

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val fileRegex = Regex("[A-Za-z0-9._-]{1,120}\\.zip")
    private val dexRegex = Regex("classes[0-9]{0,2}\\.dex")
    private val sha256Regex = Regex("[0-9a-f]{64}")
    private val revRegex = Regex("[A-Za-z0-9._-]{1,64}")

    fun decodePublicKey(base64X509: String = UPSTREAM_PARSERS_PUBLIC_KEY_BASE64): PublicKey {
        val der = Base64.getDecoder().decode(base64X509.trim())
        return KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(der))
    }

    fun verifyAndParse(
        envelopeBytes: ByteArray,
        trustedKeyBase64: String = UPSTREAM_PARSERS_PUBLIC_KEY_BASE64,
        androidSdkInt: Int? = null
    ): Result<VerifiedParserManifest> = runCatching {
        require(envelopeBytes.isNotEmpty() && envelopeBytes.size <= MAX_MANIFEST_ENVELOPE_BYTES) {
            "Parser manifest envelope exceeds allowed size bounds."
        }
        val root = json.parseToJsonElement(String(envelopeBytes, Charsets.UTF_8)).jsonObject
        val payloadB64 = root["payload"]?.jsonPrimitive?.content ?: error("Manifest missing payload")
        val sigB64 = root["signature"]?.jsonPrimitive?.content ?: error("Manifest missing signature")
        val payloadBytes = Base64.getDecoder().decode(payloadB64.trim())
        val sigBytes = Base64.getDecoder().decode(sigB64.trim())

        val pubKey = decodePublicKey(trustedKeyBase64)
        val ok = Signature.getInstance("SHA256withECDSA").run {
            initVerify(pubKey)
            update(payloadBytes)
            verify(sigBytes)
        }
        if (!ok) throw SecurityException("Parser manifest ECDSA signature verification failed.")

        val obj = json.parseToJsonElement(String(payloadBytes, Charsets.UTF_8)).jsonObject
        val format = obj["format"]?.jsonPrimitive?.intOrNull ?: error("Missing format")
        require(format == 1) { "Unsupported parser manifest format: $format" }
        val api = obj["api"]?.jsonPrimitive?.intOrNull ?: error("Missing api")
        require(api == SUPPORTED_PARSERS_API) { "Incompatible parser API version $api (expected $SUPPORTED_PARSERS_API)" }
        val version = obj["version"]?.jsonPrimitive?.longOrNull ?: error("Missing version")
        val revision = obj["revision"]?.jsonPrimitive?.content.orEmpty()
        require(revRegex.matches(revision)) { "Invalid revision format in signed manifest" }
        val minSdk = obj["minSdk"]?.jsonPrimitive?.intOrNull ?: 21
        if (androidSdkInt != null && minSdk > androidSdkInt) {
            error("Parser bundle requires Android SDK $minSdk (device has $androidSdkInt)")
        }
        val file = obj["file"]?.jsonPrimitive?.content.orEmpty()
        require(fileRegex.matches(file)) { "Unsafe parser bundle filename: $file" }
        val size = obj["size"]?.jsonPrimitive?.longOrNull ?: error("Missing size")
        require(size in 1L..MAX_BUNDLE_BYTES) { "Invalid bundle size: $size" }
        val sha256 = obj["sha256"]?.jsonPrimitive?.content?.lowercase().orEmpty()
        require(sha256Regex.matches(sha256)) { "Invalid bundle SHA-256" }

        val dexArr = obj["dex"]?.jsonArray ?: error("Missing dex list")
        require(dexArr.size in 1..16) { "Unexpected dex entry count: ${dexArr.size}" }
        val dex = dexArr.map { el ->
            val dObj = el.jsonObject
            val dName = dObj["name"]?.jsonPrimitive?.content.orEmpty()
            val dSize = dObj["size"]?.jsonPrimitive?.longOrNull ?: 0L
            val dSha = dObj["sha256"]?.jsonPrimitive?.content?.lowercase().orEmpty()
            require(dexRegex.matches(dName)) { "Invalid dex name: $dName" }
            require(dSize in 1L..MAX_BUNDLE_BYTES) { "Invalid dex size for $dName" }
            require(sha256Regex.matches(dSha)) { "Invalid dex SHA-256 for $dName" }
            VerifiedParserDexEntry(dName, dSize, dSha)
        }
        require(dex.distinctBy { it.name }.size == dex.size) { "Duplicate dex entry names" }

        VerifiedParserManifest(
            format = format,
            api = api,
            version = version,
            revision = revision,
            minSdk = minSdk,
            file = file,
            size = size,
            sha256 = sha256,
            dex = dex
        )
    }

    fun verifyFileSha256(file: File, expectedSha256Hex: String): Boolean {
        if (!file.exists() || !file.isFile) return false
        val actual = MessageDigest.getInstance("SHA-256").run {
            file.inputStream().buffered().use { input ->
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    update(buf, 0, n)
                }
            }
            digest().joinToString("") { "%02x".format(it) }
        }
        return actual.equals(expectedSha256Hex.trim(), ignoreCase = true)
    }

    fun loadState(stateFile: File): ParserUpdateStateRecord {
        if (!stateFile.exists()) {
            return ParserUpdateStateRecord(
                bundledRevision = BUNDLED_PARSER_REVISION,
                activeRevision = BUNDLED_PARSER_REVISION
            )
        }
        return runCatching {
            json.decodeFromString<ParserUpdateStateRecord>(stateFile.readText(Charsets.UTF_8))
        }.getOrElse {
            ParserUpdateStateRecord(
                bundledRevision = BUNDLED_PARSER_REVISION,
                activeRevision = BUNDLED_PARSER_REVISION
            )
        }
    }

    fun saveState(stateFile: File, state: ParserUpdateStateRecord) {
        stateFile.parentFile?.mkdirs()
        val tmp = File(stateFile.parentFile, "${stateFile.name}.tmp")
        tmp.writeText(json.encodeToString(state), Charsets.UTF_8)
        if (stateFile.exists()) stateFile.delete()
        if (!tmp.renameTo(stateFile)) {
            tmp.copyTo(stateFile, overwrite = true)
            tmp.delete()
        }
    }

    fun rollbackOnFailure(stateFile: File, reason: String): ParserUpdateStateRecord {
        val current = loadState(stateFile)
        val fallback = current.previousGoodRevision.ifBlank { current.bundledRevision }
        val next = current.copy(
            activeRevision = fallback,
            rolledBackFromRevision = current.activeRevision,
            lastError = reason.take(240)
        )
        saveState(stateFile, next)
        return next
    }
}
