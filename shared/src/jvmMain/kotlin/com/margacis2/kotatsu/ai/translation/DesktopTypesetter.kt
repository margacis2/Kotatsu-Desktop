package com.margacis2.kotatsu.ai.translation

import java.awt.BasicStroke
import java.awt.Color
import java.awt.Font
import java.awt.RenderingHints
import java.awt.Shape
import java.awt.font.FontRenderContext
import java.awt.font.TextLayout
import java.awt.geom.AffineTransform
import java.awt.image.BufferedImage
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Pure Java2D (`BufferedImage` / `Graphics2D`) manga typesetter.
 * Renders crisp anti-aliased English dialogue inside speech bubbles or over artwork
 * with adaptive word wrapping and a high-contrast halo so letters remain legible
 * even when composited onto AI-colorized pages.
 */
object DesktopTypesetter {

    fun renderTranslatedPage(
        baseImage: BufferedImage,
        regions: List<DesktopTranslatedRegion>,
        inpaintingApplied: Boolean
    ): BufferedImage {
        val w = baseImage.width
        val h = baseImage.height
        val out = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
        val g = out.createGraphics()
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
            g.drawImage(baseImage, 0, 0, null)

            val frc = g.fontRenderContext
            for (reg in regions) {
                val text = reg.translatedText.trim()
                if (text.isEmpty()) continue
                val box = reg.bubbleBox
                val x = (box.left * w).roundToInt().coerceIn(0, w - 1)
                val y = (box.top * h).roundToInt().coerceIn(0, h - 1)
                val bw = ((box.right - box.left) * w).roundToInt().coerceAtLeast(24).coerceAtMost(w - x)
                val bh = ((box.bottom - box.top) * h).roundToInt().coerceAtLeast(20).coerceAtMost(h - y)

                // If LaMa wasn't applied and it's a speech bubble, softly clear interior with sampled bright paper color
                if (!inpaintingApplied && reg.isBubble && bw > 28 && bh > 22) {
                    val fillCol = sampleBubbleBackground(baseImage, x, y, bw, bh)
                    val pad = (minOf(bw, bh) * 0.12f).roundToInt().coerceIn(3, 12)
                    val rx = (x + pad).coerceAtMost(w - 1)
                    val ry = (y + pad).coerceAtMost(h - 1)
                    val rw = (bw - pad * 2).coerceAtLeast(8)
                    val rh = (bh - pad * 2).coerceAtLeast(8)
                    g.color = Color(fillCol.red, fillCol.green, fillCol.blue, 240)
                    g.fillRoundRect(rx, ry, rw, rh, (minOf(rw, rh) * 0.45f).roundToInt(), (minOf(rw, rh) * 0.45f).roundToInt())
                }

                val insetX = (bw * if (reg.isBubble) 0.12f else 0.04f).roundToInt()
                val insetY = (bh * if (reg.isBubble) 0.10f else 0.04f).roundToInt()
                val maxTextW = (bw - insetX * 2).coerceAtLeast(20)
                val maxTextH = (bh - insetY * 2).coerceAtLeast(16)

                val (font, lines, lineHeight) = fitTextInBox(text, maxTextW, maxTextH, g.fontRenderContext)
                g.font = font
                val totalH = lines.size * lineHeight
                var curY = y + insetY + ((maxTextH - totalH) * 0.5f) + g.fontMetrics.ascent

                val isLightBg = isRegionBright(baseImage, x, y, bw, bh) || (!inpaintingApplied && reg.isBubble)
                val fill = if (isLightBg) Color(20, 22, 26) else Color(252, 252, 255)
                val halo = if (isLightBg) Color(255, 255, 255, 225) else Color(10, 12, 16, 235)
                val strokeW = max(1.8f, font.size2D * 0.18f)

                for (line in lines) {
                    if (line.isBlank()) {
                        curY += lineHeight
                        continue
                    }
                    val layout = TextLayout(line, font, frc)
                    val lw = layout.advance
                    val drawX = x + insetX + ((maxTextW - lw) * 0.5f)
                    val shape: Shape = layout.getOutline(AffineTransform.getTranslateInstance(drawX.toDouble(), curY.toDouble()))
                    g.color = halo
                    g.stroke = BasicStroke(strokeW, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
                    g.draw(shape)
                    g.color = fill
                    g.fill(shape)
                    curY += lineHeight
                }
            }
        } finally {
            g.dispose()
        }
        return out
    }

    private data class FittedText(val font: Font, val lines: List<String>, val lineHeight: Float)

    private fun fitTextInBox(text: String, maxW: Int, maxH: Int, frc: FontRenderContext): FittedText {
        val maxFont = (minOf(maxW, maxH) * 0.34f).roundToInt().coerceIn(11, 34)
        var size = maxFont
        while (size >= 9) {
            val font = Font("SansSerif", Font.BOLD, size)
            val lines = wrapText(text, font, maxW.toFloat(), frc)
            val lh = size * 1.18f
            val totalH = lines.size * lh
            val maxLineW = lines.maxOfOrNull { l -> if (l.isBlank()) 0f else TextLayout(l, font, frc).advance } ?: 0f
            if (totalH <= maxH * 1.04f && maxLineW <= maxW * 1.03f) {
                return FittedText(font, lines, lh)
            }
            size -= 1
        }
        val fallbackFont = Font("SansSerif", Font.BOLD, 9)
        return FittedText(fallbackFont, wrapText(text, fallbackFont, maxW.toFloat(), frc), 10.6f)
    }

    internal fun wrapText(text: String, font: Font, maxWidth: Float, frc: FontRenderContext): List<String> {
        val words = text.split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.isEmpty()) return emptyList()
        val lines = mutableListOf<String>()
        var current = StringBuilder()
        for (word in words) {
            val cand = if (current.isEmpty()) word else "$current $word"
            val w = TextLayout(cand, font, frc).advance
            if (w <= maxWidth || current.isEmpty()) {
                current = StringBuilder(cand)
            } else {
                lines.add(current.toString())
                current = StringBuilder(word)
            }
        }
        if (current.isNotEmpty()) lines.add(current.toString())
        return lines
    }

    private fun sampleBubbleBackground(img: BufferedImage, x: Int, y: Int, bw: Int, bh: Int): Color {
        val lums = mutableListOf<Triple<Int, Int, Int>>()
        val stepX = max(1, bw / 8)
        val stepY = max(1, bh / 8)
        for (py in y until (y + bh) step stepY) {
            for (px in x until (x + bw) step stepX) {
                val rgb = img.getRGB(px.coerceIn(0, img.width - 1), py.coerceIn(0, img.height - 1))
                val r = (rgb ushr 16) and 0xFF
                val g = (rgb ushr 8) and 0xFF
                val b = rgb and 0xFF
                if (r + g + b > 520) lums.add(Triple(r, g, b))
            }
        }
        if (lums.isEmpty()) return Color(252, 252, 252)
        return Color(
            lums.map { it.first }.average().roundToInt(),
            lums.map { it.second }.average().roundToInt(),
            lums.map { it.third }.average().roundToInt()
        )
    }

    private fun isRegionBright(img: BufferedImage, x: Int, y: Int, bw: Int, bh: Int): Boolean {
        var sum = 0.0
        var count = 0
        val stepX = max(1, bw / 6)
        val stepY = max(1, bh / 6)
        for (py in y until (y + bh) step stepY) {
            for (px in x until (x + bw) step stepX) {
                val rgb = img.getRGB(px.coerceIn(0, img.width - 1), py.coerceIn(0, img.height - 1))
                val r = (rgb ushr 16) and 0xFF
                val g = (rgb ushr 8) and 0xFF
                val b = rgb and 0xFF
                sum += 0.299 * r + 0.587 * g + 0.114 * b
                count++
            }
        }
        return if (count == 0) true else (sum / count) >= 120.0
    }
}
