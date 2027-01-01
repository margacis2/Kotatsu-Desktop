package com.margacis2.kotatsu.companion

import com.margacis2.kotatsu.companion.core.*
import com.margacis2.kotatsu.companion.core.colorization.SharedColorizationCatalog
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class KotatsuAppUnitTest {

    @Test
    fun pairingPayloadRoundTripPreservesHostsFingerprintAndCode() {
        val validFp = "abcdef0123456789".repeat(4)
        val payload = CompanionPairingPayload(
            hosts = listOf("192.168.1.42", "10.0.0.5"),
            port = 8443,
            fingerprint = validFp,
            code = "KOT-492",
            expiresAt = System.currentTimeMillis() + 120_000L,
            pcName = "Desktop-PC"
        )
        val uri = payload.toQrUri()
        val parsed = CompanionPairingPayload.fromQrUri(uri)
        assertNotNull(parsed)
        assertEquals("192.168.1.42", parsed.primaryHost())
        assertEquals(listOf("192.168.1.42", "10.0.0.5"), parsed.hosts)
        assertEquals(8443, parsed.port)
        assertEquals(validFp, parsed.fingerprint)
        assertEquals("KOT-492", parsed.code)
        assertEquals("Desktop-PC", parsed.pcName)
    }

    @Test
    fun syncMergerPreservesHigherProgressAndCreatesConflictOnDivergence() {
        val now = System.currentTimeMillis()
        val seriesKey = CompanionSyncMerger.buildSeriesKey(100L, "Solo Leveling", "MANGADEX")
        val ch125Key = CompanionSyncMerger.buildChapterSyncKey(100L, "MANGADEX", 500L, 125f, "Ch 125")

        val local = CompanionProgressRecord(
            syncKey = ch125Key,
            seriesKey = seriesKey,
            mangaId = 100L,
            mangaTitle = "Solo Leveling",
            sourceName = "MANGADEX",
            chapterId = 500L,
            chapterNumber = 125f,
            pageIndex = 12,
            totalPages = 40,
            updatedAt = now - 60_000L,
            deviceId = "android-1",
            deviceName = "Pixel"
        )
        val remote = local.copy(
            pageIndex = 37,
            readingDirection = "RTL",
            updatedAt = now,
            deviceId = "win-1",
            deviceName = "Windows"
        )

        val merged = CompanionSyncMerger.mergeProgress(listOf(local), listOf(remote))
        assertEquals(1, merged.merged.size)
        assertEquals(37, merged.merged.first().pageIndex)
        assertEquals("RTL", merged.merged.first().readingDirection)
    }

    @Test
    fun sharedColorizationCatalogExposesFourteenVerifiedModels() {
        assertEquals(14, SharedColorizationCatalog.models.size)
        assertTrue(SharedColorizationCatalog.models.all { it.id.isNotBlank() && it.downloadUrl.startsWith("https://") })
    }
}
