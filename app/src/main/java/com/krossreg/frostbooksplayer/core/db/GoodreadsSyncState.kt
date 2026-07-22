package com.krossreg.frostbooksplayer.core.db

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query

/** Durable desired Goodreads state. One row per local book coalesces stale activity. */
@Entity(tableName = "goodreads_sync_state")
data class GoodreadsSyncState(
    @PrimaryKey val localKey: String,
    val localType: String,
    val localId: Long,
    val title: String,
    val author: String,
    val goodreadsBookId: String? = null,
    val desiredStatus: String,
    val syncedStatus: String? = null,
    val finishedOnEpochDay: Long? = null,
    val occurredAt: Long,
    val attemptCount: Int = 0,
    val lastError: String? = null,
    val authenticationRequired: Boolean = false,
    val desiredProgressPercent: Int? = null,
    val syncedProgressPercent: Int? = null
)

@Dao
interface GoodreadsSyncDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(state: GoodreadsSyncState)

    @Query("SELECT * FROM goodreads_sync_state WHERE (desiredStatus != IFNULL(syncedStatus, '') OR (desiredStatus != 'READ' AND desiredProgressPercent IS NOT NULL AND desiredProgressPercent != IFNULL(syncedProgressPercent, -1))) AND authenticationRequired = 0 AND attemptCount < :maxAttempts ORDER BY occurredAt")
    suspend fun pending(maxAttempts: Int): List<GoodreadsSyncState>

    @Query("SELECT * FROM goodreads_sync_state WHERE (desiredStatus != IFNULL(syncedStatus, '') OR (desiredStatus != 'READ' AND desiredProgressPercent IS NOT NULL AND desiredProgressPercent != IFNULL(syncedProgressPercent, -1))) AND authenticationRequired = 0 AND attemptCount >= :maxAttempts AND IFNULL(lastError, '') NOT LIKE 'Stopped after %'")
    suspend fun newlyExhausted(maxAttempts: Int): List<GoodreadsSyncState>

    @Query("UPDATE goodreads_sync_state SET attemptCount = 0 WHERE attemptCount >= :maxAttempts AND authenticationRequired = 0")
    suspend fun retryExhausted(maxAttempts: Int)

    @Query("SELECT * FROM goodreads_sync_state WHERE localKey = :localKey LIMIT 1")
    suspend fun get(localKey: String): GoodreadsSyncState?

    @Query("UPDATE goodreads_sync_state SET authenticationRequired = 1, lastError = :message WHERE desiredStatus != IFNULL(syncedStatus, '') OR (desiredStatus != 'READ' AND desiredProgressPercent IS NOT NULL AND desiredProgressPercent != IFNULL(syncedProgressPercent, -1))")
    suspend fun requireAuthentication(message: String)

    @Query("UPDATE goodreads_sync_state SET authenticationRequired = 0, lastError = NULL")
    suspend fun clearAuthenticationRequirement()

    @Query("SELECT lastError FROM goodreads_sync_state WHERE lastError IS NOT NULL ORDER BY occurredAt DESC LIMIT 1")
    suspend fun latestError(): String?

    @Query("SELECT EXISTS(SELECT 1 FROM goodreads_sync_state WHERE authenticationRequired = 1)")
    suspend fun isAuthenticationRequired(): Boolean
}
