package com.margacis2.kotatsu.companion.core.translation

import kotlinx.serialization.Serializable

enum class SharedTranslationPurpose(val label: String, val subtitle: String) {
    TEXT_DETECTION("Text & Bubble Detection", "Finds speech bubbles, narration boxes, and free text/SFX"),
    OCR("Optical Character Recognition", "Extracts Japanese, Korean, Chinese, and English text"),
    TRANSLATION("Offline Translation", "Translates extracted dialogue offline (OPUS-MT → EN; M2M100 for 10+ languages)"),
    INPAINTING("Text Removal & Inpainting", "Cleanly erases original text while preserving art & bubble strokes")
}

enum class SharedTranslationTier(val label: String) {
    LIGHTWEIGHT("Lightweight"),
    BALANCED("Balanced"),
    HIGH_QUALITY("High Quality")
}

enum class SharedTranslationAdapterType {
    RTDETR_COMIC_BUBBLE,
    PPOCR_DB_DETECTOR,
    MANGA_OCR_VIT_KV,
    PPOCR_CTC_REC,
    OPUS_MT_MARIAN_INT8,
    MULTILINGUAL_SEQ2SEQ_INT8,
    LAMA_MANGA_SINGLE_INPUT
}

@Serializable
data class SharedTranslationComponentFile(
    val role: String,
    val downloadUrl: String,
    val fileName: String,
    val expectedSizeBytes: Long,
    val sha256: String
)

@Serializable
data class SharedTranslationModelSpec(
    val id: String,
    val name: String,
    val purpose: SharedTranslationPurpose,
    val tier: SharedTranslationTier,
    val adapterType: SharedTranslationAdapterType,
    val repoUrl: String,
    val formatLabel: String,
    val architecture: String,
    val supportedLanguages: String,
    val limitationsNote: String,
    val description: String,
    val license: String,
    val version: String,
    val minRamGb: Int,
    val modelSubdir: String,
    val expectedSizeBytes: Long,
    val components: List<SharedTranslationComponentFile>,
    val isDefault: Boolean = false,
    val padTokenId: Long = 0L,
    val decoderStartTokenId: Long = 0L,
    val eosTokenId: Long = 0L,
    val inputSize: Int = 640,
    val supportedAbis: List<String> = listOf("arm64-v8a", "armeabi-v7a", "amd64", "x86_64", "aarch64"),
    val supportedRuntime: String = "ONNX Runtime >= 1.16",
    val precisionLabel: String = if (formatLabel.contains("INT8", true)) "INT8" else if (formatLabel.contains("FP16", true)) "FP16" else "FP32",
    val supportedTargetCodes: List<String> = listOf("en"),
    val desktopRecommended: Boolean = false
) {
    fun estimatedMemoryMb(): Int =
        ((expectedSizeBytes / (1024L * 1024L)) * 2 + 160L).toInt().coerceAtLeast(180)
}

@Serializable
data class PcTranslateCapabilitiesDto(
    val available: Boolean = true,
    val engineName: String = "Kotatsu Translation Server",
    val version: String = "1.0",
    val supportsPageTranslation: Boolean = true,
    val supportsChapterBatch: Boolean = true,
    val supportsInpainting: Boolean = true,
    val supportedSourceLanguages: List<String> = listOf("ja", "ko", "zh", "zh-Hant", "en")
)

@Serializable
data class PcTranslatePageRequest(
    val mangaId: Long,
    val chapterId: Long,
    val pageIndex: Int,
    val pageSha256: String,
    val targetLanguage: String = "en",
    val sourceLanguageHint: String = "auto",
    val imageBase64: String,
    val imageWidth: Int,
    val imageHeight: Int,
    val contextLines: List<String> = emptyList(),
    val performInpainting: Boolean = true,
    val jobId: String = ""
)

@Serializable
data class PcTranslatedBlockDto(
    val index: Int,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val isBubble: Boolean = true,
    val isVertical: Boolean = false,
    val sourceLanguage: String = "ja",
    val sourceText: String = "",
    val translatedText: String = "",
    val confidence: Float = 0.9f
)

@Serializable
data class PcTranslatePageResponse(
    val success: Boolean,
    val detectedLanguage: String = "unknown",
    val imageWidth: Int = 0,
    val imageHeight: Int = 0,
    val blocks: List<PcTranslatedBlockDto> = emptyList(),
    val translatedImageBase64: String? = null,
    val inpaintedImageBase64: String? = null,
    val inpaintingApplied: Boolean = false,
    val providerName: String = "PC Backend",
    val processingMs: Long = 0L,
    val executionProvider: String = "",
    val errorMessage: String? = null
)

@Serializable
data class PcTranslateChapterRequest(
    val mangaId: Long,
    val chapterId: Long,
    val chapterTitle: String = "",
    val targetLanguage: String = "en",
    val sourceLanguageHint: String = "auto",
    val pageCount: Int
)

@Serializable
data class PcTranslateJobStatusDto(
    val jobId: String,
    val state: String, // QUEUED, RUNNING, COMPLETED, CANCELLED, FAILED
    val completedPages: Int = 0,
    val totalPages: Int = 0,
    val currentStage: String = "",
    val errorMessage: String? = null
)

object SharedTranslationCatalog {
    val models: List<SharedTranslationModelSpec> = listOf(
        // ==================== 1. TEXT & BUBBLE DETECTION ====================
        SharedTranslationModelSpec(
            id = "rtdetr_bubble_v4_small_int8",
            name = "Comic Bubble & Text Detector v4-S (INT8)",
            purpose = SharedTranslationPurpose.TEXT_DETECTION,
            tier = SharedTranslationTier.LIGHTWEIGHT,
            adapterType = SharedTranslationAdapterType.RTDETR_COMIC_BUBBLE,
            repoUrl = "https://huggingface.co/ogkalu/comic-text-and-bubble-detector",
            formatLabel = "ONNX INT8 (RT-DETR-v4-S)",
            architecture = "RT-DETR-v2 Small",
            supportedLanguages = "Language-agnostic (Manga, Manhwa, Manhua, Webtoon & Comics)",
            limitationsNote = "Detects speech bubbles, text blocks in bubbles, and free SFX text; vertical webtoons processed via overlapping slices.",
            description = "Fast 11.1 MB detector identifying speech bubbles, dialogue blocks, and free text outside bubbles.",
            license = "Apache-2.0 (ogkalu/comic-text-and-bubble-detector)",
            version = "v4-s-int8",
            minRamGb = 2,
            modelSubdir = "det_rtdetr_v4s",
            expectedSizeBytes = 11_120_765L,
            isDefault = true,
            inputSize = 640,
            components = listOf(
                SharedTranslationComponentFile(
                    role = "detector",
                    downloadUrl = "https://huggingface.co/ogkalu/comic-text-and-bubble-detector/resolve/main/detector-v4-s_int8.onnx",
                    fileName = "detector-v4-s_int8.onnx",
                    expectedSizeBytes = 11_120_765L,
                    sha256 = "5fe9e4f576e49d4e7e8b0e029d6d3cdc252abd4694113e1cae120e62c931ea79"
                )
            )
        ),
        SharedTranslationModelSpec(
            id = "ppocr_v3_mobile_det",
            name = "PP-OCRv3 Mobile Text Detector",
            purpose = SharedTranslationPurpose.TEXT_DETECTION,
            tier = SharedTranslationTier.LIGHTWEIGHT,
            adapterType = SharedTranslationAdapterType.PPOCR_DB_DETECTOR,
            repoUrl = "https://huggingface.co/monkt/paddleocr-onnx",
            formatLabel = "ONNX FP32 (DBNet Mobile v3)",
            architecture = "MobileNetV3 DBNet",
            supportedLanguages = "All scripts (Multilingual dense line detector)",
            limitationsNote = "Outputs tight line boxes & text probability map rather than speech bubble outer shapes; great as an ultra-light detector or intra-bubble line splitter.",
            description = "Ultra-light 2.4 MB dense text line detector for horizontal/vertical text strips and narration boxes.",
            license = "Apache-2.0 (PaddlePaddle / monkt)",
            version = "ppocr-v3",
            minRamGb = 1,
            modelSubdir = "det_ppocr_v3",
            expectedSizeBytes = 2_429_873L,
            inputSize = 960,
            components = listOf(
                SharedTranslationComponentFile(
                    role = "detector",
                    downloadUrl = "https://huggingface.co/monkt/paddleocr-onnx/resolve/main/detection/v3/det.onnx",
                    fileName = "det.onnx",
                    expectedSizeBytes = 2_429_873L,
                    sha256 = "ee40e80071ba3a320d4efda75f3e22047a7d049e9bf7bcaaf9daea23fc21b935"
                )
            )
        ),
        SharedTranslationModelSpec(
            id = "rtdetr_bubble_v2_int8",
            name = "Comic Bubble & Text Detector (RT-DETR INT8)",
            purpose = SharedTranslationPurpose.TEXT_DETECTION,
            tier = SharedTranslationTier.BALANCED,
            adapterType = SharedTranslationAdapterType.RTDETR_COMIC_BUBBLE,
            repoUrl = "https://huggingface.co/ogkalu/comic-text-and-bubble-detector",
            formatLabel = "ONNX INT8 (RT-DETR-v2 R50vd)",
            architecture = "RT-DETR-v2 R50vd",
            supportedLanguages = "Language-agnostic (Manga, Manhwa, Manhua, Webtoon & Comics)",
            limitationsNote = "Higher accuracy on dense free SFX text than v4-S (~4x larger download).",
            description = "Balanced 43.8 MB ResNet50vd RT-DETR detector trained on 11k manga, webtoon, and comic pages.",
            license = "Apache-2.0 (ogkalu/comic-text-and-bubble-detector)",
            version = "v2-int8",
            minRamGb = 3,
            modelSubdir = "det_rtdetr_v2",
            expectedSizeBytes = 43_838_857L,
            inputSize = 640,
            desktopRecommended = true,
            components = listOf(
                SharedTranslationComponentFile(
                    role = "detector",
                    downloadUrl = "https://huggingface.co/ogkalu/comic-text-and-bubble-detector/resolve/main/detector_int8.onnx",
                    fileName = "detector_int8.onnx",
                    expectedSizeBytes = 43_838_857L,
                    sha256 = "b5022ad46416b6fe4f88b0cc082cfd2ff5b1cfc624088c2f19879485493f5913"
                )
            )
        ),

        // ==================== 2. OCR MODELS (JA / KO / ZH / EN) ====================
        SharedTranslationModelSpec(
            id = "manga_ocr_kv_int8",
            name = "Manga-OCR Base INT8 + KV-Cache (Japanese)",
            purpose = SharedTranslationPurpose.OCR,
            tier = SharedTranslationTier.BALANCED,
            adapterType = SharedTranslationAdapterType.MANGA_OCR_VIT_KV,
            repoUrl = "https://huggingface.co/salasebas/manga-ocr-kv-cache-onnx",
            formatLabel = "ONNX INT8 (ViT + BERT KV-Cache)",
            architecture = "ViT Encoder + Cached BERT Decoder",
            supportedLanguages = "Japanese (Vertical & Horizontal, Kanji, Hiragana, Katakana, Furigana)",
            limitationsNote = "Trained specifically for Japanese manga bubbles; noisy hand-drawn SFX may yield lower confidence.",
            description = "Gold-standard Apache-2.0 Japanese manga OCR with KV-cache acceleration (~116.5 MB).",
            license = "Apache-2.0 (kha-white / onnx-community / salasebas)",
            version = "manga-ocr-kv-int8",
            minRamGb = 3,
            modelSubdir = "ocr_manga_ja",
            expectedSizeBytes = 116_543_105L,
            isDefault = true,
            padTokenId = 0L,
            decoderStartTokenId = 2L,
            eosTokenId = 3L,
            inputSize = 224,
            components = listOf(
                SharedTranslationComponentFile(
                    role = "encoder",
                    downloadUrl = "https://huggingface.co/onnx-community/manga-ocr-base-ONNX/resolve/main/onnx/encoder_model_int8.onnx",
                    fileName = "encoder_model_int8.onnx",
                    expectedSizeBytes = 86_967_767L,
                    sha256 = "ddd1af56963093795705fa38da6ce7e6567d1658e7c7359db7e13fcd37dbf279"
                ),
                SharedTranslationComponentFile(
                    role = "cross_kv",
                    downloadUrl = "https://huggingface.co/salasebas/manga-ocr-kv-cache-onnx/resolve/main/onnx/cross_kv_int8.onnx",
                    fileName = "cross_kv_int8.onnx",
                    expectedSizeBytes = 2_389_268L,
                    sha256 = "a62312b4e653d33e141520e1e9dd8963c9125f21b34148615a9ce9ea818d81da"
                ),
                SharedTranslationComponentFile(
                    role = "decoder_step",
                    downloadUrl = "https://huggingface.co/salasebas/manga-ocr-kv-cache-onnx/resolve/main/onnx/decoder_step_int8.onnx",
                    fileName = "decoder_step_int8.onnx",
                    expectedSizeBytes = 27_161_998L,
                    sha256 = "c0a6c8c8b14f8a5b7550b049e026d53bc2401c53c4ff7b883d6ac4d799701333"
                ),
                SharedTranslationComponentFile(
                    role = "vocab",
                    downloadUrl = "https://huggingface.co/kha-white/manga-ocr-base/resolve/main/vocab.txt",
                    fileName = "vocab.txt",
                    expectedSizeBytes = 24_072L,
                    sha256 = "344fbb6b8bf18c57839e924e2c9365434697e0227fac00b88bb4899b78aa594d"
                )
            )
        ),
        SharedTranslationModelSpec(
            id = "ppocr_v5_korean_mobile",
            name = "PP-OCRv5 Korean Mobile (Manhwa)",
            purpose = SharedTranslationPurpose.OCR,
            tier = SharedTranslationTier.LIGHTWEIGHT,
            adapterType = SharedTranslationAdapterType.PPOCR_CTC_REC,
            repoUrl = "https://huggingface.co/monkt/paddleocr-onnx",
            formatLabel = "ONNX FP32 (PP-OCRv5 Mobile CTC)",
            architecture = "PP-OCRv5 Mobile Rec (height=48)",
            supportedLanguages = "Korean (Hangul) + English",
            limitationsNote = "Best for horizontal Korean manhwa speech bubbles; highly stylized tilted SFX can lower accuracy.",
            description = "Compact 13.4 MB Korean Hangul + English OCR engine tuned for webtoon and manhwa lines.",
            license = "Apache-2.0 (PaddlePaddle / monkt)",
            version = "ppocr-v5-ko",
            minRamGb = 2,
            modelSubdir = "ocr_ppocr_ko",
            expectedSizeBytes = 13_448_703L,
            isDefault = true,
            inputSize = 48,
            components = listOf(
                SharedTranslationComponentFile(
                    role = "rec",
                    downloadUrl = "https://huggingface.co/monkt/paddleocr-onnx/resolve/main/languages/korean/rec.onnx",
                    fileName = "rec.onnx",
                    expectedSizeBytes = 13_401_252L,
                    sha256 = "322f140154c820fcb83c3d24cfe42c9ec70dd1a1834163306a7338136e4f1eaa"
                ),
                SharedTranslationComponentFile(
                    role = "dict",
                    downloadUrl = "https://huggingface.co/monkt/paddleocr-onnx/resolve/main/languages/korean/dict.txt",
                    fileName = "dict.txt",
                    expectedSizeBytes = 47_451L,
                    sha256 = "a88071c68c01707489baa79ebe0405b7beb5cca229f4fc94cc3ef992328802d7"
                )
            )
        ),
        SharedTranslationModelSpec(
            id = "ppocr_v5_cjk_server",
            name = "PP-OCRv5 Chinese & Japanese (Manhua / CJK)",
            purpose = SharedTranslationPurpose.OCR,
            tier = SharedTranslationTier.BALANCED,
            adapterType = SharedTranslationAdapterType.PPOCR_CTC_REC,
            repoUrl = "https://huggingface.co/monkt/paddleocr-onnx",
            formatLabel = "ONNX FP32 (PP-OCRv5 Server CTC)",
            architecture = "PP-OCRv5 Server Rec (18k+ glyphs)",
            supportedLanguages = "Simplified Chinese, Traditional Chinese, Japanese (Kanji/Kana), English",
            limitationsNote = "Processes line strips (vertical text is auto-rotated before recognition); for stylized Japanese furigana use Manga-OCR.",
            description = "Multilingual CJK OCR (84.5 MB, 18,383+ characters) supporting Chinese manhua, Japanese fallback, and English.",
            license = "Apache-2.0 (PaddlePaddle / monkt)",
            version = "ppocr-v5-cjk",
            minRamGb = 3,
            modelSubdir = "ocr_ppocr_cjk",
            expectedSizeBytes = 84_542_848L,
            isDefault = true,
            inputSize = 48,
            components = listOf(
                SharedTranslationComponentFile(
                    role = "rec",
                    downloadUrl = "https://huggingface.co/monkt/paddleocr-onnx/resolve/main/languages/chinese/rec.onnx",
                    fileName = "rec.onnx",
                    expectedSizeBytes = 84_468_836L,
                    sha256 = "26fa4f47060f58e25962b9af6beaee05c8182b90e026c4ecc6db165d9dfdc38a"
                ),
                SharedTranslationComponentFile(
                    role = "dict",
                    downloadUrl = "https://huggingface.co/monkt/paddleocr-onnx/resolve/main/languages/chinese/dict.txt",
                    fileName = "dict.txt",
                    expectedSizeBytes = 74_012L,
                    sha256 = "d1979e9f794c464c0d2e0b70a7fe14dd978e9dc644c0e71f14158cdf8342af1b"
                )
            )
        ),
        SharedTranslationModelSpec(
            id = "ppocr_v5_english_mobile",
            name = "PP-OCRv5 English Mobile",
            purpose = SharedTranslationPurpose.OCR,
            tier = SharedTranslationTier.LIGHTWEIGHT,
            adapterType = SharedTranslationAdapterType.PPOCR_CTC_REC,
            repoUrl = "https://huggingface.co/monkt/paddleocr-onnx",
            formatLabel = "ONNX FP32 (PP-OCRv5 Mobile CTC)",
            architecture = "PP-OCRv5 English Rec",
            supportedLanguages = "English / ASCII digits & symbols",
            limitationsNote = "Recognizes Latin/English text only.",
            description = "Tiny 7.8 MB English text line recognizer for mixed Latin signs and verification.",
            license = "Apache-2.0 (PaddlePaddle / monkt)",
            version = "ppocr-v5-en",
            minRamGb = 1,
            modelSubdir = "ocr_ppocr_en",
            expectedSizeBytes = 7_832_304L,
            inputSize = 48,
            components = listOf(
                SharedTranslationComponentFile(
                    role = "rec",
                    downloadUrl = "https://huggingface.co/monkt/paddleocr-onnx/resolve/main/languages/english/rec.onnx",
                    fileName = "rec.onnx",
                    expectedSizeBytes = 7_830_888L,
                    sha256 = "4e16deb22c4da6468bdca539b2cd3c8687825538b67109177c47d359ab994cd7"
                ),
                SharedTranslationComponentFile(
                    role = "dict",
                    downloadUrl = "https://huggingface.co/monkt/paddleocr-onnx/resolve/main/languages/english/dict.txt",
                    fileName = "dict.txt",
                    expectedSizeBytes = 1_416L,
                    sha256 = "e025a66d31f327ba0c232e03f407ae8d105e1e709e7ccb3f408aa778c24e70d6"
                )
            )
        ),

        // ==================== 3. OFFLINE TRANSLATION (SOURCE -> EN) ====================
        SharedTranslationModelSpec(
            id = "opus_mt_ja_en_int8",
            name = "OPUS-MT Japanese → English (INT8)",
            purpose = SharedTranslationPurpose.TRANSLATION,
            tier = SharedTranslationTier.BALANCED,
            adapterType = SharedTranslationAdapterType.OPUS_MT_MARIAN_INT8,
            repoUrl = "https://huggingface.co/Xenova/opus-mt-ja-en",
            formatLabel = "ONNX INT8 (Marian NMT)",
            architecture = "Marian Encoder-Decoder (SentencePiece 32k)",
            supportedLanguages = "Japanese → English (Offline)",
            limitationsNote = "Sentence-level translator with previous-bubble context joining; colloquial manga slang/honorifics translate best with Online/PC LLM fallback if desired.",
            description = "Open-source offline Japanese-to-English neural translator (~111.4 MB, Apache-2.0) with SentencePiece tokenization.",
            license = "Apache-2.0 (Helsinki-NLP / Xenova)",
            version = "opus-ja-en-int8",
            minRamGb = 3,
            modelSubdir = "mt_ja_en",
            expectedSizeBytes = 111_419_668L,
            isDefault = true,
            padTokenId = 60715L,
            decoderStartTokenId = 60715L,
            eosTokenId = 0L,
            components = listOf(
                SharedTranslationComponentFile(
                    role = "encoder",
                    downloadUrl = "https://huggingface.co/Xenova/opus-mt-ja-en/resolve/main/onnx/encoder_model_int8.onnx",
                    fileName = "encoder_model_int8.onnx",
                    expectedSizeBytes = 50_532_633L,
                    sha256 = "3cec5701088cb075978e396dd7fb6b9f9408cf139d02f4820ec37d3849a76dae"
                ),
                SharedTranslationComponentFile(
                    role = "decoder",
                    downloadUrl = "https://huggingface.co/Xenova/opus-mt-ja-en/resolve/main/onnx/decoder_model_merged_int8.onnx",
                    fileName = "decoder_model_merged_int8.onnx",
                    expectedSizeBytes = 57_801_958L,
                    sha256 = "ae2a66164cb6480f5e716be510656edc26605320c7f76d9ee7a7b06471e5069c"
                ),
                SharedTranslationComponentFile(
                    role = "source_spm",
                    downloadUrl = "https://huggingface.co/Xenova/opus-mt-ja-en/resolve/main/source.spm",
                    fileName = "source.spm",
                    expectedSizeBytes = 781_853L,
                    sha256 = "d0b5c3b10b5959f056ff2c86e2f2356129242ff1fc72d3a4a34d6a8c0eee4e57"
                ),
                SharedTranslationComponentFile(
                    role = "target_spm",
                    downloadUrl = "https://huggingface.co/Xenova/opus-mt-ja-en/resolve/main/target.spm",
                    fileName = "target.spm",
                    expectedSizeBytes = 801_883L,
                    sha256 = "35d89c704e270d441fade716a3931d49c43179400682edcca7f180694982a2f6"
                ),
                SharedTranslationComponentFile(
                    role = "vocab",
                    downloadUrl = "https://huggingface.co/Helsinki-NLP/opus-mt-ja-en/resolve/main/vocab.json",
                    fileName = "vocab.json",
                    expectedSizeBytes = 1_501_341L,
                    sha256 = "0483c9c2b3deade6d6fbfe149eccf9cd3c44c77b348232030ae2d81400d65b61"
                )
            )
        ),
        SharedTranslationModelSpec(
            id = "opus_mt_ko_en_int8",
            name = "OPUS-MT Korean → English (INT8)",
            purpose = SharedTranslationPurpose.TRANSLATION,
            tier = SharedTranslationTier.BALANCED,
            adapterType = SharedTranslationAdapterType.OPUS_MT_MARIAN_INT8,
            repoUrl = "https://huggingface.co/Xenova/opus-mt-ko-en",
            formatLabel = "ONNX INT8 (Marian NMT)",
            architecture = "Marian Encoder-Decoder (SentencePiece 32k)",
            supportedLanguages = "Korean → English (Offline)",
            limitationsNote = "Optimized for offline Korean webtoon/manhwa sentences; informal idioms can optionally use Online/PC fallback.",
            description = "Open-source offline Korean-to-English neural translator (~116.1 MB, Apache-2.0).",
            license = "Apache-2.0 (Helsinki-NLP / Xenova)",
            version = "opus-ko-en-int8",
            minRamGb = 3,
            modelSubdir = "mt_ko_en",
            expectedSizeBytes = 116_114_368L,
            isDefault = true,
            padTokenId = 65000L,
            decoderStartTokenId = 65000L,
            eosTokenId = 0L,
            components = listOf(
                SharedTranslationComponentFile(
                    role = "encoder",
                    downloadUrl = "https://huggingface.co/Xenova/opus-mt-ko-en/resolve/main/onnx/encoder_model_int8.onnx",
                    fileName = "encoder_model_int8.onnx",
                    expectedSizeBytes = 52_726_553L,
                    sha256 = "9895664de2c4dc9595a6c864d28d1e5383e328ebee652330876dacf04b4425f5"
                ),
                SharedTranslationComponentFile(
                    role = "decoder",
                    downloadUrl = "https://huggingface.co/Xenova/opus-mt-ko-en/resolve/main/onnx/decoder_model_merged_int8.onnx",
                    fileName = "decoder_model_merged_int8.onnx",
                    expectedSizeBytes = 60_013_018L,
                    sha256 = "14b16a02310199746c3640c776613ff1e27669b432e57fce1f30f70e497720ed"
                ),
                SharedTranslationComponentFile(
                    role = "source_spm",
                    downloadUrl = "https://huggingface.co/Xenova/opus-mt-ko-en/resolve/main/source.spm",
                    fileName = "source.spm",
                    expectedSizeBytes = 841_805L,
                    sha256 = "c9496f7c2be9aecb84c751ae9f35a875915dde8e3892f652a5c76811ab2a0f49"
                ),
                SharedTranslationComponentFile(
                    role = "target_spm",
                    downloadUrl = "https://huggingface.co/Xenova/opus-mt-ko-en/resolve/main/target.spm",
                    fileName = "target.spm",
                    expectedSizeBytes = 813_126L,
                    sha256 = "f1531ac8576fe64267dfca0dc33950a6e9a2d3fd9e05346558ad7ea5ee0e65bf"
                ),
                SharedTranslationComponentFile(
                    role = "vocab",
                    downloadUrl = "https://huggingface.co/Helsinki-NLP/opus-mt-ko-en/resolve/main/vocab.json",
                    fileName = "vocab.json",
                    expectedSizeBytes = 1_719_866L,
                    sha256 = "d42e3838e7ed0e43785fa013ef22ab4d382248cdf4e959c46a2b48db5eb019e9"
                )
            )
        ),
        SharedTranslationModelSpec(
            id = "opus_mt_zh_en_int8",
            name = "OPUS-MT Chinese → English (INT8)",
            purpose = SharedTranslationPurpose.TRANSLATION,
            tier = SharedTranslationTier.BALANCED,
            adapterType = SharedTranslationAdapterType.OPUS_MT_MARIAN_INT8,
            repoUrl = "https://huggingface.co/Xenova/opus-mt-zh-en",
            formatLabel = "ONNX INT8 (Marian NMT)",
            architecture = "Marian Encoder-Decoder (SentencePiece 32k)",
            supportedLanguages = "Simplified & Traditional Chinese → English (Offline)",
            limitationsNote = "General Chinese-to-English NMT; classical/wuxia terminology benefits from optional Online/PC context translation.",
            description = "Open-source offline Chinese-to-English neural translator (~116.0 MB, CC-BY-4.0).",
            license = "CC-BY-4.0 (Helsinki-NLP / Xenova)",
            version = "opus-zh-en-int8",
            minRamGb = 3,
            modelSubdir = "mt_zh_en",
            expectedSizeBytes = 115_968_678L,
            isDefault = true,
            padTokenId = 65000L,
            decoderStartTokenId = 65000L,
            eosTokenId = 0L,
            components = listOf(
                SharedTranslationComponentFile(
                    role = "encoder",
                    downloadUrl = "https://huggingface.co/Xenova/opus-mt-zh-en/resolve/main/onnx/encoder_model_int8.onnx",
                    fileName = "encoder_model_int8.onnx",
                    expectedSizeBytes = 52_726_552L,
                    sha256 = "c285f52c59ae2dee7778050a805ce6af9d6e1579edd9d36e92cd68b58f61ca70"
                ),
                SharedTranslationComponentFile(
                    role = "decoder",
                    downloadUrl = "https://huggingface.co/Xenova/opus-mt-zh-en/resolve/main/onnx/decoder_model_merged_int8.onnx",
                    fileName = "decoder_model_merged_int8.onnx",
                    expectedSizeBytes = 60_013_017L,
                    sha256 = "cc632b896b0248fdf15a2cac2daa4c57cc99447810b58f781196dc962e21592f"
                ),
                SharedTranslationComponentFile(
                    role = "source_spm",
                    downloadUrl = "https://huggingface.co/Xenova/opus-mt-zh-en/resolve/main/source.spm",
                    fileName = "source.spm",
                    expectedSizeBytes = 804_677L,
                    sha256 = "e27a3a1b539f4959ec72ea60e453f49156289f95d4e6000b29332efc45616203"
                ),
                SharedTranslationComponentFile(
                    role = "target_spm",
                    downloadUrl = "https://huggingface.co/Xenova/opus-mt-zh-en/resolve/main/target.spm",
                    fileName = "target.spm",
                    expectedSizeBytes = 806_530L,
                    sha256 = "6a881f4717cd7265f53fea54fd3dc689c767c05338fac7a4590f3088cb2d7855"
                ),
                SharedTranslationComponentFile(
                    role = "vocab",
                    downloadUrl = "https://huggingface.co/Helsinki-NLP/opus-mt-zh-en/resolve/main/vocab.json",
                    fileName = "vocab.json",
                    expectedSizeBytes = 1_617_902L,
                    sha256 = "c0f79ee4c413ccb24cd808a0c727eec85b2130f23c82802cc1caeb07b5f0d458"
                )
            )
        ),

        // ==================== 3B. MULTILINGUAL / DESKTOP POWERFUL TRANSLATION (100 LANGS, MIT) ====================
        SharedTranslationModelSpec(
            id = "m2m100_418m_q8",
            name = "M2M100 418M (Quantized • Desktop Pro)",
            purpose = SharedTranslationPurpose.TRANSLATION,
            tier = SharedTranslationTier.HIGH_QUALITY,
            adapterType = SharedTranslationAdapterType.MULTILINGUAL_SEQ2SEQ_INT8,
            repoUrl = "https://huggingface.co/Xenova/m2m100_418M",
            formatLabel = "ONNX INT8-Quantized (100-Lang)",
            architecture = "Meta M2M100 Many-to-Many Transformer (418M)",
            supportedLanguages = "100 languages incl. EN, ID, ES, PT, FR, VI, AR, TR, RU, TH (from JA/KO/ZH)",
            limitationsNote = "Desktop / High-RAM multilingual model (~644 MB total); faster than NLLB-200 on mid-range PCs.",
            description = "Meta's balanced many-to-many multilingual neural translator supporting 100 languages directly with verified ONNX weights.",
            license = "MIT (Meta AI / Xenova)",
            version = "m2m100-418m-q8",
            minRamGb = 4,
            modelSubdir = "mt_m2m100_418m_q8",
            expectedSizeBytes = 643_681_167L,
            supportedAbis = listOf("amd64", "x86_64", "aarch64"),
            supportedTargetCodes = listOf("en", "id", "es", "pt", "fr", "vi", "ar", "tr", "ru", "th"),
            desktopRecommended = true,
            components = listOf(
                SharedTranslationComponentFile(
                    role = "encoder",
                    downloadUrl = "https://huggingface.co/Xenova/m2m100_418M/resolve/main/onnx/encoder_model_quantized.onnx",
                    fileName = "encoder_model_quantized.onnx",
                    expectedSizeBytes = 287_856_370L,
                    sha256 = "13a94e354a9140764eb81102d77d3ec6952d796e6f113c651eeb3c3443da0386"
                ),
                SharedTranslationComponentFile(
                    role = "decoder",
                    downloadUrl = "https://huggingface.co/Xenova/m2m100_418M/resolve/main/onnx/decoder_model_merged_quantized.onnx",
                    fileName = "decoder_model_merged_quantized.onnx",
                    expectedSizeBytes = 344_128_178L,
                    sha256 = "007654bcabb6cea6fd3bde34ce933137b431330b3755781145d7b6906270b45a"
                ),
                SharedTranslationComponentFile(
                    role = "tokenizer",
                    downloadUrl = "https://huggingface.co/Xenova/m2m100_418M/resolve/main/tokenizer.json",
                    fileName = "tokenizer.json",
                    expectedSizeBytes = 7_988_527L,
                    sha256 = "03d9e111731c2d71f39a2c2a88499743e4c251385d07f0384b4349a23ba54363"
                ),
                SharedTranslationComponentFile(
                    role = "vocab",
                    downloadUrl = "https://huggingface.co/Xenova/m2m100_418M/resolve/main/vocab.json",
                    fileName = "vocab.json",
                    expectedSizeBytes = 3_708_092L,
                    sha256 = "b6e77e474aeea8f441363aca7614317c06381f3eacfe10fb9856d5081d1074cc"
                )
            )
        ),

        // ==================== 4. INPAINTING MODELS (TEXT REMOVAL) ====================
        SharedTranslationModelSpec(
            id = "lama_manga_int8",
            name = "LaMa Manga Inpainting (INT8)",
            purpose = SharedTranslationPurpose.INPAINTING,
            tier = SharedTranslationTier.LIGHTWEIGHT,
            adapterType = SharedTranslationAdapterType.LAMA_MANGA_SINGLE_INPUT,
            repoUrl = "https://huggingface.co/Liiesl/lama-manga-onnx-quant",
            formatLabel = "ONNX INT8-Weights (LaMa 512)",
            architecture = "LaMa Fast Fourier Convolutions",
            supportedLanguages = "Language-agnostic (screentones, speech bubbles, complex art)",
            limitationsNote = "Runs in 512x512 context-padded patches around detected text; fast CPU execution with near-FP32 fidelity.",
            description = "Compact 59.8 MB Fourier inpainting model fine-tuned on anime/manga to erase original text without destroying art.",
            license = "Apache-2.0 (AnimeMangaInpainting / g-ronimo / Liiesl)",
            version = "lama-int8",
            minRamGb = 3,
            modelSubdir = "inpaint_lama_int8",
            expectedSizeBytes = 59_809_275L,
            isDefault = true,
            inputSize = 512,
            components = listOf(
                SharedTranslationComponentFile(
                    role = "inpainter",
                    downloadUrl = "https://huggingface.co/Liiesl/lama-manga-onnx-quant/resolve/main/lama-manga_int8.onnx",
                    fileName = "lama-manga_int8.onnx",
                    expectedSizeBytes = 59_809_275L,
                    sha256 = "502ce98fbd8d030501040d4505daea0616003266f4eb82b1d27fd4fca5b55f4a"
                )
            )
        ),
        SharedTranslationModelSpec(
            id = "lama_manga_fp16",
            name = "LaMa Manga Inpainting (FP16)",
            purpose = SharedTranslationPurpose.INPAINTING,
            tier = SharedTranslationTier.HIGH_QUALITY,
            adapterType = SharedTranslationAdapterType.LAMA_MANGA_SINGLE_INPUT,
            repoUrl = "https://huggingface.co/Liiesl/lama-manga-onnx-quant",
            formatLabel = "ONNX FP16-Weights (LaMa 512)",
            architecture = "LaMa Fast Fourier Convolutions",
            supportedLanguages = "Language-agnostic (screentones, speech bubbles, complex art)",
            limitationsNote = "Larger 108.8 MB model for maximum tonal fidelity on dense screentones.",
            description = "Half-precision LaMa Manga inpainting weights (~108.8 MB, Apache-2.0) for ultra-clean background reconstruction.",
            license = "Apache-2.0 (AnimeMangaInpainting / g-ronimo / Liiesl)",
            version = "lama-fp16",
            minRamGb = 4,
            modelSubdir = "inpaint_lama_fp16",
            expectedSizeBytes = 108_818_588L,
            inputSize = 512,
            desktopRecommended = true,
            components = listOf(
                SharedTranslationComponentFile(
                    role = "inpainter",
                    downloadUrl = "https://huggingface.co/Liiesl/lama-manga-onnx-quant/resolve/main/lama-manga_fp16.onnx",
                    fileName = "lama-manga_fp16.onnx",
                    expectedSizeBytes = 108_818_588L,
                    sha256 = "043946afd8c66db5680a76266a4fd5269149a7a91f6d45357b63fb429e340e1e"
                )
            )
        )
    )

    fun byPurpose(purpose: SharedTranslationPurpose): List<SharedTranslationModelSpec> =
        models.filter { it.purpose == purpose }

    fun getSpec(id: String): SharedTranslationModelSpec? =
        models.firstOrNull { it.id == id }

    fun defaultForPurpose(purpose: SharedTranslationPurpose): SharedTranslationModelSpec =
        models.firstOrNull { it.purpose == purpose && it.isDefault } ?: models.first { it.purpose == purpose }

    val ALL_SUPPORTED_TARGET_CODES: List<String> = listOf("en", "id", "es", "pt", "fr", "vi", "ar", "tr", "ru", "th")

    fun resolveTranslatorIdForLanguage(langCode: String, targetLangCode: String = "en"): String? {
        val target = targetLangCode.trim().lowercase()
        if (target != "en") {
            return "m2m100_418m_q8"
        }
        return when (langCode.trim().lowercase()) {
            "ja", "jp", "jpn" -> "opus_mt_ja_en_int8"
            "ko", "kor" -> "opus_mt_ko_en_int8"
            "zh", "zh-cn", "zh-tw", "zh-hans", "zh-hant", "zho" -> "opus_mt_zh_en_int8"
            else -> null
        }
    }

    fun resolveModelsForTargetLanguage(targetLangCode: String): List<SharedTranslationModelSpec> {
        val code = targetLangCode.trim().lowercase().ifBlank { "en" }
        return models.filter {
            it.purpose == SharedTranslationPurpose.TRANSLATION &&
                it.supportedTargetCodes.any { t -> t.equals(code, ignoreCase = true) }
        }
    }

    fun resolveDesktopRecommendedModels(): List<SharedTranslationModelSpec> =
        models.filter { it.desktopRecommended }

    fun targetLanguageCoverageSummary(targetLangCode: String): String {
        val code = targetLangCode.trim().lowercase().ifBlank { "en" }
        return if (code == "en") {
            "Offline OPUS-MT (JA/KO/ZH → EN) + M2M100 418M MIT (Desktop) + Free Online / API"
        } else {
            "Multilingual M2M100 418M MIT (Desktop) + Free Online / API (OPUS-MT offline packs are EN-only)"
        }
    }
}
