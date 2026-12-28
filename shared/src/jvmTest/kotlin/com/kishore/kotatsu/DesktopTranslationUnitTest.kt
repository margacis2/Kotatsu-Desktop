package com.kishore.kotatsu

import com.kishore.kotatsu.ai.translation.*
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class DesktopTranslationUnitTest {

    @Test
    fun languageDetector_identifiesScriptsCorrectly() {
        assertEquals("ja", DesktopLanguageDetector.detectFromText("こんにちは、世界！"))
        assertEquals("ko", DesktopLanguageDetector.detectFromText("안녕하세요"))
        assertEquals("zh", DesktopLanguageDetector.detectFromText("你好世界"))
        assertEquals("en", DesktopLanguageDetector.detectFromText("Hello world"))
        assertEquals("hi there", DesktopLanguageDetector.cleanOcrText("hi\u200B\n  there  "))
    }

    @Test
    fun onlineTranslator_normalizesEndpointsAndParsesJson() {
        assertEquals(
            "https://api.openai.com/v1/chat/completions",
            DesktopOnlineApiTranslator.normalizeEndpoint("https://api.openai.com/v1")
        )
        assertEquals(
            "http://127.0.0.1:11434/v1/chat/completions",
            DesktopOnlineApiTranslator.normalizeEndpoint("http://127.0.0.1:11434")
        )
        assertFailsWith<IllegalArgumentException> {
            DesktopOnlineApiTranslator.normalizeEndpoint("ftp://example.com/v1")
        }
        val parsed = DesktopOnlineApiTranslator.parseTranslationsJson(
            "```json\n{\"translations\":[{\"index\":2,\"text\":\"Wait up!\"}]}\n```",
            listOf(2)
        )
        assertEquals("Wait up!", parsed[2])
    }

    @Test
    fun onlineTranslator_handles401AndRetriesTransient429() = runBlocking {
        val srv = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port = srv.address.port
        val attempts = AtomicInteger(0)
        srv.createContext("/v1/chat/completions") { ex ->
            val auth = ex.requestHeaders.getFirst("Authorization") ?: ""
            val n = attempts.incrementAndGet()
            val (code, body) = when {
                auth.contains("bad-key") -> 401 to """{"error":{"message":"Invalid key"}}"""
                auth.contains("retry-key") && n == 1 -> 429 to """{"error":{"message":"Rate limit"}}"""
                else -> 200 to """{"choices":[{"message":{"content":"{\"translations\":[{\"index\":0,\"text\":\"Let's go!\"}]}"}}]}"""
            }
            val bytes = body.toByteArray(Charsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(code, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        srv.start()
        try {
            val base = "http://127.0.0.1:$port"
            val fail401 = DesktopOnlineApiTranslator.testConnection(base, "gpt-4o-mini", "bad-key")
            assertFalse(fail401.ok)
            assertTrue(fail401.message.contains("401"))

            attempts.set(0)
            val retried = DesktopOnlineApiTranslator.translateBatch(
                items = listOf(0 to "行こう"),
                sourceLanguage = "ja",
                endpoint = base,
                model = "gpt-4o-mini",
                apiKey = "retry-key"
            )
            assertTrue(retried.isSuccess)
            assertEquals("Let's go!", retried.getOrThrow()[0])
            assertEquals(2, attempts.get())
        } finally {
            srv.stop(0)
        }
    }

    @Test
    fun typesetter_rendersEnglishInsideBubbleWithoutModifyingCorner() {
        val img = BufferedImage(400, 400, BufferedImage.TYPE_INT_ARGB)
        val g = img.createGraphics()
        g.color = Color(25, 35, 50)
        g.fillRect(0, 0, 400, 400)
        g.color = Color.WHITE
        g.fillOval(80, 100, 240, 180)
        g.dispose()

        val reg = DesktopTranslatedRegion(
            index = 0,
            bubbleBox = DesktopNormalizedBox(0.20f, 0.25f, 0.80f, 0.70f),
            textBoxes = listOf(DesktopNormalizedBox(0.28f, 0.35f, 0.72f, 0.60f)),
            isBubble = true,
            isVerticalSource = true,
            sourceLanguage = "ja",
            sourceText = "テスト",
            translatedText = "Hello world from desktop!"
        )
        val rendered = DesktopTypesetter.renderTranslatedPage(img, listOf(reg), inpaintingApplied = false)
        assertEquals(img.getRGB(5, 5), rendered.getRGB(5, 5))
        var diffPixels = 0
        for (y in 120 until 260) {
            for (x in 100 until 300) {
                if (rendered.getRGB(x, y) != img.getRGB(x, y)) diffPixels++
            }
        }
        assertTrue(diffPixels > 100, "Expected rendered English text pixels inside speech bubble")
    }

    @Test
    fun service_cacheReadAndDeleteRoundTrip() {
        val tmpDir = Files.createTempDirectory("kotatsu-trans-test").toFile()
        try {
            val svc = DesktopTranslationService(
                modelManager = DesktopTranslationModelManager(File(tmpDir, "models")),
                cacheRootDir = File(tmpDir, "cache")
            )
            assertEquals(null, svc.getCachedResult("missing_key"))
            val dir = svc.pageDir("k1").apply { mkdirs() }
            File(dir, "translated.png").writeBytes(byteArrayOf(1, 2, 3, 4))
            File(dir, "meta.json").writeText(
                """{"version":1,"pageKey":"k1","contentSha256":"abc","imageWidth":10,"imageHeight":10,"detectedLanguage":"ja","targetLanguage":"en","detectorModelId":"det","ocrModelId":"ocr","translationProviderId":"online:gpt-4o-mini","inpaintModelId":"none","inpaintingApplied":false,"processingMs":12,"regions":[]}"""
            )
            val cached = svc.getCachedResult("k1")
            assertNotNull(cached)
            assertEquals("ja", cached.meta.detectedLanguage)
            assertNotEquals("", cached.meta.translationProviderId)
            svc.removeCachedTranslation("k1")
            assertEquals(null, svc.getCachedResult("k1"))
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
