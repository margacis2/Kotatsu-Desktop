package com.margacis2.kotatsu.companion.core

import kotlinx.serialization.Serializable

@Serializable
data class BenchmarkMetricResult(
    val name: String,
    val measuredValue: Double,
    val unit: String,
    val backendUsed: String = "N/A",
    val modelId: String = "none",
    val detail: String = ""
)

@Serializable
data class BenchmarkSuiteReport(
    val timestampMs: Long = System.currentTimeMillis(),
    val platform: DevicePlatform,
    val capabilityProfile: CapabilityProfile,
    val hardwareSummary: String,
    val totalDurationMs: Long,
    val startHeapMb: Long,
    val peakHeapMb: Long,
    val metrics: List<BenchmarkMetricResult>
)

object PerformanceBenchmarkRunner {

    inline fun <T> measureTimed(block: () -> T): Pair<T, Double> {
        val t0 = System.nanoTime()
        val res = block()
        val ms = (System.nanoTime() - t0) / 1_000_000.0
        return res to ms
    }

    fun currentUsedHeapMb(): Long {
        val rt = Runtime.getRuntime()
        return ((rt.totalMemory() - rt.freeMemory()).coerceAtLeast(0L)) / (1024L * 1024L)
    }
}

@Serializable
data class AiPipelineStageProfile(
    val kind: String, // TRANSLATE or COLORIZE
    val platform: String, // ANDROID or DESKTOP
    val modelId: String,
    val modelVersion: String = "1",
    val executionProvider: String = "CPUExecutionProvider",
    val inputDimensions: String = "",
    val detectedBubbles: Int = 0,
    val ocrTokens: Int = 0,
    val translationRequests: Int = 0,
    val batchSize: Int = 1,
    val cpuThreads: Int = 1,
    val modelInitMs: Double = 0.0,
    val decodeMs: Double = 0.0,
    val preprocessMs: Double = 0.0,
    val detectMs: Double = 0.0,
    val regionExtractMs: Double = 0.0,
    val ocrInferMs: Double = 0.0,
    val ocrPostMs: Double = 0.0,
    val textCleanSegMs: Double = 0.0,
    val translationInferMs: Double = 0.0,
    val inpaintMs: Double = 0.0,
    val typesettingMs: Double = 0.0,
    val compositingMs: Double = 0.0,
    val colorInferMs: Double = 0.0,
    val colorPostMs: Double = 0.0,
    val encodingMs: Double = 0.0,
    val cacheOpsMs: Double = 0.0,
    val inferenceTotalMs: Double = 0.0,
    val totalMs: Double = 0.0,
    val heapUsedMb: Long = 0L,
    val nativeHeapMb: Long = -1L,
    val cacheHit: Boolean = false
) {
    fun formatStructuredLog(): String = buildString {
        append("[KotatsuAiProfile] kind=").append(kind)
        append(" platform=").append(platform)
        append(" model=").append(modelId)
        append(" ver=").append(modelVersion)
        append(" ep=").append(executionProvider)
        append(" dims=").append(inputDimensions)
        append(" bubbles=").append(detectedBubbles)
        append(" ocrTokens=").append(ocrTokens)
        append(" trReqs=").append(translationRequests)
        append(" batch=").append(batchSize)
        append(" threads=").append(cpuThreads)
        append(" cacheHit=").append(cacheHit)
        append(" initMs=").append(fmtMs(modelInitMs))
        append(" decodeMs=").append(fmtMs(decodeMs))
        append(" preMs=").append(fmtMs(preprocessMs))
        if (kind == "TRANSLATE") {
            append(" detMs=").append(fmtMs(detectMs))
            append(" extractMs=").append(fmtMs(regionExtractMs))
            append(" ocrInfMs=").append(fmtMs(ocrInferMs))
            append(" ocrPostMs=").append(fmtMs(ocrPostMs))
            append(" cleanSegMs=").append(fmtMs(textCleanSegMs))
            append(" trInfMs=").append(fmtMs(translationInferMs))
            append(" inpaintMs=").append(fmtMs(inpaintMs))
            append(" typesetMs=").append(fmtMs(typesettingMs))
            append(" compositeMs=").append(fmtMs(compositingMs))
        } else {
            append(" colInfMs=").append(fmtMs(colorInferMs))
            append(" colPostMs=").append(fmtMs(colorPostMs))
        }
        append(" encodeMs=").append(fmtMs(encodingMs))
        append(" cacheMs=").append(fmtMs(cacheOpsMs))
        append(" inferSumMs=").append(fmtMs(inferenceTotalMs))
        append(" totalMs=").append(fmtMs(totalMs))
        append(" heapMb=").append(heapUsedMb)
        if (nativeHeapMb >= 0L) append(" nativeMb=").append(nativeHeapMb)
    }

    private fun fmtMs(v: Double): String = "%.2f".format(java.util.Locale.US, v)
}
