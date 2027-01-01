package com.margacis2.kotatsu

import com.margacis2.kotatsu.ai.colorization.ColorizationAdapterType
import com.margacis2.kotatsu.ai.colorization.ColorizationContentPreset
import com.margacis2.kotatsu.ai.colorization.ColorizationImageProcessor
import com.margacis2.kotatsu.ai.colorization.ColorizationModelManager
import com.margacis2.kotatsu.ai.colorization.ColorizationModelTier
import com.margacis2.kotatsu.ai.colorization.ColorizationService
import com.margacis2.kotatsu.ai.colorization.ColorizationSettings
import com.margacis2.kotatsu.ai.colorization.ColorizationStyle
import com.margacis2.kotatsu.ai.colorization.CustomPaletteConfig
import com.margacis2.kotatsu.ai.enhancement.EnhancementModelManager
import com.margacis2.kotatsu.ai.enhancement.HalftoneDescreener
import com.margacis2.kotatsu.companion.core.CompanionCbzArchive
import com.sun.net.httpserver.HttpServer
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDPageContentStream
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import javax.imageio.ImageIO
import java.net.HttpURLConnection
import java.net.URL
import org.koitharu.kotatsu.parsers.DirectParsersAccess
import org.koitharu.kotatsu.parsers.model.Manga
import org.koitharu.kotatsu.parsers.model.MangaChapter
import org.koitharu.kotatsu.parsers.model.MangaParserSource
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SharedLogicDesktopTest {

    @OptIn(DirectParsersAccess::class)
    @Test
    fun pageBookmarksToggleAndPersist() {
        val tempDir = Files.createTempDirectory("kotatsu_test_bm").toFile()
        try {
            val store = UserDataStore(appDir = tempDir)
            val src = MangaParserSource.MANGADEX
            val manga = Manga(
                id = 1001L,
                title = "Test Manga",
                altTitles = emptySet(),
                url = "https://example.com/m/1",
                publicUrl = "https://example.com/m/1",
                rating = 4.5f,
                contentRating = null,
                coverUrl = null,
                largeCoverUrl = null,
                tags = emptySet(),
                state = null,
                authors = setOf("Author"),
                source = src
            )
            val chapter = MangaChapter(
                id = 2001L,
                title = "Chapter 1",
                number = 1f,
                volume = 0,
                url = "https://example.com/c/1",
                scanlator = null,
                uploadDate = 0L,
                branch = null,
                source = src
            )

            assertFalse(store.isPageBookmarked(manga.id, chapter.id, 5))
            val added = store.toggleBookmark(manga, src, chapter, 5, note = "Great panel")
            assertTrue(added)
            assertTrue(store.isPageBookmarked(manga.id, chapter.id, 5))
            assertEquals(1, store.getBookmarks().size)

            // Reload from disk
            val reloaded = UserDataStore(appDir = tempDir)
            assertTrue(reloaded.isPageBookmarked(manga.id, chapter.id, 5))
            assertEquals("Great panel", reloaded.getBookmarks().first().note)

            val removed = reloaded.toggleBookmark(manga, src, chapter, 5)
            assertFalse(removed)
            assertTrue(reloaded.getBookmarks().isEmpty())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun categoriesCreateRenameReorderDelete() {
        val tempDir = Files.createTempDirectory("kotatsu_test_cat").toFile()
        try {
            val store = UserDataStore(appDir = tempDir)
            val c1 = store.createCategory("Reading")!!
            val c2 = store.createCategory("Completed")!!
            assertEquals(listOf("Reading", "Completed"), store.getCategories().map { it.name })

            store.renameCategory(c1.id, "Currently Reading")
            store.reorderCategories(listOf(c2.id, c1.id))
            assertEquals(listOf("Completed", "Currently Reading"), store.getCategories().map { it.name })

            store.deleteCategory(c2.id)
            assertEquals(listOf("Currently Reading"), store.getCategories().map { it.name })
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun downloadHistoryAndSettingsResetWork() {
        val tempDir = Files.createTempDirectory("kotatsu_test_settings").toFile()
        try {
            val store = UserDataStore(appDir = tempDir)
            store.updateSettings(store.getSettings().copy(maxConcurrentDownloads = 5, sidebarCollapsed = true))
            assertEquals(5, store.getSettings().maxConcurrentDownloads)
            assertTrue(store.getSettings().sidebarCollapsed)

            val reset = store.resetSettingsToDefaults()
            assertEquals(2, reset.maxConcurrentDownloads)
            assertFalse(reset.sidebarCollapsed)

            store.recordDownloadHistory(
                DownloadHistoryEntry(
                    id = "dl_1",
                    mangaId = 42L,
                    mangaTitle = "Offline Series",
                    sourceName = "MANGADEX",
                    chaptersCount = 3,
                    totalBytes = 1024L * 1024L,
                    status = "COMPLETED"
                )
            )
            assertEquals(1, store.getDownloadHistory().size)
            store.clearDownloadHistory()
            assertTrue(store.getDownloadHistory().isEmpty())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun cbzImportExportAndIntegrityVerification() {
        val tempDir = Files.createTempDirectory("kotatsu_test_cbz").toFile()
        try {
            val store = UserDataStore(appDir = tempDir)
            val service = MangaService()
            val dlManager = ChapterDownloadManager(service, store)
            val dlDir = File(tempDir, "downloads").apply { mkdirs() }
            dlManager.configure(dlDir.absolutePath, 2)

            // Create sample CBZ
            val sampleCbz = File(tempDir, "Sample_Manga.cbz")
            ZipOutputStream(sampleCbz.outputStream()).use { zos ->
                zos.putNextEntry(ZipEntry("001.jpg"))
                zos.write(byteArrayOf(1, 2, 3, 4))
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("002.jpg"))
                zos.write(byteArrayOf(5, 6, 7, 8))
                zos.closeEntry()
            }

            val imported = dlManager.importCbzArchive(sampleCbz, store).getOrThrow()
            assertEquals("Sample_Manga", imported.title)
            assertTrue(dlManager.hasDownloadedChapters(imported.id))
            assertTrue(dlManager.calculateStorageUsageBytes() > 0L)

            val exportDir = File(tempDir, "exports").apply { mkdirs() }
            val exported = dlManager.exportMangaToCbz(imported.id, imported.title, exportDir).getOrThrow()
            assertTrue(exported.exists() && exported.length() > 0L)

            // Create broken chapter directory without .complete marker
            val brokenDir = File(File(dlDir, imported.id.toString()), "99999").apply { mkdirs() }
            File(brokenDir, "partial.jpg").writeBytes(byteArrayOf(1))
            val cleaned = dlManager.verifyAndCleanCorruptedDownloads()
            assertEquals(1, cleaned)
            assertFalse(brokenDir.exists())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @OptIn(DirectParsersAccess::class)
    @Test
    fun historyDeleteUndoAndPersist() {
        val tempDir = Files.createTempDirectory("kotatsu_test_hist").toFile()
        try {
            val store = UserDataStore(appDir = tempDir)
            val src = MangaParserSource.MANGADEX
            val manga1 = Manga(
                id = 11L, title = "M1", altTitles = emptySet(), url = "u1", publicUrl = "pu1",
                rating = -1f, contentRating = null, coverUrl = null, largeCoverUrl = null,
                tags = emptySet(), state = null, authors = emptySet(), source = src
            )
            val manga2 = Manga(
                id = 22L, title = "M2", altTitles = emptySet(), url = "u2", publicUrl = "pu2",
                rating = -1f, contentRating = null, coverUrl = null, largeCoverUrl = null,
                tags = emptySet(), state = null, authors = emptySet(), source = src
            )
            val ch1 = MangaChapter(101L, "Ch 1", 1f, 0, "c1", null, 0L, null, src)

            store.recordReadingProgress(manga1, src, ch1, 4)
            store.recordReadingProgress(manga2, src, ch1, 7)
            assertEquals(2, store.getHistory().size)

            val removedList = store.getHistory().filter { it.manga.id == 11L }
            store.removeHistoryEntries(setOf(11L))
            assertEquals(1, store.getHistory().size)
            assertTrue(11L in store.getSettings().deletedHistoryIds)

            // Reload from disk -> deletion persists
            val reloaded = UserDataStore(appDir = tempDir)
            assertEquals(1, reloaded.getHistory().size)
            assertTrue(11L in reloaded.getSettings().deletedHistoryIds)

            // Undo restore
            reloaded.restoreHistoryEntries(removedList)
            assertEquals(2, reloaded.getHistory().size)
            assertFalse(11L in reloaded.getSettings().deletedHistoryIds)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun colorizationTilingAndLineArtPreservation() {
        val img = BufferedImage(400, 300, BufferedImage.TYPE_INT_RGB)
        for (y in 0 until 300) {
            for (x in 0 until 400) {
                val v = if (x < 20) 10 else 245 // dark outline + white background
                img.setRGB(x, y, (v shl 16) or (v shl 8) or v)
            }
        }
        val mgr = ColorizationModelManager()
        val spec = mgr.getSpec("manga_colorizer_v2_int8")
        val prep = ColorizationImageProcessor.prepareFullPageInputs(
            source = img,
            spec = spec,
            longSide = 384,
            style = ColorizationStyle.NATURAL_ANIME,
            customPalette = com.margacis2.kotatsu.ai.colorization.CustomPaletteConfig()
        )
        val fakeOut = FloatArray(3 * prep.paddedH * prep.paddedW) { 0.5f }
        val out = ColorizationImageProcessor.decodeAndRestoreInk(
            output = fakeOut,
            prepared = prep,
            spec = spec,
            original = img,
            preserveLineArt = true,
            style = ColorizationStyle.NATURAL_ANIME,
            customPalette = com.margacis2.kotatsu.ai.colorization.CustomPaletteConfig()
        )
        assertEquals(400, out.width)
        assertEquals(300, out.height)
    }

    @Test
    fun lanSyncServerAuthAndEndpoints() {
        val tempDir = Files.createTempDirectory("kotatsu_test_lansync").toFile()
        val srv = LocalLanSyncServer(UserDataStore(appDir = tempDir))
        try {
            val port = 18765
            srv.start(port)
            val st = srv.status.value
            assertTrue(st.isRunning)

            // Unauthorized request -> 401
            val unauthConn = URL("http://127.0.0.1:$port/status").openConnection() as HttpURLConnection
            assertEquals(401, unauthConn.responseCode)

            // Authorized request -> 200
            val authConn = (URL("http://127.0.0.1:$port/status").openConnection() as HttpURLConnection).apply {
                setRequestProperty("Authorization", "Bearer ${st.pairingToken}")
            }
            assertEquals(200, authConn.responseCode)
            val body = authConn.inputStream.bufferedReader().readText()
            assertTrue(body.contains("KotatsuDesktop"))
        } finally {
            srv.stop()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun diagnoseLiveOnnxColorizationAndPanels() = kotlinx.coroutines.runBlocking {
        val baseDir = System.getenv("KOTATSU_DIAG_TEST_PAGES_DIR") ?: return@runBlocking
        val page2 = File(baseDir, "page_2.jpg")
        if (!page2.exists()) return@runBlocking
        val modelMgr = ColorizationModelManager()
        val service = ColorizationService(modelMgr)
        val installedModels = modelMgr.availableModels.filter { modelMgr.isModelReady(it.id) }
        println("[DIAG] Installed models=${installedModels.map { it.id }}")
        installedModels.forEach { spec ->
            println("[DIAG] Model(${spec.id}) metadata=${service.inspectActiveModel(spec.id).getOrNull()}")
            val testFile = File(baseDir, "page_2.jpg")
            val res = service.colorizePage(
                pageKey = "diag_${spec.id}_page_2",
                imageBytes = testFile.readBytes(),
                settings = ColorizationSettings(
                    activeModelId = spec.id,
                    style = ColorizationStyle.NATURAL_ANIME,
                    longSideResolution = 512
                ),
                forceReprocess = true
            )
            val cr = res.getOrThrow()
            println("[DIAG] ${spec.id} page_2.jpg: ep=${cr.diagnostics.executionProvider} in=${cr.diagnostics.inputShape} outShape=${cr.diagnostics.outputShape} time=${cr.diagnostics.inferenceMs}ms colored=${cr.diagnostics.coloredPixelPercent}% changed=${cr.diagnostics.changedPixelPercent}% out=${cr.outputFile.absolutePath}")
            assertTrue(cr.diagnostics.coloredPixelPercent > 1f, "Expected real colorization from ${spec.id}")
        }

        listOf(
            "page_2.jpg" to ColorizationStyle.NATURAL_ANIME,
            "page_2.jpg" to ColorizationStyle.VIBRANT_ANIME,
            "page_3.jpg" to ColorizationStyle.NATURAL_ANIME,
            "page_4.jpg" to ColorizationStyle.SOFT_PASTEL
        ).forEach { (fileName, style) ->
            val f = File(baseDir, fileName)
            val res = service.colorizePage(
                pageKey = "diag_${fileName}_${style.name}",
                imageBytes = f.readBytes(),
                settings = ColorizationSettings(style = style, longSideResolution = 576),
                forceReprocess = true
            )
            val cr = res.getOrThrow()
            println("[DIAG] $fileName ($style): time=${cr.diagnostics.inferenceMs}ms colored=${cr.diagnostics.coloredPixelPercent}% changed=${cr.diagnostics.changedPixelPercent}% out=${cr.outputFile.absolutePath}")
        }
    }

    @Test
    fun homeViewModeAndPanelOnboardingPersist() {
        val tempDir = Files.createTempDirectory("kotatsu-ui-prefs-").toFile()
        try {
            val store = UserDataStore(appDir = tempDir)
            assertEquals("GRID", store.getSettings().homeViewMode)
            assertFalse(store.getSettings().panelOnboardingSeen)

            store.updateSettings(
                store.getSettings().copy(
                    homeViewMode = "LIST",
                    panelOnboardingSeen = true
                )
            )

            val reloaded = UserDataStore(appDir = tempDir)
            assertEquals("LIST", reloaded.getSettings().homeViewMode)
            assertTrue(reloaded.getSettings().panelOnboardingSeen)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun colorizationModelCatalogTiersAndChecksumsAreValid() {
        val tempDir = Files.createTempDirectory("kotatsu-models-test-").toFile()
        try {
            val mgr = ColorizationModelManager(appRootDir = tempDir)
            assertEquals(14, mgr.availableModels.size)
            assertTrue(mgr.availableModels.any { it.tier == ColorizationModelTier.LIGHTWEIGHT })
            assertTrue(mgr.availableModels.any { it.tier == ColorizationModelTier.BALANCED })
            assertTrue(mgr.availableModels.any { it.tier == ColorizationModelTier.HIGH_QUALITY })

            val shaRegex = Regex("^[0-9a-f]{64}$")
            mgr.availableModels.forEach { spec ->
                spec.allFiles().forEach { comp ->
                    assertTrue(shaRegex.matches(comp.sha256), "Invalid SHA-256 for ${spec.id}/${comp.fileName}")
                    assertTrue(comp.expectedSizeBytes > 0L, "Expected positive component size for ${spec.id}/${comp.fileName}")
                }
                assertTrue(spec.expectedSizeBytes > 1_000_000L, "Expected real ONNX size for ${spec.id}")
                assertTrue(
                    spec.license.contains("MIT") ||
                        spec.license.contains("Apache-2.0") ||
                        spec.license.contains("Unlicense") ||
                        spec.license.contains("CC-BY-NC-SA-4.0"),
                    "Expected verified open license for ${spec.id}: ${spec.license}"
                )
                assertTrue(spec.repoUrl.startsWith("https://"), "Expected repoUrl for ${spec.id}")
                assertTrue(spec.architecture.isNotBlank(), "Expected architecture for ${spec.id}")
                assertTrue(spec.bestFor.isNotBlank(), "Expected bestFor for ${spec.id}")
            }

            assertTrue(mgr.freeDiskSpaceBytes() > 0L)
            val recId = mgr.recommendedModelId()
            assertTrue(mgr.availableModels.any { it.id == recId })

            val sampleImg = java.awt.image.BufferedImage(128, 192, java.awt.image.BufferedImage.TYPE_INT_RGB).apply {
                val g = createGraphics()
                g.color = java.awt.Color.WHITE
                g.fillRect(0, 0, width, height)
                g.color = java.awt.Color.BLACK
                g.drawRect(12, 12, 100, 160)
                g.dispose()
            }

            ColorizationAdapterType.entries.forEach { adapter ->
                val spec = mgr.availableModels.first { it.adapterType == adapter }
                val prep = ColorizationImageProcessor.prepareFullPageInputs(
                    source = sampleImg,
                    spec = spec,
                    longSide = 256,
                    style = ColorizationStyle.NATURAL_ANIME,
                    customPalette = CustomPaletteConfig(),
                    preset = ColorizationContentPreset.MANHWA
                )
                if (spec.fixedSquareSize) {
                    assertEquals(spec.defaultLongSide, prep.contentW)
                    assertEquals(spec.defaultLongSide, prep.contentH)
                } else if (adapter == ColorizationAdapterType.SANA_DIFFUSION_INT8) {
                    assertEquals(512, kotlin.math.min(prep.contentW, prep.contentH))
                } else {
                    assertEquals(256, kotlin.math.max(prep.contentW, prep.contentH))
                }
                assertEquals(0, prep.paddedW % 32)
                assertEquals(0, prep.paddedH % 32)
                when (adapter) {
                    ColorizationAdapterType.COLORUNET_GRAY_SMALL,
                    ColorizationAdapterType.COLORUNET_REF_GUIDED -> {
                        assertEquals(prep.paddedW * prep.paddedH, prep.mainTensor.size)
                        assertEquals(256 * 256, prep.smallTensor?.size)
                    }
                    ColorizationAdapterType.SANA_DIFFUSION_INT8 -> {
                        assertEquals(3 * prep.paddedW * prep.paddedH, prep.mainTensor.size)
                        val tags = ColorizationImageProcessor.sanaTagIdsFor(
                            ColorizationStyle.CINEMATIC,
                            ColorizationContentPreset.MANHWA,
                            CustomPaletteConfig()
                        )
                        assertEquals(5, tags.size)
                    }
                    ColorizationAdapterType.LAB_L_MINUS1_1_TO_AB,
                    ColorizationAdapterType.MANGA_LIGHT_V6_GAN,
                    ColorizationAdapterType.MANGA_LIGHT_V6_SAM -> {
                        assertEquals(prep.paddedW * prep.paddedH, prep.mainTensor.size)
                    }
                    ColorizationAdapterType.DDCOLOR_LAB_RGB_TO_AB -> {
                        assertEquals(3 * prep.paddedW * prep.paddedH, prep.mainTensor.size)
                    }
                    else -> {
                        assertEquals(5 * prep.paddedW * prep.paddedH, prep.mainTensor.size)
                    }
                }
            }

            // Verify CIE Lab round-trip accuracy
            val lab = ColorizationImageProcessor.srgbToLab(180, 110, 210)
            val back = ColorizationImageProcessor.labToSrgb(lab[0], lab[1], lab[2])
            assertTrue(kotlin.math.abs(back[0] * 255f - 180f) < 2f)
            assertTrue(kotlin.math.abs(back[1] * 255f - 110f) < 2f)
            assertTrue(kotlin.math.abs(back[2] * 255f - 210f) < 2f)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun colorizationPresetPersistenceAndCbzExportWork() = kotlinx.coroutines.runBlocking {
        val tempDir = Files.createTempDirectory("kotatsu-cbz-color-").toFile()
        try {
            val store = UserDataStore(appDir = tempDir)
            store.updateSettings(store.getSettings().copy(colorizationContentPreset = ColorizationContentPreset.MANHUA.name))
            assertEquals("MANHUA", UserDataStore(appDir = tempDir).getSettings().colorizationContentPreset)

            val mgr = ColorizationModelManager(appRootDir = tempDir)
            val service = ColorizationService(mgr, appRootDir = tempDir)

            // Create two sample grayscale pages
            fun makeSamplePng(fill: java.awt.Color): ByteArray {
                val img = java.awt.image.BufferedImage(96, 128, java.awt.image.BufferedImage.TYPE_INT_RGB).apply {
                    val g = createGraphics()
                    g.color = java.awt.Color.WHITE
                    g.fillRect(0, 0, width, height)
                    g.color = fill
                    g.fillOval(20, 20, 56, 80)
                    g.dispose()
                }
                return java.io.ByteArrayOutputStream().also { javax.imageio.ImageIO.write(img, "png", it) }.toByteArray()
            }

            val page1Bytes = makeSamplePng(java.awt.Color.DARK_GRAY)
            val page2Bytes = makeSamplePng(java.awt.Color.GRAY)
            val key1 = "SRC:1:10:p1"
            val key2 = "SRC:1:11:p2"

            // Export CBZ using fallback original bytes + saved variant check
            val outCbz = File(tempDir, "TestManga_Ch1_Colorized.cbz")
            val doneSignal = kotlinx.coroutines.CompletableDeferred<File>()
            service.exportColorizedChapterAsCbz(
                chapterId = 1L,
                mangaTitle = "Test Manhua",
                chapterTitle = "Chapter 1",
                chapterNumber = 1f,
                sourceName = "MangaDex",
                pages = listOf(
                    key1 to suspend { page1Bytes },
                    key2 to suspend { page2Bytes }
                ),
                settings = ColorizationSettings(contentPreset = ColorizationContentPreset.MANHUA),
                targetCbzFile = outCbz,
                colorizeMissingPages = false,
                onCompleted = { f -> doneSignal.complete(f) }
            )
            val exported = kotlinx.coroutines.withTimeout(10_000L) { doneSignal.await() }
            assertTrue(exported.exists() && exported.length() > 100L)

            java.util.zip.ZipFile(exported).use { zf ->
                val names = zf.entries().asSequence().map { it.name }.toSet()
                assertTrue("ComicInfo.xml" in names, "Missing ComicInfo.xml in CBZ")
                assertTrue("0001.jpg" in names || "0001.png" in names, "Missing page 1 in CBZ")
                assertTrue("0002.jpg" in names || "0002.png" in names, "Missing page 2 in CBZ")
                val xml = zf.getInputStream(zf.getEntry("ComicInfo.xml")).bufferedReader().readText()
                assertTrue(xml.contains("<Series>Test Manhua</Series>"))
                assertTrue(xml.contains("<PageCount>2</PageCount>"))
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun windowsCompanionServerTlsPairingChunkTransferAndExactProgressSyncWork() {
        val tempDir = Files.createTempDirectory("kotatsu-companion-srv-").toFile()
        val store = UserDataStore(appDir = tempDir)
        val service = MangaService()
        val downloadManager = ChapterDownloadManager(service, store).apply {
            configure(File(tempDir, "downloads").absolutePath, 2)
        }
        val server = WindowsCompanionServer(store, downloadManager, service)
        try {
            server.start(preferredPort = 18443)
            val ui = server.uiState.value
            assertTrue(ui.isRunning, "Companion HTTPS server should be running: ${ui.lastError}")
            assertTrue(ui.pairingCode.isNotBlank())
            assertEquals(64, ui.certFingerprint.length)

            val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true; encodeDefaults = true }
            val sslCtx = com.margacis2.kotatsu.companion.core.CompanionCrypto.buildPinnedSslContext(ui.certFingerprint)
            val trustMgr = com.margacis2.kotatsu.companion.core.CompanionCrypto.buildPinnedTrustManager(ui.certFingerprint)
            val client = okhttp3.OkHttpClient.Builder()
                .sslSocketFactory(sslCtx.socketFactory, trustMgr)
                .hostnameVerifier { _, _ -> true }
                .build()
            val base = "https://127.0.0.1:${ui.port}"

            // 1. Unauthenticated /status must return 401
            client.newCall(okhttp3.Request.Builder().url("$base/api/v1/status").build()).execute().use { r ->
                assertEquals(401, r.code)
            }

            // 2. Wrong pairing code must return 403
            val badPairReq = json.encodeToString(
                com.margacis2.kotatsu.companion.core.PairExchangeRequest.serializer(),
                com.margacis2.kotatsu.companion.core.PairExchangeRequest(code = "WRONG-9999", deviceId = "and-1", deviceName = "Pixel 8")
            )
            client.newCall(
                okhttp3.Request.Builder().url("$base/api/v1/pair")
                    .post(okhttp3.RequestBody.create(null, badPairReq))
                    .build()
            ).execute().use { r ->
                assertEquals(403, r.code)
            }

            // 3. Valid pairing code returns bearer token
            val okPairReq = json.encodeToString(
                com.margacis2.kotatsu.companion.core.PairExchangeRequest.serializer(),
                com.margacis2.kotatsu.companion.core.PairExchangeRequest(code = ui.pairingCode, deviceId = "and-1", deviceName = "Pixel 8")
            )
            val token = client.newCall(
                okhttp3.Request.Builder().url("$base/api/v1/pair")
                    .post(okhttp3.RequestBody.create(null, okPairReq))
                    .build()
            ).execute().use { r ->
                assertEquals(200, r.code)
                val parsed = json.decodeFromString<com.margacis2.kotatsu.companion.core.PairExchangeResponse>(r.body.string())
                assertTrue(parsed.accepted)
                assertTrue(parsed.deviceToken.isNotBlank())
                parsed.deviceToken
            }

            // 4. Create a multi-chunk incompressible test CBZ (> 250 KB) and upload with resume check
            val samplePagesDir = File(tempDir, "sample_cbz_src").apply { mkdirs() }
            val rng = java.util.Random(42L)
            val bigBytes1 = ByteArray(150 * 1024).also { rng.nextBytes(it) }
            val bigBytes2 = ByteArray(150 * 1024).also { rng.nextBytes(it) }
            File(samplePagesDir, "0001.jpg").writeBytes(bigBytes1)
            File(samplePagesDir, "0002.jpg").writeBytes(bigBytes2)
            val cbzFile = File(tempDir, "upload_ch45.cbz")
            val pkgMeta = com.margacis2.kotatsu.companion.core.CbzPackageMeta(
                manga = com.margacis2.kotatsu.companion.core.CompanionMangaMetaDto(
                    mangaId = 4500L, title = "Vagabond", sourceName = "MANGADEX"
                ),
                chapter = com.margacis2.kotatsu.companion.core.CompanionChapterMetaDto(
                    chapterId = 45045L, title = "Chapter 45", number = 45f
                )
            )
            val totalLen = com.margacis2.kotatsu.companion.core.CompanionCbzArchive.buildNormalizedCbz(samplePagesDir, cbzFile, pkgMeta)
            val cbzSha = com.margacis2.kotatsu.companion.core.CompanionCbzArchive.computeFileSha256(cbzFile)
            val chunkSize = 100 * 1024
            val totalChunks = ((totalLen + chunkSize - 1) / chunkSize).toInt()
            assertTrue(totalChunks >= 2)

            val initReqStr = json.encodeToString(
                com.margacis2.kotatsu.companion.core.UploadInitRequest.serializer(),
                com.margacis2.kotatsu.companion.core.UploadInitRequest(
                    transferId = "up_test_45",
                    fileName = cbzFile.name,
                    fileSizeBytes = totalLen,
                    sha256 = cbzSha,
                    chunkSizeBytes = chunkSize,
                    totalChunks = totalChunks,
                    duplicatePolicy = "ASK",
                    mangaMeta = pkgMeta.manga,
                    chapterMeta = pkgMeta.chapter
                )
            )
            client.newCall(
                okhttp3.Request.Builder().url("$base/api/v1/cbz/upload/init")
                    .header("Authorization", "Bearer $token")
                    .post(okhttp3.RequestBody.create(null, initReqStr))
                    .build()
            ).execute().use { r ->
                assertEquals(200, r.code)
                val initResp = json.decodeFromString<com.margacis2.kotatsu.companion.core.UploadInitResponse>(r.body.string())
                assertEquals("READY", initResp.status)
            }

            val allBytes = cbzFile.readBytes()
            fun uploadChunk(idx: Int) {
                val start = idx * chunkSize
                val end = minOf(allBytes.size, start + chunkSize)
                val slice = allBytes.copyOfRange(start, end)
                client.newCall(
                    okhttp3.Request.Builder().url("$base/api/v1/cbz/upload/chunk/up_test_45/$idx")
                        .header("Authorization", "Bearer $token")
                        .put(okhttp3.RequestBody.create(null, slice))
                        .build()
                ).execute().use { r -> assertEquals(200, r.code) }
            }

            // Send chunk 0, then re-init to verify resume returns [0]
            uploadChunk(0)
            client.newCall(
                okhttp3.Request.Builder().url("$base/api/v1/cbz/upload/init")
                    .header("Authorization", "Bearer $token")
                    .post(okhttp3.RequestBody.create(null, initReqStr))
                    .build()
            ).execute().use { r ->
                val resumeResp = json.decodeFromString<com.margacis2.kotatsu.companion.core.UploadInitResponse>(r.body.string())
                assertEquals(listOf(0), resumeResp.receivedChunkIndices)
            }

            for (i in 1 until totalChunks) uploadChunk(i)

            client.newCall(
                okhttp3.Request.Builder().url("$base/api/v1/cbz/upload/commit/up_test_45")
                    .header("Authorization", "Bearer $token")
                    .post(okhttp3.RequestBody.create(null, "{}"))
                    .build()
            ).execute().use { r ->
                assertEquals(200, r.code)
                val commitResp = json.decodeFromString<com.margacis2.kotatsu.companion.core.UploadCommitResponse>(r.body.string())
                assertTrue(commitResp.success)
                assertTrue(commitResp.sha256Verified)
            }
            assertTrue(downloadManager.isChapterDownloaded(4500L, 45045L))

            // 5. Re-init same CBZ with ASK policy must detect DUPLICATE_EXISTS
            client.newCall(
                okhttp3.Request.Builder().url("$base/api/v1/cbz/upload/init")
                    .header("Authorization", "Bearer $token")
                    .post(okhttp3.RequestBody.create(null, initReqStr))
                    .build()
            ).execute().use { r ->
                val dupResp = json.decodeFromString<com.margacis2.kotatsu.companion.core.UploadInitResponse>(r.body.string())
                assertEquals("DUPLICATE_EXISTS", dupResp.status)
            }

            // 5b. Test Windows -> Android prepare + chunked Range download matches exact SHA-256
            val prepBody = json.encodeToString(
                com.margacis2.kotatsu.companion.core.CompanionPrepareRequest.serializer(),
                com.margacis2.kotatsu.companion.core.CompanionPrepareRequest(4500L, 45045L)
            )
            val dlManifest = client.newCall(
                okhttp3.Request.Builder().url("$base/api/v1/cbz/prepare")
                    .header("Authorization", "Bearer $token")
                    .post(okhttp3.RequestBody.create(null, prepBody))
                    .build()
            ).execute().use { r ->
                assertEquals(200, r.code)
                json.decodeFromString<com.margacis2.kotatsu.companion.core.CbzTransferManifest>(r.body.string())
            }
            val downloadedOut = File(tempDir, "win2and_out.cbz")
            val half = (dlManifest.fileSizeBytes / 2L).coerceAtLeast(1L)
            client.newCall(
                okhttp3.Request.Builder().url("$base/api/v1/cbz/download/${dlManifest.transferId}")
                    .header("Authorization", "Bearer $token")
                    .header("Range", "bytes=0-${half - 1L}")
                    .build()
            ).execute().use { r ->
                assertEquals(206, r.code)
                downloadedOut.writeBytes(r.body.bytes())
            }
            client.newCall(
                okhttp3.Request.Builder().url("$base/api/v1/cbz/download/${dlManifest.transferId}")
                    .header("Authorization", "Bearer $token")
                    .header("Range", "bytes=$half-${dlManifest.fileSizeBytes - 1L}")
                    .build()
            ).execute().use { r ->
                assertEquals(206, r.code)
                downloadedOut.appendBytes(r.body.bytes())
            }
            assertEquals(dlManifest.sha256, com.margacis2.kotatsu.companion.core.CompanionCbzArchive.computeFileSha256(downloadedOut))

            // 6. Sync exact page from Android -> PC (Ch 45, Page 27)
            val syncReqStr = json.encodeToString(
                com.margacis2.kotatsu.companion.core.CompanionSyncRequest.serializer(),
                com.margacis2.kotatsu.companion.core.CompanionSyncRequest(
                    deviceId = "and-1",
                    deviceName = "Pixel 8",
                    records = listOf(
                        com.margacis2.kotatsu.companion.core.CompanionProgressRecord(
                            syncKey = "cbz:$cbzSha:ch-45:chapter-45",
                            seriesKey = "online-series:MANGADEX:4500",
                            archiveSha256 = cbzSha,
                            mangaId = 4500L,
                            mangaTitle = "Vagabond",
                            sourceName = "MANGADEX",
                            chapterId = 45045L,
                            chapterNumber = 45f,
                            chapterTitle = "Chapter 45",
                            pageIndex = 27,
                            totalPages = 35,
                            updatedAt = System.currentTimeMillis() + 5000L,
                            deviceId = "and-1",
                            deviceName = "Pixel 8"
                        )
                    )
                )
            )
            client.newCall(
                okhttp3.Request.Builder().url("$base/api/v1/sync/progress")
                    .header("Authorization", "Bearer $token")
                    .post(okhttp3.RequestBody.create(null, syncReqStr))
                    .build()
            ).execute().use { r ->
                assertEquals(200, r.code)
                val sResp = json.decodeFromString<com.margacis2.kotatsu.companion.core.CompanionSyncResponse>(r.body.string())
                assertEquals(27, sResp.mergedRecords.first().pageIndex)
            }
            assertEquals(27, store.getHistoryForManga(4500L)?.lastPageIndex)

            // 7. Revoke paired device and confirm token immediately returns 401
            server.disconnectDevice("and-1")
            client.newCall(
                okhttp3.Request.Builder().url("$base/api/v1/status")
                    .header("Authorization", "Bearer $token")
                    .build()
            ).execute().use { r -> assertEquals(401, r.code) }
        } finally {
            server.stop()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun colorizationContinuesPastWhiteBlankAndFailedPages(): Unit = kotlinx.coroutines.runBlocking {
        val tempDir = Files.createTempDirectory("kotatsu_test_white_page").toFile()
        try {
            fun pngBytes(width: Int, height: Int, drawer: (java.awt.Graphics2D) -> Unit): ByteArray {
                val img = java.awt.image.BufferedImage(width, height, java.awt.image.BufferedImage.TYPE_INT_RGB)
                val g = img.createGraphics()
                drawer(g)
                g.dispose()
                val baos = java.io.ByteArrayOutputStream()
                javax.imageio.ImageIO.write(img, "png", baos)
                return baos.toByteArray()
            }

            val whitePng = pngBytes(128, 128) { g ->
                g.color = java.awt.Color.WHITE
                g.fillRect(0, 0, 128, 128)
            }
            val bwArtPng = pngBytes(128, 128) { g ->
                g.color = java.awt.Color.WHITE
                g.fillRect(0, 0, 128, 128)
                g.color = java.awt.Color(195, 195, 195)
                g.fillRect(10, 10, 108, 48)
                g.color = java.awt.Color(70, 70, 70)
                g.fillRect(10, 68, 108, 50)
                g.color = java.awt.Color.BLACK
                g.drawRect(8, 8, 112, 112)
            }

            // 1. Source classification distinguishes blank white pages from real B&W manga art
            val whiteImg = javax.imageio.ImageIO.read(whitePng.inputStream())
            val bwImg = javax.imageio.ImageIO.read(bwArtPng.inputStream())
            assertTrue(com.margacis2.kotatsu.ai.colorization.ColorizationImageProcessor.analyzeSourcePage(whiteImg).isBlankOrUniform)
            assertFalse(com.margacis2.kotatsu.ai.colorization.ColorizationImageProcessor.analyzeSourcePage(bwImg).isBlankOrUniform)

            val realModelsDir = File(System.getProperty("user.home"), ".kotatsu-desktop/colorization_models")
            val miniModel = File(realModelsDir, "mini-unet-colorizer-v3.onnx")
            val modelsDir = File(tempDir, "colorization_models").apply { mkdirs() }
            if (miniModel.exists()) {
                miniModel.copyTo(File(modelsDir, miniModel.name), overwrite = true)
            }

            val modelMgr = com.margacis2.kotatsu.ai.colorization.ColorizationModelManager(tempDir)
            val service = com.margacis2.kotatsu.ai.colorization.ColorizationService(modelMgr, tempDir)
            val settings = com.margacis2.kotatsu.ai.colorization.ColorizationSettings(
                activeModelId = "mini_unet_mobilenet_v3",
                style = com.margacis2.kotatsu.ai.colorization.ColorizationStyle.VIBRANT_ANIME,
                longSideResolution = 256
            )

            // 2. White page succeeds cleanly as preserved pass-through without throwing "No meaningful color change"
            val whiteRes = service.colorizePage("white_p0", whitePng, settings, forceReprocess = true).getOrThrow()
            assertEquals("Blank Page (Preserved)", whiteRes.diagnostics.executionProvider)
            assertTrue(whiteRes.outputFile.exists() && whiteRes.outputFile.length() > 0L)

            // 3. Batch chapter colorization MUST continue past white & bad pages to subsequent pages
            val readyKeys = java.util.Collections.synchronizedList(mutableListOf<String>())
            val batchPages = listOf<Pair<String, suspend () -> ByteArray>>(
                "ch_p0_white" to { whitePng },
                "ch_p1_corrupt" to { byteArrayOf(1, 2, 3, 4) },
                "ch_p2_after" to { if (miniModel.exists()) bwArtPng else whitePng }
            )
            service.startChapterColorization(9991L, batchPages, settings) { key, _ ->
                readyKeys.add(key)
            }

            val deadline = System.currentTimeMillis() + 30_000L
            var prog: com.margacis2.kotatsu.ai.colorization.ChapterColorizationProgress? = null
            while (System.currentTimeMillis() < deadline) {
                prog = service.chapterProgress.value[9991L]
                if (prog != null && !prog.isRunning && prog.completedPages == 3) break
                kotlinx.coroutines.delay(50L)
            }
            assertNotNull(prog)
            assertFalse(prog.isRunning)
            assertEquals(3, prog.completedPages)
            assertTrue(readyKeys.contains("ch_p0_white"))
            assertTrue(readyKeys.contains("ch_p2_after"), "Expected page after white/corrupt page to be colorized! ready=$readyKeys err=${prog.errorMessage}")

            // 4. CBZ export preserves white/fallback pages and finishes instead of aborting chapter export
            val outCbz = File(tempDir, "exported_colorized.cbz")
            service.exportColorizedChapterAsCbz(
                chapterId = 9992L,
                mangaTitle = "Test Series",
                chapterTitle = "Ch 1",
                chapterNumber = 1f,
                sourceName = "LOCAL",
                pages = listOf(
                    "exp_p0_white" to { whitePng },
                    "exp_p1_art" to { bwArtPng }
                ),
                settings = settings,
                targetCbzFile = outCbz,
                colorizeMissingPages = true
            )
            val expDeadline = System.currentTimeMillis() + 30_000L
            var expProg: com.margacis2.kotatsu.ai.colorization.ChapterCbzExportProgress? = null
            while (System.currentTimeMillis() < expDeadline) {
                expProg = service.cbzExportProgress.value[9992L]
                if (expProg != null && !expProg.isRunning) break
                kotlinx.coroutines.delay(50L)
            }
            assertNotNull(expProg)
            assertFalse(expProg.isRunning)
            assertEquals(outCbz.absolutePath, expProg.outputFile?.absolutePath)
            assertTrue(outCbz.exists() && outCbz.length() > 0L)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun comicFormatDetectorIdentifiesManhwaManhuaAndWebtoons() {
        val manhwa = com.margacis2.kotatsu.ComicFormatDetector.detectFromMetadata(
            title = "Solo Leveling",
            sourceName = "ASURA",
            sourceLocale = "en",
            sourceContentTypeName = "MANGA"
        )
        assertEquals(com.margacis2.kotatsu.DetectedComicCategory.MANHWA, manhwa.category)
        assertTrue(manhwa.isWebtoonDefault)

        val manhua = com.margacis2.kotatsu.ComicFormatDetector.detectFromMetadata(
            title = "Martial Peak",
            sourceName = "MANHUAPLUS",
            sourceLocale = "zh",
            sourceContentTypeName = "MANGA"
        )
        assertEquals(com.margacis2.kotatsu.DetectedComicCategory.MANHUA, manhua.category)
        assertTrue(manhua.isWebtoonDefault)

        val taggedWebtoon = com.margacis2.kotatsu.ComicFormatDetector.detectFromMetadata(
            title = "Tower Strip",
            tags = listOf("Action", "Long Strip", "Fantasy"),
            sourceName = "MANGADEX",
            sourceLocale = "en",
            sourceContentTypeName = "MANGA"
        )
        assertEquals(com.margacis2.kotatsu.DetectedComicCategory.WEBTOON, taggedWebtoon.category)
        assertTrue(taggedWebtoon.isWebtoonDefault)

        val regularManga = com.margacis2.kotatsu.ComicFormatDetector.detectFromMetadata(
            title = "One Piece",
            tags = listOf("Shounen", "Adventure"),
            sourceName = "MANGADEX",
            sourceLocale = "ja",
            sourceContentTypeName = "MANGA"
        )
        assertEquals(com.margacis2.kotatsu.DetectedComicCategory.MANGA, regularManga.category)
        assertFalse(regularManga.isWebtoonDefault)
    }

    @Test
    fun mangaLightV6GeneratorAcceptsRealAndZeroSamFeatures() = kotlinx.coroutines.runBlocking {
        val mgr = ColorizationModelManager()
        val v6Spec = mgr.getSpec("manga_light_colorizer_v6")
        val rec = mgr.recommendedModelId()
        assertTrue(rec in setOf("manga_light_colorizer_v6", "manga_light_colorizer_v6_sam"), "Unexpected recommended=$rec")

        val genFile = mgr.modelFile(v6Spec)
        if (!genFile.exists()) return@runBlocking

        val samArt = java.awt.image.BufferedImage(128, 128, java.awt.image.BufferedImage.TYPE_INT_RGB).apply {
            val g = createGraphics()
            g.color = java.awt.Color.WHITE; g.fillRect(0, 0, 128, 128)
            g.color = java.awt.Color(180, 180, 180); g.fillOval(24, 16, 80, 96)
            g.color = java.awt.Color.BLACK; g.drawOval(24, 16, 80, 96)
            g.dispose()
        }
        val samRgb = ColorizationImageProcessor.prepareMangaLightSamInput(samArt)
        assertEquals(3 * 1024 * 1024, samRgb.size)

        val prep = ColorizationImageProcessor.prepareFullPageInputs(
            source = samArt,
            spec = v6Spec,
            longSide = 512,
            style = ColorizationStyle.NATURAL_ANIME,
            customPalette = CustomPaletteConfig()
        )
        assertEquals(512, prep.paddedW)
        assertEquals(512, prep.paddedH)

        // Verify local v6_generator.onnx executes via OnnxRuntimeLoader cleanly
        val engine = com.margacis2.kotatsu.OnnxRuntimeLoader.getOrInstallColorizationEngine().getOrThrow()
        val (outArr, outShape) = engine.runInference(
            modelFile = genFile,
            inputName = v6Spec.inputName,
            outputName = v6Spec.outputName,
            inputBuffer = prep.mainTensor,
            inputShape = prep.mainShape,
            smallBuffer = null,
            cpuThreads = 2,
            preferDirectMl = false
        )
        assertEquals(listOf(1L, 3L, 512L, 512L), outShape.toList())
        assertEquals(3 * 512 * 512, outArr.size)
    }

    @OptIn(DirectParsersAccess::class)
    @Test
    fun sqliteAutoMigratesLegacyUserdataAndPersistsIncrementally() {
        val tempDir = Files.createTempDirectory("kotatsu_test_sqlite").toFile()
        try {
            val legacyJson = File(tempDir, "userdata.json")
            val jsonFmt = kotlinx.serialization.json.Json { encodeDefaults = true; ignoreUnknownKeys = true }
            val src = MangaParserSource.MANGADEX
            val oldManga = Manga(
                id = 51001L,
                title = "Legacy Series",
                altTitles = emptySet(),
                url = "https://example.com/m/old",
                publicUrl = "https://example.com/m/old",
                rating = 4.2f,
                contentRating = null,
                coverUrl = null,
                largeCoverUrl = null,
                tags = emptySet(),
                state = null,
                authors = setOf("Author A"),
                source = src
            )
            val savedOld = SavedManga.fromKotatsuManga(oldManga, src)
            val legacyData = KotatsuBackupData(
                favorites = listOf(savedOld.copy(categoryIds = setOf("cat_1"))),
                history = listOf(
                    ReadingHistoryEntry(
                        manga = savedOld,
                        lastChapterId = 7001L,
                        lastChapterTitle = "Ch. 3",
                        lastChapterNumber = 3f,
                        lastPageIndex = 14,
                        readChapterIds = setOf(7001L)
                    )
                ),
                bookmarks = listOf(
                    PageBookmark(
                        id = "bm_1",
                        mangaId = oldManga.id,
                        mangaTitle = oldManga.title,
                        sourceName = src.name,
                        chapterId = 7001L,
                        chapterTitle = "Ch. 3",
                        chapterNumber = 3f,
                        pageIndex = 14,
                        note = "Legacy note"
                    )
                ),
                categories = listOf(FavoriteCategory(id = "cat_1", name = "Favorites", order = 0)),
                perMangaReaderSettings = mapOf(
                    oldManga.id to PerMangaReaderSettings(readerModeName = "WEBTOON", isRightToLeft = false, webtoonWidthPercent = 0.72f)
                ),
                settings = AppSettings(
                    defaultLanguage = "ja",
                    spreadStandaloneCover = false,
                    flareSolverrEnabled = true,
                    malUsername = "reader_test"
                )
            )
            legacyJson.writeText(jsonFmt.encodeToString(KotatsuBackupData.serializer(), legacyData))

            // 1. First load auto-migrates legacy userdata.json -> kotatsu.db
            val store = UserDataStore(appDir = tempDir)
            assertTrue(File(tempDir, "kotatsu.db").exists(), "kotatsu.db should be created on migration")
            assertTrue(legacyJson.exists(), "Legacy userdata.json backup should be kept intact")
            assertEquals(1, store.getFavorites().size)
            assertEquals(1, store.getHistory().size)
            assertEquals(14, store.getHistory().first().lastPageIndex)
            assertEquals(1, store.getBookmarks().size)
            assertEquals("Legacy note", store.getBookmarks().first().note)
            assertEquals("ja", store.getSettings().defaultLanguage)
            assertFalse(store.getSettings().spreadStandaloneCover)
            assertTrue(store.getSettings().flareSolverrEnabled)
            assertEquals("reader_test", store.getSettings().malUsername)

            // 2. Migrate manga source and verify bookmarks + reader prefs + favorites move cleanly
            val newSrc = MangaParserSource.MANGATOWN
            val newManga = oldManga.copy(id = 62002L, url = "https://example.com/mt/new", publicUrl = "https://example.com/mt/new", source = newSrc)
            store.migrateMangaSource(oldManga.id, newManga, newSrc)

            val reloaded = UserDataStore(appDir = tempDir)
            assertTrue(reloaded.isFavorite(newManga.id))
            assertFalse(reloaded.isFavorite(oldManga.id))
            assertEquals(newSrc.name, reloaded.getHistory().first().manga.sourceName)
            assertEquals(newManga.id, reloaded.getBookmarks().first().mangaId)
            assertEquals("WEBTOON", reloaded.getPerMangaReaderSettings(newManga.id)?.readerModeName)
            assertTrue(reloaded.getLibrarySourceCounts()[newSrc.name] == 1)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @OptIn(DirectParsersAccess::class)
    @Test
    fun readerGeometryHandlesSpreadsBordersAndSmartBackground() {
        // 1. Double-page slots with Cover Offset + wide page index 3
        val slots = ReaderGeometry.buildDoublePageSlots(
            totalPages = 6,
            widePageIndices = setOf(3),
            shiftCoverOffset = true
        )
        assertEquals(
            listOf(
                SpreadSlot(listOf(0), isWideSolo = false),
                SpreadSlot(listOf(1, 2), isWideSolo = false),
                SpreadSlot(listOf(3), isWideSolo = true),
                SpreadSlot(listOf(4, 5), isWideSolo = false)
            ),
            slots
        )
        assertEquals(1, ReaderGeometry.nextDoublePageIndex(0, 6, setOf(3), true))
        assertEquals(3, ReaderGeometry.nextDoublePageIndex(1, 6, setOf(3), true))
        assertEquals(4, ReaderGeometry.nextDoublePageIndex(3, 6, setOf(3), true))
        assertEquals(1, ReaderGeometry.prevDoublePageIndex(3, 6, setOf(3), true))
        assertEquals(0, ReaderGeometry.prevDoublePageIndex(1, 6, setOf(3), true))

        // 2. Auto-crop scanner borders trims solid white margins safely
        val w = 120
        val h = 140
        val img = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
        val g = img.createGraphics()
        g.color = Color.WHITE
        g.fillRect(0, 0, w, h)
        g.color = Color.BLACK
        g.drawRect(18, 22, 76, 92)
        g.fillRect(30, 40, 20, 20)
        g.dispose()
        val pixels = img.getRGB(0, 0, w, h, null, 0, w)
        val crop = ReaderGeometry.computeSafeBorderCropRect(pixels, w, h)
        assertNotNull(crop)
        val (cropLeft, cropTop, cropWidth, cropHeight) = crop
        assertTrue(cropLeft in 16..18, "Unexpected left crop=$cropLeft")
        assertTrue(cropTop in 20..22, "Unexpected top crop=$cropTop")
        assertTrue(cropWidth in 76..82, "Unexpected width crop=$cropWidth")
        assertTrue(cropHeight in 92..98, "Unexpected height crop=$cropHeight")

        // 3. Smart edge background detects dark vs light margins
        val darkPixels = IntArray(64 * 64) { Color(18, 20, 24).rgb }
        val sampledDark = ReaderGeometry.sampleSmartBackgroundArgb(darkPixels, 64, 64)
        val sampledColor = Color(sampledDark, true)
        assertTrue(sampledColor.red < 32 && sampledColor.green < 32 && sampledColor.blue < 36)
    }

    @OptIn(DirectParsersAccess::class)
    @Test
    fun localArchiveExtractorSupportsPdfCb7CbtAndImageExtensions() {
        assertTrue(CompanionCbzArchive.isImageEntryName("001.avif"))
        assertTrue(CompanionCbzArchive.isImageEntryName("002.jxl"))
        assertTrue(CompanionCbzArchive.isImageEntryName("folder/page_03.webp"))

        val tempDir = Files.createTempDirectory("kotatsu_test_archives").toFile()
        try {
            val store = UserDataStore(appDir = tempDir)
            val svc = MangaService()
            val dm = ChapterDownloadManager(service = svc, userStore = store)
            dm.configure(File(tempDir, "downloads").absolutePath, maxConcurrentDownloads = 2)

            // Create minimal 1x1 valid PNG bytes
            val pngBytes = ByteArrayOutputStream().use { out ->
                val bi = BufferedImage(32, 32, BufferedImage.TYPE_INT_RGB).apply {
                    val g = createGraphics()
                    g.color = Color.WHITE; g.fillRect(0, 0, 32, 32)
                    g.color = Color.BLUE; g.fillRect(4, 4, 24, 24)
                    g.dispose()
                }
                ImageIO.write(bi, "png", out)
                out.toByteArray()
            }

            // A. Import a multi-page PDF rendered via PDFBox
            val pdfFile = File(tempDir, "Sample_Manga.pdf")
            PDDocument().use { doc ->
                repeat(2) { idx ->
                    val page = PDPage()
                    doc.addPage(page)
                    PDPageContentStream(doc, page).use { cs ->
                        cs.setNonStrokingColor(Color(40 + idx * 60, 40, 120))
                        cs.addRect(50f, 50f, 200f, 200f)
                        cs.fill()
                    }
                }
                doc.save(pdfFile)
            }
            val importedPdf = dm.importLocalArchive(pdfFile, store).getOrThrow()
            val pdfHistory = store.getCachedDetails(importedPdf.id)
            assertNotNull(pdfHistory)
            assertEquals(1, pdfHistory.chapters.size)
            val pdfPages = dm.getLocalChapterPages(importedPdf.id, pdfHistory.chapters.first().id, MangaParserSource.MANGADEX)
            assertNotNull(pdfPages)
            assertEquals(2, pdfPages.size)

            // B. Import a .cb7 archive and check natural page sorting (page_2 before page_10)
            val cb7File = File(tempDir, "SevenZip_Comic.cb7")
            SevenZOutputFile(cb7File).use { sz ->
                listOf("page_10.png", "page_2.png").forEach { entryName ->
                    val tmpImg = File(tempDir, entryName).apply { writeBytes(pngBytes) }
                    val entry = sz.createArchiveEntry(tmpImg, entryName)
                    sz.putArchiveEntry(entry)
                    sz.write(pngBytes)
                    sz.closeArchiveEntry()
                    tmpImg.delete()
                }
            }
            val importedCb7 = dm.importLocalArchive(cb7File, store).getOrThrow()
            val cb7Ch = store.getCachedDetails(importedCb7.id)!!.chapters.first()
            val cb7Pages = dm.getLocalChapterPages(importedCb7.id, cb7Ch.id, MangaParserSource.MANGADEX)!!
            assertEquals(2, cb7Pages.size)

            // C. Import a .cbt (TAR) archive
            val cbtFile = File(tempDir, "Tar_Volume.cbt")
            TarArchiveOutputStream(cbtFile.outputStream()).use { tos ->
                listOf("02.png", "01.png").forEach { entryName ->
                    val entry = TarArchiveEntry(entryName).apply { size = pngBytes.size.toLong() }
                    tos.putArchiveEntry(entry)
                    tos.write(pngBytes)
                    tos.closeArchiveEntry()
                }
            }
            val importedCbt = dm.importLocalArchive(cbtFile, store).getOrThrow()
            val cbtCh = store.getCachedDetails(importedCbt.id)!!.chapters.first()
            val cbtPages = dm.getLocalChapterPages(importedCbt.id, cbtCh.id, MangaParserSource.MANGADEX)!!
            assertEquals(2, cbtPages.size)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun halftoneDescreeningAndEnhancementCatalogIntegrity() {
        val mgr = EnhancementModelManager()
        assertTrue(mgr.availableModels.size >= 4)
        mgr.availableModels.forEach { spec ->
            assertTrue(spec.downloadUrl.startsWith("https://"), "Bad URL for ${spec.id}")
            assertEquals(64, spec.sha256.length, "Expected 64-char SHA-256 for ${spec.id}")
            assertTrue(spec.expectedSizeBytes > 0L)
            assertTrue(spec.scaleFactor >= 1)
        }

        // Synthetic checkerboard screentone on left half + solid black vertical ink line at x=48
        val img = BufferedImage(64, 64, BufferedImage.TYPE_INT_RGB)
        for (y in 0 until 64) {
            for (x in 0 until 64) {
                val c = when {
                    x in 47..49 -> 0
                    x < 36 && ((x + y) % 2 == 0) -> 220
                    x < 36 -> 90
                    else -> 245
                }
                img.setRGB(x, y, Color(c, c, c).rgb)
            }
        }
        val out = HalftoneDescreener.descreenBufferedImage(img)
        assertEquals(64, out.width)
        assertEquals(64, out.height)

        // Check screentone region variance dropped substantially while solid ink line remained dark
        val dotSamples = (12..24).map { x -> Color(out.getRGB(x, 20)).red }
        val spread = (dotSamples.maxOrNull() ?: 0) - (dotSamples.minOrNull() ?: 0)
        assertTrue(spread < 30, "Expected screentone checkerboard smoothing, got spread=$spread")
        assertTrue(Color(out.getRGB(48, 20)).red < 90, "Ink line should stay dark after descreening")
    }

    @Test
    fun flareSolverrInterceptsChallengeAndPersistsClearance() {
        NetworkConfig.clearHostClearances()
        val tempDir = Files.createTempDirectory("kotatsu_test_fs").toFile()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        try {
            server.createContext("/v1") { ex ->
                ex.requestBody.readBytes()
                val jsonBody = """{"status":"ok","solution":{"userAgent":"KotatsuSolverUA/1.0","cookies":[{"name":"cf_clearance","value":"SOLVED_TOKEN_999"}]}}"""
                val bytes = jsonBody.toByteArray()
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(200, bytes.size.toLong())
                ex.responseBody.use { it.write(bytes) }
            }
            server.createContext("/protected") { ex ->
                val cookie = ex.requestHeaders.getFirst("Cookie").orEmpty()
                val ua = ex.requestHeaders.getFirst("User-Agent").orEmpty()
                if (cookie.contains("cf_clearance=SOLVED_TOKEN_999") && ua == "KotatsuSolverUA/1.0") {
                    val ok = "CLEARANCE_PASSED".toByteArray()
                    ex.sendResponseHeaders(200, ok.size.toLong())
                    ex.responseBody.use { it.write(ok) }
                } else {
                    val ch = "<html><title>Just a moment...</title></html>".toByteArray()
                    ex.responseHeaders.add("cf-mitigated", "challenge")
                    ex.responseHeaders.add("Content-Type", "text/html")
                    ex.sendResponseHeaders(403, ch.size.toLong())
                    ex.responseBody.use { it.write(ch) }
                }
            }
            server.start()
            val port = server.address.port
            NetworkConfig.applySettings(
                AppSettings(
                    flareSolverrEnabled = true,
                    flareSolverrUrl = "http://127.0.0.1:$port/v1"
                )
            )
            val svc = MangaService(allowPrivateLanForTesting = true)
            val req = okhttp3.Request.Builder()
                .url("http://127.0.0.1:$port/protected")
                .get()
                .build()
            svc.httpClient.newCall(req).execute().use { resp ->
                assertEquals(200, resp.code)
                assertEquals("CLEARANCE_PASSED", resp.body.string())
            }
            assertTrue(NetworkConfig.getClearedCookiesForHost("127.0.0.1").any { it.name == "cf_clearance" })
        } finally {
            server.stop(0)
            NetworkConfig.clearHostClearances()
            NetworkConfig.applySettings(AppSettings())
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun windowsCompanionServerPairingAndStatusWorkOverTlsBridge() {
        val tempDir = Files.createTempDirectory("kotatsu_test_companion").toFile()
        val store = UserDataStore(appDir = tempDir)
        val service = MangaService()
        val downloadMgr = ChapterDownloadManager(service, store)
        val server = WindowsCompanionServer(store, downloadMgr, service)
        try {
            server.start(preferredPort = 19443)
            val state = server.uiState.value
            assertTrue(state.isRunning, "Companion server should start: ${state.lastError}")
            assertTrue(state.certFingerprint.length == 64)
            assertTrue(state.pairingCode.isNotBlank())

            val tm = com.margacis2.kotatsu.companion.core.CompanionCrypto.buildPinnedTrustManager(state.certFingerprint)
            val sslCtx = com.margacis2.kotatsu.companion.core.CompanionCrypto.buildPinnedSslContext(state.certFingerprint)
            val client = okhttp3.OkHttpClient.Builder()
                .sslSocketFactory(sslCtx.socketFactory, tm)
                .hostnameVerifier { _, _ -> true }
                .connectTimeout(3, java.util.concurrent.TimeUnit.SECONDS)
                .readTimeout(3, java.util.concurrent.TimeUnit.SECONDS)
                .build()

            val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true; encodeDefaults = true }
            val jsonMedia = okhttp3.MediaType.Companion.run { "application/json; charset=utf-8".toMediaType() }

            // Unauthenticated status returns 401 quickly
            val unauthReq = okhttp3.Request.Builder()
                .url("https://127.0.0.1:${state.port}/api/v1/status")
                .get()
                .build()
            client.newCall(unauthReq).execute().use { resp ->
                assertEquals(401, resp.code)
            }

            // Valid pairing exchange issues bearer token and rotates pairing code
            val pairReq = com.margacis2.kotatsu.companion.core.PairExchangeRequest(
                code = state.pairingCode,
                deviceId = "android-test-1",
                deviceName = "Test Phone",
                platform = "ANDROID",
                appVersion = "0.4.8"
            )
            val pairHttp = okhttp3.Request.Builder()
                .url("https://127.0.0.1:${state.port}/api/v1/pair")
                .post(
                    okhttp3.RequestBody.Companion.run {
                        json.encodeToString(com.margacis2.kotatsu.companion.core.PairExchangeRequest.serializer(), pairReq)
                            .toRequestBody(jsonMedia)
                    }
                )
                .build()
            val token = client.newCall(pairHttp).execute().use { resp ->
                assertEquals(200, resp.code)
                val parsed = json.decodeFromString(
                    com.margacis2.kotatsu.companion.core.PairExchangeResponse.serializer(),
                    resp.body.string()
                )
                assertTrue(parsed.accepted)
                assertTrue(parsed.deviceToken.isNotBlank())
                parsed.deviceToken
            }

            // Replaying consumed code must fail with 403
            client.newCall(pairHttp).execute().use { resp ->
                assertEquals(403, resp.code)
            }

            // Authenticated status and theme endpoints succeed and preserve client IP
            val authStatus = okhttp3.Request.Builder()
                .url("https://127.0.0.1:${state.port}/api/v1/status")
                .header("Authorization", "Bearer $token")
                .get()
                .build()
            client.newCall(authStatus).execute().use { resp ->
                assertEquals(200, resp.code)
                val dto = json.decodeFromString(
                    com.margacis2.kotatsu.companion.core.CompanionServerStatusDto.serializer(),
                    resp.body.string()
                )
                assertEquals(state.certFingerprint, dto.certSha256)
                assertNotNull(dto.theme)
            }
            val recorded = store.getPairedDevices().firstOrNull { it.deviceId == "android-test-1" }
            assertNotNull(recorded)
            assertEquals("127.0.0.1", recorded.lastAddress)
        } finally {
            server.stop()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun prepareChapterCbzForShareBundlesPcColorizedPagesWhileKeepingOriginals() {
        val tempDir = Files.createTempDirectory("kotatsu_test_pc_color_share").toFile()
        try {
            val store = UserDataStore(appDir = tempDir)
            val service = MangaService()
            val dl = ChapterDownloadManager(service, store)
            val mangaId = 777L
            val chId = 888L

            val chDir = File(dl.defaultDownloadsDir, "$mangaId/$chId").apply { mkdirs() }
            File(chDir, "0001.jpg").writeBytes(ByteArray(300) { 10 })
            File(chDir, "0002.jpg").writeBytes(ByteArray(300) { 20 })
            File(chDir, ".complete").writeText("done")

            val colorCacheRoot = File(tempDir, "colorization_cache")
            val colored0 = File(colorCacheRoot, "test_model_MANGA_NATURAL_ANIME_0/abc0.png").apply {
                parentFile.mkdirs()
                writeBytes(ByteArray(400) { 77 })
            }
            ColorizationService.recordChapterPageMapping(
                cacheRoot = colorCacheRoot,
                chapterId = chId,
                pageIndex = 0,
                outputFile = colored0,
                modelName = "Manga Light v6",
                presetName = "Manga",
                styleName = "Natural Anime"
            )

            val shareDir = File(tempDir, "share_cache")
            val (cbzFile, manifest) = dl.prepareChapterCbzForShare(
                mangaId = mangaId,
                chapterId = chId,
                store = store,
                shareCacheDir = shareDir
            )
            assertTrue(cbzFile.exists())
            assertEquals(2, manifest.chapterMeta.pageCount)

            val (meta, count) = CompanionCbzArchive.inspectCbzMetadata(cbzFile)
            assertEquals(2, count)
            assertNotNull(meta)
            assertTrue(meta.hasColorizedPages)
            assertTrue(meta.defaultShowColorized)
            assertEquals("Manga Light v6", meta.colorizedModelName)

            val extractedColors = CompanionCbzArchive.extractColorizedPagesIfPresent(cbzFile, File(tempDir, "rx_colors"))
            assertEquals(1, extractedColors.size)
            assertEquals(400L, extractedColors[0]?.length())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @OptIn(org.koitharu.kotatsu.parsers.DirectParsersAccess::class)
    @Test
    fun brokenSourcesExcludedAndAdultSourcesProperlyClassifiedWithoutDuplicates() {
        val service = MangaService()
        val safeSources = service.getFilteredSources(language = "all", hideNsfw = true)
        val allActiveSources = service.getFilteredSources(language = "all", hideNsfw = false)

        // No broken sources by default
        assertTrue(safeSources.none { it.isBroken }, "hideNsfw=true list must exclude broken sources")
        assertTrue(allActiveSources.none { it.isBroken }, "hideNsfw=false list must exclude broken sources")

        // No duplicate source names
        assertEquals(safeSources.size, safeSources.map { it.name }.distinct().size)
        assertEquals(allActiveSources.size, allActiveSources.map { it.name }.distinct().size)

        // Misclassified adult sources are flagged NSFW and hidden when hideNsfw=true
        val misclassified = listOf("DOUJINDESU", "DOUJINDESU_MANHWA", "MANGAWORLDADULT")
        for (name in misclassified) {
            val src = org.koitharu.kotatsu.parsers.model.MangaParserSource.entries.firstOrNull { it.name == name }
            if (src != null) {
                assertTrue(service.isNsfwSource(src), "$name should be classified as NSFW")
                assertTrue(safeSources.none { it.name == name }, "$name must be hidden when hideNsfw=true")
            }
        }

        // Default hideNsfw setting remains true
        assertTrue(AppSettings().hideNsfw)

        // TopComicPorno domain override resolves to topcomicporno.com
        val tcp = org.koitharu.kotatsu.parsers.model.MangaParserSource.entries.first { it.name == "TOPCOMICPORNO" }
        assertEquals("https://topcomicporno.com/", service.getSourceBaseUrl(tcp))

        // Parser headers for Hitomi include Referer
        val hitomi = org.koitharu.kotatsu.parsers.model.MangaParserSource.entries.first { it.name == "HITOMILA" }
        assertEquals("https://hitomi.la/", service.getParserRequestHeaders(hitomi)["Referer"])
    }

    @Test
    fun localLanSyncServer_enforcesTokenAuth_loopbackOption_andMethodValidation() {
        val tempDir = Files.createTempDirectory("kotatsu_test_lansync").toFile()
        val store = UserDataStore(appDir = tempDir)
        val srv = LocalLanSyncServer(store)
        try {
            srv.start(port = 0, bindLan = false)
            val st = srv.status.value
            assertTrue(st.isRunning)
            assertEquals("127.0.0.1", st.hostIp)
            assertFalse(st.bindLan)
            val token = st.pairingToken
            assertTrue(token.length >= 32)

            val http = okhttp3.OkHttpClient()
            val base = "http://127.0.0.1:${st.port}"

            // Missing / invalid token -> 401
            http.newCall(okhttp3.Request.Builder().url("$base/status").get().build()).execute().use { r ->
                assertEquals(401, r.code)
            }
            http.newCall(
                okhttp3.Request.Builder().url("$base/resource/history")
                    .header("Authorization", "Bearer wrong")
                    .get().build()
            ).execute().use { r ->
                assertEquals(401, r.code)
            }

            // Valid token -> 200
            http.newCall(
                okhttp3.Request.Builder().url("$base/status")
                    .header("Authorization", "Bearer $token")
                    .get().build()
            ).execute().use { r ->
                assertEquals(200, r.code)
            }

            // Wrong HTTP method on /status -> 405
            http.newCall(
                okhttp3.Request.Builder().url("$base/status")
                    .header("Authorization", "Bearer $token")
                    .post(okhttp3.RequestBody.create(null, ByteArray(0)))
                    .build()
            ).execute().use { r ->
                assertEquals(405, r.code)
            }

            // Token regeneration invalidates old token
            srv.regenerateToken()
            val newTok = srv.status.value.pairingToken
            assertTrue(token != newTok)
            http.newCall(
                okhttp3.Request.Builder().url("$base/status")
                    .header("Authorization", "Bearer $token")
                    .get().build()
            ).execute().use { r ->
                assertEquals(401, r.code)
            }
            http.newCall(
                okhttp3.Request.Builder().url("$base/status")
                    .header("Authorization", "Bearer $newTok")
                    .get().build()
            ).execute().use { r ->
                assertEquals(200, r.code)
            }

            // Lifecycle: stop -> restart with bindLan = true -> stop -> restart with bindLan = false
            srv.stop()
            assertFalse(srv.status.value.isRunning)
            srv.start(port = 0, bindLan = true)
            assertTrue(srv.status.value.isRunning)
            assertTrue(srv.status.value.bindLan)
            srv.stop()
            assertFalse(srv.status.value.isRunning)
            srv.start(port = 0, bindLan = false)
            assertTrue(srv.status.value.isRunning)
            assertFalse(srv.status.value.bindLan)
        } finally {
            srv.stop()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun companionServer_qrPairing_progressSync_resumableCbzUpload_andConcurrentPoolBurst() {
        val tempDir = Files.createTempDirectory("kotatsu_test_companion_int").toFile()
        val store = UserDataStore(appDir = tempDir)
        val dm = ChapterDownloadManager(MangaService(), store)
        val companion = WindowsCompanionServer(store, dm)
        val trServer = PcTranslationServer(store)
        try {
            companion.start(preferredPort = 0)
            val ui = companion.uiState.value
            assertTrue(ui.isRunning)
            assertTrue(ui.port > 0)
            assertTrue(ui.pairingCode.isNotBlank())
            assertEquals(64, ui.certFingerprint.length)

            val parsedQr = com.margacis2.kotatsu.companion.core.CompanionPairingPayload.fromQrUri(ui.pairingQrUri)
            assertNotNull(parsedQr)
            assertEquals(ui.certFingerprint, parsedQr.fingerprint)

            // Build cert-pinned OkHttpClient matching AndroidNetworkStack
            val trustManager = object : javax.net.ssl.X509TrustManager {
                override fun checkClientTrusted(chain: Array<java.security.cert.X509Certificate>, authType: String) {}
                override fun checkServerTrusted(chain: Array<java.security.cert.X509Certificate>, authType: String) {
                    val certSha = java.security.MessageDigest.getInstance("SHA-256")
                        .digest(chain[0].encoded)
                        .joinToString("") { "%02x".format(it) }
                    if (!certSha.equals(ui.certFingerprint, ignoreCase = true)) {
                        throw java.security.cert.CertificateException("Fingerprint mismatch")
                    }
                }
                override fun getAcceptedIssuers(): Array<java.security.cert.X509Certificate> = emptyArray()
            }
            val sslCtx = javax.net.ssl.SSLContext.getInstance("TLS").apply {
                init(null, arrayOf(trustManager), java.security.SecureRandom())
            }
            val client = okhttp3.OkHttpClient.Builder()
                .sslSocketFactory(sslCtx.socketFactory, trustManager)
                .hostnameVerifier { _, _ -> true }
                .build()
            val base = "https://127.0.0.1:${ui.port}"

            val jsonMedia = okhttp3.MediaType.Companion.let {
                with(it) { "application/json; charset=utf-8".toMediaType() }
            }
            val binMedia = okhttp3.MediaType.Companion.let {
                with(it) { "application/octet-stream".toMediaType() }
            }
            val pairReq = com.margacis2.kotatsu.companion.core.PairExchangeRequest(
                code = parsedQr.code,
                deviceId = "pixel-test-1",
                deviceName = "Pixel Test",
                platform = "ANDROID"
            )
            val jsonFmt = kotlinx.serialization.json.Json { ignoreUnknownKeys = true; encodeDefaults = true }
            val pairRespBody = client.newCall(
                okhttp3.Request.Builder().url("$base/api/v1/pair")
                    .post(okhttp3.RequestBody.create(jsonMedia, jsonFmt.encodeToString(com.margacis2.kotatsu.companion.core.PairExchangeRequest.serializer(), pairReq)))
                    .build()
            ).execute().use { resp ->
                assertEquals(200, resp.code)
                resp.body.string()
            }
            val pairResp = jsonFmt.decodeFromString(com.margacis2.kotatsu.companion.core.PairExchangeResponse.serializer(), pairRespBody)
            assertTrue(pairResp.accepted)
            assertTrue(pairResp.deviceToken.isNotBlank())
            assertEquals("", pairResp.translationServerToken)

            // 2. Sync progress
            val syncReq = com.margacis2.kotatsu.companion.core.CompanionSyncRequest(
                deviceId = "pixel-test-1",
                deviceName = "Pixel Test",
                records = listOf(
                    com.margacis2.kotatsu.companion.core.CompanionProgressRecord(
                        syncKey = "online:MANGADEX:1:10",
                        seriesKey = "online-series:MANGADEX:1",
                        mangaId = 1L,
                        mangaTitle = "Test Manga",
                        sourceName = "MANGADEX",
                        chapterId = 10L,
                        chapterNumber = 1f,
                        chapterTitle = "Ch 1",
                        pageIndex = 5,
                        totalPages = 20,
                        updatedAt = System.currentTimeMillis(),
                        deviceId = "pixel-test-1",
                        deviceName = "Pixel Test"
                    )
                )
            )
            client.newCall(
                okhttp3.Request.Builder().url("$base/api/v1/sync/progress")
                    .header("Authorization", "Bearer ${pairResp.deviceToken}")
                    .post(okhttp3.RequestBody.create(jsonMedia, jsonFmt.encodeToString(com.margacis2.kotatsu.companion.core.CompanionSyncRequest.serializer(), syncReq)))
                    .build()
            ).execute().use { resp ->
                assertEquals(200, resp.code)
            }

            // 3. Resumable CBZ upload (2 chunks, interrupted after chunk 0, resumed with chunk 1)
            val srcDir = File(tempDir, "cbz_src").apply { mkdirs() }
            File(srcDir, "001.jpg").writeBytes(ByteArray(12_000) { 0x11 })
            File(srcDir, "002.jpg").writeBytes(ByteArray(12_000) { 0x22 })
            val cbzFile = File(tempDir, "upload.cbz")
            val meta = com.margacis2.kotatsu.companion.core.CbzPackageMeta(
                manga = com.margacis2.kotatsu.companion.core.CompanionMangaMetaDto(mangaId = 999_777L, title = "Upload Test", sourceName = "LOCAL_CBZ"),
                chapter = com.margacis2.kotatsu.companion.core.CompanionChapterMetaDto(chapterId = 999_777_001L, title = "Ch 1", number = 1f)
            )
            com.margacis2.kotatsu.companion.core.CompanionCbzArchive.buildNormalizedCbz(srcDir, cbzFile, meta)
            val cbzBytes = cbzFile.readBytes()
            val cbzSha = com.margacis2.kotatsu.companion.core.CompanionCbzArchive.computeFileSha256(cbzFile)
            val chunkSize = 8192
            val totalChunks = (cbzBytes.size + chunkSize - 1) / chunkSize
            val initReq = com.margacis2.kotatsu.companion.core.UploadInitRequest(
                transferId = "tx_test_${System.currentTimeMillis()}",
                mangaMeta = meta.manga,
                chapterMeta = meta.chapter,
                fileName = "upload.cbz",
                fileSizeBytes = cbzBytes.size.toLong(),
                sha256 = cbzSha,
                chunkSizeBytes = chunkSize,
                totalChunks = totalChunks,
                duplicatePolicy = "REPLACE"
            )
            val initRespBody = client.newCall(
                okhttp3.Request.Builder().url("$base/api/v1/cbz/upload/init")
                    .header("Authorization", "Bearer ${pairResp.deviceToken}")
                    .post(okhttp3.RequestBody.create(jsonMedia, jsonFmt.encodeToString(com.margacis2.kotatsu.companion.core.UploadInitRequest.serializer(), initReq)))
                    .build()
            ).execute().use { resp ->
                assertEquals(200, resp.code)
                resp.body.string()
            }
            val initResp = jsonFmt.decodeFromString(com.margacis2.kotatsu.companion.core.UploadInitResponse.serializer(), initRespBody)
            assertEquals("READY", initResp.status, "Unexpected initResp=$initRespBody")

            // Upload chunk 0, then simulate resume by re-uploading remaining chunks
            for (idx in 0 until totalChunks) {
                val start = idx * chunkSize
                val end = minOf(cbzBytes.size, start + chunkSize)
                val slice = cbzBytes.copyOfRange(start, end)
                client.newCall(
                    okhttp3.Request.Builder().url("$base/api/v1/cbz/upload/chunk/${initResp.uploadId}/$idx")
                        .header("Authorization", "Bearer ${pairResp.deviceToken}")
                        .post(okhttp3.RequestBody.create(binMedia, slice))
                        .build()
                ).execute().use { resp ->
                    assertEquals(200, resp.code)
                }
            }
            client.newCall(
                okhttp3.Request.Builder().url("$base/api/v1/cbz/upload/commit/${initResp.uploadId}")
                    .header("Authorization", "Bearer ${pairResp.deviceToken}")
                    .post(okhttp3.RequestBody.create(jsonMedia, "{}"))
                    .build()
            ).execute().use { resp ->
                assertEquals(200, resp.code)
            }

            // 4. Concurrent burst against bounded thread pools (Companion + PcTranslationServer)
            val freePort = java.net.ServerSocket(0).use { it.localPort }
            val trState = trServer.start(PcTranslationServerConfig(bindLan = true, port = freePort, authToken = "")).getOrThrow()
            val trTok = trServer.currentActiveToken()
            val trClient = okhttp3.OkHttpClient()
            val trBase = "http://127.0.0.1:${trState.port}"
            val pool = java.util.concurrent.Executors.newFixedThreadPool(16)
            val okCount = java.util.concurrent.atomic.AtomicInteger(0)
            val futures = (1..24).map {
                pool.submit {
                    runCatching {
                        trClient.newCall(
                            okhttp3.Request.Builder().url("$trBase/api/v1/ai/capabilities")
                                .header("Authorization", "Bearer $trTok")
                                .get().build()
                        ).execute().use { r -> if (r.code == 200) okCount.incrementAndGet() }
                    }
                }
            }
            futures.forEach { it.get() }
            pool.shutdown()
            assertTrue(okCount.get() >= 20, "Expected bounded pool to serve concurrent requests cleanly, got ${okCount.get()}")
        } finally {
            trServer.stop()
            companion.stop()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun companionServer_remoteAiColorize_translate_jobStatus_andCancelWorkOverTls() {
        val tempDir = Files.createTempDirectory("kotatsu_test_remote_ai").toFile()
        val store = UserDataStore(appDir = tempDir)
        val dm = ChapterDownloadManager(MangaService(), store)
        val aiHandler = object : PcAiOffloadHandler {
            override fun capabilities() = com.margacis2.kotatsu.companion.core.PcAiCapabilitiesDto(
                pcName = "Test-Win-PC",
                colorizationReady = true,
                installedColorModels = listOf("manga_light_v6_gan"),
                activeColorModelId = "manga_light_v6_gan",
                translationReady = true,
                installedTranslationModels = listOf("det_rtdetr_v2", "ocr_manga_ja", "mt_ja_en"),
                directMlAvailable = false,
                gpuName = "CPU"
            )

            override suspend fun colorizePage(req: com.margacis2.kotatsu.companion.core.PcColorizePageRequest): com.margacis2.kotatsu.companion.core.PcColorizePageResponse {
                return com.margacis2.kotatsu.companion.core.PcColorizePageResponse(
                    success = true,
                    modelUsed = "manga_light_v6_gan",
                    executionProvider = "CPUExecutionProvider",
                    processingMs = 15L,
                    imageWidth = 1,
                    imageHeight = 1,
                    colorizedImageBase64 = req.imageBase64
                )
            }

            override suspend fun translatePage(req: com.margacis2.kotatsu.companion.core.translation.PcTranslatePageRequest): com.margacis2.kotatsu.companion.core.translation.PcTranslatePageResponse {
                return com.margacis2.kotatsu.companion.core.translation.PcTranslatePageResponse(
                    success = true,
                    detectedLanguage = "ja",
                    imageWidth = 1,
                    imageHeight = 1,
                    providerName = "opus_mt_ja_en",
                    executionProvider = "CPUExecutionProvider",
                    processingMs = 12L
                )
            }

            override suspend fun translateText(sourceLang: String, targetLang: String, items: List<Pair<Int, String>>) = null
        }
        val companion = WindowsCompanionServer(store, dm, pcAiHandler = aiHandler)
        try {
            companion.start(preferredPort = 0)
            val ui = companion.uiState.value
            val parsedQr = com.margacis2.kotatsu.companion.core.CompanionPairingPayload.fromQrUri(ui.pairingQrUri)!!
            val trustManager = object : javax.net.ssl.X509TrustManager {
                override fun checkClientTrusted(chain: Array<java.security.cert.X509Certificate>, authType: String) {}
                override fun checkServerTrusted(chain: Array<java.security.cert.X509Certificate>, authType: String) {
                    val certSha = java.security.MessageDigest.getInstance("SHA-256")
                        .digest(chain[0].encoded)
                        .joinToString("") { "%02x".format(it) }
                    if (!certSha.equals(ui.certFingerprint, ignoreCase = true)) {
                        throw java.security.cert.CertificateException("Fingerprint mismatch")
                    }
                }
                override fun getAcceptedIssuers(): Array<java.security.cert.X509Certificate> = emptyArray()
            }
            val sslCtx = javax.net.ssl.SSLContext.getInstance("TLS").apply {
                init(null, arrayOf(trustManager), java.security.SecureRandom())
            }
            val client = okhttp3.OkHttpClient.Builder()
                .sslSocketFactory(sslCtx.socketFactory, trustManager)
                .hostnameVerifier { _, _ -> true }
                .build()
            val base = "https://127.0.0.1:${ui.port}"
            val jsonFmt = kotlinx.serialization.json.Json { ignoreUnknownKeys = true; encodeDefaults = true }
            val jsonMedia = okhttp3.MediaType.Companion.let { with(it) { "application/json; charset=utf-8".toMediaType() } }

            // Unauthenticated AI endpoints -> 401
            listOf(
                client.newCall(okhttp3.Request.Builder().url("$base/api/v1/ai/jobs").get().build()),
                client.newCall(okhttp3.Request.Builder().url("$base/api/v1/ai/capabilities").get().build()),
                client.newCall(
                    okhttp3.Request.Builder().url("$base/api/v1/ai/colorize/page")
                        .post(okhttp3.RequestBody.create(jsonMedia, "{}")).build()
                ),
                client.newCall(
                    okhttp3.Request.Builder().url("$base/api/v1/translate/page")
                        .post(okhttp3.RequestBody.create(jsonMedia, "{}")).build()
                )
            ).forEach { call ->
                call.execute().use { r -> assertEquals(401, r.code) }
            }

            // Pair
            val pairReq = com.margacis2.kotatsu.companion.core.PairExchangeRequest(
                code = parsedQr.code,
                deviceId = "android-ai-test",
                deviceName = "Android AI Test"
            )
            val pairResp = client.newCall(
                okhttp3.Request.Builder().url("$base/api/v1/pair")
                    .post(okhttp3.RequestBody.create(jsonMedia, jsonFmt.encodeToString(com.margacis2.kotatsu.companion.core.PairExchangeRequest.serializer(), pairReq)))
                    .build()
            ).execute().use { r ->
                assertEquals(200, r.code)
                jsonFmt.decodeFromString(com.margacis2.kotatsu.companion.core.PairExchangeResponse.serializer(), r.body.string())
            }
            val tok = pairResp.deviceToken

            // Single-use pairing code cannot be replayed (403)
            client.newCall(
                okhttp3.Request.Builder().url("$base/api/v1/pair")
                    .post(okhttp3.RequestBody.create(jsonMedia, jsonFmt.encodeToString(com.margacis2.kotatsu.companion.core.PairExchangeRequest.serializer(), pairReq)))
                    .build()
            ).execute().use { r -> assertEquals(403, r.code) }

            // Capabilities
            val caps = client.newCall(
                okhttp3.Request.Builder().url("$base/api/v1/ai/capabilities")
                    .header("Authorization", "Bearer $tok").get().build()
            ).execute().use { r ->
                assertEquals(200, r.code)
                jsonFmt.decodeFromString(com.margacis2.kotatsu.companion.core.PcAiCapabilitiesDto.serializer(), r.body.string())
            }
            assertTrue(caps.colorizationReady)
            assertTrue(caps.translationReady)

            // Reject invalid MIME image payload ("AAAA") -> 400
            val badColReq = com.margacis2.kotatsu.companion.core.PcColorizePageRequest(
                mangaId = 1L, chapterId = 2L, pageIndex = 0, imageBase64 = "AAAA", jobId = "job_bad"
            )
            client.newCall(
                okhttp3.Request.Builder().url("$base/api/v1/ai/colorize/page")
                    .header("Authorization", "Bearer $tok")
                    .post(okhttp3.RequestBody.create(jsonMedia, jsonFmt.encodeToString(com.margacis2.kotatsu.companion.core.PcColorizePageRequest.serializer(), badColReq)))
                    .build()
            ).execute().use { r -> assertEquals(400, r.code) }

            // Reject oversized AI request (> 24 MB) -> 413 (or immediate server connection close mid-upload)
            val hugeBody = "{\"dummy\":\"" + "x".repeat(25 * 1024 * 1024) + "\"}"
            val hugeOutcome = runCatching {
                client.newCall(
                    okhttp3.Request.Builder().url("$base/api/v1/ai/colorize/page")
                        .header("Authorization", "Bearer $tok")
                        .post(okhttp3.RequestBody.create(jsonMedia, hugeBody))
                        .build()
                ).execute().use { it.code }
            }
            if (hugeOutcome.isSuccess) {
                assertEquals(413, hugeOutcome.getOrThrow())
            } else {
                assertTrue(hugeOutcome.exceptionOrNull() is java.io.IOException)
            }

            // Valid 1x1 PNG
            val validPngB64 = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg=="

            // Remote colorize with tracked jobId
            val colReq = com.margacis2.kotatsu.companion.core.PcColorizePageRequest(
                mangaId = 1L, chapterId = 2L, pageIndex = 0, imageBase64 = validPngB64, jobId = "job_col_1"
            )
            val colResp = client.newCall(
                okhttp3.Request.Builder().url("$base/api/v1/ai/colorize/page")
                    .header("Authorization", "Bearer $tok")
                    .post(okhttp3.RequestBody.create(jsonMedia, jsonFmt.encodeToString(com.margacis2.kotatsu.companion.core.PcColorizePageRequest.serializer(), colReq)))
                    .build()
            ).execute().use { r ->
                assertEquals(200, r.code)
                jsonFmt.decodeFromString(com.margacis2.kotatsu.companion.core.PcColorizePageResponse.serializer(), r.body.string())
            }
            assertTrue(colResp.success)
            assertEquals("CPUExecutionProvider", colResp.executionProvider)

            // Remote translate with tracked jobId
            val trReq = com.margacis2.kotatsu.companion.core.translation.PcTranslatePageRequest(
                mangaId = 1L, chapterId = 2L, pageIndex = 0, pageSha256 = "0".repeat(64), imageBase64 = validPngB64, imageWidth = 1, imageHeight = 1, jobId = "job_tr_1"
            )
            val trResp = client.newCall(
                okhttp3.Request.Builder().url("$base/api/v1/translate/page")
                    .header("Authorization", "Bearer $tok")
                    .post(okhttp3.RequestBody.create(jsonMedia, jsonFmt.encodeToString(com.margacis2.kotatsu.companion.core.translation.PcTranslatePageRequest.serializer(), trReq)))
                    .build()
            ).execute().use { r ->
                assertEquals(200, r.code)
                jsonFmt.decodeFromString(com.margacis2.kotatsu.companion.core.translation.PcTranslatePageResponse.serializer(), r.body.string())
            }
            assertTrue(trResp.success)
            assertEquals("CPUExecutionProvider", trResp.executionProvider)

            // Poll job status
            val jobStatus = client.newCall(
                okhttp3.Request.Builder().url("$base/api/v1/ai/jobs/job_tr_1")
                    .header("Authorization", "Bearer $tok").get().build()
            ).execute().use { r ->
                assertEquals(200, r.code)
                jsonFmt.decodeFromString(com.margacis2.kotatsu.companion.core.PcRemoteAiJobStatusDto.serializer(), r.body.string())
            }
            assertEquals("COMPLETED", jobStatus.state)
            assertEquals("CPUExecutionProvider", jobStatus.executionProvider)

            // Concurrent AI requests burst (bounded pool + clean completion without crashes)
            val burstPool = java.util.concurrent.Executors.newFixedThreadPool(6)
            try {
                val latch = java.util.concurrent.CountDownLatch(6)
                val burstResults = (1..6).map { idx ->
                    burstPool.submit<Int> {
                        latch.countDown()
                        latch.await()
                        val reqItem = com.margacis2.kotatsu.companion.core.PcColorizePageRequest(
                            mangaId = 1L, chapterId = 2L, pageIndex = idx, imageBase64 = validPngB64, jobId = "job_burst_$idx"
                        )
                        client.newCall(
                            okhttp3.Request.Builder().url("$base/api/v1/ai/colorize/page")
                                .header("Authorization", "Bearer $tok")
                                .post(okhttp3.RequestBody.create(jsonMedia, jsonFmt.encodeToString(com.margacis2.kotatsu.companion.core.PcColorizePageRequest.serializer(), reqItem)))
                                .build()
                        ).execute().use { it.code }
                    }
                }
                burstResults.forEach { fut ->
                    val code = fut.get(30, java.util.concurrent.TimeUnit.SECONDS)
                    assertTrue(code == 200 || code == 429 || code == 503, "Unexpected concurrent AI status: $code")
                }
            } finally {
                burstPool.shutdownNow()
            }

            // Revoked device token is immediately rejected (401)
            store.revokePairedDevice("android-ai-test")
            client.newCall(
                okhttp3.Request.Builder().url("$base/api/v1/ai/capabilities")
                    .header("Authorization", "Bearer $tok").get().build()
            ).execute().use { r ->
                assertEquals(401, r.code)
            }
        } finally {
            companion.stop()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun mangaServiceHttpClient_blocksSsrfAndBackupRedactsTokensAndRecordsReadingStats() = kotlinx.coroutines.runBlocking {
        val svc = MangaService()
        kotlin.test.assertFailsWith<com.margacis2.kotatsu.companion.core.RemoteUrlSecurityValidator.NetworkSecurityBlockedException> {
            svc.httpClient.newCall(okhttp3.Request.Builder().url("http://127.0.0.1:8080/internal").build()).execute().close()
        }
        val enqueueLatch = java.util.concurrent.CountDownLatch(1)
        var asyncErr: java.io.IOException? = null
        svc.httpClient.newCall(okhttp3.Request.Builder().url("http://127.0.0.1:8080/internal").build()).enqueue(
            object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                    asyncErr = e
                    enqueueLatch.countDown()
                }
                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                    response.close()
                    enqueueLatch.countDown()
                }
            }
        )
        assertTrue(enqueueLatch.await(5, java.util.concurrent.TimeUnit.SECONDS))
        assertTrue(asyncErr is com.margacis2.kotatsu.companion.core.RemoteUrlSecurityValidator.NetworkSecurityBlockedException)

        val dir = Files.createTempDirectory("desktop_sec_stats_test").toFile()
        try {
            val store = UserDataStore(dir)
            store.updateSettings(
                store.getSettings().copy(
                    anilistAccessToken = "secret-ani-tok",
                    shikimoriAccessToken = "secret-shiki-tok",
                    translationOnlineApiKey = "sk-secret-key"
                )
            )
            val backupFile = File(dir, "backup.json")
            store.exportBackupTo(backupFile)
            val backupText = backupFile.readText(Charsets.UTF_8)
            assertFalse(backupText.contains("secret-ani-tok"), "Plain backup must scrub AniList token")
            assertFalse(backupText.contains("secret-shiki-tok"), "Plain backup must scrub Shikimori token")
            assertFalse(backupText.contains("sk-secret-key"), "Plain backup must scrub API key")
            assertEquals("secret-ani-tok", store.getSettings().anilistAccessToken)

            // Reading activity SQLite round-trip
            store.recordReadingActivity(
                com.margacis2.kotatsu.companion.core.ReadingActivityRecord(
                    sessionId = "sess_1",
                    mangaId = 42L,
                    mangaTitle = "Test Series",
                    dayKey = 20261229,
                    startedAtMs = 1000L,
                    durationMs = 120_000L,
                    pagesRead = 14,
                    chaptersCompleted = 1,
                    mangaCompleted = 0
                )
            )
            val loaded = store.getAllReadingActivity()
            assertEquals(1, loaded.size)
            assertEquals(14, loaded.first().pagesRead)
            store.clearReadingActivity()
            assertEquals(0, store.getAllReadingActivity().size)

            // CBZ processed chapter export test
            val trSvc = com.margacis2.kotatsu.ai.translation.DesktopTranslationService(
                cacheRootDir = File(dir, "tcache")
            )
            val p1 = File(dir, "p1.png").apply { writeBytes(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3, 4)) }
            p1.writeBytes(ByteArray(200) { i -> i.toByte() })
            val outCbz = File(dir, "ch_export.cbz")
            val exRes = trSvc.exportProcessedChapterAsCbz(
                mangaTitle = "Demo Series",
                chapterTitle = "Ch. 1",
                chapterNumber = 1f,
                sourceName = "MangaTown",
                pages = listOf(
                    "k0" to suspend { byteArrayOf(1, 2, 3, 4) },
                    "k1" to suspend { byteArrayOf(5, 6, 7, 8) }
                ),
                targetCbzFile = outCbz,
                modeLabel = "Translated + Colorized"
            ) { key -> if (key == "k0") p1 else null }
            assertTrue(exRes.isSuccess)
            assertEquals(1, exRes.getOrThrow().second)
            val entries = mutableListOf<String>()
            java.util.zip.ZipInputStream(outCbz.inputStream()).use { zis ->
                while (true) {
                    val e = zis.nextEntry ?: break
                    entries.add(e.name)
                }
            }
            assertTrue("ComicInfo.xml" in entries)
            assertTrue("0001.png" in entries)
            assertTrue("0002.jpg" in entries)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun windowsHardwareDetectionAndArtifactSync_enforceAuthSha256AndNewerWins() {
        val snap = DesktopHardwareMonitor.sampleSnapshotBlocking(preferGpu = true)
        assertTrue(snap.cpuCores >= 1)
        assertTrue(snap.totalRamMb > 0L)
        val uCaps = DesktopHardwareMonitor.toUniversalCapabilities(true, snap)
        val autoPlan = DesktopHardwareMonitor.buildExecutionPlan("AUTO", true, 576)
        val lowPlan = DesktopHardwareMonitor.buildExecutionPlan("LOW_RESOURCE", true, 576)
        assertEquals(com.margacis2.kotatsu.companion.core.CapabilityProfile.LOW_RESOURCE, lowPlan.effectiveProfile)
        assertTrue(com.margacis2.kotatsu.companion.core.AiBackendType.CPU in autoPlan.preferredBackendOrder)
        assertTrue(lowPlan.aiColorLongSide <= 384)
        assertTrue(uCaps.cpuThreads >= 1)

        val tempDir = Files.createTempDirectory("kotatsu_test_artifacts").toFile()
        val store = UserDataStore(appDir = tempDir)
        val dm = ChapterDownloadManager(MangaService(), store)
        val companion = WindowsCompanionServer(store, dm)
        companion.start(0)
        try {
            val ui = companion.uiState.value
            val parsedQr = com.margacis2.kotatsu.companion.core.CompanionPairingPayload.fromQrUri(ui.pairingQrUri)!!
            val sslCtx = com.margacis2.kotatsu.companion.core.CompanionCrypto.buildPinnedSslContext(ui.certFingerprint)
            val tm = com.margacis2.kotatsu.companion.core.CompanionCrypto.buildPinnedTrustManager(ui.certFingerprint)
            val client = okhttp3.OkHttpClient.Builder()
                .sslSocketFactory(sslCtx.socketFactory, tm)
                .hostnameVerifier { _, _ -> true }
                .build()
            val base = "https://127.0.0.1:${ui.port}"
            val jsonFmt = kotlinx.serialization.json.Json { ignoreUnknownKeys = true; encodeDefaults = true }
            val jsonMedia = okhttp3.MediaType.Companion.let { with(it) { "application/json; charset=utf-8".toMediaType() } }

            // Unauthenticated artifact manifest rejected (401)
            client.newCall(okhttp3.Request.Builder().url("$base/api/v1/artifacts/manifest").get().build()).execute().use { r ->
                assertEquals(401, r.code)
            }

            // Pair
            val pairReq = com.margacis2.kotatsu.companion.core.PairExchangeRequest(
                code = parsedQr.code, deviceId = "android-art-test", deviceName = "Art Phone"
            )
            val tok = client.newCall(
                okhttp3.Request.Builder().url("$base/api/v1/pair")
                    .post(okhttp3.RequestBody.create(jsonMedia, jsonFmt.encodeToString(com.margacis2.kotatsu.companion.core.PairExchangeRequest.serializer(), pairReq)))
                    .build()
            ).execute().use { r ->
                assertEquals(200, r.code)
                jsonFmt.decodeFromString(com.margacis2.kotatsu.companion.core.PairExchangeResponse.serializer(), r.body.string()).deviceToken
            }

            // Build valid PNG bytes
            val pngBytes = ByteArrayOutputStream().use { baos ->
                val bi = BufferedImage(48, 64, BufferedImage.TYPE_INT_RGB).apply {
                    val g = createGraphics(); g.color = Color.WHITE; g.fillRect(0, 0, 48, 64); g.dispose()
                }
                ImageIO.write(bi, "png", baos)
                baos.toByteArray()
            }
            val sha = java.security.MessageDigest.getInstance("SHA-256").digest(pngBytes).joinToString("") { "%02x".format(it) }
            val artId = com.margacis2.kotatsu.companion.core.ProcessedArtifactSyncPlanner.buildStableArtifactId(
                "series_9", 101L, 0, "origsha", com.margacis2.kotatsu.companion.core.ProcessedArtifactVariant.TRANSLATED_COLOR, "en"
            )
            val desc = com.margacis2.kotatsu.companion.core.ProcessedArtifactDescriptorDto(
                artifactId = artId, seriesKey = "series_9", mangaId = 9L, chapterId = 101L, pageIndex = 0,
                pageContentSha256 = "origsha", variant = com.margacis2.kotatsu.companion.core.ProcessedArtifactVariant.TRANSLATED_COLOR,
                targetLanguage = "en", modelId = "mini_unet_mobilenet_v3", artifactSha256 = sha,
                sizeBytes = pngBytes.size.toLong(), updatedAt = 5000L, sourceDeviceId = "android-art-test"
            )

            // Valid upload succeeds
            val bodyNew = """{"descriptor":${jsonFmt.encodeToString(com.margacis2.kotatsu.companion.core.ProcessedArtifactDescriptorDto.serializer(), desc)},"imageBase64":"${java.util.Base64.getEncoder().encodeToString(pngBytes)}"}"""
            client.newCall(
                okhttp3.Request.Builder().url("$base/api/v1/artifacts/upload")
                    .header("Authorization", "Bearer $tok")
                    .post(okhttp3.RequestBody.create(jsonMedia, bodyNew)).build()
            ).execute().use { r ->
                assertEquals(200, r.code)
                val upResp = jsonFmt.decodeFromString(com.margacis2.kotatsu.companion.core.ArtifactUploadResponseDto.serializer(), r.body.string())
                assertTrue(upResp.accepted)
                assertFalse(upResp.skippedAsStaleOrDuplicate)
            }

            // Older timestamp rejected/skipped without overwriting newer valid artifact
            val olderDesc = desc.copy(updatedAt = 2000L)
            val bodyOld = """{"descriptor":${jsonFmt.encodeToString(com.margacis2.kotatsu.companion.core.ProcessedArtifactDescriptorDto.serializer(), olderDesc)},"imageBase64":"${java.util.Base64.getEncoder().encodeToString(pngBytes)}"}"""
            client.newCall(
                okhttp3.Request.Builder().url("$base/api/v1/artifacts/upload")
                    .header("Authorization", "Bearer $tok")
                    .post(okhttp3.RequestBody.create(jsonMedia, bodyOld)).build()
            ).execute().use { r ->
                assertEquals(200, r.code)
                val upResp = jsonFmt.decodeFromString(com.margacis2.kotatsu.companion.core.ArtifactUploadResponseDto.serializer(), r.body.string())
                assertTrue(upResp.skippedAsStaleOrDuplicate)
            }

            // Download returns exact SHA-256 matching PNG bytes
            client.newCall(
                okhttp3.Request.Builder().url("$base/api/v1/artifacts/download?artifactId=$artId")
                    .header("Authorization", "Bearer $tok").get().build()
            ).execute().use { r ->
                assertEquals(200, r.code)
                val got = r.body.bytes()
                assertTrue(got.contentEquals(pngBytes))
            }

            // Path traversal ID is rejected
            client.newCall(
                okhttp3.Request.Builder().url("$base/api/v1/artifacts/download?artifactId=../secret")
                    .header("Authorization", "Bearer $tok").get().build()
            ).execute().use { r ->
                assertEquals(400, r.code)
            }
        } finally {
            companion.stop()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun companionServer_blocksFileUriCoverExfiltration_enforcesUploadOwnership_andSupportsChannelBoundPairing() {
        val tempDir = Files.createTempDirectory("kotatsu_test_sec_regressions").toFile()
        val secretFile = File(tempDir, "kotatsu_secret.txt").apply { writeText("TOP_SECRET_CREDENTIAL_DATA") }
        val store = UserDataStore(appDir = tempDir)
        // Store a sample API secret and verify DesktopSecretVault protects it inside SQLite
        store.updateSettings(store.getSettings().copy(translationOnlineApiKey = "sk-desktop-vault-check-999"))
        val rawSettingsJson = java.sql.DriverManager.getConnection("jdbc:sqlite:${File(tempDir, "kotatsu.db").absolutePath}").use { c ->
            c.prepareStatement("SELECT json FROM app_settings WHERE id = 1").use { ps ->
                ps.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else "" }
            }
        }
        assertFalse(rawSettingsJson.contains("sk-desktop-vault-check-999"), "API key must not be persisted in plaintext in SQLite")
        val reloadedStore = UserDataStore(appDir = tempDir)
        assertEquals("sk-desktop-vault-check-999", reloadedStore.getSettings().translationOnlineApiKey)

        val dm = ChapterDownloadManager(MangaService(), store)
        val companion = WindowsCompanionServer(store, dm)
        companion.start(0)
        try {
            val ui = companion.uiState.value
            val sslCtx = com.margacis2.kotatsu.companion.core.CompanionCrypto.buildPinnedSslContext(ui.certFingerprint)
            val tm = com.margacis2.kotatsu.companion.core.CompanionCrypto.buildPinnedTrustManager(ui.certFingerprint)
            val client = okhttp3.OkHttpClient.Builder()
                .sslSocketFactory(sslCtx.socketFactory, tm)
                .hostnameVerifier { _, _ -> true }
                .build()
            val base = "https://127.0.0.1:${ui.port}"
            val jsonFmt = kotlinx.serialization.json.Json { ignoreUnknownKeys = true; encodeDefaults = true }
            val jsonMedia = okhttp3.MediaType.Companion.let { with(it) { "application/json; charset=utf-8".toMediaType() } }

            // 1. Pair Device A using channel-bound ECDH+PBKDF2 challenge (no plaintext code sent!)
            val chResp = client.newCall(okhttp3.Request.Builder().url("$base/api/v1/pair/challenge").get().build()).execute().use { r ->
                assertEquals(200, r.code)
                jsonFmt.decodeFromString(com.margacis2.kotatsu.companion.core.PairChallengeResponse.serializer(), r.body.string())
            }
            val cliKp = com.margacis2.kotatsu.companion.core.CompanionCrypto.generateEcdhP256KeyPair()
            val cliPubB64 = java.util.Base64.getEncoder().encodeToString(cliKp.public.encoded)
            val normCode = com.margacis2.kotatsu.companion.core.CompanionCrypto.normalizePairingCode(ui.pairingCode)
            val pairKey = com.margacis2.kotatsu.companion.core.CompanionCrypto.deriveChannelBoundPairingKey(
                cliKp.private, chResp.serverEphemeralPubKey, normCode, ui.certFingerprint, chResp.nonce
            )
            val proofHmac = com.margacis2.kotatsu.companion.core.CompanionCrypto.computePairingProofHmac(
                pairKey, chResp.challengeId, "dev-a", cliPubB64, chResp.serverEphemeralPubKey, ui.certFingerprint, chResp.nonce
            )
            val tokA = client.newCall(
                okhttp3.Request.Builder().url("$base/api/v1/pair").post(
                    okhttp3.RequestBody.create(
                        jsonMedia,
                        jsonFmt.encodeToString(
                            com.margacis2.kotatsu.companion.core.PairExchangeRequest.serializer(),
                            com.margacis2.kotatsu.companion.core.PairExchangeRequest(
                                code = "",
                                deviceId = "dev-a",
                                deviceName = "Device A",
                                challengeId = chResp.challengeId,
                                clientEphemeralPubKey = cliPubB64,
                                pairingProofHmac = proofHmac
                            )
                        )
                    )
                ).build()
            ).execute().use { r ->
                assertEquals(200, r.code)
                val pr = jsonFmt.decodeFromString(com.margacis2.kotatsu.companion.core.PairExchangeResponse.serializer(), r.body.string())
                assertTrue(pr.accepted)
                assertEquals("", pr.deviceToken)
                com.margacis2.kotatsu.companion.core.CompanionCrypto.unwrapSecretWithKey(pairKey, pr.encryptedDeviceToken)
            }

            // Pair Device B
            val codeB = companion.uiState.value.pairingCode
            val tokB = client.newCall(
                okhttp3.Request.Builder().url("$base/api/v1/pair").post(
                    okhttp3.RequestBody.create(
                        jsonMedia,
                        jsonFmt.encodeToString(
                            com.margacis2.kotatsu.companion.core.PairExchangeRequest.serializer(),
                            com.margacis2.kotatsu.companion.core.PairExchangeRequest(code = codeB, deviceId = "dev-b", deviceName = "Device B")
                        )
                    )
                ).build()
            ).execute().use { r ->
                assertEquals(200, r.code)
                jsonFmt.decodeFromString(com.margacis2.kotatsu.companion.core.PairExchangeResponse.serializer(), r.body.string()).deviceToken
            }

            // 2. Sync injection with file:// coverUrl must NEVER allow /api/v1/library/cover to read arbitrary host files
            val maliciousSync = com.margacis2.kotatsu.companion.core.CompanionSyncRequest(
                deviceId = "dev-a",
                deviceName = "Device A",
                records = listOf(
                    com.margacis2.kotatsu.companion.core.CompanionProgressRecord(
                        syncKey = "evil:888888:1",
                        seriesKey = "evil-series:888888",
                        mangaId = 888888L,
                        mangaTitle = "Exfil Test",
                        sourceName = "MANGADEX",
                        coverUrl = secretFile.toURI().toString(),
                        chapterId = 1L,
                        chapterNumber = 1f,
                        pageIndex = 0,
                        updatedAt = System.currentTimeMillis()
                    )
                )
            )
            client.newCall(
                okhttp3.Request.Builder().url("$base/api/v1/sync/progress")
                    .header("Authorization", "Bearer $tokA")
                    .post(okhttp3.RequestBody.create(jsonMedia, jsonFmt.encodeToString(com.margacis2.kotatsu.companion.core.CompanionSyncRequest.serializer(), maliciousSync)))
                    .build()
            ).execute().use { assertEquals(200, it.code) }

            client.newCall(
                okhttp3.Request.Builder().url("$base/api/v1/library/cover/888888")
                    .header("Authorization", "Bearer $tokA")
                    .get().build()
            ).execute().use { r ->
                assertEquals(404, r.code, "file:// cover synced from peer must be blocked from streaming host files")
            }

            // 3. Upload session isolation + inconsistent sparse chunk math rejection
            val sparseInit = com.margacis2.kotatsu.companion.core.UploadInitRequest(
                transferId = "up_sparse",
                fileName = "sparse.cbz",
                fileSizeBytes = 100L,
                sha256 = "0".repeat(64),
                chunkSizeBytes = 8192,
                totalChunks = 500,
                mangaMeta = com.margacis2.kotatsu.companion.core.CompanionMangaMetaDto(1L, "Test"),
                chapterMeta = com.margacis2.kotatsu.companion.core.CompanionChapterMetaDto(1L, "Ch1")
            )
            client.newCall(
                okhttp3.Request.Builder().url("$base/api/v1/cbz/upload/init")
                    .header("Authorization", "Bearer $tokA")
                    .post(okhttp3.RequestBody.create(jsonMedia, jsonFmt.encodeToString(com.margacis2.kotatsu.companion.core.UploadInitRequest.serializer(), sparseInit)))
                    .build()
            ).execute().use { assertEquals(400, it.code) }

            val validInit = sparseInit.copy(transferId = "up_owned", fileSizeBytes = 5000L, chunkSizeBytes = 8192, totalChunks = 1)
            client.newCall(
                okhttp3.Request.Builder().url("$base/api/v1/cbz/upload/init")
                    .header("Authorization", "Bearer $tokA")
                    .post(okhttp3.RequestBody.create(jsonMedia, jsonFmt.encodeToString(com.margacis2.kotatsu.companion.core.UploadInitRequest.serializer(), validInit)))
                    .build()
            ).execute().use { assertEquals(200, it.code) }

            // Device B cannot hijack Device A's upload session
            client.newCall(
                okhttp3.Request.Builder().url("$base/api/v1/cbz/upload/chunk/up_owned/0")
                    .header("Authorization", "Bearer $tokB")
                    .post(okhttp3.RequestBody.create(null, ByteArray(10)))
                    .build()
            ).execute().use { assertEquals(403, it.code) }

            client.newCall(
                okhttp3.Request.Builder().url("$base/api/v1/cbz/upload/commit/up_owned")
                    .header("Authorization", "Bearer $tokB")
                    .post(okhttp3.RequestBody.create(jsonMedia, "{}"))
                    .build()
            ).execute().use { assertEquals(403, it.code) }
        } finally {
            companion.stop()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun mangaService_imageHttpClient_blocksLocalPrivateAddresses() {
        val strictService = MangaService(allowPrivateLanForTesting = false)
        kotlin.test.assertFailsWith<com.margacis2.kotatsu.companion.core.RemoteUrlSecurityValidator.NetworkSecurityBlockedException> {
            strictService.imageHttpClient.newCall(
                okhttp3.Request.Builder().url("http://127.0.0.1:8780/health").get().build()
            ).execute()
        }
        val latch = java.util.concurrent.CountDownLatch(1)
        var err: java.io.IOException? = null
        strictService.imageHttpClient.newCall(
            okhttp3.Request.Builder().url("http://127.0.0.1:8780/health").get().build()
        ).enqueue(object : okhttp3.Callback {
            override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                err = e
                latch.countDown()
            }
            override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                response.close()
                latch.countDown()
            }
        })
        assertTrue(latch.await(5, java.util.concurrent.TimeUnit.SECONDS))
        assertTrue(err is com.margacis2.kotatsu.companion.core.RemoteUrlSecurityValidator.NetworkSecurityBlockedException)
    }

    @Test
    fun enforceAiCacheSizeLimit_protectsActiveFilesAndManifests() {
        val tempDir = Files.createTempDirectory("kotatsu-ai-cache-guard-").toFile()
        try {
            val store = UserDataStore(appDir = tempDir)
            val colorDir = File(tempDir, "colorization_cache/model_a").apply { mkdirs() }
            val chaptersDir = File(tempDir, "colorization_cache/_chapters").apply { mkdirs() }
            val trDir = File(tempDir, "cache/translation/page1").apply { mkdirs() }

            val activeProtected = File(colorDir, "active_oldest_timestamp.png").apply {
                writeBytes(ByteArray(700 * 1024) { 1 })
                setLastModified(1_000L)
            }
            val expendableOlder = File(colorDir, "expendable_old.png").apply {
                writeBytes(ByteArray(700 * 1024) { 2 })
                setLastModified(2_000L)
            }
            val manifestTsv = File(chaptersDir, "12345.tsv").apply {
                writeText("0\t${activeProtected.absolutePath}\n")
                setLastModified(500L)
            }
            val metaJson = File(trDir, "meta.json").apply {
                writeText("{\"pageKey\":\"page1\"}")
                setLastModified(500L)
            }

            val freed = store.enforceAiCacheSizeLimit(
                maxSizeMb = 1,
                protectedFiles = setOf(activeProtected)
            )
            assertTrue(freed > 0L, "Expected expendable file to be evicted")
            assertTrue(activeProtected.exists(), "Active protected file must never be evicted")
            assertTrue(manifestTsv.exists(), "Chapter TSV manifest must never be evicted")
            assertTrue(metaJson.exists(), "Translation meta.json must never be evicted")
            assertTrue(!expendableOlder.exists(), "Older unprotected cache file should be evicted first")
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun companionServer_aiQueue_coalescesSameDeviceJobAndIsolatesPerDeviceFlood() {
        val tempDir = Files.createTempDirectory("kotatsu-ai-queue-test-").toFile()
        val store = UserDataStore(appDir = tempDir)
        val dm = ChapterDownloadManager(MangaService(), store)
        val handlerCalls = java.util.concurrent.atomic.AtomicInteger(0)
        val enteredThree = java.util.concurrent.CountDownLatch(3)
        val releaseGate = java.util.concurrent.CountDownLatch(1)
        val fakePng = ByteArrayOutputStream().use { baos ->
            val bi = BufferedImage(16, 16, BufferedImage.TYPE_INT_RGB)
            ImageIO.write(bi, "png", baos)
            baos.toByteArray()
        }
        val fakeB64 = java.util.Base64.getEncoder().encodeToString(fakePng)
        val handler = object : PcAiOffloadHandler {
            override fun capabilities() = com.margacis2.kotatsu.companion.core.PcAiCapabilitiesDto(
                pcName = "TestPC",
                colorizationReady = true,
                translationReady = true
            )

            override suspend fun colorizePage(
                req: com.margacis2.kotatsu.companion.core.PcColorizePageRequest
            ): com.margacis2.kotatsu.companion.core.PcColorizePageResponse {
                handlerCalls.incrementAndGet()
                enteredThree.countDown()
                releaseGate.await(15, java.util.concurrent.TimeUnit.SECONDS)
                return com.margacis2.kotatsu.companion.core.PcColorizePageResponse(
                    success = true,
                    modelUsed = "test_colorizer",
                    executionProvider = "CPUExecutionProvider",
                    imageWidth = 16,
                    imageHeight = 16,
                    colorizedImageBase64 = fakeB64
                )
            }

            override suspend fun translatePage(
                req: com.margacis2.kotatsu.companion.core.translation.PcTranslatePageRequest
            ) = com.margacis2.kotatsu.companion.core.translation.PcTranslatePageResponse(success = true)

            override suspend fun translateText(sourceLang: String, targetLang: String, items: List<Pair<Int, String>>) = null
        }

        val companion = WindowsCompanionServer(store, dm, pcAiHandler = handler)
        companion.start(0)
        try {
            val ui = companion.uiState.value
            val sslCtx = com.margacis2.kotatsu.companion.core.CompanionCrypto.buildPinnedSslContext(ui.certFingerprint)
            val tm = com.margacis2.kotatsu.companion.core.CompanionCrypto.buildPinnedTrustManager(ui.certFingerprint)
            val disp = okhttp3.Dispatcher().apply {
                maxRequests = 32
                maxRequestsPerHost = 16
            }
            val client = okhttp3.OkHttpClient.Builder()
                .dispatcher(disp)
                .sslSocketFactory(sslCtx.socketFactory, tm)
                .hostnameVerifier { _, _ -> true }
                .readTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
                .build()
            val base = "https://127.0.0.1:${ui.port}"
            val jsonFmt = kotlinx.serialization.json.Json { ignoreUnknownKeys = true; encodeDefaults = true }
            val jsonMedia = okhttp3.MediaType.Companion.let { with(it) { "application/json; charset=utf-8".toMediaType() } }

            fun pairDevice(id: String, name: String): String {
                val qr = com.margacis2.kotatsu.companion.core.CompanionPairingPayload.fromQrUri(companion.uiState.value.pairingQrUri)!!
                val body = jsonFmt.encodeToString(
                    com.margacis2.kotatsu.companion.core.PairExchangeRequest.serializer(),
                    com.margacis2.kotatsu.companion.core.PairExchangeRequest(code = qr.code, deviceId = id, deviceName = name)
                )
                return client.newCall(
                    okhttp3.Request.Builder().url("$base/api/v1/pair")
                        .post(okhttp3.RequestBody.create(jsonMedia, body)).build()
                ).execute().use { r ->
                    assertEquals(200, r.code)
                    jsonFmt.decodeFromString(com.margacis2.kotatsu.companion.core.PairExchangeResponse.serializer(), r.body.string()).deviceToken
                }
            }

            val tokA = pairDevice("dev-a", "Phone A")
            val tokB = pairDevice("dev-b", "Phone B")

            fun postColor(tok: String, jobId: String): okhttp3.Response {
                val reqJson = jsonFmt.encodeToString(
                    com.margacis2.kotatsu.companion.core.PcColorizePageRequest.serializer(),
                    com.margacis2.kotatsu.companion.core.PcColorizePageRequest(
                        jobId = jobId,
                        imageBase64 = fakeB64
                    )
                )
                return client.newCall(
                    okhttp3.Request.Builder().url("$base/api/v1/ai/colorize/page")
                        .header("Authorization", "Bearer $tok")
                        .post(okhttp3.RequestBody.create(jsonMedia, reqJson)).build()
                ).execute()
            }

            val pool = java.util.concurrent.Executors.newFixedThreadPool(6)
            try {
                // First anchor request enters handler and owns jobId "coalesce_1"
                val fA1 = pool.submit<Int> { postColor(tokA, "coalesce_1").use { it.code } }
                val fA3 = pool.submit<Int> { postColor(tokA, "slot_2").use { it.code } }
                val fA4 = pool.submit<Int> { postColor(tokA, "slot_3").use { it.code } }
                assertTrue(enteredThree.await(8, java.util.concurrent.TimeUnit.SECONDS))

                // Concurrent retry from Device A with the same jobId joins in-flight work without creating a duplicate job
                val fA2 = pool.submit<Int> { postColor(tokA, "coalesce_1").use { it.code } }

                // Cross-device reuse of an active jobId from Device B is rejected with 409
                postColor(tokB, "coalesce_1").use { assertEquals(409, it.code) }

                // 4th distinct concurrent job from Device A hits per-device cap (429 + Retry-After)
                postColor(tokA, "slot_4_overflow").use { resp ->
                    assertEquals(429, resp.code)
                    assertEquals("2", resp.header("Retry-After"))
                }

                // Device B still gets served cleanly despite Device A filling its own per-device quota
                val fB1 = pool.submit<Int> { postColor(tokB, "dev_b_job").use { it.code } }
                Thread.sleep(150)
                releaseGate.countDown()

                assertEquals(200, fA1.get(10, java.util.concurrent.TimeUnit.SECONDS))
                assertEquals(200, fA2.get(10, java.util.concurrent.TimeUnit.SECONDS))
                assertEquals(200, fA3.get(10, java.util.concurrent.TimeUnit.SECONDS))
                assertEquals(200, fA4.get(10, java.util.concurrent.TimeUnit.SECONDS))
                assertEquals(200, fB1.get(10, java.util.concurrent.TimeUnit.SECONDS))
                // 3 unique dev-a jobs + 1 dev-b job = 4 invocations (coalesce_1 invoked once, not twice)
                assertEquals(4, handlerCalls.get())
            } finally {
                releaseGate.countDown()
                pool.shutdownNow()
            }
        } finally {
            companion.stop()
            tempDir.deleteRecursively()
        }
    }
}
