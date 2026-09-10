package com.krossreg.frostbooksplayer.core.statistics

import com.krossreg.frostbooksplayer.core.db.ActivityEventDao
import com.krossreg.frostbooksplayer.core.db.ActivityEventEntity
import com.krossreg.frostbooksplayer.core.db.ActivityLifetimeRecord
import com.krossreg.frostbooksplayer.core.db.ActivitySessionAggregate
import com.krossreg.frostbooksplayer.core.db.ActivityTypes
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ActivityTrackerTest {
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun mergesShortGapAndSplitsPlaybackRate() = runTest {
        val dao = FakeActivityDao()
        val clock = FakeClock(1_000_000L, 10_000L)
        val tracker = ActivityTracker(dao, clock, this, heartbeatIntervalMs = -1L)
        advanceUntilIdle()

        tracker.start("audio", ActivityTypes.AUDIOBOOK, 7L, 1f)
        advanceUntilIdle()
        clock.advance(60_000L)
        tracker.start("audio", ActivityTypes.AUDIOBOOK, 7L, 2f)
        advanceUntilIdle()
        clock.advance(30_000L)
        tracker.stop("audio")
        advanceUntilIdle()

        clock.advance(2 * 60_000L)
        tracker.start("audio", ActivityTypes.AUDIOBOOK, 7L, 1f)
        advanceUntilIdle()
        clock.advance(15_000L)
        tracker.stop("audio")
        advanceUntilIdle()

        assertEquals(3, dao.events.value.size)
        assertEquals(1, dao.events.value.map { it.sessionId }.distinct().size)
        assertEquals(listOf(1f, 2f, 1f), dao.events.value.map { it.playbackRate })
        assertEquals(listOf(60_000L, 30_000L, 15_000L), dao.events.value.map { it.activeDurationMs })
        assertFalse(dao.events.value.any { it.isOpen })
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun longGapStartsANewSession() = runTest {
        val dao = FakeActivityDao()
        val clock = FakeClock(2_000_000L, 20_000L)
        val tracker = ActivityTracker(dao, clock, this, heartbeatIntervalMs = -1L)
        advanceUntilIdle()

        tracker.start("audio", ActivityTypes.AUDIOBOOK, 4L)
        advanceUntilIdle()
        clock.advance(10_000L)
        tracker.stop("audio")
        advanceUntilIdle()
        clock.advance(ActivityTracker.SESSION_GAP_MS + 1L)
        tracker.start("audio", ActivityTypes.AUDIOBOOK, 4L)
        advanceUntilIdle()
        clock.advance(10_000L)
        tracker.stop("audio")
        advanceUntilIdle()

        assertEquals(2, dao.events.value.size)
        assertNotEquals(dao.events.value[0].sessionId, dao.events.value[1].sessionId)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun audiobookAndSilentReadingCanRunConcurrently() = runTest {
        val dao = FakeActivityDao()
        val clock = FakeClock(3_000_000L, 30_000L)
        val tracker = ActivityTracker(dao, clock, this, heartbeatIntervalMs = -1L)
        advanceUntilIdle()

        tracker.start(ActivityTracker.CHANNEL_AUDIOBOOK, ActivityTypes.AUDIOBOOK, 1L)
        tracker.start(ActivityTracker.CHANNEL_EBOOK_READING, ActivityTypes.EBOOK_READING, 2L)
        advanceUntilIdle()
        clock.advance(10_000L)
        tracker.stop(ActivityTracker.CHANNEL_AUDIOBOOK)
        advanceUntilIdle()
        clock.advance(5_000L)
        tracker.stop(ActivityTracker.CHANNEL_EBOOK_READING)
        advanceUntilIdle()

        val byType = dao.events.value.associateBy { it.activityType }
        assertEquals(10_000L, byType.getValue(ActivityTypes.AUDIOBOOK).activeDurationMs)
        assertEquals(15_000L, byType.getValue(ActivityTypes.EBOOK_READING).activeDurationMs)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun startupRecoversOpenEventAtItsLastHeartbeat() = runTest {
        val dao = FakeActivityDao()
        val clock = FakeClock(4_000_000L, 40_000L)
        val tracker = ActivityTracker(dao, clock, this, heartbeatIntervalMs = -1L)
        advanceUntilIdle()

        tracker.start("audio", ActivityTypes.AUDIOBOOK, 9L)
        advanceUntilIdle()
        clock.advance(15_000L)
        tracker.heartbeat("audio")
        advanceUntilIdle()
        assertTrue(dao.events.value.single().isOpen)

        ActivityTracker(dao, clock, this, heartbeatIntervalMs = -1L)
        advanceUntilIdle()

        val recovered = dao.events.value.single()
        assertFalse(recovered.isOpen)
        assertEquals(15_000L, recovered.activeDurationMs)
    }

    private class FakeClock(
        private var wall: Long,
        private var elapsed: Long
    ) : ActivityTracker.Clock {
        override fun wallTimeMs(): Long = wall
        override fun elapsedRealtimeMs(): Long = elapsed
        fun advance(millis: Long) { wall += millis; elapsed += millis }
    }

    private class FakeActivityDao : ActivityEventDao {
        val events = MutableStateFlow<List<ActivityEventEntity>>(emptyList())
        private var nextId = 1L

        override suspend fun insert(event: ActivityEventEntity): Long {
            val id = nextId++
            events.value = events.value + event.copy(id = id)
            return id
        }

        override suspend fun updateTiming(id: Long, endedAtEpochMs: Long, activeDurationMs: Long, isOpen: Boolean) {
            events.value = events.value.map {
                if (it.id == id) it.copy(
                    endedAtEpochMs = endedAtEpochMs,
                    activeDurationMs = activeDurationMs,
                    isOpen = isOpen
                ) else it
            }
        }

        override suspend fun getLatest(activityType: String, contentId: Long): ActivityEventEntity? =
            events.value.filter { it.activityType == activityType && it.contentId == contentId }
                .maxByOrNull { it.endedAtEpochMs }

        override suspend fun getActiveDurationMs(activityTypes: List<String>, contentId: Long): Long =
            events.value.filter { it.activityType in activityTypes && it.contentId == contentId }
                .sumOf { it.activeDurationMs }

        override fun observeAll(): Flow<List<ActivityEventEntity>> = events
        override suspend fun getAll(): List<ActivityEventEntity> = events.value
        override suspend fun getOverlapping(rangeStartEpochMs: Long, rangeEndEpochMs: Long) =
            events.value.filter { it.endedAtEpochMs > rangeStartEpochMs && it.startedAtEpochMs < rangeEndEpochMs }

        override suspend fun getSessionsInRange(
            rangeStartEpochMs: Long,
            rangeEndEpochMs: Long
        ): List<ActivitySessionAggregate> = emptyList()

        override suspend fun countDistinctContentInRange(
            activityTypes: List<String>,
            rangeStartEpochMs: Long,
            rangeEndEpochMs: Long
        ): Int = 0

        override suspend fun getLifetimeRecord(activityTypes: List<String>) =
            ActivityLifetimeRecord(0, 0, 0)

        override suspend fun closeStaleOpenEvents() {
            events.value = events.value.map { it.copy(isOpen = false) }
        }

        override suspend fun deleteClosedEventsBefore(cutoffEpochMs: Long): Int {
            val before = events.value
            events.value = before.filter { it.isOpen || it.endedAtEpochMs >= cutoffEpochMs }
            return before.size - events.value.size
        }

        override suspend fun deleteAll() { events.value = emptyList() }
    }
}
