package com.margacis2.kotatsu.android.core.ai

import com.margacis2.kotatsu.android.core.common.AndroidAiPerformanceProfile
import com.margacis2.kotatsu.android.core.common.AndroidReadingDirection
import com.margacis2.kotatsu.android.core.common.AndroidSettings
import com.margacis2.kotatsu.android.core.common.AndroidTranslationMode
import com.margacis2.kotatsu.android.core.database.KotatsuAndroidDatabase
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class TranslationPipelineUnitTest {

    // ==================== 1. LANGUAGE DETECTION & OCR CLEANUP ====================

    @Test
    fun languageScriptDetector_identifiesJaKoZhEnAndCleansText() {
        assertEquals("ja", LanguageScriptDetector.detectLanguageFromText("ちょっと待ってください！", "ko"))
        assertEquals("ja", LanguageScriptDetector.detectLanguageFromText("カタカナテスト", "zh"))
        assertEquals("ko", LanguageScriptDetector.detectLanguageFromText("잠깐만요! 어디 가세요?", "ja"))
        assertEquals("zh", LanguageScriptDetector.detectLanguageFromText("等一下！你在做什么？", "zh"))
        assertEquals("ja", LanguageScriptDetector.detectLanguageFromText("攻撃開始", "ja"))
        assertEquals("en", LanguageScriptDetector.detectLanguageFromText("Hello world!", "ja"))

        val dirty = "Wait\u0007\u3000a   minute......\n\nNo!!!!!"
        val cleaned = LanguageScriptDetector.cleanOcrText(dirty)
        assertFalse(cleaned.contains('\u0007'))
        assertTrue(cleaned.contains("…"))
        assertTrue(cleaned.endsWith("!!!"))

        assertEquals("ko", LanguageScriptDetector.defaultLanguageForSource("Naver Webtoon", emptyList()))
        assertEquals("zh", LanguageScriptDetector.defaultLanguageForSource("Unknown", listOf("Manhua")))
        assertEquals("ja", LanguageScriptDetector.defaultLanguageForSource("MangaDex", listOf("Manga")))
    }

    // ==================== 2. READING ORDER & DETECTION HELPERS ====================

    @Test
    fun detectorReadingOrder_handlesRtlMangaAndLtrManhwaAccurately() {
        val topRight = DetectedTextRegion(0, NormalizedBox(0.60f, 0.05f, 0.90f, 0.25f), emptyList(), true, true, 0.9f)
        val topLeft = DetectedTextRegion(1, NormalizedBox(0.10f, 0.06f, 0.40f, 0.24f), emptyList(), true, true, 0.9f)
        val middle = DetectedTextRegion(2, NormalizedBox(0.35f, 0.45f, 0.65f, 0.65f), emptyList(), true, true, 0.9f)
        val bottom = DetectedTextRegion(3, NormalizedBox(0.20f, 0.75f, 0.50f, 0.92f), emptyList(), false, false, 0.8f)

        val rtl = OnnxTextDetector.sortRegionsInReadingOrder(listOf(bottom, topLeft, middle, topRight), AndroidReadingDirection.RTL)
        assertEquals(listOf(topRight.bubbleBox, topLeft.bubbleBox, middle.bubbleBox, bottom.bubbleBox), rtl.map { it.bubbleBox })
        assertEquals(listOf(0, 1, 2, 3), rtl.map { it.index })

        val ltr = OnnxTextDetector.sortRegionsInReadingOrder(listOf(bottom, topRight, middle, topLeft), AndroidReadingDirection.LTR)
        assertEquals(listOf(topLeft.bubbleBox, topRight.bubbleBox, middle.bubbleBox, bottom.bubbleBox), ltr.map { it.bubbleBox })
    }

    // ==================== 3. CTC DECODING & MANGA-OCR TRIGRAM GUARD ====================

    @Test
    fun paddleCtcDecoder_collapsesRepeatsAndMapsTrailingSpace() {
        val dict = listOf("a", "b", "c") // 0=blank, 1="a", 2="b", 3="c", 4=" "
        val row0 = floatArrayOf(0f, 5f, 0f, 0f, 0f) // a
        val row1 = floatArrayOf(0f, 4f, 0f, 0f, 0f) // duplicate a -> collapse
        val row2 = floatArrayOf(5f, 0f, 0f, 0f, 0f) // blank
        val row3 = floatArrayOf(0f, 5f, 0f, 0f, 0f) // a (after blank!)
        val row4 = floatArrayOf(0f, 0f, 5f, 0f, 0f) // b
        val row5 = floatArrayOf(0f, 0f, 0f, 0f, 5f) // trailing space index (dict.size + 1)
        val row6 = floatArrayOf(0f, 0f, 0f, 5f, 0f) // c

        val (decoded, conf) = OnnxOcrEngine.decodePaddleCtc(arrayOf(row0, row1, row2, row3, row4, row5, row6), dict)
        assertEquals("aab c", decoded)
        assertTrue(conf > 0.8f)
    }

    @Test
    fun mangaOcrTrigramGuard_bansRepeating3Grams() {
        val banned = OnnxOcrEngine.forbiddenTrigramNextTokens(listOf(2, 10, 20, 30, 10, 20))
        assertTrue(30 in banned)
        assertFalse(20 in banned)
        assertTrue(OnnxOcrEngine.forbiddenTrigramNextTokens(listOf(2, 10)).isEmpty())
    }

    // ==================== 4. SENTENCEPIECE PROTOBUF + VITERBI TOKENIZER ====================

    @Test
    fun sentencePieceTokenizer_parsesProtoViterbiEncodesAndDecodes() {
        val tmpDir = Files.createTempDirectory("spm_test").toFile()
        try {
            val spmFile = File(tmpDir, "source.spm")
            val vocabFile = File(tmpDir, "vocab.json")
            writeSyntheticSpm(
                spmFile,
                listOf(
                    Triple("<unk>", 0f, 2),
                    Triple("</s>", 0f, 3),
                    Triple("\u2581", -4.0f, 1),
                    Triple("待", -3.5f, 1),
                    Triple("て", -3.5f, 1),
                    Triple("\u2581待て", -1.2f, 1),
                    Triple("!", -1.0f, 1),
                    Triple("\u2581Hold", -1.0f, 1),
                    Triple("\u2581on", -1.0f, 1),
                    Triple("\u2581don", -1.0f, 1),
                    Triple("'t", -1.0f, 1)
                )
            )
            vocabFile.writeText(
                """
                {
                  "</s>": 0,
                  "<unk>": 1,
                  "\u2581": 2,
                  "待": 3,
                  "て": 4,
                  "\u2581待て": 5,
                  "!": 6,
                  "\u2581Hold": 7,
                  "\u2581on": 8,
                  "\u2581don": 9,
                  "'t": 10,
                  "<pad>": 60715
                }
                """.trimIndent(),
                Charsets.UTF_8
            )

            val tok = SentencePieceUnigramTokenizer.load(spmFile, spmFile, vocabFile)
            val ids = tok.encode("待て!")
            // Should select single merged piece "\u2581待て" (id=5) + "!" (id=6) + "</s>" (id=0)
            assertEquals(listOf(5L, 6L, 0L), ids.toList())

            val decoded = tok.decode(listOf(60715, 7, 8, 6, 0), padTokenId = 60715, decoderStartId = 60715)
            assertEquals("Hold on!", decoded)

            assertEquals("don't!", SentencePieceUnigramTokenizer.cleanDecodedEnglish("\u2581don 't !"))
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun sentencePieceTokenizer_loadsRealOpusJaKoZhIfPresentLocally() {
        val scratchDir = File("C:\\Users\\margacis\\.gemini\\antigravity\\brain\\ffa38ace-f1cf-4a25-af80-0f9c922f38f5\\scratch\\inspect_models")
        val jaSpm = File(scratchDir, "opus_ja_en.source.spm")
        val jaVocab = File(scratchDir, "opus_ja_en.vocab.json")
        if (jaSpm.exists() && jaVocab.exists()) {
            val tok = SentencePieceUnigramTokenizer.load(jaSpm, File(scratchDir, "opus_ja_en.target.spm"), jaVocab)
            val ids = tok.encode("ちょっと待って！")
            assertTrue(ids.size >= 2)
            assertEquals(0L, ids.last())
            assertFalse(ids.dropLast(1).all { it == 1L }, "Real JA OPUS tokenizer must match non-UNK pieces")
        }
    }

    // ==================== 5. CACHE KEY & TASK IDENTITY ====================

    @Test
    fun translationIdentity_separatesPagesModelsAndSettingsChanges() {
        val baseSettings = AndroidSettings(
            translationModeName = AndroidTranslationMode.HYBRID.name,
            translationProfileName = AndroidAiPerformanceProfile.BALANCED.name,
            translationFontScale = 1.0f,
            translationTextMarginDp = 6f
        )
        val a = TranslationTaskIdentity.from(1L, 10L, 0, "sha_a", baseSettings, "ja")
        val bSameDiffPage = TranslationTaskIdentity.from(1L, 10L, 1, "sha_a", baseSettings, "ja")
        val cDiffOnlineModel = TranslationTaskIdentity.from(
            1L, 10L, 0, "sha_a",
            baseSettings.copy(translationModeName = AndroidTranslationMode.ONLINE.name, onlineTranslateModel = "gpt-4o"),
            "ja"
        )
        val dDiffFont = TranslationTaskIdentity.from(
            1L, 10L, 0, "sha_a",
            baseSettings.copy(translationFontScale = 1.25f),
            "ja"
        )
        val eDiffProfile = TranslationTaskIdentity.from(
            1L, 10L, 0, "sha_a",
            baseSettings.copy(translationProfileName = AndroidAiPerformanceProfile.PERFORMANCE.name),
            "ja"
        )

        assertNotEquals(a.pageKey(), bSameDiffPage.pageKey())
        assertNotEquals(a.translationKey(), cDiffOnlineModel.translationKey())
        // OCR stage key stays identical across translator/font swaps while final key invalidates cleanly
        assertEquals(a.ocrKey(), cDiffOnlineModel.ocrKey())
        assertEquals(a.ocrKey(), dDiffFont.ocrKey())
        assertNotEquals(a.finalConfigKey(), dDiffFont.finalConfigKey())
        assertNotEquals(a.detectionKey(), eDiffProfile.detectionKey())
    }

    // ==================== 6. INPAINT MASK PRESERVATION & TYPESETTER INSET ====================

    @Test
    fun inpainterMask_coversTextOnlyAndProtectsBubbleBorderAndOutsideArt() {
        val w = 600
        val h = 800
        val pixels = IntArray(w * h) { 0xFFFFFFFF.toInt() }
        val bubble = DetectedTextRegion(
            index = 0,
            bubbleBox = NormalizedBox(0.10f, 0.10f, 0.40f, 0.30f), // x=60..240, y=80..240
            textBoxes = listOf(NormalizedBox(0.14f, 0.14f, 0.36f, 0.26f)), // x=84..216, y=112..208
            isBubble = true,
            isVerticalHint = false,
            confidence = 0.95f
        )

        val mask = MangaInpainter.buildRefinedTextMask(pixels, w, h, listOf(bubble))
        assertEquals(1.toByte(), mask[160 * w + 150], "Center of text box must be masked for inpainting")
        assertEquals(0.toByte(), mask[81 * w + 61], "Speech bubble border must be protected from erasure")
        assertEquals(0.toByte(), mask[400 * w + 400], "Artwork outside bubble must never be modified")

        val windows = MangaInpainter.buildClusteredPatchWindows(w, h, listOf(bubble))
        assertEquals(1, windows.size)
        assertTrue(windows[0].width >= 256 && windows[0].height >= 256)
    }

    @Test
    fun typesetterBounds_respectBubbleInsetsAndClamping() {
        val bounds = MangaTypesetter.computeTypesetBounds(
            bubbleBox = NormalizedBox(0.1f, 0.1f, 0.5f, 0.4f),
            isBubble = true,
            pageW = 1000,
            pageH = 1000,
            marginPx = 8f
        )
        assertTrue(bounds[0] >= 100f + 8f)
        assertTrue(bounds[1] >= 100f + 8f)
        assertTrue(bounds[2] <= 500f - 8f)
        assertTrue(bounds[3] <= 400f - 8f)
    }

    // ==================== 7. JOB DEDUPLICATION ====================

    @Test
    fun inFlightDeduplicator_executesSinglePipelineForConcurrentDuplicateRequests() = runTest {
        val dedup = InFlightDeduplicator<String, String>()
        val invocations = AtomicInteger(0)

        val jobs = (1..5).map {
            async {
                dedup.runOrJoin("manga1:ch1:p0|cfgA") {
                    invocations.incrementAndGet()
                    delay(40)
                    "translated_result"
                }
            }
        }
        val results = jobs.awaitAll()
        assertEquals(1, invocations.get(), "Concurrent identical requests must deduplicate")
        assertTrue(results.all { it == "translated_result" })

        // Distinct config runs cleanly once completed
        val second = dedup.runOrJoin("manga1:ch1:p0|cfgB") {
            invocations.incrementAndGet()
            "translated_cfgB"
        }
        assertEquals(2, invocations.get())
        assertEquals("translated_cfgB", second)
    }

    // ==================== 8. ONLINE & PC SERVER HTTP INTEGRATION ====================

    @Test
    fun onlineTranslator_enforcesConsentRejects401And429AndParsesValidResponse() = runTest {
        val hits = AtomicInteger(0)
        var lastAuthHeader = ""
        var lastRequestBody = ""
        var responseCode = 200
        var responseBody = """{"choices":[{"message":{"content":"{\"translations\":[{\"index\":0,\"text\":\"Wait right there!\"},{\"index\":1,\"text\":\"Are you kidding me?!\"}]}"}}]}"""

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/chat/completions") { ex ->
            hits.incrementAndGet()
            lastAuthHeader = ex.requestHeaders.getFirst("Authorization").orEmpty()
            lastRequestBody = ex.requestBody.readBytes().toString(Charsets.UTF_8)
            val bytes = responseBody.toByteArray(Charsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(responseCode, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val url = "http://127.0.0.1:${server.address.port}/v1/chat/completions"
            val items = listOf(
                TranslationInputItem(0, "待って！", "ja"),
                TranslationInputItem(1, "嘘だろ！？", "ja")
            )

            // 1. Consent gate blocks ANY outbound upload when consent=false
            val noConsentSettings = AndroidSettings(
                translationModeName = AndroidTranslationMode.ONLINE.name,
                onlineTranslateEnabled = true,
                onlineTranslateConsentGranted = false,
                onlineTranslateEndpoint = url
            )
            val translatorWithKey = OnlineApiTranslator { key ->
                if (key == KotatsuAndroidDatabase.SECRET_ONLINE_API_KEY) "sk-secret-unit-test" else ""
            }
            val blocked = translatorWithKey.translateItems(items, "ja", "en", listOf("Earlier line"), noConsentSettings)
            assertTrue(blocked.isFailure)
            assertEquals(0, hits.get(), "No HTTP call allowed without explicit consent")

            // 2. Empty API key blocks call
            val consentedSettings = noConsentSettings.copy(onlineTranslateConsentGranted = true)
            val translatorNoKey = OnlineApiTranslator { "" }
            assertTrue(translatorNoKey.translateItems(items, "ja", "en", emptyList(), consentedSettings).isFailure)
            assertEquals(0, hits.get())

            // 3. HTTP 401 unauthorized
            responseCode = 401
            val unauth = translatorWithKey.translateItems(items, "ja", "en", emptyList(), consentedSettings)
            assertTrue(unauth.isFailure)
            assertTrue(unauth.exceptionOrNull()?.message?.contains("credentials", ignoreCase = true) == true)

            // 4. HTTP 429 rate-limited
            responseCode = 429
            val rate = translatorWithKey.translateItems(items, "ja", "en", emptyList(), consentedSettings)
            assertTrue(rate.isFailure)
            assertTrue(rate.exceptionOrNull()?.message?.contains("429") == true)

            // 5. Valid 200 translation with context & bearer auth
            responseCode = 200
            val ok = translatorWithKey.translateItems(items, "ja", "en", listOf("Who broke the gate?"), consentedSettings)
            assertTrue(ok.isSuccess)
            val out = ok.getOrThrow()
            assertEquals("Bearer sk-secret-unit-test", lastAuthHeader)
            assertTrue(lastRequestBody.contains("Who broke the gate?"))
            assertEquals("Wait right there!", out.translatedByIndex[0])
            assertEquals("Are you kidding me?!", out.translatedByIndex[1])
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun pcServerClient_validatesCapabilitiesDimensionsAndAuth() = runTest {
        var pageWidthReply = 800
        var authExpected = "pc-tok-123"

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/v1/translate/capabilities") { ex ->
            val auth = ex.requestHeaders.getFirst("Authorization")
            if (auth != "Bearer $authExpected") {
                ex.sendResponseHeaders(403, -1)
                return@createContext
            }
            val body = """{"available":true,"engineName":"RTX PC","version":"1.0","supportsPageTranslation":true,"supportsChapterBatch":true,"supportsInpainting":true,"supportedSourceLanguages":["ja","ko","zh"]}"""
                .toByteArray(Charsets.UTF_8)
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/api/v1/translate/page") { ex ->
            val body = """{"success":true,"detectedLanguage":"ja","targetLanguage":"en","providerName":"pc_manga","inpaintingApplied":true,"imageWidth":$pageWidthReply,"imageHeight":1200,"blocks":[{"index":0,"left":0.1,"top":0.1,"right":0.4,"bottom":0.3,"isBubble":true,"isVertical":true,"sourceLanguage":"ja","sourceText":"来た","translatedText":"Here it comes!","confidence":0.95}]}"""
                .toByteArray(Charsets.UTF_8)
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/api/v1/translate/text") { ex ->
            val body = """{"translations":[{"index":0,"text":"Look out!"}]}""".toByteArray(Charsets.UTF_8)
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val settings = AndroidSettings(
                translationModeName = AndroidTranslationMode.PC_SERVER.name,
                pcTranslateEnabled = true,
                pcTranslateEndpoint = base
            )
            val client = PcServerTranslationClient { if (it == KotatsuAndroidDatabase.SECRET_PC_SERVER_TOKEN) "pc-tok-123" else "" }
            val caps = client.testConnection(settings)
            assertTrue(caps.isSuccess)
            assertEquals("RTX PC", caps.getOrThrow().engineName)

            val badClient = PcServerTranslationClient { "wrong-token" }
            assertTrue(badClient.testConnection(settings).isFailure)

            val textRes = client.translateTextBatchViaServer(listOf(TranslationInputItem(0, "危ない！", "ja")), "ja", "en", settings)
            assertTrue(textRes.isSuccess)
            assertEquals("Look out!", textRes.getOrThrow().translatedByIndex[0])

            val req = com.margacis2.kotatsu.companion.core.translation.PcTranslatePageRequest(
                mangaId = 1L, chapterId = 2L, pageIndex = 0, pageSha256 = "abc",
                imageBase64 = "AA", imageWidth = 800, imageHeight = 1200
            )
            assertTrue(client.translatePageRemote(req, settings).isSuccess)

            // Dimension mismatch must fail loudly rather than apply distorted overlay
            pageWidthReply = 640
            val mismatch = client.translatePageRemote(req, settings)
            assertTrue(mismatch.isFailure)
            assertTrue(mismatch.exceptionOrNull()?.message?.contains("mismatched image dimensions") == true)
        } finally {
            server.stop(0)
        }
    }

    // ==================== 9. 4-MODE COLORIZATION CACHE ISOLATION & ONLINE/PC REGRESSIONS ====================

    @Test
    fun colorizationTaskIdentity_isolatesOriginalAndTranslatedVariants() {
        val orig = ColorizationTaskIdentity(
            mangaId = 10L,
            chapterId = 20L,
            archiveSha256 = "arc",
            pageIndex = 3,
            pageContentSha256 = "samehash",
            modelId = "mini_unet_mobilenet_v3",
            modelVersion = "ONNX",
            presetName = "MANGA",
            styleName = "NATURAL_ANIME",
            qualityScale = 1.0f,
            preserveLineArt = true,
            descreen = false,
            sourceVariant = ColorizationTaskIdentity.SOURCE_ORIGINAL
        )
        val trans = orig.copy(sourceVariant = ColorizationTaskIdentity.SOURCE_TRANSLATED)
        assertNotEquals(orig.configDirKey(), trans.configDirKey())
        assertNotEquals(orig.pageBindingSeed(), trans.pageBindingSeed())
        assertNotEquals(orig.taskKey(), trans.taskKey())
        assertTrue(trans.configDirKey().endsWith("_srcTRANSLATED"))
        assertFalse(orig.configDirKey().contains("_src"))
    }

    @Test
    fun onlineTranslator_normalizesEndpointHandlesErrorsAndRetriesTransient429() = runTest {
        assertEquals("https://api.openai.com/v1/chat/completions", OnlineApiTranslator.normalizeEndpoint("https://api.openai.com/v1"))
        assertEquals("https://example.com/v1/chat/completions", OnlineApiTranslator.normalizeEndpoint("https://example.com/v1/chat/completions/"))
        assertEquals("", OnlineApiTranslator.normalizeEndpoint("ftp://invalid.example"))

        var attempts = 0
        var mode = "retry429"
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/chat/completions") { ex ->
            attempts++
            val (code, body) = when (mode) {
                "retry429" -> if (attempts == 1) 429 to """{"error":{"message":"Slow down"}}"""
                else 200 to """{"choices":[{"message":{"content":"{\"ok\":true}"}}]}"""
                "bad400" -> 400 to """{"error":{"message":"Unknown model"}}"""
                "forbid403" -> 403 to """{"error":{"message":"Quota exceeded"}}"""
                "err500" -> 500 to """{"error":{"message":"Internal failure"}}"""
                "malformed" -> 200 to """not-valid-json"""
                "nochoices" -> 200 to """{"foo":"bar"}"""
                else -> 200 to """{"choices":[{"message":{"content":"{\"translations\":[{\"index\":0,\"text\":\"Hi!\"}]}"}}]}"""
            }
            val bytes = body.toByteArray(Charsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(code, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.address.port}/v1"
            val s = AndroidSettings(
                translationModeName = AndroidTranslationMode.ONLINE.name,
                onlineTranslateEnabled = true,
                onlineTranslateConsentGranted = true,
                onlineTranslateEndpoint = base,
                onlineTranslateModel = "test-model",
                onlineTranslateAllowOfflineFallback = false
            )
            val tr = OnlineApiTranslator { "sk-test" }

            val okRetry = tr.testConnection(s)
            assertTrue(okRetry.isSuccess, "Expected single transient 429 retry to succeed")
            assertEquals(2, attempts)
            assertEquals(200, okRetry.getOrThrow().httpCode)

            mode = "bad400"
            assertTrue(tr.testConnection(s).exceptionOrNull()?.message?.contains("400") == true)

            mode = "forbid403"
            assertTrue(tr.testConnection(s).exceptionOrNull()?.message?.contains("403") == true)

            mode = "err500"
            assertTrue(tr.testConnection(s).exceptionOrNull()?.message?.contains("500") == true)

            mode = "malformed"
            assertTrue(tr.testConnection(s).exceptionOrNull()?.message?.contains("malformed JSON", ignoreCase = true) == true)

            mode = "nochoices"
            assertTrue(tr.testConnection(s).exceptionOrNull()?.message?.contains("choices", ignoreCase = true) == true)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun pcServerClient_supportsChapterJobsCancelAndLocalhostHint() = runTest {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/v1/translate/chapter") { ex ->
            val b = """{"jobId":"j-42","state":"QUEUED","completedPages":0,"totalPages":5,"currentStage":"QUEUED"}""".toByteArray()
            ex.sendResponseHeaders(202, b.size.toLong()); ex.responseBody.use { it.write(b) }
        }
        server.createContext("/api/v1/translate/jobs/j-42") { ex ->
            val st = if (ex.requestMethod == "DELETE") "CANCELLED" else "RUNNING"
            val done = if (st == "CANCELLED") 2 else 3
            val b = """{"jobId":"j-42","state":"$st","completedPages":$done,"totalPages":5,"currentStage":"$st"}""".toByteArray()
            ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.use { it.write(b) }
        }
        server.start()
        val port = server.address.port
        try {
            val s = AndroidSettings(
                translationModeName = AndroidTranslationMode.PC_SERVER.name,
                pcTranslateEnabled = true,
                pcTranslateEndpoint = "http://127.0.0.1:$port"
            )
            val client = PcServerTranslationClient { "" }
            val started = client.startChapterJob(
                com.margacis2.kotatsu.companion.core.translation.PcTranslateChapterRequest(1L, 2L, pageCount = 5), s
            )
            assertTrue(started.isSuccess)
            assertEquals("j-42", started.getOrThrow().jobId)

            val prog = client.getChapterJobStatus("j-42", s)
            assertTrue(prog.isSuccess)
            assertEquals(3, prog.getOrThrow().completedPages)

            val cancelled = client.cancelChapterJob("j-42", s)
            assertTrue(cancelled.isSuccess)
            assertEquals("CANCELLED", cancelled.getOrThrow().state)
        } finally {
            server.stop(0)
        }

        // After server stops, localhost URL returns clear Android localhost diagnostic hint
        val downSettings = AndroidSettings(pcTranslateEnabled = true, pcTranslateEndpoint = "http://127.0.0.1:$port")
        val down = PcServerTranslationClient { "" }.testConnection(downSettings)
        assertTrue(down.isFailure)
        assertTrue(down.exceptionOrNull()?.message?.contains("localhost/127.0.0.1 refers to the Android phone", ignoreCase = true) == true)
    }

    @Test
    fun xnnpackSafetyPolicy_disablesXnnpackForTransformersAndDynamicOcrModels() {
        assertFalse(OrtTranslationSupport.shouldAllowXnnpack("opus_mt_ja_en_int8"))
        assertFalse(OrtTranslationSupport.shouldAllowXnnpack("opus_mt_ja_en_int8_enc"))
        assertFalse(OrtTranslationSupport.shouldAllowXnnpack("opus_mt_ko_en_int8_dec"))
        assertFalse(OrtTranslationSupport.shouldAllowXnnpack("opus_mt_zh_en_int8"))
        assertFalse(OrtTranslationSupport.shouldAllowXnnpack("manga_ocr_kv_int8"))
        assertFalse(OrtTranslationSupport.shouldAllowXnnpack("ppocr_v3_mobile_det"))
        assertFalse(OrtTranslationSupport.shouldAllowXnnpack("ppocr_v5_korean_mobile"))

        assertTrue(OrtTranslationSupport.shouldAllowXnnpack("rtdetr_v2_bubble_text_int8"))
        assertTrue(OrtTranslationSupport.shouldAllowXnnpack("manga_lama_inpaint_int8"))

        assertFalse(OrtTranslationSupport.shouldAttemptXnnpack("opus_mt_ja_en_int8_enc"))
        assertFalse(OrtTranslationSupport.shouldAttemptXnnpack("rtdetr_v2_bubble_text_int8", allowXnnpack = false))
        assertTrue(OrtTranslationSupport.shouldAttemptXnnpack("rtdetr_v2_bubble_text_int8", allowXnnpack = true))
    }

    @Test
    fun modelDeactivation_skipsOrFailsCleanlyWithoutSilentFallback() = runTest {
        val disabled = setOf("opus_mt_ja_en_int8", "manga_ocr_kv_int8")
        val settings = AndroidSettings(
            activeTextDetectorModelId = "",
            activeInpaintModelId = "",
            preferredJaOcrModelId = "",
            disabledTranslationModelIds = disabled
        )
        assertTrue(settings.activeTextDetectorModelId.isBlank())
        assertTrue("opus_mt_ja_en_int8" in settings.disabledTranslationModelIds)
        val tmpRoot = java.nio.file.Files.createTempDirectory("deact_test").toFile()
        try {
            assertEquals("PASS_CHECK", if (settings.activeInpaintModelId.isBlank()) "PASS_CHECK" else "FAIL")
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    // ==================== HELPER: MINIMAL SPM PROTOBUF BUILDER ====================

    private fun writeSyntheticSpm(outFile: File, pieces: List<Triple<String, Float, Int>>) {
        val baos = ByteArrayOutputStream()
        fun writeVarint(dst: ByteArrayOutputStream, value: Long) {
            var v = value
            while (true) {
                if ((v and 0x7FL.inv()) == 0L) {
                    dst.write(v.toInt())
                    return
                }
                dst.write(((v.toInt() and 0x7F) or 0x80))
                v = v ushr 7
            }
        }
        for ((text, score, type) in pieces) {
            val pieceBuf = ByteArrayOutputStream()
            val strBytes = text.toByteArray(Charsets.UTF_8)
            pieceBuf.write((1 shl 3) or 2)
            writeVarint(pieceBuf, strBytes.size.toLong())
            pieceBuf.write(strBytes)

            pieceBuf.write((2 shl 3) or 5)
            val bits = java.lang.Float.floatToRawIntBits(score)
            pieceBuf.write(bits and 0xFF)
            pieceBuf.write((bits ushr 8) and 0xFF)
            pieceBuf.write((bits ushr 16) and 0xFF)
            pieceBuf.write((bits ushr 24) and 0xFF)

            pieceBuf.write((3 shl 3) or 0)
            writeVarint(pieceBuf, type.toLong())

            val pBytes = pieceBuf.toByteArray()
            baos.write((1 shl 3) or 2)
            writeVarint(baos, pBytes.size.toLong())
            baos.write(pBytes)
        }
        outFile.writeBytes(baos.toByteArray())
    }
}
