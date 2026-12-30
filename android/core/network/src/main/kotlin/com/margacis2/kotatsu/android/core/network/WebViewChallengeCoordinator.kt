package com.margacis2.kotatsu.android.core.network

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl
import java.util.concurrent.ConcurrentHashMap

data class WebViewChallengeRequest(
    val id: String,
    val url: String,
    val host: String,
    val userAgent: String,
    val deferred: CompletableDeferred<Boolean>
)

/**
 * Coordinates automatic passive JS-cookie WebView checks and optional interactive user WebView
 * verification dialogs when manga sites return Cloudflare / CAPTCHA challenges.
 *
 * Strictly complies with safety policies: never attempts to automate, click, or solve human
 * CAPTCHAs/checkboxes programmatically; if passive browser cookie/JS check does not clear within
 * a short window, presents the real page to the user in a visible interactive WebView dialog.
 */
object WebViewChallengeCoordinator {
    private val _activeChallenge = MutableStateFlow<WebViewChallengeRequest?>(null)
    val activeChallenge: StateFlow<WebViewChallengeRequest?> = _activeChallenge.asStateFlow()

    private val hostLocks = ConcurrentHashMap<String, Any>()
    private val lastAttemptByHost = ConcurrentHashMap<String, Long>()

    private fun looksLikeChallengeHtml(titleOrHtml: String): Boolean {
        val low = titleOrHtml.lowercase()
        return "just a moment" in low ||
            "attention required" in low ||
            "checking your browser" in low ||
            "cf-chl-" in low ||
            "challenge-platform" in low ||
            "hcaptcha" in low ||
            "recaptcha" in low ||
            "turnstile" in low ||
            "verify you are human" in low
    }

    fun syncCookiesFromWebView(url: String, userAgent: String, onCookies: (String, String) -> Unit): Boolean {
        val raw = runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull().orEmpty().trim()
        if (raw.isBlank()) return false
        onCookies(raw, userAgent)
        return raw.contains("cf_clearance") || raw.contains("cf_chl") || raw.length >= 16
    }

    fun completeInteractiveChallenge(requestId: String, url: String, userAgent: String, succeeded: Boolean, onCookies: (String, String) -> Unit) {
        val cur = _activeChallenge.value ?: return
        if (cur.id != requestId) return
        if (succeeded) {
            runCatching { CookieManager.getInstance().flush() }
            syncCookiesFromWebView(url.ifBlank { cur.url }, userAgent.ifBlank { cur.userAgent }, onCookies)
        }
        _activeChallenge.value = null
        if (!cur.deferred.isCompleted) {
            cur.deferred.complete(succeeded)
        }
    }

    fun attemptResolveBlocking(
        context: Context,
        targetUrl: HttpUrl,
        userAgent: String,
        allowInteractiveUi: Boolean,
        onCookiesCaptured: (rawCookieHeader: String, effectiveUa: String) -> Unit
    ): Boolean {
        val urlStr = targetUrl.toString()
        val host = targetUrl.host.lowercase()
        val lock = hostLocks.computeIfAbsent(host) { Any() }
        synchronized(lock) {
            val now = System.currentTimeMillis()
            val prevAttempt = lastAttemptByHost[host] ?: 0L
            // Avoid hammering WebView repeatedly within 12 seconds for the same host
            if (now - prevAttempt < 12_000L) {
                return syncCookiesFromWebView(urlStr, userAgent, onCookiesCaptured)
            }
            lastAttemptByHost[host] = now

            // 1. Passive offscreen WebView pass (handles automatic JS cookie checks cleanly)
            val autoCleared = runCatching {
                runBlocking {
                    tryPassiveOffscreenClearance(context.applicationContext, urlStr, userAgent, onCookiesCaptured)
                }
            }.getOrDefault(false)
            if (autoCleared) return true

            // 2. If interactive CAPTCHA / human challenge is needed and app UI is active, show real WebView to user
            if (!allowInteractiveUi) return false
            return runCatching {
                runBlocking {
                    withTimeoutOrNull(90_000L) {
                        val deferred = CompletableDeferred<Boolean>()
                        _activeChallenge.value = WebViewChallengeRequest(
                            id = "chl_${System.currentTimeMillis()}",
                            url = urlStr,
                            host = host,
                            userAgent = userAgent,
                            deferred = deferred
                        )
                        try {
                            deferred.await()
                        } finally {
                            if (_activeChallenge.value?.deferred === deferred) {
                                _activeChallenge.value = null
                            }
                        }
                    } ?: false
                }
            }.getOrDefault(false)
        }
    }

    private suspend fun tryPassiveOffscreenClearance(
        appCtx: Context,
        urlStr: String,
        userAgent: String,
        onCookiesCaptured: (String, String) -> Unit
    ): Boolean = withTimeoutOrNull(7_000L) {
        withContext(Dispatchers.Main) {
            var wv: WebView? = null
            var effectiveUa = userAgent
            var pageLoaded = false
            try {
                CookieManager.getInstance().setAcceptCookie(true)
                wv = WebView(appCtx).apply {
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.userAgentString = userAgent
                    effectiveUa = settings.userAgentString ?: userAgent
                    webViewClient = object : WebViewClient() {
                        override fun onPageFinished(view: WebView?, url: String?) {
                            pageLoaded = true
                        }
                    }
                    loadUrl(urlStr)
                }
                val deadline = System.currentTimeMillis() + 6_200L
                while (System.currentTimeMillis() < deadline) {
                    delay(450L)
                    val cookies = runCatching { CookieManager.getInstance().getCookie(urlStr) }.getOrNull().orEmpty()
                    if (cookies.contains("cf_clearance=")) {
                        runCatching { CookieManager.getInstance().flush() }
                        onCookiesCaptured(cookies, effectiveUa)
                        return@withContext true
                    }
                    if (pageLoaded) {
                        val snippet = CompletableDeferred<String>()
                        wv.evaluateJavascript("(document.title + ' ' + (document.body ? document.body.innerText.slice(0, 300) : ''))") {
                            snippet.complete(it.orEmpty())
                        }
                        val text = withTimeoutOrNull(600L) { snippet.await() }.orEmpty()
                        if (text.isNotBlank() && !looksLikeChallengeHtml(text) && cookies.isNotBlank()) {
                            runCatching { CookieManager.getInstance().flush() }
                            onCookiesCaptured(cookies, effectiveUa)
                            return@withContext true
                        }
                    }
                }
                false
            } finally {
                val toDestroy = wv
                wv = null
                Handler(Looper.getMainLooper()).post {
                    runCatching { toDestroy?.stopLoading() }
                    runCatching { toDestroy?.destroy() }
                }
            }
        }
    } ?: false
}
