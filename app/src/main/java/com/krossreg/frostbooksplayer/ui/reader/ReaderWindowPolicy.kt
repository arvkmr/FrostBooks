package com.krossreg.frostbooksplayer.ui.reader

internal data class ReaderWindowLoadRequest(
    val previous: Boolean = false,
    val next: Boolean = false
)

/**
 * Decides which side of the rendered chapter window needs extending.
 *
 * This deliberately uses the viewport edges instead of the scroll range. A
 * chapter shorter than the screen has no scroll range, but still needs its
 * neighbors loaded so the reader behaves like one continuous document.
 */
internal object ReaderWindowPolicy {
    fun decide(
        scrollY: Int,
        contentHeight: Int,
        viewportHeight: Int,
        preloadThreshold: Int,
        lowestLoadedChapter: Int,
        highestLoadedChapter: Int,
        lastChapterIndex: Int,
        isInitialChapterReady: Boolean,
        isLoadingPrevious: Boolean,
        isLoadingNext: Boolean
    ): ReaderWindowLoadRequest {
        if (
            !isInitialChapterReady ||
            contentHeight <= 0 ||
            viewportHeight <= 0 ||
            lastChapterIndex < 0
        ) {
            return ReaderWindowLoadRequest()
        }

        val safeScrollY = scrollY.coerceAtLeast(0)
        val distanceToBottom = contentHeight - (safeScrollY + viewportHeight)
        val nearTop = safeScrollY <= preloadThreshold
        val nearBottom = distanceToBottom <= preloadThreshold

        return ReaderWindowLoadRequest(
            previous = nearTop && lowestLoadedChapter > 0 && !isLoadingPrevious,
            next = nearBottom && highestLoadedChapter < lastChapterIndex && !isLoadingNext
        )
    }
}
