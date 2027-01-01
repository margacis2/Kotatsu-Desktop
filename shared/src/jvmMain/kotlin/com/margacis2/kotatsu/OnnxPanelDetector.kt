package com.margacis2.kotatsu

import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.graphics.toComposeImageBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import javax.imageio.ImageIO
import kotlin.math.max
import kotlin.math.min

data class NormalizedPanelRect(
    val left: Float,   // 0f..1f
    val top: Float,    // 0f..1f
    val right: Float,  // 0f..1f
    val bottom: Float, // 0f..1f
    val score: Float = 1f
) {
    val width: Float get() = (right - left).coerceAtLeast(0.01f)
    val height: Float get() = (bottom - top).coerceAtLeast(0.01f)
    val centerX: Float get() = (left + right) / 2f
    val centerY: Float get() = (top + bottom) / 2f
}

object OnnxPanelDetector {

    /** The whole page as one panel; use as a fallback when detection returns nothing. */
    val FULL_PAGE = NormalizedPanelRect(0f, 0f, 1f, 1f)

    /**
     * Decodes page bytes. ImageIO handles JPEG/PNG/GIF/BMP; anything it can't read
     * (WebP, CMYK JPEG, odd profiles) falls back to Skia, which ships with Compose Desktop.
     */
    fun decodeImage(bytes: ByteArray): BufferedImage? {
        runCatching { ImageIO.read(ByteArrayInputStream(bytes)) }.getOrNull()?.let { return it }
        return runCatching {
            org.jetbrains.skia.Image.makeFromEncoded(bytes).toComposeImageBitmap().toAwtImage()
        }.onFailure { panelLog("Image decode failed: $it") }.getOrNull()
    }

    /**
     * Returns panels in reading order (possibly empty). Returns an empty list when
     * the runtime or model is not installed/loadable.
     */
    suspend fun detectPanels(
        image: BufferedImage,
        spec: PanelModelSpec,
        modelManager: PanelModelManager,
        isRightToLeft: Boolean,
        confidenceThreshold: Float = 0.35f
    ): List<NormalizedPanelRect> = withContext(Dispatchers.IO) {
        if (image.width <= 0 || image.height <= 0) return@withContext emptyList()
        val modelFile = modelManager.modelFileIfInstalled(spec) ?: return@withContext emptyList()
        val engine = OnnxRuntimeLoader.getOrInstallEngine().getOrNull() ?: return@withContext emptyList()

        modelManager.withEngineLock {
            val prevPriority = Thread.currentThread().priority
            Thread.currentThread().priority = Thread.MIN_PRIORITY
            try {
                engine.detectPanels(
                    image = image,
                    modelId = spec.id,
                    modelFile = modelFile,
                    isYolo = spec.architecture == PanelModelArchitecture.YOLO,
                    fallbackInputSize = spec.fallbackInputSize,
                    isRightToLeft = isRightToLeft,
                    confidenceThreshold = confidenceThreshold
                )
            } finally {
                Thread.currentThread().priority = prevPriority
            }
        }
    }

    // ---------------------------------------------------------------------------------
    // Post-processing (shared with OnnxRuntimeEngineImpl)
    // ---------------------------------------------------------------------------------

    internal fun applyNms(boxes: List<NormalizedPanelRect>, iouThreshold: Float): List<NormalizedPanelRect> {
        val sorted = boxes.sortedByDescending { it.score }
        val kept = mutableListOf<NormalizedPanelRect>()
        for (candidate in sorted) {
            val overlaps = kept.any { existing -> computeIoU(existing, candidate) > iouThreshold }
            if (!overlaps) kept.add(candidate)
        }
        return kept
    }

    private fun intersectionArea(a: NormalizedPanelRect, b: NormalizedPanelRect): Float {
        val w = (min(a.right, b.right) - max(a.left, b.left)).coerceAtLeast(0f)
        val h = (min(a.bottom, b.bottom) - max(a.top, b.top)).coerceAtLeast(0f)
        return w * h
    }

    private fun computeIoU(a: NormalizedPanelRect, b: NormalizedPanelRect): Float {
        val inter = intersectionArea(a, b)
        val union = (a.width * a.height) + (b.width * b.height) - inter
        return if (union <= 0f) 0f else inter / union
    }

    /**
     * Drops a "group" box that swallows two or more smaller panels
     * (the detector sometimes outputs both the group and its members).
     */
    internal fun suppressContained(boxes: List<NormalizedPanelRect>): List<NormalizedPanelRect> {
        if (boxes.size < 3) return boxes
        return boxes.filter { outer ->
            val outerArea = outer.width * outer.height
            val inside = boxes.count { other ->
                val otherArea = other.width * other.height
                other !== outer &&
                        otherArea < outerArea * 0.9f &&
                        intersectionArea(outer, other) / otherArea >= 0.9f
            }
            inside < 2
        }
    }

    /**
     * Recursive XY-cut: split by horizontal gaps (rows) first, then vertical gaps (columns,
     * right-to-left for manga), and recurse into each group. Handles staggered layouts
     * (a tall panel next to two stacked ones) correctly.
     */
    fun sortPanelsInReadingOrder(
        panels: List<NormalizedPanelRect>,
        isRightToLeft: Boolean
    ): List<NormalizedPanelRect> {
        if (panels.size <= 1) return panels
        val tol = 0.01f

        fun split(
            sorted: List<NormalizedPanelRect>,
            lo: (NormalizedPanelRect) -> Float,
            hi: (NormalizedPanelRect) -> Float
        ): List<List<NormalizedPanelRect>> {
            val groups = mutableListOf(mutableListOf(sorted[0]))
            var edge = hi(sorted[0])
            for (p in sorted.drop(1)) {
                if (lo(p) >= edge - tol) groups.add(mutableListOf(p)) else groups.last().add(p)
                edge = max(edge, hi(p))
            }
            return groups
        }

        val rows = split(panels.sortedBy { it.top }, { it.top }, { it.bottom })
        if (rows.size > 1) return rows.flatMap { sortPanelsInReadingOrder(it, isRightToLeft) }

        val cols = split(panels.sortedBy { it.left }, { it.left }, { it.right })
            .let { if (isRightToLeft) it.reversed() else it }
        if (cols.size > 1) return cols.flatMap { sortPanelsInReadingOrder(it, isRightToLeft) }

        // No clean cut (overlapping panels): top-to-bottom, then in reading direction.
        return panels.sortedWith(
            compareBy<NormalizedPanelRect> { (it.top * 20).toInt() }
                .thenBy { if (isRightToLeft) -it.right else it.left }
        )
    }
}
