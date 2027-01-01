package com.margacis2.kotatsu.ai.colorization

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

class ColorizationModelManager(
    appRootDir: File = File(System.getProperty("user.home"), ".kotatsu-desktop.fork")
) {
    private val modelsDir = File(appRootDir, "colorization_models").apply { mkdirs() }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val client = com.margacis2.kotatsu.NetworkConfig.sharedBaseClient.newBuilder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    val availableModels: List<ColorizationModelSpec> = listOf(
        ColorizationModelSpec(
            id = "mini_unet_mobilenet_v3",
            name = "Mini-UNet MobileNetV3 (v3.0)",
            repoUrl = "https://huggingface.co/User-2468/mini-unet-colorizer",
            tier = ColorizationModelTier.LIGHTWEIGHT,
            formatLabel = "ONNX FP32 (MobileNetV3)",
            architecture = "MobileNetV3 UNet (4M)",
            bestFor = "Ultra-fast CPU / Low-RAM / Clean Ink",
            description = "Ultra-lightweight 4M-parameter CIELAB UNet (15.3 MB). Keeps exact original lightness/line art while predicting plausible natural color in ~200ms on CPU.",
            downloadUrl = "https://huggingface.co/User-2468/mini-unet-colorizer/resolve/main/colorizer.onnx",
            fileName = "mini-unet-colorizer-v3.onnx",
            expectedSizeBytes = 16_039_257L,
            sha256 = "911fb777328fcfbeeb89cc25dca70092cf2de4686ede1edd44a8ccebc89ea341",
            license = "Unlicense (User-2468/mini-unet-colorizer)",
            version = "v3.0",
            minRamGb = 1,
            adapterType = ColorizationAdapterType.LAB_L_MINUS1_1_TO_AB,
            inputName = "L",
            outputName = "ab",
            defaultLongSide = 256,
            alignmentMultiple = 32,
            fixedSquareSize = true,
            supportsHints = false,
            supportsReference = false
        ),
        ColorizationModelSpec(
            id = "manga_colorizer_v2_int8",
            name = "Manga Colorizer v2 (INT8)",
            repoUrl = "https://huggingface.co/lookx2/manga-colorization",
            tier = ColorizationModelTier.LIGHTWEIGHT,
            formatLabel = "ONNX INT8 (opset 17)",
            architecture = "MangaColorV2 Generator",
            bestFor = "Manga / Manhwa / Color Hints",
            description = "Fast quantized INT8 ONNX model converted from qweasdd/manga-colorization-v2. Best for low-RAM CPUs and fast browsing (~3s/page).",
            downloadUrl = "https://huggingface.co/lookx2/manga-colorization/resolve/main/manga-colorizer-int8.onnx",
            fileName = "manga-colorizer-int8.onnx",
            expectedSizeBytes = 32_536_990L,
            sha256 = "cbf5f19c289107f37de2add52b03c6ed713800a33ac2baf80ad3188c22c152f3",
            license = "MIT (qweasdd/manga-colorization-v2)",
            version = "v2-int8",
            minRamGb = 2,
            adapterType = ColorizationAdapterType.SKETCH_AND_HINTS_MINUS1_1,
            inputName = "sketch_and_hints",
            outputName = "rgb",
            defaultLongSide = 576,
            supportsHints = true,
            supportsReference = true
        ),
        ColorizationModelSpec(
            id = "manga_colorization_v2_fp16",
            name = "Manga Colorization v2 (FP16)",
            repoUrl = "https://huggingface.co/Faridzar/manga-colorization-v2-onnx",
            tier = ColorizationModelTier.BALANCED,
            formatLabel = "ONNX FP16",
            architecture = "MangaColorV2 Generator",
            bestFor = "Anime Manga / Expressive Styles & Hints",
            description = "Half-precision FP16 export of manga-colorization-v2 with richer tonal gradients and 5-channel color hints.",
            downloadUrl = "https://huggingface.co/Faridzar/manga-colorization-v2-onnx/resolve/main/manga-colorize-fp16.onnx",
            fileName = "manga-colorize-fp16.onnx",
            expectedSizeBytes = 61_650_260L,
            sha256 = "39660d0047ea6f1a0ddee6aa89054997f95ea566f4d56ff762f66dbcf1a1a7ef",
            license = "MIT (qweasdd/manga-colorization-v2)",
            version = "v2-fp16",
            minRamGb = 4,
            adapterType = ColorizationAdapterType.SKETCH_AND_HINTS_0_1,
            inputName = "input",
            outputName = "rgb",
            defaultLongSide = 576,
            supportsHints = true,
            supportsReference = true
        ),
        ColorizationModelSpec(
            id = "manga_colorization_v2_f16s",
            name = "Manga Colorization v2 (FP16-Safe)",
            repoUrl = "https://huggingface.co/Faridzar/manga-colorization-v2-onnx",
            tier = ColorizationModelTier.BALANCED,
            formatLabel = "ONNX FP16 (FP32-safe accum)",
            architecture = "MangaColorV2 Generator",
            bestFor = "Stable CPU FP16 Manga Colorization",
            description = "FP16 weights with FP32 accumulation nodes for maximum CPU numerical stability across hardware.",
            downloadUrl = "https://huggingface.co/Faridzar/manga-colorization-v2-onnx/resolve/main/manga-colorize-f16s.onnx",
            fileName = "manga-colorize-f16s.onnx",
            expectedSizeBytes = 61_712_454L,
            sha256 = "c7383a3ae181d863e0df7ac8a53bbdb2b889e1df44c5a91ced14ba5f3ced483d",
            license = "MIT (qweasdd/manga-colorization-v2)",
            version = "v2-f16s",
            minRamGb = 4,
            adapterType = ColorizationAdapterType.SKETCH_AND_HINTS_0_1,
            inputName = "input",
            outputName = "rgb",
            defaultLongSide = 576,
            supportsHints = true,
            supportsReference = true
        ),
        ColorizationModelSpec(
            id = "colorunet_manga_61m_fp16",
            name = "ColorUNet-Manga-61M (FP16)",
            repoUrl = "https://huggingface.co/PianoNic/ColorUNet-Manga-61M",
            tier = ColorizationModelTier.BALANCED,
            formatLabel = "ONNX FP16 (ConvNeXt-UNet)",
            architecture = "ConvNeXt-Tiny UNet (61M)",
            bestFor = "Screentone Manga / Manhwa Clean Ink",
            description = "61M-parameter ConvNeXt-Tiny U-Net trained directly on MangaDex color pages. Preserves pixel-exact lightness & screentones.",
            downloadUrl = "https://huggingface.co/PianoNic/ColorUNet-Manga-61M/resolve/main/onnx/colorizer-fp16.onnx",
            fileName = "colorizer-fp16.onnx",
            expectedSizeBytes = 66_146_262L,
            sha256 = "6635a423146e10d3e253fd15c118b187c159a7916fa29b8c2c49ccc1c472a552",
            license = "MIT (PianoNic/ColorUNet-Manga)",
            version = "61M-fp16",
            minRamGb = 4,
            adapterType = ColorizationAdapterType.COLORUNET_GRAY_SMALL,
            inputName = "gray",
            outputName = "rgb",
            defaultLongSide = 768,
            supportsHints = false,
            supportsReference = false
        ),
        ColorizationModelSpec(
            id = "ddcolor_tiny_512",
            name = "DDColor-Tiny (Dual-Decoder)",
            repoUrl = "https://huggingface.co/irhamtri/ddcolor-onnx",
            tier = ColorizationModelTier.BALANCED,
            formatLabel = "ONNX Mixed (ConvNeXt-T)",
            architecture = "DDColor-Tiny Dual-Decoder",
            bestFor = "Manhwa / Manhua / Webtoon & Illustrations",
            description = "ICCV 2023 Dual-Decoder Transformer+ConvNeXt colorizer in CIELAB. Keeps exact original luminance while painting cohesive, vivid multi-region color.",
            downloadUrl = "https://huggingface.co/irhamtri/ddcolor-onnx/resolve/main/ddcolor-tiny-512-mixed.onnx",
            fileName = "ddcolor-tiny-512-mixed.onnx",
            expectedSizeBytes = 122_952_682L,
            sha256 = "9b1cdc6b006d8802433349f7eebe16ac2a3f86f52d050d6ca5d8abd91c1b1a60",
            license = "Apache-2.0 (piddnad/DDColor)",
            version = "ddcolor-tiny-512",
            minRamGb = 4,
            adapterType = ColorizationAdapterType.DDCOLOR_LAB_RGB_TO_AB,
            inputName = "input",
            outputName = "output",
            defaultLongSide = 512,
            fixedSquareSize = true,
            supportsHints = false,
            supportsReference = false,
            abScale = 0.85f,
            abMaxChroma = 45f,
            abFaintThreshold = 10f
        ),
        ColorizationModelSpec(
            id = "colorunet_manga_61m_fp32",
            name = "ColorUNet-Manga-61M (FP32)",
            repoUrl = "https://huggingface.co/PianoNic/ColorUNet-Manga-61M",
            tier = ColorizationModelTier.HIGH_QUALITY,
            formatLabel = "ONNX FP32 (ConvNeXt-UNet)",
            architecture = "ConvNeXt-Tiny UNet (61M)",
            bestFor = "High-Res Manga / Fine Screentones",
            description = "Full-precision 32-bit ConvNeXt-UNet (768px) for highest fidelity colorization and fine screentone retention.",
            downloadUrl = "https://huggingface.co/PianoNic/ColorUNet-Manga-61M/resolve/main/onnx/colorizer-fp32.onnx",
            fileName = "colorizer-fp32.onnx",
            expectedSizeBytes = 132_059_210L,
            sha256 = "d05488e894996d2233905da83216cbd260d8b4f31a9b772e20eaa6dcd8c20328",
            license = "MIT (PianoNic/ColorUNet-Manga)",
            version = "61M-fp32",
            minRamGb = 8,
            adapterType = ColorizationAdapterType.COLORUNET_GRAY_SMALL,
            inputName = "gray",
            outputName = "rgb",
            defaultLongSide = 768,
            supportsHints = false,
            supportsReference = false
        ),
        ColorizationModelSpec(
            id = "manga_light_colorizer_v6",
            name = "Manga Light Colorizer v6 (GAN)",
            repoUrl = "https://huggingface.co/sharky172/manga-light-colorizer",
            tier = ColorizationModelTier.HIGH_QUALITY,
            formatLabel = "ONNX FP32 (FastViT-UNet GAN)",
            architecture = "FastViT-SA36 + UNet V6 GAN",
            bestFor = "Manga / Anime Character Lighting & Cel Look",
            description = "FastViT-SA36 GAN generator tuned specifically for Japanese manga and anime lighting contrast without needing a heavy PyTorch stack.",
            downloadUrl = "https://huggingface.co/sharky172/manga-light-colorizer/resolve/main/models/v6_generator.onnx",
            fileName = "manga-light-v6-generator.onnx",
            expectedSizeBytes = 191_335_312L,
            sha256 = "48284fcf0b7a606270702630f559af88eecf95bc6cdec1ff8bce8663d12b4bb6",
            license = "CC-BY-NC-SA-4.0 (sharky172)",
            version = "v6-gan",
            minRamGb = 8,
            adapterType = ColorizationAdapterType.MANGA_LIGHT_V6_GAN,
            inputName = "L_bw",
            outputName = "rgb_pred",
            defaultLongSide = 512,
            fixedSquareSize = true,
            supportsHints = false,
            supportsReference = false
        ),
        ColorizationModelSpec(
            id = "manga_light_colorizer_v6_sam",
            name = "Manga Light Colorizer v6 + SAM 2.1",
            repoUrl = "https://huggingface.co/sharky172/manga-light-colorizer",
            tier = ColorizationModelTier.HIGH_QUALITY,
            formatLabel = "ONNX FP32 (SAM 2.1 + FastViT-UNet GAN)",
            architecture = "SAM 2.1 Semantic + FastViT-SA36 GAN",
            bestFor = "Best Manga Colorization (Semantic Boundaries + Lighting)",
            description = "Full DualSemanticSAM pipeline combining SAM 2.1 encoder (103.9 MB) with FastViT-SA36 UNet v6 generator (reuses existing 182.5 MB generator if already downloaded).",
            downloadUrl = "https://huggingface.co/sharky172/manga-light-colorizer/resolve/main/models/v6_generator.onnx",
            fileName = "manga-light-v6-generator.onnx",
            expectedSizeBytes = 300_318_868L,
            sha256 = "48284fcf0b7a606270702630f559af88eecf95bc6cdec1ff8bce8663d12b4bb6",
            license = "CC-BY-NC-SA-4.0 (sharky172)",
            version = "v6-sam-gan",
            minRamGb = 8,
            adapterType = ColorizationAdapterType.MANGA_LIGHT_V6_SAM,
            inputName = "L_bw",
            outputName = "rgb_pred",
            defaultLongSide = 512,
            fixedSquareSize = true,
            supportsHints = false,
            supportsReference = false,
            primaryFileSizeBytes = 191_335_312L,
            auxiliaryFiles = listOf(
                ModelComponentFile(
                    downloadUrl = "https://huggingface.co/sharky172/manga-light-colorizer/resolve/main/models/v6_sam_encoder.onnx",
                    fileName = "manga-light-v6-sam-encoder.onnx",
                    expectedSizeBytes = 108_983_556L,
                    sha256 = "97c4cad5814e1fb12c13d1b23d3969dd9e2fce92d818539fe7db575140333a34"
                )
            )
        ),
        ColorizationModelSpec(
            id = "ddcolor_artistic_large_512",
            name = "DDColor Artistic (Large Dual-Decoder)",
            repoUrl = "https://huggingface.co/irhamtri/ddcolor-onnx",
            tier = ColorizationModelTier.HIGH_QUALITY,
            formatLabel = "ONNX Mixed (ConvNeXt-L Artistic)",
            architecture = "DDColor-Large Artistic",
            bestFor = "Comics / Manhua / Fantasy Illustrations",
            description = "ConvNeXt-Large DDColor trained on artistic drawings & paintings — tuned to avoid washed-out tints and deliver expressive comic/illustration palettes.",
            downloadUrl = "https://huggingface.co/irhamtri/ddcolor-onnx/resolve/main/ddcolor-artistic-512-mixed.onnx",
            fileName = "ddcolor-artistic-512-mixed.onnx",
            expectedSizeBytes = 469_647_497L,
            sha256 = "57976ad3000f7028a63b0cdef433a369e8dadbaee93af48db510923e1d83c808",
            license = "Apache-2.0 (piddnad/DDColor)",
            version = "ddcolor-artistic-L",
            minRamGb = 8,
            adapterType = ColorizationAdapterType.DDCOLOR_LAB_RGB_TO_AB,
            inputName = "input",
            outputName = "output",
            defaultLongSide = 512,
            fixedSquareSize = true,
            supportsHints = false,
            supportsReference = false,
            abScale = 1.05f,
            abMaxChroma = 54f,
            abFaintThreshold = 8f
        ),
        ColorizationModelSpec(
            id = "ddcolor_paper_large_512",
            name = "DDColor Paper (Large Natural)",
            repoUrl = "https://huggingface.co/irhamtri/ddcolor-onnx",
            tier = ColorizationModelTier.HIGH_QUALITY,
            formatLabel = "ONNX Mixed (ConvNeXt-L Paper)",
            architecture = "DDColor-Large Paper",
            bestFor = "Painterly Manhua / Webtoon Backgrounds",
            description = "Official ICCV 2023 DDColor-L natural palette dual-decoder producing realistic environmental colors, skies & foliage on painted manhua/comics.",
            downloadUrl = "https://huggingface.co/irhamtri/ddcolor-onnx/resolve/main/ddcolor-paper-512-mixed.onnx",
            fileName = "ddcolor-paper-512-mixed.onnx",
            expectedSizeBytes = 469_662_620L,
            sha256 = "e527ae2b15e1101dfa12e1f8261af322d9ce531ea0b9a4cfcf291b9293e83a0a",
            license = "Apache-2.0 (piddnad/DDColor)",
            version = "ddcolor-paper-L",
            minRamGb = 8,
            adapterType = ColorizationAdapterType.DDCOLOR_LAB_RGB_TO_AB,
            inputName = "input",
            outputName = "output",
            defaultLongSide = 512,
            fixedSquareSize = true,
            supportsHints = false,
            supportsReference = false,
            abScale = 0.95f,
            abMaxChroma = 54f,
            abFaintThreshold = 10f
        ),
        ColorizationModelSpec(
            id = "manga_colorization_v2_fp32",
            name = "Manga Colorization v2 (FP32)",
            repoUrl = "https://huggingface.co/ifritraen/manga-colorization-v2-fp32",
            tier = ColorizationModelTier.BALANCED,
            formatLabel = "ONNX FP32",
            architecture = "MangaColorV2 Generator",
            bestFor = "Full-Precision Manga / Hint Adherence",
            description = "Full 32-bit float ONNX export of manga-colorization-v2 (117.3 MB). Eliminates FP16/INT8 quantization drift while supporting style hints.",
            downloadUrl = "https://huggingface.co/ifritraen/manga-colorization-v2-fp32/resolve/main/manga_colorization_v2_fp32.onnx",
            fileName = "manga_colorization_v2_fp32.onnx",
            expectedSizeBytes = 122_961_127L,
            sha256 = "268f8d2ae0333eaf687132e68a6ba83fe0e740e8fd952b325c4660f103757b29",
            license = "Apache-2.0 (qweasdd / ifritraen)",
            version = "v2-fp32",
            minRamGb = 4,
            adapterType = ColorizationAdapterType.SKETCH_AND_HINTS_0_1,
            inputName = "input",
            outputName = "rgb",
            defaultLongSide = 576,
            supportsHints = true,
            supportsReference = true
        ),
        ColorizationModelSpec(
            id = "colorunet_manga_61m_ref",
            name = "ColorUNet-Manga-61M (Reference-Guided)",
            repoUrl = "https://huggingface.co/PianoNic/ColorUNet-Manga-61M",
            tier = ColorizationModelTier.HIGH_QUALITY,
            formatLabel = "ONNX FP16 (Dual Cover-Encoder + UNet)",
            architecture = "ConvNeXt-Tiny RefEncoder + UNet (61M)",
            bestFor = "Consistent Character Colors from Cover / Ref",
            description = "61M ConvNeXt-Tiny UNet paired with a neural cover reference encoder (116.7 MB across 3 files). Transfers character/scene colors from your reference image or cover.",
            downloadUrl = "https://huggingface.co/PianoNic/ColorUNet-Manga-61M/resolve/main/onnx/colorizer-ref-fp16.onnx",
            fileName = "colorizer-ref-fp16.onnx",
            expectedSizeBytes = 122_346_519L,
            sha256 = "c8014245e7554be78849da3013dbf6c1d4603bce2acc4b873e061a46bb91f44e",
            license = "MIT (PianoNic/ColorUNet-Manga)",
            version = "61M-ref-fp16",
            minRamGb = 4,
            adapterType = ColorizationAdapterType.COLORUNET_REF_GUIDED,
            inputName = "gray",
            outputName = "rgb",
            defaultLongSide = 768,
            supportsHints = false,
            supportsReference = true,
            modelSubdir = "colorunet_manga_61m_ref",
            primaryFileSizeBytes = 66_122_218L,
            auxiliaryFiles = listOf(
                ModelComponentFile(
                    downloadUrl = "https://huggingface.co/PianoNic/ColorUNet-Manga-61M/resolve/main/onnx/ref-encoder-fp16.onnx",
                    fileName = "ref-encoder-fp16.onnx",
                    expectedSizeBytes = 56_158_765L,
                    sha256 = "bde42069e084eb6991ddf9dc0e6782dffc9b2c2b8239bb718663a120b5049a18"
                ),
                ModelComponentFile(
                    downloadUrl = "https://huggingface.co/PianoNic/ColorUNet-Manga-61M/resolve/main/onnx/null-tokens.bin",
                    fileName = "null-tokens.bin",
                    expectedSizeBytes = 65_536L,
                    sha256 = "37523a2703eb1fdf9e2a78c0df34314a39cfb3d0cb737aea8c9075fb6317c402"
                )
            )
        ),
        ColorizationModelSpec(
            id = "sana_manga_coloring_int8",
            name = "Sana Manga Coloring (600M DiT INT8)",
            repoUrl = "https://huggingface.co/masterofaudio2077/sana-manga-coloring-onnx-int8",
            tier = ColorizationModelTier.HIGH_QUALITY,
            formatLabel = "ONNX INT8 Diffusion Transformer (20-step)",
            architecture = "Sana 600M DiT + VAE (5 ONNX stages)",
            bestFor = "Studio-Grade Manga Shading, Mood & Lighting (CPU/RAM Heavy)",
            description = "600M-parameter Diffusion Transformer trained on ~60 GB of real manga pages (~2.51 GiB download across 7 files, ~4 GB peak RAM, ~35-45s/page on CPU with TeaCache). Steerable via Style & Preset tags.",
            downloadUrl = "https://huggingface.co/masterofaudio2077/sana-manga-coloring-onnx-int8/resolve/main/blocks.onnx",
            fileName = "blocks.onnx",
            expectedSizeBytes = 2_700_453_130L,
            sha256 = "a8d97706ad9dfdb57e3f3b72f31cad64fa2fa303faaa5682a848105c6ae2477a",
            license = "Apache-2.0 (masterofaudio2077 / Sana)",
            version = "sana-600m-int8",
            minRamGb = 8,
            gpuOptionalNote = "CPU ONNX INT8 + TeaCache (20 Euler steps)",
            adapterType = ColorizationAdapterType.SANA_DIFFUSION_INT8,
            inputName = "bw",
            outputName = "rgb",
            defaultLongSide = 512,
            supportsHints = false,
            supportsReference = false,
            modelSubdir = "sana_manga_coloring_int8",
            primaryFileSizeBytes = 1_377_207_205L,
            auxiliaryFiles = listOf(
                ModelComponentFile(
                    downloadUrl = "https://huggingface.co/masterofaudio2077/sana-manga-coloring-onnx-int8/resolve/main/encode.onnx",
                    fileName = "encode.onnx",
                    expectedSizeBytes = 1_684_246L,
                    sha256 = "36406fa7e566523132c909d2c2227b9889d5773ae14db551f1276c490e33a8ad"
                ),
                ModelComponentFile(
                    downloadUrl = "https://huggingface.co/masterofaudio2077/sana-manga-coloring-onnx-int8/resolve/main/encode.onnx.data",
                    fileName = "encode.onnx.data",
                    expectedSizeBytes = 619_772_608L,
                    sha256 = "c07cdc3be569c456351fbcc8daef4621bfd8a71fac8f4a27eca6693022841422"
                ),
                ModelComponentFile(
                    downloadUrl = "https://huggingface.co/masterofaudio2077/sana-manga-coloring-onnx-int8/resolve/main/head.onnx",
                    fileName = "head.onnx",
                    expectedSizeBytes = 63_090_112L,
                    sha256 = "341859d3ae92965ea753410e789227b77c12b1a078b134e96a91179b0f04c5d5"
                ),
                ModelComponentFile(
                    downloadUrl = "https://huggingface.co/masterofaudio2077/sana-manga-coloring-onnx-int8/resolve/main/out.onnx",
                    fileName = "out.onnx",
                    expectedSizeBytes = 153_479L,
                    sha256 = "cbed3ec81262bbff1aa8c7ea103087db4a4238194821c99a0f3501cf5ba93317"
                ),
                ModelComponentFile(
                    downloadUrl = "https://huggingface.co/masterofaudio2077/sana-manga-coloring-onnx-int8/resolve/main/decode.onnx",
                    fileName = "decode.onnx",
                    expectedSizeBytes = 1_652_808L,
                    sha256 = "2e5efe4f86ffea2bce1cd36e7141644a713f735ac0f6ff0f37797801be992a53"
                ),
                ModelComponentFile(
                    downloadUrl = "https://huggingface.co/masterofaudio2077/sana-manga-coloring-onnx-int8/resolve/main/decode.onnx.data",
                    fileName = "decode.onnx.data",
                    expectedSizeBytes = 636_892_672L,
                    sha256 = "2774d47d643e4c0c4ca7088c723e264c1e5332cf87134e65ca3284a08847fc58"
                )
            )
        )
    )

    private val _states = MutableStateFlow<Map<String, ModelDownloadState>>(
        availableModels.associate { spec ->
            val ready = isSpecReadyOnDisk(spec)
            val downloadedSoFar = computeDownloadedOrPartialBytes(spec)
            val hasAnyPart = spec.allFiles().any { comp ->
                val p = componentPartFile(spec, comp)
                p.exists() && p.length() > 0L
            } || (!ready && downloadedSoFar > 0L)
            val state = when {
                ready -> ModelDownloadState.Ready
                hasAnyPart -> ModelDownloadState.Paused(downloadedSoFar, spec.expectedSizeBytes)
                else -> ModelDownloadState.NotDownloaded
            }
            spec.id to state
        }
    )
    val states: StateFlow<Map<String, ModelDownloadState>> = _states.asStateFlow()

    private val activeJobs = mutableMapOf<String, Job>()
    private val pausedIds = mutableSetOf<String>()

    fun modelDir(spec: ColorizationModelSpec): File =
        if (spec.modelSubdir.isNotBlank()) File(modelsDir, spec.modelSubdir).apply { mkdirs() } else modelsDir

    fun modelFile(spec: ColorizationModelSpec): File = File(modelDir(spec), spec.fileName)
    private fun componentFile(spec: ColorizationModelSpec, comp: ModelComponentFile): File = File(modelDir(spec), comp.fileName)
    private fun componentPartFile(spec: ColorizationModelSpec, comp: ModelComponentFile): File = File(modelDir(spec), "${comp.fileName}.part")

    private fun isSpecReadyOnDisk(spec: ColorizationModelSpec): Boolean =
        spec.allFiles().all { comp ->
            val f = componentFile(spec, comp)
            f.exists() && f.length() == comp.expectedSizeBytes
        }

    private fun computeDownloadedOrPartialBytes(spec: ColorizationModelSpec): Long =
        spec.allFiles().sumOf { comp ->
            val f = componentFile(spec, comp)
            if (f.exists() && f.length() == comp.expectedSizeBytes) comp.expectedSizeBytes
            else {
                val p = componentPartFile(spec, comp)
                if (p.exists()) p.length() else 0L
            }
        }

    fun freeDiskSpaceBytes(): Long = modelsDir.usableSpace

    fun installedSizeBytes(modelId: String): Long {
        val spec = getSpec(modelId)
        return spec.allFiles().sumOf { comp ->
            val f = componentFile(spec, comp)
            if (f.exists()) f.length() else 0L
        }
    }

    fun recommendedModelId(): String {
        val physicalRamMb = runCatching {
            val osBean = java.lang.management.ManagementFactory.getOperatingSystemMXBean()
                as? com.sun.management.OperatingSystemMXBean
            (osBean?.totalMemorySize ?: 0L) / (1024L * 1024L)
        }.getOrDefault(0L)
        val effectiveRamMb = maxOf(physicalRamMb, Runtime.getRuntime().maxMemory() / (1024L * 1024L))
        val cores = Runtime.getRuntime().availableProcessors()
        return when {
            isModelReady("manga_light_colorizer_v6_sam") -> "manga_light_colorizer_v6_sam"
            effectiveRamMb >= 6000L && cores >= 4 -> "manga_light_colorizer_v6"
            cores >= 4 -> "manga_colorization_v2_fp16"
            else -> "manga_colorizer_v2_int8"
        }
    }

    fun getSpec(modelId: String): ColorizationModelSpec =
        availableModels.find { it.id == modelId } ?: availableModels.first()

    fun isModelReady(modelId: String): Boolean = isSpecReadyOnDisk(getSpec(modelId))

    fun verifyModelSha256(modelId: String): Result<String> = runCatching {
        val spec = getSpec(modelId)
        val components = spec.allFiles()
        var lastHash = ""
        components.forEach { comp ->
            val f = componentFile(spec, comp)
            require(f.exists()) { "Model file not found: ${comp.fileName}" }
            val actual = computeSha256(f)
            require(actual.equals(comp.sha256, ignoreCase = true)) {
                "SHA-256 mismatch for ${comp.fileName} (expected ${comp.sha256.take(12)}..., got ${actual.take(12)}...)"
            }
            lastHash = actual
        }
        _states.value = _states.value + (modelId to ModelDownloadState.Ready)
        if (components.size > 1) {
            "Verified all ${components.size} files (${lastHash.take(12)}...)"
        } else {
            "Verified SHA-256: ${lastHash.take(16)}..."
        }
    }

    fun startOrResumeDownload(modelId: String) {
        val spec = getSpec(modelId)
        if (isModelReady(modelId)) {
            _states.value = _states.value + (modelId to ModelDownloadState.Ready)
            return
        }
        val remainingNeeded = (spec.expectedSizeBytes - computeDownloadedOrPartialBytes(spec)).coerceAtLeast(0L)
        if (freeDiskSpaceBytes() < remainingNeeded + 50L * 1024L * 1024L) {
            _states.value = _states.value + (modelId to ModelDownloadState.Error("Insufficient disk space (${freeDiskSpaceBytes() / (1024 * 1024)} MB free)"))
            return
        }
        pausedIds.remove(modelId)
        activeJobs[modelId]?.cancel()

        activeJobs[modelId] = scope.launch {
            try {
                modelDir(spec).mkdirs()
                val components = spec.allFiles()
                var completedBytesOffset = 0L

                for (comp in components) {
                    val finalFile = componentFile(spec, comp)
                    val part = componentPartFile(spec, comp)

                    if (finalFile.exists() && finalFile.length() == comp.expectedSizeBytes) {
                        val existingSha = computeSha256(finalFile)
                        if (existingSha.equals(comp.sha256, ignoreCase = true)) {
                            completedBytesOffset += comp.expectedSizeBytes
                            _states.value = _states.value + (modelId to ModelDownloadState.Downloading(completedBytesOffset, spec.expectedSizeBytes))
                            continue
                        }
                        finalFile.delete()
                    }

                    var existingBytes = if (part.exists()) part.length() else 0L
                    val reqBuilder = Request.Builder().url(comp.downloadUrl)
                    if (existingBytes > 0L) {
                        reqBuilder.header("Range", "bytes=$existingBytes-")
                    }

                    client.newCall(reqBuilder.build()).execute().use { resp ->
                        if (resp.code == 416) {
                            part.delete()
                            existingBytes = 0L
                        } else if (!resp.isSuccessful && resp.code != 206) {
                            error("HTTP ${resp.code} downloading ${comp.fileName}")
                        }

                        val body = resp.body
                        val isAppend = resp.code == 206 && existingBytes > 0L
                        if (!isAppend) {
                            existingBytes = 0L
                            if (part.exists()) part.delete()
                        }

                        RandomAccessFile(part, "rw").use { raf ->
                            raf.seek(existingBytes)
                            body.byteStream().use { input ->
                                val buf = ByteArray(16 * 1024)
                                var downloadedThisFile = existingBytes
                                while (true) {
                                    if (modelId in pausedIds) {
                                        _states.value = _states.value + (
                                            modelId to ModelDownloadState.Paused(
                                                (completedBytesOffset + downloadedThisFile).coerceAtMost(spec.expectedSizeBytes),
                                                spec.expectedSizeBytes
                                            )
                                        )
                                        return@launch
                                    }
                                    ensureActive()
                                    val read = input.read(buf)
                                    if (read == -1) break
                                    raf.write(buf, 0, read)
                                    downloadedThisFile += read
                                    _states.value = _states.value + (
                                        modelId to ModelDownloadState.Downloading(
                                            (completedBytesOffset + downloadedThisFile).coerceAtMost(spec.expectedSizeBytes),
                                            spec.expectedSizeBytes
                                        )
                                    )
                                }
                            }
                        }
                    }

                    _states.value = _states.value + (modelId to ModelDownloadState.Verifying)
                    val actualSha = computeSha256(part)
                    if (!actualSha.equals(comp.sha256, ignoreCase = true)) {
                        part.delete()
                        error("SHA-256 mismatch for ${comp.fileName} (expected ${comp.sha256.take(12)}..., got ${actualSha.take(12)}...)")
                    }
                    if (finalFile.exists()) finalFile.delete()
                    if (!part.renameTo(finalFile)) {
                        part.copyTo(finalFile, overwrite = true)
                        part.delete()
                    }
                    completedBytesOffset += comp.expectedSizeBytes
                }

                _states.value = _states.value + (modelId to ModelDownloadState.Ready)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _states.value = _states.value + (modelId to ModelDownloadState.Error(e.message ?: "Download failed"))
            } finally {
                activeJobs.remove(modelId)
            }
        }
    }

    fun pauseDownload(modelId: String) {
        pausedIds.add(modelId)
        activeJobs[modelId]?.cancel()
        val spec = getSpec(modelId)
        _states.value = _states.value + (modelId to ModelDownloadState.Paused(
            computeDownloadedOrPartialBytes(spec),
            spec.expectedSizeBytes
        ))
    }

    fun cancelDownload(modelId: String) {
        pausedIds.add(modelId)
        activeJobs[modelId]?.cancel()
        val spec = getSpec(modelId)
        spec.allFiles().forEach { comp -> componentPartFile(spec, comp).delete() }
        val completed = computeDownloadedOrPartialBytes(spec)
        _states.value = _states.value + (modelId to when {
            isModelReady(modelId) -> ModelDownloadState.Ready
            completed > 0L -> ModelDownloadState.Paused(completed, spec.expectedSizeBytes)
            else -> ModelDownloadState.NotDownloaded
        })
    }

    fun deleteModel(modelId: String) {
        pausedIds.add(modelId)
        activeJobs[modelId]?.cancel()
        val spec = getSpec(modelId)
        val protectedPaths = availableModels
            .filter { it.id != modelId && isSpecReadyOnDisk(it) }
            .flatMap { other -> other.allFiles().map { componentFile(other, it).absolutePath } }
            .toSet()
        spec.allFiles().forEach { comp ->
            val target = componentFile(spec, comp)
            if (target.absolutePath !in protectedPaths) {
                target.delete()
            }
            componentPartFile(spec, comp).delete()
        }
        if (spec.modelSubdir.isNotBlank()) {
            val dir = modelDir(spec)
            if (dir.listFiles().isNullOrEmpty()) {
                dir.delete()
            }
        }
        _states.value = _states.value + (modelId to ModelDownloadState.NotDownloaded)
    }

    fun computeSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buf = ByteArray(32 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n == -1) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
