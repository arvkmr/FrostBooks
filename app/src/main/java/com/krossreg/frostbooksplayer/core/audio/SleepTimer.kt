package com.krossreg.frostbooksplayer.core.audio

import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers

class SleepTimer(
    private val scope: CoroutineScope,
    private val onTimerExpired: () -> Unit,
    /** Called during the fade window with a 1f→0f volume multiplier. */
    private val onFadeVolume: (Float) -> Unit = {},
) {
    private var job: Job? = null
    private var stopAtEndOfChapter: Boolean = false
    private var endElapsedRealtime: Long = 0L

    val isEndOfChapter: Boolean get() = stopAtEndOfChapter

    /** True while either a fixed-duration countdown or an end-of-chapter stop is armed. */
    val isActive: Boolean get() = job?.isActive == true || stopAtEndOfChapter

    /**
     * Milliseconds left on a fixed-duration timer, or null when none is running
     * (cancelled, expired, or in end-of-chapter mode).
     */
    val remainingMillis: Long?
        get() = if (job?.isActive == true) {
            (endElapsedRealtime - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
        } else null

    fun setTimer(minutes: Int, fadeOut: Boolean = false) {
        stopAtEndOfChapter = false
        job?.cancel()
        val totalMs = minutes * 60 * 1000L
        endElapsedRealtime = SystemClock.elapsedRealtime() + totalMs
        job = scope.launch {
            val fadeMs = if (fadeOut) FADE_DURATION_MS.coerceAtMost(totalMs) else 0L
            // Play normally until the fade window, then ramp the volume down to 0
            // over the final stretch so the timer ends on a gentle fade rather than
            // an abrupt cut.
            delay(totalMs - fadeMs)
            if (fadeMs > 0) {
                val stepMs = fadeMs / FADE_STEPS
                for (step in 1..FADE_STEPS) {
                    delay(stepMs)
                    val factor = (1f - step.toFloat() / FADE_STEPS).coerceIn(0f, 1f)
                    withContext(Dispatchers.Main) { onFadeVolume(factor) }
                }
            }
            withContext(Dispatchers.Main) { onTimerExpired() }
        }
    }

    fun setEndOfChapter() {
        job?.cancel()
        stopAtEndOfChapter = true
    }

    fun cancel() {
        job?.cancel()
        stopAtEndOfChapter = false
    }

    fun consumeEndOfChapterFlag(): Boolean {
        if (stopAtEndOfChapter) {
            stopAtEndOfChapter = false
            return true
        }
        return false
    }

    companion object {
        private const val FADE_DURATION_MS = 30_000L
        private const val FADE_STEPS = 30
    }
}
