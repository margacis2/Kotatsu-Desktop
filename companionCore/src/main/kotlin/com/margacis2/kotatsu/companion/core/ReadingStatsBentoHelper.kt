package com.margacis2.kotatsu.companion.core

import java.time.LocalDate
import java.time.format.TextStyle
import java.util.Locale
import kotlin.math.roundToInt

data class PeriodComparison(
    val currentDurationMs: Long,
    val previousDurationMs: Long,
    val deltaPercent: Int,
    val hasPreviousData: Boolean
)

data class DayBarPoint(
    val dayKey: Int,
    val shortDayLabel: String,
    val durationMs: Long,
    val pagesRead: Int,
    val isToday: Boolean,
    val isPeak: Boolean
)

/**
 * Pure-JVM presentation helpers for the Bento-style Reading Statistics dashboard
 * without altering existing [ReadingStatsCalculator] public contracts.
 */
object ReadingStatsBentoHelper {

    private fun dayKeysInRange(startInclusive: LocalDate, endInclusive: LocalDate): Set<Int> {
        val keys = HashSet<Int>()
        var cursor = startInclusive
        while (!cursor.isAfter(endInclusive)) {
            keys.add(ReadingStatsCalculator.toDayKey(cursor))
            cursor = cursor.plusDays(1)
        }
        return keys
    }

    fun computePeriodComparison(
        records: List<ReadingActivityRecord>,
        period: StatsTimePeriod,
        today: LocalDate = LocalDate.now()
    ): PeriodComparison {
        val currentRange: Pair<LocalDate, LocalDate>?
        val previousRange: Pair<LocalDate, LocalDate>?
        when (period) {
            StatsTimePeriod.TODAY -> {
                currentRange = today to today
                val yesterday = today.minusDays(1)
                previousRange = yesterday to yesterday
            }
            StatsTimePeriod.WEEK -> {
                currentRange = today.minusDays(6) to today
                previousRange = today.minusDays(13) to today.minusDays(7)
            }
            StatsTimePeriod.MONTH -> {
                currentRange = today.minusDays(29) to today
                previousRange = today.minusDays(59) to today.minusDays(30)
            }
            StatsTimePeriod.YEAR -> {
                currentRange = today.minusDays(364) to today
                previousRange = today.minusDays(729) to today.minusDays(365)
            }
            StatsTimePeriod.ALL_TIME -> {
                currentRange = null
                previousRange = null
            }
        }

        val currentKeys = currentRange?.let { dayKeysInRange(it.first, it.second) }
        val prevKeys = previousRange?.let { dayKeysInRange(it.first, it.second) }

        val currentMs = records.sumOf { rec ->
            if (currentKeys == null || rec.dayKey in currentKeys) rec.durationMs else 0L
        }
        val prevMs = if (prevKeys == null) {
            0L
        } else {
            records.sumOf { rec -> if (rec.dayKey in prevKeys) rec.durationMs else 0L }
        }
        val hasPrev = prevKeys != null && prevMs > 0L
        val delta = if (hasPrev) {
            (((currentMs - prevMs).toDouble() / prevMs.toDouble()) * 100.0).roundToInt()
        } else {
            0
        }
        return PeriodComparison(
            currentDurationMs = currentMs,
            previousDurationMs = prevMs,
            deltaPercent = delta,
            hasPreviousData = hasPrev
        )
    }

    fun computeLastSevenDaysBars(
        records: List<ReadingActivityRecord>,
        today: LocalDate = LocalDate.now()
    ): List<DayBarPoint> {
        val byDay = records.groupBy { it.dayKey }
        val raw = (6L downTo 0L).map { offset ->
            val day = today.minusDays(offset)
            val key = ReadingStatsCalculator.toDayKey(day)
            val dayRecords = byDay[key].orEmpty()
            Triple(
                day,
                dayRecords.sumOf { it.durationMs.coerceAtLeast(0L) },
                dayRecords.sumOf { it.pagesRead.coerceAtLeast(0) }
            )
        }
        val maxDur = raw.maxOfOrNull { it.second } ?: 0L
        return raw.map { (day, dur, pages) ->
            DayBarPoint(
                dayKey = ReadingStatsCalculator.toDayKey(day),
                shortDayLabel = day.dayOfWeek.getDisplayName(TextStyle.SHORT, Locale.ENGLISH).take(3),
                durationMs = dur,
                pagesRead = pages,
                isToday = day == today,
                isPeak = maxDur > 0L && dur == maxDur
            )
        }
    }

    fun formatCompactNumber(count: Int): String = when {
        count >= 1_000_000 -> String.format(Locale.US, "%.1fM", count / 1_000_000.0)
        count >= 10_000 -> String.format(Locale.US, "%.0fK", count / 1_000.0)
        count >= 1_000 -> String.format(Locale.US, "%.1fK", count / 1_000.0)
        else -> count.toString()
    }
}
