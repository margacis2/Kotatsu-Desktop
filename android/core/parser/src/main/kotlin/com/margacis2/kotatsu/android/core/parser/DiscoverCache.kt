package com.margacis2.kotatsu.android.core.parser

import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

@Serializable
data class CachedDiscoverMangaDto(
    val id: Long,
    val title: String,
    val altTitles: List<String> = emptyList(),
    val url: String,
    val publicUrl: String = "",
    val coverUrl: String = "",
    val largeCoverUrl: String? = null,
    val rating: Float = -1f,
    val isNsfw: Boolean = false,
    val authors: List<String> = emptyList(),
    val sourceName: String
)

@Serializable
data class CachedDiscoverEntry(
    val key: String,
    val sourceName: String,
    val fetchedAtMs: Long,
    val items: List<CachedDiscoverMangaDto>
)

/**
 * Stale-while-revalidate two-tier cache (in-memory + atomic JSON disk files) modeled after Tsukimi's DiscoverCache.
 * Stores up to [maxFiles] discover feed shelves on disk and trims oldest files back to [pruneToFiles].
 */
class DiscoverCache(
    private val cacheRootDir: File,
    private val maxFiles: Int = 200,
    private val pruneToFiles: Int = 150
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val memory = ConcurrentHashMap<String, CachedDiscoverEntry>()
    private val dir: File = File(cacheRootDir, "discover_cache").apply { mkdirs() }

    data class CacheReadResult(
        val entry: CachedDiscoverEntry,
        val isFresh: Boolean
    )

    fun read(key: String, ttlMs: Long, nowMs: Long = System.currentTimeMillis()): CacheReadResult? {
        memory[key]?.let { mem ->
            val fresh = (nowMs - mem.fetchedAtMs) in 0L..ttlMs
            return CacheReadResult(mem, fresh)
        }
        val file = keyToFile(key)
        if (!file.isFile) return null
        val parsed = runCatching {
            json.decodeFromString<CachedDiscoverEntry>(file.readText(Charsets.UTF_8))
        }.getOrNull() ?: return null
        memory[key] = parsed
        val fresh = (nowMs - parsed.fetchedAtMs) in 0L..ttlMs
        return CacheReadResult(parsed, fresh)
    }

    fun write(entry: CachedDiscoverEntry) {
        memory[entry.key] = entry
        runCatching {
            if (!dir.exists()) dir.mkdirs()
            val target = keyToFile(entry.key)
            val tmp = File(dir, "${target.name}.tmp")
            tmp.writeText(json.encodeToString(entry), Charsets.UTF_8)
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            pruneDiskIfNeeded()
        }
    }

    fun invalidate(key: String) {
        memory.remove(key)
        runCatching { keyToFile(key).delete() }
    }

    fun clearAll() {
        memory.clear()
        runCatching {
            dir.listFiles()?.forEach { it.delete() }
        }
    }

    fun diskFileCount(): Int = dir.listFiles()?.count { it.isFile && it.name.endsWith(".json") } ?: 0

    private fun pruneDiskIfNeeded() {
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".json") } ?: return
        if (files.size <= maxFiles) return
        val sorted = files.sortedBy { it.lastModified() }
        val toDelete = (files.size - pruneToFiles).coerceAtLeast(0)
        for (i in 0 until toDelete.coerceAtMost(sorted.size)) {
            sorted[i].delete()
        }
    }

    private fun keyToFile(key: String): File {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(key.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
            .take(32)
        return File(dir, "$digest.json")
    }
}

/**
 * In-flight request deduplicator + short-TTL memory cache for metadata and page lists.
 */
class InFlightContentCache<K : Any, V : Any>(
    private val defaultTtlMs: Long = 90_000L
) {
    private data class TimedValue<V>(val value: V, val expiresAtMs: Long)

    private val values = ConcurrentHashMap<K, TimedValue<V>>()
    private val inFlight = ConcurrentHashMap<K, CompletableDeferred<V>>()

    fun getIfFresh(key: K, nowMs: Long = System.currentTimeMillis()): V? {
        val cached = values[key] ?: return null
        if (cached.expiresAtMs >= nowMs) return cached.value
        values.remove(key, cached)
        return null
    }

    suspend fun getOrLoad(
        key: K,
        ttlMs: Long = defaultTtlMs,
        forceRefresh: Boolean = false,
        loader: suspend () -> V
    ): V {
        val now = System.currentTimeMillis()
        if (!forceRefresh) {
            getIfFresh(key, now)?.let { return it }
        }
        inFlight[key]?.let { existing ->
            if (!existing.isCompleted && !existing.isCancelled) {
                return existing.await()
            }
        }
        val deferred = CompletableDeferred<V>()
        val prev = inFlight.putIfAbsent(key, deferred)
        if (prev != null && !prev.isCompleted && !prev.isCancelled) {
            return prev.await()
        }
        return try {
            val loaded = loader()
            values[key] = TimedValue(loaded, System.currentTimeMillis() + ttlMs.coerceAtLeast(1_000L))
            deferred.complete(loaded)
            loaded
        } catch (t: Throwable) {
            deferred.completeExceptionally(t)
            throw t
        } finally {
            inFlight.remove(key, deferred)
        }
    }

    fun invalidate(key: K) {
        values.remove(key)
    }

    fun clear() {
        values.clear()
    }
}
