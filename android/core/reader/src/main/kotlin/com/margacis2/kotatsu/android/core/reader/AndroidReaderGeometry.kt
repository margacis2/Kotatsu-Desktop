package com.margacis2.kotatsu.android.core.reader

import android.graphics.Bitmap
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

data class SpreadSlot(
    val indices: List<Int>,
    val isWideSolo: Boolean
)

/**
 * Pure Android geometry helpers for Two-Page Spread pairing (cover offset + wide spread soloing),
 * automatic scanner margin cropping, smart edge background detection, and aspect-ratio caching.
 */
object AndroidReaderGeometry {

    const val WIDE_PAGE_ASPECT_THRESHOLD = 1.15f

    private val aspectCache = ConcurrentHashMap<String, Float>()

    fun recordAspectRatio(key: String, width: Int, height: Int) {
        if (key.isBlank() || width <= 0 || height <= 0) return
        val ratio = (width.toFloat() / height.toFloat()).coerceIn(0.08f, 8.0f)
        if (aspectCache.size > 4000) aspectCache.clear()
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

    /**
     * Clamps zoom between [minScale] (supports shrinking Webtoon/pages small down to 0.45x) and [maxScale].
     */
    fun clampZoom(scale: Float, minScale: Float = 0.45f, maxScale: Float = 5.0f): Float =
        scale.coerceIn(minScale, maxScale)

    /**
     * Computes maximum pan offset in pixels so zoomed/original-size pages stay reachable without disappearing off-screen.
     */
    fun computePanBounds(
        viewportW: Float,
        viewportH: Float,
        contentScale: Float,
        contentW: Float = viewportW,
        contentH: Float = viewportH
    ): Pair<Float, Float> {
        val scaledW = contentW * contentScale
        val scaledH = contentH * contentScale
        val maxX = ((scaledW - viewportW) * 0.5f).coerceAtLeast(0f)
        val maxY = ((scaledH - viewportH) * 0.5f).coerceAtLeast(0f)
        return maxX to maxY
    }

    fun clampPan(
        offsetX: Float,
        offsetY: Float,
        viewportW: Float,
        viewportH: Float,
        zoom: Float
    ): Pair<Float, Float> {
        if (zoom <= 1.02f) return 0f to 0f
        val (maxX, maxY) = computePanBounds(viewportW, viewportH, zoom)
        return offsetX.coerceIn(-maxX, maxX) to offsetY.coerceIn(-maxY, maxY)
    }

    /**
     * Computes scale factor needed to render an image at its exact unscaled pixel dimensions ("Original")
     * relative to a FIT_SCREEN box.
     */
    fun computeOriginalRelativeScale(
        imagePixelW: Int,
        imagePixelH: Int,
        viewportW: Float,
        viewportH: Float
    ): Float {
        if (imagePixelW <= 0 || imagePixelH <= 0 || viewportW <= 1f || viewportH <= 1f) return 1f
        val fitScale = minOf(viewportW / imagePixelW.toFloat(), viewportH / imagePixelH.toFloat())
        if (fitScale <= 0f) return 1f
        return (1f / fitScale).coerceIn(0.45f, 5.0f)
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
            if (luma >= 236) lightCount++ else if (luma <= 22) darkCount++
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

    fun cropAndroidBitmapBorders(src: Bitmap): Bitmap {
        if (src.width < 80 || src.height < 80) return src
        val pixels = IntArray(src.width * src.height)
        src.getPixels(pixels, 0, src.width, 0, 0, src.width, src.height)
        val rect = computeSafeBorderCropRect(pixels, src.width, src.height) ?: return src
        return Bitmap.createBitmap(src, rect[0], rect[1], rect[2], rect[3])
    }

    fun detectSmartBackgroundFromBitmap(src: Bitmap): Int {
        val pixels = IntArray(src.width * src.height)
        src.getPixels(pixels, 0, src.width, 0, 0, src.width, src.height)
        return sampleSmartBackgroundArgb(pixels, src.width, src.height)
    }

    private fun pixelLuma(px: Int): Int {
        val r = (px ushr 16) and 0xFF
        val g = (px ushr 8) and 0xFF
        val b = px and 0xFF
        return (r * 77 + g * 150 + b * 29) ushr 8
    }
}
