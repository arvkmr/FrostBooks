package com.krossreg.frostbooksplayer.core

import com.krossreg.frostbooksplayer.core.objects.ChapterProgressRemapper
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

    @Test
    fun `maps a generated chapter position back to the sole physical file`() {
        val result = ChapterProgressRemapper.remapPosition(
            oldChapterDurations = listOf(1_800F, 1_800F, 1_800F),
            oldChapterIndex = 2,
            oldChapterElapsedSeconds = 400F,
            newChapterDurations = listOf(5_400F),
        )

        assertEquals(0, result.chapterIndex)
        assertEquals(4_000F, result.elapsedSeconds)
    }
}
