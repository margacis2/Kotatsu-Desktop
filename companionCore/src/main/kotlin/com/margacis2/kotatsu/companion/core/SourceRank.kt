package com.margacis2.kotatsu.companion.core

import kotlin.math.min
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Pure-JVM per-source reliability & latency statistics used for local source ranking
 * and circuit-breaker backoff across Android and Desktop.
 */
data class SourceRankStats(
    val okCount: Int = 0,
    val failCount: Int = 0,
    val emptyCount: Int = 0,
    val cfCount: Int = 0,
    val latencyEmaMs: Double = -1.0,
    val consecutiveFails: Int = 0,
    val breakerOpenUntilMs: Long = 0L,
    val lastSuccessAtMs: Long = 0L,
    val lastErrorAtMs: Long = 0L
) {
    val totalRequests: Int get() = okCount + failCount
}

/**
 * Reliability + latency scorer & exponential circuit breaker modeled after Tsukimi's SourceRank.
 */
object SourceRank {

    private const val Z_95 = 1.96
    private const val BASE_BACKOFF_MS = 2L * 60L * 1000L // 2 minutes
    private const val MAX_BACKOFF_MS = 6L * 60L * 60L * 1000L // 6 hours
    private const val CIRCUIT_FAIL_THRESHOLD = 5
    const val DEFAULT_EXPLORATION_RATE = 0.15

    fun wilsonLowerBound(ok: Int, total: Int): Double {
        if (total <= 0) return 0.5 // Neutral prior for untested sources
        val p = ok.toDouble().coerceIn(0.0, total.toDouble()) / total.toDouble()
        val n = total.toDouble()
        val z2 = Z_95 * Z_95
        val denom = 1.0 + z2 / n
        val center = p + z2 / (2.0 * n)
        val margin = Z_95 * sqrt((p * (1.0 - p) + z2 / (4.0 * n)) / n)
        return ((center - margin) / denom).coerceIn(0.0, 1.0)
    }

    fun recordSuccess(
        prev: SourceRankStats?,
        latencyMs: Long,
        nowMs: Long = System.currentTimeMillis()
    ): SourceRankStats {
        val base = prev ?: SourceRankStats()
        val clampedLatency = latencyMs.coerceAtLeast(1L).toDouble()
        val nextEma = if (base.latencyEmaMs > 0.0) {
            base.latencyEmaMs * 0.7 + clampedLatency * 0.3
        } else {
            clampedLatency
        }
        return base.copy(
            okCount = base.okCount + 1,
            latencyEmaMs = nextEma,
            consecutiveFails = 0,
            breakerOpenUntilMs = 0L,
            lastSuccessAtMs = nowMs
        )
    }

    fun recordEmpty(
        prev: SourceRankStats?,
        latencyMs: Long,
        nowMs: Long = System.currentTimeMillis()
    ): SourceRankStats {
        val base = prev ?: SourceRankStats()
        val clampedLatency = latencyMs.coerceAtLeast(1L).toDouble()
        val nextEma = if (base.latencyEmaMs > 0.0) {
            base.latencyEmaMs * 0.7 + clampedLatency * 0.3
        } else {
            clampedLatency
        }
        return base.copy(
            okCount = base.okCount + 1,
            emptyCount = base.emptyCount + 1,
            latencyEmaMs = nextEma,
            consecutiveFails = 0,
            breakerOpenUntilMs = 0L,
            lastSuccessAtMs = nowMs
        )
    }

    fun recordFailure(
        prev: SourceRankStats?,
        latencyMs: Long,
        isCloudflare: Boolean = false,
        nowMs: Long = System.currentTimeMillis()
    ): SourceRankStats {
        val base = prev ?: SourceRankStats()
        val nextFails = base.consecutiveFails + 1
        val nextOpenUntil = if (nextFails >= CIRCUIT_FAIL_THRESHOLD) {
            val shift = (nextFails - CIRCUIT_FAIL_THRESHOLD).coerceIn(0, 10)
            val backoff = (BASE_BACKOFF_MS shl shift).coerceAtMost(MAX_BACKOFF_MS)
            nowMs + backoff
        } else {
            base.breakerOpenUntilMs
        }
        val clampedLatency = latencyMs.coerceAtLeast(1L).toDouble()
        val nextEma = if (base.latencyEmaMs > 0.0) {
            base.latencyEmaMs * 0.8 + clampedLatency * 0.2
        } else {
            clampedLatency
        }
        return base.copy(
            failCount = base.failCount + 1,
            cfCount = base.cfCount + if (isCloudflare) 1 else 0,
            latencyEmaMs = nextEma,
            consecutiveFails = nextFails,
            breakerOpenUntilMs = nextOpenUntil,
            lastErrorAtMs = nowMs
        )
    }

    fun isCircuitOpen(stats: SourceRankStats?, nowMs: Long = System.currentTimeMillis()): Boolean {
        val s = stats ?: return false
        return s.breakerOpenUntilMs > nowMs
    }

    fun compositeScore(stats: SourceRankStats?, nowMs: Long = System.currentTimeMillis()): Double {
        if (stats == null || stats.totalRequests == 0) return 0.50
        if (isCircuitOpen(stats, nowMs)) return 0.0

        val total = stats.totalRequests
        val wilson = wilsonLowerBound(stats.okCount, total)
        val cfRate = (stats.cfCount.toDouble() / total.toDouble()).coerceIn(0.0, 1.0)
        val emptyRate = if (stats.okCount > 0) {
            (stats.emptyCount.toDouble() / stats.okCount.toDouble()).coerceIn(0.0, 1.0)
        } else {
            0.0
        }
        val cfPenalty = (cfRate * 0.6).coerceIn(0.0, 0.85)
        val emptyPenalty = (emptyRate * 0.35).coerceIn(0.0, 0.50)

        // Normalized latency score: 300ms -> ~0.95, 2000ms -> ~0.72, 10000ms -> ~0.28
        val lat = if (stats.latencyEmaMs > 0.0) stats.latencyEmaMs else 1500.0
        val latencyWeight = (1.0 / (1.0 + (lat / 4500.0))).coerceIn(0.20, 1.0)

        val confidence = min(1.0, total.toDouble() / 10.0)
        val measured = wilson * (1.0 - cfPenalty) * (1.0 - emptyPenalty) * latencyWeight
        return (measured * confidence) + (0.50 * (1.0 - confidence))
    }

    /**
     * Orders [candidates] so fast reliable sources appear first, while reserving ~[explorationRate]
     * slots for untested/low-confidence sources and skipping/demoting open-circuit sources.
     */
    fun <T> orderSources(
        candidates: List<T>,
        statsByKey: Map<String, SourceRankStats>,
        keyOf: (T) -> String,
        explorationRate: Double = DEFAULT_EXPLORATION_RATE,
        skipOpenCircuits: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
        random: Random? = null
    ): List<T> {
        if (candidates.size <= 1) return candidates
        val openCircuits = mutableListOf<T>()
        val active = mutableListOf<T>()
        for (item in candidates) {
            val st = statsByKey[keyOf(item)]
            if (isCircuitOpen(st, nowMs)) {
                openCircuits.add(item)
            } else {
                active.add(item)
            }
        }

        val lowConfidence = active.filter { (statsByKey[keyOf(it)]?.totalRequests ?: 0) < 3 }
        val rankedHigh = active
            .filter { (statsByKey[keyOf(it)]?.totalRequests ?: 0) >= 3 }
            .sortedByDescending { compositeScore(statsByKey[keyOf(it)], nowMs) }

        val merged = if (rankedHigh.isEmpty()) {
            active.sortedByDescending { compositeScore(statsByKey[keyOf(it)], nowMs) }
        } else if (lowConfidence.isEmpty() || explorationRate <= 0.0) {
            rankedHigh + lowConfidence
        } else {
            val exploratoryPool = if (random != null) lowConfidence.shuffled(random) else lowConfidence
            val exploreCount = (active.size * explorationRate).toInt().coerceAtLeast(1).coerceAtMost(exploratoryPool.size)
            val chosenExplore = exploratoryPool.take(exploreCount)
            val remainingExplore = exploratoryPool.drop(exploreCount)
            val out = mutableListOf<T>()
            var hIdx = 0
            var eIdx = 0
            // Interleave 1 exploratory source every ~5 ranked sources after top-3
            var step = 0
            while (hIdx < rankedHigh.size || eIdx < chosenExplore.size) {
                if (step >= 3 && (step % 5 == 3) && eIdx < chosenExplore.size) {
                    out.add(chosenExplore[eIdx++])
                } else if (hIdx < rankedHigh.size) {
                    out.add(rankedHigh[hIdx++])
                } else {
                    out.add(chosenExplore[eIdx++])
                }
                step++
            }
            out.addAll(remainingExplore)
            out
        }

        return if (skipOpenCircuits) merged else merged + openCircuits
    }
}
