package com.margacis2.kotatsu

import java.awt.image.BufferedImage
import java.io.File

/**
 * Pure Kotlin contract shared between the main app ClassLoader and the dynamically loaded
 * ONNX Runtime ClassLoader. Must NEVER import anything from `ai.onnxruntime.*`.
 */
interface PanelDetectorEngine {
    /** Validates a model file and returns its static input height (or fallback if dynamic). */
    fun inspectAndValidateModel(modelFile: File, fallbackInputSize: Int): Int

    /** Runs inference on [image] using the model at [modelFile] and returns normalized boxes. */
    fun detectPanels(
        image: BufferedImage,
        modelId: String,
        modelFile: File,
        isYolo: Boolean,
        fallbackInputSize: Int,
        isRightToLeft: Boolean,
        confidenceThreshold: Float = 0.35f
    ): List<NormalizedPanelRect>

    /** Releases any active native OrtSession (e.g., before deleting a model or on exit). */
    fun closeSession()
}
