package com.margacis2.kotatsu.android.core.ai

import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.graphics.Bitmap
import com.margacis2.kotatsu.android.core.common.AndroidAiPerformanceProfile
import com.margacis2.kotatsu.android.core.common.AndroidReadingDirection
import com.margacis2.kotatsu.android.core.common.AndroidSettings
import com.margacis2.kotatsu.android.core.common.AndroidTranslationMode
import com.margacis2.kotatsu.android.core.common.AndroidTranslationStage
import com.margacis2.kotatsu.companion.core.translation.SharedTranslationCatalog
import com.margacis2.kotatsu.companion.core.translation.SharedTranslationPurpose
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.Serializable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.util.concurrent.ConcurrentHashMap

@Serializable
data class NormalizedBox(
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
data class DetectedTextRegion(
    val index: Int,
    /** Outer box used for text typesetting layout (speech bubble interior when available). */
    val bubbleBox: NormalizedBox,
    /** Tight box(es) covering glyphs for surgical inpainting & OCR crops. */
    val textBoxes: List<NormalizedBox>,
    val isBubble: Boolean,
    val isVerticalHint: Boolean,
    val confidence: Float
) {
    /** Union of textBoxes (falls back to bubbleBox). */
    val tightTextBox: NormalizedBox
        get() {
            if (textBoxes.isEmpty()) return bubbleBox
            var l = 1f; var t = 1f; var r = 0f; var b = 0f
            for (tb in textBoxes) {
                if (tb.left < l) l = tb.left
                if (tb.top < t) t = tb.top
                if (tb.right > r) r = tb.right
                if (tb.bottom > b) b = tb.bottom
            }
            return NormalizedBox(l.coerceIn(0f, 1f), t.coerceIn(0f, 1f), r.coerceIn(0f, 1f), b.coerceIn(0f, 1f))
        }
}

@Serializable
data class RecognizedTextRegion(
    val index: Int,
    val region: DetectedTextRegion,
    val rawText: String,
    val cleanedText: String,
    val detectedLanguage: String,
    val confidence: Float,
    val ocrModelId: String
)

@Serializable
data class TranslatedTextRegion(
    val index: Int,
    val bubbleBox: NormalizedBox,
    val textBoxes: List<NormalizedBox>,
    val isBubble: Boolean,
    val isVerticalSource: Boolean,
    val sourceLanguage: String,
    val sourceText: String,
    val translatedText: String,
    val manualOverrideText: String? = null,
    val ocrConfidence: Float = 0f,
    val ocrModelId: String = "",
    val translationProviderId: String = ""
) {
    val effectiveEnglishText: String
        get() = manualOverrideText?.takeIf { it.isNotBlank() } ?: translatedText
}

@Serializable
data class PageTranslationMetadata(
    val version: Int = 1,
    val mangaId: Long,
    val chapterId: Long,
    val pageIndex: Int,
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
    val regions: List<TranslatedTextRegion>,
    val createdAt: Long = System.currentTimeMillis()
)

data class TranslationStageError(
    val stage: AndroidTranslationStage,
    val message: String,
    val recoverable: Boolean = true
)

data class PageTranslationUiState(
    val pageKey: String = "",
    val stage: AndroidTranslationStage = AndroidTranslationStage.NOT_TRANSLATED,
    val isRunning: Boolean = false,
    val statusDetail: String = "",
    val error: TranslationStageFailure? = null,
    val metadata: PageTranslationMetadata? = null,
    val translatedImagePath: String? = null
)

data class TranslationStageFailure(
    val stage: AndroidTranslationStage,
    val message: String,
    val partialRegions: List<TranslatedTextRegion> = emptyList()
)

data class ChapterTranslationProgress(
    val chapterId: Long,
    val mangaId: Long,
    val completedPages: Int,
    val failedPages: Int,
    val totalPages: Int,
    val currentPageIndex: Int = 0,
    val currentStage: AndroidTranslationStage = AndroidTranslationStage.NOT_TRANSLATED,
    val isRunning: Boolean = false,
    val isPaused: Boolean = false,
    val isBackgroundWorker: Boolean = false,
    val lastPageMs: Long = 0L,
    val lastError: String? = null
)

data class TranslationTaskIdentity(
    val mangaId: Long,
    val chapterId: Long,
    val pageIndex: Int,
    val contentSha256: String,
    val detectorModelId: String,
    val ocrModelId: String,
    val translatorConfigKey: String,
    val inpaintModelId: String,
    val targetLang: String,
    val profileName: String,
    val fontScale: Float,
    val marginDp: Float
) {
    fun pageKey(): String = "$mangaId:$chapterId:$pageIndex:${contentSha256.take(24)}"
    fun detectionKey(): String = "${detectorModelId}_${profileName}"
    fun ocrKey(): String = "${detectionKey()}__$ocrModelId"
    fun translationKey(): String = "${ocrKey()}__${translatorConfigKey}_$targetLang"
    fun inpaintKey(): String = "${detectionKey()}__$inpaintModelId"
    fun finalConfigKey(): String = "${translationKey()}__${inpaintModelId}_fs${(fontScale * 100).toInt()}_m${marginDp.toInt()}"

    companion object {
        fun from(
            mangaId: Long,
            chapterId: Long,
            pageIndex: Int,
            contentSha256: String,
            settings: AndroidSettings,
            sourceLangHint: String
        ): TranslationTaskIdentity {
            val resolvedOcr = when (sourceLangHint.lowercase()) {
                "ja" -> settings.preferredJaOcrModelId
                "ko" -> settings.preferredKoOcrModelId
                "zh", "zh-cn", "zh-tw" -> settings.preferredZhOcrModelId
                else -> settings.preferredJaOcrModelId
            }
            val trKey = when (settings.translationMode) {
                AndroidTranslationMode.OFFLINE -> "offline_${sourceLangHint.lowercase()}"
                AndroidTranslationMode.ONLINE -> "online_${settings.onlineTranslateModel.replace(Regex("[^a-zA-Z0-9_-]"), "_")}"
                AndroidTranslationMode.PC_SERVER -> "pc_server"
                AndroidTranslationMode.HYBRID -> "hybrid_${sourceLangHint.lowercase()}_${if (settings.onlineTranslateEnabled) "on" else "off"}"
            }
            return TranslationTaskIdentity(
                mangaId = mangaId,
                chapterId = chapterId,
                pageIndex = pageIndex,
                contentSha256 = contentSha256,
                detectorModelId = settings.activeTextDetectorModelId,
                ocrModelId = resolvedOcr,
                translatorConfigKey = trKey,
                inpaintModelId = settings.activeInpaintModelId,
                targetLang = settings.translationTargetLang,
                profileName = settings.translationProfileName,
                fontScale = settings.translationFontScale,
                marginDp = settings.translationTextMarginDp
            )
        }
    }
}

interface TextDetectorEngine {
    suspend fun detect(
        bitmap: Bitmap,
        modelId: String,
        readingDirection: AndroidReadingDirection,
        profile: AndroidAiPerformanceProfile,
        threads: Int
    ): Result<List<DetectedTextRegion>>

    fun closeSessions()
}

interface OcrEngine {
    suspend fun recognizeAll(
        bitmap: Bitmap,
        regions: List<DetectedTextRegion>,
        preferredLanguageHint: String,
        settings: AndroidSettings,
        threads: Int
    ): Result<List<RecognizedTextRegion>>

    fun closeSessions()
}

data class TranslationInputItem(
    val regionIndex: Int,
    val sourceText: String,
    val detectedLanguage: String
)

data class TranslationBatchOutput(
    val providerId: String,
    val translatedByIndex: Map<Int, String>
)

interface TranslatorEngine {
    suspend fun translateBatch(
        items: List<TranslationInputItem>,
        sourceLanguage: String,
        targetLanguage: String,
        chapterContextHistory: List<String>,
        settings: AndroidSettings,
        threads: Int
    ): Result<TranslationBatchOutput>

    fun closeSessions()
}

data class InpaintOutcome(
    val bitmap: Bitmap?,
    val inpaintingApplied: Boolean,
    val modelIdUsed: String,
    val fallbackNote: String? = null
)

interface InpainterEngine {
    suspend fun inpaintRegions(
        originalBitmap: Bitmap,
        regions: List<DetectedTextRegion>,
        modelId: String,
        threads: Int
    ): Result<InpaintOutcome>

    fun closeSessions()
}

interface TypesetterEngine {
    fun renderTranslatedPage(
        baseBitmap: Bitmap,
        regions: List<TranslatedTextRegion>,
        fontScale: Float,
        marginDp: Float,
        drawBubbleBackgroundIfUnpainted: Boolean
    ): Result<Bitmap>
}

internal object OrtTranslationSupport {
    /**
     * Transformer seq2seq models (`opus_mt_*`, `manga_ocr_*`) and dynamic-shape OCR/DBNet
     * models (`ppocr_*`) can trigger native XNNPACK ARM64 crashes (`SEGV_ACCERR` inside
     * `xnn_f32_rmax_ukernel__neon` / Softmax reduction) in ONNX Runtime 1.32. Use pure CPU MLAS
     * execution for those models while keeping XNNPACK enabled for fixed-shape vision CNNs.
     */
    internal fun shouldAllowXnnpack(modelId: String): Boolean {
        val low = modelId.lowercase()
        return !(
            low.contains("opus_mt") ||
                low.contains("marian") ||
                low.contains("manga_ocr") ||
                low.contains("ppocr")
            )
    }

    fun createCpuSessionOptions(
        threads: Int,
        preferXnnpack: Boolean = true,
        useArena: Boolean = true
    ): OrtSession.SessionOptions {
        val hardwareThreads = com.margacis2.kotatsu.android.core.common.AndroidHardwareDetector.effectiveInferenceThreads(threads)
        val eff = hardwareThreads.coerceIn(1, 4)
        return OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(eff)
            setInterOpNumThreads(1)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            runCatching { setCPUArenaAllocator(useArena) }
            runCatching { setMemoryPatternOptimization(useArena) }
            if (preferXnnpack) {
                // Disable ORT intra-op spin-waiting so ORT and XNNPACK pthread pools do not contend.
                runCatching { addConfigEntry("session.intra_op.allow_spinning", "0") }
                runCatching { addXnnpack(mapOf("intra_op_num_threads" to eff.toString())) }
            }
        }
    }

    internal fun shouldAttemptXnnpack(
        modelId: String,
        allowXnnpack: Boolean = shouldAllowXnnpack(modelId)
    ): Boolean =
        allowXnnpack && !com.margacis2.kotatsu.companion.core.BackendFailureTracker.isMarkedUnsafe(
            modelId,
            com.margacis2.kotatsu.companion.core.AiBackendType.XNNPACK
        )

    fun createSessionWithProvider(
        env: OrtEnvironment,
        modelPath: String,
        modelId: String,
        threads: Int,
        allowXnnpack: Boolean = shouldAllowXnnpack(modelId),
        useArena: Boolean = true
    ): Pair<OrtSession, String> {
        val useXnn = shouldAttemptXnnpack(modelId, allowXnnpack)
        if (useXnn) {
            val opts = createCpuSessionOptions(threads, preferXnnpack = true, useArena = useArena)
            try {
                return env.createSession(modelPath, opts) to "XNNPACK"
            } catch (_: Throwable) {
                com.margacis2.kotatsu.companion.core.BackendFailureTracker.recordFailure(
                    modelId,
                    com.margacis2.kotatsu.companion.core.AiBackendType.XNNPACK
                )
            } finally {
                runCatching { opts.close() }
            }
        }
        val cpuOpts = createCpuSessionOptions(threads, preferXnnpack = false, useArena = useArena)
        return try {
            env.createSession(modelPath, cpuOpts) to "CPUExecutionProvider"
        } finally {
            runCatching { cpuOpts.close() }
        }
    }

    fun createSessionWithFallback(
        env: OrtEnvironment,
        modelPath: String,
        modelId: String,
        threads: Int,
        allowXnnpack: Boolean = shouldAllowXnnpack(modelId),
        useArena: Boolean = true
    ): OrtSession = createSessionWithProvider(env, modelPath, modelId, threads, allowXnnpack, useArena).first

    fun obtainReusableFloatBuffer(existing: FloatBuffer?, requiredFloats: Int): FloatBuffer {
        if (existing != null && existing.capacity() >= requiredFloats) {
            existing.clear()
            existing.limit(requiredFloats)
            return existing
        }
        return ByteBuffer.allocateDirect(requiredFloats * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
    }

    fun obtainReusableLongBuffer(existing: LongBuffer?, requiredLongs: Int): LongBuffer {
        if (existing != null && existing.capacity() >= requiredLongs) {
            existing.clear()
            existing.limit(requiredLongs)
            return existing
        }
        return ByteBuffer.allocateDirect(requiredLongs * 8).order(ByteOrder.nativeOrder()).asLongBuffer()
    }

    fun directFloatBuffer(data: FloatArray): FloatBuffer {
        val buf = ByteBuffer.allocateDirect(data.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        if (data.isNotEmpty()) {
            buf.put(data)
            buf.rewind()
        }
        return buf
    }

    fun directLongBuffer(data: LongArray): LongBuffer {
        val buf = ByteBuffer.allocateDirect(data.size * 8).order(ByteOrder.nativeOrder()).asLongBuffer()
        if (data.isNotEmpty()) {
            buf.put(data)
            buf.rewind()
        }
        return buf
    }
}

internal data class OrtStageProfileSnapshot(
    val modelId: String = "",
    val modelVersion: String = "1",
    val executionProvider: String = "CPUExecutionProvider",
    val inputDimensions: String = "",
    val initMs: Double = 0.0,
    val extractMs: Double = 0.0,
    val preprocessMs: Double = 0.0,
    val inferMs: Double = 0.0,
    val postprocessMs: Double = 0.0,
    val count: Int = 0,
    val tokensOrUnits: Int = 0
)

internal class InFlightDeduplicator<K : Any, V> {
    private val map = ConcurrentHashMap<K, CompletableDeferred<V>>()

    suspend fun runOrJoin(key: K, block: suspend () -> V): V {
        val deferred = CompletableDeferred<V>()
        val existing = map.putIfAbsent(key, deferred)
        if (existing != null) {
            return existing.await()
        }
        return try {
            val result = block()
            deferred.complete(result)
            result
        } catch (t: Throwable) {
            deferred.completeExceptionally(t)
            throw t
        } finally {
            map.remove(key, deferred)
        }
    }
}

object LanguageScriptDetector {
    fun detectLanguageFromText(text: String, fallbackHint: String = "ja"): String {
        if (text.isBlank()) return normalizeLang(fallbackHint)
        var kana = 0
        var hangul = 0
        var cjk = 0
        var latin = 0
        for (ch in text) {
            when (ch.code) {
                in 0x3040..0x309F, in 0x30A0..0x30FF -> kana++
                in 0xAC00..0xD7AF, in 0x1100..0x11FF, in 0x3130..0x318F -> hangul++
                in 0x4E00..0x9FFF, in 0x3400..0x4DBF -> cjk++
                in 'A'.code..'Z'.code, in 'a'.code..'z'.code -> latin++
            }
        }
        return when {
            hangul > 0 && hangul >= kana -> "ko"
            kana > 0 -> "ja"
            cjk > 0 -> if (normalizeLang(fallbackHint) == "ja") "ja" else "zh"
            latin >= 3 && hangul == 0 && kana == 0 && cjk == 0 -> "en"
            else -> normalizeLang(fallbackHint)
        }
    }

    fun normalizeLang(raw: String): String {
        val low = raw.trim().lowercase()
        return when {
            low.startsWith("ja") || low == "jp" -> "ja"
            low.startsWith("ko") -> "ko"
            low.startsWith("zh") -> "zh"
            low.startsWith("en") -> "en"
            else -> "ja"
        }
    }

    fun cleanOcrText(raw: String): String {
        if (raw.isBlank()) return ""
        return raw
            .replace("\u3000", " ")
            .replace(Regex("[\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F]"), "")
            .replace(Regex("([！？!?])\\1{3,}"), "$1$1$1")
            .replace(Regex("\\.{4,}|。{3,}|…{2,}"), "…")
            .replace(Regex("[ \\t]{2,}"), " ")
            .trim()
    }

    fun defaultLanguageForSource(sourceName: String, tags: Collection<String>): String {
        val s = (listOf(sourceName) + tags).joinToString(" ").lowercase()
        return when {
            s.contains("manhwa") || s.contains("korean") || s.contains("naver") || s.contains("kakao") || s.contains("webtoon") -> "ko"
            s.contains("manhua") || s.contains("chinese") || s.contains("bilibili") || s.contains("kuaikan") -> "zh"
            else -> "ja"
        }
    }

    fun requiredTranslatorModelId(langCode: String): String? =
        SharedTranslationCatalog.resolveTranslatorIdForLanguage(normalizeLang(langCode))
}
