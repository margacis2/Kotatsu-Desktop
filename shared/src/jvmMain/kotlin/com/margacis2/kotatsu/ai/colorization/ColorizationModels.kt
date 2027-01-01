package com.margacis2.kotatsu.ai.colorization

import java.io.File

enum class ColorizationMode(val label: String) {
    OFF("Off"),
    CURRENT_PAGE("Current Page"),
    CURRENT_CHAPTER("Current Chapter")
}

enum class ColorizationModelTier(val label: String) {
    LIGHTWEIGHT("Lightweight"),
    BALANCED("Balanced"),
    HIGH_QUALITY("High Quality")
}

enum class ColorizationAdapterType {
    /** lookx2/manga-colorization: input [1,5,H,W] -> rgb [1,3,H,W] in [-1, 1] */
    SKETCH_AND_HINTS_MINUS1_1,
    /** Faridzar/manga-colorization-v2-onnx & ifritraen/manga-colorization-v2-fp32: input [1,5,H,W] -> rgb [1,3,H,W] in [0, 1] */
    SKETCH_AND_HINTS_0_1,
    /** PianoNic/ColorUNet-Manga-61M: gray [1,1,H,W] + small [1,1,256,256] -> rgb [1,3,H,W] in [0, 1] */
    COLORUNET_GRAY_SMALL,
    /** PianoNic/ColorUNet-Manga-61M Reference-Guided: ref-encoder-fp16 + colorizer-ref-fp16 + null-tokens.bin */
    COLORUNET_REF_GUIDED,
    /** User-2468/mini-unet-colorizer: L [1,1,256,256] in [-1, 1] -> ab [1,2,256,256] CIELAB */
    LAB_L_MINUS1_1_TO_AB,
    /** irhamtri/ddcolor-onnx: input [1,3,512,512] grey RGB [0,1] -> output [1,2,512,512] CIELAB ab */
    DDCOLOR_LAB_RGB_TO_AB,
    /** sharky172/manga-light-colorizer: L_bw [1,1,H,W] + zeroed SAM/WD14 inputs -> rgb_pred [1,3,H,W] in [-1, 1] */
    MANGA_LIGHT_V6_GAN,
    /** sharky172/manga-light-colorizer Full Dual-Stage: v6_sam_encoder.onnx -> v6_generator.onnx */
    MANGA_LIGHT_V6_SAM,
    /** masterofaudio2077/sana-manga-coloring-onnx-int8: 600M Sana DiT 20-step Euler flow INT8 ONNX */
    SANA_DIFFUSION_INT8
}

data class ModelComponentFile(
    val downloadUrl: String,
    val fileName: String,
    val expectedSizeBytes: Long,
    val sha256: String
)

enum class ColorizationContentPreset(
    val label: String,
    val description: String,
    val saturationBias: Float,
    val contrastBias: Float,
    val inkFloor: Float
) {
    AUTO("Auto (Detect)", "Matches Manga, Manhwa, Manhua, or Comics automatically from source", 1.0f, 1.0f, 0.07f),
    MANGA("Manga", "Preserves halftone screentones, crisp speech bubbles & Japanese ink", 0.96f, 1.04f, 0.08f),
    MANHWA("Manhwa / Webtoon", "Clean digital cel shading, luminous skin tones & vivid accents", 1.18f, 1.05f, 0.06f),
    MANHUA("Manhua", "Warm painterly gradients, cultivation aura lighting & rich palette", 1.24f, 1.08f, 0.06f),
    COMICS("Comics", "Bold ink outlines, flat comic print fills & punchy contrast", 1.14f, 1.12f, 0.09f),
    ILLUSTRATION("Illustration", "Soft brushwork blending, smooth highlights & delicate paper tones", 0.98f, 0.96f, 0.05f),
    INK_WASH("Dark Ink Wash", "Atmospheric low-key seinen wash preserving dark brushwork", 0.85f, 1.16f, 0.10f)
}

enum class ColorizationStyle(val label: String, val description: String) {
    NATURAL_ANIME("Natural Anime", "Balanced skin tones, natural hair & soft environmental colors"),
    VIBRANT_ANIME("Vibrant Anime", "Stronger saturation, bright character colors & vivid contrast"),
    SOFT_PASTEL("Soft Pastel", "Low saturation, gentle lighting & calm pastel tones"),
    CINEMATIC("Cinematic", "Dramatic lighting, deeper shadows & rich color separation"),
    WATERCOLOR("Watercolor", "Soft color blending with preserved crisp line art"),
    MANGA_PRINT("Manga Print Color", "Flat comic-style palette with strong ink preservation"),
    DARK_FANTASY("Dark Fantasy", "Deep shadows, muted backgrounds & dramatic contrast"),
    CUSTOM_PALETTE("Custom Palette", "User-defined skin, hair, background palette & tone controls")
}

data class CustomPaletteConfig(
    val skinColorHex: Long = 0xFFF5C9A6,
    val hairColorHex: Long = 0xFF5B4A6A,
    val backgroundColorHex: Long = 0xFF7FA6C9,
    val saturation: Float = 1.0f,
    val contrast: Float = 1.0f,
    val brightness: Float = 0.0f,
    val temperature: Float = 0.0f
)

data class ColorizationModelSpec(
    val id: String,
    val name: String,
    val repoUrl: String,
    val tier: ColorizationModelTier,
    val formatLabel: String,
    val architecture: String = "Anime/Manga UNet",
    val bestFor: String = "Manga & Anime",
    val description: String,
    val downloadUrl: String,
    val fileName: String,
    val expectedSizeBytes: Long,
    val sha256: String,
    val license: String,
    val version: String,
    val minRamGb: Int,
    val cpuCompatible: Boolean = true,
    val gpuOptionalNote: String = "CPU baseline (DirectML optional if EP installed)",
    val adapterType: ColorizationAdapterType,
    val inputName: String = "sketch_and_hints",
    val outputName: String = "rgb",
    val defaultLongSide: Int = 576,
    val alignmentMultiple: Int = 32,
    val fixedSquareSize: Boolean = false,
    val supportsHints: Boolean = true,
    val supportsReference: Boolean = true,
    val abScale: Float = 1.0f,
    val abMaxChroma: Float = 128f,
    val abFaintThreshold: Float = 0f,
    val modelSubdir: String = "",
    val primaryFileSizeBytes: Long = 0L,
    val auxiliaryFiles: List<ModelComponentFile> = emptyList()
) {
    fun allFiles(): List<ModelComponentFile> {
        val primary = ModelComponentFile(
            downloadUrl = downloadUrl,
            fileName = fileName,
            expectedSizeBytes = if (primaryFileSizeBytes > 0L) primaryFileSizeBytes else expectedSizeBytes,
            sha256 = sha256
        )
        return listOf(primary) + auxiliaryFiles
    }
}

data class ColorizationSettings(
    val activeModelId: String = "manga_colorizer_v2_int8",
    val style: ColorizationStyle = ColorizationStyle.NATURAL_ANIME,
    val contentPreset: ColorizationContentPreset = ColorizationContentPreset.AUTO,
    val detectedPreset: ColorizationContentPreset = ColorizationContentPreset.MANGA,
    val customPalette: CustomPaletteConfig = CustomPaletteConfig(),
    val referenceImagePath: String = "",
    val cpuThreads: Int = 4,
    val preferGpuDirectMl: Boolean = true,
    val longSideResolution: Int = 576,
    val preserveLineArt: Boolean = true,
    val descreenBeforeColorize: Boolean = false,
    val autoColorizeDownloaded: Boolean = false
) {
    fun resolvedPreset(): ColorizationContentPreset =
        if (contentPreset == ColorizationContentPreset.AUTO) {
            if (detectedPreset == ColorizationContentPreset.AUTO) ColorizationContentPreset.MANGA else detectedPreset
        } else {
            contentPreset
        }
}

data class ColorizationDiagnostics(
    val modelName: String,
    val styleName: String,
    val presetName: String = "Manga",
    val executionProvider: String,
    val originalWidth: Int,
    val originalHeight: Int,
    val processedWidth: Int,
    val processedHeight: Int,
    val inputShape: String,
    val outputShape: String,
    val origAvgRgb: String,
    val genAvgRgb: String,
    val changedPixelPercent: Float,
    val coloredPixelPercent: Float,
    val inferenceMs: Long
)

data class ColorizationResult(
    val outputFile: File,
    val diagnostics: ColorizationDiagnostics
)

sealed interface ModelDownloadState {
    data object NotDownloaded : ModelDownloadState
    data class Downloading(val downloadedBytes: Long, val totalBytes: Long) : ModelDownloadState
    data class Paused(val downloadedBytes: Long, val totalBytes: Long) : ModelDownloadState
    data object Verifying : ModelDownloadState
    data object Ready : ModelDownloadState
    data class Error(val message: String) : ModelDownloadState
}

interface ColorizationEngine {
    fun runInference(
        modelFile: File,
        inputName: String,
        outputName: String,
        inputBuffer: FloatArray,
        inputShape: LongArray,
        smallBuffer: FloatArray? = null,
        cpuThreads: Int,
        preferDirectMl: Boolean
    ): Pair<FloatArray, LongArray>

    /**
     * Two-session reference-guided ColorUNet-Manga inference:
     * runs ref-encoder-fp16.onnx when refRgbTensor != null (or reads null-tokens.bin otherwise),
     * then executes colorizer-ref-fp16.onnx with gray, small, tokens, brake.
     */
    fun runColorUNetReferenceInference(
        modelDir: File,
        grayBuffer: FloatArray,
        grayShape: LongArray,
        smallBuffer: FloatArray,
        refRgbTensor: FloatArray?,
        refKey: String,
        cpuThreads: Int,
        preferDirectMl: Boolean
    ): Pair<FloatArray, LongArray>

    /**
     * Multi-session 600M Sana Diffusion Transformer INT8 ONNX pipeline (encode -> 20x Euler CFG [head -> blocks -> out] -> decode).
     */
    fun runSanaDiffusionInference(
        modelDir: File,
        bwTensor: FloatArray,
        bwShape: LongArray,
        condTagIds: LongArray,
        seed: Long,
        steps: Int = 20,
        cfgScale: Float = 2.0f,
        stepCacheThreshold: Float = 0.15f,
        cpuThreads: Int,
        preferDirectMl: Boolean,
        isCancelled: () -> Boolean = { false }
    ): Pair<FloatArray, LongArray>

    fun runMangaLightV6WithSamInference(
        samEncoderFile: File,
        generatorFile: File,
        lBwBuffer: FloatArray,
        lBwShape: LongArray,
        samRgbTensor: FloatArray,
        cpuThreads: Int,
        preferDirectMl: Boolean
    ): Pair<FloatArray, LongArray>

    fun inspectModelSummary(modelFile: File): String
    fun activeExecutionProvider(): String
    fun lastStageTimings(): Pair<Double, Double> = 0.0 to 0.0
    fun closeSession()
}
