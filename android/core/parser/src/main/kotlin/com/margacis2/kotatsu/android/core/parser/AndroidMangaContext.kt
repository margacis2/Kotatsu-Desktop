package com.margacis2.kotatsu.android.core.parser

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import com.margacis2.kotatsu.android.core.network.AndroidNetworkStack
import com.margacis2.kotatsu.android.core.network.NetworkSecurityValidator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.CookieJar
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.koitharu.kotatsu.parsers.DirectParsersAccess
import org.koitharu.kotatsu.parsers.InternalParsersApi
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.ParsersBundle
import org.koitharu.kotatsu.parsers.bitmap.Bitmap
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.config.MangaSourceConfig
import org.koitharu.kotatsu.parsers.core.ParsersBundleImpl
import org.koitharu.kotatsu.parsers.model.MangaSource
import java.io.ByteArrayOutputStream
import kotlin.coroutines.resume

class AndroidBitmapWrapper(
    val bitmap: android.graphics.Bitmap
) : Bitmap {
    override val width: Int get() = bitmap.width
    override val height: Int get() = bitmap.height

    override fun drawBitmap(
        sourceBitmap: Bitmap,
        src: org.koitharu.kotatsu.parsers.bitmap.Rect,
        dst: org.koitharu.kotatsu.parsers.bitmap.Rect
    ) {
        val androidSrc = (sourceBitmap as? AndroidBitmapWrapper)?.bitmap ?: return
        val canvas = Canvas(bitmap)
        canvas.drawBitmap(
            androidSrc,
            Rect(src.left, src.top, src.right, src.bottom),
            Rect(dst.left, dst.top, dst.right, dst.bottom),
            null
        )
    }
}

class AndroidMangaContext(
    private val context: Context,
    private val networkStack: AndroidNetworkStack
) : MangaLoaderContext() {

    private var customUserAgent: String =
        "Mozilla/5.0 (Linux; Android 15; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    override val httpClient: OkHttpClient
        get() = networkStack.okHttpClient

    override val cookieJar: CookieJar
        get() = networkStack.cookieJar

    @OptIn(InternalParsersApi::class, DirectParsersAccess::class)
    override val parsers: ParsersBundle = ParsersBundleImpl

    fun updateDefaultUserAgent(ua: String) {
        if (ua.isNotBlank()) customUserAgent = ua.trim()
    }

    override fun getDefaultUserAgent(): String = customUserAgent

    private val domainOverrides = mapOf(
        "TOPCOMICPORNO" to "topcomicporno.com"
    )

    override fun getConfig(source: MangaSource): MangaSourceConfig = object : MangaSourceConfig {
        @Suppress("UNCHECKED_CAST")
        override fun <T> get(key: ConfigKey<T>): T {
            if (key is ConfigKey.Domain) {
                domainOverrides[source.name]?.let { return it as T }
            }
            return key.defaultValue
        }
    }

    override fun encodeBase64(data: ByteArray): String =
        Base64.encodeToString(data, Base64.NO_WRAP)

    override fun decodeBase64(data: String): ByteArray =
        Base64.decode(data, Base64.DEFAULT)

    override suspend fun evaluateJs(script: String): String? =
        evaluateJs("", script, 10_000L)

    override suspend fun evaluateJs(baseUrl: String, script: String, timeout: Long): String? {
        val boundedTimeout = timeout.coerceIn(1_500L, 25_000L)
        return withTimeoutOrNull(boundedTimeout) {
            withContext(Dispatchers.Main) {
                suspendCancellableCoroutine { cont ->
                    var webView: WebView? = null
                    val cleanupAndResume = { result: String? ->
                        Handler(Looper.getMainLooper()).post {
                            runCatching { webView?.stopLoading() }
                            runCatching { webView?.destroy() }
                            webView = null
                        }
                        if (cont.isActive) cont.resume(result)
                    }
                    try {
                        if (baseUrl.isNotBlank()) {
                            NetworkSecurityValidator.validateRemoteUrlString(baseUrl, allowPrivateLan = false)
                        }
                        val wv = WebView(context.applicationContext)
                        webView = wv
                        wv.settings.javaScriptEnabled = true
                        wv.settings.domStorageEnabled = true
                        wv.settings.allowFileAccess = false
                        wv.settings.allowContentAccess = false
                        @Suppress("DEPRECATION")
                        wv.settings.allowFileAccessFromFileURLs = false
                        @Suppress("DEPRECATION")
                        wv.settings.allowUniversalAccessFromFileURLs = false
                        wv.settings.setGeolocationEnabled(false)
                        wv.settings.userAgentString = customUserAgent
                        cont.invokeOnCancellation {
                            Handler(Looper.getMainLooper()).post {
                                runCatching { wv.destroy() }
                            }
                        }
                        if (baseUrl.isBlank()) {
                            wv.evaluateJavascript(script) { value ->
                                val clean = value?.takeUnless { it == "null" }?.trim('"')
                                cleanupAndResume(clean)
                            }
                        } else {
                            wv.webViewClient = object : WebViewClient() {
                                private var evaluated = false
                                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                                    val target = request?.url?.toString().orEmpty()
                                    val allowed = runCatching {
                                        NetworkSecurityValidator.validateRemoteUrlString(target, allowPrivateLan = false)
                                    }.isSuccess
                                    return !allowed
                                }
                                override fun onPageFinished(view: WebView?, url: String?) {
                                    if (evaluated) return
                                    evaluated = true
                                    wv.evaluateJavascript(script) { value ->
                                        val clean = value?.takeUnless { it == "null" }?.trim('"')
                                        cleanupAndResume(clean)
                                    }
                                }
                            }
                            wv.loadUrl(baseUrl)
                        }
                    } catch (_: Throwable) {
                        cleanupAndResume(null)
                    }
                }
            }
        }
    }

    override fun createBitmap(width: Int, height: Int): Bitmap {
        val w = width.coerceAtLeast(1)
        val h = height.coerceAtLeast(1)
        val bmp = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
        return AndroidBitmapWrapper(bmp)
    }

    override fun redrawImageResponse(response: Response, redraw: (Bitmap) -> Bitmap): Response {
        val body = response.body
        val rawBytes = runCatching { body.bytes() }.getOrNull() ?: return response
        val decoded = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size)
        if (decoded == null) {
            return response.newBuilder()
                .body(rawBytes.toResponseBody(body.contentType()))
                .build()
        }
        return try {
            val wrapped = AndroidBitmapWrapper(decoded)
            val resultBitmap = (redraw(wrapped) as? AndroidBitmapWrapper)?.bitmap ?: decoded
            val baos = ByteArrayOutputStream()
            resultBitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 92, baos)
            val outBytes = baos.toByteArray()
            response.newBuilder()
                .body(outBytes.toResponseBody("image/jpeg".toMediaTypeOrNull()))
                .build()
        } finally {
            runCatching { if (!decoded.isRecycled) decoded.recycle() }
        }
    }
}
