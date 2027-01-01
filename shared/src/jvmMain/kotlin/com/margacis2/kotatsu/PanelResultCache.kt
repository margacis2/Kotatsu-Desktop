package com.margacis2.kotatsu

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

@Serializable
private data class CachedRect(val l: Float, val t: Float, val r: Float, val b: Float, val s: Float)

@Serializable
private data class CachedPanels(val aspect: Float, val panels: List<CachedRect>)

/**
 * Persists detection results (one tiny JSON file per page) under
 * ~/.kotatsu-desktop.fork/panel_cache so panels survive app restarts and never
 * need to be detected twice.
 */
class PanelResultCache(appDataDir: File) {

    companion object {
        /** Bump when parsing/sorting changes so stale results are ignored. */
        private const val CACHE_VERSION = 2
        private const val MAX_AGE_MS = 60L * 24 * 60 * 60 * 1000 // 60 days unused -> deleted
        private val prunedOnce = AtomicBoolean(false)

        fun keyFor(
            modelId: String,
            isRightToLeft: Boolean,
            chapterId: Any?,
            pageIndex: Int,
            pageUrl: String
        ): String = "v$CACHE_VERSION|$modelId|rtl=$isRightToLeft|$chapterId|$pageIndex|$pageUrl"
    }

    private val dir = File(appDataDir, "panel_cache").apply { mkdirs() }
    private val json = Json { ignoreUnknownKeys = true }

    init {
        if (prunedOnce.compareAndSet(false, true)) prune()
    }

    private fun fileFor(key: String): File {
        val hash = MessageDigest.getInstance("SHA-1").digest(key.toByteArray())
            .joinToString("") { "%02x".format(it) }
        return File(dir, "$hash.json")
    }

    /** Returns (pageAspectRatio, panels) or null when nothing is stored. */
    fun get(key: String): Pair<Float, List<NormalizedPanelRect>>? {
        val file = fileFor(key)
        if (!file.exists()) return null
        return runCatching {
            val cached = json.decodeFromString(CachedPanels.serializer(), file.readText())
            file.setLastModified(System.currentTimeMillis()) // mark as recently used
            cached.aspect to cached.panels.map { NormalizedPanelRect(it.l, it.t, it.r, it.b, it.s) }
        }.getOrNull()
    }

    fun put(key: String, aspect: Float, panels: List<NormalizedPanelRect>) {
        runCatching {
            val payload = CachedPanels(aspect, panels.map { CachedRect(it.left, it.top, it.right, it.bottom, it.score) })
            val target = fileFor(key)
            val tmp = File(dir, target.name + ".tmp")
            tmp.writeText(json.encodeToString(CachedPanels.serializer(), payload))
            if (!tmp.renameTo(target)) {
                target.delete()
                tmp.renameTo(target)
            }
        }
    }

    fun clear() {
        dir.listFiles()?.forEach { it.delete() }
    }

    private fun prune() {
        val cutoff = System.currentTimeMillis() - MAX_AGE_MS
        runCatching {
            dir.listFiles()?.forEach { if (it.lastModified() < cutoff) it.delete() }
        }
    }
}