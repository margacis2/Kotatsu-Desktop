package com.margacis2.kotatsu.android.core.network

import com.margacis2.kotatsu.companion.core.RemoteUrlSecurityValidator
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.InetAddress

/**
 * Validates remote manga / redirect URLs to prevent unsafe schemes (`file://`, `javascript:`,
 * `content://`), embedded credentials, and SSRF into private LAN / loopback / link-local
 * metadata addresses when accessing untrusted manga sources.
 */
object NetworkSecurityValidator {
    const val MAX_REMOTE_RESPONSE_BYTES = RemoteUrlSecurityValidator.MAX_REMOTE_RESPONSE_BYTES

    fun validateRemoteUrlString(rawUrl: String, allowPrivateLan: Boolean = false): HttpUrl {
        val parsed = rawUrl.trim().toHttpUrlOrNull()
            ?: throw SecurityException("Blocked malformed or non-HTTP(S) URL.")
        return validateRemoteHttpUrl(parsed, allowPrivateLan)
    }

    fun validateRemoteHttpUrl(url: HttpUrl, allowPrivateLan: Boolean = false): HttpUrl {
        RemoteUrlSecurityValidator.validateUri(url.toUri(), allowPrivateLan)
        return url
    }

    fun validateRemoteHttpUrlOrThrowIo(url: HttpUrl, allowPrivateLan: Boolean = false): HttpUrl {
        RemoteUrlSecurityValidator.validateUriOrThrowIo(url.toUri(), allowPrivateLan)
        return url
    }

    fun isDisallowedLocalHost(host: String): Boolean =
        RemoteUrlSecurityValidator.isDisallowedLocalHost(host)

    fun isPrivateOrLocalAddress(addr: InetAddress): Boolean =
        RemoteUrlSecurityValidator.isPrivateOrLocalAddress(addr)
}
