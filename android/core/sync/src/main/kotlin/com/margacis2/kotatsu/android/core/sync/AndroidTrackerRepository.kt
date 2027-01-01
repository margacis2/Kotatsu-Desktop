package com.margacis2.kotatsu.android.core.sync

import android.content.Context
import com.margacis2.kotatsu.android.core.database.AndroidTrackerLinkEntity
import com.margacis2.kotatsu.android.core.database.KotatsuAndroidDatabase
import com.margacis2.kotatsu.android.core.network.AndroidNetworkStack
import com.margacis2.kotatsu.companion.core.SharedTrackerSearchHit
import com.margacis2.kotatsu.companion.core.SharedTrackersClient
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID

@Serializable
data class AndroidTrackerAccountMeta(
    val trackerId: String,
    val connected: Boolean = false,
    val username: String = "",
    val userId: String = "",
    val token: String = ""
)

data class TrackerConflictInfo(
    val link: AndroidTrackerLinkEntity,
    val localChapter: Int,
    val remoteChapter: Int
)

/**
 * Android external tracker manager for AniList, MyAnimeList, Kitsu, and Shikimori.
 * Tokens are stored exclusively inside Android Keystore AES-256-GCM (`SecureTokenVault`
 * via `translation_secrets`), never hardcoded or logged, and only sync with explicit user action or opt-in.
 */
class AndroidTrackerRepository(
    context: Context,
    private val db: KotatsuAndroidDatabase,
    private val networkStack: AndroidNetworkStack
) {
    private val appContext = context.applicationContext
    private val json = Json { ignoreUnknownKeys = true }

    private fun secretKeyFor(trackerId: String): String = when (trackerId) {
        SharedTrackersClient.TRACKER_ANILIST -> KotatsuAndroidDatabase.SECRET_TRACKER_ANILIST
        SharedTrackersClient.TRACKER_MAL -> KotatsuAndroidDatabase.SECRET_TRACKER_MAL
        SharedTrackersClient.TRACKER_KITSU -> KotatsuAndroidDatabase.SECRET_TRACKER_KITSU
        SharedTrackersClient.TRACKER_SHIKIMORI -> KotatsuAndroidDatabase.SECRET_TRACKER_SHIKIMORI
        else -> error("Unknown tracker '$trackerId'")
    }

    fun getAccountMeta(trackerId: String): AndroidTrackerAccountMeta {
        val raw = db.loadTranslationSecret(secretKeyFor(trackerId))
        if (raw.isBlank()) return AndroidTrackerAccountMeta(trackerId = trackerId)
        return runCatching { json.decodeFromString<AndroidTrackerAccountMeta>(raw) }
            .getOrDefault(AndroidTrackerAccountMeta(trackerId = trackerId))
    }

    fun allAccounts(): List<AndroidTrackerAccountMeta> = listOf(
        SharedTrackersClient.TRACKER_ANILIST,
        SharedTrackersClient.TRACKER_MAL,
        SharedTrackersClient.TRACKER_KITSU,
        SharedTrackersClient.TRACKER_SHIKIMORI
    ).map { getAccountMeta(it) }

    suspend fun connectWithToken(trackerId: String, token: String): Result<AndroidTrackerAccountMeta> {
        val clean = token.trim().removePrefix("Bearer ").trim()
        if (clean.isBlank()) return Result.failure(IllegalArgumentException("Token cannot be empty."))
        return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            SharedTrackersClient.verifyToken(trackerId, clean).map { (uid, username) ->
                val meta = AndroidTrackerAccountMeta(
                    trackerId = trackerId,
                    connected = true,
                    username = username,
                    userId = uid,
                    token = clean
                )
                db.saveTranslationSecret(secretKeyFor(trackerId), json.encodeToString(meta))
                meta
            }
        }
    }

    fun disconnect(trackerId: String) {
        db.saveTranslationSecret(secretKeyFor(trackerId), "")
    }

    suspend fun searchSeries(trackerId: String, query: String): Result<List<SharedTrackerSearchHit>> {
        val acct = getAccountMeta(trackerId)
        return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            SharedTrackersClient.searchManga(
                trackerId = trackerId,
                query = query,
                rawToken = acct.token
            )
        }
    }

    fun linkSeries(mangaId: Long, hit: SharedTrackerSearchHit, initialChapter: Int = 0): AndroidTrackerLinkEntity {
        val existing = db.trackerLinks.value.firstOrNull { it.mangaId == mangaId && it.trackerId == hit.trackerId }
        val entity = AndroidTrackerLinkEntity(
            id = existing?.id ?: "${mangaId}_${hit.trackerId}_${UUID.randomUUID().toString().take(8)}",
            mangaId = mangaId,
            trackerId = hit.trackerId,
            remoteSeriesId = hit.remoteSeriesId,
            remoteTitle = hit.title,
            lastSyncedChapter = existing?.lastSyncedChapter ?: initialChapter,
            statusName = existing?.statusName ?: "READING",
            score = existing?.score ?: 0f,
            pendingSync = false,
            lastError = "",
            updatedAt = System.currentTimeMillis()
        )
        db.upsertTrackerLink(entity)
        return entity
    }

    fun unlinkSeries(mangaId: Long, trackerId: String) {
        db.removeTrackerLink(mangaId, trackerId)
    }

    suspend fun checkConflict(link: AndroidTrackerLinkEntity, localChapter: Int): Result<TrackerConflictInfo?> {
        val acct = getAccountMeta(link.trackerId)
        if (!acct.connected || acct.token.isBlank()) {
            return Result.failure(IllegalStateException("${SharedTrackersClient.trackerLabel(link.trackerId)} not signed in"))
        }
        return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            SharedTrackersClient.pullProgress(
                trackerId = link.trackerId,
                remoteSeriesId = link.remoteSeriesId,
                rawToken = acct.token
            ).map { remoteCh ->
                if (remoteCh != localChapter && remoteCh > 0 && localChapter > 0 && remoteCh > link.lastSyncedChapter) {
                    TrackerConflictInfo(link = link, localChapter = localChapter, remoteChapter = remoteCh)
                } else null
            }
        }
    }

    suspend fun syncLink(
        link: AndroidTrackerLinkEntity,
        chapterNumber: Int,
        statusName: String = link.statusName
    ): Result<AndroidTrackerLinkEntity> {
        val acct = getAccountMeta(link.trackerId)
        if (!acct.connected || acct.token.isBlank()) {
            val failed = link.copy(pendingSync = true, lastError = "Account not signed in", updatedAt = System.currentTimeMillis())
            db.upsertTrackerLink(failed)
            return Result.failure(IllegalStateException("${SharedTrackersClient.trackerLabel(link.trackerId)} not signed in"))
        }
        val res = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            SharedTrackersClient.pushProgress(
                trackerId = link.trackerId,
                remoteSeriesId = link.remoteSeriesId,
                chapter = chapterNumber,
                statusName = statusName,
                rawToken = acct.token
            )
        }
        return res.fold(
            onSuccess = { snap ->
                val updated = link.copy(
                    lastSyncedChapter = snap.chapter,
                    statusName = snap.statusName,
                    pendingSync = false,
                    lastError = "",
                    updatedAt = System.currentTimeMillis()
                )
                db.upsertTrackerLink(updated)
                Result.success(updated)
            },
            onFailure = { err ->
                val failed = link.copy(
                    pendingSync = true,
                    lastError = (err.message ?: "Sync failed").take(140),
                    updatedAt = System.currentTimeMillis()
                )
                db.upsertTrackerLink(failed)
                Result.failure(err)
            }
        )
    }

    suspend fun retryPendingSyncs(): Pair<Int, Int> {
        val pending = db.trackerLinks.value.filter { it.pendingSync }
        var ok = 0
        var fail = 0
        for (item in pending) {
            val hist = db.historyEntries.value.firstOrNull { it.mangaId == item.mangaId }
            val ch = maxOf(item.lastSyncedChapter, hist?.lastChapterNumber?.toInt() ?: 0)
            syncLink(item, ch, item.statusName)
                .onSuccess { ok++ }
                .onFailure { fail++ }
        }
        return ok to fail
    }
}
