package com.krossreg.frostbooksplayer.core.audio

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers

class SleepTimer(
    private val scope: CoroutineScope,
    private val onTimerExpired: () -> Unit,
) {
    private var job: Job? = null
    private var stopAtEndOfChapter: Boolean = false

    val isEndOfChapter: Boolean get() = stopAtEndOfChapter

    fun setTimer(minutes: Int) {
        stopAtEndOfChapter = false
        job?.cancel()
        job = scope.launch {
            delay(minutes * 60 * 1000L)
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
}
