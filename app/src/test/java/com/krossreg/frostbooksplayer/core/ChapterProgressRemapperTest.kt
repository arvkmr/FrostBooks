package com.krossreg.frostbooksplayer.core

import org.junit.Assert.assertEquals
import org.junit.Test

class ChapterProgressRemapperTest {

    @Test
    fun `maps a fallback chapter position to the matching extracted chapter`() {
        val result = ChapterProgressRemapper.remap(
            oldChapters = listOf(ChapterProgressRemapper.ChapterProgress(900f, 425f)),
            oldCurrentIndex = 0,
            newChapterDurations = listOf(180f, 120f, 300f, 300f),
            isFinished = false,
        )

        assertEquals(2, result.currentIndex)
        assertEquals(listOf(180f, 120f, 125f, 0f), result.elapsedSeconds)
    }

    @Test
    fun `keeps a finished book finished after chapter extraction`() {
        val result = ChapterProgressRemapper.remap(
            oldChapters = listOf(ChapterProgressRemapper.ChapterProgress(900f, 900f)),
            oldCurrentIndex = 0,
            newChapterDurations = listOf(180f, 120f, 300f, 300f),
            isFinished = true,
        )

        assertEquals(3, result.currentIndex)
        assertEquals(listOf(180f, 120f, 300f, 300f), result.elapsedSeconds)
    }
}
