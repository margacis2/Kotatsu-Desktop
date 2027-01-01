package com.margacis2.kotatsu

import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.IRect
import org.jetbrains.skia.ImageInfo
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

data class SpreadSlot(
    val indices: List<Int>,
    val isWideSolo: Boolean
)

/**
 * Pure geometric helpers for Double-Page Spread pairing, wide-page splitting,
 * scanner border cropping, smart edge background detection, and Webtoon aspect-ratio caching.
 */
object ReaderGeometry {

    const val WIDE_PAGE_ASPECT_THRESHOLD = 1.15f

    /**
     * Global LRU aspect-ratio cache keyed by page ID or URL so Webtoon `LazyColumn`
     * placeholders retain exact height when scrolling back or jumping mid-chapter.
     */
    private val aspectCache = ConcurrentHashMap<String, Float>()

    fun recordAspectRatio(key: String, width: Int, height: Int) {
        if (key.isBlank() || width <= 0 || height <= 0) return
        val ratio = (width.toFloat() / height.toFloat()).coerceIn(0.08f, 8.0f)
        if (aspectCache.size > 4000) {
            aspectCache.clear()
        }
        aspectCache[key] = ratio
    }

    fun getCachedAspectRatio(key: String): Float? = aspectCache[key]

    fun buildDoublePageSlots(
        totalPages: Int,
        widePageIndices: Set<Int>,
        shiftCoverOffset: Boolean
    ): List<SpreadSlot> {
        if (totalPages <= 0) return emptyList()
        val slots = ArrayList<SpreadSlot>((totalPages + 1) / 2 + 1)
        var i = 0
        while (i < totalPages) {
            val isCoverSolo = shiftCoverOffset && i == 0
            val isCurrentWide = i in widePageIndices
            if (isCoverSolo || isCurrentWide) {
                slots.add(SpreadSlot(indices = listOf(i), isWideSolo = isCurrentWide))
                i += 1
            } else {
                val next = i + 1
                if (next < totalPages && next !in widePageIndices) {
                    slots.add(SpreadSlot(indices = listOf(i, next), isWideSolo = false))
                    i += 2
                } else {
                    slots.add(SpreadSlot(indices = listOf(i), isWideSolo = false))
                    i += 1
                }
            }
        }
        return slots
    }

    fun findSpreadSlotIndex(slots: List<SpreadSlot>, pageIndex: Int): Int {
        if (slots.isEmpty()) return 0
        val idx = slots.indexOfFirst { pageIndex in it.indices }
        return if (idx >= 0) idx else 0
    }

    fun nextDoublePageIndex(
        currentPageIndex: Int,
        totalPages: Int,
        widePageIndices: Set<Int>,
        shiftCoverOffset: Boolean
    ): Int? {
        val slots = buildDoublePageSlots(totalPages, widePageIndices, shiftCoverOffset)
        val slotIdx = findSpreadSlotIndex(slots, currentPageIndex)
        return slots.getOrNull(slotIdx + 1)?.indices?.firstOrNull()
    }

    fun prevDoublePageIndex(
        currentPageIndex: Int,
        totalPages: Int,
        widePageIndices: Set<Int>,
        shiftCoverOffset: Boolean
    ): Int? {
        val slots = buildDoublePageSlots(totalPages, widePageIndices, shiftCoverOffset)
        val slotIdx = findSpreadSlotIndex(slots, currentPageIndex)
        return slots.getOrNull(slotIdx - 1)?.indices?.firstOrNull()
    }

    fun computeSafeBorderCropRect(
        argbPixels: IntArray,
        width: Int,
        height: Int
    ): IntArray? {
        if (width < 80 || height < 80 || argbPixels.size < width * height) return null

        // Determine dominant corner margin tone (white vs black scanner border)
        val corners = intArrayOf(
            argbPixels[0],
            argbPixels[width - 1],
            argbPixels[(height - 1) * width],
            argbPixels[height * width - 1]
        )
        var lightCount = 0
        var darkCount = 0
        for (px in corners) {
            val luma = pixelLuma(px)
            if (luma >= 236) lightCount++
            else if (luma <= 22) darkCount++
        }
        if (lightCount < 2 && darkCount < 2) return null
        val isLightBorder = lightCount >= darkCount

        fun isBorderPixel(px: Int): Boolean {
            val r = (px ushr 16) and 0xFF
            val g = (px ushr 8) and 0xFF
            val b = px and 0xFF
            val chroma = maxOf(abs(r - g), abs(g - b), abs(r - b))
            if (chroma > 22) return false
            val luma = (r * 77 + g * 150 + b * 29) ushr 8
            return if (isLightBorder) luma >= 236 else luma <= 22
        }

        val maxTop = (height * 0.18f).toInt()
        val maxBottom = (height * 0.18f).toInt()
        val maxLeft = (width * 0.22f).toInt()
        val maxRight = (width * 0.22f).toInt()
        val rowSampleStep = (width / 120).coerceAtLeast(1)
        val colSampleStep = (height / 120).coerceAtLeast(1)

        fun isBorderRow(y: Int): Boolean {
            var checked = 0
            var matching = 0
            var x = 0
            val offset = y * width
            while (x < width) {
                checked++
                if (isBorderPixel(argbPixels[offset + x])) matching++
                x += rowSampleStep
            }
            return checked > 0 && matching.toFloat() / checked.toFloat() >= 0.985f
        }

        fun isBorderCol(x: Int): Boolean {
            var checked = 0
            var matching = 0
            var y = 0
            while (y < height) {
                checked++
                if (isBorderPixel(argbPixels[y * width + x])) matching++
                y += colSampleStep
            }
            return checked > 0 && matching.toFloat() / checked.toFloat() >= 0.985f
        }

        var top = 0
        while (top < maxTop && isBorderRow(top)) top++
        var bottom = 0
        while (bottom < maxBottom && isBorderRow(height - 1 - bottom)) bottom++
        var left = 0
        while (left < maxLeft && isBorderCol(left)) left++
        var right = 0
        while (right < maxRight && isBorderCol(width - 1 - right)) right++

        // Leave a small 2px cushion so outer panel borders aren't shaved awkwardly
        top = (top - 2).coerceAtLeast(0)
        bottom = (bottom - 2).coerceAtLeast(0)
        left = (left - 2).coerceAtLeast(0)
        right = (right - 2).coerceAtLeast(0)

        val cropW = width - left - right
        val cropH = height - top - bottom
        if (cropW < (width * 0.58f).toInt() || cropH < (height * 0.58f).toInt()) return null
        val savedW = left + right
        val savedH = top + bottom
        if (savedW < 12 && savedH < 12) return null
        if (savedW < (width * 0.015f).toInt() && savedH < (height * 0.015f).toInt()) return null

        return intArrayOf(left, top, cropW, cropH)
    }

    /**
     * Samples the outer perimeter of an image to choose a harmonious Komikku-style
     * adaptive letterbox background color.
     */
    fun sampleSmartBackgroundArgb(argbPixels: IntArray, width: Int, height: Int): Int {
        if (width <= 2 || height <= 2 || argbPixels.size < width * height) return 0xFF0E0E0E.toInt()
        val bucketCounts = HashMap<Int, Int>(64)
        val bucketSumR = HashMap<Int, Long>(64)
        val bucketSumG = HashMap<Int, Long>(64)
        val bucketSumB = HashMap<Int, Long>(64)

        fun accumulate(px: Int, weight: Int) {
            val r = (px ushr 16) and 0xFF
            val g = (px ushr 8) and 0xFF
            val b = px and 0xFF
            val key = ((r shr 4) shl 8) or ((g shr 4) shl 4) or (b shr 4)
            bucketCounts[key] = (bucketCounts[key] ?: 0) + weight
            bucketSumR[key] = (bucketSumR[key] ?: 0L) + (r.toLong() * weight)
            bucketSumG[key] = (bucketSumG[key] ?: 0L) + (g.toLong() * weight)
            bucketSumB[key] = (bucketSumB[key] ?: 0L) + (b.toLong() * weight)
        }

        val yStep = (height / 64).coerceAtLeast(1)
        val xStep = (width / 64).coerceAtLeast(1)
        val edgeDepthX = minOf(10, width / 12).coerceAtLeast(1)
        val edgeDepthY = minOf(8, height / 12).coerceAtLeast(1)

        var y = 0
        while (y < height) {
            val rowOff = y * width
            for (dx in 0 until edgeDepthX step maxOf(1, edgeDepthX / 3)) {
                accumulate(argbPixels[rowOff + dx], 2)
                accumulate(argbPixels[rowOff + (width - 1 - dx)], 2)
            }
            y += yStep
        }
        var x = 0
        while (x < width) {
            for (dy in 0 until edgeDepthY step maxOf(1, edgeDepthY / 3)) {
                accumulate(argbPixels[dy * width + x], 1)
                accumulate(argbPixels[(height - 1 - dy) * width + x], 1)
            }
            x += xStep
        }

        val bestKey = bucketCounts.maxByOrNull { it.value }?.key ?: return 0xFF0E0E0E.toInt()
        val totalW = bucketCounts[bestKey]!!.coerceAtLeast(1)
        val avgR = (bucketSumR[bestKey]!! / totalW).toInt().coerceIn(0, 255)
        val avgG = (bucketSumG[bestKey]!! / totalW).toInt().coerceIn(0, 255)
        val avgB = (bucketSumB[bestKey]!! / totalW).toInt().coerceIn(0, 255)
        return (0xFF shl 24) or (avgR shl 16) or (avgG shl 8) or avgB
    }

    fun readSkiaArgbPixels(bitmap: Bitmap): IntArray? {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return null
        val info = ImageInfo(w, h, ColorType.BGRA_8888, ColorAlphaType.UNPREMUL)
        val bytes = bitmap.readPixels(info, w * 4, 0, 0) ?: return null
        val out = IntArray(w * h)
        var i = 0
        var bi = 0
        while (i < out.size && bi + 3 < bytes.size) {
            val b = bytes[bi].toInt() and 0xFF
            val g = bytes[bi + 1].toInt() and 0xFF
            val r = bytes[bi + 2].toInt() and 0xFF
            val a = bytes[bi + 3].toInt() and 0xFF
            out[i] = (a shl 24) or (r shl 16) or (g shl 8) or b
            i++
            bi += 4
        }
        return out
    }

    fun cropSkiaBitmapBorders(src: Bitmap): Bitmap? {
        val argb = readSkiaArgbPixels(src) ?: return null
        val rect = computeSafeBorderCropRect(argb, src.width, src.height) ?: return null
        val sub = Bitmap()
        return if (src.extractSubset(sub, IRect.makeXYWH(rect[0], rect[1], rect[2], rect[3]))) {
            sub.setImmutable()
            sub
        } else null
    }

    fun extractSplitHalf(src: Bitmap, showRightHalf: Boolean): Bitmap? {
        if (src.width < 16 || src.height <= 0) return null
        val mid = src.width / 2
        val left = if (showRightHalf) mid else 0
        val w = if (showRightHalf) (src.width - mid) else mid
        if (w <= 0) return null
        val sub = Bitmap()
        return if (src.extractSubset(sub, IRect.makeXYWH(left, 0, w, src.height))) {
            sub.setImmutable()
            sub
        } else null
    }

    data class TileSlice(
        val col: Int,
        val row: Int,
        val rect: IRect,
        val bitmap: Bitmap
    )

    data class TiledBitmapGrid(
        val totalWidth: Int,
        val totalHeight: Int,
        val cols: Int,
        val rows: Int,
        val tiles: List<TileSlice>
    )

    /**
     * Slices oversized manga spreads / ultra-HD scans into `<= maxTileSize` GPU-friendly Skia subsets
     * so deep zoom and 4K rendering avoid single huge texture uploads.
     */
    fun build2DTileGrid(src: Bitmap, maxTileSize: Int = 1024): TiledBitmapGrid? {
        val w = src.width
        val h = src.height
        if (w <= maxTileSize && h <= maxTileSize) return null
        val tileStep = maxTileSize.coerceAtLeast(256)
        val cols = (w + tileStep - 1) / tileStep
        val rows = (h + tileStep - 1) / tileStep
        val slices = ArrayList<TileSlice>(cols * rows)
        for (r in 0 until rows) {
            val y = r * tileStep
            val th = minOf(tileStep, h - y)
            for (c in 0 until cols) {
                val x = c * tileStep
                val tw = minOf(tileStep, w - x)
                val sub = Bitmap()
                val rect = IRect.makeXYWH(x, y, tw, th)
                if (!src.extractSubset(sub, rect)) return null
                sub.setImmutable()
                slices.add(TileSlice(c, r, rect, sub))
            }
        }
        return TiledBitmapGrid(w, h, cols, rows, slices)
    }

    /**
     * Extracts a square source patch centered on normalized coordinates `(normX, normY)`
     * for the YACReader-style Magnifying Glass hover loupe.
     */
    fun extractMagnifierPatch(
        src: Bitmap,
        normX: Float,
        normY: Float,
        displayWidthPx: Float,
        displayHeightPx: Float,
        loupeDiameterPx: Float,
        zoomFactor: Float
    ): Bitmap? {
        if (src.width < 16 || src.height < 16 || displayWidthPx <= 0f || displayHeightPx <= 0f) return null
        val safeZoom = zoomFactor.coerceIn(1.5f, 6.0f)
        val srcSpanX = (loupeDiameterPx / displayWidthPx) * (src.width.toFloat() / safeZoom)
        val srcSpanY = (loupeDiameterPx / displayHeightPx) * (src.height.toFloat() / safeZoom)
        val patchW = srcSpanX.toInt().coerceIn(24, src.width)
        val patchH = srcSpanY.toInt().coerceIn(24, src.height)
        val centerPxX = (normX.coerceIn(0f, 1f) * src.width).toInt()
        val centerPxY = (normY.coerceIn(0f, 1f) * src.height).toInt()
        val left = (centerPxX - patchW / 2).coerceIn(0, (src.width - patchW).coerceAtLeast(0))
        val top = (centerPxY - patchH / 2).coerceIn(0, (src.height - patchH).coerceAtLeast(0))
        val sub = Bitmap()
        return if (src.extractSubset(sub, IRect.makeXYWH(left, top, patchW, patchH))) {
            sub.setImmutable()
            sub
        } else null
    }

    private fun pixelLuma(px: Int): Int {
        val r = (px ushr 16) and 0xFF
        val g = (px ushr 8) and 0xFF
        val b = px and 0xFF
        return (r * 77 + g * 150 + b * 29) ushr 8
    }
}
