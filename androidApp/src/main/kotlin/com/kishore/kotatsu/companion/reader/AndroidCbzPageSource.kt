package com.kishore.kotatsu.companion.reader

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import com.kishore.kotatsu.companion.core.CompanionCbzArchive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File
import java.util.zip.ZipFile
import kotlin.math.max

class AndroidCbzPageSource(
    private val cbzFile: File
) : Closeable {
    private val zipFile = ZipFile(cbzFile)

    val entryNames: List<String> = zipFile.entries().asSequence()
        .filter { !it.isDirectory && CompanionCbzArchive.isImageEntryName(it.name) }
        .sortedWith(compareBy({ CompanionCbzArchive.naturalSortKey(it.name) }, { it.name }))
        .map { it.name }
        .toList()

    val pageCount: Int get() = entryNames.size

    private val bitmapCache = object : LruCache<String, Bitmap>(
        ((Runtime.getRuntime().maxMemory() / 1024L) / 6L).toInt().coerceIn(8192, 65536)
    ) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
    }

    suspend fun loadPageBytes(pageIndex: Int): ByteArray = withContext(Dispatchers.IO) {
        val name = entryNames.getOrNull(pageIndex) ?: return@withContext ByteArray(0)
        synchronized(zipFile) {
            val entry = zipFile.getEntry(name) ?: return@withContext ByteArray(0)
            zipFile.getInputStream(entry).use { it.readBytes() }
        }
    }

    suspend fun loadPageBitmap(
        pageIndex: Int,
        colorizedOverrideFile: File? = null,
        maxDimensionPx: Int = 2400
    ): Bitmap? = withContext(Dispatchers.IO) {
        val cacheKey = if (colorizedOverrideFile != null && colorizedOverrideFile.exists()) {
            "color:$pageIndex:${colorizedOverrideFile.absolutePath}:${colorizedOverrideFile.lastModified()}"
        } else {
            "orig:$pageIndex"
        }
        bitmapCache.get(cacheKey)?.takeIf { !it.isRecycled }?.let { return@withContext it }

        val bmp = if (colorizedOverrideFile != null && colorizedOverrideFile.exists()) {
            decodeFileBounded(colorizedOverrideFile, maxDimensionPx)
        } else {
            val bytes = loadPageBytes(pageIndex)
            if (bytes.isEmpty()) null else decodeBytesBounded(bytes, maxDimensionPx)
        }
        if (bmp != null) {
            bitmapCache.put(cacheKey, bmp)
        }
        bmp
    }

    private fun decodeBytesBounded(bytes: ByteArray, maxDim: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (max(bounds.outWidth / sample, bounds.outHeight / sample) > maxDim) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    }

    private fun decodeFileBounded(file: File, maxDim: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (max(bounds.outWidth / sample, bounds.outHeight / sample) > maxDim) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return BitmapFactory.decodeFile(file.absolutePath, opts)
    }

    override fun close() {
        bitmapCache.evictAll()
        runCatching { zipFile.close() }
    }
}
