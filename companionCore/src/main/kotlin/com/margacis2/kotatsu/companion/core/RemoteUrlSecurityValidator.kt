package com.margacis2.kotatsu.companion.core

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI

/**
 * Shared HTTP/HTTPS URL, redirect, embedded-credential, and SSRF validation helper
 * protecting both Android (`AndroidNetworkStack`) and Windows Desktop (`MangaService`)
 * from unsafe schemes and private/loopback/link-local/CGNAT network access.
 */
object RemoteUrlSecurityValidator {
    const val MAX_REMOTE_RESPONSE_BYTES = 64L * 1024L * 1024L

    /**
     * IOException subclass for security policy blocks inside OkHttp interceptors.
     * OkHttp's async `enqueue()` dispatcher only catches `IOException` and crashes the
     * process on unchecked `RuntimeException`s (such as bare `SecurityException`).
     */
    class NetworkSecurityBlockedException(
        message: String,
        cause: Throwable? = null
    ) : java.io.IOException(message, cause)

    fun validateUriOrThrowIo(uri: URI, allowPrivateLan: Boolean = false) {
        try {
            validateUri(uri, allowPrivateLan)
        } catch (sec: SecurityException) {
            throw NetworkSecurityBlockedException(
                sec.message ?: "Blocked by network security policy.",
                sec
            )
        }
    }

    fun validateUrlString(rawUrl: String, allowPrivateLan: Boolean = false): URI {
        val trimmed = rawUrl.trim()
        val uri = runCatching { URI(trimmed) }.getOrNull()
            ?: throw SecurityException("Blocked malformed or non-HTTP(S) URL.")
        validateUri(uri, allowPrivateLan)
        return uri
    }

    fun validateUri(uri: URI, allowPrivateLan: Boolean = false) {
        val scheme = uri.scheme?.lowercase().orEmpty()
        if (scheme != "http" && scheme != "https") {
            throw SecurityException("Blocked unsafe URL scheme '$scheme'.")
        }
        if (!uri.rawUserInfo.isNullOrEmpty()) {
            throw SecurityException("Blocked URL containing embedded credentials.")
        }
        val host = uri.host?.trim()?.lowercase().orEmpty()
        if (host.isBlank()) {
            throw SecurityException("Blocked URL with blank host.")
        }
        if (!allowPrivateLan) {
            if (isDisallowedLocalHost(host)) {
                throw SecurityException("Blocked untrusted access to local/private host '$host'.")
            }
            val parsedIp = runCatching { InetAddress.getByName(host) }.getOrNull()
            if (parsedIp != null && isPrivateOrLocalAddress(parsedIp)) {
                throw SecurityException("Blocked untrusted access to private/local IP address.")
            }
        }
    }

    fun isDisallowedLocalHost(host: String): Boolean {
        val h = host.trim().lowercase().trim('[', ']')
        return h == "localhost" || h.endsWith(".localhost") || h.endsWith(".local")
    }

    fun isPrivateOrLocalAddress(addr: InetAddress): Boolean {
        if (addr.isAnyLocalAddress || addr.isLoopbackAddress || addr.isLinkLocalAddress ||
            addr.isSiteLocalAddress || addr.isMulticastAddress
        ) {
            return true
        }
        if (addr is Inet4Address) {
            val b = addr.address
            val first = b[0].toInt() and 0xFF
            val second = b[1].toInt() and 0xFF
            if (first == 0) return true
            if (first == 100 && second in 64..127) return true
            if (first == 169 && second == 254) return true
        } else if (addr is Inet6Address) {
            val b = addr.address
            if ((b[0].toInt() and 0xFE) == 0xFC) return true
        }
        return false
    }

    /**
     * Allows only external HTTP(S) cover URLs (no embedded credentials, no `file://`,
     * no UNC `\\` paths, and no scripting schemes) for synced remote manga metadata.
     */
    fun sanitizeSyncedCoverUrl(rawUrl: String?): String? {
        val trimmed = rawUrl?.trim().orEmpty()
        if (trimmed.isBlank()) return null
        if (trimmed.startsWith("\\\\") || trimmed.startsWith("//")) return null
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase().orEmpty()
        if (scheme != "http" && scheme != "https") return null
        if (!uri.rawUserInfo.isNullOrEmpty()) return null
        if (uri.host.isNullOrBlank()) return null
        return trimmed
    }

    /**
     * Sanitizes synced manga navigation URLs: allows `http://`, `https://`, internal
     * `local://` CBZ URIs, or scheme-less parser paths (e.g. `/manga/123`), while
     * blocking `file:`, `javascript:`, `smb:`, `data:`, `content:`, and UNC paths.
     */
    fun sanitizeSyncedNavigationUrl(rawUrl: String?): String {
        val trimmed = rawUrl?.trim().orEmpty()
        if (trimmed.isBlank()) return ""
        if (trimmed.startsWith("\\\\") || trimmed.startsWith("//")) return ""
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return ""
        val scheme = uri.scheme?.lowercase()
        if (scheme.isNullOrBlank()) {
            return if (trimmed.contains('\u0000')) "" else trimmed
        }
        if (scheme == "local") return trimmed
        if ((scheme == "http" || scheme == "https") && uri.rawUserInfo.isNullOrEmpty() && !uri.host.isNullOrBlank()) {
            return trimmed
        }
        return ""
    }
}
