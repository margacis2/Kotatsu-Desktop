package com.margacis2.kotatsu

import com.margacis2.kotatsu.ai.translation.*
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
            assertEquals(null, svc.getCachedResult("k1", expectedTargetLanguage = "es"))
            svc.removeCachedTranslation("k1")
            assertEquals(null, svc.getCachedResult("k1"))
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun compositePipeline_preservesColorInBothOrdersAndMixedChapterStates() = runBlocking {
        val tmpDir = Files.createTempDirectory("kotatsu-trans-color-order").toFile()
        try {
            val svc = DesktopTranslationService(
                modelManager = DesktopTranslationModelManager(File(tmpDir, "models")),
                cacheRootDir = File(tmpDir, "cache")
            )
            // Build colorful 300x300 artwork (rich blue background + warm skin region + white bubble)
            val colorArtwork = BufferedImage(300, 300, BufferedImage.TYPE_INT_ARGB).apply {
                val g = createGraphics()
                g.color = Color(30, 120, 220) // rich blue sky
                g.fillRect(0, 0, 300, 300)
                g.color = Color.WHITE // speech bubble
                g.fillOval(50, 40, 200, 110)
                g.dispose()
            }
            val colorFile = File(tmpDir, "orig_colorized.png")
            javax.imageio.ImageIO.write(colorArtwork, "png", colorFile)
            val origColorBeforeBytes = colorFile.readBytes()

            // Healed grayscale inpainted artwork (e.g. from LaMa)
            val inpaintedArtwork = BufferedImage(300, 300, BufferedImage.TYPE_INT_ARGB).apply {
                val g = createGraphics()
                g.color = Color(130, 130, 130) // monochrome backdrop
                g.fillRect(0, 0, 300, 300)
                g.color = Color(250, 250, 250) // cleaned bubble interior
                g.fillOval(50, 40, 200, 110)
                g.dispose()
            }

            val pageKey = "m1_c1_p0"
            val dir = svc.pageDir(pageKey).apply { mkdirs() }
            javax.imageio.ImageIO.write(colorArtwork, "png", File(dir, "translated.png"))
            javax.imageio.ImageIO.write(inpaintedArtwork, "png", File(dir, "inpainted.png"))

            val regionsJson = """
                [
                  {
                    "index": 0,
                    "bubbleBox": {"left":0.17,"top":0.13,"right":0.83,"bottom":0.50},
                    "textBoxes": [{"left":0.30,"top":0.22,"right":0.70,"bottom":0.40}],
                    "isBubble": true,
                    "isVerticalSource": true,
                    "sourceLanguage": "ja",
                    "sourceText": "テスト",
                    "translatedText": "Color stays!",
                    "ocrConfidence": 0.95,
                    "ocrModelId": "manga_ocr",
                    "translationProviderId": "online:test"
                  },
                  {
                    "index": 1,
                    "bubbleBox": {"left":0.20,"top":0.65,"right":0.80,"bottom":0.85},
                    "textBoxes": [{"left":0.25,"top":0.68,"right":0.75,"bottom":0.82}],
                    "isBubble": false,
                    "isVerticalSource": false,
                    "sourceLanguage": "ja",
                    "sourceText": "ドン！",
                    "translatedText": "BOOM!",
                    "ocrConfidence": 0.90,
                    "ocrModelId": "manga_ocr",
                    "translationProviderId": "online:test"
                  }
                ]
            """.trimIndent()
            File(dir, "meta.json").writeText(
                """{"version":1,"pageKey":"$pageKey","contentSha256":"abc","imageWidth":300,"imageHeight":300,"detectedLanguage":"ja","targetLanguage":"en","detectorModelId":"det","ocrModelId":"ocr","translationProviderId":"online:test","inpaintModelId":"lama","inpaintingApplied":true,"processingMs":15,"regions":$regionsJson}"""
            )

            // Order A: Original -> Colorize -> Translate (reuse existing colorFile with isFromOriginalColorized=true)
            val orderAOut = File(tmpDir, "orderA.png")
            val resA = svc.compositeTextOntoColorized(
                pageKey = pageKey,
                colorizedArtworkFile = colorFile,
                targetFile = orderAOut,
                isFromOriginalColorized = true,
                expectedTargetLanguage = "en"
            )
            assertTrue(resA.isSuccess)
            val imgA = javax.imageio.ImageIO.read(orderAOut)
            assertEquals(300, imgA.width)
            assertEquals(300, imgA.height)
            // Original colorized file must remain completely untouched
            assertTrue(origColorBeforeBytes.contentEquals(colorFile.readBytes()))
            // Surrounding blue sky AND non-bubble SFX region chroma remain blue (b > r + 100)
            val skyPixelA = Color(imgA.getRGB(10, 10))
            assertTrue(skyPixelA.blue > skyPixelA.red + 100, "Sky background must remain colorized in Order A")
            val sfxBgPixel = Color(imgA.getRGB(80, 210))
            assertTrue(sfxBgPixel.blue > sfxBgPixel.red + 40, "Non-bubble SFX region must preserve color chroma, not become grayscale")

            // Order B: Original -> Translate -> Colorize (text-free colorized artwork + composite)
            val orderBOut = File(tmpDir, "orderB.png")
            val resB = svc.compositeTextOntoColorized(
                pageKey = pageKey,
                colorizedArtworkFile = colorFile,
                targetFile = orderBOut,
                isFromOriginalColorized = false,
                expectedTargetLanguage = "en"
            )
            assertTrue(resB.isSuccess)
            val imgB = javax.imageio.ImageIO.read(orderBOut)
            val skyPixelB = Color(imgB.getRGB(10, 10))
            assertTrue(skyPixelB.blue > skyPixelB.red + 100, "Sky background must remain colorized in Order B")

            // Mixed chapter page stage classification
            assertEquals(DesktopPageProcessingStage.ORIGINAL, svc.resolvePageStage("unprocessed", hasOriginalColorized = false, hasTranslatedAndColorized = false))
            assertEquals(DesktopPageProcessingStage.COLORIZED, svc.resolvePageStage("only_col", hasOriginalColorized = true, hasTranslatedAndColorized = false))
            assertEquals(DesktopPageProcessingStage.TRANSLATED, svc.resolvePageStage(pageKey, hasOriginalColorized = false, hasTranslatedAndColorized = false))
            assertEquals(DesktopPageProcessingStage.TRANSLATED_AND_COLORIZED, svc.resolvePageStage(pageKey, hasOriginalColorized = true, hasTranslatedAndColorized = false))
            assertEquals(DesktopPageProcessingStage.TRANSLATED_AND_COLORIZED, svc.resolvePageStage("comp_done", hasOriginalColorized = false, hasTranslatedAndColorized = true))
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
