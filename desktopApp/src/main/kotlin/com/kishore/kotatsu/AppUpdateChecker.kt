package com.kishore.kotatsu

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

data class AppReleaseInfo(
    val versionTag: String,
    val title: String,
    val changelog: String,
    val releasePageUrl: String,
    val msiDownloadUrl: String?,
    val portableZipUrl: String?,
    val apkDownloadUrl: String? = null,
    val debDownloadUrl: String? = null,
    val flatpakDownloadUrl: String? = null,
    val linuxJarUrl: String? = null
)

object AppUpdateChecker {
    const val CURRENT_VERSION = "0.5.0"

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    private val json = Json { ignoreUnknownKeys = true }

    private val latestReleaseUrl: HttpUrl = HttpUrl.Builder()
        .scheme("https")
        .host(listOf("api", "github", "com").joinToString("."))
        .addPathSegments("repos/margacis2/Kotatsu-Desktop/releases/latest")
        .build()

    fun getBestDownloadUrl(release: AppReleaseInfo): String {
        val os = System.getProperty("os.name").lowercase()
        return when {
            os.contains("win") -> release.msiDownloadUrl ?: release.portableZipUrl ?: release.releasePageUrl
            os.contains("linux") -> release.debDownloadUrl ?: release.flatpakDownloadUrl ?: release.linuxJarUrl ?: release.releasePageUrl
            else -> release.releasePageUrl
        }
    }

    suspend fun checkForUpdate(currentVersion: String = CURRENT_VERSION): Result<AppReleaseInfo?> =
        withContext(Dispatchers.IO) {
            runCatching {
                val request = Request.Builder()
                    .url(latestReleaseUrl)
                    .header("Accept", "application/vnd.github+json")
                    .header("X-GitHub-Api-Version", "2022-11-28")
                    .header("User-Agent", "Kotatsu-Redo-Fork/$currentVersion")
                    .build()

                client.newCall(request).execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    if (!response.isSuccessful) {
                        error("GitHub API HTTP ${response.code}: ${body.take(120)}")
                    }
                    val root = json.parseToJsonElement(body).jsonObject

                    val tagName = root["tag_name"]?.jsonPrimitive?.content
                        ?: error("Missing tag_name in response: ${body.take(120)}")
                    if (!isNewerVersion(tagName, currentVersion)) return@runCatching null

                    val title = root["name"]?.jsonPrimitive?.content ?: "Kotatsu-Redo (Fork) $tagName"
                    val changelog = root["body"]?.jsonPrimitive?.content.orEmpty()
                    val htmlUrl = root["html_url"]?.jsonPrimitive?.content
                        ?: HttpUrl.Builder()
                            .scheme("https")
                            .host("github.com")
                            .addPathSegments("margacis2/Kotatsu-Desktop/releases/latest")
                            .build()
                            .toString()

                    val assets = root["assets"]?.jsonArray?.map { it.jsonObject }.orEmpty()
                    fun findAsset(predicate: (String) -> Boolean): String? =
                        assets.firstOrNull {
                            val name = it["name"]?.jsonPrimitive?.content.orEmpty()
                            predicate(name)
                        }?.get("browser_download_url")?.jsonPrimitive?.content

                    val msiUrl = findAsset { it.endsWith(".msi", ignoreCase = true) }
                    val zipUrl = findAsset { it.endsWith(".zip", ignoreCase = true) && !it.endsWith(".bk.zip", ignoreCase = true) }
                    val apkUrl = findAsset {
                        it.endsWith(".apk", ignoreCase = true) && it.contains("arm64", ignoreCase = true)
                    } ?: findAsset { it.endsWith(".apk", ignoreCase = true) }
                    val debUrl = findAsset { it.endsWith(".deb", ignoreCase = true) }
                    val flatpakUrl = findAsset { it.endsWith(".flatpak", ignoreCase = true) }
                    val linuxJarUrl = findAsset {
                        it.endsWith(".jar", ignoreCase = true) && it.contains("linux", ignoreCase = true)
                    } ?: findAsset { it.endsWith(".jar", ignoreCase = true) }

                    AppReleaseInfo(
                        versionTag = tagName,
                        title = title,
                        changelog = changelog,
                        releasePageUrl = htmlUrl,
                        msiDownloadUrl = msiUrl,
                        portableZipUrl = zipUrl,
                        apkDownloadUrl = apkUrl,
                        debDownloadUrl = debUrl,
                        flatpakDownloadUrl = flatpakUrl,
                        linuxJarUrl = linuxJarUrl
                    )
                }
            }
        }

    fun isNewerVersion(remoteTag: String, localVersion: String): Boolean {
        val remote = remoteTag.removePrefix("v").removePrefix("V")
            .split(".").map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
        val local = localVersion.removePrefix("v").removePrefix("V")
            .split(".").map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }

        val maxLen = maxOf(remote.size, local.size)
        for (i in 0 until maxLen) {
            val r = remote.getOrElse(i) { 0 }
            val l = local.getOrElse(i) { 0 }
            if (r > l) return true
            if (r < l) return false
        }
        return false
    }

    suspend fun downloadAndInstallUpdate(
        release: AppReleaseInfo,
        onProgress: (Float, String) -> Unit
    ): Result<Boolean> = withContext(Dispatchers.IO) {
        runCatching {
            val os = System.getProperty("os.name").lowercase()
            val isFlatpak = File("/.flatpak-info").exists()

            val (downloadUrl, fileName) = when {
                os.contains("win") && release.msiDownloadUrl != null ->
                    release.msiDownloadUrl to "Kotatsu-Redo-Fork-${release.versionTag}.msi"
                os.contains("linux") && isFlatpak && release.flatpakDownloadUrl != null ->
                    release.flatpakDownloadUrl to "KotatsuDesktop-${release.versionTag}.flatpak"
                os.contains("linux") && release.debDownloadUrl != null ->
                    release.debDownloadUrl to "kotatsu-desktop-${release.versionTag}.deb"
                os.contains("linux") && release.flatpakDownloadUrl != null ->
                    release.flatpakDownloadUrl to "KotatsuDesktop-${release.versionTag}.flatpak"
                else -> error("No direct auto-installer asset found for this OS. Please use the Release Page.")
            }

            val tempDir = File(System.getProperty("java.io.tmpdir"), "kotatsu-update").apply { mkdirs() }
            val targetFile = File(tempDir, fileName)

            onProgress(0.02f, "Connecting to release server...")
            val dlClient = client.newBuilder()
                .readTimeout(5, TimeUnit.MINUTES)
                .build()

            val req = Request.Builder()
                .url(downloadUrl)
                .header("User-Agent", "Kotatsu-Redo-Fork/$CURRENT_VERSION")
                .build()

            dlClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("Download failed (HTTP ${resp.code})")
                val body = resp.body ?: error("Empty download response")
                val totalBytes = body.contentLength()
                body.byteStream().use { input ->
                    targetFile.outputStream().buffered().use { output ->
                        val buf = ByteArray(16 * 1024)
                        var downloaded = 0L
                        while (true) {
                            val read = input.read(buf)
                            if (read < 0) break
                            output.write(buf, 0, read)
                            downloaded += read
                            if (totalBytes > 0) {
                                val pct = (downloaded.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
                                val mbDone = String.format("%.1f", downloaded / (1024.0 * 1024.0))
                                val mbTotal = String.format("%.1f", totalBytes / (1024.0 * 1024.0))
                                onProgress(pct, "Downloading $mbDone / $mbTotal MB...")
                            } else {
                                onProgress(0.5f, "Downloading update...")
                            }
                        }
                    }
                }
            }

            onProgress(1f, "Launching installer...")

            if (os.contains("win")) {
                val localAppData = System.getenv("LOCALAPPDATA") ?: "${System.getProperty("user.home")}\\AppData\\Local"
                val programFiles = System.getenv("ProgramFiles") ?: "C:\\Program Files"
                val exeCandidates = listOf(
                    "$programFiles\\KotatsuDesktop\\KotatsuDesktop.exe",
                    "$programFiles\\Kotatsu-Redo (Fork)\\KotatsuDesktop.exe",
                    "$programFiles\\Kotatsu Desktop\\Kotatsu Desktop.exe",
                    "$localAppData\\KotatsuDesktop\\KotatsuDesktop.exe",
                    "$localAppData\\Kotatsu-Redo (Fork)\\KotatsuDesktop.exe",
                    "$localAppData\\Kotatsu Desktop\\Kotatsu Desktop.exe"
                )
                val exePath = exeCandidates.firstOrNull { File(it).exists() }
                    ?: "$programFiles\\KotatsuDesktop\\KotatsuDesktop.exe"

                val scriptFile = File(tempDir, "apply_update.bat")
                scriptFile.writeText(
                    """
                    @echo off
                    timeout /t 2 /nobreak > nul
                    taskkill /F /IM KotatsuDesktop.exe > nul 2>&1
                    timeout /t 1 /nobreak > nul
                    msiexec /i "${targetFile.absolutePath}" /passive /norestart
                    if exist "$exePath" start "" "$exePath"
                    """.trimIndent()
                )
                ProcessBuilder("cmd.exe", "/c", "start", "/min", "", scriptFile.absolutePath).start()
            }
            true
        }
    }
}