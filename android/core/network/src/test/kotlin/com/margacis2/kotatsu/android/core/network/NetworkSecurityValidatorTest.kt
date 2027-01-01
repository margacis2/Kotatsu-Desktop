package com.margacis2.kotatsu.android.core.network

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class NetworkSecurityValidatorTest {

    @Test
    fun remoteUrlValidation_allowsPublicHttpAndHttps() {
        val url = NetworkSecurityValidator.validateRemoteUrlString("https://api.mangadex.org/manga")
        assertEquals("api.mangadex.org", url.host)
        val http = NetworkSecurityValidator.validateRemoteUrlString("http://example.com/page/1.jpg")
        assertEquals("example.com", http.host)
    }

    @Test
    fun remoteUrlValidation_blocksUnsafeSchemesCredentialsAndMalformedUrls() {
        assertFailsWith<SecurityException> {
            NetworkSecurityValidator.validateRemoteUrlString("file:///data/data/com.margacis2/kotatsu.db")
        }
        assertFailsWith<SecurityException> {
            NetworkSecurityValidator.validateRemoteUrlString("javascript:alert(1)")
        }
        assertFailsWith<SecurityException> {
            NetworkSecurityValidator.validateRemoteUrlString("content://com.android.providers/secrets")
        }
        assertFailsWith<SecurityException> {
            NetworkSecurityValidator.validateRemoteUrlString("https://user:secret@example.com/manga")
        }
        assertFailsWith<SecurityException> {
            NetworkSecurityValidator.validateRemoteUrlString("not a url")
        }
    }

    @Test
    fun remoteUrlValidation_blocksSsrfToLocalAndMetadataAddresses() {
        val blocked = listOf(
            "http://127.0.0.1:8443/api/v1/status",
            "https://localhost:8780/health",
            "http://169.254.169.254/latest/meta-data/",
            "http://192.168.1.1/admin",
            "http://10.0.0.5:8080/internal",
            "http://172.16.0.10/secret",
            "http://[::1]:8443/status"
        )
        blocked.forEach { target ->
            assertFailsWith<SecurityException>("Expected $target to be blocked") {
                NetworkSecurityValidator.validateRemoteUrlString(target, allowPrivateLan = false)
            }
        }
    }

    @Test
    fun sharedPoolClient_hasNoSsrfInterceptorsSoCompanionLanProbesWork() {
        // Untrusted manga traffic goes through AndroidNetworkStack.okHttpClient (SSRF-enforced),
        // whereas LAN Companion clients derive from sharedPoolClient (0 interceptors).
        kotlin.test.assertTrue(AndroidNetworkStack.sharedPoolClient.interceptors.isEmpty())
        kotlin.test.assertTrue(AndroidNetworkStack.sharedPoolClient.networkInterceptors.isEmpty())
    }

    @Test
    fun blockedException_extendsIoExceptionForOkHttpDispatcherSafety() {
        val ex = com.margacis2.kotatsu.companion.core.RemoteUrlSecurityValidator.NetworkSecurityBlockedException(
            "Blocked excessive HTTP redirects.",
            SecurityException("inner")
        )
        kotlin.test.assertTrue(ex is java.io.IOException)
        assertEquals("Blocked excessive HTTP redirects.", ex.message)
    }
}
