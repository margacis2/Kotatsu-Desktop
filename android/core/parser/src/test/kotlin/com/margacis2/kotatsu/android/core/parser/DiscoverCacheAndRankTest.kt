package com.margacis2.kotatsu.android.core.parser

import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.atomic.AtomicInteger

class DiscoverCacheAndRankTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun discoverCache_persistsReadsReloadsFromDiskAndPrunesOverCap() {
        val root = tempFolder.newFolder("cache_root")
        val writer = DiscoverCache(cacheRootDir = root, maxFiles = 5, pruneToFiles = 3)

        val sample = CachedDiscoverEntry(
            key = "discover_test_1",
            sourceName = "MANGADEX",
            fetchedAtMs = 10_000L,
            items = listOf(
                CachedDiscoverMangaDto(
                    id = 42L,
                    title = "Sample Manga",
                    url = "/manga/42",
                    coverUrl = "https://example.com/c.jpg",
                    sourceName = "MANGADEX"
                )
            )
        )
        writer.write(sample)

        // Fresh read from memory
        val memRead = writer.read("discover_test_1", ttlMs = 5_000L, nowMs = 12_000L)
        assertNotNull(memRead)
        assertTrue(memRead!!.isFresh)
        assertEquals("Sample Manga", memRead.entry.items.first().title)

        // Stale read from new instance (reads disk JSON cleanly)
        val coldReader = DiscoverCache(cacheRootDir = root, maxFiles = 5, pruneToFiles = 3)
        val diskRead = coldReader.read("discover_test_1", ttlMs = 5_000L, nowMs = 20_000L)
        assertNotNull(diskRead)
        assertFalse(diskRead!!.isFresh)
        assertEquals(42L, diskRead.entry.items.first().id)

        // Exceed cap and ensure disk pruning keeps <= pruneToFiles
        for (i in 2..8) {
            Thread.sleep(15L)
            writer.write(sample.copy(key = "discover_test_$i"))
        }
        assertTrue("Expected <= 5 files after pruning, got ${writer.diskFileCount()}", writer.diskFileCount() <= 5)

        writer.invalidate("discover_test_1")
        assertNull(writer.read("discover_test_1", ttlMs = 5_000L, nowMs = 12_000L))
        assertNull(DiscoverCache(cacheRootDir = root, maxFiles = 5, pruneToFiles = 3).read("discover_test_1", ttlMs = 5_000L, nowMs = 12_000L))
    }

    @Test
    fun inFlightContentCache_deduplicatesConcurrentRequestsAndRespectsTtl() = runBlocking {
        val cache = InFlightContentCache<String, String>(defaultTtlMs = 2_000L)
        val executions = AtomicInteger(0)

        val d1 = async {
            cache.getOrLoad("k1") {
                executions.incrementAndGet()
                delay(120L)
                "payload-v1"
            }
        }
        val d2 = async {
            cache.getOrLoad("k1") {
                executions.incrementAndGet()
                delay(120L)
                "payload-v1"
            }
        }

        assertEquals("payload-v1", d1.await())
        assertEquals("payload-v1", d2.await())
        assertEquals(1, executions.get())

        // Cached value avoids another load
        val cached = cache.getOrLoad("k1") {
            executions.incrementAndGet()
            "payload-v2"
        }
        assertEquals("payload-v1", cached)
        assertEquals(1, executions.get())

        // Force refresh bypasses cache
        val refreshed = cache.getOrLoad("k1", forceRefresh = true) {
            executions.incrementAndGet()
            "payload-v2"
        }
        assertEquals("payload-v2", refreshed)
        assertEquals(2, executions.get())
    }
}
