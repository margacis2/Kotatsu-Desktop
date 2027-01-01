package com.margacis2.kotatsu

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.koitharu.kotatsu.parsers.DirectParsersAccess
import org.koitharu.kotatsu.parsers.model.Manga
import org.koitharu.kotatsu.parsers.model.MangaChapter
import org.koitharu.kotatsu.parsers.model.MangaParserSource
import java.nio.file.Files
import kotlin.system.measureNanoTime
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Reproducible JVM micro-benchmarks verifying startup, hardware probing,
 * SQLite persistence, and caching optimizations without sacrificing correctness.
 */
@OptIn(DirectParsersAccess::class)
class PerformanceBaselineBenchmarkTest {

    @Test
    fun benchmarkStartupAndHardwareSnapshotPaths() = runBlocking {
        val tempDir = Files.createTempDirectory("kotatsu_perf_bench").toFile()
        try {
            val src = MangaParserSource.MANGADEX
            fun makeManga(id: Long, title: String) = Manga(
                id = id,
                title = title,
                altTitles = emptySet(),
                url = "https://example.org/m/$id",
                publicUrl = "https://example.org/m/$id",
                rating = 4.5f,
                contentRating = null,
                coverUrl = "https://example.org/c/$id.jpg",
                largeCoverUrl = null,
                tags = emptySet(),
                state = null,
                authors = setOf("Author"),
                source = src
            )
            fun makeChapter(id: Long, num: Float) = MangaChapter(
                id = id,
                title = "Chapter $id",
                number = num,
                volume = 0,
                url = "https://example.org/ch/$id",
                scanlator = null,
                uploadDate = 0L,
                branch = null,
                source = src
            )

            // 1. Seed realistic user store data (120 favorites + 250 history)
            val seedStore = UserDataStore(tempDir)
            (1..120).forEach { i ->
                seedStore.toggleFavorite(makeManga(i.toLong(), "Fav Manga $i"), src)
            }
            val tSeedHistNs = measureNanoTime {
                (1..250).forEach { i ->
                    seedStore.recordReadingProgress(
                        makeManga(1000L + i, "Hist Manga $i"),
                        src,
                        makeChapter(i.toLong(), i.toFloat()),
                        i % 20
                    )
                }
            }

            // 2. Measure cold store reload + MangaService initialization (sequential vs parallel)
            var reloadedCount = 0
            val tSequentialInitNs = measureNanoTime {
                val store = UserDataStore(tempDir)
                reloadedCount = store.getHistory().size
                val svc = MangaService()
                svc.applyNetworkSettings(store.getSettings())
            }
            val tParallelInitNs = measureNanoTime {
                coroutineScope {
                    val storeDeferred = async { UserDataStore(tempDir) }
                    val svcDeferred = async { MangaService() }
                    val store = storeDeferred.await()
                    val svc = svcDeferred.await()
                    svc.applyNetworkSettings(store.getSettings())
                }
            }

            // 3. Measure DesktopHardwareMonitor cold vs repeated polling calls
            val tHwBlockingColdNs = measureNanoTime {
                DesktopHardwareMonitor.sampleSnapshotBlocking(preferGpu = true)
            }
            val tHwBlockingWarm10Ns = measureNanoTime {
                repeat(10) { DesktopHardwareMonitor.sampleSnapshotBlocking(preferGpu = true) }
            }
            val tHwSample5Ns = measureNanoTime {
                repeat(5) { DesktopHardwareMonitor.sampleSnapshot(preferGpu = true) }
            }

            // 4. Measure rapid page-turn delta writes (20 sequential page progress saves)
            val liveStore = UserDataStore(tempDir)
            val sampleManga = makeManga(1001L, "Hist Manga 1")
            val sampleChapter = makeChapter(999L, 999f)
            val tDeltaUpdates20Ns = measureNanoTime {
                repeat(20) { p ->
                    liveStore.recordReadingProgress(sampleManga, src, sampleChapter, p)
                }
            }

            val finalPage = liveStore.getHistoryForManga(sampleManga.id)?.lastPageIndex
            val verifyStore = UserDataStore(tempDir)
            val persistedPage = verifyStore.getHistoryForManga(sampleManga.id)?.lastPageIndex

            println(
                "[PERF_BENCH] reloadedHist=$reloadedCount " +
                    "seedHist250Ms=${tSeedHistNs / 1_000_000.0} " +
                    "seqInitMs=${tSequentialInitNs / 1_000_000.0} " +
                    "parInitMs=${tParallelInitNs / 1_000_000.0} " +
                    "hwBlockColdMs=${tHwBlockingColdNs / 1_000_000.0} " +
                    "hwBlockWarm10Ms=${tHwBlockingWarm10Ns / 1_000_000.0} " +
                    "hwSample5Ms=${tHwSample5Ns / 1_000_000.0} " +
                    "delta20Ms=${tDeltaUpdates20Ns / 1_000_000.0} " +
                    "finalPage=$finalPage persistedPage=$persistedPage"
            )
            assertTrue(reloadedCount >= 250)
            kotlin.test.assertEquals(19, finalPage)
            kotlin.test.assertEquals(19, persistedPage)

            // 5. Verify tombstone clearing still falls back cleanly to full delta save
            verifyStore.removeHistoryEntries(setOf(sampleManga.id))
            kotlin.test.assertNull(verifyStore.getHistoryForManga(sampleManga.id))
            assertTrue(sampleManga.id in verifyStore.getSettings().deletedHistoryIds)
            verifyStore.recordReadingProgress(sampleManga, src, sampleChapter, 25)
            val restoredReload = UserDataStore(tempDir)
            kotlin.test.assertEquals(25, restoredReload.getHistoryForManga(sampleManga.id)?.lastPageIndex)
            kotlin.test.assertFalse(sampleManga.id in restoredReload.getSettings().deletedHistoryIds)
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
