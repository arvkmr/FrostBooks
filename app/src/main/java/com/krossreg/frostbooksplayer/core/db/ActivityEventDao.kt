package com.krossreg.frostbooksplayer.core.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

data class ActivitySessionAggregate(
    val sessionId: String,
    val activityType: String,
    val contentId: Long,
    val startedAtEpochMs: Long,
    val endedAtEpochMs: Long,
    val activeDurationMs: Long
)

data class ActivityLifetimeRecord(
    val activeDurationMs: Long,
    val sessionCount: Int,
    val distinctContentCount: Int
)

@Dao
interface ActivityEventDao {
    @Insert
    suspend fun insert(event: ActivityEventEntity): Long

    @Query(
        """
        UPDATE activity_events
        SET endedAtEpochMs = :endedAtEpochMs,
            activeDurationMs = :activeDurationMs,
            isOpen = :isOpen
        WHERE id = :id
        """
    )
    suspend fun updateTiming(
        id: Long,
        endedAtEpochMs: Long,
        activeDurationMs: Long,
        isOpen: Boolean
    )

    @Query(
        """
        SELECT * FROM activity_events
        WHERE activityType = :activityType AND contentId = :contentId
        ORDER BY endedAtEpochMs DESC, id DESC
        LIMIT 1
        """
    )
    suspend fun getLatest(activityType: String, contentId: Long): ActivityEventEntity?

    @Query(
        """
        SELECT COALESCE(SUM(activeDurationMs), 0)
        FROM activity_events
        WHERE activityType IN (:activityTypes) AND contentId = :contentId
        """
    )
    suspend fun getActiveDurationMs(activityTypes: List<String>, contentId: Long): Long

    @Query("SELECT * FROM activity_events ORDER BY startedAtEpochMs ASC, id ASC")
    fun observeAll(): Flow<List<ActivityEventEntity>>

    @Query("SELECT * FROM activity_events ORDER BY startedAtEpochMs ASC, id ASC")
    suspend fun getAll(): List<ActivityEventEntity>

    @Query(
        """
        SELECT * FROM activity_events
        WHERE endedAtEpochMs > :rangeStartEpochMs AND startedAtEpochMs < :rangeEndEpochMs
        ORDER BY startedAtEpochMs ASC, id ASC
        """
    )
    suspend fun getOverlapping(
        rangeStartEpochMs: Long,
        rangeEndEpochMs: Long
    ): List<ActivityEventEntity>

    @Query(
        """
        SELECT sessionId,
               activityType,
               contentId,
               MIN(startedAtEpochMs) AS startedAtEpochMs,
               MAX(endedAtEpochMs) AS endedAtEpochMs,
               SUM(activeDurationMs) AS activeDurationMs
        FROM activity_events
        WHERE endedAtEpochMs > :rangeStartEpochMs AND startedAtEpochMs < :rangeEndEpochMs
        GROUP BY sessionId, activityType, contentId
        ORDER BY startedAtEpochMs ASC
        """
    )
    suspend fun getSessionsInRange(
        rangeStartEpochMs: Long,
        rangeEndEpochMs: Long
    ): List<ActivitySessionAggregate>

    @Query(
        """
        SELECT COUNT(DISTINCT activityType || ':' || contentId)
        FROM activity_events
        WHERE activityType IN (:activityTypes)
          AND endedAtEpochMs > :rangeStartEpochMs
          AND startedAtEpochMs < :rangeEndEpochMs
        """
    )
    suspend fun countDistinctContentInRange(
        activityTypes: List<String>,
        rangeStartEpochMs: Long,
        rangeEndEpochMs: Long
    ): Int

    @Query(
        """
        SELECT COALESCE(SUM(activeDurationMs), 0) AS activeDurationMs,
               COUNT(DISTINCT sessionId) AS sessionCount,
               COUNT(DISTINCT activityType || ':' || contentId) AS distinctContentCount
        FROM activity_events
        WHERE activityType IN (:activityTypes)
        """
    )
    suspend fun getLifetimeRecord(activityTypes: List<String>): ActivityLifetimeRecord

    /** A process died after its last heartbeat. The saved end time is authoritative. */
    @Query("UPDATE activity_events SET isOpen = 0 WHERE isOpen = 1")
    suspend fun closeStaleOpenEvents()

    /**
     * Bounds the log, which otherwise grows for the life of the install and is read whole by the
     * statistics and history screens.
     *
     * The window is deliberately far longer than either screen meaningfully shows: at a few rows
     * per day this never fires for a real user, and exists so the table cannot grow without limit
     * over many years. Open events are left alone -- one of them is the session in progress.
     */
    @Query("DELETE FROM activity_events WHERE isOpen = 0 AND endedAtEpochMs < :cutoffEpochMs")
    suspend fun deleteClosedEventsBefore(cutoffEpochMs: Long): Int

    @Query("DELETE FROM activity_events")
    suspend fun deleteAll()
}
