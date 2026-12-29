package com.margacis2.kotatsu.android.core.ai

import kotlin.math.roundToInt

/**
 * Lightweight halftone/screentone decreening filter that softens periodic dot patterns
 * before colorization while preserving dark ink strokes and crisp panel boundaries.
 */
object AndroidHalftoneDescreener {

    fun descreenPreservingInk(argbPixels: IntArray, width: Int, height: Int): IntArray {
        if (width < 4 || height < 4 || argbPixels.size < width * height) return argbPixels
        val out = argbPixels.copyOf()
        for (y in 1 until height - 1) {
            val rowOff = y * width
            for (x in 1 until width - 1) {
                val center = argbPixels[rowOff + x]
                val r = (center ushr 16) and 0xFF
                val g = (center ushr 8) and 0xFF
                val b = center and 0xFF
                val luma = (r * 77 + g * 150 + b * 29) ushr 8
                // Preserve crisp dark line art (< 72) and clean white speech-bubble interior (> 242)
                if (luma <= 72 || luma >= 242) continue

                var sumR = 0
                var sumG = 0
                var sumB = 0
                var weightTotal = 0
                for (dy in -1..1) {
                    val wy = if (dy == 0) 2 else 1
                    val nRow = (y + dy) * width
                    for (dx in -1..1) {
                        val w = wy * (if (dx == 0) 2 else 1)
                        val px = argbPixels[nRow + x + dx]
                        sumR += ((px ushr 16) and 0xFF) * w
                        sumG += ((px ushr 8) and 0xFF) * w
                        sumB += (px and 0xFF) * w
                        weightTotal += w
                    }
                }
                val sr = (sumR.toFloat() / weightTotal).roundToInt().coerceIn(0, 255)
                val sg = (sumG.toFloat() / weightTotal).roundToInt().coerceIn(0, 255)
                val sb = (sumB.toFloat() / weightTotal).roundToInt().coerceIn(0, 255)
                out[rowOff + x] = (0xFF shl 24) or (sr shl 16) or (sg shl 8) or sb
            }
        }
        return out
    }
}
