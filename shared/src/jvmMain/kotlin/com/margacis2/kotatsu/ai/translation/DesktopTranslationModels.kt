package com.margacis2.kotatsu.ai.translation

import com.margacis2.kotatsu.companion.core.translation.SharedTranslationModelSpec
import kotlinx.serialization.Serializable
import java.awt.image.BufferedImage
import java.io.File

enum class DesktopTranslationMode(val label: String, val subtitle: String) {
    HYBRID("Hybrid", "Local OCR & detection, prefers online API when configured else offline MT"),
    OFFLINE_ONLY("Offline Only", "100% local ONNX detection, OCR, Marian MT & LaMa inpainting"),
    ONLINE_API("Online / Ollama", "Local OCR & detection + OpenAI-compatible or local Ollama endpoint")
}

enum class DesktopReadingDirection {
    RTL, LTR, VERTICAL
}

@Serializable
data class DesktopNormalizedBox(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
) {
    val width: Float get() = (right - left).coerceAtLeast(0.002f)
    val height: Float get() = (bottom - top).coerceAtLeast(0.002f)
    val centerX: Float get() = (left + right) * 0.5f
    val centerY: Float get() = (top + bottom) * 0.5f
    val area: Float get() = width * height
}

@Serializable
data class DesktopDetectedRegion(
    val index: Int,
    val bubbleBox: DesktopNormalizedBox,
    val textBoxes: List<DesktopNormalizedBox>,
    val isBubble: Boolean,
    val isVerticalHint: Boolean,
    val confidence: Float
) {
    val tightTextBox: DesktopNormalizedBox
        get() {
            if (textBoxes.isEmpty()) return bubbleBox
            var l = 1f; var t = 1f; var r = 0f; var b = 0f
            for (tb in textBoxes) {
                if (tb.left < l) l = tb.left
                if (tb.top < t) t = tb.top
                if (tb.right > r) r = tb.right
                if (tb.bottom > b) b = tb.bottom
            }
            return DesktopNormalizedBox(l.coerceIn(0f, 1f), t.coerceIn(0f, 1f), r.coerceIn(0f, 1f), b.coerceIn(0f, 1f))
        }
}

@Serializable
data class DesktopTranslatedRegion(
    val index: Int,
    val bubbleBox: DesktopNormalizedBox,
    val textBoxes: List<DesktopNormalizedBox>,
    val isBubble: Boolean,
    val isVerticalSource: Boolean,
    val sourceLanguage: String,
    val sourceText: String,
    val translatedText: String,
    val ocrConfidence: Float = 0f,
    val ocrModelId: String = "",
    val translationProviderId: String = ""
)

@Serializable
data class DesktopPageTranslationMeta(
    val version: Int = 1,
    val pageKey: String,
    val contentSha256: String,
    val imageWidth: Int,
    val imageHeight: Int,
    val detectedLanguage: String,
    val targetLanguage: String = "en",
    val detectorModelId: String,
    val ocrModelId: String,
    val translationProviderId: String,
    val inpaintModelId: String,
    val inpaintingApplied: Boolean,
    val inpaintingFallbackNote: String? = null,
    val processingMs: Long,
    val regions: List<DesktopTranslatedRegion>,
    val createdAt: Long = System.currentTimeMillis(),
    val executionProvider: String = "CPUExecutionProvider"
)

data class DesktopTranslationSettings(
    val mode: DesktopTranslationMode = DesktopTranslationMode.HYBRID,
    val sourceLanguageHint: String = "auto",
    val targetLanguage: String = "en",
    val detectorModelId: String = "rtdetr_bubble_v4_small_int8",
    val jaOcrModelId: String = "manga_ocr_kv_int8",
    val koOcrModelId: String = "ppocr_v5_korean_mobile",
    val zhOcrModelId: String = "ppocr_v5_cjk_server",
    val jaMtModelId: String = "opus_mt_ja_en_int8",
    val koMtModelId: String = "opus_mt_ko_en_int8",
    val zhMtModelId: String = "opus_mt_zh_en_int8",
    val inpaintModelId: String = "lama_manga_int8",
    val onlineEndpoint: String = "",
    val onlineModel: String = "gpt-4o-mini",
    val onlineApiKey: String = "",
    val allowOfflineFallback: Boolean = false,
    val freeOnlineEnabled: Boolean = false,
    val freeOnlineProviderId: String = "GOOGLE_FREE",
    val readingDirection: DesktopReadingDirection = DesktopReadingDirection.RTL,
    val cpuThreads: Int = 4
)

data class DesktopTranslationResult(
    val pageKey: String,
    val translatedFile: File,
    val inpaintedFile: File?,
    val meta: DesktopPageTranslationMeta,
    val fromCache: Boolean = false
)

data class DesktopChapterTranslateProgress(
    val chapterId: Long,
    val completed: Int,
    val total: Int,
    val failed: Int,
    val currentStage: String,
    val lastError: String? = null,
    val cancelled: Boolean = false
)

enum class DesktopPageProcessingStage(val label: String) {
    ORIGINAL("Original"),
    COLORIZED("Colorized"),
    TRANSLATED("Translated"),
    TRANSLATED_AND_COLORIZED("Translated + Colorized")
}

data class DesktopTranslateAndColorProgress(
    val chapterId: Long,
    val completed: Int,
    val total: Int,
    val failed: Int,
    val failedPageIndices: Set<Int> = emptySet(),
    val currentStage: String,
    val lastError: String? = null,
    val cancelled: Boolean = false
)

sealed interface TranslationModelState {
    data object NotInstalled : TranslationModelState
    data class Downloading(val progress: Float, val bytesRead: Long, val totalBytes: Long, val fileName: String) : TranslationModelState
    data object Verifying : TranslationModelState
    data class Ready(val sizeBytes: Long) : TranslationModelState
    data class Error(val message: String) : TranslationModelState
}

/**
 * Result of executing offline LaMa inpainting on a page.
 */
data class DesktopInpaintOutcome(
    val image: BufferedImage?,
    val applied: Boolean,
    val modelIdUsed: String,
    val fallbackNote: String? = null
)

data class DesktopEngineStageTimings(
    val executionProvider: String = "CPUExecutionProvider",
    val initMs: Double = 0.0,
    val detectPreMs: Double = 0.0,
    val detectInferMs: Double = 0.0,
    val detectPostMs: Double = 0.0,
    val ocrPreMs: Double = 0.0,
    val ocrInferMs: Double = 0.0,
    val ocrPostMs: Double = 0.0,
    val ocrTokens: Int = 0,
    val trPreMs: Double = 0.0,
    val trInferMs: Double = 0.0,
    val trPostMs: Double = 0.0,
    val inpaintPreMs: Double = 0.0,
    val inpaintInferMs: Double = 0.0,
    val inpaintPostMs: Double = 0.0
)

/**
 * Pure-JVM bridge interface implemented inside `IsolatedOrtClassLoader` by `OnnxTranslationEngineImpl`
 * so `ai.onnxruntime.*` never leaks onto the main application classpath.
 */
interface DesktopTranslationEngine {
    fun detectRegions(
        image: BufferedImage,
        spec: SharedTranslationModelSpec,
        modelFile: File,
        direction: DesktopReadingDirection,
        threads: Int
    ): List<DesktopDetectedRegion>

    fun recognizeRegion(
        crop: BufferedImage,
        isVerticalHint: Boolean,
        spec: SharedTranslationModelSpec,
        componentFiles: Map<String, File>,
        threads: Int
    ): Pair<String, Float>

    fun translateTextsOffline(
        texts: List<String>,
        spec: SharedTranslationModelSpec,
        componentFiles: Map<String, File>,
        tokenizer: DesktopSentencePieceTokenizer,
        threads: Int
    ): List<String>

    fun inpaintRegions(
        image: BufferedImage,
        regions: List<DesktopDetectedRegion>,
        spec: SharedTranslationModelSpec,
        modelFile: File,
        threads: Int
    ): DesktopInpaintOutcome

    fun stageTimings(): DesktopEngineStageTimings = DesktopEngineStageTimings()

    fun resetStageTimings() {}

    fun closeAll()
}

object DesktopLanguageDetector {
    fun normalize(raw: String?): String = when (raw?.trim()?.lowercase()) {
        null, "", "auto" -> "auto"
        "ja", "jp", "jpn", "japanese" -> "ja"
        "ko", "kr", "kor", "korean" -> "ko"
        "zh", "zh-cn", "zh-hans", "zh-tw", "zh-hk", "zh-hant", "chinese" -> "zh"
        "en", "eng", "english" -> "en"
        else -> raw.trim().lowercase().take(2)
    }

    fun cleanOcrText(raw: String): String = raw
        .replace("\u200B", "")
        .replace("\uFEFF", "")
        .replace(Regex("[\\r\\n]+"), " ")
        .replace(Regex("\\s{2,}"), " ")
        .trim()

    fun detectFromText(text: String, hint: String = "auto"): String {
        val normHint = normalize(hint)
        if (text.isBlank()) return if (normHint == "auto") "ja" else normHint
        var hangul = 0
        var kana = 0
        var cjk = 0
        var latin = 0
        for (ch in text) {
            when (ch.code) {
                in 0xAC00..0xD7AF, in 0x1100..0x11FF, in 0x3130..0x318F -> hangul++
                in 0x3040..0x30FF, in 0x31F0..0x31FF -> kana++
                in 0x4E00..0x9FFF, in 0x3400..0x4DBF -> cjk++
                in 'A'.code..'Z'.code, in 'a'.code..'z'.code -> latin++
            }
        }
        return when {
            kana >= 1 -> "ja"
            hangul >= 1 -> "ko"
            cjk >= 1 && normHint == "ja" -> "ja"
            cjk >= 1 -> "zh"
            latin >= 2 -> "en"
            normHint != "auto" -> normHint
            else -> "ja"
        }
    }
}
