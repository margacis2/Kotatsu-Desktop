package com.margacis2.kotatsu.android.core.ai

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Renders translated English dialogue cleanly inside detected speech bubbles and text regions
 * using binary-search StaticLayout font fitting, word wrapping, anti-overflow clipping guards,
 * and automatic contrast-aware outline/halo on complex backgrounds.
 */
class MangaTypesetter : TypesetterEngine {

    override fun renderTranslatedPage(
        baseBitmap: Bitmap,
        regions: List<TranslatedTextRegion>,
        fontScale: Float,
        marginDp: Float,
        drawBubbleBackgroundIfUnpainted: Boolean
    ): Result<Bitmap> = runCatching {
        val w = baseBitmap.width
        val h = baseBitmap.height
        val out = baseBitmap.copy(Bitmap.Config.ARGB_8888, true)
        val canvas = Canvas(out)

        val densityScale = (min(w, h) / 720f).coerceIn(0.65f, 3.0f)
        val marginPx = (marginDp * densityScale).coerceAtLeast(2f)

        for (region in regions) {
            val text = region.effectiveEnglishText.trim()
            if (text.isEmpty()) continue

            val rawBox = computeTypesetRect(region.bubbleBox, region.isBubble, w, h, marginPx)
            val availW = rawBox.width().roundToInt().coerceAtLeast(24)
            val availH = rawBox.height().roundToInt().coerceAtLeast(20)

            val avgLuma = sampleInteriorLuminance(baseBitmap, rawBox)
            val isDarkBg = avgLuma < 118

            val fillPaint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
                color = if (isDarkBg) Color.WHITE else Color.rgb(18, 20, 24)
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            }
            val strokePaint = TextPaint(fillPaint).apply {
                style = Paint.Style.STROKE
                strokeJoin = Paint.Join.ROUND
                strokeCap = Paint.Cap.ROUND
                color = if (isDarkBg) Color.argb(235, 16, 18, 22) else Color.argb(235, 255, 255, 255)
            }

            if (drawBubbleBackgroundIfUnpainted && region.isBubble && avgLuma >= 185) {
                val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.argb(238, 252, 252, 252)
                    style = Paint.Style.FILL
                }
                canvas.drawRoundRect(rawBox, min(availW, availH) * 0.22f, min(availW, availH) * 0.22f, bgPaint)
            }

            val alignment = if (region.isBubble) Layout.Alignment.ALIGN_CENTER else Layout.Alignment.ALIGN_NORMAL
            val fit = fitTextLayout(
                text = text,
                paint = fillPaint,
                maxWidth = availW,
                maxHeight = availH,
                minPx = (6.0f * densityScale * fontScale).coerceIn(5.0f, 16f),
                maxPx = (30f * densityScale * fontScale).coerceIn(14f, 64f),
                alignment = alignment
            )

            fillPaint.textSize = fit.fontSizePx
            strokePaint.textSize = fit.fontSizePx
            strokePaint.strokeWidth = (fit.fontSizePx * 0.16f).coerceIn(2f, 6f)

            canvas.save()
            canvas.clipRect(rawBox)
            val dy = rawBox.top + ((availH - fit.layout.height) * 0.5f).coerceAtLeast(0f)
            canvas.translate(rawBox.left, dy)

            // Draw clean outline halo behind text so letters remain legible on textured/SFX regions
            if (!region.isBubble || isDarkBg) {
                val haloLayout = buildStaticLayout(text, strokePaint, availW, alignment, fit.maxLines)
                haloLayout.draw(canvas)
            }
            fit.layout.draw(canvas)
            canvas.restore()
        }
        out
    }

    data class FittedLayout(
        val fontSizePx: Float,
        val layout: StaticLayout,
        val maxLines: Int
    )

    companion object {
        internal fun computeTypesetBounds(
            bubbleBox: NormalizedBox,
            isBubble: Boolean,
            pageW: Int,
            pageH: Int,
            marginPx: Float
        ): FloatArray {
            val l = (bubbleBox.left * pageW).coerceIn(0f, pageW - 4f)
            val t = (bubbleBox.top * pageH).coerceIn(0f, pageH - 4f)
            val r = (bubbleBox.right * pageW).coerceIn(l + 4f, pageW.toFloat())
            val b = (bubbleBox.bottom * pageH).coerceIn(t + 4f, pageH.toFloat())

            val bw = r - l
            val bh = b - t
            // Speech bubbles are elliptical/rounded so insert slightly further from curved corners
            val insetX = if (isBubble) max(marginPx, bw * 0.11f) else min(marginPx, bw * 0.08f)
            val insetY = if (isBubble) max(marginPx, bh * 0.09f) else min(marginPx, bh * 0.08f)

            val il = (l + insetX).coerceAtMost(r - 12f)
            val it = (t + insetY).coerceAtMost(b - 12f)
            val ir = (r - insetX).coerceAtLeast(il + 12f)
            val ib = (b - insetY).coerceAtLeast(it + 12f)
            return floatArrayOf(il, it, ir, ib)
        }

        internal fun computeTypesetRect(
            bubbleBox: NormalizedBox,
            isBubble: Boolean,
            pageW: Int,
            pageH: Int,
            marginPx: Float
        ): RectF {
            val b = computeTypesetBounds(bubbleBox, isBubble, pageW, pageH, marginPx)
            return RectF(b[0], b[1], b[2], b[3])
        }

        internal fun fitTextLayout(
            text: String,
            paint: TextPaint,
            maxWidth: Int,
            maxHeight: Int,
            minPx: Float,
            maxPx: Float,
            alignment: Layout.Alignment
        ): FittedLayout {
            var lo = minPx
            var hi = maxPx.coerceAtLeast(minPx)
            var bestSize = minPx
            val probePaint = TextPaint(paint)

            repeat(14) {
                val mid = (lo + hi) * 0.5f
                probePaint.textSize = mid
                val lineH = max(probePaint.fontMetrics.let { it.descent - it.ascent }, 1f)
                val availLines = max(1, (maxHeight / lineH).toInt())
                val layout = buildStaticLayout(text, probePaint, maxWidth, alignment, maxLines = Int.MAX_VALUE)
                if (layout.height <= maxHeight && layout.lineCount <= availLines && !hasWordOverflow(layout, maxWidth)) {
                    bestSize = mid
                    lo = mid
                } else {
                    hi = mid
                }
            }

            probePaint.textSize = bestSize
            val estLines = max(1, (maxHeight / max(probePaint.fontMetrics.let { it.descent - it.ascent }, 1f)).toInt())
            val finalLayout = buildStaticLayout(text, probePaint, maxWidth, alignment, maxLines = estLines)
            return FittedLayout(bestSize, finalLayout, estLines)
        }

        private fun hasWordOverflow(layout: StaticLayout, maxWidth: Int): Boolean {
            for (line in 0 until layout.lineCount) {
                if (layout.getLineWidth(line) > maxWidth + 2f) return true
            }
            return false
        }

        private fun buildStaticLayout(
            text: String,
            paint: TextPaint,
            width: Int,
            alignment: Layout.Alignment,
            maxLines: Int
        ): StaticLayout {
            return StaticLayout.Builder.obtain(text, 0, text.length, paint, width.coerceAtLeast(8))
                .setAlignment(alignment)
                .setIncludePad(false)
                .setLineSpacing(0f, 0.94f)
                .setEllipsize(TextUtils.TruncateAt.END)
                .setMaxLines(maxLines.coerceAtLeast(1))
                .build()
        }

        private fun sampleInteriorLuminance(bmp: Bitmap, rect: RectF): Int {
            val x1 = rect.left.roundToInt().coerceIn(0, bmp.width - 1)
            val y1 = rect.top.roundToInt().coerceIn(0, bmp.height - 1)
            val x2 = rect.right.roundToInt().coerceIn(x1 + 1, bmp.width)
            val y2 = rect.bottom.roundToInt().coerceIn(y1 + 1, bmp.height)
            val stepX = max(1, (x2 - x1) / 8)
            val stepY = max(1, (y2 - y1) / 8)
            var sum = 0L
            var cnt = 0
            var y = y1
            while (y < y2) {
                var x = x1
                while (x < x2) {
                    val px = bmp.getPixel(x, y)
                    val luma = (((px ushr 16) and 0xFF) * 77 + ((px ushr 8) and 0xFF) * 150 + (px and 0xFF) * 29) ushr 8
                    sum += luma
                    cnt++
                    x += stepX
                }
                y += stepY
            }
            return if (cnt == 0) 240 else (sum / cnt).toInt()
        }
    }
}
