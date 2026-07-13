package com.krossreg.frostbooksplayer.ui.reader

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReaderWindowPolicyTest {

    @Test
    fun `short first chapter requests next without a scroll range`() {
        val request = decide(
            contentHeight = 400,
            viewportHeight = 1_000,
            lowestLoadedChapter = 0,
            highestLoadedChapter = 0
        )

        assertFalse(request.previous)
        assertTrue(request.next)
    }

    @Test
    fun `window does not expand before initial chapter is ready to draw`() {
        val request = decide(
            contentHeight = 400,
            viewportHeight = 1_000,
            lowestLoadedChapter = 4,
            highestLoadedChapter = 4,
            isInitialChapterReady = false
        )

        assertFalse(request.previous)
        assertFalse(request.next)
    }

    @Test
    fun `short middle chapter can extend both directions independently`() {
        val request = decide(
            contentHeight = 400,
            viewportHeight = 1_000,
            lowestLoadedChapter = 4,
            highestLoadedChapter = 4
        )

        assertTrue(request.previous)
        assertTrue(request.next)
    }

    @Test
    fun `approaching bottom requests next before exact edge`() {
        val request = decide(
            scrollY = 750,
            contentHeight = 2_000,
            viewportHeight = 1_000,
            lowestLoadedChapter = 2,
            highestLoadedChapter = 3
        )

        assertFalse(request.previous)
        assertTrue(request.next)
    }

    @Test
    fun `loading next does not block a needed previous chapter`() {
        val request = decide(
            scrollY = 0,
            contentHeight = 2_000,
            viewportHeight = 1_000,
            lowestLoadedChapter = 3,
            highestLoadedChapter = 4,
            isLoadingNext = true
        )

        assertTrue(request.previous)
        assertFalse(request.next)
    }

    @Test
    fun `loading previous does not block a needed next chapter`() {
        val request = decide(
            scrollY = 750,
            contentHeight = 2_000,
            viewportHeight = 1_000,
            lowestLoadedChapter = 3,
            highestLoadedChapter = 4,
            isLoadingPrevious = true
        )

        assertFalse(request.previous)
        assertTrue(request.next)
    }

    @Test
    fun `book bounds and active requests prevent duplicates`() {
        val request = decide(
            contentHeight = 400,
            viewportHeight = 1_000,
            lowestLoadedChapter = 0,
            highestLoadedChapter = 9,
            lastChapterIndex = 9,
            isLoadingPrevious = true,
            isLoadingNext = true
        )

        assertFalse(request.previous)
        assertFalse(request.next)
    }

    private fun decide(
        scrollY: Int = 0,
        contentHeight: Int,
        viewportHeight: Int,
        lowestLoadedChapter: Int,
        highestLoadedChapter: Int,
        lastChapterIndex: Int = 9,
        isInitialChapterReady: Boolean = true,
        isLoadingPrevious: Boolean = false,
        isLoadingNext: Boolean = false
    ) = ReaderWindowPolicy.decide(
        scrollY = scrollY,
        contentHeight = contentHeight,
        viewportHeight = viewportHeight,
        preloadThreshold = 300,
        lowestLoadedChapter = lowestLoadedChapter,
        highestLoadedChapter = highestLoadedChapter,
        lastChapterIndex = lastChapterIndex,
        isInitialChapterReady = isInitialChapterReady,
        isLoadingPrevious = isLoadingPrevious,
        isLoadingNext = isLoadingNext
    )
}
