package com.krossreg.frostbooksplayer.core.objects

/** Calculates a short context rewind from the time an audiobook stayed paused. */
object AutoRewind {
    private const val MIN_REWIND_SECONDS = 2f
    private const val MAX_REWIND_SECONDS = 15f
    private const val PAUSE_TO_REWIND_RATIO = 5_000f

    /**
     * Rewinds one second for every five seconds paused, clamped to 2–15 seconds.
     * Consequently every pause shorter than ten seconds rewinds exactly two seconds.
     */
    fun secondsForPause(pauseDurationMillis: Long): Float =
        (pauseDurationMillis.coerceAtLeast(0L) / PAUSE_TO_REWIND_RATIO)
            .coerceIn(MIN_REWIND_SECONDS, MAX_REWIND_SECONDS)
}
