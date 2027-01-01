package com.margacis2.kotatsu

import com.margacis2.kotatsu.companion.core.translation.*
import kotlinx.coroutines.delay
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.util.Base64
import javax.imageio.ImageIO
import kotlin.test.*

class PcTranslationServerTest {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val mediaJson = "application/json; charset=utf-8".toMediaType()
    private val http = OkHttpClient()

    private fun samplePngBase64(w: Int, h: Int): String {
        val img = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        val baos = ByteArrayOutputStream()
        ImageIO.write(img, "png", baos)
        return Base64.getEncoder().encodeToString(baos.toByteArray())
    }

    @Test
    fun capabilities_enforcesBearerAuthAndReportsStatus() {
        val srv = PcTranslationServer()
        val st = srv.start(PcTranslationServerConfig(bindLan = false, port = 0, authToken = "tok-secret")).getOrThrow()
        try {
            val base = "http://127.0.0.1:${st.port}"
            // Missing token -> 401
            http.newCall(Request.Builder().url("$base/api/v1/translate/capabilities").get().build()).execute().use { r ->
                assertEquals(401, r.code)
            }
            // Wrong token -> 401
            http.newCall(
                Request.Builder().url("$base/api/v1/translate/capabilities")
                    .header("Authorization", "Bearer wrong").get().build()
            ).execute().use { r ->
                assertEquals(401, r.code)
            }
            // Valid token -> 200
            http.newCall(
                Request.Builder().url("$base/api/v1/translate/capabilities")
                    .header("Authorization", "Bearer tok-secret").get().build()
            ).execute().use { r ->
                assertEquals(200, r.code)
                val cap = json.decodeFromString<PcTranslateCapabilitiesDto>(r.body.string())
                assertTrue(cap.available)
                assertFalse(cap.supportsPageTranslation, "Honest capabilities when no backend configured")
            }
            // No backend configured -> text returns 503 (never fake translations!)
            http.newCall(
                Request.Builder().url("$base/api/v1/translate/text")
                    .header("Authorization", "Bearer tok-secret")
                    .post("""{"sourceLanguage":"ja","targetLanguage":"en","items":[{"index":0,"text":"待て"}]}""".toRequestBody(mediaJson))
                    .build()
            ).execute().use { r ->
                assertEquals(503, r.code)
            }
        } finally {
            srv.stop()
        }
    }

    @Test
    fun pageEndpoint_validatesDimensionsAndSupportsCustomBackend() {
        val srv = PcTranslationServer(
            customPageHandler = { req ->
                PcTranslatePageResponse(
                    success = true,
                    detectedLanguage = "ja",
                    imageWidth = req.imageWidth,
                    imageHeight = req.imageHeight,
                    providerName = "pc_test_backend",
                    blocks = listOf(
                        PcTranslatedBlockDto(0, 0.1f, 0.1f, 0.4f, 0.3f, true, true, "ja", "待て", "Wait!", 0.95f)
                    )
                )
            }
        )
        val st = srv.start(PcTranslationServerConfig(bindLan = false, port = 0)).getOrThrow()
        try {
            val base = "http://127.0.0.1:${st.port}"
            val imgB64 = samplePngBase64(32, 48)

            // Mismatched declared dimensions -> HTTP 400
            val badReq = PcTranslatePageRequest(1, 2, 0, "abc", imageBase64 = imgB64, imageWidth = 100, imageHeight = 200)
            http.newCall(
                Request.Builder().url("$base/api/v1/translate/page")
                    .post(json.encodeToString(badReq).toRequestBody(mediaJson)).build()
            ).execute().use { r ->
                assertEquals(400, r.code)
            }

            // Matching dimensions -> HTTP 200
            val okReq = PcTranslatePageRequest(1, 2, 0, "abc", imageBase64 = imgB64, imageWidth = 32, imageHeight = 48)
            http.newCall(
                Request.Builder().url("$base/api/v1/translate/page")
                    .post(json.encodeToString(okReq).toRequestBody(mediaJson)).build()
            ).execute().use { r ->
                assertEquals(200, r.code)
                val resp = json.decodeFromString<PcTranslatePageResponse>(r.body.string())
                assertTrue(resp.success)
                assertEquals(32, resp.imageWidth)
                assertEquals(48, resp.imageHeight)
                assertEquals("Wait!", resp.blocks.first().translatedText)
            }
        } finally {
            srv.stop()
        }
    }

    @Test
    fun chapterJobs_reportProgressAndSupportCancellation() {
        val srv = PcTranslationServer(
            customChapterJobRunner = { _, req, isCancelled, reportProgress ->
                for (p in 1..req.pageCount) {
                    if (isCancelled()) return@PcTranslationServer
                    delay(120)
                    reportProgress(p, "TRANSLATING_PAGE_$p")
                }
            }
        )
        val st = srv.start(PcTranslationServerConfig(bindLan = false, port = 0)).getOrThrow()
        try {
            val base = "http://127.0.0.1:${st.port}"
            val req = PcTranslateChapterRequest(mangaId = 1, chapterId = 9, pageCount = 6)
            val created = http.newCall(
                Request.Builder().url("$base/api/v1/translate/chapter")
                    .post(json.encodeToString(req).toRequestBody(mediaJson)).build()
            ).execute().use { r ->
                assertEquals(202, r.code)
                json.decodeFromString<PcTranslateJobStatusDto>(r.body.string())
            }

            Thread.sleep(220)
            val mid = http.newCall(
                Request.Builder().url("$base/api/v1/translate/jobs/${created.jobId}").get().build()
            ).execute().use { r ->
                assertEquals(200, r.code)
                json.decodeFromString<PcTranslateJobStatusDto>(r.body.string())
            }
            assertTrue(mid.state == "RUNNING" || mid.state == "QUEUED")

            val cancelled = http.newCall(
                Request.Builder().url("$base/api/v1/translate/jobs/${created.jobId}").delete().build()
            ).execute().use { r ->
                assertEquals(200, r.code)
                json.decodeFromString<PcTranslateJobStatusDto>(r.body.string())
            }
            assertEquals("CANCELLED", cancelled.state)
        } finally {
            srv.stop()
        }
    }

    @Test
    fun lanMode_autoGeneratesToken_rejectsEmptyOrInvalid_andSupportsRegenerationAndRevocation() {
        val srv = PcTranslationServer()
        // Starting in LAN mode with empty token must auto-generate a secure token
        val st = srv.start(PcTranslationServerConfig(bindLan = true, port = 0, authToken = "")).getOrThrow()
        try {
            assertTrue(st.authRequired, "LAN mode must always require authentication")
            val autoToken = srv.currentActiveToken()
            assertTrue(autoToken.length >= 32, "Auto-generated LAN token must be high-entropy")

            val base = "http://127.0.0.1:${st.port}"
            // Missing token -> 401
            http.newCall(Request.Builder().url("$base/api/v1/translate/capabilities").get().build()).execute().use { r ->
                assertEquals(401, r.code)
            }
            // Empty Bearer token -> 401
            http.newCall(
                Request.Builder().url("$base/api/v1/translate/capabilities")
                    .header("Authorization", "Bearer ").get().build()
            ).execute().use { r ->
                assertEquals(401, r.code)
            }
            // Wrong token -> 401
            http.newCall(
                Request.Builder().url("$base/api/v1/translate/capabilities")
                    .header("Authorization", "Bearer wrong-token").get().build()
            ).execute().use { r ->
                assertEquals(401, r.code)
            }
            // Valid auto-generated token -> 200
            http.newCall(
                Request.Builder().url("$base/api/v1/translate/capabilities")
                    .header("Authorization", "Bearer $autoToken").get().build()
            ).execute().use { r ->
                assertEquals(200, r.code)
            }
            // AI capabilities must not leak the active token in JSON
            http.newCall(
                Request.Builder().url("$base/api/v1/ai/capabilities")
                    .header("Authorization", "Bearer $autoToken").get().build()
            ).execute().use { r ->
                assertEquals(200, r.code)
                assertFalse(r.body.string().contains(autoToken), "Token must not be echoed in capabilities response")
            }

            // Regenerating token invalidates previous token immediately
            val rotatedToken = srv.regenerateToken()
            assertNotEquals(autoToken, rotatedToken)
            http.newCall(
                Request.Builder().url("$base/api/v1/translate/capabilities")
                    .header("Authorization", "Bearer $autoToken").get().build()
            ).execute().use { r ->
                assertEquals(401, r.code)
            }
            http.newCall(
                Request.Builder().url("$base/api/v1/translate/capabilities")
                    .header("Authorization", "Bearer $rotatedToken").get().build()
            ).execute().use { r ->
                assertEquals(200, r.code)
            }

            // Revoking token in LAN mode rotates/blocks old token without disabling auth
            srv.revokeToken()
            http.newCall(
                Request.Builder().url("$base/api/v1/translate/capabilities")
                    .header("Authorization", "Bearer $rotatedToken").get().build()
            ).execute().use { r ->
                assertEquals(401, r.code)
            }
        } finally {
            srv.stop()
        }
    }

    @Test
    fun textBatch_rejectsOversizedJsonPayload() {
        val srv = PcTranslationServer()
        val st = srv.start(PcTranslationServerConfig(bindLan = false, port = 0)).getOrThrow()
        try {
            val base = "http://127.0.0.1:${st.port}"
            val oversized = "x".repeat(PcTranslationServer.MAX_JSON_REQUEST_BYTES + 128)
            val outcome = runCatching {
                http.newCall(
                    Request.Builder().url("$base/api/v1/translate/text")
                        .post(oversized.toRequestBody(mediaJson))
                        .build()
                ).execute().use { it.code }
            }
            // Server either returns HTTP 413 immediately or closes the connection mid-stream
            if (outcome.isSuccess) {
                assertEquals(413, outcome.getOrThrow())
            } else {
                assertTrue(outcome.exceptionOrNull() is java.io.IOException)
            }
        } finally {
            srv.stop()
        }
    }

    @Test
    fun browserCsrfGuards_rejectCrossOriginAndNonJsonPostRequests() {
        val srv = PcTranslationServer()
        val st = srv.start(PcTranslationServerConfig(bindLan = false, port = 0)).getOrThrow()
        try {
            val base = "http://127.0.0.1:${st.port}"
            val textMedia = "text/plain; charset=utf-8".toMediaType()
            http.newCall(
                Request.Builder().url("$base/api/v1/translate/capabilities")
                    .header("Origin", "https://evil.example")
                    .get().build()
            ).execute().use { assertEquals(403, it.code) }

            http.newCall(
                Request.Builder().url("$base/api/v1/translate/capabilities")
                    .header("Sec-Fetch-Site", "cross-site")
                    .get().build()
            ).execute().use { assertEquals(403, it.code) }

            http.newCall(
                Request.Builder().url("$base/api/v1/translate/chapter")
                    .post("""{"mangaId":1,"chapterId":2,"pageCount":3}""".toRequestBody(textMedia))
                    .build()
            ).execute().use { assertEquals(415, it.code) }
        } finally {
            srv.stop()
        }
    }
}
