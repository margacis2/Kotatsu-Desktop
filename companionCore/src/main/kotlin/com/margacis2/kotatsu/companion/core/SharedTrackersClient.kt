package com.margacis2.kotatsu.companion.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

@Serializable
data class SharedTrackerSearchHit(
    val trackerId: String, // ANILIST, MAL, KITSU, SHIKIMORI
    val remoteSeriesId: String,
    val title: String,
    val coverUrl: String? = null,
    val totalChapters: Int? = null,
    val siteUrl: String = ""
)

@Serializable
data class SharedTrackerProgressSnapshot(
    val remoteSeriesId: String,
    val chapter: Int,
    val statusName: String = "READING"
)

/**
 * Shared client for AniList, MyAnimeList, Kitsu, and Shikimori HTTP/GraphQL APIs
 * built with zero extra dependencies over JDK HttpURLConnection and RemoteUrlSecurityValidator.
 * Never hardcodes client secrets and never logs authorization tokens.
 */
object SharedTrackersClient {
    const val TRACKER_ANILIST = "ANILIST"
    const val TRACKER_MAL = "MAL"
    const val TRACKER_KITSU = "KITSU"
    const val TRACKER_SHIKIMORI = "SHIKIMORI"

    private const val ANILIST_GRAPHQL = "https://graphql.anilist.co"
    private const val MAL_API = "https://api.myanimelist.net/v2"
    private const val JIKAN_API = "https://api.jikan.moe/v4"
    private const val KITSU_API = "https://kitsu.app/api/edge"
    private const val SHIKIMORI_API = "https://shikimori.one/api"
    private const val SHIKIMORI_UA = "Kotatsu-Redo-Fork/1.0 (https://github.com/margacis2/Kotatsu-Desktop)"

    private val json = Json { ignoreUnknownKeys = true }

    fun trackerLabel(trackerId: String): String = when (trackerId) {
        TRACKER_ANILIST -> "AniList"
        TRACKER_MAL -> "MyAnimeList"
        TRACKER_KITSU -> "Kitsu"
        TRACKER_SHIKIMORI -> "Shikimori"
        else -> trackerId
    }

    private fun executeHttp(
        method: String,
        urlString: String,
        headers: Map<String, String> = emptyMap(),
        bodyBytes: ByteArray? = null
    ): Pair<Int, String> {
        RemoteUrlSecurityValidator.validateUrlString(urlString, allowPrivateLan = false)
        val effectiveMethod = if (method == "PATCH") "POST" else method
        val conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
            requestMethod = effectiveMethod
            if (method == "PATCH") {
                setRequestProperty("X-HTTP-Method-Override", "PATCH")
            }
            connectTimeout = 15_000
            readTimeout = 20_000
            instanceFollowRedirects = true
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
            if (bodyBytes != null) {
                doOutput = true
                outputStream.use { it.write(bodyBytes) }
            }
        }
        return try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            code to text
        } finally {
            conn.disconnect()
        }
    }

    fun verifyToken(trackerId: String, rawToken: String): Result<Pair<String, String>> = runCatching {
        val token = rawToken.trim().removePrefix("Bearer ").trim()
        require(token.isNotBlank()) { "${trackerLabel(trackerId)} token cannot be empty." }
        when (trackerId) {
            TRACKER_ANILIST -> {
                val payload = buildJsonObject { put("query", "query { Viewer { id name } }") }.toString()
                val (code, body) = executeHttp(
                    method = "POST",
                    urlString = ANILIST_GRAPHQL,
                    headers = mapOf(
                        "Authorization" to "Bearer $token",
                        "Content-Type" to "application/json; charset=utf-8",
                        "Accept" to "application/json"
                    ),
                    bodyBytes = payload.toByteArray(Charsets.UTF_8)
                )
                if (code !in 200..299) error("AniList auth HTTP $code")
                val viewer = json.parseToJsonElement(body).jsonObject["data"]?.jsonObject?.get("Viewer")?.jsonObject
                    ?: error("Invalid AniList token")
                val uid = viewer["id"]?.jsonPrimitive?.content.orEmpty()
                val name = viewer["name"]?.jsonPrimitive?.content ?: "Connected"
                uid to name
            }
            TRACKER_MAL -> {
                val (code, body) = executeHttp(
                    method = "GET",
                    urlString = "$MAL_API/users/@me",
                    headers = mapOf("Authorization" to "Bearer $token", "Accept" to "application/json")
                )
                if (code !in 200..299) error("MAL auth HTTP $code")
                val obj = json.parseToJsonElement(body).jsonObject
                val uid = obj["id"]?.jsonPrimitive?.content.orEmpty()
                val name = obj["name"]?.jsonPrimitive?.content ?: "Connected"
                uid to name
            }
            TRACKER_KITSU -> {
                val (code, body) = executeHttp(
                    method = "GET",
                    urlString = "$KITSU_API/users?filter[self]=true",
                    headers = mapOf("Authorization" to "Bearer $token", "Accept" to "application/vnd.api+json")
                )
                if (code !in 200..299) error("Kitsu auth HTTP $code")
                val userObj = json.parseToJsonElement(body).jsonObject["data"]?.jsonArray?.firstOrNull()?.jsonObject
                    ?: error("Invalid Kitsu token")
                val uid = userObj["id"]?.jsonPrimitive?.content.orEmpty()
                val name = userObj["attributes"]?.jsonObject?.get("name")?.jsonPrimitive?.content ?: "Connected"
                uid to name
            }
            TRACKER_SHIKIMORI -> {
                val (code, body) = executeHttp(
                    method = "GET",
                    urlString = "$SHIKIMORI_API/users/whoami",
                    headers = mapOf(
                        "Authorization" to "Bearer $token",
                        "User-Agent" to SHIKIMORI_UA,
                        "Accept" to "application/json"
                    )
                )
                if (code !in 200..299) error("Shikimori auth HTTP $code")
                val obj = json.parseToJsonElement(body).jsonObject
                val uid = obj["id"]?.jsonPrimitive?.content.orEmpty()
                val name = obj["nickname"]?.jsonPrimitive?.content ?: "Connected"
                uid to name
            }
            else -> error("Unsupported tracker '$trackerId'")
        }
    }

    fun searchManga(trackerId: String, query: String, rawToken: String = ""): Result<List<SharedTrackerSearchHit>> = runCatching {
        val cleanQuery = query.trim()
        if (cleanQuery.isBlank()) return@runCatching emptyList()
        val token = rawToken.trim().removePrefix("Bearer ").trim()
        val encoded = URLEncoder.encode(cleanQuery, "UTF-8")
        when (trackerId) {
            TRACKER_ANILIST -> {
                val gql = """
                    query (${"$"}search: String) {
                      Page(perPage: 10) {
                        media(search: ${"$"}search, type: MANGA) {
                          id
                          chapters
                          siteUrl
                          title { english romaji native }
                          coverImage { medium }
                        }
                      }
                    }
                """.trimIndent()
                val payload = buildJsonObject {
                    put("query", gql)
                    put("variables", buildJsonObject { put("search", cleanQuery) })
                }.toString()
                val hdrs = LinkedHashMap<String, String>().apply {
                    put("Content-Type", "application/json; charset=utf-8")
                    put("Accept", "application/json")
                    if (token.isNotBlank()) put("Authorization", "Bearer $token")
                }
                val (code, body) = executeHttp("POST", ANILIST_GRAPHQL, hdrs, payload.toByteArray(Charsets.UTF_8))
                if (code !in 200..299) error("AniList search HTTP $code")
                val arr = json.parseToJsonElement(body).jsonObject["data"]
                    ?.jsonObject?.get("Page")?.jsonObject?.get("media")?.jsonArray.orEmpty()
                arr.map { el ->
                    val o = el.jsonObject
                    val t = o["title"]?.jsonObject
                    val title = t?.get("english")?.jsonPrimitive?.contentOrNull
                        ?: t?.get("romaji")?.jsonPrimitive?.contentOrNull
                        ?: t?.get("native")?.jsonPrimitive?.contentOrNull ?: "Unknown"
                    SharedTrackerSearchHit(
                        trackerId = TRACKER_ANILIST,
                        remoteSeriesId = o["id"]?.jsonPrimitive?.content.orEmpty(),
                        title = title,
                        coverUrl = o["coverImage"]?.jsonObject?.get("medium")?.jsonPrimitive?.contentOrNull,
                        totalChapters = o["chapters"]?.jsonPrimitive?.intOrNull,
                        siteUrl = o["siteUrl"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    )
                }
            }
            TRACKER_MAL -> {
                if (token.isNotBlank()) {
                    val (code, body) = executeHttp(
                        "GET",
                        "$MAL_API/manga?q=$encoded&limit=10&fields=num_chapters,main_picture",
                        mapOf("Authorization" to "Bearer $token", "Accept" to "application/json")
                    )
                    if (code in 200..299) {
                        val arr = json.parseToJsonElement(body).jsonObject["data"]?.jsonArray.orEmpty()
                        return@runCatching arr.map { el ->
                            val node = el.jsonObject["node"]?.jsonObject ?: el.jsonObject
                            val id = node["id"]?.jsonPrimitive?.content.orEmpty()
                            SharedTrackerSearchHit(
                                trackerId = TRACKER_MAL,
                                remoteSeriesId = id,
                                title = node["title"]?.jsonPrimitive?.contentOrNull ?: "Unknown",
                                coverUrl = node["main_picture"]?.jsonObject?.get("medium")?.jsonPrimitive?.contentOrNull,
                                totalChapters = node["num_chapters"]?.jsonPrimitive?.intOrNull?.takeIf { it > 0 },
                                siteUrl = "https://myanimelist.net/manga/$id"
                            )
                        }
                    }
                }
                val (code, body) = executeHttp("GET", "$JIKAN_API/manga?q=$encoded&limit=10", mapOf("Accept" to "application/json"))
                if (code !in 200..299) error("MAL search HTTP $code")
                val arr = json.parseToJsonElement(body).jsonObject["data"]?.jsonArray.orEmpty()
                arr.map { el ->
                    val o = el.jsonObject
                    val id = o["mal_id"]?.jsonPrimitive?.content.orEmpty()
                    SharedTrackerSearchHit(
                        trackerId = TRACKER_MAL,
                        remoteSeriesId = id,
                        title = o["title"]?.jsonPrimitive?.contentOrNull ?: "Unknown",
                        coverUrl = o["images"]?.jsonObject?.get("jpg")?.jsonObject?.get("image_url")?.jsonPrimitive?.contentOrNull,
                        totalChapters = o["chapters"]?.jsonPrimitive?.intOrNull,
                        siteUrl = o["url"]?.jsonPrimitive?.contentOrNull ?: "https://myanimelist.net/manga/$id"
                    )
                }
            }
            TRACKER_KITSU -> {
                val hdrs = LinkedHashMap<String, String>().apply {
                    put("Accept", "application/vnd.api+json")
                    if (token.isNotBlank()) put("Authorization", "Bearer $token")
                }
                val (code, body) = executeHttp("GET", "$KITSU_API/manga?filter[text]=$encoded&page[limit]=10", hdrs)
                if (code !in 200..299) error("Kitsu search HTTP $code")
                val arr = json.parseToJsonElement(body).jsonObject["data"]?.jsonArray.orEmpty()
                arr.map { el ->
                    val o = el.jsonObject
                    val id = o["id"]?.jsonPrimitive?.content.orEmpty()
                    val attrs = o["attributes"]?.jsonObject
                    SharedTrackerSearchHit(
                        trackerId = TRACKER_KITSU,
                        remoteSeriesId = id,
                        title = attrs?.get("canonicalTitle")?.jsonPrimitive?.contentOrNull ?: "Unknown",
                        coverUrl = attrs?.get("posterImage")?.jsonObject?.get("small")?.jsonPrimitive?.contentOrNull,
                        totalChapters = attrs?.get("chapterCount")?.jsonPrimitive?.intOrNull,
                        siteUrl = "https://kitsu.app/manga/${attrs?.get("slug")?.jsonPrimitive?.contentOrNull ?: id}"
                    )
                }
            }
            TRACKER_SHIKIMORI -> {
                val hdrs = LinkedHashMap<String, String>().apply {
                    put("User-Agent", SHIKIMORI_UA)
                    put("Accept", "application/json")
                    if (token.isNotBlank()) put("Authorization", "Bearer $token")
                }
                val (code, body) = executeHttp("GET", "$SHIKIMORI_API/mangas?search=$encoded&limit=10", hdrs)
                if (code !in 200..299) error("Shikimori search HTTP $code")
                val arr = json.parseToJsonElement(body).jsonArray
                arr.map { el ->
                    val o = el.jsonObject
                    val id = o["id"]?.jsonPrimitive?.content.orEmpty()
                    val imgPath = o["image"]?.jsonObject?.get("preview")?.jsonPrimitive?.contentOrNull
                    val cover = if (!imgPath.isNullOrBlank() && imgPath.startsWith("/")) "https://shikimori.one$imgPath" else imgPath
                    val urlPath = o["url"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    SharedTrackerSearchHit(
                        trackerId = TRACKER_SHIKIMORI,
                        remoteSeriesId = id,
                        title = o["name"]?.jsonPrimitive?.contentOrNull ?: "Unknown",
                        coverUrl = cover,
                        totalChapters = o["chapters"]?.jsonPrimitive?.intOrNull?.takeIf { it > 0 },
                        siteUrl = if (urlPath.startsWith("/")) "https://shikimori.one$urlPath" else urlPath
                    )
                }
            }
            else -> emptyList()
        }
    }

    fun pushProgress(
        trackerId: String,
        remoteSeriesId: String,
        chapter: Int,
        statusName: String,
        rawToken: String
    ): Result<SharedTrackerProgressSnapshot> = runCatching {
        val token = rawToken.trim().removePrefix("Bearer ").trim()
        require(token.isNotBlank()) { "${trackerLabel(trackerId)} account not signed in." }
        val safeCh = chapter.coerceAtLeast(0)
        val normStatus = statusName.uppercase()
        when (trackerId) {
            TRACKER_ANILIST -> {
                val aniStatus = when (normStatus) {
                    "COMPLETED" -> "COMPLETED"
                    "PAUSED" -> "PAUSED"
                    "DROPPED" -> "DROPPED"
                    "PLANNING" -> "PLANNING"
                    else -> "CURRENT"
                }
                val gql = """
                    mutation (${"$"}mediaId: Int, ${"$"}progress: Int, ${"$"}status: MediaListStatus) {
                      SaveMediaListEntry(mediaId: ${"$"}mediaId, progress: ${"$"}progress, status: ${"$"}status) {
                        id progress status
                      }
                    }
                """.trimIndent()
                val payload = buildJsonObject {
                    put("query", gql)
                    put("variables", buildJsonObject {
                        put("mediaId", remoteSeriesId.toInt())
                        put("progress", safeCh)
                        put("status", aniStatus)
                    })
                }.toString()
                val (code, _) = executeHttp(
                    "POST",
                    ANILIST_GRAPHQL,
                    mapOf("Authorization" to "Bearer $token", "Content-Type" to "application/json; charset=utf-8", "Accept" to "application/json"),
                    payload.toByteArray(Charsets.UTF_8)
                )
                if (code !in 200..299) error("AniList sync HTTP $code")
                SharedTrackerProgressSnapshot(remoteSeriesId, safeCh, normStatus)
            }
            TRACKER_MAL -> {
                val malStatus = when (normStatus) {
                    "COMPLETED" -> "completed"
                    "PAUSED" -> "on_hold"
                    "DROPPED" -> "dropped"
                    "PLANNING" -> "plan_to_read"
                    else -> "reading"
                }
                val form = "status=${URLEncoder.encode(malStatus, "UTF-8")}&num_chapters_read=$safeCh"
                val (code, _) = executeHttp(
                    "PATCH",
                    "$MAL_API/manga/$remoteSeriesId/my_list_status",
                    mapOf("Authorization" to "Bearer $token", "Content-Type" to "application/x-www-form-urlencoded", "Accept" to "application/json"),
                    form.toByteArray(Charsets.UTF_8)
                )
                if (code !in 200..299) error("MyAnimeList sync HTTP $code")
                SharedTrackerProgressSnapshot(remoteSeriesId, safeCh, normStatus)
            }
            TRACKER_KITSU -> {
                val (uid, _) = verifyToken(TRACKER_KITSU, token).getOrThrow()
                val kStatus = when (normStatus) {
                    "COMPLETED" -> "completed"
                    "PAUSED" -> "on_hold"
                    "DROPPED" -> "dropped"
                    "PLANNING" -> "planned"
                    else -> "current"
                }
                val (fCode, fBody) = executeHttp(
                    "GET",
                    "$KITSU_API/library-entries?filter[manga_id]=$remoteSeriesId&filter[userId]=$uid",
                    mapOf("Authorization" to "Bearer $token", "Accept" to "application/vnd.api+json")
                )
                val existingId = if (fCode in 200..299) {
                    json.parseToJsonElement(fBody).jsonObject["data"]?.jsonArray?.firstOrNull()
                        ?.jsonObject?.get("id")?.jsonPrimitive?.contentOrNull
                } else null
                if (existingId != null) {
                    val patchJson = buildJsonObject {
                        put("data", buildJsonObject {
                            put("id", existingId)
                            put("type", "libraryEntries")
                            put("attributes", buildJsonObject {
                                put("progress", safeCh)
                                put("status", kStatus)
                            })
                        })
                    }.toString()
                    val (code, _) = executeHttp(
                        "PATCH",
                        "$KITSU_API/library-entries/$existingId",
                        mapOf("Authorization" to "Bearer $token", "Content-Type" to "application/vnd.api+json; charset=utf-8", "Accept" to "application/vnd.api+json"),
                        patchJson.toByteArray(Charsets.UTF_8)
                    )
                    if (code !in 200..299) error("Kitsu update HTTP $code")
                } else {
                    val createJson = buildJsonObject {
                        put("data", buildJsonObject {
                            put("type", "libraryEntries")
                            put("attributes", buildJsonObject {
                                put("progress", safeCh)
                                put("status", kStatus)
                            })
                            put("relationships", buildJsonObject {
                                put("user", buildJsonObject { put("data", buildJsonObject { put("type", "users"); put("id", uid) }) })
                                put("manga", buildJsonObject { put("data", buildJsonObject { put("type", "manga"); put("id", remoteSeriesId) }) })
                            })
                        })
                    }.toString()
                    val (code, _) = executeHttp(
                        "POST",
                        "$KITSU_API/library-entries",
                        mapOf("Authorization" to "Bearer $token", "Content-Type" to "application/vnd.api+json; charset=utf-8", "Accept" to "application/vnd.api+json"),
                        createJson.toByteArray(Charsets.UTF_8)
                    )
                    if (code !in 200..299) error("Kitsu create HTTP $code")
                }
                SharedTrackerProgressSnapshot(remoteSeriesId, safeCh, normStatus)
            }
            TRACKER_SHIKIMORI -> {
                val (uid, _) = verifyToken(TRACKER_SHIKIMORI, token).getOrThrow()
                val shStatus = when (normStatus) {
                    "COMPLETED" -> "completed"
                    "PAUSED" -> "on_hold"
                    "DROPPED" -> "dropped"
                    "PLANNING" -> "planned"
                    else -> "watching"
                }
                val rateObj = buildJsonObject {
                    put("user_rate", buildJsonObject {
                        put("user_id", uid.toLong())
                        put("target_id", remoteSeriesId.toLong())
                        put("target_type", "Manga")
                        put("chapters", safeCh)
                        put("status", shStatus)
                    })
                }.toString()
                val (code, _) = executeHttp(
                    "POST",
                    "$SHIKIMORI_API/v2/user_rates",
                    mapOf("Authorization" to "Bearer $token", "User-Agent" to SHIKIMORI_UA, "Content-Type" to "application/json; charset=utf-8", "Accept" to "application/json"),
                    rateObj.toByteArray(Charsets.UTF_8)
                )
                if (code !in 200..299) error("Shikimori sync HTTP $code")
                SharedTrackerProgressSnapshot(remoteSeriesId, safeCh, normStatus)
            }
            else -> error("Unsupported tracker '$trackerId'")
        }
    }

    fun pullProgress(trackerId: String, remoteSeriesId: String, rawToken: String): Result<Int> = runCatching {
        val token = rawToken.trim().removePrefix("Bearer ").trim()
        require(token.isNotBlank()) { "${trackerLabel(trackerId)} account not signed in." }
        when (trackerId) {
            TRACKER_ANILIST -> {
                val gql = "query (${"$"}id: Int) { Media(id: ${"$"}id, type: MANGA) { mediaListEntry { progress } } }"
                val payload = buildJsonObject {
                    put("query", gql)
                    put("variables", buildJsonObject { put("id", remoteSeriesId.toInt()) })
                }.toString()
                val (code, body) = executeHttp(
                    "POST",
                    ANILIST_GRAPHQL,
                    mapOf("Authorization" to "Bearer $token", "Content-Type" to "application/json; charset=utf-8", "Accept" to "application/json"),
                    payload.toByteArray(Charsets.UTF_8)
                )
                if (code !in 200..299) error("AniList pull HTTP $code")
                val entry = json.parseToJsonElement(body).jsonObject["data"]?.jsonObject?.get("Media")?.jsonObject?.get("mediaListEntry")
                if (entry == null || entry is JsonNull) 0 else entry.jsonObject["progress"]?.jsonPrimitive?.intOrNull ?: 0
            }
            TRACKER_MAL -> {
                val (code, body) = executeHttp(
                    "GET",
                    "$MAL_API/manga/$remoteSeriesId?fields=my_list_status",
                    mapOf("Authorization" to "Bearer $token", "Accept" to "application/json")
                )
                if (code !in 200..299) error("MAL pull HTTP $code")
                json.parseToJsonElement(body).jsonObject["my_list_status"]?.jsonObject
                    ?.get("num_chapters_read")?.jsonPrimitive?.intOrNull ?: 0
            }
            TRACKER_KITSU -> {
                val (uid, _) = verifyToken(TRACKER_KITSU, token).getOrThrow()
                val (code, body) = executeHttp(
                    "GET",
                    "$KITSU_API/library-entries?filter[manga_id]=$remoteSeriesId&filter[userId]=$uid",
                    mapOf("Authorization" to "Bearer $token", "Accept" to "application/vnd.api+json")
                )
                if (code !in 200..299) error("Kitsu pull HTTP $code")
                json.parseToJsonElement(body).jsonObject["data"]?.jsonArray?.firstOrNull()
                    ?.jsonObject?.get("attributes")?.jsonObject?.get("progress")?.jsonPrimitive?.intOrNull ?: 0
            }
            TRACKER_SHIKIMORI -> {
                val (uid, _) = verifyToken(TRACKER_SHIKIMORI, token).getOrThrow()
                val (code, body) = executeHttp(
                    "GET",
                    "$SHIKIMORI_API/v2/user_rates?user_id=$uid&target_id=$remoteSeriesId&target_type=Manga",
                    mapOf("Authorization" to "Bearer $token", "User-Agent" to SHIKIMORI_UA, "Accept" to "application/json")
                )
                if (code !in 200..299) error("Shikimori pull HTTP $code")
                json.parseToJsonElement(body).jsonArray.firstOrNull()?.jsonObject?.get("chapters")?.jsonPrimitive?.intOrNull ?: 0
            }
            else -> 0
        }
    }
}
