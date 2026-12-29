package com.margacis2.kotatsu.android.core.reader

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ReaderGeometryUnitTest {

    @Test
    fun doublePageSlotsRespectCoverOffsetAndWideSpreads() {
        val slots = AndroidReaderGeometry.buildDoublePageSlots(
            totalPages = 6,
            widePageIndices = setOf(3),
            shiftCoverOffset = true
        )
        // [0] cover solo, [1,2] spread, [3] wide solo, [4,5] spread
        assertEquals(4, slots.size)
        assertEquals(listOf(0), slots[0].indices)
        assertEquals(listOf(1, 2), slots[1].indices)
        assertEquals(listOf(3), slots[2].indices)
        assertTrue(slots[2].isWideSolo)
        assertEquals(listOf(4, 5), slots[3].indices)

        assertEquals(1, AndroidReaderGeometry.nextDoublePageIndex(0, 6, setOf(3), true))
        assertEquals(3, AndroidReaderGeometry.nextDoublePageIndex(1, 6, setOf(3), true))
        assertEquals(1, AndroidReaderGeometry.prevDoublePageIndex(3, 6, setOf(3), true))
    }

    @Test
    fun borderCropDetectsUniformWhiteScannerMargins() {
        val w = 200; val h = 300
        val pixels = IntArray(w * h) { 0xFFFFFFFF.toInt() }
        // Draw dark artwork in inner box [24..176, 30..270]
        for (y in 30 until 270) {
            for (x in 24 until 176) {
                pixels[y * w + x] = 0xFF334455.toInt()
            }
        }
        val crop = AndroidReaderGeometry.computeSafeBorderCropRect(pixels, w, h)
        assertNotNull(crop)
        assertTrue(crop[0] in 20..24)
        assertTrue(crop[1] in 26..30)
        assertTrue(crop[2] < w && crop[3] < h)
    }

    @Test
    fun borderCropReturnsNullWhenArtworkReachesEdges() {
        val w = 120; val h = 120
        val pixels = IntArray(w * h) { 0xFF406080.toInt() }
        assertNull(AndroidReaderGeometry.computeSafeBorderCropRect(pixels, w, h))
    }

    @Test
    fun smartBackgroundSamplingFollowsPerimeterTone() {
        val w = 100; val h = 100
        val pixels = IntArray(w * h) { 0xFF182230.toInt() }
        val sampled = AndroidReaderGeometry.sampleSmartBackgroundArgb(pixels, w, h)
        val r = (sampled ushr 16) and 0xFF
        val g = (sampled ushr 8) and 0xFF
        val b = sampled and 0xFF
        assertTrue(r in 0x15..0x1B && g in 0x1F..0x25 && b in 0x2D..0x33)
    }

    @Test
    fun zoomLockClampPanAndOriginalScaleBoundsWork() {
        assertEquals(0.45f, AndroidReaderGeometry.clampZoom(0.1f))
        assertEquals(0.65f, AndroidReaderGeometry.clampZoom(0.65f))
        assertEquals(5.0f, AndroidReaderGeometry.clampZoom(9.0f))

        // Below or at 1.0x, pan resets cleanly to centered (0, 0)
        assertEquals(0f to 0f, AndroidReaderGeometry.clampPan(240f, -150f, 1080f, 1920f, 0.7f))

        // At 2.0x on 1080x1920 viewport, maxX = 540, maxY = 960
        val (px, py) = AndroidReaderGeometry.clampPan(900f, -1200f, 1080f, 1920f, 2.0f)
        assertEquals(540f, px)
        assertEquals(-960f, py)

        // Original 2160x3840 image inside 1080x1920 Fit-Screen viewport has relative scale 2.0x
        val origScale = AndroidReaderGeometry.computeOriginalRelativeScale(2160, 3840, 1080f, 1920f)
        assertEquals(2.0f, origScale, 0.01f)
    }
}
