package com.margacis2.kotatsu.companion.core.translation

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TranslationCoreTest {

    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }

    @Test
    fun catalogModels_haveVerifiedChecksumsSizesAndOpenSourceLicenses() {
        val models = SharedTranslationCatalog.models
        assertTrue(models.size >= 12)
        val ids = models.map { it.id }
        assertEquals(ids.size, ids.toSet().size, "Duplicate translation model IDs")

        val hexRegex = Regex("^[0-9a-f]{64}$")
        for (purpose in SharedTranslationPurpose.entries) {
            val group = SharedTranslationCatalog.byPurpose(purpose)
            assertTrue(group.isNotEmpty(), "Missing models for $purpose")
            assertNotNull(SharedTranslationCatalog.defaultForPurpose(purpose))
        }

        for (spec in models) {
            assertTrue(spec.name.isNotBlank())
            assertTrue(spec.repoUrl.startsWith("https://"))
            assertFalse(spec.license.contains("NC", ignoreCase = false), "Disallowed non-commercial license in ${spec.id}")
            assertTrue(spec.components.isNotEmpty(), "No downloadable components for ${spec.id}")

            val componentSizeSum = spec.components.sumOf { it.expectedSizeBytes }
            assertEquals(spec.expectedSizeBytes, componentSizeSum, "Size mismatch on ${spec.id}")

            for (comp in spec.components) {
                assertTrue(comp.downloadUrl.startsWith("https://"), "Invalid URL on ${spec.id}/${comp.role}")
                assertTrue(comp.expectedSizeBytes > 0L, "Invalid size on ${spec.id}/${comp.role}")
                assertTrue(hexRegex.matches(comp.sha256), "Invalid SHA-256 on ${spec.id}/${comp.role}")
            }
        }
    }

    @Test
    fun languageTranslatorResolution_mapsSupportedScriptsAccurately() {
        assertEquals("opus_mt_ja_en_int8", SharedTranslationCatalog.resolveTranslatorIdForLanguage("ja"))
        assertEquals("opus_mt_ja_en_int8", SharedTranslationCatalog.resolveTranslatorIdForLanguage("jpn"))
        assertEquals("opus_mt_ko_en_int8", SharedTranslationCatalog.resolveTranslatorIdForLanguage("ko"))
        assertEquals("opus_mt_zh_en_int8", SharedTranslationCatalog.resolveTranslatorIdForLanguage("zh"))
        assertEquals("opus_mt_zh_en_int8", SharedTranslationCatalog.resolveTranslatorIdForLanguage("zh-Hant"))
        assertNull(SharedTranslationCatalog.resolveTranslatorIdForLanguage("fr"))
    }

    @Test
    fun pcProtocolDtos_roundTripViaJsonCleanly() {
        val caps = PcTranslateCapabilitiesDto(
            available = true,
            engineName = "Desktop Translator",
            version = "1.0",
            supportedSourceLanguages = listOf("ja", "ko", "zh")
        )
        val capsJson = json.encodeToString(caps)
        assertEquals(caps, json.decodeFromString<PcTranslateCapabilitiesDto>(capsJson))

        val req = PcTranslatePageRequest(
            mangaId = 42L,
            chapterId = 7L,
            pageIndex = 3,
            pageSha256 = "deadbeef",
            sourceLanguageHint = "ja",
            imageBase64 = "AAAA",
            imageWidth = 800,
            imageHeight = 1200,
            contextLines = listOf("Hold on!", "Who is there?"),
            performInpainting = true
        )
        assertEquals(req, json.decodeFromString<PcTranslatePageRequest>(json.encodeToString(req)))

        val resp = PcTranslatePageResponse(
            success = true,
            detectedLanguage = "ja",
            imageWidth = 800,
            imageHeight = 1200,
            blocks = listOf(
                PcTranslatedBlockDto(0, 0.1f, 0.1f, 0.4f, 0.3f, true, true, "ja", "待て！", "Wait!", 0.94f)
            ),
            translatedImageBase64 = "BBBB",
            inpaintingApplied = true,
            providerName = "pc_opus",
            processingMs = 450L
        )
        assertEquals(resp, json.decodeFromString<PcTranslatePageResponse>(json.encodeToString(resp)))

        val job = PcTranslateJobStatusDto("job-1", "RUNNING", completedPages = 12, totalPages = 20, currentStage = "TRANSLATING", errorMessage = null)
        assertEquals(job, json.decodeFromString<PcTranslateJobStatusDto>(json.encodeToString(job)))
    }
}
