package com.margacis2.kotatsu

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.Locale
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
    val linuxJarUrl: String? = null,
    val expectedSha256: String? = null,
    val signatureBase64: String? = null
)

object AppUpdateChecker {
    const val CURRENT_VERSION = "1.0.5"

    /**
     * Optional Base64-encoded X.509 SubjectPublicKeyInfo (ECDSA SHA256withECDSA) for verifying
     * detached release signatures. Intentionally null until a real release signing keypair is
     * provisioned in CI/release infrastructure (never invent a dummy key or embed private keys).
     */
    val EMBEDDED_RELEASE_PUBLIC_KEY_DER_BASE64: String? = null

    /**
     * Optional expected Windows Authenticode signer Subject / CN (e.g. "CN=Kotatsu-Redo")
     * when Authenticode signing is provisioned in release CI.
     */
    val EXPECTED_AUTHENTICODE_PUBLISHER: String? = null

    private val TRUSTED_DOWNLOAD_HOSTS = setOf(
        "github.com",
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com",
        "github-releases.githubusercontent.com"
    )

    private val client = NetworkConfig.sharedBaseClient.newBuilder()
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

    fun isTrustedDownloadUrl(url: String): Boolean {
        val parsed = url.trim().toHttpUrlOrNull() ?: return false
        if (!parsed.isHttps) return false
        val host = parsed.host.lowercase(Locale.US)
        return TRUSTED_DOWNLOAD_HOSTS.any { allowed ->
            host == allowed || host.endsWith(".$allowed")
        }
    }

    fun computeFileSha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered(64 * 1024).use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                md.update(buf, 0, read)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    fun verifyEcdsaSignatureOverSha256(
        sha256Hex: String,
        signatureBase64: String,
        publicKeyDerBase64: String
    ): Boolean = runCatching {
        val keyBytes = Base64.getDecoder().decode(publicKeyDerBase64.trim())
        val sigBytes = Base64.getDecoder().decode(signatureBase64.trim())
        val pubKey = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(keyBytes))
        val verifier = Signature.getInstance("SHA256withECDSA")
        verifier.initVerify(pubKey)
        verifier.update(sha256Hex.lowercase(Locale.US).toByteArray(Charsets.UTF_8))
        verifier.verify(sigBytes)
    }.getOrDefault(false)

    fun checkWindowsAuthenticodeValid(
        file: File,
        expectedPublisher: String? = EXPECTED_AUTHENTICODE_PUBLISHER
    ): Boolean {
        if (!System.getProperty("os.name").orEmpty().lowercase(Locale.US).contains("win")) return false
        if (!file.isFile) return false
        return runCatching {
            val proc = ProcessBuilder(
                "powershell.exe",
                "-NoProfile",
                "-NonInteractive",
                "-Command",
                "\$s = Get-AuthenticodeSignature -LiteralPath \$env:KOTATSU_UPDATER_FILE; \"\$(\$s.Status)|\$(\$s.SignerCertificate.Subject)\""
            ).apply {
                environment()["KOTATSU_UPDATER_FILE"] = file.absolutePath
                redirectErrorStream(true)
            }.start()
            val out = proc.inputStream.bufferedReader().readText().trim()
            proc.waitFor(10, TimeUnit.SECONDS)
            if (proc.isAlive) proc.destroyForcibly()
            val parts = out.split("|", limit = 2)
            val status = parts.getOrNull(0)?.trim().orEmpty()
            val subject = parts.getOrNull(1)?.trim().orEmpty()
            if (!status.equals("Valid", ignoreCase = true) || subject.isBlank()) return@runCatching false
            if (!expectedPublisher.isNullOrBlank()) {
                val normPub = expectedPublisher.trim()
                val matchesExact = subject.equals(normPub, ignoreCase = true)
                val matchesCn = subject.split(",")
                    .map { it.trim() }
                    .any { it.equals("CN=$normPub", ignoreCase = true) || it.equals(normPub, ignoreCase = true) }
                if (!matchesExact && !matchesCn) return@runCatching false
            }
            true
        }.getOrDefault(false)
    }

    /**
     * Strictly verifies an installer before any execution:
     * 1. Rejects empty/missing files.
     * 2. If [expectedSha256] is provided, requires exact SHA-256 match.
     * 3. If [publicKeyDerBase64] is configured, requires a valid cryptographic signature.
     * 4. Checks Windows Authenticode signature (and signer identity) when running on Windows.
     * 5. Never trusts an unsigned checksum alone: deletes [installerFile] and throws [SecurityException]
     *    unless either a valid Authenticode signature OR a cryptographically signed checksum succeeds.
     */
    fun verifyInstallerBeforeExecution(
        installerFile: File,
        expectedSha256: String? = null,
        signatureBase64: String? = null,
        publicKeyDerBase64: String? = EMBEDDED_RELEASE_PUBLIC_KEY_DER_BASE64,
        expectedPublisher: String? = EXPECTED_AUTHENTICODE_PUBLISHER,
        authenticodeChecker: (File) -> Boolean = { f -> checkWindowsAuthenticodeValid(f, expectedPublisher) }
    ): String {
        if (!installerFile.isFile || installerFile.length() <= 0L) {
            runCatching { installerFile.delete() }
            throw SecurityException("Downloaded installer is missing or empty.")
        }

        val actualSha = computeFileSha256(installerFile)

        if (!expectedSha256.isNullOrBlank()) {
            val normExpected = expectedSha256.trim().lowercase(Locale.US)
            if (!MessageDigest.isEqual(
                    actualSha.toByteArray(Charsets.UTF_8),
                    normExpected.toByteArray(Charsets.UTF_8)
                )
            ) {
                runCatching { installerFile.delete() }
                throw SecurityException(
                    "Installer SHA-256 verification failed (expected ${normExpected.take(12)}..., got ${actualSha.take(12)}...). Execution blocked."
                )
            }
        }

        var signatureVerified = false
        if (!publicKeyDerBase64.isNullOrBlank()) {
            if (signatureBase64.isNullOrBlank()) {
                runCatching { installerFile.delete() }
                throw SecurityException("Installer cryptographic signature is missing. Execution blocked.")
            }
            signatureVerified = verifyEcdsaSignatureOverSha256(actualSha, signatureBase64, publicKeyDerBase64)
            if (!signatureVerified) {
                runCatching { installerFile.delete() }
                throw SecurityException("Installer cryptographic signature is invalid. Execution blocked.")
            }
        }

        val authenticodeValid = authenticodeChecker(installerFile)
        val trustedByChecksumAndKey = !expectedSha256.isNullOrBlank() &&
            !publicKeyDerBase64.isNullOrBlank() &&
            signatureVerified

        if (!authenticodeValid && !trustedByChecksumAndKey) {
            runCatching { installerFile.delete() }
            throw SecurityException(
                "Installer verification failed: binary is not Authenticode-signed and no trusted checksum/release signature is configured. " +
                    "Install manually from the official GitHub Releases page after verifying SHA-256 ($actualSha)."
            )
        }
        return actualSha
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
                    release.msiDownloadUrl to "Kotatsu-Redo-Fork-${release.versionTag.replace(Regex("[^a-zA-Z0-9._-]"), "_")}.msi"
                os.contains("linux") && isFlatpak && release.flatpakDownloadUrl != null ->
                    release.flatpakDownloadUrl to "KotatsuDesktop-${release.versionTag.replace(Regex("[^a-zA-Z0-9._-]"), "_")}.flatpak"
                os.contains("linux") && release.debDownloadUrl != null ->
                    release.debDownloadUrl to "kotatsu-desktop-${release.versionTag.replace(Regex("[^a-zA-Z0-9._-]"), "_")}.deb"
                os.contains("linux") && release.flatpakDownloadUrl != null ->
                    release.flatpakDownloadUrl to "KotatsuDesktop-${release.versionTag.replace(Regex("[^a-zA-Z0-9._-]"), "_")}.flatpak"
                else -> error("No direct auto-installer asset found for this OS. Please use the Release Page.")
            }

            if (!isTrustedDownloadUrl(downloadUrl)) {
                throw SecurityException("Blocked untrusted update download URL.")
            }

            val tempDir = File(System.getProperty("java.io.tmpdir"), "kotatsu-update").apply { mkdirs() }
            val targetFile = File(tempDir, fileName)
            val partFile = File(tempDir, "$fileName.part")
            partFile.delete()
            targetFile.delete()

            onProgress(0.02f, "Connecting to release server...")
            val dlClient = client.newBuilder()
                .readTimeout(5, TimeUnit.MINUTES)
                .build()

            val req = Request.Builder()
                .url(downloadUrl)
                .header("User-Agent", "Kotatsu-Redo-Fork/$CURRENT_VERSION")
                .build()

            try {
                dlClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) error("Download failed (HTTP ${resp.code})")
                    val body = resp.body ?: error("Empty download response")
                    val totalBytes = body.contentLength()
                    var downloaded = 0L
                    body.byteStream().use { input ->
                        partFile.outputStream().buffered().use { output ->
                            val buf = ByteArray(16 * 1024)
                            while (true) {
                                val read = input.read(buf)
                                if (read < 0) break
                                output.write(buf, 0, read)
                                downloaded += read
                                if (totalBytes > 0) {
                                    val pct = (downloaded.toFloat() / totalBytes.toFloat()).coerceIn(0f, 0.96f)
                                    val mbDone = String.format("%.1f", downloaded / (1024.0 * 1024.0))
                                    val mbTotal = String.format("%.1f", totalBytes / (1024.0 * 1024.0))
                                    onProgress(pct, "Downloading $mbDone / $mbTotal MB...")
                                } else {
                                    onProgress(0.5f, "Downloading update...")
                                }
                            }
                        }
                    }
                    if (totalBytes > 0L && downloaded != totalBytes) {
                        error("Interrupted update download ($downloaded / $totalBytes bytes)")
                    }
                }
                Files.move(partFile.toPath(), targetFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
            } catch (e: Throwable) {
                runCatching { partFile.delete() }
                runCatching { targetFile.delete() }
                throw e
            }

            onProgress(0.98f, "Verifying installer integrity...")
            verifyInstallerBeforeExecution(
                installerFile = targetFile,
                expectedSha256 = release.expectedSha256,
                signatureBase64 = release.signatureBase64
            )

            onProgress(1f, "Launching verified installer...")

            if (os.contains("win")) {
                val localAppData = System.getenv("LOCALAPPDATA") ?: "${System.getProperty("user.home")}\\AppData\\Local"
                val programFiles = System.getenv("ProgramFiles") ?: "C:\\Program Files"
                val exeCandidates = listOf(
                    "$programFiles\\KotatsuRedoFork\\KotatsuDesktop.exe",
                    "$programFiles\\KotatsuDesktop\\KotatsuDesktop.exe",
                    "$programFiles\\Kotatsu-Redo (Fork)\\KotatsuDesktop.exe",
                    "$localAppData\\KotatsuRedoFork\\KotatsuDesktop.exe",
                    "$localAppData\\KotatsuDesktop\\KotatsuDesktop.exe"
                )
                val exePath = exeCandidates.firstOrNull { File(it).exists() }
                    ?: "$programFiles\\KotatsuRedoFork\\KotatsuDesktop.exe"

                // Launch directly via environment-variable arguments and EncodedCommand (no temporary .bat string interpolation)
                val currentPid = runCatching { ProcessHandle.current().pid().toString() }.getOrDefault("")
                val psScript = """
                    Start-Sleep -Seconds 2
                    if (${'$'}env:KOTATSU_APP_PID) { Stop-Process -Id ([int]${'$'}env:KOTATSU_APP_PID) -Force -ErrorAction SilentlyContinue }
                    Start-Sleep -Milliseconds 600
                    ${'$'}p = Start-Process -FilePath 'msiexec.exe' -ArgumentList @('/i', ${'$'}env:KOTATSU_MSI_PATH, '/passive', '/norestart') -Wait -PassThru
                    if (${'$'}p.ExitCode -eq 0 -and (Test-Path -LiteralPath ${'$'}env:KOTATSU_EXE_PATH)) { Start-Process -FilePath ${'$'}env:KOTATSU_EXE_PATH }
                """.trimIndent().lines().joinToString("; ")
                val encodedPs = Base64.getEncoder().encodeToString(psScript.toByteArray(Charsets.UTF_16LE))
                ProcessBuilder(
                    "powershell.exe",
                    "-NoProfile",
                    "-NonInteractive",
                    "-WindowStyle",
                    "Hidden",
                    "-EncodedCommand",
                    encodedPs
                ).apply {
                    environment()["KOTATSU_MSI_PATH"] = targetFile.absolutePath
                    environment()["KOTATSU_EXE_PATH"] = exePath
                    environment()["KOTATSU_APP_PID"] = currentPid
                }.start()
            }
            true
        }
    }
}