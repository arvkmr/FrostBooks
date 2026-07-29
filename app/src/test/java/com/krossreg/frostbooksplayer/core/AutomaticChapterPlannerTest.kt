package com.krossreg.frostbooksplayer.core

import com.krossreg.frostbooksplayer.core.db.AudioBookFileEntity
import com.krossreg.frostbooksplayer.core.db.BookmarkEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AutomaticChapterPlannerTest {

    @Test
    fun `splits a partial final interval without losing duration`() {
        val segments = AutomaticChapterPlanner.create(durationUs = 65L * 60L * 1_000_000L)

        assertEquals(3, segments.size)
        assertEquals(listOf("Chapter 1", "Chapter 2", "Chapter 3"), segments.map { it.name })
        assertEquals(listOf(0L, 1_800_000L, 3_600_000L), segments.map { it.startTimeMs })
        assertEquals(listOf(1_800F, 1_800F, 300F), segments.map { it.durationInSecs })
    }

    @Test
    fun `does not create a zero-length chapter at an exact boundary`() {
        val segments = AutomaticChapterPlanner.create(durationUs = 60L * 60L * 1_000_000L)

        assertEquals(2, segments.size)
        assertEquals(listOf(1_800F, 1_800F), segments.map { it.durationInSecs })
    }

    @Test
    fun `returns no chapters for an unknown duration`() {
        assertTrue(AutomaticChapterPlanner.create(0L).isEmpty())
    }

    @Test
    fun `bookmark maps from a sole file into the matching automatic chapter`() {
        val oldFiles = listOf(file(index = 0, duration = 7_200F, startTimeMs = 0L))
        val newFiles = listOf(
            file(index = 0, duration = 1_800F, startTimeMs = 0L),
            file(index = 1, duration = 1_800F, startTimeMs = 1_800_000L),
            file(index = 2, duration = 1_800F, startTimeMs = 3_600_000L),
            file(index = 3, duration = 1_800F, startTimeMs = 5_400_000L),
        )
        val bookmark = BookmarkEntity(
            id = 7L,
            audioBookId = BOOK_ID,
            audioFileId = PATH,
            timestamp = 4_000F,
            chapterIndex = 0,
        )

        val mapped = remapBookmarksToChapterLayout(listOf(bookmark), oldFiles, newFiles).single()

        assertEquals(2, mapped.chapterIndex)
        assertEquals(400F, mapped.timestamp)
        assertEquals(PATH, mapped.audioFileId)
    }

    @Test
    fun `bookmark maps back to its physical-file offset when chapters are removed`() {
        val oldFiles = listOf(
            file(index = 0, duration = 1_800F, startTimeMs = 0L),
            file(index = 1, duration = 1_800F, startTimeMs = 1_800_000L),
            file(index = 2, duration = 1_800F, startTimeMs = 3_600_000L),
        )
        val newFiles = listOf(file(index = 0, duration = 5_400F, startTimeMs = 0L))
        val bookmark = BookmarkEntity(
            id = 8L,
            audioBookId = BOOK_ID,
            audioFileId = PATH,
            timestamp = 400F,
            chapterIndex = 2,
        )

        val mapped = remapBookmarksToChapterLayout(listOf(bookmark), oldFiles, newFiles).single()

        assertEquals(0, mapped.chapterIndex)
        assertEquals(4_000F, mapped.timestamp)
    }

    private fun file(index: Int, duration: Float, startTimeMs: Long) = AudioBookFileEntity(
        id = index + 1,
        audioBookId = BOOK_ID,
        index = index,
        path = PATH,
        name = "Chapter ${index + 1}",
        durationInSecs = duration,
        elapsedSeconds = 0F,
        startTimeMs = startTimeMs,
        size = 100L,
    )

    private companion object {
        const val BOOK_ID = 42L
        const val PATH = "content://library/book.m4b"
    }
}
