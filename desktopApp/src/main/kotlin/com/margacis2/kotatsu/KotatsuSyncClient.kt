package com.margacis2.kotatsu

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

data class KotatsuSyncSummary(
    val favoritesSynced: Int,
    val categoriesSynced: Int,
    val historySynced: Int
)

object KotatsuSyncClient {

    private val client = NetworkConfig.sharedBaseClient.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private fun normalizeServerUrl(raw: String): String {
        val trimmed = raw.trim().trimEnd('/')
        if (trimmed.isBlank()) return "https://kotatsuredo.app"
        return if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) trimmed
        else "https://$trimmed"
    }

    /**
     * Authenticates (or registers, if enabled on the server) via POST {serverUrl}/auth
     * and returns the JWT bearer token.
     */
    suspend fun authenticate(
        serverUrl: String,
        email: String,
        password: String
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val base = normalizeServerUrl(serverUrl)
            val payload = buildJsonObject {
                put("email", email.trim())
                put("password", password)
            }.toString()

            val req = Request.Builder()
                .url("$base/auth")
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .post(payload.toRequestBody(jsonMediaType))
                .build()

            client.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val errDetail = runCatching {
                        json.parseToJsonElement(body).jsonObject["message"]?.jsonPrimitive?.contentOrNull
                    }.getOrNull() ?: body.take(180)
                    error("Sync login failed (HTTP ${resp.code}): $errDetail")
                }
                val token = json.parseToJsonElement(body).jsonObject["token"]?.jsonPrimitive?.contentOrNull
                    ?: error("Server did not return an auth token")
                token
            }
        }
    }

    /**
     * Performs a full two-way sync of Categories, Favorites, and Reading History
     * with the configured Kotatsu Sync server.
     */
    suspend fun syncAll(
        appSettings: AppSettings,
        userStore: UserDataStore,
        onSettingsUpdated: (AppSettings) -> Unit
    ): Result<KotatsuSyncSummary> = withContext(Dispatchers.IO) {
        runCatching {
            val base = normalizeServerUrl(appSettings.kotatsuSyncServerUrl)
            val token = appSettings.kotatsuSyncToken.trim()
            if (token.isBlank()) error("Not signed in to Kotatsu Sync")

            // 1. Pull remote Favourites & Categories
            val remoteFavRoot = getJsonObject("$base/resource/favourites", token)
            val mergedFavPayload = userStore.mergeAndBuildKotatsuSyncFavouritesPayload(remoteFavRoot)
            try {
                val pushedFavResp = postJsonObject("$base/resource/favourites", token, mergedFavPayload)
                userStore.mergeAndBuildKotatsuSyncFavouritesPayload(pushedFavResp)
                println("SYNC FAVOURITES PUSH OK!")
            } catch (pushErr: Exception) {
                println("SYNC FAVOURITES PUSH SKIPPED (${pushErr.message}) — remote pull saved locally.")
            }

            // 2. Pull remote History, merge by updated_at timestamp, and push back
            val remoteHistRoot = getJsonObject("$base/resource/history", token)
            val mergedHistPayload = userStore.mergeAndBuildKotatsuSyncHistoryPayload(remoteHistRoot)
            try {
                val pushedHistResp = postJsonObject("$base/resource/history", token, mergedHistPayload)
                userStore.mergeAndBuildKotatsuSyncHistoryPayload(pushedHistResp)
                println("SYNC HISTORY PUSH OK!")
            } catch (pushErr: Exception) {
                println("SYNC HISTORY PUSH SKIPPED (${pushErr.message}) — remote pull saved locally.")
            }



            val now = System.currentTimeMillis()
            val latestSettings = userStore.getSettings().copy(lastKotatsuSyncMillis = now)
            withContext(Dispatchers.Main) {
                onSettingsUpdated(latestSettings)
            }

            KotatsuSyncSummary(
                favoritesSynced = userStore.getFavorites().size,
                categoriesSynced = userStore.getCategories().size,
                historySynced = userStore.getHistory().size
            )
        }
    }

    private fun getJsonObject(url: String, token: String): JsonObject {
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/json")
            .get()
            .build()

        return client.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (resp.code == 401) error("Kotatsu Sync session expired. Please sign in again.")
            if (!resp.isSuccessful) error("Sync GET failed (${resp.code}): ${body.take(180)}")
            if (body.isBlank()) buildJsonObject { }
            else json.parseToJsonElement(body).jsonObject
        }
    }

    private fun postJsonObject(url: String, token: String, payload: JsonObject): JsonObject {
        val rawJson = payload.toString()
        val request = okhttp3.Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .post(rawJson.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        client.newCall(request).execute().use { response ->
            val respText = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                println("=== KOTATSU SYNC ${response.code} DEBUG ($url) ===")
                println("SENT PAYLOAD: $rawJson")
                println("SERVER RESPONSE: ${response.code}: $respText")
                throw Exception("${response.code}: $respText")
            }
            if (respText.isBlank()) return buildJsonObject { }
            return json.parseToJsonElement(respText).jsonObject
        }
    }


}
