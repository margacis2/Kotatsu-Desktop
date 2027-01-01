package com.margacis2.kotatsu.android.core.reader

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import android.util.LruCache
import com.margacis2.kotatsu.android.core.common.AndroidChapterEntity
import com.margacis2.kotatsu.android.core.network.AndroidNetworkStack
import com.margacis2.kotatsu.android.core.parser.AndroidMangaRepository
import com.margacis2.kotatsu.companion.core.CompanionCbzArchive
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.koitharu.kotatsu.parsers.model.MangaPage
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipFile

/**
 * Unified, memory-bounded page source supporting local CBZ/ZIP archives, extracted local
 * folders, and online Kotatsu parser chapters with disk-backed page caching and prefetching.
 */
class ReaderPageSource private constructor(
    private val context: Context,
    val chapter: AndroidChapterEntity,
    private val zipFile: ZipFile?,
    private val localEntries: List<String>,
    private val remotePages: List<MangaPage>,
    private val networkStack: AndroidNetworkStack?,
    private val mangaRepo: AndroidMangaRepository?
) : Closeable {

    val pageCount: Int
        get() = if (zipFile != null) localEntries.size else remotePages.size

    private val pageCacheDir = File(context.cacheDir, "reader_pages/${chapter.chapterId}").apply { mkdirs() }
    private val fetchLocks = ConcurrentHashMap<Int, Mutex>()
    private val pageHashes = ConcurrentHashMap<Int, String>()
    private val verifiedImageFiles = ConcurrentHashMap<String, Long>()
    private val activePrefetchJobs = ConcurrentHashMap<Int, Job>()
    private val prefetchScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val zipMutex = Any()

    @Volatile
    private var lastPlanAtMs: Long = 0L
    @Volatile
    private var cachedPlan: com.margacis2.kotatsu.companion.core.AdaptiveExecutionPlan? = null

    private val memoryCache: LruCache<String, Bitmap> = run {
        val plan = adaptiveDecodePlan()
        val capKb = (plan.imageMemoryCacheMb * 1024).coerceIn(12 * 1024, 96 * 1024)
        object : LruCache<String, Bitmap>(capKb) {
            override fun sizeOf(key: String, value: Bitmap): Int =
                (value.allocationByteCount / 1024).coerceAtLeast(1)
        }
    }

    private fun adaptiveDecodePlan(): com.margacis2.kotatsu.companion.core.AdaptiveExecutionPlan {
        val now = System.currentTimeMillis()
        cachedPlan?.let { existing ->
            if (now - lastPlanAtMs < 2000L) return existing
        }
        val caps = com.margacis2.kotatsu.android.core.common.AndroidHardwareDetector.inspect(context)
        return com.margacis2.kotatsu.companion.core.AdaptivePerformanceEngine.buildExecutionPlan(caps).also {
            cachedPlan = it
            lastPlanAtMs = now
        }
    }

    fun pageStableKey(pageIndex: Int): String =
        if (zipFile != null) {
            val name = localEntries.getOrNull(pageIndex) ?: "$pageIndex"
            "cbz:${chapter.archiveSha256.ifBlank { "${chapter.mangaId}_${chapter.chapterId}" }}:$pageIndex:$name"
        } else {
            val page = remotePages.getOrNull(pageIndex)
            "online:${chapter.mangaId}:${chapter.chapterId}:$pageIndex:${page?.id ?: 0}:${page?.url?.hashCode() ?: 0}"
        }

    fun getCachedPageContentSha256(pageIndex: Int): String? = pageHashes[pageIndex]

    suspend fun getOrComputePageContentSha256(pageIndex: Int): String {
        pageHashes[pageIndex]?.let { return it }
        val bytes = loadPageBytes(pageIndex)
        if (bytes.isEmpty()) return ""
        val hash = sha256Hex(bytes)
        pageHashes[pageIndex] = hash
        return hash
    }

    suspend fun loadPageBytesWithHash(pageIndex: Int): Pair<ByteArray, String> {
        val bytes = loadPageBytes(pageIndex)
        if (bytes.isEmpty()) return bytes to ""
        val hash = pageHashes.getOrPut(pageIndex) { sha256Hex(bytes) }
        return bytes to hash
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @OptIn(org.koitharu.kotatsu.parsers.DirectParsersAccess::class)
    suspend fun loadPageBytes(pageIndex: Int): ByteArray = withContext(Dispatchers.IO) {
        if (pageIndex !in 0 until pageCount) return@withContext ByteArray(0)

        if (zipFile != null) {
            val name = localEntries[pageIndex]
            return@withContext synchronized(zipMutex) {
                runCatching {
                    val entry = zipFile.getEntry(name) ?: return@runCatching ByteArray(0)
                    zipFile.getInputStream(entry).use { it.readBytes() }
                }.getOrDefault(ByteArray(0))
            }
        }

        val cachedFile = File(pageCacheDir, "${pageIndex.toString().padStart(4, '0')}.img")
        if (cachedFile.exists() && cachedFile.length() > 128L) {
            return@withContext runCatching { cachedFile.readBytes() }.getOrDefault(ByteArray(0))
        }

        val mutex = fetchLocks.getOrPut(pageIndex) { Mutex() }
        mutex.withLock {
            if (cachedFile.exists() && cachedFile.length() > 128L) {
                return@withLock runCatching { cachedFile.readBytes() }.getOrDefault(ByteArray(0))
            }
            val page = remotePages[pageIndex]
            val repo = mangaRepo ?: return@withLock ByteArray(0)
            val stack = networkStack ?: return@withLock ByteArray(0)
            val resolvedUrl = repo.resolvePageUrl(page).getOrThrow()
            val parserSource = repo.resolveParserSource(page.source)
            val reqBuilder = Request.Builder().url(resolvedUrl).get()
            if (parserSource != null) {
                reqBuilder.tag(org.koitharu.kotatsu.parsers.model.MangaParserSource::class.java, parserSource)
                val hdrs = repo.getParserRequestHeaders(parserSource)
                for (i in 0 until hdrs.size) {
                    reqBuilder.header(hdrs.name(i), hdrs.value(i))
                }
            }
            stack.imageHttpClient.newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful) error("Page ${pageIndex + 1} failed: HTTP ${resp.code}")
                val bytes = resp.body.bytes()
                if (bytes.size > 64) {
                    val tmp = File(pageCacheDir, "${cachedFile.name}.tmp")
                    tmp.writeBytes(bytes)
                    tmp.renameTo(cachedFile)
                }
                bytes
            }
        }
    }

    private fun isCompleteCachedImage(file: File): Boolean {
        if (!file.exists() || !file.isFile || file.length() <= 256L) return false
        return runCatching {
            RandomAccessFile(file, "r").use { raf ->
                val len = raf.length()
                if (len < 32L) return false
                val hdr = ByteArray(8)
                raf.readFully(hdr)
                val isPng = hdr[0] == 0x89.toByte() && hdr[1] == 0x50.toByte() &&
                    hdr[2] == 0x4E.toByte() && hdr[3] == 0x47.toByte() &&
                    hdr[4] == 0x0D.toByte() && hdr[5] == 0x0A.toByte() &&
                    hdr[6] == 0x1A.toByte() && hdr[7] == 0x0A.toByte()
                if (isPng) {
                    if (len < 44L) return false
                    raf.seek(len - 12L)
                    val iend = ByteArray(12)
                    raf.readFully(iend)
                    return iend[0] == 0x00.toByte() && iend[1] == 0x00.toByte() &&
                        iend[2] == 0x00.toByte() && iend[3] == 0x00.toByte() &&
                        iend[4] == 0x49.toByte() && iend[5] == 0x45.toByte() &&
                        iend[6] == 0x4E.toByte() && iend[7] == 0x44.toByte() &&
                        iend[8] == 0xAE.toByte() && iend[9] == 0x42.toByte() &&
                        iend[10] == 0x60.toByte() && iend[11] == 0x82.toByte()
                }
                true
            }
        }.getOrDefault(false)
    }

    fun peekCachedBitmap(
        pageIndex: Int,
        colorizedOverrideFile: File? = null,
        cropBorders: Boolean = false,
        maxDimension: Int = 2048
    ): Bitmap? {
        if (pageIndex !in 0 until pageCount) return null
        val effectiveMaxDim = minOf(maxDimension.coerceAtLeast(720), adaptiveDecodePlan().maxImageDecodeLongSidePx)
        // Main-thread safe signature check: avoid RandomAccessFile disk reads during Compose measure/composition
        val colorFile = colorizedOverrideFile?.takeIf { f ->
            val len = f.length()
            len > 256L && (verifiedImageFiles[f.absolutePath] == len || isCompleteCachedImage(f).also { ok ->
                if (ok) verifiedImageFiles[f.absolutePath] = len
            })
        }
        val colorTag = if (colorFile != null) "${colorFile.name}:${colorFile.lastModified()}:${colorFile.length()}" else "orig"
        val cacheKey = "${pageStableKey(pageIndex)}|color=$colorTag|crop=$cropBorders|max=$effectiveMaxDim"
        return memoryCache.get(cacheKey)?.takeIf { !it.isRecycled }
    }

    suspend fun loadPageBitmap(
        pageIndex: Int,
        colorizedOverrideFile: File? = null,
        cropBorders: Boolean = false,
        maxDimension: Int = 2048
    ): Bitmap? = withContext(Dispatchers.IO) {
        if (pageIndex !in 0 until pageCount) return@withContext null
        currentCoroutineContext().ensureActive()

        val plan = adaptiveDecodePlan()
        val effectiveMaxDim = minOf(maxDimension.coerceAtLeast(720), plan.maxImageDecodeLongSidePx)
        val preferCompact = plan.preferCompactBitmapFormat && colorizedOverrideFile == null

        val colorFile = colorizedOverrideFile?.takeIf { isCompleteCachedImage(it) }
        val colorTag = if (colorFile != null) "${colorFile.name}:${colorFile.lastModified()}:${colorFile.length()}" else "orig"
        val cacheKey = "${pageStableKey(pageIndex)}|color=$colorTag|crop=$cropBorders|max=$effectiveMaxDim"
        memoryCache.get(cacheKey)?.takeIf { !it.isRecycled }?.let { return@withContext it }

        val decoded = if (colorFile != null) {
            decodeBoundedBitmap(colorFile, effectiveMaxDim, compactRgb565 = false)
                ?: run {
                    // Corrupted or unreadable processed file -> recover cleanly from original page bytes
                    val origBytes = loadPageBytes(pageIndex)
                    if (origBytes.isEmpty()) null else decodeBoundedBitmap(origBytes, effectiveMaxDim, compactRgb565 = preferCompact)
                }
        } else {
            val bytes = loadPageBytes(pageIndex)
            if (bytes.isEmpty()) null else {
                pageHashes.putIfAbsent(pageIndex, sha256Hex(bytes))
                decodeBoundedBitmap(bytes, effectiveMaxDim, compactRgb565 = preferCompact)
            }
        } ?: return@withContext null

        currentCoroutineContext().ensureActive()
        val processed = if (cropBorders) {
            val cropped = AndroidReaderGeometry.cropAndroidBitmapBorders(decoded)
            if (cropped !== decoded && !decoded.isRecycled) decoded.recycle()
            cropped
        } else {
            decoded
        }

        AndroidReaderGeometry.recordAspectRatio(
            pageStableKey(pageIndex),
            processed.width,
            processed.height
        )
        memoryCache.put(cacheKey, processed)
        processed
    }

    suspend fun decodeRegionPatch(
        pageIndex: Int,
        srcRect: Rect,
        sampleSize: Int = 1,
        colorizedOverrideFile: File? = null
    ): Bitmap? = withContext(Dispatchers.IO) {
        runCatching {
            val useColor = colorizedOverrideFile != null && colorizedOverrideFile.exists()
            val decoder = if (useColor) {
                @Suppress("DEPRECATION")
                BitmapRegionDecoder.newInstance(colorizedOverrideFile!!.absolutePath, false)
            } else {
                val bytes = loadPageBytes(pageIndex)
                if (bytes.isEmpty()) return@withContext null
                @Suppress("DEPRECATION")
                BitmapRegionDecoder.newInstance(bytes, 0, bytes.size, false)
            } ?: return@withContext null
            try {
                val safeRect = Rect(
                    srcRect.left.coerceIn(0, decoder.width - 1),
                    srcRect.top.coerceIn(0, decoder.height - 1),
                    srcRect.right.coerceIn(1, decoder.width),
                    srcRect.bottom.coerceIn(1, decoder.height)
                )
                if (safeRect.width() <= 0 || safeRect.height() <= 0) return@withContext null
                val opts = BitmapFactory.Options().apply {
                    inSampleSize = sampleSize.coerceAtLeast(1)
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                decoder.decodeRegion(safeRect, opts)
            } finally {
                decoder.recycle()
            }
        }.getOrNull()
    }

    fun prefetchAround(centerIndex: Int, count: Int) {
        val safeCount = count.coerceIn(1, 5)
        val minKeep = (centerIndex - 1).coerceAtLeast(0)
        val maxKeep = (centerIndex + safeCount).coerceAtMost((pageCount - 1).coerceAtLeast(0))

        // Cancel stale out-of-window prefetches so rapid chapter flings don't waste bandwidth/CPU
        val iter = activePrefetchJobs.entries.iterator()
        while (iter.hasNext()) {
            val (idx, job) = iter.next()
            if (idx !in minKeep..maxKeep || !job.isActive) {
                if (idx !in minKeep..maxKeep) job.cancel()
                iter.remove()
            }
        }

        for (delta in 1..safeCount) {
            val target = centerIndex + delta
            if (target !in 0 until pageCount) continue
            if (activePrefetchJobs[target]?.isActive == true) continue
            activePrefetchJobs[target] = prefetchScope.launch {
                runCatching {
                    if (zipFile == null) {
                        loadPageBytes(target)
                    }
                    // Pre-decode immediate next page into LruCache so page turns don't stall on BitmapFactory
                    if (delta == 1) {
                        loadPageBitmap(target, colorizedOverrideFile = null, cropBorders = false, maxDimension = 2048)
                    }
                }
            }
        }
    }

    suspend fun getOriginalPixelDimensions(pageIndex: Int, colorizedOverrideFile: File? = null): Pair<Int, Int>? =
        withContext(Dispatchers.IO) {
            if (pageIndex !in 0 until pageCount) return@withContext null
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            val colorFile = colorizedOverrideFile?.takeIf { it.exists() && it.length() > 128L }
            if (colorFile != null) {
                BitmapFactory.decodeFile(colorFile.absolutePath, opts)
            } else {
                val bytes = loadPageBytes(pageIndex)
                if (bytes.isEmpty()) return@withContext null
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            }
            if (opts.outWidth > 0 && opts.outHeight > 0) opts.outWidth to opts.outHeight else null
        }

    private fun decodeBoundedBitmap(bytes: ByteArray, maxDim: Int, compactRgb565: Boolean = false): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val sample = computeSampleSize(bounds.outWidth, bounds.outHeight, maxDim)
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = if (compactRgb565) Bitmap.Config.RGB_565 else Bitmap.Config.ARGB_8888
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    }

    private fun decodeBoundedBitmap(file: File, maxDim: Int, compactRgb565: Boolean = false): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val sample = computeSampleSize(bounds.outWidth, bounds.outHeight, maxDim)
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = if (compactRgb565) Bitmap.Config.RGB_565 else Bitmap.Config.ARGB_8888
        }
        return BitmapFactory.decodeFile(file.absolutePath, opts)
    }

    private fun computeSampleSize(w: Int, h: Int, maxDim: Int): Int {
        var s = 1
        val isTallWebtoon = h > w * 2.4f
        val maxDecodeBytes = maxDim.toLong() * maxDim.toLong() * 4L
        if (isTallWebtoon) {
            // Preserve crisp horizontal width on tall Webtoon strips while capping total pixel memory
            val maxW = maxDim.coerceAtMost(1440)
            while ((w / s) > maxW || ((w / s).toLong() * (h / s).toLong() * 4L) > maxDecodeBytes) {
                s *= 2
            }
        } else {
            while (maxOf(w / s, h / s) > maxDim) s *= 2
        }
        return s.coerceAtLeast(1)
    }

    override fun close() {
        prefetchScope.cancel()
        activePrefetchJobs.clear()
        memoryCache.evictAll()
        synchronized(zipMutex) {
            runCatching { zipFile?.close() }
        }
    }

    companion object {
        suspend fun open(
            context: Context,
            chapter: AndroidChapterEntity,
            networkStack: AndroidNetworkStack,
            mangaRepo: AndroidMangaRepository
        ): Result<ReaderPageSource> = withContext(Dispatchers.IO) {
            runCatching {
                val localFile = chapter.cbzPath.takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.exists() }
                if (localFile != null && localFile.isFile) {
                    val zip = ZipFile(localFile)
                    val entries = zip.entries().asSequence()
                        .filter { !it.isDirectory && CompanionCbzArchive.isImageEntryName(it.name) }
                        .map { it.name }
                        .sortedBy { CompanionCbzArchive.naturalSortKey(it) }
                        .toList()
                    require(entries.isNotEmpty()) { "No readable images inside ${localFile.name}" }
                    return@runCatching ReaderPageSource(
                        context = context.applicationContext,
                        chapter = chapter,
                        zipFile = zip,
                        localEntries = entries,
                        remotePages = emptyList(),
                        networkStack = null,
                        mangaRepo = null
                    )
                }

                if (chapter.url.isNotBlank() && chapter.sourceName != "LOCAL_CBZ") {
                    val pages = mangaRepo.getChapterPages(chapter).getOrThrow()
                    require(pages.isNotEmpty()) { "No pages returned by ${chapter.sourceName}" }
                    return@runCatching ReaderPageSource(
                        context = context.applicationContext,
                        chapter = chapter,
                        zipFile = null,
                        localEntries = emptyList(),
                        remotePages = pages,
                        networkStack = networkStack,
                        mangaRepo = mangaRepo
                    )
                }

                error("Chapter '${chapter.title}' has neither an offline CBZ archive nor an online source URL.")
            }.recoverCatching { err ->
                if (err is CancellationException) throw err
                throw err
            }
        }
    }
}
