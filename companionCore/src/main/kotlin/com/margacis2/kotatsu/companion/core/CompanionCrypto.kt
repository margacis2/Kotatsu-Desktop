package com.margacis2.kotatsu.companion.core

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * Pure Java standard-library TLS certificate generator and pinned fingerprint validator.
 * Avoids JDK internal `sun.security.*` APIs and avoids heavy BouncyCastle dependencies so
 * Android APKs stay small while Windows <-> Android LAN traffic uses mutual cert-pinned TLS.
 */
object CompanionCrypto {
    private val secureRandom = SecureRandom()
    private val pairingAlphabet = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ"

    data class TlsIdentity(
        val privateKey: PrivateKey,
        val certificate: X509Certificate,
        val sha256Fingerprint: String
    ) {
        fun buildServerSslContext(): SSLContext {
            val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                load(null, null)
                setKeyEntry("companion", privateKey, CharArray(0), arrayOf(certificate))
            }
            val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
                init(ks, CharArray(0))
            }
            return SSLContext.getInstance("TLS").apply {
                init(kmf.keyManagers, null, secureRandom)
            }
        }
    }

    fun generateSecureTokenHex(numBytes: Int = 32): String {
        val bytes = ByteArray(numBytes)
        secureRandom.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    fun generateShortPairingCode(): String {
        val sb = StringBuilder(9)
        for (i in 0 until 8) {
            if (i == 4) sb.append('-')
            sb.append(pairingAlphabet[secureRandom.nextInt(pairingAlphabet.length)])
        }
        return sb.toString()
    }

    fun normalizePairingCode(raw: String): String =
        raw.trim().uppercase(Locale.US).replace("-", "").replace(" ", "")

    fun constantTimeEquals(a: String, b: String): Boolean {
        val ab = a.toByteArray(Charsets.UTF_8)
        val bb = b.toByteArray(Charsets.UTF_8)
        return MessageDigest.isEqual(ab, bb)
    }

    fun formatShortVerificationCode(certSha256: String): String {
        val clean = certSha256.trim().uppercase(Locale.US).replace(":", "").filter { it in '0'..'9' || it in 'A'..'F' }
        if (clean.length < 8) return "----"
        return "${clean.substring(0, 4)}-${clean.substring(4, 8)}"
    }

    fun generateEcdhP256KeyPair(): KeyPair {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"), secureRandom)
        return kpg.generateKeyPair()
    }

    /**
     * Derives a channel-bound 32-byte pairing key from ECDH P-256 shared secret,
     * the normalized 8-character pairing code (stretched with PBKDF2-HMAC-SHA256),
     * the server TLS certificate SHA-256 fingerprint, and a one-time server nonce.
     * Channel binding prevents MITM relay attacks and raises offline guessing cost.
     */
    fun deriveChannelBoundPairingKey(
        privateKey: PrivateKey,
        peerPublicKeyDerBase64: String,
        normalizedCode: String,
        serverCertSha256: String,
        challengeNonce: String
    ): ByteArray {
        val peerPubBytes = Base64.getDecoder().decode(peerPublicKeyDerBase64.trim())
        val peerPubKey = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(peerPubBytes))
        val ka = KeyAgreement.getInstance("ECDH")
        ka.init(privateKey)
        ka.doPhase(peerPubKey, true)
        val ecdhSecret = ka.generateSecret()

        val normFp = serverCertSha256.trim().lowercase(Locale.US).replace(":", "")
        val saltInput = "kotatsu-pair-v2|$normFp|$challengeNonce".toByteArray(Charsets.UTF_8)
        val salt = MessageDigest.getInstance("SHA-256").digest(
            saltInput + "|".toByteArray(Charsets.UTF_8) + ecdhSecret
        )
        val spec = PBEKeySpec(normalizedCode.toCharArray(), salt, 10_000, 256)
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    fun computePairingProofHmac(
        pairingKey: ByteArray,
        challengeId: String,
        deviceId: String,
        clientPublicKeyBase64: String,
        serverPublicKeyBase64: String,
        serverCertSha256: String,
        challengeNonce: String
    ): String {
        val normFp = serverCertSha256.trim().lowercase(Locale.US).replace(":", "")
        val transcript = listOf(
            "kotatsu-pair-v2",
            challengeId,
            deviceId,
            clientPublicKeyBase64,
            serverPublicKeyBase64,
            normFp,
            challengeNonce
        ).joinToString("|")
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(pairingKey, "HmacSHA256"))
        return Base64.getEncoder().encodeToString(mac.doFinal(transcript.toByteArray(Charsets.UTF_8)))
    }

    fun wrapSecretWithKey(key32: ByteArray, plaintext: String): String {
        val iv = ByteArray(12).also { secureRandom.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key32, "AES"), GCMParameterSpec(128, iv))
        val sealed = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        return "v2:${Base64.getEncoder().encodeToString(iv)}:${Base64.getEncoder().encodeToString(sealed)}"
    }

    fun unwrapSecretWithKey(key32: ByteArray, wrapped: String): String {
        val parts = wrapped.split(':')
        require(parts.size == 3 && parts[0] == "v2") { "Invalid encrypted token envelope." }
        val iv = Base64.getDecoder().decode(parts[1])
        val sealed = Base64.getDecoder().decode(parts[2])
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key32, "AES"), GCMParameterSpec(128, iv))
        return String(cipher.doFinal(sealed), Charsets.UTF_8)
    }

    fun certificateFingerprintSha256(cert: X509Certificate): String =
        MessageDigest.getInstance("SHA-256")
            .digest(cert.encoded)
            .joinToString("") { "%02x".format(it) }

    fun buildPinnedTrustManager(expectedSha256Fingerprint: String): X509TrustManager {
        val expectedNormalized = expectedSha256Fingerprint.trim().lowercase(Locale.US).replace(":", "")
        return object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                val leaf = chain?.firstOrNull()
                    ?: throw java.security.cert.CertificateException("Empty server certificate chain")
                leaf.checkValidity()
                val actual = certificateFingerprintSha256(leaf)
                if (!constantTimeEquals(actual, expectedNormalized)) {
                    throw java.security.cert.CertificateException(
                        "Pinned PC certificate mismatch (expected ${expectedNormalized.take(12)}..., got ${actual.take(12)}...)"
                    )
                }
            }
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
    }

    fun buildPinnedSslContext(expectedSha256Fingerprint: String): SSLContext {
        val tm = buildPinnedTrustManager(expectedSha256Fingerprint)
        return SSLContext.getInstance("TLS").apply {
            init(null, arrayOf<TrustManager>(tm), secureRandom)
        }
    }

    fun loadOrCreateIdentity(storageDir: File, commonName: String = "Kotatsu-Companion"): TlsIdentity {
        storageDir.mkdirs()
        val keyFile = File(storageDir, "companion_tls_key.pkcs8")
        val certFile = File(storageDir, "companion_tls_cert.der")

        if (keyFile.exists() && certFile.exists()) {
            val loaded = runCatching {
                val keyBytes = keyFile.readBytes()
                val certBytes = certFile.readBytes()
                val kf = KeyFactory.getInstance("EC")
                val priv = kf.generatePrivate(PKCS8EncodedKeySpec(keyBytes))
                val cf = CertificateFactory.getInstance("X.509")
                val cert = cf.generateCertificate(ByteArrayInputStream(certBytes)) as X509Certificate
                cert.checkValidity(Date(System.currentTimeMillis() + 7L * 86_400_000L))
                TlsIdentity(priv, cert, certificateFingerprintSha256(cert))
            }.getOrNull()
            if (loaded != null) return loaded
        }

        val generated = generateSelfSignedEcIdentity(commonName)
        keyFile.writeBytes(generated.privateKey.encoded)
        certFile.writeBytes(generated.certificate.encoded)
        return generated
    }

    fun generateSelfSignedEcIdentity(commonName: String = "Kotatsu-Companion"): TlsIdentity {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"), secureRandom)
        val kp = kpg.generateKeyPair()

        val now = System.currentTimeMillis()
        val notBefore = Date(now - 3_600_000L)
        val notAfter = Date(now + 10L * 365L * 86_400_000L)
        val serial = BigInteger(127, secureRandom).abs().max(BigInteger.ONE)

        val ecAlgOid = derOid(intArrayOf(1, 2, 840, 10045, 4, 3, 2)) // ecdsa-with-SHA256
        val sigAlgId = derSequence(ecAlgOid)
        val dn = buildCommonNameDn(commonName.ifBlank { "Kotatsu-Companion" })
        val validity = derSequence(derUtcTime(notBefore), derUtcTime(notAfter))

        // BasicConstraints cA=FALSE, KeyUsage digitalSignature+keyEncipherment
        val bcExt = derSequence(
            derOid(intArrayOf(2, 5, 29, 19)),
            byteArrayOf(0x01, 0x01, 0xFF.toByte()), // critical=true
            derOctetString(derSequence())
        )
        val extensions = derExplicitTag(3, derSequence(bcExt))

        val tbsCert = derSequence(
            derExplicitTag(0, derInteger(BigInteger.valueOf(2))), // v3
            derInteger(serial),
            sigAlgId,
            dn,
            validity,
            dn,
            kp.public.encoded,
            extensions
        )

        val sig = Signature.getInstance("SHA256withECDSA").apply {
            initSign(kp.private, secureRandom)
            update(tbsCert)
        }.sign()

        val fullCertDer = derSequence(tbsCert, sigAlgId, derBitString(sig))
        val cert = CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(fullCertDer)) as X509Certificate
        return TlsIdentity(kp.private, cert, certificateFingerprintSha256(cert))
    }

    private fun buildCommonNameDn(cn: String): ByteArray {
        val clean = cn.take(64)
        val atv = derSequence(
            derOid(intArrayOf(2, 5, 4, 3)),
            derUtf8String(clean)
        )
        val rdn = derSet(atv)
        return derSequence(rdn)
    }

    private fun derLength(len: Int): ByteArray {
        if (len < 0x80) return byteArrayOf(len.toByte())
        val bytes = mutableListOf<Byte>()
        var v = len
        while (v > 0) {
            bytes.add(0, (v and 0xFF).toByte())
            v = v ushr 8
        }
        return byteArrayOf((0x80 or bytes.size).toByte()) + bytes.toByteArray()
    }

    private fun derWrap(tag: Int, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(2 + content.size + 4)
        out.write(tag)
        out.write(derLength(content.size))
        out.write(content)
        return out.toByteArray()
    }

    private fun derSequence(vararg items: ByteArray): ByteArray {
        val body = ByteArrayOutputStream()
        items.forEach { body.write(it) }
        return derWrap(0x30, body.toByteArray())
    }

    private fun derSet(vararg items: ByteArray): ByteArray {
        val body = ByteArrayOutputStream()
        items.forEach { body.write(it) }
        return derWrap(0x31, body.toByteArray())
    }

    private fun derExplicitTag(tagNo: Int, content: ByteArray): ByteArray =
        derWrap(0xA0 or (tagNo and 0x1F), content)

    private fun derInteger(value: BigInteger): ByteArray =
        derWrap(0x02, value.toByteArray())

    private fun derOctetString(content: ByteArray): ByteArray =
        derWrap(0x04, content)

    private fun derUtf8String(text: String): ByteArray =
        derWrap(0x0C, text.toByteArray(Charsets.UTF_8))

    private fun derBitString(bytes: ByteArray): ByteArray =
        derWrap(0x03, byteArrayOf(0x00) + bytes)

    private fun derUtcTime(date: Date): ByteArray {
        val fmt = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        return derWrap(0x17, fmt.format(date).toByteArray(Charsets.US_ASCII))
    }

    private fun derOid(arcs: IntArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(arcs[0] * 40 + arcs[1])
        for (i in 2 until arcs.size) {
            var v = arcs[i]
            val buf = mutableListOf<Byte>()
            buf.add((v and 0x7F).toByte())
            v = v ushr 7
            while (v > 0) {
                buf.add(0, ((v and 0x7F) or 0x80).toByte())
                v = v ushr 7
            }
            buf.forEach { out.write(it.toInt()) }
        }
        return derWrap(0x06, out.toByteArray())
    }

    private val ENCRYPTED_MAGIC = byteArrayOf(
        'K'.code.toByte(), 'T'.code.toByte(), 'S'.code.toByte(), 'Y'.code.toByte(),
        'N'.code.toByte(), 'C'.code.toByte(), '1'.code.toByte(), 0
    )

    fun encryptAesGcm(plaintext: ByteArray, secret: String): ByteArray {
        require(secret.isNotBlank()) { "Encryption passphrase/secret cannot be empty." }
        val salt = ByteArray(16).also { secureRandom.nextBytes(it) }
        val iv = ByteArray(12).also { secureRandom.nextBytes(it) }
        val keySpec = deriveAesKey(secret, salt)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, keySpec, GCMParameterSpec(128, iv))
        val sealed = cipher.doFinal(plaintext)
        return ByteArrayOutputStream(ENCRYPTED_MAGIC.size + salt.size + iv.size + sealed.size).apply {
            write(ENCRYPTED_MAGIC)
            write(salt)
            write(iv)
            write(sealed)
        }.toByteArray()
    }

    fun decryptAesGcm(ciphertext: ByteArray, secret: String): ByteArray {
        require(secret.isNotBlank()) { "Decryption passphrase/secret cannot be empty." }
        val headerSize = ENCRYPTED_MAGIC.size + 16 + 12
        require(ciphertext.size > headerSize) { "Encrypted payload is invalid or truncated." }
        for (i in ENCRYPTED_MAGIC.indices) {
            require(ciphertext[i] == ENCRYPTED_MAGIC[i]) { "Unsupported encrypted sync format." }
        }
        val salt = ciphertext.copyOfRange(ENCRYPTED_MAGIC.size, ENCRYPTED_MAGIC.size + 16)
        val iv = ciphertext.copyOfRange(ENCRYPTED_MAGIC.size + 16, headerSize)
        val sealed = ciphertext.copyOfRange(headerSize, ciphertext.size)
        val keySpec = deriveAesKey(secret, salt)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, keySpec, GCMParameterSpec(128, iv))
        return cipher.doFinal(sealed)
    }

    private fun deriveAesKey(secret: String, salt: ByteArray): SecretKeySpec {
        val spec = PBEKeySpec(secret.toCharArray(), salt, 60_000, 256)
        val skf = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val keyBytes = skf.generateSecret(spec).encoded
        return SecretKeySpec(keyBytes, "AES")
    }
}
