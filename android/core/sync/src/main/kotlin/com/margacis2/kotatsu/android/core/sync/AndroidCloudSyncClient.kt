package com.margacis2.kotatsu.android.core.sync

import com.margacis2.kotatsu.android.core.common.AndroidMangaEntity
import com.margacis2.kotatsu.android.core.common.FavoriteCategoryEntity
import com.margacis2.kotatsu.android.core.database.KotatsuAndroidDatabase
import com.margacis2.kotatsu.companion.core.CompanionProgressRecord
import com.margacis2.kotatsu.companion.core.CompanionSyncMerger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

data class AndroidCloudSyncSummary(
    val favoritesPulled: Int,
    val categoriesPulled: Int,
    val historyMerged: Int
)

/**
 * Mobile Kotatsu Cloud Sync client (`/auth`, `/resource/favourites`, `/resource/history`)
 * compatible with Desktop's [KotatsuSyncClient] and encrypted cross-device sharing.
 */
class AndroidCloudSyncClient(
    private val db: KotatsuAndroidDatabase
) {
    private val client = com.margacis2.kotatsu.android.core.network.AndroidNetworkStack.sharedPoolClient.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .build()

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    private fun normalizeUrl(raw: String): String {
        val trimmed = raw.trim().trimEnd('/')
        if (trimmed.isBlank()) return "https://kotatsuredo.app"
        return if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) trimmed else "https://$trimmed"
    }

    suspend fun authenticate(
        serverUrl: String,
        email: String,
        password: String
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val base = normalizeUrl(serverUrl)
            val body = buildJsonObject {
                put("email", email.trim())
                put("password", password)
            }.toString()
            val req = Request.Builder()
                .url("$base/auth")
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .post(body.toRequestBody(jsonMedia))
                .build()
            client.newCall(req).execute().use { resp ->
                val raw = resp.body.string()
                if (!resp.isSuccessful) {
                    val detail = runCatching {
                        json.parseToJsonElement(raw).jsonObject["message"]?.jsonPrimitive?.contentOrNull
                    }.getOrNull() ?: raw.take(180)
                    error("Cloud sign-in failed (HTTP ${resp.code}): $detail")
                }
                val token = json.parseToJsonElement(raw).jsonObject["token"]?.jsonPrimitive?.contentOrNull
                    ?: error("Sync server did not return a session token")
                db.saveTranslationSecret(KotatsuAndroidDatabase.SECRET_CLOUD_SYNC_TOKEN, token)
                db.updateSettings(
                    db.settings.value.copy(
                        cloudSyncEnabled = true,
                        cloudSyncServerUrl = base,
                        cloudSyncEmail = email.trim()
                    )
                )
                token
            }
        }
    }

    fun signOut() {
        db.saveTranslationSecret(KotatsuAndroidDatabase.SECRET_CLOUD_SYNC_TOKEN, "")
        db.updateSettings(db.settings.value.copy(cloudSyncEnabled = false))
    }

    fun isSignedIn(): Boolean =
        db.loadTranslationSecret(KotatsuAndroidDatabase.SECRET_CLOUD_SYNC_TOKEN).isNotBlank()

    suspend fun syncAll(apiClient: CompanionApiClient? = null): Result<AndroidCloudSyncSummary> = withContext(Dispatchers.IO) {
        runCatching {
            val s = db.settings.value
            val base = normalizeUrl(s.cloudSyncServerUrl)
            val token = db.loadTranslationSecret(KotatsuAndroidDatabase.SECRET_CLOUD_SYNC_TOKEN).trim()
            require(token.isNotBlank()) { "Sign in to Kotatsu Cloud Sync first." }

            // 1. Pull Categories & Favourites
            val remoteFav = getJson("$base/resource/favourites", token)
            var catsCount = 0
            remoteFav["categories"]?.jsonArray?.forEach { el ->
                val obj = el.jsonObject
                val id = obj["category_id"]?.jsonPrimitive?.contentOrNull ?: return@forEach
                val title = obj["title"]?.jsonPrimitive?.contentOrNull ?: "Category"
                val sort = obj["sort_key"]?.jsonPrimitive?.intOrNull ?: 0
                if (obj["deleted_at"]?.jsonPrimitive?.longOrNull == null || obj["deleted_at"]?.jsonPrimitive?.longOrNull == 0L) {
                    db.upsertCategory(FavoriteCategoryEntity(id = id, name = title, sortOrder = sort))
                    catsCount++
                }
            }

            var favCount = 0
            remoteFav["favourites"]?.jsonArray?.forEach { el ->
                val obj = el.jsonObject
                if ((obj["deleted_at"]?.jsonPrimitive?.longOrNull ?: 0L) != 0L) return@forEach
                val mangaObj = obj["manga"]?.jsonObject ?: return@forEach
                val mId = obj["manga_id"]?.jsonPrimitive?.longOrNull
                    ?: mangaObj["manga_id"]?.jsonPrimitive?.longOrNull ?: return@forEach
                val title = mangaObj["title"]?.jsonPrimitive?.contentOrNull ?: return@forEach
                val source = mangaObj["source"]?.jsonPrimitive?.contentOrNull ?: "MANGADEX"
                val catId = obj["category_id"]?.jsonPrimitive?.contentOrNull
                val existing = db.mangaList.value.firstOrNull { it.mangaId == mId }
                val mergedCats = ((existing?.categories ?: emptyList()) + listOfNotNull(catId)).distinct()
                db.upsertManga(
                    (existing ?: AndroidMangaEntity(
                        mangaId = mId,
                        seriesKey = "$source:${CompanionSyncMerger.normalizeTitleKey(title)}",
                        title = title,
                        sourceName = source,
                        url = mangaObj["url"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        publicUrl = mangaObj["public_url"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        remoteCoverUrl = mangaObj["cover_url"]?.jsonPrimitive?.contentOrNull,
                        isNsfw = mangaObj["nsfw"]?.jsonPrimitive?.booleanOrNull == true
                    )).copy(isFavorite = true, categories = mergedCats, updatedAt = System.currentTimeMillis())
                )
                favCount++
            }

            // 2. Pull History and merge timestamps cleanly
            val remoteHist = getJson("$base/resource/history", token)
            val remoteRecords = mutableListOf<CompanionProgressRecord>()
            remoteHist["history"]?.jsonArray?.forEach { el ->
                val obj = el.jsonObject
                if ((obj["deleted_at"]?.jsonPrimitive?.longOrNull ?: 0L) != 0L) return@forEach
                val mangaObj = obj["manga"]?.jsonObject ?: return@forEach
                val mId = obj["manga_id"]?.jsonPrimitive?.longOrNull
                    ?: mangaObj["manga_id"]?.jsonPrimitive?.longOrNull ?: return@forEach
                val title = mangaObj["title"]?.jsonPrimitive?.contentOrNull ?: return@forEach
                val source = mangaObj["source"]?.jsonPrimitive?.contentOrNull ?: "MANGADEX"
                val chId = obj["chapter_id"]?.jsonPrimitive?.longOrNull ?: 0L
                val page = obj["page"]?.jsonPrimitive?.intOrNull ?: 0
                val updatedAt = obj["updated_at"]?.jsonPrimitive?.longOrNull ?: System.currentTimeMillis()
                val num = obj["chapter"]?.jsonPrimitive?.floatOrNull ?: 0f
                val sKey = "$source:${CompanionSyncMerger.normalizeTitleKey(title)}"
                remoteRecords.add(
                    CompanionProgressRecord(
                        syncKey = "$source:$mId",
                        seriesKey = sKey,
                        mangaId = mId,
                        mangaTitle = title,
                        sourceName = source,
                        mangaUrl = mangaObj["url"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        publicUrl = mangaObj["public_url"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        coverUrl = mangaObj["cover_url"]?.jsonPrimitive?.contentOrNull,
                        chapterId = chId,
                        chapterNumber = num,
                        chapterTitle = obj["chapter_title"]?.jsonPrimitive?.contentOrNull ?: "",
                        pageIndex = page,
                        updatedAt = updatedAt,
                        deviceId = "cloud",
                        deviceName = "Kotatsu Cloud"
                    )
                )
            }
            if (remoteRecords.isNotEmpty()) {
                val merged = CompanionSyncMerger.mergeProgress(db.progressBySeriesKey.value.values.toList(), remoteRecords)
                db.applyMergedSyncResults(merged.merged, db.bookmarks.value, merged.conflicts)
            }

            // 3. Push encrypted local + cloud bundle to active paired PC if enabled
            if (apiClient != null && s.cloudSyncDeviceEncryptedShare) {
                db.pairedPcs.value.firstOrNull { it.isActive }?.let { activePc ->
                    runCatching { apiClient.pushEncryptedBundleToPc(activePc) }
                }
            }

            AndroidCloudSyncSummary(
                favoritesPulled = favCount,
                categoriesPulled = catsCount,
                historyMerged = remoteRecords.size
            )
        }
    }

    private fun getJson(url: String, token: String): JsonObject {
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/json")
            .get()
            .build()
        return client.newCall(req).execute().use { resp ->
            val body = resp.body.string()
            if (resp.code == 401) error("Cloud Sync session expired. Please sign in again.")
            if (!resp.isSuccessful) error("Cloud Sync HTTP ${resp.code}: ${body.take(160)}")
            if (body.isBlank()) buildJsonObject { } else json.parseToJsonElement(body).jsonObject
        }
    }
}
