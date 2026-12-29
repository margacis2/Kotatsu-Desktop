package com.margacis2.kotatsu.android.core.ai

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class PanelAndDescreenUnitTest {

    @Test
    fun nmsDropsLowerScoreOverlappingBoxes() {
        val boxes = listOf(
            NormalizedPanelRect(0.10f, 0.10f, 0.50f, 0.50f, score = 0.92f),
            NormalizedPanelRect(0.12f, 0.12f, 0.51f, 0.49f, score = 0.70f),
            NormalizedPanelRect(0.55f, 0.10f, 0.95f, 0.50f, score = 0.88f)
        )
        val kept = AndroidPanelDetector.applyNms(boxes, iouThreshold = 0.45f)
        assertEquals(2, kept.size)
        assertEquals(0.92f, kept[0].score)
        assertEquals(0.88f, kept[1].score)
    }

    @Test
    fun suppressContainedDropsOuterGroupWrappingInnerPanels() {
        val childA = NormalizedPanelRect(0.05f, 0.05f, 0.45f, 0.45f, 0.9f)
        val childB = NormalizedPanelRect(0.50f, 0.05f, 0.95f, 0.45f, 0.9f)
        val outerGroup = NormalizedPanelRect(0.02f, 0.02f, 0.97f, 0.48f, 0.85f)
        val isolated = NormalizedPanelRect(0.05f, 0.55f, 0.95f, 0.95f, 0.95f)

        val result = AndroidPanelDetector.suppressContained(listOf(childA, childB, outerGroup, isolated))
        assertEquals(3, result.size)
    }

    @Test
    fun xyCutSortsRtlAndLtrReadingOrderAccurately() {
        val topRight = NormalizedPanelRect(0.55f, 0.05f, 0.95f, 0.45f, 0.9f)
        val topLeft = NormalizedPanelRect(0.05f, 0.05f, 0.45f, 0.45f, 0.9f)
        val bottom = NormalizedPanelRect(0.05f, 0.55f, 0.95f, 0.95f, 0.9f)

        val rtlOrder = AndroidPanelDetector.sortPanelsInReadingOrder(listOf(topLeft, bottom, topRight), isRightToLeft = true)
        assertEquals(listOf(topRight, topLeft, bottom), rtlOrder)

        val ltrOrder = AndroidPanelDetector.sortPanelsInReadingOrder(listOf(topRight, bottom, topLeft), isRightToLeft = false)
        assertEquals(listOf(topLeft, topRight, bottom), ltrOrder)
    }

    @Test
    fun halftoneDescreenerPreservesDarkInkAndCleanWhite() {
        val w = 6; val h = 6
        val pixels = IntArray(w * h) { 0xFFFFFFFF.toInt() }
        // Solid dark ink stroke pixel in center (luma = 0)
        pixels[2 * w + 2] = 0xFF000000.toInt()
        // Mid-gray halftone dot surrounded by white should smooth slightly toward white
        pixels[2 * w + 3] = 0xFF909090.toInt()

        val filtered = AndroidHalftoneDescreener.descreenPreservingInk(pixels, w, h)
        assertEquals(0xFF000000.toInt(), filtered[2 * w + 2])
        assertEquals(0xFFFFFFFF.toInt(), filtered[1 * w + 1])
        assertNotEquals(pixels[2 * w + 3], filtered[2 * w + 3])
    }
}
