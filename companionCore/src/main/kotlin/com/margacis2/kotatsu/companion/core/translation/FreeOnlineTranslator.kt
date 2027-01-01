package com.margacis2.kotatsu.companion.core.translation

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder
import java.util.Locale

enum class FreeOnlineProvider(val id: String, val label: String) {
    GOOGLE_FREE("GOOGLE_FREE", "Google Translate (Free)"),
    LINGVA("LINGVA", "Lingva / Libre Mirror (Free)"),
    MYMEMORY("MYMEMORY", "MyMemory Public API (Free)")
}

/**
 * Shared keyless online translator used by both Windows Desktop and Android Companion
 * to translate locally OCR-extracted dialogue text when Free Online mode is enabled.
 */
object FreeOnlineTranslator {
    private val json = Json { ignoreUnknownKeys = true }

    fun normalizeLang(code: String): String {
        val c = code.trim().lowercase(Locale.US)
        return when {
            c.isBlank() || c == "auto" -> "auto"
            c == "jp" || c == "jpn" || c.startsWith("ja") -> "ja"
            c == "kr" || c == "kor" || c.startsWith("ko") -> "ko"
            c == "zh-hant" || c == "zh-tw" || c == "zh_hk" || c == "cht" -> "zh-TW"
            c == "zh-hans" || c == "zh-cn" || c == "zho" || c.startsWith("zh") -> "zh-CN"
            else -> c
        }
    }

    fun translateBatch(
        items: List<Pair<Int, String>>,
        sourceLanguage: String,
        targetLanguage: String = "en",
        preferredProviderId: String = FreeOnlineProvider.GOOGLE_FREE.id
    ): Result<Pair<String, Map<Int, String>>> = runCatching {
        if (items.isEmpty()) return@runCatching ("free_none" to emptyMap())
        val sl = normalizeLang(sourceLanguage)
        val tl = normalizeLang(targetLanguage).takeIf { it != "auto" } ?: "en"
        val cleanItems = items.map { it.first to it.second.trim() }.filter { it.second.isNotBlank() }
        if (cleanItems.isEmpty()) return@runCatching ("free_none" to emptyMap())

        val preferred = runCatching { FreeOnlineProvider.valueOf(preferredProviderId.uppercase(Locale.US)) }
            .getOrDefault(FreeOnlineProvider.GOOGLE_FREE)
        val order = (listOf(preferred) + FreeOnlineProvider.entries.filter { it != preferred })

        var lastError: Throwable? = null
        for (provider in order) {
            val res = runCatching {
                translateWithProvider(cleanItems, sl, tl, provider)
            }
            if (res.isSuccess) {
                val map = res.getOrThrow()
                if (map.isNotEmpty()) {
                    return@runCatching ("free_${provider.id.lowercase(Locale.US)}" to map)
                }
            } else {
                lastError = res.exceptionOrNull()
            }
        }
        throw (lastError ?: IllegalStateException("All free online translators failed."))
    }

    private fun translateWithProvider(
        items: List<Pair<Int, String>>,
        sl: String,
        tl: String,
        provider: FreeOnlineProvider
    ): Map<Int, String> {
        val out = LinkedHashMap<Int, String>(items.size)
        if (items.size > 1 && items.sumOf { it.second.length } < 1400) {
            val sepToken = "KTXSEP91"
            val joined = items.joinToString("\n$sepToken\n") { it.second }
            val batchTranslated = translateSingle(joined, sl, tl, provider)
            val split = batchTranslated.split(Regex("\\s*$sepToken\\s*", RegexOption.IGNORE_CASE))
                .map { it.trim() }
            if (split.size == items.size && split.none { it.isBlank() }) {
                items.forEachIndexed { idx, (regIdx, _) -> out[regIdx] = split[idx] }
                return out
            }
        }
        for ((regIdx, text) in items) {
            out[regIdx] = translateSingle(text, sl, tl, provider).ifBlank { text }
        }
        return out
    }

    fun translateSingle(
        text: String,
        sourceLang: String,
        targetLang: String,
        provider: FreeOnlineProvider
    ): String {
        val clean = text.trim()
        if (clean.isEmpty()) return ""
        return when (provider) {
            FreeOnlineProvider.GOOGLE_FREE -> callGoogleGtx(clean, sourceLang, targetLang)
            FreeOnlineProvider.LINGVA -> callLingva(clean, sourceLang, targetLang)
            FreeOnlineProvider.MYMEMORY -> callMyMemory(clean, sourceLang, targetLang)
        }
    }

    private fun callGoogleGtx(text: String, sl: String, tl: String): String {
        val enc = URLEncoder.encode(text, "UTF-8")
        val url = "https://translate.googleapis.com/translate_a/single?client=gtx&sl=$sl&tl=$tl&dt=t&q=$enc"
        val body = httpGet(url)
        val root = json.parseToJsonElement(body).jsonArray
        val sentences = root.firstOrNull()?.jsonArray ?: error("Unexpected Google GTX response")
        val sb = StringBuilder()
        for (seg in sentences) {
            val part = seg.jsonArray.firstOrNull()?.jsonPrimitive?.contentOrNull ?: continue
            sb.append(part)
        }
        val out = sb.toString().trim()
        require(out.isNotEmpty()) { "Google GTX returned empty translation" }
        return out
    }

    private fun callLingva(text: String, sl: String, tl: String): String {
        val lingvaSl = if (sl == "zh-TW") "zh_HANT" else if (sl == "zh-CN") "zh" else sl
        val lingvaTl = if (tl == "zh-TW") "zh_HANT" else if (tl == "zh-CN") "zh" else tl
        val enc = URLEncoder.encode(text, "UTF-8").replace("+", "%20")
        val mirrors = listOf(
            "https://lingva.ml/api/v1/$lingvaSl/$lingvaTl/$enc",
            "https://lingva.thedaviddelta.com/api/v1/$lingvaSl/$lingvaTl/$enc"
        )
        var lastErr: Throwable? = null
        for (u in mirrors) {
            val attempt = runCatching {
                val body = httpGet(u)
                val obj = json.parseToJsonElement(body).jsonObject
                val tr = obj["translation"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                require(tr.isNotEmpty()) { "Lingva returned empty translation" }
                tr
            }
            if (attempt.isSuccess) return attempt.getOrThrow()
            lastErr = attempt.exceptionOrNull()
        }
        throw (lastErr ?: IllegalStateException("Lingva mirrors unavailable"))
    }

    private fun callMyMemory(text: String, sl: String, tl: String): String {
        val mmSl = when (sl) {
            "auto" -> "ja"
            "zh-CN" -> "zh-CN"
            "zh-TW" -> "zh-TW"
            else -> sl
        }
        val enc = URLEncoder.encode(text, "UTF-8")
        val url = "https://api.mymemory.translated.net/get?q=$enc&langpair=$mmSl|$tl"
        val body = httpGet(url)
        val obj = json.parseToJsonElement(body).jsonObject
        val status = obj["responseStatus"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 200
        if (status != 200) error("MyMemory HTTP/status $status")
        val tr = obj["responseData"]?.jsonObject?.get("translatedText")?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        require(tr.isNotEmpty()) { "MyMemory returned empty translation" }
        return tr
    }

    private fun httpGet(url: String): String {
        val conn = (URI(url).toURL().openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 8_000
            readTimeout = 12_000
            setRequestProperty("User-Agent", "Mozilla/5.0 Kotatsu-Redo/1.0")
            setRequestProperty("Accept", "application/json")
        }
        return try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) error("Free translator HTTP $code: ${text.take(120)}")
            text
        } finally {
            conn.disconnect()
        }
    }
}
