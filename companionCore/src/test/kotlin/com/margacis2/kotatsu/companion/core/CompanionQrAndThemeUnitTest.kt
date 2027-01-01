package com.margacis2.kotatsu.companion.core

import com.margacis2.kotatsu.companion.core.colorization.SharedColorizationCatalog
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class CompanionQrAndThemeUnitTest {

    private val validFingerprint = "71d719041e39d29c" + "0".repeat(48)

    @Test
    fun parseQrWithDiagnostics_acceptsValidPayload() {
        val now = 1_700_000_000_000L
        val payload = CompanionPairingPayload(
            version = 1,
            pcName = "Desktop",
            hosts = listOf("10.50.234.223", "192.168.1.10"),
            port = 8443,
            fingerprint = validFingerprint,
            code = "H38F-AE6S",
            expiresAt = now + 300_000L
        )
        val res = CompanionPairingPayload.parseQrWithDiagnostics(payload.toQrUri(), nowMs = now)
        assertIs<QrPayloadValidation.Valid>(res)
        assertEquals("Desktop", res.payload.pcName)
        assertEquals(8443, res.payload.port)
        assertEquals(listOf("10.50.234.223", "192.168.1.10"), res.payload.hosts)
    }

    @Test
    fun parseQrWithDiagnostics_rejectsExpiredTamperedAndUnsupported() {
        val now = 1_700_000_000_000L
        val expiredUri = "kotatsu-pair://v1?n=PC&h=10.0.0.2&p=8443&fp=$validFingerprint&c=ABCD-1234&e=${now - 5000}"
        val expRes = CompanionPairingPayload.parseQrWithDiagnostics(expiredUri, nowMs = now)
        assertIs<QrPayloadValidation.Invalid>(expRes)
        assertTrue(expRes.reason.contains("expired", ignoreCase = true))

        val badFpUri = "kotatsu-pair://v1?n=PC&h=10.0.0.2&p=8443&fp=deadbeef&c=ABCD-1234&e=${now + 60_000}"
        val fpRes = CompanionPairingPayload.parseQrWithDiagnostics(badFpUri, nowMs = now)
        assertIs<QrPayloadValidation.Invalid>(fpRes)

        val badVerUri = "kotatsu-pair://v9?n=PC&h=10.0.0.2&p=8443&fp=$validFingerprint&c=ABCD-1234&e=${now + 60_000}"
        val verRes = CompanionPairingPayload.parseQrWithDiagnostics(badVerUri, nowMs = now)
        assertIs<QrPayloadValidation.Invalid>(verRes)
        assertTrue(verRes.reason.contains("protocol", ignoreCase = true))
    }

    @Test
    fun themeDtoRoundtrip_preservesColorsAndMode() {
        val dto = CompanionThemeDto(
            themeMode = "MIDNIGHT_BLUE",
            visualStyle = "GLASS",
            isSystemDark = true,
            accentColorHex = 0xFF82B1FF,
            primaryColorHex = 0xFF82B1FF,
            secondaryColorHex = 0xFF90CAF9,
            backgroundColorHex = 0xFF0B132B,
            surfaceColorHex = 0xFF111A36,
            cardColorHex = 0xFF1C2541,
            updatedAt = 1_700_000_000_000L
        )
        val encoded = Json.encodeToString(dto)
        val decoded = Json.decodeFromString<CompanionThemeDto>(encoded)
        assertEquals(dto, decoded)
    }

    @Test
    fun colorizationCatalog_allModelsHaveValidHttpsUrls() {
        val models = SharedColorizationCatalog.models
        assertEquals(14, models.size)
        assertEquals(models.size, models.map { it.id }.toSet().size)
        models.forEach { spec ->
            assertTrue(spec.expectedSizeBytes > 0L)
            spec.allFiles().forEach { comp ->
                assertTrue(comp.downloadUrl.startsWith("https://"))
            }
        }
    }

    @Test
    fun syncMerger_preservesDeletionTombstoneOverOlderRemote() {
        val now = 1_700_000_100_000L
        val seriesKey = CompanionSyncMerger.buildSeriesKey(42L, "Test Manga", "MANGADEX")
        val chKey = CompanionSyncMerger.buildChapterSyncKey(42L, "MANGADEX", 7L, 1f, "Ch 1")
        val deletedLocal = CompanionProgressRecord(
            syncKey = chKey,
            seriesKey = seriesKey,
            mangaId = 42L,
            mangaTitle = "Test Manga",
            sourceName = "MANGADEX",
            chapterId = 7L,
            chapterNumber = 1f,
            pageIndex = 3,
            totalPages = 20,
            updatedAt = now,
            deviceId = "android-1",
            deviceName = "Android",
            isDeleted = true
        )
        val olderRemote = deletedLocal.copy(
            pageIndex = 5,
            updatedAt = now - 30_000L,
            deviceId = "win-1",
            deviceName = "Windows",
            isDeleted = false
        )
        val merged = CompanionSyncMerger.mergeProgress(listOf(deletedLocal), listOf(olderRemote))
        assertEquals(1, merged.merged.size)
        assertTrue(merged.merged.first().isDeleted)
    }
}
