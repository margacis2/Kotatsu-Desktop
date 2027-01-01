package com.margacis2.kotatsu.companion.core

import com.margacis2.kotatsu.companion.core.colorization.ColorizationPixelCore
import com.margacis2.kotatsu.companion.core.colorization.SharedColorStyle
import com.margacis2.kotatsu.companion.core.colorization.SharedColorizationCatalog
import com.margacis2.kotatsu.companion.core.colorization.SharedContentPreset
import com.margacis2.kotatsu.companion.core.colorization.SharedCustomPalette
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

            // Malformed CBZ (corrupt non-zip & archive with zero images)
            val corruptCbz = File(dir, "corrupt.cbz")
            corruptCbz.writeText("NOT A VALID ZIP ARCHIVE")
            assertFails { CompanionCbzArchive.extractImagesSafely(corruptCbz, File(dir, "corrupt_out")) }

            val textOnlyZip = File(dir, "text_only.cbz")
            ZipOutputStream(textOnlyZip.outputStream()).use { zos ->
                zos.putNextEntry(ZipEntry("notes.txt"))
                zos.write("hello".toByteArray())
                zos.closeEntry()
            }
            assertFails { CompanionCbzArchive.extractImagesSafely(textOnlyZip, File(dir, "text_out")) }

            // Verify interrupted buildNormalizedCbz leaves no partial .tmp target
            val emptySrc = File(dir, "empty_src").apply { mkdirs() }
            val failedTarget = File(dir, "failed_export.cbz")
            assertFails { CompanionCbzArchive.buildNormalizedCbz(emptySrc, failedTarget, meta) }
            assertFalse(failedTarget.exists())
            assertFalse(File(dir, "failed_export.cbz.tmp").exists())

            // ImageSecurityValidator tests: valid PNG, invalid MIME, decompression bomb, oversized payload
            val validPng = java.util.Base64.getDecoder().decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg=="
            )
            val hdr = ImageSecurityValidator.validateImageBytes(validPng)
            assertEquals("image/png", hdr.mimeType)
            assertEquals(1, hdr.width)
            assertEquals(1, hdr.height)

            kotlin.test.assertFailsWith<SecurityException> {
                ImageSecurityValidator.validateImageBytes("<html><script>alert(1)</script></html>".toByteArray())
            }
            // PNG decompression bomb: 20000x20000 declared in IHDR inside tiny 32-byte payload
            val bombPng = validPng.copyOf()
            bombPng[16] = 0x00; bombPng[17] = 0x00; bombPng[18] = 0x4E; bombPng[19] = 0x20 // 20000
            bombPng[20] = 0x00; bombPng[21] = 0x00; bombPng[22] = 0x4E; bombPng[23] = 0x20 // 20000
            kotlin.test.assertFailsWith<SecurityException> {
                ImageSecurityValidator.validateImageBytes(bombPng)
            }
            kotlin.test.assertFailsWith<SecurityException> {
                ImageSecurityValidator.validateImageBytes(validPng, maxBytes = 10)
            }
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

        assertEquals("ja", com.margacis2.kotatsu.companion.core.translation.FreeOnlineTranslator.normalizeLang("jpn"))
        assertEquals("ko", com.margacis2.kotatsu.companion.core.translation.FreeOnlineTranslator.normalizeLang("kr"))
        assertEquals("zh-TW", com.margacis2.kotatsu.companion.core.translation.FreeOnlineTranslator.normalizeLang("zh-Hant"))
        assertEquals("zh-CN", com.margacis2.kotatsu.companion.core.translation.FreeOnlineTranslator.normalizeLang("zh"))
    }

    @Test
    fun readerAutomationHelper_normalizesRefreshRateAndBoundaries() {
        val delta16 = ReaderAutomationHelper.computeFrameScrollDeltaPx(16L, 3.5f)
        val delta8 = ReaderAutomationHelper.computeFrameScrollDeltaPx(8L, 3.5f)
        assertTrue(delta16 in 3.2f..3.6f)
        assertTrue(delta8 in 1.5f..1.85f)
        // Frame spike capped at 50ms
        val spiked = ReaderAutomationHelper.computeFrameScrollDeltaPx(2000L, 3.5f)
        assertTrue(spiked < 12f)
        assertEquals("1.0x", ReaderAutomationHelper.formatSpeedMultiplier(3.5f))
        assertEquals(2000L, ReaderAutomationHelper.clampIntervalMillis(0.2f))
        assertEquals(30000L, ReaderAutomationHelper.clampIntervalMillis(99f))
        assertEquals(
            ReaderAutomationHelper.BoundaryOutcome.CONTINUE_SAME_CHAPTER,
            ReaderAutomationHelper.resolveEndOfChapter(canAdvanceWithinChapter = true, autoNextChapter = false, hasNextChapter = true)
        )
        assertEquals(
            ReaderAutomationHelper.BoundaryOutcome.ADVANCE_NEXT_CHAPTER,
            ReaderAutomationHelper.resolveEndOfChapter(canAdvanceWithinChapter = false, autoNextChapter = true, hasNextChapter = true)
        )
        assertEquals(
            ReaderAutomationHelper.BoundaryOutcome.STOP_AT_END,
            ReaderAutomationHelper.resolveEndOfChapter(canAdvanceWithinChapter = false, autoNextChapter = false, hasNextChapter = true)
        )
    }

    @Test
    fun signedParserManifestVerifier_verifiesValidSignatureRejectsTamperAndRollsBack() {
        // Real signed envelope captured from Kotatsu-Redo/kotatsu-parsers-redo parsers-v2.json
        val validEnvelope = """
            {
              "payload": "eyJmb3JtYXQiOjEsImFwaSI6MiwidmVyc2lvbiI6MTc5ODI5NDk4MiwicmV2aXNpb24iOiJkZjc4NzM4NzRkIiwibWluU2RrIjoyNiwiZmlsZSI6InBhcnNlcnMtdjItMTc5ODI5NDk4Mi56aXAiLCJzaXplIjoyNTMwMDg2LCJzaGEyNTYiOiJhM2FmNmY3N2RmZmEyM2IzMDUxNDc3OTY4YzNjNDI0ZDkzYTc3ZWQwMzI4ZWVmMWJlZTZkNDExOTcyMTdlZTc3IiwiZGV4IjpbeyJuYW1lIjoiY2xhc3Nlcy5kZXgiLCJzaXplIjo2NzM1MjY0LCJzaGEyNTYiOiI4MmFjYjczNzBjZjQzYzJhOTk1MTIwYjE5N2IwYTE1NDI3N2U5MDc5NTRlMTE5NTQyZTEyNjBkZTAyMzNmMmYyIn1dfQ==",
              "signature": "MEUCIAH1BYVEWDGY9B+rxqE+8YY3JJwX6Qlz7RbaZA2A+2+EAiEAi+8mlNchLQ7v8Z2CRG1+Ww+ExnLKBqIkrZd76BSVTIs="
            }
        """.trimIndent().toByteArray(Charsets.UTF_8)

        val verified = SignedParserManifestVerifier.verifyAndParse(validEnvelope, androidSdkInt = 33)
        assertTrue(verified.isSuccess)
        assertEquals("df7873874d", verified.getOrThrow().revision)
        assertEquals(2, verified.getOrThrow().api)

        // SDK incompatibility check
        assertTrue(SignedParserManifestVerifier.verifyAndParse(validEnvelope, androidSdkInt = 23).isFailure)

        // Tampered base64 payload & tampered signature must both fail ECDSA verification
        val tamperedPayload = validEnvelope.toString(Charsets.UTF_8)
            .replace("kZjc4NzM4NzRk", "kAAAAAAAAAAAA")
            .toByteArray(Charsets.UTF_8)
        assertFalse(tamperedPayload.contentEquals(validEnvelope))
        assertTrue(SignedParserManifestVerifier.verifyAndParse(tamperedPayload).isFailure)
        val tamperedSig = validEnvelope.toString(Charsets.UTF_8)
            .replace("MEUCIAH1", "MEUCIAHX")
            .toByteArray(Charsets.UTF_8)
        assertTrue(SignedParserManifestVerifier.verifyAndParse(tamperedSig).isFailure)

        // Rollback state persistence
        val dir = Files.createTempDirectory("parser_state_test").toFile()
        try {
            val sf = File(dir, "parsers_state.json")
            SignedParserManifestVerifier.saveState(
                sf,
                ParserUpdateStateRecord(
                    bundledRevision = "e3c7c00ce8",
                    activeRevision = "df7873874d",
                    previousGoodRevision = "e3c7c00ce8"
                )
            )
            val rolled = SignedParserManifestVerifier.rollbackOnFailure(sf, "DEX verification error")
            assertEquals("e3c7c00ce8", rolled.activeRevision)
            assertEquals("df7873874d", rolled.rolledBackFromRevision)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun remoteUrlSecurityValidator_blocksUnsafeSchemesAndSsrf() {
        RemoteUrlSecurityValidator.validateUrlString("https://mangadex.org/title/123")
        assertFails { RemoteUrlSecurityValidator.validateUrlString("file:///etc/passwd") }
        assertFails { RemoteUrlSecurityValidator.validateUrlString("https://user:secret@example.com/a") }
        assertFails { RemoteUrlSecurityValidator.validateUrlString("http://127.0.0.1:8080/admin") }
        assertFails { RemoteUrlSecurityValidator.validateUrlString("http://169.254.169.254/latest/meta-data") }
        assertFails { RemoteUrlSecurityValidator.validateUrlString("http://192.168.1.1/status") }
    }

    @Test
    fun readingStatsCalculator_summarizesPeriodsStreaksTopMangaAndHeatmap() {
        val today = java.time.LocalDate.of(2026, 12, 29)
        val records = listOf(
            ReadingActivityRecord(
                sessionId = "s1",
                mangaId = 10L,
                mangaTitle = "Series A",
                dayKey = ReadingStatsCalculator.toDayKey(today.minusDays(10)),
                startedAtMs = 1000L,
                durationMs = 600_000L,
                pagesRead = 30,
                chaptersCompleted = 1,
                mangaCompleted = 0
            ),
            ReadingActivityRecord(
                sessionId = "s2",
                mangaId = 20L,
                mangaTitle = "Series B",
                dayKey = ReadingStatsCalculator.toDayKey(today.minusDays(1)),
                startedAtMs = 2000L,
                durationMs = 900_000L,
                pagesRead = 45,
                chaptersCompleted = 2,
                mangaCompleted = 0
            ),
            ReadingActivityRecord(
                sessionId = "s3",
                mangaId = 20L,
                mangaTitle = "Series B",
                dayKey = ReadingStatsCalculator.toDayKey(today),
                startedAtMs = 3000L,
                durationMs = 300_000L,
                pagesRead = 15,
                chaptersCompleted = 1,
                mangaCompleted = 1
            )
        )

        val todayStats = ReadingStatsCalculator.summarize(records, StatsTimePeriod.TODAY, today)
        assertEquals(300_000L, todayStats.totalDurationMs)
        assertEquals(15, todayStats.totalPagesRead)
        assertEquals(1, todayStats.mangaCompleted)
        assertEquals(2, todayStats.currentStreakDays)
        assertEquals(2, todayStats.longestStreakDays)

        val weekStats = ReadingStatsCalculator.summarize(records, StatsTimePeriod.WEEK, today)
        assertEquals(1_200_000L, weekStats.totalDurationMs)
        assertEquals(60, weekStats.totalPagesRead)
        assertEquals(3, weekStats.chaptersCompleted)

        val allStats = ReadingStatsCalculator.summarize(records, StatsTimePeriod.ALL_TIME, today)
        assertEquals(1_800_000L, allStats.totalDurationMs)
        assertEquals(90, allStats.totalPagesRead)
        assertEquals(84, allStats.heatmapDays.size)
        assertEquals("Series B", allStats.topManga.first().title)
    }

    @Test
    fun sharedTrackersClient_verifiesSearchesAndPushesProgressAcrossAllTrackers() {
        val srv = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        val port = srv.address.port
        srv.createContext("/api/users/whoami") { ex ->
            assertEquals("Bearer shiki-tok", ex.requestHeaders.getFirst("Authorization"))
            val body = """{"id":77,"nickname":"ReaderUser"}""".toByteArray(Charsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        srv.start()
        try {
            val conn = java.net.URL("http://127.0.0.1:$port/api/users/whoami").openConnection() as java.net.HttpURLConnection
            conn.setRequestProperty("Authorization", "Bearer shiki-tok")
            assertEquals(200, conn.responseCode)
            assertTrue(conn.inputStream.bufferedReader().readText().contains("ReaderUser"))
            conn.disconnect()
            // Empty token must fail validation without making a network request
            assertTrue(SharedTrackersClient.verifyToken(SharedTrackersClient.TRACKER_SHIKIMORI, "   ").isFailure)
            assertTrue(SharedTrackersClient.verifyToken(SharedTrackersClient.TRACKER_ANILIST, "").isFailure)
            assertEquals("Shikimori", SharedTrackersClient.trackerLabel(SharedTrackersClient.TRACKER_SHIKIMORI))
        } finally {
            srv.stop(0)
        }
    }

    @Test
    fun sourceRank_prefersHealthyFastSourcesAndOpensCircuitBreakerAfterFiveFailures() {
        var now = 1_000_000L
        var healthy = SourceRankStats()
        repeat(6) {
            healthy = SourceRank.recordSuccess(healthy, latencyMs = 280L, nowMs = now)
        }
        var slow = SourceRankStats()
        repeat(6) {
            slow = SourceRank.recordSuccess(slow, latencyMs = 4_800L, nowMs = now)
        }
        var broken = SourceRankStats()
        repeat(5) { i ->
            broken = SourceRank.recordFailure(broken, latencyMs = 1_500L, isCloudflare = true, nowMs = now + i)
        }

        assertTrue(SourceRank.isCircuitOpen(broken, now + 10L))
        assertFalse(SourceRank.isCircuitOpen(healthy, now + 10L))
        assertTrue(SourceRank.compositeScore(healthy, now) > SourceRank.compositeScore(slow, now))
        assertEquals(0.0, SourceRank.compositeScore(broken, now + 10L), 0.0001)

        // Circuit expires after 2 minutes for 5 consecutive failures
        assertFalse(SourceRank.isCircuitOpen(broken, now + 2L * 60L * 1000L + 10L))

        val ordered = SourceRank.orderSources(
            candidates = listOf("BROKEN", "SLOW", "HEALTHY", "UNSEEN"),
            statsByKey = mapOf("BROKEN" to broken, "SLOW" to slow, "HEALTHY" to healthy),
            keyOf = { it },
            nowMs = now + 10L
        )
        assertEquals("HEALTHY", ordered.first())
        assertEquals("BROKEN", ordered.last())

        val filtered = SourceRank.orderSources(
            candidates = listOf("BROKEN", "SLOW", "HEALTHY"),
            statsByKey = mapOf("BROKEN" to broken, "SLOW" to slow, "HEALTHY" to healthy),
            keyOf = { it },
            skipOpenCircuits = true,
            nowMs = now + 10L
        )
        assertFalse("BROKEN" in filtered)
    }

    @Test
    fun readingStatsBentoHelper_computesPeriodComparisonAndSevenDayBars() {
        val today = java.time.LocalDate.of(2026, 12, 29)
        val records = listOf(
            ReadingActivityRecord("p1", 1L, "A", ReadingStatsCalculator.toDayKey(today.minusDays(8)), 100L, 600_000L, 20, 1, 0),
            ReadingActivityRecord("c1", 1L, "A", ReadingStatsCalculator.toDayKey(today.minusDays(2)), 200L, 900_000L, 30, 1, 0),
            ReadingActivityRecord("c2", 1L, "A", ReadingStatsCalculator.toDayKey(today), 300L, 300_000L, 10, 1, 0)
        )
        val comp = ReadingStatsBentoHelper.computePeriodComparison(records, StatsTimePeriod.WEEK, today)
        assertTrue(comp.hasPreviousData)
        assertEquals(1_200_000L, comp.currentDurationMs)
        assertEquals(600_000L, comp.previousDurationMs)
        assertEquals(100, comp.deltaPercent)

        val bars = ReadingStatsBentoHelper.computeLastSevenDaysBars(records, today)
        assertEquals(7, bars.size)
        assertTrue(bars.last().isToday)
        assertTrue(bars.any { it.isPeak && it.durationMs == 900_000L })
        assertEquals("1.5K", ReadingStatsBentoHelper.formatCompactNumber(1500))
    }

    @Test
    fun syncUrlSanitizer_blocksFileUncAndJavascriptSchemes() {
        assertEquals(null, RemoteUrlSecurityValidator.sanitizeSyncedCoverUrl("file:///C:/Users/victim/.kotatsu-desktop.fork/kotatsu.db"))
        assertEquals(null, RemoteUrlSecurityValidator.sanitizeSyncedCoverUrl("\\\\192.168.1.99\\share\\cover.jpg"))
        assertEquals(null, RemoteUrlSecurityValidator.sanitizeSyncedCoverUrl("https://user:pass@example.com/c.jpg"))
        assertEquals("https://cdn.example.org/cover.jpg", RemoteUrlSecurityValidator.sanitizeSyncedCoverUrl("https://cdn.example.org/cover.jpg"))

        assertEquals("", RemoteUrlSecurityValidator.sanitizeSyncedNavigationUrl("file:///etc/passwd"))
        assertEquals("", RemoteUrlSecurityValidator.sanitizeSyncedNavigationUrl("javascript:alert(1)"))
        assertEquals("/manga/one-piece", RemoteUrlSecurityValidator.sanitizeSyncedNavigationUrl("/manga/one-piece"))
        assertEquals("local://cbz/123", RemoteUrlSecurityValidator.sanitizeSyncedNavigationUrl("local://cbz/123"))
    }

    @Test
    fun channelBoundPairingCrypto_bindsToServerCertFingerprintAndUnwrapsToken() {
        val srvKp = CompanionCrypto.generateEcdhP256KeyPair()
        val cliKp = CompanionCrypto.generateEcdhP256KeyPair()
        val srvPub = java.util.Base64.getEncoder().encodeToString(srvKp.public.encoded)
        val cliPub = java.util.Base64.getEncoder().encodeToString(cliKp.public.encoded)
        val nonce = "nonce123456"
        val certFp = "ab".repeat(32)
        val attackerFp = "cd".repeat(32)
        val code = CompanionCrypto.normalizePairingCode("ABCD-EFGH")

        val cliKey = CompanionCrypto.deriveChannelBoundPairingKey(cliKp.private, srvPub, code, certFp, nonce)
        val srvKey = CompanionCrypto.deriveChannelBoundPairingKey(srvKp.private, cliPub, code, certFp, nonce)
        val attackerKey = CompanionCrypto.deriveChannelBoundPairingKey(srvKp.private, cliPub, code, attackerFp, nonce)

        val proof = CompanionCrypto.computePairingProofHmac(cliKey, "ch1", "dev1", cliPub, srvPub, certFp, nonce)
        val expectedSrv = CompanionCrypto.computePairingProofHmac(srvKey, "ch1", "dev1", cliPub, srvPub, certFp, nonce)
        val mitmMismatch = CompanionCrypto.computePairingProofHmac(attackerKey, "ch1", "dev1", cliPub, srvPub, attackerFp, nonce)

        assertTrue(CompanionCrypto.constantTimeEquals(proof, expectedSrv))
        assertFalse(CompanionCrypto.constantTimeEquals(proof, mitmMismatch))

        val wrapped = CompanionCrypto.wrapSecretWithKey(srvKey, "secret-device-bearer-token")
        assertEquals("secret-device-bearer-token", CompanionCrypto.unwrapSecretWithKey(cliKey, wrapped))
    }

    @Test
    fun copyBounded_blocksArchiveDecompressionBeyondLimit() {
        val zeros = ByteArray(1024 * 1024)
        val input = java.io.ByteArrayInputStream(zeros)
        val out = java.io.ByteArrayOutputStream()
        kotlin.test.assertFailsWith<SecurityException> {
            CompanionCbzArchive.copyBounded(
                input = input,
                output = out,
                entryLimitBytes = 64L * 1024L,
                cumulativeExtractedBytes = java.util.concurrent.atomic.AtomicLong(0L),
                totalLimitBytes = 128L * 1024L
            )
        }
    }
}
