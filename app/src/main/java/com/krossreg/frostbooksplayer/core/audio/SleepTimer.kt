package com.krossreg.frostbooksplayer.core.audio

import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import kotlin.math.abs

class SleepTimer(
    private val scope: CoroutineScope,
    private val onTimerExpired: () -> Unit,
    /** Called during the fade window with a 1f→0f volume multiplier. */
    private val onFadeVolume: (Float) -> Unit = {},
) {
    private var job: Job? = null
    private var stopAtEndOfChapter: Boolean = false
    private var fadeAtEndOfChapter: Boolean = false
    private var endOfChapterFadeFactor: Float = 1f
    private var endElapsedRealtime: Long = 0L

    val isEndOfChapter: Boolean get() = stopAtEndOfChapter
    val isEndOfChapterFadeOut: Boolean get() = stopAtEndOfChapter && fadeAtEndOfChapter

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
        fadeAtEndOfChapter = false
        endOfChapterFadeFactor = 1f
        job?.cancel()
        val totalMs = minutes * 60 * 1000L
        endElapsedRealtime = SystemClock.elapsedRealtime() + totalMs
        job = scope.launch {
            // Reserve a brief silent endpoint within the selected duration. This lets
            // the audio thread process the final zero-volume update without making
            // the timer finish late.
            val fadeWindowMs = if (fadeOut) {
                (FADE_DURATION_MS + SILENCE_SETTLE_MS).coerceAtMost(totalMs)
            } else {
                0L
            }
            val silenceSettleMs = SILENCE_SETTLE_MS.coerceAtMost(fadeWindowMs)
            val fadeMs = fadeWindowMs - silenceSettleMs
            // Play normally until the fade window, then ramp the volume down to 0
            // over the final stretch so the timer ends on a gentle fade rather than
            // an abrupt cut.
            delay(totalMs - fadeWindowMs)
            if (fadeMs > 0) {
                val stepMs = fadeMs / FADE_STEPS
                var appliedFactor = 1f
                for (step in 1..FADE_STEPS) {
                    delay(stepMs)
                    appliedFactor = (1f - step.toFloat() / FADE_STEPS).coerceIn(0f, 1f)
                    withContext(Dispatchers.Main) { onFadeVolume(appliedFactor) }
                }
                // Keep expiry safe even if the number of ramp steps changes later:
                // pausing is forbidden while the last requested ExoPlayer volume is
                // still above the audible tail threshold.
                if (appliedFactor > MAX_VOLUME_BEFORE_EXPIRY) {
                    withContext(Dispatchers.Main) { onFadeVolume(MAX_VOLUME_BEFORE_EXPIRY) }
                }
                // The volume update is forwarded to ExoPlayer's own looper. Give it
                // a moment to apply and render the final 0-volume frame before
                // pause() is queued, otherwise the last audible fade level is cut off.
                delay(silenceSettleMs)
            }
            withContext(Dispatchers.Main) { onTimerExpired() }
        }
    }

    fun setEndOfChapter(fadeOut: Boolean = false) {
        job?.cancel()
        stopAtEndOfChapter = true
        fadeAtEndOfChapter = fadeOut
        endOfChapterFadeFactor = 1f
    }

    /**
     * Applies a progress-driven ramp over the final 30 seconds of the chapter.
     * Chapter-relative progress is used so this also works for chapters sharing an M4B file.
     */
    fun onPlaybackProgress(elapsedSeconds: Float, durationSeconds: Float) {
        if (!stopAtEndOfChapter || !fadeAtEndOfChapter ||
            !elapsedSeconds.isFinite() || !durationSeconds.isFinite() || durationSeconds <= 0f
        ) {
            return
        }

        val remainingSeconds = (durationSeconds - elapsedSeconds).coerceAtLeast(0f)
        val factor = (remainingSeconds / (FADE_DURATION_MS / 1000f)).coerceIn(0f, 1f)
        if (abs(factor - endOfChapterFadeFactor) >= MIN_FADE_FACTOR_CHANGE) {
            endOfChapterFadeFactor = factor
            onFadeVolume(factor)
        }
    }

    fun cancel() {
        job?.cancel()
        stopAtEndOfChapter = false
        fadeAtEndOfChapter = false
        endOfChapterFadeFactor = 1f
    }

    fun consumeEndOfChapterFlag(): Boolean {
        if (stopAtEndOfChapter) {
            stopAtEndOfChapter = false
            if (fadeAtEndOfChapter && endOfChapterFadeFactor > 0f) {
                // Queue the final zero-volume command before AudioBookPlayer queues pause().
                endOfChapterFadeFactor = 0f
                onFadeVolume(0f)
            }
            fadeAtEndOfChapter = false
            return true
        }
        return false
    }

    companion object {
        private const val FADE_DURATION_MS = 30_000L
        private const val FADE_STEPS = 30
        private const val SILENCE_SETTLE_MS = 500L
        private const val MAX_VOLUME_BEFORE_EXPIRY = 0.1f
        private const val MIN_FADE_FACTOR_CHANGE = 0.001f
    }
}
