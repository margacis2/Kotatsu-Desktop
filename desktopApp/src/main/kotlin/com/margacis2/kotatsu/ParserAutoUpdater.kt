package com.margacis2.kotatsu

import com.margacis2.kotatsu.companion.core.ParserUpdateStateRecord
import com.margacis2.kotatsu.companion.core.SignedParserManifestVerifier
import com.margacis2.kotatsu.companion.core.VerifiedParserManifest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

data class ParserUpdateResult(
    val latestVersion: String,
    val updated: Boolean,
    val message: String,
    val manifestVerified: Boolean = false,
    val revision: String = SignedParserManifestVerifier.BUNDLED_PARSER_REVISION,
    val updateState: ParserUpdateStateRecord? = null
)

object ParserAutoUpdater {
    private const val UPSTREAM_MANIFEST_URL =
        "https://github.com/Kotatsu-Redo/kotatsu-parsers-redo/releases/download/parsers-bundle/parsers-v2.json"

    private val client = NetworkConfig.sharedBaseClient.newBuilder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    fun getParsersDir(): File =
        File(System.getProperty("user.home"), ".kotatsu-desktop.fork/parsers").apply { mkdirs() }

    private fun stateFile(): File = File(getParsersDir(), "parsers_state.json")

    fun currentState(): ParserUpdateStateRecord = SignedParserManifestVerifier.loadState(stateFile())

    fun rollbackLastParserUpdate(reason: String = "Manual rollback requested"): ParserUpdateStateRecord =
        SignedParserManifestVerifier.rollbackOnFailure(stateFile(), reason)

    /**
     * Verifies upstream's signed `parsers-v2.json` ECDSA manifest and also checks for a new
     * desktop application build shipping the updated `kotatsu-parsers-redo` artifact.
     * Enforces SHA256withECDSA verification before trusting any upstream parser revision.
     */
    suspend fun checkAndDownloadParserUpdate(currentVersion: String): Result<ParserUpdateResult> =
        withContext(Dispatchers.IO) {
            runCatching {
                cleanupLegacyBundles()
                val sf = stateFile()
                val prevState = SignedParserManifestVerifier.loadState(sf)
                var verifiedManifest: VerifiedParserManifest? = null
                var manifestErr: String? = null

                runCatching {
                    val req = Request.Builder()
                        .url(UPSTREAM_MANIFEST_URL)
                        .header("User-Agent", "Kotatsu-Redo-Fork/${FeedbackHelper.APP_VERSION}")
                        .get()
                        .build()
                    client.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) error("Manifest HTTP ${resp.code}")
                        val bodyBytes = resp.body.bytes()
                        verifiedManifest = SignedParserManifestVerifier.verifyAndParse(bodyBytes).getOrThrow()
                    }
                }.onFailure { err ->
                    manifestErr = err.message ?: err.javaClass.simpleName
                }

                val m = verifiedManifest
                val bundledRev = SignedParserManifestVerifier.BUNDLED_PARSER_REVISION
                val updatedState = if (m != null) {
                    val nextState = prevState.copy(
                        bundledRevision = bundledRev,
                        previousGoodRevision = prevState.activeRevision,
                        lastKnownGoodManifestVersion = m.version,
                        lastCheckedAtMs = System.currentTimeMillis(),
                        lastError = ""
                    )
                    SignedParserManifestVerifier.saveState(sf, nextState)
                    nextState
                } else {
                    val errState = prevState.copy(
                        bundledRevision = bundledRev,
                        lastCheckedAtMs = System.currentTimeMillis(),
                        lastError = manifestErr ?: "Manifest check skipped"
                    )
                    SignedParserManifestVerifier.saveState(sf, errState)
                    errState
                }

                val appUpdate = AppUpdateChecker.checkForUpdate().getOrNull()
                if (appUpdate != null) {
                    return@runCatching ParserUpdateResult(
                        latestVersion = appUpdate.versionTag,
                        updated = true,
                        manifestVerified = m != null,
                        revision = m?.revision ?: bundledRev,
                        updateState = updatedState,
                        message = buildString {
                            append("New source & app update (${appUpdate.versionTag}) available!")
                            if (m != null) append(" Upstream signed parsers @ ${m.revision} verified (ECDSA).")
                        }
                    )
                }

                if (m != null && !m.revision.equals(bundledRev, ignoreCase = true)) {
                    return@runCatching ParserUpdateResult(
                        latestVersion = m.revision,
                        updated = false,
                        manifestVerified = true,
                        revision = m.revision,
                        updateState = updatedState,
                        message = "Signed upstream manifest verified (ECDSA, rev ${m.revision}). Bundled desktop parsers: $bundledRev."
                    )
                }

                val sigNote = if (m != null) {
                    "ECDSA signature verified (rev ${m.revision}, API v${m.api})."
                } else {
                    "Offline / manifest check skipped ($manifestErr)."
                }
                ParserUpdateResult(
                    latestVersion = AppUpdateChecker.CURRENT_VERSION,
                    updated = false,
                    manifestVerified = m != null,
                    revision = m?.revision ?: bundledRev,
                    updateState = updatedState,
                    message = "All sources and parsers are up to date (v${AppUpdateChecker.CURRENT_VERSION}). $sigNote"
                )
            }
        }

    private fun cleanupLegacyBundles() {
        getParsersDir().listFiles()
            ?.filter {
                (it.name.startsWith("parsers-v1-") && it.name.endsWith(".zip")) ||
                    it.name == "parsers-v1.json"
            }
            ?.forEach { runCatching { it.delete() } }
    }
}
