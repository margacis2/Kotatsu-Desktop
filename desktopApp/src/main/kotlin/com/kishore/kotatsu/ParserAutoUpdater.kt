//package com.kishore.kotatsu
//
//import kotlinx.coroutines.Dispatchers
//import kotlinx.coroutines.withContext
//import kotlinx.serialization.json.Json
//import kotlinx.serialization.json.jsonArray
//import kotlinx.serialization.json.jsonObject
//import kotlinx.serialization.json.jsonPrimitive
//import okhttp3.OkHttpClient
//import okhttp3.Request
//import java.io.File
//import java.util.concurrent.TimeUnit
//
//data class ParserUpdateResult(
//    val latestVersion: String,
//    val updated: Boolean,
//    val message: String
//)
//
//object ParserAutoUpdater {
//    private const val REPO_OWNER = "Kotatsu-Redo"
//    private const val REPO_NAME = "kotatsu-parsers-redo"
//    private const val GITHUB_API_HOST = "api." + "github.com"
//
//    private val client = OkHttpClient.Builder()
//        .connectTimeout(15, TimeUnit.SECONDS)
//        .readTimeout(30, TimeUnit.SECONDS)
//        .build()
//
//    private val json = Json { ignoreUnknownKeys = true }
//
//    fun getParsersDir(): File =
//        File(System.getProperty("user.home"), ".kotatsu-desktop.fork/parsers").apply { mkdirs() }
//
//    suspend fun checkAndDownloadParserUpdate(currentVersion: String): Result<ParserUpdateResult> =
//        withContext(Dispatchers.IO) {
//            runCatching {
//                val bundleReleaseUrl =
//                    "https://$GITHUB_API_HOST/repos/$REPO_OWNER/$REPO_NAME/releases/tags/parsers-bundle"
//                val req = Request.Builder()
//                    .url(bundleReleaseUrl)
//                    .header("Accept", "application/vnd.github+json")
//                    .header("User-Agent", "Kotatsu-Desktop")
//                    .get()
//                    .build()
//
//                client.newCall(req).execute().use { resp ->
//                    val body = resp.body?.string().orEmpty()
//                    if (!resp.isSuccessful) error("GitHub API error (HTTP ${resp.code})")
//
//                    val root = json.parseToJsonElement(body).jsonObject
//                    val assets = root["assets"]?.jsonArray.orEmpty()
//
//                    // Find the newest parsers-v1-<timestamp>.zip asset (sorted by updated_at descending)
//                    val newestZipAsset = assets
//                        .map { it.jsonObject }
//                        .filter { obj ->
//                            val name = obj["name"]?.jsonPrimitive?.content.orEmpty()
//                            name.startsWith("parsers-v1-") && name.endsWith(".zip")
//                        }
//                        .maxByOrNull { obj -> obj["updated_at"]?.jsonPrimitive?.content.orEmpty() }
//                        ?: error("No parsers-v1-*.zip bundle found in release assets")
//
//                    val bundleFileName = newestZipAsset["name"]?.jsonPrimitive?.content ?: "unknown"
//                    val bundleVersion = bundleFileName.removeSuffix(".zip") // e.g. "parsers-v1-1796343643"
//                    val downloadUrl = newestZipAsset["browser_download_url"]?.jsonPrimitive?.content
//                        ?: error("Missing download URL for $bundleFileName")
//
//                    val targetFile = File(getParsersDir(), bundleFileName)
//                    if (bundleVersion == currentVersion && targetFile.exists()) {
//                        return@runCatching ParserUpdateResult(
//                            latestVersion = bundleVersion,
//                            updated = false,
//                            message = "Sources are already on the latest Kotatsu-Redo bundle ($bundleVersion)."
//                        )
//                    }
//
//                    // Download the newest parsers-v1-<timestamp>.zip bundle
//                    val dlReq = Request.Builder()
//                        .url(downloadUrl)
//                        .header("User-Agent", "Kotatsu-Desktop")
//                        .get()
//                        .build()
//
//                    client.newCall(dlReq).execute().use { dlResp ->
//                        if (!dlResp.isSuccessful) error("Failed downloading $bundleFileName (HTTP ${dlResp.code})")
//                        dlResp.body?.bytes()?.let { targetFile.writeBytes(it) }
//                    }
//
//                    // Also save parsers-v1.json manifest if present
//                    val manifestAsset = assets.map { it.jsonObject }
//                        .firstOrNull { it["name"]?.jsonPrimitive?.content == "parsers-v1.json" }
//                    val manifestUrl = manifestAsset?.get("browser_download_url")?.jsonPrimitive?.content
//                    if (manifestUrl != null) {
//                        runCatching {
//                            val mReq = Request.Builder().url(manifestUrl).header("User-Agent", "Kotatsu-Desktop").get().build()
//                            client.newCall(mReq).execute().use { mResp ->
//                                if (mResp.isSuccessful) {
//                                    mResp.body?.bytes()?.let { File(getParsersDir(), "parsers-v1.json").writeBytes(it) }
//                                }
//                            }
//                        }
//                    }
//
//                    // Delete older parser zip bundles so disk stays clean
//                    getParsersDir().listFiles()
//                        ?.filter { it.name.startsWith("parsers-v1-") && it.name.endsWith(".zip") && it != targetFile }
//                        ?.forEach { runCatching { it.delete() } }
//
//                    ParserUpdateResult(
//                        latestVersion = bundleVersion,
//                        updated = true,
//                        message = "Downloaded latest Kotatsu-Redo sources ($bundleVersion)!"
//                    )
//                }
//            }
//        }
//}


package com.kishore.kotatsu

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

data class ParserUpdateResult(
    val latestVersion: String,
    val updated: Boolean,
    val message: String
)

object ParserAutoUpdater {

    fun getParsersDir(): File =
        File(System.getProperty("user.home"), ".kotatsu-desktop.fork/parsers").apply { mkdirs() }

    /**
     * Parsers now ship inside the app release (bumped by the update-parsers workflow),
     * so this just defers to the app update check. [currentVersion] is kept for
     * call-site compatibility.
     */
    suspend fun checkAndDownloadParserUpdate(currentVersion: String): Result<ParserUpdateResult> =
        withContext(Dispatchers.IO) {
            runCatching {
                cleanupLegacyBundles()

                val update = AppUpdateChecker.checkForUpdate().getOrThrow()
                if (update != null) {
                    ParserUpdateResult(
                        latestVersion = update.versionTag,
                        updated = true,
                        message = "New source & app update (${update.versionTag}) available! Click Download in the top banner."
                    )
                } else {
                    ParserUpdateResult(
                        latestVersion = AppUpdateChecker.CURRENT_VERSION,
                        updated = false,
                        message = "All sources and parsers are up to date (v${AppUpdateChecker.CURRENT_VERSION})."
                    )
                }
            }
        }

    /** Remove leftover Android parser bundles (and manifest) the desktop JVM can't use. */
    private fun cleanupLegacyBundles() {
        getParsersDir().listFiles()
            ?.filter {
                (it.name.startsWith("parsers-v1-") && it.name.endsWith(".zip")) ||
                        it.name == "parsers-v1.json"
            }
            ?.forEach { runCatching { it.delete() } }
    }
}
