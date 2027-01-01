package com.margacis2.kotatsu.ai.enhancement

import java.io.File

enum class EnhancementCategory(val label: String) {
    DENOISE_1X("1× Scan Denoise & DeJPEG"),
    UPSCALE_2X("2× Manga / Anime Upscale"),
    UPSCALE_4X("4× Super-Resolution")
}

data class EnhancementModelSpec(
    val id: String,
    val name: String,
    val category: EnhancementCategory,
    val repoUrl: String,
    val downloadUrl: String,
    val fileName: String,
    val expectedSizeBytes: Long,
    val sha256: String,
    val scaleFactor: Int,
    val tileSize: Int = 256,
    val tileOverlap: Int = 16,
    val license: String,
    val description: String
)

data class EnhancementResult(
    val outputFile: File,
    val modelName: String,
    val executionProvider: String,
    val originalWidth: Int,
    val originalHeight: Int,
    val enhancedWidth: Int,
    val enhancedHeight: Int,
    val descreenedApplied: Boolean,
    val inferenceMs: Long
)

interface EnhancementEngine {
    /**
     * Runs NCHW `[1, 3, H, W]` RGB `[0f..1f]` inference on a single tile and returns
     * `[1, 3, outH, outW]` RGB floats in `[0f..1f]` + output shape.
     */
    fun runTileInference(
        modelFile: File,
        inputRgbNchw: FloatArray,
        tileWidth: Int,
        tileHeight: Int,
        cpuThreads: Int,
        preferDirectMl: Boolean
    ): Pair<FloatArray, LongArray>

    fun inspectModelSummary(modelFile: File): String
    fun activeExecutionProvider(): String
    fun closeSession()
}
