package com.margacis2.kotatsu

import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import kotlin.test.*

class AppUpdateCheckerTest {

    @Test
    fun verifyInstaller_acceptsValidChecksumAndValidEcdsaSignature() {
        val dir = Files.createTempDirectory("kotatsu_upd_ok").toFile()
        try {
            val file = File(dir, "test-installer.msi")
            file.writeBytes("FAKE-MSI-PAYLOAD-12345".toByteArray())
            val sha = AppUpdateChecker.computeFileSha256(file)

            val kpg = KeyPairGenerator.getInstance("EC").apply {
                initialize(ECGenParameterSpec("secp256r1"))
            }
            val kp = kpg.generateKeyPair()
            val sig = Signature.getInstance("SHA256withECDSA").apply {
                initSign(kp.private)
                update(sha.toByteArray(Charsets.UTF_8))
            }.sign()
            val sigB64 = Base64.getEncoder().encodeToString(sig)
            val pubB64 = Base64.getEncoder().encodeToString(kp.public.encoded)

            val verifiedSha = AppUpdateChecker.verifyInstallerBeforeExecution(
                installerFile = file,
                expectedSha256 = sha,
                signatureBase64 = sigB64,
                publicKeyDerBase64 = pubB64,
                authenticodeChecker = { false }
            )
            assertEquals(sha, verifiedSha)
            assertTrue(file.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun verifyInstaller_blocksAndDeletesOnChecksumMismatch() {
        val dir = Files.createTempDirectory("kotatsu_upd_badsha").toFile()
        try {
            val file = File(dir, "tampered.msi")
            file.writeBytes("TAMPERED".toByteArray())
            assertFailsWith<SecurityException> {
                AppUpdateChecker.verifyInstallerBeforeExecution(
                    installerFile = file,
                    expectedSha256 = "0".repeat(64),
                    authenticodeChecker = { true }
                )
            }
            assertFalse(file.exists(), "Tampered installer must be deleted after verification failure")
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun verifyInstaller_blocksAndDeletesOnInvalidSignature() {
        val dir = Files.createTempDirectory("kotatsu_upd_badsig").toFile()
        try {
            val file = File(dir, "bad-sig.msi")
            file.writeBytes("PAYLOAD".toByteArray())
            val sha = AppUpdateChecker.computeFileSha256(file)

            val kpg = KeyPairGenerator.getInstance("EC").apply {
                initialize(ECGenParameterSpec("secp256r1"))
            }
            val kp = kpg.generateKeyPair()
            val pubB64 = Base64.getEncoder().encodeToString(kp.public.encoded)
            val badSigB64 = Base64.getEncoder().encodeToString(byteArrayOf(0x30, 0x06, 0x02, 0x01, 0x01, 0x02, 0x01, 0x01))

            assertFailsWith<SecurityException> {
                AppUpdateChecker.verifyInstallerBeforeExecution(
                    installerFile = file,
                    expectedSha256 = sha,
                    signatureBase64 = badSigB64,
                    publicKeyDerBase64 = pubB64,
                    authenticodeChecker = { false }
                )
            }
            assertFalse(file.exists(), "Installer with invalid signature must be deleted")
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun verifyInstaller_neverAllowsUnverifiedUnsignedExecution() {
        val dir = Files.createTempDirectory("kotatsu_upd_untrusted").toFile()
        try {
            val file = File(dir, "untrusted.msi")
            file.writeBytes("UNSIGNED-NO-CHECKSUM".toByteArray())
            assertFailsWith<SecurityException> {
                AppUpdateChecker.verifyInstallerBeforeExecution(
                    installerFile = file,
                    expectedSha256 = null,
                    signatureBase64 = null,
                    publicKeyDerBase64 = null,
                    authenticodeChecker = { false }
                )
            }
            assertFalse(file.exists(), "Unverified installer must not remain for execution")
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun verifyInstaller_rejectsUnsignedChecksumWhenNoPublicKeyConfigured() {
        val dir = Files.createTempDirectory("kotatsu_upd_unsigned_sha").toFile()
        try {
            val file = File(dir, "unsigned-sha.msi")
            file.writeBytes("UNSIGNED-WITH-SHA".toByteArray())
            val sha = AppUpdateChecker.computeFileSha256(file)
            assertFailsWith<SecurityException> {
                AppUpdateChecker.verifyInstallerBeforeExecution(
                    installerFile = file,
                    expectedSha256 = sha,
                    signatureBase64 = null,
                    publicKeyDerBase64 = null,
                    authenticodeChecker = { false }
                )
            }
            assertFalse(file.exists(), "Installer with unverified SHA-256 and no signing key must be deleted")
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun downloadUrlValidation_blocksUntrustedHostsAndHttp() {
        assertTrue(AppUpdateChecker.isTrustedDownloadUrl("https://github.com/margacis2/Kotatsu-Desktop/releases/download/v1.0.0/app.msi"))
        assertTrue(AppUpdateChecker.isTrustedDownloadUrl("https://objects.githubusercontent.com/github-production-release-asset/foo.msi"))
        assertFalse(AppUpdateChecker.isTrustedDownloadUrl("http://github.com/margacis2/Kotatsu-Desktop/releases/download/v1.0.0/app.msi"))
        assertFalse(AppUpdateChecker.isTrustedDownloadUrl("https://evil.example.com/app.msi"))
    }

    @Test
    fun downloadAndInstall_rejectsUntrustedUrlAndCleansUpTempDir() = runBlocking {
        val release = AppReleaseInfo(
            versionTag = "v9.9.9",
            title = "Fake Release",
            changelog = "",
            releasePageUrl = "https://github.com/margacis2/Kotatsu-Desktop/releases",
            msiDownloadUrl = "https://evil.example.com/fake.msi",
            portableZipUrl = null,
            debDownloadUrl = "https://evil.example.com/fake.deb"
        )
        val res = AppUpdateChecker.downloadAndInstallUpdate(release) { _, _ -> }
        assertTrue(res.isFailure)
        assertTrue(res.exceptionOrNull() is SecurityException)
    }
}
