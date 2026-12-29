package com.kishore.kotatsu.companion.core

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
