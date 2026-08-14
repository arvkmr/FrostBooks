package com.krossreg.frostbooksplayer.ui.reader

/** Keeps highlights visible while advancing the viewport in page-sized steps. */
object ReaderHighlightScrollPolicy {
    fun targetScrollY(
        currentScrollY: Int,
        viewportTop: Int,
        viewportBottom: Int,
        highlightTop: Int,
        highlightBottom: Int,
    ): Int? {
        if (viewportBottom <= viewportTop || highlightBottom <= highlightTop) return null
        if (highlightTop >= viewportTop && highlightBottom <= viewportBottom) return null

        val viewportHeight = viewportBottom - viewportTop
        val highlightHeight = highlightBottom - highlightTop
        val delta = when {
            highlightHeight > viewportHeight && highlightTop < viewportTop -> highlightTop - viewportTop
            highlightHeight > viewportHeight -> highlightTop - viewportTop
            highlightTop < viewportTop -> highlightTop - viewportTop
            // When reading forward reaches the bottom, put the current sentence at
            // the top once. Following sentences can then travel down the fresh page
            // without triggering a small scroll for every line.
            else -> highlightTop - viewportTop
        }
        return (currentScrollY + delta).coerceAtLeast(0)
    }
}
