package com.krossreg.frostbooksplayer.core.listenread

import com.krossreg.frostbooksplayer.core.db.AudioBookFileEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class ListenReadPlanningTest {
    @Test
    fun `backlog contains current and next two chapters`() {
        assertEquals(listOf(4, 5, 6), ListenReadBacklogPlanner.targetChapters(4, 10))
        assertEquals(listOf(8, 9), ListenReadBacklogPlanner.targetChapters(8, 10))
        assertEquals(emptyList<Int>(), ListenReadBacklogPlanner.targetChapters(10, 10))
    }

    @Test
    fun `chapter layout changes invalidate only changed fingerprint`() {
        val original = chapter(startMs = 1_000, duration = 60f)
        val same = original.copy(name = "Renamed chapter")
        val shifted = original.copy(startTimeMs = 1_500)

        assertEquals(
            ListenReadChapterFingerprint.create(original),
            ListenReadChapterFingerprint.create(same),
        )
        assertNotEquals(
            ListenReadChapterFingerprint.create(original),
            ListenReadChapterFingerprint.create(shifted),
        )
    }

    @Test
    fun `urgent range continues ahead before backfilling earlier chapter audio`() {
        assertEquals(
            listOf(
                ListenReadProcessingRange(294_000, 330_000),
                ListenReadProcessingRange(330_000, 600_000),
                ListenReadProcessingRange(0, 294_000),
            ),
            ListenReadRangePlanner.urgentFirst(300_000, 600_000),
        )
    }

    @Test
    fun `chapter-start range stays continuously ahead`() {
        assertEquals(
            listOf(
                ListenReadProcessingRange(0, 30_000),
                ListenReadProcessingRange(30_000, 600_000),
            ),
            ListenReadRangePlanner.urgentFirst(0, 600_000),
        )
    }

    @Test
    fun `duplicate player and reader schedules do not replace active work`() {
        val gate = ListenReadScheduleGate()

        assertEquals(true, gate.shouldEnqueue(1, 4, 100_000, 1_000))
        assertEquals(false, gate.shouldEnqueue(1, 4, 102_000, 2_000))
        assertEquals(true, gate.shouldEnqueue(1, 4, 140_000, 3_000))
        assertEquals(true, gate.shouldEnqueue(1, 5, 0, 3_100))
    }

    @Test
    fun `position lookup preserves gaps and detects seek resets`() {
        val first = alignment(0, 10_000)
        val second = alignment(12_000, 22_000)

        assertEquals(first, ListenReadPlaybackPosition.findContaining(listOf(first, second), 5_000))
        assertEquals(null, ListenReadPlaybackPosition.findContaining(listOf(first, second), 11_000))
        assertEquals(second, ListenReadPlaybackPosition.findContaining(listOf(first, second), 15_000))
        assertEquals(first, ListenReadPlaybackPosition.findCurrentOrPrevious(listOf(first, second), 11_000))
        assertEquals(second, ListenReadPlaybackPosition.findCurrentOrPrevious(listOf(first, second), 25_000))
        assertEquals(null, ListenReadPlaybackPosition.findCurrentOrPrevious(listOf(first, second), -1))
        assertEquals(null, ListenReadPlaybackPosition.findCurrentOrPrevious(listOf(first, second), 60_000))
        assertEquals(false, ListenReadPlaybackPosition.isSeek(4_000, 5_000))
        assertEquals(true, ListenReadPlaybackPosition.isSeek(4_000, 20_000))
    }

    @Test
    fun `delayed progress callback is not mistaken for a seek`() {
        assertEquals(
            false,
            ListenReadPlaybackPosition.isPlaybackDiscontinuity(
                previousPositionMs = 100_000,
                currentPositionMs = 120_000,
                previousUpdateElapsedMs = 1_000,
                currentUpdateElapsedMs = 11_000,
                playbackSpeed = 2f,
                isPlaying = true,
            ),
        )
        assertEquals(
            true,
            ListenReadPlaybackPosition.isPlaybackDiscontinuity(
                previousPositionMs = 100_000,
                currentPositionMs = 160_000,
                previousUpdateElapsedMs = 1_000,
                currentUpdateElapsedMs = 2_000,
                playbackSpeed = 1f,
                isPlaying = true,
            ),
        )
    }

    private fun alignment(start: Long, end: Long) = ListenReadAlignment(
        audioBookId = 1,
        audioChapterIndex = 0,
        segmentStartMs = start,
        segmentEndMs = end,
        ebookRowId = 2,
        ebookChapterIndex = 0,
        paragraphStart = start.toInt(),
        paragraphEnd = end.toInt(),
        score = 0.8f,
    )

    private fun chapter(startMs: Long, duration: Float) = AudioBookFileEntity(
        audioBookId = 1,
        index = 0,
        path = "content://books/title.m4b",
        name = "Chapter",
        durationInSecs = duration,
        elapsedSeconds = 0f,
        startTimeMs = startMs,
        size = 2_048,
    )
}
