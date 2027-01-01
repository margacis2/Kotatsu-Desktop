package com.margacis2.kotatsu.companion.core.colorization

import kotlinx.serialization.Serializable

enum class SharedColorizationTier(val label: String) {
    LIGHTWEIGHT("Lightweight"),
    BALANCED("Balanced"),
    HIGH_QUALITY("High Quality")
}

enum class SharedAdapterType {
    SKETCH_AND_HINTS_MINUS1_1,
    SKETCH_AND_HINTS_0_1,
    COLORUNET_GRAY_SMALL,
    COLORUNET_REF_GUIDED,
    LAB_L_MINUS1_1_TO_AB,
    DDCOLOR_LAB_RGB_TO_AB,
    MANGA_LIGHT_V6_GAN,
    MANGA_LIGHT_V6_SAM,
    SANA_DIFFUSION_INT8
}

@Serializable
data class SharedModelComponentFile(
    val downloadUrl: String,
    val fileName: String,
    val expectedSizeBytes: Long,
    val sha256: String
)

enum class SharedContentPreset(
    val label: String,
    val description: String,
    val saturationBias: Float,
    val contrastBias: Float,
    val inkFloor: Float
) {
    AUTO("Auto (Detect)", "Matches Manga, Manhwa, Manhua, or Comics automatically", 1.0f, 1.0f, 0.07f),
    MANGA("Manga", "Preserves halftone screentones, crisp speech bubbles & Japanese ink", 0.96f, 1.04f, 0.08f),
    MANHWA("Manhwa / Webtoon", "Clean digital cel shading, luminous skin tones & vivid accents", 1.18f, 1.05f, 0.06f),
    MANHUA("Manhua", "Warm painterly gradients, cultivation aura lighting & rich palette", 1.24f, 1.08f, 0.06f),
    COMICS("Comics", "Bold ink outlines, flat comic print fills & punchy contrast", 1.14f, 1.12f, 0.09f),
    ILLUSTRATION("Illustration", "Soft brushwork blending, smooth highlights & delicate paper tones", 0.98f, 0.96f, 0.05f),
    INK_WASH("Dark Ink Wash", "Atmospheric low-key seinen wash preserving dark brushwork", 0.85f, 1.16f, 0.10f)
}

enum class SharedColorStyle(val label: String, val description: String) {
    NATURAL_ANIME("Natural Anime", "Balanced skin tones, natural hair & soft environmental colors"),
    VIBRANT_ANIME("Vibrant Anime", "Stronger saturation, bright character colors & vivid contrast"),
    SOFT_PASTEL("Soft Pastel", "Low saturation, gentle lighting & calm pastel tones"),
    CINEMATIC("Cinematic", "Dramatic lighting, deeper shadows & rich color separation"),
    WATERCOLOR("Watercolor", "Soft color blending with preserved crisp line art"),
    MANGA_PRINT("Manga Print Color", "Flat comic-style palette with strong ink preservation"),
    DARK_FANTASY("Dark Fantasy", "Deep shadows, muted backgrounds & dramatic contrast"),
    CUSTOM_PALETTE("Custom Palette", "User-defined skin, hair, background palette & tone controls")
}

@Serializable
data class SharedCustomPalette(
    val skinColorHex: Long = 0xFFF5C9A6,
    val hairColorHex: Long = 0xFF5B4A6A,
    val backgroundColorHex: Long = 0xFF7FA6C9,
    val saturation: Float = 1.0f,
    val contrast: Float = 1.0f,
    val brightness: Float = 0.0f,
    val temperature: Float = 0.0f
)

@Serializable
data class SharedModelSpec(
    val id: String,
    val name: String,
    val repoUrl: String,
    val tier: SharedColorizationTier,
    val formatLabel: String,
    val architecture: String,
    val bestFor: String,
    val description: String,
    val downloadUrl: String,
    val fileName: String,
    val expectedSizeBytes: Long,
    val sha256: String,
    val license: String,
    val version: String,
    val minRamGb: Int,
    val adapterType: SharedAdapterType,
    val inputName: String,
    val outputName: String,
    val defaultLongSide: Int = 576,
    val alignmentMultiple: Int = 32,
    val fixedSquareSize: Boolean = false,
    val supportsHints: Boolean = true,
    val supportsReference: Boolean = true,
    val androidExecutionNote: String = "CPU / XNNPACK / NNAPI compatible",
    val androidRecommended: Boolean = false,
    val abScale: Float = 1.0f,
    val abMaxChroma: Float = 128f,
    val abFaintThreshold: Float = 0f,
    val modelSubdir: String = "",
    val primaryFileSizeBytes: Long = 0L,
    val auxiliaryFiles: List<SharedModelComponentFile> = emptyList(),
    val supportedAbis: List<String> = listOf("arm64-v8a", "armeabi-v7a", "amd64", "x86_64", "aarch64"),
    val supportedRuntime: String = "ONNX Runtime >= 1.16",
    val precisionLabel: String = if (formatLabel.contains("INT8", true)) "INT8" else if (formatLabel.contains("FP16", true)) "FP16" else "FP32"
) {
    fun estimatedMemoryMb(): Int {
        val fileMb = (expectedSizeBytes / (1024L * 1024L)).toInt().coerceAtLeast(16)
        return when (id) {
            "sana_manga_coloring_int8" -> 3200
            "ddcolor_artistic_large_512", "ddcolor_paper_large_512" -> 1150
            "colorunet_manga_61m_ref" -> 720
            "manga_light_colorizer_v6", "manga_light_colorizer_v6_sam" -> 640
            "mini_unet_mobilenet_v3" -> 180
            else -> (fileMb * 3 + 180).coerceAtLeast(256)
        }
    }

    fun allFiles(): List<SharedModelComponentFile> {
        val primary = SharedModelComponentFile(
            downloadUrl = downloadUrl,
            fileName = fileName,
            expectedSizeBytes = if (primaryFileSizeBytes > 0L) primaryFileSizeBytes else expectedSizeBytes,
            sha256 = sha256
        )
        return listOf(primary) + auxiliaryFiles
    }
}

data class SharedColorizationDiagnostics(
    val modelName: String,
    val styleName: String,
    val presetName: String,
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

object SharedColorizationCatalog {
    val models: List<SharedModelSpec> = listOf(
        SharedModelSpec(
            id = "mini_unet_mobilenet_v3",
            name = "Mini-UNet MobileNetV3 (v3.0)",
            repoUrl = "https://huggingface.co/User-2468/mini-unet-colorizer",
            tier = SharedColorizationTier.LIGHTWEIGHT,
            formatLabel = "ONNX FP32 (MobileNetV3)",
            architecture = "MobileNetV3 UNet (4M)",
            bestFor = "Ultra-fast Mobile CPU / Low-RAM",
            description = "Ultra-lightweight 4M-parameter CIELAB UNet (15.3 MB). Keeps crisp original lightness & line art quickly on all Android phones.",
            downloadUrl = "https://huggingface.co/User-2468/mini-unet-colorizer/resolve/main/colorizer.onnx",
            fileName = "mini-unet-colorizer-v3.onnx",
            expectedSizeBytes = 16_039_257L,
            sha256 = "911fb777328fcfbeeb89cc25dca70092cf2de4686ede1edd44a8ccebc89ea341",
            license = "Unlicense (User-2468/mini-unet-colorizer)",
            version = "v3.0",
            minRamGb = 1,
            adapterType = SharedAdapterType.LAB_L_MINUS1_1_TO_AB,
            inputName = "L",
            outputName = "ab",
            defaultLongSide = 256,
            fixedSquareSize = true,
            supportsHints = false,
            supportsReference = false,
            androidExecutionNote = "Recommended for Android (CPU + XNNPACK + NNAPI)",
            androidRecommended = true
        ),
        SharedModelSpec(
            id = "manga_colorizer_v2_int8",
            name = "Manga Colorizer v2 (INT8)",
            repoUrl = "https://huggingface.co/lookx2/manga-colorization",
            tier = SharedColorizationTier.LIGHTWEIGHT,
            formatLabel = "ONNX INT8 (opset 17)",
            architecture = "MangaColorV2 Generator",
            bestFor = "Manga / Manhwa / Color Hints",
            description = "Fast quantized INT8 ONNX model converted from qweasdd/manga-colorization-v2 (31.0 MB). Runs cleanly on mid/low-end phones.",
            downloadUrl = "https://huggingface.co/lookx2/manga-colorization/resolve/main/manga-colorizer-int8.onnx",
            fileName = "manga-colorizer-int8.onnx",
            expectedSizeBytes = 32_536_990L,
            sha256 = "cbf5f19c289107f37de2add52b03c6ed713800a33ac2baf80ad3188c22c152f3",
            license = "MIT (qweasdd/manga-colorization-v2)",
            version = "v2-int8",
            minRamGb = 2,
            adapterType = SharedAdapterType.SKETCH_AND_HINTS_MINUS1_1,
            inputName = "sketch_and_hints",
            outputName = "rgb",
            defaultLongSide = 576,
            supportsHints = true,
            supportsReference = true,
            androidExecutionNote = "Fast INT8 Android CPU inference",
            androidRecommended = true
        ),
        SharedModelSpec(
            id = "manga_colorization_v2_fp16",
            name = "Manga Colorization v2 (FP16)",
            repoUrl = "https://huggingface.co/Faridzar/manga-colorization-v2-onnx",
            tier = SharedColorizationTier.BALANCED,
            formatLabel = "ONNX FP16",
            architecture = "MangaColorV2 Generator",
            bestFor = "Anime Manga / Expressive Styles & Hints",
            description = "Half-precision FP16 export of manga-colorization-v2 with richer tonal gradients and 5-channel color hints (58.8 MB).",
            downloadUrl = "https://huggingface.co/Faridzar/manga-colorization-v2-onnx/resolve/main/manga-colorize-fp16.onnx",
            fileName = "manga-colorize-fp16.onnx",
            expectedSizeBytes = 61_650_260L,
            sha256 = "39660d0047ea6f1a0ddee6aa89054997f95ea566f4d56ff762f66dbcf1a1a7ef",
            license = "MIT (qweasdd/manga-colorization-v2)",
            version = "v2-fp16",
            minRamGb = 4,
            adapterType = SharedAdapterType.SKETCH_AND_HINTS_0_1,
            inputName = "input",
            outputName = "rgb",
            defaultLongSide = 576,
            supportsHints = true,
            supportsReference = true,
            androidExecutionNote = "Android CPU / NNAPI (use FP16-Safe if device artifacts appear)"
        ),
        SharedModelSpec(
            id = "manga_colorization_v2_f16s",
            name = "Manga Colorization v2 (FP16-Safe)",
            repoUrl = "https://huggingface.co/Faridzar/manga-colorization-v2-onnx",
            tier = SharedColorizationTier.BALANCED,
            formatLabel = "ONNX FP16 (FP32-safe accum)",
            architecture = "MangaColorV2 Generator",
            bestFor = "Stable Mobile FP16 Manga Colorization",
            description = "FP16 weights with FP32 accumulation nodes for numerical stability across Android ARM chips (58.9 MB).",
            downloadUrl = "https://huggingface.co/Faridzar/manga-colorization-v2-onnx/resolve/main/manga-colorize-f16s.onnx",
            fileName = "manga-colorize-f16s.onnx",
            expectedSizeBytes = 61_712_454L,
            sha256 = "c7383a3ae181d863e0df7ac8a53bbdb2b889e1df44c5a91ced14ba5f3ced483d",
            license = "MIT (qweasdd/manga-colorization-v2)",
            version = "v2-f16s",
            minRamGb = 4,
            adapterType = SharedAdapterType.SKETCH_AND_HINTS_0_1,
            inputName = "input",
            outputName = "rgb",
            defaultLongSide = 576,
            supportsHints = true,
            supportsReference = true,
            androidExecutionNote = "Balanced Android CPU / NNAPI"
        ),
        SharedModelSpec(
            id = "colorunet_manga_61m_fp16",
            name = "ColorUNet-Manga-61M (FP16)",
            repoUrl = "https://huggingface.co/PianoNic/ColorUNet-Manga-61M",
            tier = SharedColorizationTier.BALANCED,
            formatLabel = "ONNX FP16 (ConvNeXt-UNet)",
            architecture = "ConvNeXt-Tiny UNet (61M)",
            bestFor = "Screentone Manga / Manhwa Clean Ink",
            description = "61M-parameter ConvNeXt-Tiny U-Net trained directly on manga color pages (63.1 MB).",
            downloadUrl = "https://huggingface.co/PianoNic/ColorUNet-Manga-61M/resolve/main/onnx/colorizer-fp16.onnx",
            fileName = "colorizer-fp16.onnx",
            expectedSizeBytes = 66_146_262L,
            sha256 = "6635a423146e10d3e253fd15c118b187c159a7916fa29b8c2c49ccc1c472a552",
            license = "MIT (PianoNic/ColorUNet-Manga)",
            version = "61M-fp16",
            minRamGb = 4,
            adapterType = SharedAdapterType.COLORUNET_GRAY_SMALL,
            inputName = "gray",
            outputName = "rgb",
            defaultLongSide = 768,
            supportsHints = false,
            supportsReference = false,
            androidExecutionNote = "Android 4GB+ RAM recommended"
        ),
        SharedModelSpec(
            id = "ddcolor_tiny_512",
            name = "DDColor-Tiny (Dual-Decoder)",
            repoUrl = "https://huggingface.co/irhamtri/ddcolor-onnx",
            tier = SharedColorizationTier.BALANCED,
            formatLabel = "ONNX Mixed (ConvNeXt-T)",
            architecture = "DDColor-Tiny Dual-Decoder",
            bestFor = "Manhwa / Manhua / Webtoon & Illustrations",
            description = "ICCV 2023 Dual-Decoder Transformer+ConvNeXt colorizer in CIELAB (117.3 MB).",
            downloadUrl = "https://huggingface.co/irhamtri/ddcolor-onnx/resolve/main/ddcolor-tiny-512-mixed.onnx",
            fileName = "ddcolor-tiny-512-mixed.onnx",
            expectedSizeBytes = 122_952_682L,
            sha256 = "9b1cdc6b006d8802433349f7eebe16ac2a3f86f52d050d6ca5d8abd91c1b1a60",
            license = "Apache-2.0 (piddnad/DDColor)",
            version = "ddcolor-tiny-512",
            minRamGb = 4,
            adapterType = SharedAdapterType.DDCOLOR_LAB_RGB_TO_AB,
            inputName = "input",
            outputName = "output",
            defaultLongSide = 512,
            fixedSquareSize = true,
            supportsHints = false,
            supportsReference = false,
            androidExecutionNote = "Android 6GB+ RAM recommended (Transformer ops)",
            abScale = 0.85f,
            abMaxChroma = 45f,
            abFaintThreshold = 10f
        ),
        SharedModelSpec(
            id = "colorunet_manga_61m_fp32",
            name = "ColorUNet-Manga-61M (FP32)",
            repoUrl = "https://huggingface.co/PianoNic/ColorUNet-Manga-61M",
            tier = SharedColorizationTier.HIGH_QUALITY,
            formatLabel = "ONNX FP32 (ConvNeXt-UNet)",
            architecture = "ConvNeXt-Tiny UNet (61M)",
            bestFor = "High-Res Manga / Fine Screentones",
            description = "Full-precision 32-bit ConvNeXt-UNet (768px) for highest fidelity screentone retention (125.9 MB).",
            downloadUrl = "https://huggingface.co/PianoNic/ColorUNet-Manga-61M/resolve/main/onnx/colorizer-fp32.onnx",
            fileName = "colorizer-fp32.onnx",
            expectedSizeBytes = 132_059_210L,
            sha256 = "d05488e894996d2233905da83216cbd260d8b4f31a9b772e20eaa6dcd8c20328",
            license = "MIT (PianoNic/ColorUNet-Manga)",
            version = "61M-fp32",
            minRamGb = 8,
            adapterType = SharedAdapterType.COLORUNET_GRAY_SMALL,
            inputName = "gray",
            outputName = "rgb",
            defaultLongSide = 768,
            supportsHints = false,
            supportsReference = false,
            androidExecutionNote = "High-RAM Android devices (8GB+) or Desktop"
        ),
        SharedModelSpec(
            id = "manga_light_colorizer_v6",
            name = "Manga Light Colorizer v6 (GAN)",
            repoUrl = "https://huggingface.co/sharky172/manga-light-colorizer",
            tier = SharedColorizationTier.HIGH_QUALITY,
            formatLabel = "ONNX FP32 (FastViT-UNet GAN)",
            architecture = "FastViT-SA36 + UNet V6 GAN",
            bestFor = "Manga / Anime Character Lighting & Cel Look",
            description = "FastViT-SA36 GAN generator tuned specifically for Japanese manga lighting contrast (182.5 MB).",
            downloadUrl = "https://huggingface.co/sharky172/manga-light-colorizer/resolve/main/models/v6_generator.onnx",
            fileName = "manga-light-v6-generator.onnx",
            expectedSizeBytes = 191_335_312L,
            sha256 = "48284fcf0b7a606270702630f559af88eecf95bc6cdec1ff8bce8663d12b4bb6",
            license = "CC-BY-NC-SA-4.0 (sharky172)",
            version = "v6-gan",
            minRamGb = 8,
            adapterType = SharedAdapterType.MANGA_LIGHT_V6_GAN,
            inputName = "L_bw",
            outputName = "rgb_pred",
            defaultLongSide = 512,
            fixedSquareSize = true,
            supportsHints = false,
            supportsReference = false,
            androidExecutionNote = "High-RAM Android devices (8GB+)"
        ),
        SharedModelSpec(
            id = "manga_light_colorizer_v6_sam",
            name = "Manga Light Colorizer v6 + SAM 2.1",
            repoUrl = "https://huggingface.co/sharky172/manga-light-colorizer",
            tier = SharedColorizationTier.HIGH_QUALITY,
            formatLabel = "ONNX FP32 (SAM 2.1 + FastViT-UNet GAN)",
            architecture = "SAM 2.1 Semantic + FastViT-SA36 GAN",
            bestFor = "Best Manga Colorization (Semantic Boundaries + Lighting)",
            description = "Full DualSemanticSAM pipeline (SAM 2.1 encoder 103.9 MB + FastViT v6 generator 182.5 MB).",
            downloadUrl = "https://huggingface.co/sharky172/manga-light-colorizer/resolve/main/models/v6_generator.onnx",
            fileName = "manga-light-v6-generator.onnx",
            expectedSizeBytes = 300_318_868L,
            sha256 = "48284fcf0b7a606270702630f559af88eecf95bc6cdec1ff8bce8663d12b4bb6",
            license = "CC-BY-NC-SA-4.0 (sharky172)",
            version = "v6-sam-gan",
            minRamGb = 8,
            adapterType = SharedAdapterType.MANGA_LIGHT_V6_SAM,
            inputName = "L_bw",
            outputName = "rgb_pred",
            defaultLongSide = 512,
            fixedSquareSize = true,
            supportsHints = false,
            supportsReference = false,
            androidExecutionNote = "Flagship Android devices (8GB+ RAM)",
            primaryFileSizeBytes = 191_335_312L,
            auxiliaryFiles = listOf(
                SharedModelComponentFile(
                    downloadUrl = "https://huggingface.co/sharky172/manga-light-colorizer/resolve/main/models/v6_sam_encoder.onnx",
                    fileName = "manga-light-v6-sam-encoder.onnx",
                    expectedSizeBytes = 108_983_556L,
                    sha256 = "97c4cad5814e1fb12c13d1b23d3969dd9e2fce92d818539fe7db575140333a34"
                )
            )
        ),
        SharedModelSpec(
            id = "ddcolor_artistic_large_512",
            name = "DDColor Artistic (Large Dual-Decoder)",
            repoUrl = "https://huggingface.co/irhamtri/ddcolor-onnx",
            tier = SharedColorizationTier.HIGH_QUALITY,
            formatLabel = "ONNX Mixed (ConvNeXt-L Artistic)",
            architecture = "DDColor-Large Artistic",
            bestFor = "Comics / Manhua / Fantasy Illustrations",
            description = "ConvNeXt-Large DDColor for expressive comic/illustration palettes (447.9 MB).",
            downloadUrl = "https://huggingface.co/irhamtri/ddcolor-onnx/resolve/main/ddcolor-artistic-512-mixed.onnx",
            fileName = "ddcolor-artistic-512-mixed.onnx",
            expectedSizeBytes = 469_647_497L,
            sha256 = "57976ad3000f7028a63b0cdef433a369e8dadbaee93af48db510923e1d83c808",
            license = "Apache-2.0 (piddnad/DDColor)",
            version = "ddcolor-artistic-L",
            minRamGb = 8,
            adapterType = SharedAdapterType.DDCOLOR_LAB_RGB_TO_AB,
            inputName = "input",
            outputName = "output",
            defaultLongSide = 512,
            fixedSquareSize = true,
            supportsHints = false,
            supportsReference = false,
            androidExecutionNote = "Heavyweight (~448 MB): flagship Android or Desktop",
            abScale = 1.05f,
            abMaxChroma = 54f,
            abFaintThreshold = 8f
        ),
        SharedModelSpec(
            id = "ddcolor_paper_large_512",
            name = "DDColor Paper (Large Natural)",
            repoUrl = "https://huggingface.co/irhamtri/ddcolor-onnx",
            tier = SharedColorizationTier.HIGH_QUALITY,
            formatLabel = "ONNX Mixed (ConvNeXt-L Paper)",
            architecture = "DDColor-Large Paper",
            bestFor = "Painterly Manhua / Webtoon Backgrounds",
            description = "Official ICCV 2023 DDColor-L natural palette dual-decoder (447.9 MB).",
            downloadUrl = "https://huggingface.co/irhamtri/ddcolor-onnx/resolve/main/ddcolor-paper-512-mixed.onnx",
            fileName = "ddcolor-paper-512-mixed.onnx",
            expectedSizeBytes = 469_662_620L,
            sha256 = "e527ae2b15e1101dfa12e1f8261af322d9ce531ea0b9a4cfcf291b9293e83a0a",
            license = "Apache-2.0 (piddnad/DDColor)",
            version = "ddcolor-paper-L",
            minRamGb = 8,
            adapterType = SharedAdapterType.DDCOLOR_LAB_RGB_TO_AB,
            inputName = "input",
            outputName = "output",
            defaultLongSide = 512,
            fixedSquareSize = true,
            supportsHints = false,
            supportsReference = false,
            androidExecutionNote = "Heavyweight (~448 MB): flagship Android or Desktop",
            abScale = 0.95f,
            abMaxChroma = 54f,
            abFaintThreshold = 10f
        ),
        SharedModelSpec(
            id = "manga_colorization_v2_fp32",
            name = "Manga Colorization v2 (FP32)",
            repoUrl = "https://huggingface.co/ifritraen/manga-colorization-v2-fp32",
            tier = SharedColorizationTier.BALANCED,
            formatLabel = "ONNX FP32",
            architecture = "MangaColorV2 Generator",
            bestFor = "Full-Precision Manga / Hint Adherence",
            description = "Full 32-bit float ONNX export of manga-colorization-v2 (117.3 MB).",
            downloadUrl = "https://huggingface.co/ifritraen/manga-colorization-v2-fp32/resolve/main/manga_colorization_v2_fp32.onnx",
            fileName = "manga_colorization_v2_fp32.onnx",
            expectedSizeBytes = 122_961_127L,
            sha256 = "268f8d2ae0333eaf687132e68a6ba83fe0e740e8fd952b325c4660f103757b29",
            license = "Apache-2.0 (qweasdd / ifritraen)",
            version = "v2-fp32",
            minRamGb = 4,
            adapterType = SharedAdapterType.SKETCH_AND_HINTS_0_1,
            inputName = "input",
            outputName = "rgb",
            defaultLongSide = 576,
            supportsHints = true,
            supportsReference = true,
            androidExecutionNote = "Android CPU / NNAPI FP32"
        ),
        SharedModelSpec(
            id = "colorunet_manga_61m_ref",
            name = "ColorUNet-Manga-61M (Reference-Guided)",
            repoUrl = "https://huggingface.co/PianoNic/ColorUNet-Manga-61M",
            tier = SharedColorizationTier.HIGH_QUALITY,
            formatLabel = "ONNX FP16 (Ref + UNet)",
            architecture = "ConvNeXt-Tiny RefEncoder + UNet (61M)",
            bestFor = "Consistent Character Colors from Cover / Ref",
            description = "61M ConvNeXt-Tiny UNet with cover reference encoder (116.7 MB across 3 files).",
            downloadUrl = "https://huggingface.co/PianoNic/ColorUNet-Manga-61M/resolve/main/onnx/colorizer-ref-fp16.onnx",
            fileName = "colorizer-ref-fp16.onnx",
            expectedSizeBytes = 122_346_519L,
            sha256 = "c8014245e7554be78849da3013dbf6c1d4603bce2acc4b873e061a46bb91f44e",
            license = "MIT (PianoNic/ColorUNet-Manga)",
            version = "61M-ref-fp16",
            minRamGb = 4,
            adapterType = SharedAdapterType.COLORUNET_REF_GUIDED,
            inputName = "gray",
            outputName = "rgb",
            defaultLongSide = 768,
            supportsHints = false,
            supportsReference = true,
            androidExecutionNote = "Android 4GB+ RAM (CPU / NNAPI)",
            modelSubdir = "colorunet_manga_61m_ref",
            primaryFileSizeBytes = 66_122_218L,
            auxiliaryFiles = listOf(
                SharedModelComponentFile(
                    downloadUrl = "https://huggingface.co/PianoNic/ColorUNet-Manga-61M/resolve/main/onnx/ref-encoder-fp16.onnx",
                    fileName = "ref-encoder-fp16.onnx",
                    expectedSizeBytes = 56_158_765L,
                    sha256 = "bde42069e084eb6991ddf9dc0e6782dffc9b2c2b8239bb718663a120b5049a18"
                ),
                SharedModelComponentFile(
                    downloadUrl = "https://huggingface.co/PianoNic/ColorUNet-Manga-61M/resolve/main/onnx/null-tokens.bin",
                    fileName = "null-tokens.bin",
                    expectedSizeBytes = 65_536L,
                    sha256 = "37523a2703eb1fdf9e2a78c0df34314a39cfb3d0cb737aea8c9075fb6317c402"
                )
            )
        ),
        SharedModelSpec(
            id = "sana_manga_coloring_int8",
            name = "Sana Manga Coloring (600M DiT INT8)",
            repoUrl = "https://huggingface.co/masterofaudio2077/sana-manga-coloring-onnx-int8",
            tier = SharedColorizationTier.HIGH_QUALITY,
            formatLabel = "ONNX INT8 Diffusion Transformer (20-step)",
            architecture = "Sana 600M DiT + VAE (5 ONNX stages)",
            bestFor = "Studio-Grade Manga Shading, Mood & Lighting (Flagship 8GB+ / PC)",
            description = "600M-parameter Diffusion Transformer trained on real manga pages (~2.51 GiB download across 7 files, requires high RAM).",
            downloadUrl = "https://huggingface.co/masterofaudio2077/sana-manga-coloring-onnx-int8/resolve/main/blocks.onnx",
            fileName = "blocks.onnx",
            expectedSizeBytes = 2_700_453_130L,
            sha256 = "a8d97706ad9dfdb57e3f3b72f31cad64fa2fa303faaa5682a848105c6ae2477a",
            license = "Apache-2.0 (masterofaudio2077 / Sana)",
            version = "sana-600m-int8",
            minRamGb = 8,
            adapterType = SharedAdapterType.SANA_DIFFUSION_INT8,
            inputName = "bw",
            outputName = "rgb",
            defaultLongSide = 512,
            supportsHints = false,
            supportsReference = false,
            androidExecutionNote = "Very large (~2.51 GiB): best on 8GB+ devices or Desktop",
            modelSubdir = "sana_manga_coloring_int8",
            primaryFileSizeBytes = 1_377_207_205L,
            auxiliaryFiles = listOf(
                SharedModelComponentFile(
                    downloadUrl = "https://huggingface.co/masterofaudio2077/sana-manga-coloring-onnx-int8/resolve/main/encode.onnx",
                    fileName = "encode.onnx",
                    expectedSizeBytes = 1_684_246L,
                    sha256 = "36406fa7e566523132c909d2c2227b9889d5773ae14db551f1276c490e33a8ad"
                ),
                SharedModelComponentFile(
                    downloadUrl = "https://huggingface.co/masterofaudio2077/sana-manga-coloring-onnx-int8/resolve/main/encode.onnx.data",
                    fileName = "encode.onnx.data",
                    expectedSizeBytes = 619_772_608L,
                    sha256 = "c07cdc3be569c456351fbcc8daef4621bfd8a71fac8f4a27eca6693022841422"
                ),
                SharedModelComponentFile(
                    downloadUrl = "https://huggingface.co/masterofaudio2077/sana-manga-coloring-onnx-int8/resolve/main/head.onnx",
                    fileName = "head.onnx",
                    expectedSizeBytes = 63_090_112L,
                    sha256 = "341859d3ae92965ea753410e789227b77c12b1a078b134e96a91179b0f04c5d5"
                ),
                SharedModelComponentFile(
                    downloadUrl = "https://huggingface.co/masterofaudio2077/sana-manga-coloring-onnx-int8/resolve/main/out.onnx",
                    fileName = "out.onnx",
                    expectedSizeBytes = 153_479L,
                    sha256 = "cbed3ec81262bbff1aa8c7ea103087db4a4238194821c99a0f3501cf5ba93317"
                ),
                SharedModelComponentFile(
                    downloadUrl = "https://huggingface.co/masterofaudio2077/sana-manga-coloring-onnx-int8/resolve/main/decode.onnx",
                    fileName = "decode.onnx",
                    expectedSizeBytes = 1_652_808L,
                    sha256 = "2e5efe4f86ffea2bce1cd36e7141644a713f735ac0f6ff0f37797801be992a53"
                ),
                SharedModelComponentFile(
                    downloadUrl = "https://huggingface.co/masterofaudio2077/sana-manga-coloring-onnx-int8/resolve/main/decode.onnx.data",
                    fileName = "decode.onnx.data",
                    expectedSizeBytes = 636_892_672L,
                    sha256 = "2774d47d643e4c0c4ca7088c723e264c1e5332cf87134e65ca3284a08847fc58"
                )
            )
        )
    )

    fun getSpec(modelId: String): SharedModelSpec =
        models.find { it.id == modelId } ?: models.first()
}
