package com.margacis2.kotatsu.android.core.network

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class InAppBrowserRequest(
    val id: String,
    val url: String,
    val title: String
)

/**
 * Coordinates opening manga pages and source websites inside the built-in WebView browser
 * with shared cookie/User-Agent session sync and an external browser handoff option.
 */
object InAppBrowserCoordinator {
    private val _activeRequest = MutableStateFlow<InAppBrowserRequest?>(null)
    val activeRequest: StateFlow<InAppBrowserRequest?> = _activeRequest.asStateFlow()

    fun open(url: String, title: String = "In-App Browser"): Result<Unit> = runCatching {
        NetworkSecurityValidator.validateRemoteUrlString(url, allowPrivateLan = false)
        _activeRequest.value = InAppBrowserRequest(
            id = "br_${System.currentTimeMillis()}",
            url = url,
            title = title.ifBlank { "In-App Browser" }
        )
    }

    fun dismiss() {
        _activeRequest.value = null
    }
}
