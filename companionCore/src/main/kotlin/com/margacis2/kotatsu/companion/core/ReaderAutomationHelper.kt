package com.margacis2.kotatsu.companion.core

/**
 * Shared refresh-rate-independent math and boundary state decisions for Reader Automation
 * (Auto-Scroll and Auto-Swipe) across Desktop and Android.
 */
object ReaderAutomationHelper {
    const val MIN_SCROLL_SPEED = 1.0f
    const val MAX_SCROLL_SPEED = 14.0f
    const val DEFAULT_SCROLL_SPEED = 3.5f // 1.0x at 60Hz

    const val MIN_SWIPE_INTERVAL_SEC = 2.0f
    const val MAX_SWIPE_INTERVAL_SEC = 30.0f
    const val DEFAULT_SWIPE_INTERVAL_SEC = 6.0f

    const val MIN_BOUNDARY_DELAY_SEC = 1.0f
    const val MAX_BOUNDARY_DELAY_SEC = 10.0f
    const val DEFAULT_BOUNDARY_DELAY_SEC = 3.0f

    enum class BoundaryOutcome {
        CONTINUE_SAME_CHAPTER,
        ADVANCE_NEXT_CHAPTER,
        STOP_AT_END
    }

    /**
     * Converts elapsed wall-clock frame time into pixels scrolled so 60Hz, 90Hz, 120Hz,
     * and 144Hz displays advance at identical visual speed without frame-drop leaps.
     */
    fun computeFrameScrollDeltaPx(elapsedMillis: Long, baseSpeedPer16Ms: Float): Float {
        if (elapsedMillis <= 0L) return 0f
        val clampedMs = elapsedMillis.coerceAtMost(50L).toFloat()
        val clampedSpeed = baseSpeedPer16Ms.coerceIn(MIN_SCROLL_SPEED, MAX_SCROLL_SPEED)
        return clampedSpeed * (clampedMs / 16.6667f)
    }

    fun formatSpeedMultiplier(baseSpeedPer16Ms: Float): String {
        val ratio = (baseSpeedPer16Ms.coerceIn(MIN_SCROLL_SPEED, MAX_SCROLL_SPEED)) / DEFAULT_SCROLL_SPEED
        val tenths = kotlin.math.round(ratio * 10f) / 10f
        return "${tenths}x"
    }

    fun clampIntervalMillis(intervalSec: Float): Long {
        val clamped = intervalSec.coerceIn(MIN_SWIPE_INTERVAL_SEC, MAX_SWIPE_INTERVAL_SEC)
        return (clamped * 1000f).toLong()
    }

    fun clampBoundaryDelayMillis(delaySec: Float): Long {
        val clamped = delaySec.coerceIn(MIN_BOUNDARY_DELAY_SEC, MAX_BOUNDARY_DELAY_SEC)
        return (clamped * 1000f).toLong()
    }

    fun resolveEndOfChapter(
        canAdvanceWithinChapter: Boolean,
        autoNextChapter: Boolean,
        hasNextChapter: Boolean
    ): BoundaryOutcome = when {
        canAdvanceWithinChapter -> BoundaryOutcome.CONTINUE_SAME_CHAPTER
        autoNextChapter && hasNextChapter -> BoundaryOutcome.ADVANCE_NEXT_CHAPTER
        else -> BoundaryOutcome.STOP_AT_END
    }
}
