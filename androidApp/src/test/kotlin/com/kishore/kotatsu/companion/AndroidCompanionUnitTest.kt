package com.kishore.kotatsu.companion

import com.kishore.kotatsu.companion.core.*
import com.kishore.kotatsu.companion.core.colorization.*
import com.kishore.kotatsu.companion.data.*
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.security.cert.X509Certificate
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.net.ssl.SSLHandshakeException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class AndroidCompanionUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Test
    fun androidSettingsAndTransferCalculationsRoundTripCorrectly() {
        val initial = AndroidSettings(
            themeModeName = AndroidThemeMode.AMOLED.name,
            reducedMotion = true,
            defaultReaderMode = AndroidReaderMode.TWO_PAGE.name,
            defaultDirection = AndroidReadingDirection.RTL.name,
            executionPref = AndroidExecutionPreference.AUTO.name,
            deviceId = "android-test-01",
            deviceName = "Pixel Test"
        )
        val decoded = json.decodeFromString<AndroidSettings>(json.encodeToString(initial))
        assertEquals(AndroidThemeMode.AMOLED, decoded.themeMode)
        assertTrue(decoded.reducedMotion)
        assertEquals("android-test-01", decoded.deviceId)

        val transfer = AndroidTransferEntity(
            transferId = "tr-1",
            pcId = "pc-1",
            direction = AndroidTransferDirection.FROM_PC,
            mangaId = 10L,
            chapterId = 20L,
            mangaTitle = "Test Series",
            chapterTitle = "Chapter 45",
            fileName = "ch45.cbz",
            totalBytes = 10_000_000L,
            transferredBytes = 2_500_000L,
            speedBytesPerSec = 500_000L,
            state = "TRANSFERRING"
        )
        assertEquals(0.25f, transfer.progress, 0.001f)
        assertEquals(15L, transfer.etaSeconds)
    }

    @Test
    fun pinnedOkHttpClientAcceptsExactFingerprintAndRejectsMismatchedServerCert() {
        val dir1 = tempFolder.newFolder("tls1")
        val dir2 = tempFolder.newFolder("tls2")
        val id1 = CompanionCrypto.loadOrCreateIdentity(dir1, "android-unit-test-host-1")
        val id2 = CompanionCrypto.loadOrCreateIdentity(dir2, "android-unit-test-host-2")

        val server = HttpsServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.httpsConfigurator = HttpsConfigurator(id1.buildServerSslContext())
        server.createContext("/ping") { ex ->
            val body = "pong".toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val port = server.address.port

            val goodFp = id1.sha256Fingerprint
            val goodTm = CompanionCrypto.buildPinnedTrustManager(goodFp)
            val goodClient = OkHttpClient.Builder()
                .sslSocketFactory(CompanionCrypto.buildPinnedSslContext(goodFp).socketFactory, goodTm)
                .hostnameVerifier { _, session ->
                    val cert = session.peerCertificates.firstOrNull() as? X509Certificate ?: return@hostnameVerifier false
                    CompanionCrypto.constantTimeEquals(CompanionCrypto.certificateFingerprintSha256(cert), goodFp)
                }
                .build()

            goodClient.newCall(Request.Builder().url("https://127.0.0.1:$port/ping").build()).execute().use { resp ->
                assertEquals(200, resp.code)
                assertEquals("pong", resp.body.string())
            }

            val wrongFp = id2.sha256Fingerprint
            val wrongTm = CompanionCrypto.buildPinnedTrustManager(wrongFp)
            val wrongClient = OkHttpClient.Builder()
                .sslSocketFactory(CompanionCrypto.buildPinnedSslContext(wrongFp).socketFactory, wrongTm)
                .hostnameVerifier { _, _ -> true }
                .build()

            assertFailsWith<SSLHandshakeException> {
                wrongClient.newCall(Request.Builder().url("https://127.0.0.1:$port/ping").build()).execute().close()
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun cbzArchiveRoundTripAndColorizationPipelineWorkOnAndroidSide() {
        val rawCbz = File(tempFolder.root, "source.cbz")
        ZipOutputStream(rawCbz.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("002.png"))
            zos.write(byteArrayOf(1, 2, 3, 4))
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("001.png"))
            zos.write(byteArrayOf(5, 6, 7, 8))
            zos.closeEntry()
        }
        val normalized = File(tempFolder.root, "normalized.cbz")
        val pkgMeta = CbzPackageMeta(
            manga = CompanionMangaMetaDto(mangaId = 77L, title = "Test Manga"),
            chapter = CompanionChapterMetaDto(chapterId = 771L, title = "Chapter 12", number = 12f, pageCount = 2)
        )
        val cbzBytes = CompanionCbzArchive.buildNormalizedCbz(rawCbz, normalized, pkgMeta)
        assertTrue(cbzBytes > 0L)
        assertEquals(normalized.length(), cbzBytes)
        val sha = CompanionCbzArchive.computeFileSha256(normalized)
        assertEquals(64, sha.length)

        val (readMeta, count) = CompanionCbzArchive.inspectCbzMetadata(normalized)
        assertEquals(2, count)
        assertNotNull(readMeta)
        assertEquals("Test Manga", readMeta.manga.title)

        val outDir = File(tempFolder.root, "safe_out")
        val extracted = CompanionCbzArchive.extractImagesSafely(normalized, outDir)
        assertEquals(2, extracted.size)

        val badZip = File(tempFolder.root, "evil.cbz")
        ByteArrayOutputStream().use { baos ->
            ZipOutputStream(baos).use { zos ->
                zos.putNextEntry(ZipEntry("../../etc/passwd"))
                zos.write("bad".toByteArray())
                zos.closeEntry()
            }
            badZip.writeBytes(baos.toByteArray())
        }
        assertFailsWith<IllegalArgumentException> {
            CompanionCbzArchive.extractImagesSafely(badZip, File(tempFolder.root, "evil_out"))
        }

        // Verify shared 13-model ONNX catalog + pixel preprocessing & LAB restore contract
        assertEquals(13, SharedColorizationCatalog.models.size)
        SharedColorizationCatalog.models.forEach { m ->
            m.allFiles().forEach { comp ->
                assertEquals(64, comp.sha256.length)
                assertTrue(comp.downloadUrl.startsWith("https://huggingface.co/"))
                assertTrue(comp.expectedSizeBytes > 0L)
            }
        }

        val labSpec = SharedColorizationCatalog.getSpec("mini_unet_mobilenet_v3")
        val grayArgb = IntArray(32 * 32) { 0xFF808080.toInt() }
        val prep = ColorizationPixelCore.prepareInputs(
            argbPixels = grayArgb,
            origW = 32,
            origH = 32,
            spec = labSpec,
            longSide = 256,
            style = SharedColorStyle.NATURAL_ANIME,
            customPalette = SharedCustomPalette(),
            preset = SharedContentPreset.MANGA
        )
        assertEquals(labSpec.defaultLongSide * labSpec.defaultLongSide, prep.mainTensor.size)

        // Simulate AB output with chroma to verify color restoration output differs cleanly from grayscale
        val abPlaneSize = prep.paddedW * prep.paddedH
        val fakeAb = FloatArray(2 * abPlaneSize) { i -> if (i < abPlaneSize) 28f else 18f }
        val restored = ColorizationPixelCore.decodeAndRestoreInk(
            output = fakeAb,
            prepared = prep,
            spec = labSpec,
            origArgb = grayArgb,
            origW = 32,
            origH = 32,
            preserveLineArt = true,
            style = SharedColorStyle.VIBRANT_ANIME,
            customPalette = SharedCustomPalette(),
            preset = SharedContentPreset.MANGA
        )
        assertEquals(32 * 32, restored.size)
        val firstPx = restored[0]
        val r = (firstPx ushr 16) and 0xFF
        val b = firstPx and 0xFF
        assertFalse(r == b, "Restored pixel should contain non-grayscale chroma")
    }

    @Test
    fun syncMergerDetectsExactChapterPageConflictsWithoutLosingHistory() {
        val local = CompanionProgressRecord(
            syncKey = "cbz:abc:ch-45",
            seriesKey = "archive:abc",
            mangaId = 10L,
            mangaTitle = "Series A",
            sourceName = "LOCAL_CBZ",
            chapterId = 45L,
            chapterNumber = 45f,
            chapterTitle = "Ch. 45",
            pageIndex = 27,
            totalPages = 35,
            deviceId = "android-01",
            deviceName = "Phone",
            updatedAt = 2_000L
        )
        val remote = local.copy(
            pageIndex = 29,
            deviceId = "win-01",
            deviceName = "Desktop",
            updatedAt = 2_100L
        )
        val merge = CompanionSyncMerger.mergeProgress(listOf(local), listOf(remote))
        assertEquals(1, merge.merged.size)
        assertEquals(29, merge.merged.first().pageIndex)
        assertTrue(merge.conflicts.isNotEmpty())
    }
}
