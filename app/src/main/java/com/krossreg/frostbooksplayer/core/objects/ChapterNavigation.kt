package com.krossreg.frostbooksplayer.core.objects

internal object ChapterNavigation {
    const val PREVIOUS_RESTART_THRESHOLD_SECONDS = 3f

    fun previousIndex(currentIndex: Int, elapsedSeconds: Float): Int =
        if (
            currentIndex <= 0 ||
            elapsedSeconds.coerceAtLeast(0f) >= PREVIOUS_RESTART_THRESHOLD_SECONDS
        ) {
            currentIndex.coerceAtLeast(0)
        } else {
            currentIndex - 1
        }
}
