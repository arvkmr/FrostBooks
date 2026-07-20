package com.krossreg.frostbooksplayer.ui.fragments

internal const val SKIP_REPEAT_WINDOW_MILLIS = 1_200L

internal class SkipTapSequence(
    private val repeatWindowMillis: Long = SKIP_REPEAT_WINDOW_MILLIS
) {
    private var lastTapMillis: Long? = null
    private var currentSeconds: Long? = null

    fun next(configuredSeconds: Int, tapTimeMillis: Long): Long {
        val baseSeconds = configuredSeconds.toLong().coerceIn(1L, Int.MAX_VALUE.toLong())
        val previousTapMillis = lastTapMillis
        val isRepeatedTap = previousTapMillis != null &&
            tapTimeMillis - previousTapMillis in 0..repeatWindowMillis

        val durationSeconds = if (isRepeatedTap) {
            currentSeconds?.saturatedDouble() ?: baseSeconds
        } else {
            baseSeconds
        }

        currentSeconds = durationSeconds
        lastTapMillis = tapTimeMillis
        return durationSeconds
    }

    fun reset() {
        lastTapMillis = null
        currentSeconds = null
    }

    private fun Long.saturatedDouble(): Long =
        if (this > Int.MAX_VALUE.toLong() / 2L) Int.MAX_VALUE.toLong() else this * 2L
}

internal fun formatSkipDuration(seconds: Long): String =
    if (seconds >= 60L && seconds % 60L == 0L) {
        "${seconds / 60L}m"
    } else {
        seconds.toString()
    }
