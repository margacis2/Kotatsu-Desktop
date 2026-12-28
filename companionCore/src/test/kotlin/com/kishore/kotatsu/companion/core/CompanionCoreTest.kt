package com.kishore.kotatsu.companion.core

import com.kishore.kotatsu.companion.core.colorization.ColorizationPixelCore
import com.kishore.kotatsu.companion.core.colorization.SharedColorStyle
import com.kishore.kotatsu.companion.core.colorization.SharedColorizationCatalog
import com.kishore.kotatsu.companion.core.colorization.SharedContentPreset
import com.kishore.kotatsu.companion.core.colorization.SharedCustomPalette
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class CompanionCoreTest {

    @Test
    fun selfSignedTlsIdentityAndPinningHandshakeWorks() {
        val dir = Files.createTempDirectory("kotatsu_tls_test").toFile()
        try {
            val id1 = CompanionCrypto.loadOrCreateIdentity(dir, "TestPC")
            val id2 = CompanionCrypto.loadOrCreateIdentity(dir, "TestPC")
            assertEquals(id1.sha256Fingerprint, id2.sha256Fingerprint)
            assertEquals(64, id1.sha256Fingerprint.length)

            val srvCtx = id1.buildServerSslContext()
            val clientCtxOk = CompanionCrypto.buildPinnedSslContext(id1.sha256Fingerprint)
            val clientCtxWrong = CompanionCrypto.buildPinnedSslContext("0".repeat(64))

            val srvSock = srvCtx.serverSocketFactory.createServerSocket() as SSLServerSocket
            srvSock.bind(InetSocketAddress("127.0.0.1", 0))
            val port = srvSock.localPort

            val serverThread = Thread {
                repeat(2) {
                    runCatching {
                        srvSock.accept().use { s ->
                            (s as SSLSocket).startHandshake()
                            s.outputStream.write(42)
                            s.outputStream.flush()
                        }
                    }
                }
            }.apply { isDaemon = true; start() }

            (clientCtxOk.socketFactory.createSocket("127.0.0.1", port) as SSLSocket).use { c ->
                c.startHandshake()
                assertEquals(42, c.inputStream.read())
            }

            assertFails {
                (clientCtxWrong.socketFactory.createSocket("127.0.0.1", port) as SSLSocket).use { c ->
                    c.startHandshake()
                }
            }
            serverThread.join(1000)
            srvSock.close()
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun pairingQrUriRoundTripAndExpiryWork() {
        val exp = System.currentTimeMillis() + 300_000L
        val payload = CompanionPairingPayload(
            hosts = listOf("192.168.1.42", "192.168.137.1"),
            port = 8443,
            fingerprint = "a".repeat(64),
            code = "K4M9-7W2P",
            expiresAt = exp,
            pcName = "Gaming Rig"
        )
        val parsed = CompanionPairingPayload.fromQrUri(payload.toQrUri())
        assertNotNull(parsed)
        assertEquals(listOf("192.168.1.42", "192.168.137.1"), parsed.hosts)
        assertEquals(8443, parsed.port)
        assertEquals("a".repeat(64), parsed.fingerprint)
        assertEquals("K4M9-7W2P", parsed.code)
        assertEquals("Gaming Rig", parsed.pcName)
        assertFalse(parsed.isExpired(exp - 1000L))
        assertTrue(parsed.isExpired(exp + 1000L))
    }

    @Test
    fun syncMergerPreservesExactPageAndEmitsConflictWithoutDataLoss() {
        val winAt45 = CompanionProgressRecord(
            syncKey = "online:MANGADEX:100:45",
            seriesKey = "online-series:MANGADEX:100",
            mangaId = 100L,
            mangaTitle = "Chainsaw Man",
            sourceName = "MANGADEX",
            chapterId = 45L,
            chapterNumber = 45f,
            chapterTitle = "Ch. 45",
            pageIndex = 27,
            totalPages = 32,
            updatedAt = 2_000_000L,
            deviceId = "pc-win",
            deviceName = "Windows PC"
        )
        val androidOlder = winAt45.copy(
            chapterId = 40L,
            chapterNumber = 40f,
            pageIndex = 4,
            updatedAt = 1_000_000L,
            deviceId = "android-1",
            deviceName = "Pixel"
        )
        val res1 = CompanionSyncMerger.mergeProgress(listOf(androidOlder), listOf(winAt45))
        assertEquals(1, res1.merged.size)
        assertEquals(45L, res1.merged.first().chapterId)
        assertEquals(27, res1.merged.first().pageIndex)
        assertEquals(1, res1.conflicts.size)
        assertEquals(4, res1.conflicts.first().localRecord.pageIndex)
        assertEquals(27, res1.conflicts.first().remoteRecord.pageIndex)

        val androidNewer = winAt45.copy(
            chapterId = 45L,
            chapterNumber = 45f,
            pageIndex = 31,
            updatedAt = 3_000_000L,
            deviceId = "android-1",
            deviceName = "Pixel"
        )
        val res2 = CompanionSyncMerger.mergeProgress(listOf(winAt45), listOf(androidNewer))
        assertEquals(31, res2.merged.first().pageIndex)
    }

    @Test
    fun cbzStreamingBuildInspectExtractAndTraversalProtectionWork() {
        val dir = Files.createTempDirectory("kotatsu_cbz_test").toFile()
        try {
            val srcDir = File(dir, "src").apply { mkdirs() }
            File(srcDir, "1.png").writeBytes(byteArrayOf(1, 2, 3))
            File(srcDir, "2.png").writeBytes(byteArrayOf(4, 5, 6))

            val target = File(dir, "chapter.cbz")
            val meta = CbzPackageMeta(
                manga = CompanionMangaMetaDto(mangaId = 55L, title = "Sample Series", sourceName = "LOCAL_CBZ"),
                chapter = CompanionChapterMetaDto(chapterId = 99L, title = "Chapter 1", number = 1f)
            )
            val len = CompanionCbzArchive.buildNormalizedCbz(srcDir, target, meta)
            assertTrue(len > 0L)

            val sha = CompanionCbzArchive.computeFileSha256(target)
            assertEquals(64, sha.length)

            val (inspectedMeta, count) = CompanionCbzArchive.inspectCbzMetadata(target)
            assertEquals(2, count)
            assertEquals("Sample Series", inspectedMeta?.manga?.title)
            assertEquals(99L, inspectedMeta?.chapter?.chapterId)

            val outDir = File(dir, "extracted")
            val files = CompanionCbzArchive.extractImagesSafely(target, outDir)
            assertEquals(2, files.size)

            // Verify zip-slip rejection
            val evilZip = File(dir, "evil.cbz")
            ZipOutputStream(evilZip.outputStream()).use { zos ->
                zos.putNextEntry(ZipEntry("../../outside.png"))
                zos.write(byteArrayOf(9, 9))
                zos.closeEntry()
            }
            assertFails {
                CompanionCbzArchive.extractImagesSafely(evilZip, File(dir, "evil_out"))
            }

            // Verify drive-letter, absolute, NUL, and separator checks
            assertFalse(CompanionCbzArchive.isSafeArchiveEntryName("C:evil.png"))
            assertFalse(CompanionCbzArchive.isSafeArchiveEntryName("C:\\evil.png"))
            assertFalse(CompanionCbzArchive.isSafeArchiveEntryName("/etc/passwd"))
            assertFalse(CompanionCbzArchive.isSafeArchiveEntryName("a\\..\\evil.png"))
            assertFalse(CompanionCbzArchive.isSafeArchiveEntryName("good.png\u0000.jpg"))
            assertTrue(CompanionCbzArchive.isSafeArchiveEntryName("chapter_01/001.jpg"))

            val resolved = CompanionCbzArchive.resolveSafeDestFile(outDir, "0003.jpg")
            assertEquals(outDir.canonicalFile, resolved.parentFile.canonicalFile)
            assertFails { CompanionCbzArchive.resolveSafeDestFile(outDir, "../escape.jpg") }
            assertFails { CompanionCbzArchive.resolveSafeDestFile(outDir, "C:drive.jpg") }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun colorizationPixelCoreLabRoundTripAndDiagnosticsWork() {
        val spec = SharedColorizationCatalog.getSpec("mini_unet_mobilenet_v3")
        val w = 64
        val h = 64
        val grayPixels = IntArray(w * h) { idx ->
            val g = if ((idx / w) % 16 == 0) 20 else 220
            (0xFF shl 24) or (g shl 16) or (g shl 8) or g
        }
        val prep = ColorizationPixelCore.prepareInputs(
            argbPixels = grayPixels,
            origW = w,
            origH = h,
            spec = spec,
            longSide = 256,
            style = SharedColorStyle.VIBRANT_ANIME,
            customPalette = SharedCustomPalette(),
            preset = SharedContentPreset.MANGA
        )
        assertEquals(256, prep.contentW)
        assertEquals(256, prep.contentH)
        val plane = prep.paddedW * prep.paddedH
        val fakeAbOutput = FloatArray(2 * plane) { idx -> if (idx < plane) 35f else 22f }
        val colored = ColorizationPixelCore.decodeAndRestoreInk(
            output = fakeAbOutput,
            prepared = prep,
            spec = spec,
            origArgb = grayPixels,
            origW = w,
            origH = h,
            preserveLineArt = true,
            style = SharedColorStyle.VIBRANT_ANIME,
            customPalette = SharedCustomPalette(),
            preset = SharedContentPreset.MANGA
        )
        val diag = ColorizationPixelCore.computeDiagnostics(
            origArgb = grayPixels,
            genArgb = colored,
            w = w,
            h = h,
            modelName = spec.name,
            styleName = SharedColorStyle.VIBRANT_ANIME.label,
            presetName = SharedContentPreset.MANGA.label,
            executionProvider = "Test",
            processedW = prep.contentW,
            processedH = prep.contentH,
            inputShape = prep.mainShape,
            outputShape = longArrayOf(1, 2, 256, 256),
            inferenceMs = 1L
        )
        assertTrue(diag.coloredPixelPercent > 50f)
        assertTrue(diag.changedPixelPercent > 50f)
    }

    @Test
    fun pcColorizedCbzLayerExcludesDotColorFromPageCountAndParsesReleaseLinks() {
        val dir = Files.createTempDirectory("kotatsu_color_layer_test").toFile()
        try {
            val srcDir = File(dir, "orig").apply { mkdirs() }
            File(srcDir, "0001.jpg").writeBytes(byteArrayOf(1, 2, 3, 4))
            File(srcDir, "0002.jpg").writeBytes(byteArrayOf(5, 6, 7, 8))

            val colorFile0 = File(dir, "c0.png").apply { writeBytes(ByteArray(200) { 42 }) }
            val colorFile1 = File(dir, "c1.png").apply { writeBytes(ByteArray(220) { 84 }) }

            val targetCbz = File(dir, "colored_chapter.cbz")
            val meta = CbzPackageMeta(
                manga = CompanionMangaMetaDto(mangaId = 10L, title = "Color Sync Test", sourceName = "MANGADEX"),
                chapter = CompanionChapterMetaDto(chapterId = 20L, title = "Ch 1", number = 1f),
                colorizedModelName = "Manga Light v6"
            )
            CompanionCbzArchive.buildNormalizedCbz(
                sourceDirOrCbz = srcDir,
                targetCbz = targetCbz,
                packageMeta = meta,
                colorizedPagesByIndex = mapOf(0 to colorFile0, 1 to colorFile1)
            )

            // Base page count stays 2 (lossless B&W originals) while .kotatsu_color metadata is enabled
            val (parsedMeta, pageCount) = CompanionCbzArchive.inspectCbzMetadata(targetCbz)
            assertEquals(2, pageCount)
            assertNotNull(parsedMeta)
            assertTrue(parsedMeta.hasColorizedPages)
            assertTrue(parsedMeta.defaultShowColorized)
            assertEquals("Manga Light v6", parsedMeta.colorizedModelName)

            val extractedColors = CompanionCbzArchive.extractColorizedPagesIfPresent(targetCbz, File(dir, "out_color"))
            assertEquals(2, extractedColors.size)
            assertTrue(extractedColors[0]?.length() == 200L)
            assertTrue(extractedColors[1]?.length() == 220L)

            // Release asset parser + 14-model catalog check
            assertTrue(SharedColorizationCatalog.models.any { it.id == "sana_manga_coloring_int8" })
            val sampleJson = """
                {
                  "tag_name": "v0.4.9-win",
                  "html_url": "https://github.com/margacis2/Kotatsu-Desktop/releases/tag/v0.4.9-win",
                  "assets": [
                    { "name": "KotatsuDesktop-0.4.9.msi", "browser_download_url": "https://example.com/app.msi" },
                    { "name": "app-arm64-v8a-release.apk", "browser_download_url": "https://example.com/app-arm64.apk" },
                    { "name": "KotatsuDesktop-0.4.9-portable.zip", "browser_download_url": "https://example.com/portable.zip" }
                  ]
                }
            """.trimIndent()
            val links = CompanionReleaseLinks.parseGithubLatestReleaseJson(sampleJson)
            assertEquals("v0.4.9-win", links.versionTag)
            assertEquals("https://example.com/app.msi", links.msiUrl)
            assertEquals("https://example.com/app-arm64.apk", links.apkUrl)
            assertEquals("https://example.com/portable.zip", links.portableZipUrl)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun encryptedSyncAesGcmRoundTripAndFreeLangNormalization() {
        val secret = "kotatsu-test-passphrase-1.0.0"
        val plain = """{"sync":{"records":[]},"cloudEmail":"user@example.com"}""".toByteArray(Charsets.UTF_8)
        val encrypted = CompanionCrypto.encryptAesGcm(plain, secret)
        val decrypted = CompanionCrypto.decryptAesGcm(encrypted, secret)
        assertEquals(plain.toString(Charsets.UTF_8), decrypted.toString(Charsets.UTF_8))

        assertFails {
            CompanionCrypto.decryptAesGcm(encrypted, "wrong-passphrase")
        }

        assertEquals("ja", com.kishore.kotatsu.companion.core.translation.FreeOnlineTranslator.normalizeLang("jpn"))
        assertEquals("ko", com.kishore.kotatsu.companion.core.translation.FreeOnlineTranslator.normalizeLang("kr"))
        assertEquals("zh-TW", com.kishore.kotatsu.companion.core.translation.FreeOnlineTranslator.normalizeLang("zh-Hant"))
        assertEquals("zh-CN", com.kishore.kotatsu.companion.core.translation.FreeOnlineTranslator.normalizeLang("zh"))
    }
}
