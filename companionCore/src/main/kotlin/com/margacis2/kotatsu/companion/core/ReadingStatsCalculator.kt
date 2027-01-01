package com.margacis2.kotatsu.companion.core

import kotlinx.serialization.Serializable
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import kotlin.math.max

@Serializable
data class ReadingActivityRecord(
    val sessionId: String,
    val mangaId: Long,
    val mangaTitle: String,
    val dayKey: Int, // yyyyMMdd in user local time
    val startedAtMs: Long,
    val durationMs: Long,
    val pagesRead: Int,
    val chaptersCompleted: Int = 0,
    val mangaCompleted: Int = 0
)

enum class StatsTimePeriod(val label: String) {
    TODAY("Today"),
    WEEK("This Week"),
    MONTH("This Month"),
    YEAR("This Year"),
    ALL_TIME("All Time")
}

data class TopReadMangaStat(
    val mangaId: Long,
    val title: String,
    val totalDurationMs: Long,
    val totalPagesRead: Int,
    val chaptersCompleted: Int
)

data class HeatmapDayCell(
    val date: LocalDate,
    val dayKey: Int,
    val durationMs: Long,
    val pagesRead: Int,
    val level: Int // 0..4 intensity
)

data class ReadingStatsSummary(
    val period: StatsTimePeriod,
    val totalDurationMs: Long,
    val totalPagesRead: Int,
    val chaptersCompleted: Int,
    val mangaCompleted: Int,
    val sessionsCount: Int,
    val currentStreakDays: Int,
    val longestStreakDays: Int,
    val topManga: List<TopReadMangaStat>,
    val heatmapDays: List<HeatmapDayCell>
)

/**
 * Pure local-first reading activity aggregator computing period totals, reading streaks,
 * most-read series, and 12-week heatmap activity without external telemetry.
 */
object ReadingStatsCalculator {
    private val dayFmt = DateTimeFormatter.BASIC_ISO_DATE // yyyyMMdd

    fun toDayKey(date: LocalDate): Int = date.year * 10000 + date.monthValue * 100 + date.dayOfMonth

    fun fromDayKey(dayKey: Int): LocalDate? = runCatching {
        val y = dayKey / 10000
        val m = (dayKey / 100) % 100
        val d = dayKey % 100
        LocalDate.of(y, m, d)
    }.getOrNull()

    fun formatDuration(durationMs: Long): String {
        val totalMinutes = (durationMs.coerceAtLeast(0L) / 60_000L)
        if (totalMinutes < 1L) {
            val sec = (durationMs.coerceAtLeast(0L) / 1000L)
            return "${sec}s"
        }
        val hours = totalMinutes / 60L
        val mins = totalMinutes % 60L
        return if (hours > 0L) "${hours}h ${mins}m" else "${mins}m"
    }

    fun summarize(
        records: List<ReadingActivityRecord>,
        period: StatsTimePeriod,
        today: LocalDate = LocalDate.now()
    ): ReadingStatsSummary {
        val minDayKey = when (period) {
            StatsTimePeriod.TODAY -> toDayKey(today)
            StatsTimePeriod.WEEK -> toDayKey(today.minusDays(6))
            StatsTimePeriod.MONTH -> toDayKey(today.minusDays(29))
            StatsTimePeriod.YEAR -> toDayKey(today.minusDays(364))
            StatsTimePeriod.ALL_TIME -> Int.MIN_VALUE
        }
        val filtered = records.filter { it.dayKey >= minDayKey && (it.pagesRead > 0 || it.durationMs > 0L || it.chaptersCompleted > 0) }
        val totalDuration = filtered.sumOf { it.durationMs.coerceAtLeast(0L) }
        val totalPages = filtered.sumOf { it.pagesRead.coerceAtLeast(0) }
        val totalChapters = filtered.sumOf { it.chaptersCompleted.coerceAtLeast(0) }
        val totalMangaDone = filtered.sumOf { it.mangaCompleted.coerceAtLeast(0) }

        val topManga = filtered
            .groupBy { it.mangaId }
            .values
            .map { group ->
                val title = group.lastOrNull { it.mangaTitle.isNotBlank() }?.mangaTitle ?: "Manga #${group.first().mangaId}"
                TopReadMangaStat(
                    mangaId = group.first().mangaId,
                    title = title,
                    totalDurationMs = group.sumOf { it.durationMs.coerceAtLeast(0L) },
                    totalPagesRead = group.sumOf { it.pagesRead.coerceAtLeast(0) },
                    chaptersCompleted = group.sumOf { it.chaptersCompleted.coerceAtLeast(0) }
                )
            }
            .sortedWith(compareByDescending<TopReadMangaStat> { it.totalDurationMs }.thenByDescending { it.totalPagesRead })
            .take(8)

        // Streaks across all recorded history
        val activeDates = records
            .filter { it.pagesRead > 0 || it.durationMs >= 5_000L }
            .mapNotNull { fromDayKey(it.dayKey) }
            .toSortedSet()

        var longestStreak = 0
        var run = 0
        var prevDate: LocalDate? = null
        for (d in activeDates) {
            run = if (prevDate != null && prevDate.plusDays(1) == d) run + 1 else 1
            longestStreak = max(longestStreak, run)
            prevDate = d
        }

        var currentStreak = 0
        var cursor = when {
            today in activeDates -> today
            today.minusDays(1) in activeDates -> today.minusDays(1)
            else -> null
        }
        while (cursor != null && cursor in activeDates) {
            currentStreak++
            cursor = cursor.minusDays(1)
        }

        // 84-day (12-week) activity heatmap
        val byDay = records.groupBy { it.dayKey }
        val rawCells = (83 downTo 0).map { daysAgo ->
            val d = today.minusDays(daysAgo.toLong())
            val key = toDayKey(d)
            val dayRecs = byDay[key].orEmpty()
            Triple(
                d,
                key,
                dayRecs.sumOf { it.durationMs.coerceAtLeast(0L) } to dayRecs.sumOf { it.pagesRead.coerceAtLeast(0) }
            )
        }
        val maxPages = rawCells.maxOfOrNull { it.third.second }?.coerceAtLeast(1) ?: 1
        val heatmap = rawCells.map { (d, key, pair) ->
            val (dur, pgs) = pair
            val level = when {
                pgs <= 0 && dur < 5_000L -> 0
                pgs <= maxOf(5, maxPages / 4) -> 1
                pgs <= maxOf(15, maxPages / 2) -> 2
                pgs <= maxOf(30, (maxPages * 3) / 4) -> 3
                else -> 4
            }
            HeatmapDayCell(date = d, dayKey = key, durationMs = dur, pagesRead = pgs, level = level)
        }

        return ReadingStatsSummary(
            period = period,
            totalDurationMs = totalDuration,
            totalPagesRead = totalPages,
            chaptersCompleted = totalChapters,
            mangaCompleted = totalMangaDone,
            sessionsCount = filtered.size,
            currentStreakDays = currentStreak,
            longestStreakDays = longestStreak,
            topManga = topManga,
            heatmapDays = heatmap
        )
    }
}
