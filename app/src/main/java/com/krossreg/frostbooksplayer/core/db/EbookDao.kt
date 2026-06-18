package com.krossreg.frostbooksplayer.core.db

import androidx.room.*
import kotlinx.coroutines.flow.Flow

@Dao
interface EbookDao {
    @Query("SELECT * FROM ebooks WHERE isExcluded = 0 ORDER BY addedOn DESC")
    fun getAllEbooks(): Flow<List<EbookEntity>>

    // "Engaged" = lastActivity moved past addedOn (an ebook defaults lastActivity to
    // addedOn, so `> 0` would wrongly count a never-opened ebook). Matches the audiobook
    // query and HomeViewModel.mostRecent so the widget and Home agree on the last item.
    @Query("SELECT * FROM ebooks WHERE isExcluded = 0 AND isFinished = 0 AND lastActivity > addedOn ORDER BY lastActivity DESC LIMIT 1")
    suspend fun getMostRecentlyActiveEbook(): EbookEntity?

    @Query("SELECT * FROM ebooks WHERE collectionId = :collectionId AND isExcluded = 0")
    fun getEbooksByCollection(collectionId: Long): Flow<List<EbookEntity>>

    @Query("SELECT * FROM ebooks WHERE collectionId IS NULL AND isExcluded = 0")
    fun getRootEbooks(): Flow<List<EbookEntity>>

    @Query("SELECT * FROM ebooks WHERE path = :path LIMIT 1")
    suspend fun getEbookByPath(path: String): EbookEntity?

    @Query("SELECT * FROM ebooks WHERE id = :id LIMIT 1")
    suspend fun getEbookById(id: Int): EbookEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertEbook(ebook: EbookEntity): Long

    @Update
    suspend fun updateEbook(ebook: EbookEntity)

    @Query("UPDATE ebooks SET lastActivity = :timestamp WHERE id = :id")
    suspend fun updateLastActivity(id: Int, timestamp: Long)

    @Query("UPDATE ebooks SET isExcluded = 1 WHERE id = :id")
    suspend fun excludeEbook(id: Int)

    @Delete
    suspend fun deleteEbook(ebook: EbookEntity)
    
    @Query("DELETE FROM ebooks")
    suspend fun deleteAllEbooks()
}
