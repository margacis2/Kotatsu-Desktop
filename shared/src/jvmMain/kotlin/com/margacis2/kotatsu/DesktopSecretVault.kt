package com.margacis2.kotatsu

import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import java.security.SecureRandom
import java.util.Base64
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Protects persisted desktop credentials (API keys, tracker/cloud OAuth tokens, paired device
 * bearer tokens) at rest using AES-256-GCM backed by an OS-protected local master key:
 * - On Windows: master key bytes are sealed via Windows DPAPI CurrentUser (`ProtectedData`),
 *   then cached in memory for zero-overhead SQLite operations.
 * - On Unix/non-Windows or environments where DPAPI is unavailable: key file uses strict
 *   owner-only `0600` permissions (`restrictOwnerOnlyPermissions`).
 */
internal object DesktopSecretVault {
    private const val PREFIX = "dpv1:"
    private const val KEY_FILE_NAME = "kotatsu_vault.key"
    private val secureRandom = SecureRandom()
    private val keyCache = java.util.concurrent.ConcurrentHashMap<String, SecretKey>()

    fun encrypt(appDir: File, plainText: String): String {
        if (plainText.isBlank() || plainText.startsWith(PREFIX)) return plainText
        val key = getOrCreateMasterKey(appDir)
        val iv = ByteArray(12).also { secureRandom.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
        val sealed = cipher.doFinal(plainText.toByteArray(Charsets.UTF_8))
        return "$PREFIX${Base64.getEncoder().encodeToString(iv)}:${Base64.getEncoder().encodeToString(sealed)}"
    }

    fun decrypt(appDir: File, stored: String): String {
        if (stored.isBlank() || !stored.startsWith(PREFIX)) return stored
        return runCatching {
            val parts = stored.split(':')
            if (parts.size != 3) return@runCatching ""
            val iv = Base64.getDecoder().decode(parts[1])
            val sealed = Base64.getDecoder().decode(parts[2])
            val key = getOrCreateMasterKey(appDir)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            String(cipher.doFinal(sealed), Charsets.UTF_8)
        }.getOrDefault("")
    }

    fun encryptSettingsSecrets(appDir: File, s: AppSettings): AppSettings = s.copy(
        anilistAccessToken = encrypt(appDir, s.anilistAccessToken),
        mangabakaAccessToken = encrypt(appDir, s.mangabakaAccessToken),
        mangabakaRefreshToken = encrypt(appDir, s.mangabakaRefreshToken),
        kotatsuSyncToken = encrypt(appDir, s.kotatsuSyncToken),
        malAccessToken = encrypt(appDir, s.malAccessToken),
        malRefreshToken = encrypt(appDir, s.malRefreshToken),
        kitsuAccessToken = encrypt(appDir, s.kitsuAccessToken),
        kitsuRefreshToken = encrypt(appDir, s.kitsuRefreshToken),
        mangaUpdatesSessionToken = encrypt(appDir, s.mangaUpdatesSessionToken),
        translationServerToken = encrypt(appDir, s.translationServerToken),
        translationServerBackendApiKey = encrypt(appDir, s.translationServerBackendApiKey),
        translationOnlineApiKey = encrypt(appDir, s.translationOnlineApiKey),
        shikimoriAccessToken = encrypt(appDir, s.shikimoriAccessToken),
        shikimoriRefreshToken = encrypt(appDir, s.shikimoriRefreshToken)
    )

    fun decryptSettingsSecrets(appDir: File, s: AppSettings): AppSettings = s.copy(
        anilistAccessToken = decrypt(appDir, s.anilistAccessToken),
        mangabakaAccessToken = decrypt(appDir, s.mangabakaAccessToken),
        mangabakaRefreshToken = decrypt(appDir, s.mangabakaRefreshToken),
        kotatsuSyncToken = decrypt(appDir, s.kotatsuSyncToken),
        malAccessToken = decrypt(appDir, s.malAccessToken),
        malRefreshToken = decrypt(appDir, s.malRefreshToken),
        kitsuAccessToken = decrypt(appDir, s.kitsuAccessToken),
        kitsuRefreshToken = decrypt(appDir, s.kitsuRefreshToken),
        mangaUpdatesSessionToken = decrypt(appDir, s.mangaUpdatesSessionToken),
        translationServerToken = decrypt(appDir, s.translationServerToken),
        translationServerBackendApiKey = decrypt(appDir, s.translationServerBackendApiKey),
        translationOnlineApiKey = decrypt(appDir, s.translationOnlineApiKey),
        shikimoriAccessToken = decrypt(appDir, s.shikimoriAccessToken),
        shikimoriRefreshToken = decrypt(appDir, s.shikimoriRefreshToken)
    )

    fun restrictOwnerOnlyPermissions(file: File) {
        if (!file.exists()) return
        runCatching {
            file.setReadable(false, false)
            file.setWritable(false, false)
            file.setExecutable(false, false)
            file.setReadable(true, true)
            file.setWritable(true, true)
        }
        runCatching {
            val perms = setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)
            Files.setPosixFilePermissions(file.toPath(), perms)
        }
    }

    @Synchronized
    private fun getOrCreateMasterKey(appDir: File): SecretKey {
        val canonicalKey = runCatching { appDir.canonicalPath }.getOrDefault(appDir.absolutePath)
        keyCache[canonicalKey]?.let { return it }

        appDir.mkdirs()
        val keyFile = File(appDir, KEY_FILE_NAME)
        if (keyFile.exists() && keyFile.length() > 0L) {
            val raw = runCatching { keyFile.readText(Charsets.UTF_8).trim() }.getOrNull().orEmpty()
            val decoded = when {
                raw.startsWith("dpapi:") -> unprotectWithWindowsDpapi(raw.removePrefix("dpapi:"))
                raw.startsWith("raw:") -> runCatching { Base64.getDecoder().decode(raw.removePrefix("raw:")) }.getOrNull()
                else -> null
            }
            if (decoded != null && decoded.size == 32) {
                val secret = SecretKeySpec(decoded, "AES")
                decoded.fill(0)
                keyCache[canonicalKey] = secret
                return secret
            }
        }

        val fresh = ByteArray(32).also { secureRandom.nextBytes(it) }
        val dpapiBlob = protectWithWindowsDpapi(fresh)
        val encodedLine = if (dpapiBlob != null) {
            "dpapi:$dpapiBlob"
        } else {
            "raw:${Base64.getEncoder().encodeToString(fresh)}"
        }
        keyFile.writeText(encodedLine, Charsets.UTF_8)
        restrictOwnerOnlyPermissions(keyFile)

        val secret = SecretKeySpec(fresh, "AES")
        fresh.fill(0)
        keyCache[canonicalKey] = secret
        return secret
    }

    private fun isWindows(): Boolean =
        System.getProperty("os.name").orEmpty().lowercase(Locale.US).contains("win")

    private fun protectWithWindowsDpapi(rawBytes: ByteArray): String? {
        if (!isWindows()) return null
        return runCatching {
            val b64 = Base64.getEncoder().encodeToString(rawBytes)
            val script = "Add-Type -AssemblyName System.Security; " +
                "${'$'}inBytes = [Convert]::FromBase64String(${'$'}env:KOTATSU_VAULT_IN); " +
                "${'$'}enc = [System.Security.Cryptography.ProtectedData]::Protect(${'$'}inBytes, ${'$'}null, [System.Security.Cryptography.DataProtectionScope]::CurrentUser); " +
                "[Convert]::ToBase64String(${'$'}enc)"
            runPowerShellSingleLine(script, b64)
        }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    private fun unprotectWithWindowsDpapi(protectedB64: String): ByteArray? {
        if (!isWindows() || protectedB64.isBlank()) return null
        val outB64 = runCatching {
            val script = "Add-Type -AssemblyName System.Security; " +
                "${'$'}enc = [Convert]::FromBase64String(${'$'}env:KOTATSU_VAULT_IN); " +
                "${'$'}dec = [System.Security.Cryptography.ProtectedData]::Unprotect(${'$'}enc, ${'$'}null, [System.Security.Cryptography.DataProtectionScope]::CurrentUser); " +
                "[Convert]::ToBase64String(${'$'}dec)"
            runPowerShellSingleLine(script, protectedB64)
        }.getOrNull() ?: return null
        return runCatching { Base64.getDecoder().decode(outB64.trim()) }.getOrNull()
    }

    private fun runPowerShellSingleLine(script: String, envInput: String): String? {
        val encodedCmd = Base64.getEncoder().encodeToString(script.toByteArray(Charsets.UTF_16LE))
        val proc = ProcessBuilder(
            "powershell.exe",
            "-NoProfile",
            "-NonInteractive",
            "-EncodedCommand",
            encodedCmd
        ).apply {
            environment()["KOTATSU_VAULT_IN"] = envInput
            redirectErrorStream(false)
        }.start()
        val stdout = proc.inputStream.bufferedReader(Charsets.UTF_8).readText().trim()
        val finished = proc.waitFor(8, TimeUnit.SECONDS)
        if (!finished || proc.exitValue() != 0) {
            if (proc.isAlive) proc.destroyForcibly()
            return null
        }
        return stdout.ifBlank { null }
    }
}
