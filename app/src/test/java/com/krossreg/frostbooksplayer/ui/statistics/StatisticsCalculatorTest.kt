package com.krossreg.frostbooksplayer.ui.statistics

import com.krossreg.frostbooksplayer.core.db.ActivityEventEntity
import com.krossreg.frostbooksplayer.core.db.ActivityTypes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class StatisticsCalculatorTest {
    private val zone = ZoneId.of("UTC")
    private val now = Instant.parse("2026-07-20T12:00:00Z")

    @Test
    fun separatesListeningAndReadingWhileCombiningActivityStreak() {
        val events = listOf(
            event("audio", ActivityTypes.AUDIOBOOK, 1, "2026-07-20T08:00:00Z", 60, 2f),
            event("tts", ActivityTypes.EBOOK_TTS, 2, "2026-07-20T09:30:00Z", 30, 1f),
            event("read", ActivityTypes.EBOOK_READING, 2, "2026-07-20T10:30:00Z", 45, 1f)
        )

        val result = StatisticsCalculator.calculate(
            events,
            emptyList(),
            emptyList(),
            StatisticsPeriod.YEAR,
            now,
            zone
        )

        assertEquals(90 * 60_000L, result.listeningDurationMs)
        assertEquals(45 * 60_000L, result.readingDurationMs)
        assertEquals(60 * 60_000L, result.savedBySpeedMs)
        assertEquals(2, result.listeningSessions)
        assertEquals(1, result.readingSessions)
        assertEquals(1, result.currentStreakDays)
        assertTrue(result.recentActivityDays.last())
    }

    @Test
    fun currentStreakCanEndYesterdayAndBestStreakUsesBothActivityTypes() {
        val events = listOf(
            event("one", ActivityTypes.EBOOK_READING, 1, "2026-07-16T10:00:00Z", 10),
            event("two", ActivityTypes.AUDIOBOOK, 2, "2026-07-17T10:00:00Z", 10),
            event("three", ActivityTypes.EBOOK_TTS, 3, "2026-07-18T10:00:00Z", 10),
            event("four", ActivityTypes.EBOOK_READING, 4, "2026-07-19T10:00:00Z", 10)
        )

        val result = StatisticsCalculator.calculate(
            events,
            emptyList(),
            emptyList(),
            StatisticsPeriod.ALL,
            now,
            zone
        )

        assertEquals(4, result.currentStreakDays)
        assertEquals(4, result.bestStreakDays)
    }

    @Test
    fun selectedRangeClipsAnEventAtMidnight() {
        val events = listOf(
            event("overnight", ActivityTypes.AUDIOBOOK, 1, "2026-07-19T23:30:00Z", 60)
        )

        val result = StatisticsCalculator.calculate(
            events,
            emptyList(),
            emptyList(),
            StatisticsPeriod.TODAY,
            now,
            zone
        )

        assertEquals(30 * 60_000L, result.listeningDurationMs)
        assertEquals(30 * 60_000L, result.chartBins.first().durationMs)
    }

    private fun event(
        session: String,
        type: String,
        contentId: Long,
        start: String,
        minutes: Long,
        rate: Float = 1f
    ): ActivityEventEntity {
        val startMs = Instant.parse(start).toEpochMilli()
        val duration = minutes * 60_000L
        return ActivityEventEntity(
            sessionId = session,
            activityType = type,
            contentId = contentId,
            startedAtEpochMs = startMs,
            endedAtEpochMs = startMs + duration,
            activeDurationMs = duration,
            playbackRate = rate,
            isOpen = false
        )
    }
}
