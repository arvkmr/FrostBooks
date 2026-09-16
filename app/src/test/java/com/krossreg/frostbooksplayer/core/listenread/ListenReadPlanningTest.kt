package com.krossreg.frostbooksplayer.core.listenread

import com.krossreg.frostbooksplayer.core.db.AudioBookFileEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class ListenReadPlanningTest {

    @Test
    fun `cache retention keeps exactly one chapter behind playback`() {
        assertEquals(0, ListenReadCacheRetention.oldestChapterToKeep(0))
        assertEquals(0, ListenReadCacheRetention.oldestChapterToKeep(1))
        assertEquals(4, ListenReadCacheRetention.oldestChapterToKeep(5))
        assertEquals(false, ListenReadCacheRetention.shouldKeep(3, 5))
        assertEquals(true, ListenReadCacheRetention.shouldKeep(4, 5))
        assertEquals(true, ListenReadCacheRetention.shouldKeep(5, 5))
        // Look-ahead transcription remains available.
        assertEquals(true, ListenReadCacheRetention.shouldKeep(6, 5))
    }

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
    fun `backfill is separable so later chapters can transcribe first`() {
        val plan = ListenReadRangePlanner.urgentFirstPlan(300_000, 600_000)
        assertEquals(
            listOf(
                ListenReadProcessingRange(294_000, 330_000),
                ListenReadProcessingRange(330_000, 600_000),
            ),
            plan.ahead,
        )
        assertEquals(listOf(ListenReadProcessingRange(0, 294_000)), plan.backfill)

        val chapterStart = ListenReadRangePlanner.urgentFirstPlan(null, 600_000)
        assertEquals(listOf(ListenReadProcessingRange(0, 600_000)), chapterStart.ahead)
        assertEquals(emptyList<ListenReadProcessingRange>(), chapterStart.backfill)
    }

    @Test
    fun `natural chapter advance does not replace the scheduled worker`() {
        ListenReadCoordinator.noteScheduledPlan(1, 4, 100_000)

        assertEquals(true, ListenReadCoordinator.isCoveredByScheduledPlan(1, 5, 0))
        assertEquals(true, ListenReadCoordinator.isCoveredByScheduledPlan(1, 6, 500_000))
        // Beyond the planned backlog, or a different book, still re-schedules.
        assertEquals(false, ListenReadCoordinator.isCoveredByScheduledPlan(1, 7, 0))
        assertEquals(false, ListenReadCoordinator.isCoveredByScheduledPlan(2, 5, 0))
        // Same chapter: covered near the planned position, but a real seek re-prioritizes.
        assertEquals(true, ListenReadCoordinator.isCoveredByScheduledPlan(1, 4, 200_000))
        assertEquals(
            false,
            ListenReadCoordinator.isCoveredByScheduledPlan(1, 4, 100_000 + ListenReadCoordinator.SEEK_REPRIORITIZE_MS + 1),
        )

        ListenReadCoordinator.clearScheduledPlan(1, 4, 100_000)
        assertEquals(false, ListenReadCoordinator.isCoveredByScheduledPlan(1, 5, 0))
    }

    @Test
    fun `replaced worker cannot clear its successor plan`() {
        ListenReadCoordinator.noteScheduledPlan(1, 4, 100_000)
        ListenReadCoordinator.clearScheduledPlan(1, 3, 50_000)
        assertEquals(true, ListenReadCoordinator.isCoveredByScheduledPlan(1, 5, 0))
        ListenReadCoordinator.clearScheduledPlan(1, 4, 100_000)
        assertEquals(false, ListenReadCoordinator.isCoveredByScheduledPlan(1, 5, 0))
    }

    @Test
    fun `reader session gates transcription to the open ebook`() {
        ListenReadCoordinator.beginSession(7)
        assertEquals(true, ListenReadCoordinator.readerSessionCovers(7))
        assertEquals(false, ListenReadCoordinator.readerSessionCovers(8))
        // A different reader instance cannot end a session it does not own.
        assertEquals(false, ListenReadCoordinator.endSession(8))
        assertEquals(true, ListenReadCoordinator.readerSessionCovers(7))
        assertEquals(true, ListenReadCoordinator.endSession(7))
        assertEquals(false, ListenReadCoordinator.readerSessionCovers(7))
    }

    @Test
    fun `active playback keeps transcription eligible without the reader`() {
        ListenReadCoordinator.beginPlaybackSession(9)
        assertEquals(true, ListenReadCoordinator.playbackCovers(9))
        assertEquals(false, ListenReadCoordinator.readerSessionCovers(9))
        assertEquals(true, ListenReadCoordinator.sessionCovers(9))

        // Closing the reader leaves the playback session in charge.
        ListenReadCoordinator.beginSession(9)
        ListenReadCoordinator.endSession(9)
        assertEquals(true, ListenReadCoordinator.sessionCovers(9))

        ListenReadCoordinator.endPlaybackSession(9)
        assertEquals(false, ListenReadCoordinator.sessionCovers(9))
        // A different book's playback cannot end this book's session.
        assertEquals(false, ListenReadCoordinator.endPlaybackSession(9))
    }

    @Test
    fun `speech onset skips leading silence`() {
        val leadingSilenceSamples = 16_000 // 1 s
        val speech = FloatArray(48_000) { index ->
            (0.25f * kotlin.math.sin(2.0 * Math.PI * 440.0 * index / 16_000.0)).toFloat()
        }
        val silence = FloatArray(leadingSilenceSamples)

        val onset = SilenceBoundary.speechOnsetSample(silence + speech)
        // Detected within one detection window of the true speech start.
        org.junit.Assert.assertTrue(
            "onset=$onset",
            onset >= leadingSilenceSamples - 2_560 && onset < leadingSilenceSamples,
        )
        // Audio that starts with speech, or stays silent, is not trimmed.
        assertEquals(0, SilenceBoundary.speechOnsetSample(speech))
        assertEquals(0, SilenceBoundary.speechOnsetSample(silence + silence))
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
        assertEquals(second, ListenReadPlaybackPosition.findCurrentOrPrevious(listOf(first, second), 60_000))
        assertEquals(null, ListenReadPlaybackPosition.findCurrentOrPrevious(listOf(first, second), -1))
        assertEquals(null, ListenReadPlaybackPosition.findCurrentOrPrevious(listOf(first, second), 150_000))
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
