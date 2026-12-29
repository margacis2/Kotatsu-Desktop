package com.margacis2.kotatsu.android.core.common

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CoreCommonUnitTest {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Test
    fun v1JsonSettingsDeserializeCleanlyWithV2Defaults() {
        val v1Json = """
            {
              "themeModeName": "AMOLED",
              "reducedMotion": true,
              "defaultReaderMode": "SINGLE_PAGE",
              "defaultDirection": "RTL",
              "activeColorModelId": "manga_light_v6_gan",
              "deviceId": "android-test-123"
            }
        """.trimIndent()

        val decoded = json.decodeFromString<AndroidSettings>(v1Json)
        assertEquals(AndroidThemeMode.AMOLED, decoded.themeMode)
        assertTrue(decoded.reducedMotion)
        assertEquals(AndroidReaderMode.SINGLE_PAGE.name, decoded.defaultReaderMode)
        assertEquals(AndroidReadingDirection.RTL.name, decoded.defaultDirection)
        assertEquals("android-test-123", decoded.deviceId)
        assertTrue(decoded.autoWebtoonForManhwaManhua)
        assertEquals("CLOUDFLARE", decoded.dohProvider)
    }

    @Test
    fun comicFormatClassifierDetectsManhwaManhuaWebtoonAndManga() {
        val manhwa = FormatUtils.classifyMangaFormat(
            title = "Solo Leveling",
            sourceName = "ASURA",
            sourceLocale = "en",
            sourceContentTypeName = "MANHWA"
        )
        assertEquals(DetectedFormatCategory.MANHWA, manhwa.category)
        assertTrue(manhwa.isWebtoonDefault)

        val manhua = FormatUtils.classifyMangaFormat(
            title = "Tales of Demons and Gods",
            sourceLocale = "zh",
            sourceContentTypeName = "MANGA"
        )
        assertEquals(DetectedFormatCategory.MANHUA, manhua.category)
        assertTrue(manhua.isWebtoonDefault)

        val manga = FormatUtils.classifyMangaFormat(
            title = "Berserk",
            sourceLocale = "ja",
            sourceContentTypeName = "MANGA"
        )
        assertEquals(DetectedFormatCategory.MANGA, manga.category)
        assertFalse(manga.isWebtoonDefault)
    }

    @Test
    fun sizeFormatterCoversBytesKbMbAndGb() {
        assertEquals("512 B", FormatUtils.formatSizeBytes(512L))
        assertEquals("2.0 KB", FormatUtils.formatSizeBytes(2048L))
        assertEquals("10.0 MB", FormatUtils.formatSizeBytes(10L * 1024L * 1024L))
        assertEquals("1.50 GB", FormatUtils.formatSizeBytes((1.5 * 1024 * 1024 * 1024).toLong()))
    }
}
