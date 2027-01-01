package com.margacis2.kotatsu.ai.translation

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URI
import java.util.concurrent.TimeUnit

data class DesktopOnlineApiTestResult(
    val ok: Boolean,
    val statusCode: Int = 0,
    val message: String
)

/**
 * OpenAI-compatible / local Ollama HTTP translator for Kotatsu Desktop.
 * Handles endpoint normalization, explicit HTTP errors (400/401/403/429/5xx),
 * single transient retry on 429/502/503/504, and never logs API keys.
 */
object DesktopOnlineApiTranslator {

    private val json = Json { ignoreUnknownKeys = true }
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    private val client: OkHttpClient = com.margacis2.kotatsu.NetworkConfig.sharedBaseClient.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .callTimeout(75, TimeUnit.SECONDS)
        .build()

    fun normalizeEndpoint(raw: String): String {
        val trimmed = raw.trim().trimEnd('/')
        require(trimmed.isNotEmpty()) { "API endpoint URL is empty." }
        val uri = runCatching { URI(trimmed) }.getOrNull()
            ?: throw IllegalArgumentException("Invalid API endpoint URL: $trimmed")
        val scheme = uri.scheme?.lowercase()
        require(scheme == "http" || scheme == "https") {
            "API endpoint must start with http:// or https:// (got '$scheme')."
        }
        return when {
            trimmed.endsWith("/chat/completions", ignoreCase = true) -> trimmed
            trimmed.endsWith("/v1", ignoreCase = true) -> "$trimmed/chat/completions"
            trimmed.endsWith("/api", ignoreCase = true) -> trimmed
            else -> "$trimmed/v1/chat/completions"
        }
    }

    suspend fun testConnection(
        endpoint: String,
        model: String,
        apiKey: String
    ): DesktopOnlineApiTestResult = withContext(Dispatchers.IO) {
        val url = try {
            normalizeEndpoint(endpoint)
        } catch (e: Exception) {
            return@withContext DesktopOnlineApiTestResult(false, 0, e.message ?: "Invalid endpoint")
        }
        val payload = buildJsonObject {
            put("model", model.trim().ifEmpty { "gpt-4o-mini" })
            put("temperature", 0.0)
            put("max_tokens", 16)
            putJsonArray("messages") {
                add(buildJsonObject { put("role", "user"); put("content", "Reply with only: OK") })
            }
        }
        val res = executeWithRetry(url, apiKey.trim(), payload.toString())
        res.fold(
            onSuccess = { (code, body) ->
                val content = extractAssistantContent(body)
                if (content.isNullOrBlank()) {
                    DesktopOnlineApiTestResult(false, code, "Endpoint responded HTTP $code but returned unexpected JSON (missing choices[0].message.content).")
                } else {
                    DesktopOnlineApiTestResult(true, code, "Connected (HTTP $code): \"${content.take(40)}\"")
                }
            },
            onFailure = { err ->
                DesktopOnlineApiTestResult(false, 0, err.message ?: "Connection failed")
            }
        )
    }

    suspend fun translateBatch(
        items: List<Pair<Int, String>>,
        sourceLanguage: String,
        endpoint: String,
        model: String,
        apiKey: String,
        targetLanguage: String = "en"
    ): Result<Map<Int, String>> = withContext(Dispatchers.IO) {
        runCatching {
            if (items.isEmpty()) return@runCatching emptyMap()
            val url = normalizeEndpoint(endpoint)
            val normTarget = targetLanguage.trim().lowercase().ifBlank { "en" }
            val targetName = when (normTarget) {
                "es" -> "Spanish"
                "fr" -> "French"
                "de" -> "German"
                "pt" -> "Portuguese"
                "id" -> "Indonesian"
                "ru" -> "Russian"
                "ar" -> "Arabic"
                else -> "English"
            }
            val linesPayload = buildJsonObject {
                put("sourceLanguage", sourceLanguage)
                put("targetLanguage", normTarget)
                putJsonArray("items") {
                    items.forEach { (idx, txt) ->
                        add(buildJsonObject {
                            put("index", idx)
                            put("text", txt)
                        })
                    }
                }
            }
            val body = buildJsonObject {
                put("model", model.trim().ifEmpty { "gpt-4o-mini" })
                put("temperature", 0.2)
                putJsonArray("messages") {
                    add(buildJsonObject {
                        put("role", "system")
                        put("content", "You are a professional manga translator. Translate each speech bubble into natural, concise $targetName preserving speaker tone and names. Return ONLY valid JSON: {\"translations\":[{\"index\":0,\"text\":\"...\"}]}")
                    })
                    add(buildJsonObject {
                        put("role", "user")
                        put("content", linesPayload.toString())
                    })
                }
            }
            val (_, respBody) = executeWithRetry(url, apiKey.trim(), body.toString()).getOrThrow()
            val content = extractAssistantContent(respBody)
                ?: error("Unexpected API response: missing choices[0].message.content")
            parseTranslationsJson(content, items.map { it.first })
        }
    }

    private suspend fun executeWithRetry(url: String, apiKey: String, jsonBody: String): Result<Pair<Int, String>> {
        var attempt = 0
        while (attempt < 2) {
            attempt++
            val req = Request.Builder()
                .url(url)
                .post(jsonBody.toRequestBody(jsonMedia))
                .apply {
                    if (apiKey.isNotBlank()) header("Authorization", "Bearer $apiKey")
                }
                .build()
            val resp = try {
                client.newCall(req).execute()
            } catch (e: Exception) {
                return Result.failure(IllegalStateException("Network error calling $url: ${e.message ?: "connection failed"}"))
            }
            resp.use { r ->
                val code = r.code
                val text = r.body.string()
                if (code in 200..299) return Result.success(code to text)
                val transient = code == 429 || code == 502 || code == 503 || code == 504
                if (transient && attempt < 2) {
                    delay(850L)
                } else {
                    val detail = extractErrorMessage(text)
                    val msg = when (code) {
                        400 -> "Bad request (HTTP 400): $detail"
                        401 -> "Authentication failed (HTTP 401). Check your API key. $detail"
                        403 -> "Access forbidden (HTTP 403): $detail"
                        429 -> "Rate limited (HTTP 429): $detail"
                        in 500..599 -> "Server error (HTTP $code): $detail"
                        else -> "HTTP $code: $detail"
                    }.trim()
                    return Result.failure(IllegalStateException(msg))
                }
            }
        }
        return Result.failure(IllegalStateException("Request failed after retry"))
    }

    private fun extractAssistantContent(body: String): String? = runCatching {
        val root = json.parseToJsonElement(body).jsonObject
        val choices = root["choices"]?.jsonArray ?: return null
        if (choices.isEmpty()) return null
        choices[0].jsonObject["message"]?.jsonObject?.get("content")?.jsonPrimitive?.contentOrNull
    }.getOrNull()

    private fun extractErrorMessage(body: String): String = runCatching {
        val root = json.parseToJsonElement(body).jsonObject
        (root["error"] as? JsonObject)?.get("message")?.jsonPrimitive?.contentOrNull
            ?: root["error"]?.jsonPrimitive?.contentOrNull
            ?: root["message"]?.jsonPrimitive?.contentOrNull
            ?: ""
    }.getOrDefault(body.take(180))

    internal fun parseTranslationsJson(rawContent: String, fallbackIndices: List<Int>): Map<Int, String> {
        val cleaned = rawContent
            .replace(Regex("^```(?:json)?\\s*", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\s*```$"), "")
            .trim()
        val start = cleaned.indexOf('{')
        val end = cleaned.lastIndexOf('}')
        val slice = if (start >= 0 && end > start) cleaned.substring(start, end + 1) else cleaned
        val obj = runCatching { json.parseToJsonElement(slice).jsonObject }.getOrNull()
            ?: error("API returned malformed JSON translation payload.")
        val arr = obj["translations"]?.jsonArray
            ?: error("API JSON missing 'translations' array.")
        val map = LinkedHashMap<Int, String>()
        for ((pos, el) in arr.withIndex()) {
            val item = el.jsonObject
            val idx = item["index"]?.jsonPrimitive?.intOrNull ?: fallbackIndices.getOrNull(pos) ?: continue
            val txt = item["text"]?.jsonPrimitive?.contentOrNull?.trim() ?: continue
            if (txt.isNotEmpty()) map[idx] = txt
        }
        return map
    }
}
