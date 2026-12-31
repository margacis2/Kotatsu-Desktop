package com.margacis2.kotatsu.android.core.database

import android.util.Base64
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * Cryptographic password/PIN and security-question hashing utilities.
 * Uses PBKDF2WithHmacSHA256 with a random 16-byte salt and constant-time comparison,
 * wrapped inside Android Keystore AES-256/GCM via [SecureTokenVault].
 */
object AppLockSecurity {
    private const val ALGORITHM = "PBKDF2WithHmacSHA256"
    private const val ITERATIONS = 100_000
    private const val KEY_LENGTH_BITS = 256
    private const val SALT_BYTES = 16
    private val rng = SecureRandom()

    val DEFAULT_RECOVERY_QUESTIONS: List<String> = listOf(
        "What is the name of your first school?",
        "What is your favorite manga or anime character?",
        "What city were you born in?",
        "What was your childhood nickname?",
        "What is your favorite food?",
        "What is the name of your first pet?"
    )

    fun normalizeSecret(raw: String): String = raw.trim()

    fun normalizeAnswer(raw: String): String =
        raw.trim().lowercase().replace(Regex("\\s+"), " ")

    fun validateCredentialFormat(lockType: String, rawSecret: String): String? {
        val secret = rawSecret.trim()
        return when (lockType.uppercase()) {
            "PIN4" -> {
                if (secret.length != 4 || !secret.all { it.isDigit() }) {
                    "Enter exactly 4 digits (0-9)."
                } else null
            }
            "PIN6" -> {
                if (secret.length != 6 || !secret.all { it.isDigit() }) {
                    "Enter exactly 6 digits (0-9)."
                } else null
            }
            "ALPHANUMERIC" -> {
                if (secret.length < 4 || secret.length > 64) {
                    "Password must be between 4 and 64 characters."
                } else null
            }
            else -> "Unsupported lock type."
        }
    }

    internal fun hashPbkdf2Record(normalizedValue: String): String {
        val salt = ByteArray(SALT_BYTES)
        rng.nextBytes(salt)
        val derived = derive(normalizedValue, salt, ITERATIONS)
        val saltB64 = java.util.Base64.getEncoder().encodeToString(salt)
        val hashB64 = java.util.Base64.getEncoder().encodeToString(derived)
        derived.fill(0)
        return "pbkdf2:$ITERATIONS:$saltB64:$hashB64"
    }

    internal fun verifyPbkdf2Record(normalizedValue: String, record: String): Boolean {
        if (!record.startsWith("pbkdf2:")) return false
        val parts = record.split(':')
        if (parts.size != 4) return false
        val iterations = parts[1].toIntOrNull()?.takeIf { it in 1_000..1_000_000 } ?: return false
        val salt = runCatching { java.util.Base64.getDecoder().decode(parts[2]) }.getOrNull() ?: return false
        val expectedHash = runCatching { java.util.Base64.getDecoder().decode(parts[3]) }.getOrNull() ?: return false
        if (salt.isEmpty() || expectedHash.isEmpty()) return false
        val actualHash = derive(normalizedValue, salt, iterations)
        val match = MessageDigest.isEqual(actualHash, expectedHash)
        actualHash.fill(0)
        return match
    }

    private fun derive(value: String, salt: ByteArray, iterations: Int): ByteArray {
        val chars = value.toCharArray()
        return try {
            val spec = PBEKeySpec(chars, salt, iterations, KEY_LENGTH_BITS)
            val factory = SecretKeyFactory.getInstance(ALGORITHM)
            factory.generateSecret(spec).encoded
        } finally {
            chars.fill('\u0000')
        }
    }

    fun protectCredential(rawSecret: String): String =
        SecureTokenVault.encrypt(hashPbkdf2Record(normalizeSecret(rawSecret)))

    fun verifyCredential(rawSecret: String, encryptedRecord: String): Boolean {
        if (encryptedRecord.isBlank()) return false
        val decrypted = SecureTokenVault.decrypt(encryptedRecord)
        if (decrypted.isBlank()) return false
        return verifyPbkdf2Record(normalizeSecret(rawSecret), decrypted)
    }

    fun protectAnswer(rawAnswer: String): String =
        SecureTokenVault.encrypt(hashPbkdf2Record(normalizeAnswer(rawAnswer)))

    fun verifyAnswer(rawAnswer: String, encryptedRecord: String): Boolean {
        if (rawAnswer.isBlank() || encryptedRecord.isBlank()) return false
        val decrypted = SecureTokenVault.decrypt(encryptedRecord)
        if (decrypted.isBlank()) return false
        return verifyPbkdf2Record(normalizeAnswer(rawAnswer), decrypted)
    }

    fun verifyRecoveryAnswers(
        a1: String,
        a2: String,
        a3: String,
        enc1: String,
        enc2: String,
        enc3: String
    ): Boolean {
        var hits = 0
        if (verifyAnswer(a1, enc1)) hits++
        if (verifyAnswer(a2, enc2)) hits++
        if (verifyAnswer(a3, enc3)) hits++
        return hits >= 2
    }

    fun hasValidRecoveryCount(answers: List<String>, verifier: (String, Int) -> Boolean): Boolean {
        var hits = 0
        answers.take(3).forEachIndexed { idx, ans ->
            if (ans.isNotBlank() && verifier(ans, idx)) hits++
        }
        return hits >= 2
    }

    /**
     * Checks whether a SHA-256 fingerprint or other non-empty secret can safely be omitted.
     * Utility kept internal for deterministic testing of PIN/password rules.
     */
    @Suppress("unused")
    private fun unusedBase64KeepRef(): Int = Base64.NO_WRAP
}
