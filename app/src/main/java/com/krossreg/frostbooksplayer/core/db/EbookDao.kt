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

    @Query("SELECT * FROM ebooks WHERE remoteProfileId = :profileId AND remoteItemId = :itemId LIMIT 1")
    suspend fun getEbookByRemoteItem(profileId: String, itemId: String): EbookEntity?

    @Query("SELECT * FROM ebooks WHERE remoteProfileId = :profileId")
    suspend fun getRemoteEbooks(profileId: String): List<EbookEntity>

    @Query("DELETE FROM ebooks WHERE origin = 'AUDIOBOOKSHELF' AND availability != 'ON_DEVICE'")
    suspend fun deleteRemoteOnlyEbooks()

    @Query("UPDATE ebooks SET origin = 'LOCAL', remoteProfileId = NULL, remoteItemId = NULL, remoteLibraryId = NULL, availability = 'ON_DEVICE', downloadState = 'NONE' WHERE origin = 'AUDIOBOOKSHELF' AND availability = 'ON_DEVICE'")
    suspend fun detachDownloadedRemoteEbooks()

    @Query("UPDATE ebooks SET path = :path, availability = :availability, downloadState = :downloadState WHERE remoteProfileId = :profileId AND remoteItemId = :itemId")
    suspend fun updateRemoteDownload(profileId: String, itemId: String, path: String, availability: String, downloadState: String)

    @Query("UPDATE ebooks SET collectionId = NULL WHERE remoteProfileId = :profileId AND remoteLibraryId = :libraryId")
    suspend fun clearRemoteCollectionAssignments(profileId: String, libraryId: String)

    @Query("UPDATE ebooks SET collectionId = :collectionId WHERE remoteProfileId = :profileId AND remoteItemId = :itemId")
    suspend fun setRemoteCollection(profileId: String, itemId: String, collectionId: Long)

    @Query("UPDATE ebooks SET isExcluded = :excluded WHERE remoteProfileId = :profileId AND remoteLibraryId = :libraryId")
    suspend fun setRemoteLibraryExcluded(profileId: String, libraryId: String, excluded: Boolean)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertEbook(ebook: EbookEntity): Long

    @Update
    suspend fun updateEbook(ebook: EbookEntity)

    @Query("UPDATE ebooks SET lastActivity = :timestamp WHERE id = :id")
    suspend fun updateLastActivity(id: Int, timestamp: Long)

    @Query("UPDATE ebooks SET isLiked = :isLiked WHERE id = :id")
    suspend fun updateLikedStatus(id: Int, isLiked: Boolean)

    @Query("UPDATE ebooks SET isFinished = :isFinished WHERE id = :id")
    suspend fun updateFinishedStatus(id: Int, isFinished: Boolean)

    @Query("UPDATE ebooks SET progressPercent = 0, lastReadPosition = 0, lastReadChapter = 0, isFinished = 0 WHERE id = :id")
    suspend fun clearProgress(id: Int)

    @Query("UPDATE ebooks SET isExcluded = 1 WHERE id = :id")
    suspend fun excludeEbook(id: Int)

    @Delete
    suspend fun deleteEbook(ebook: EbookEntity)
    
    @Query("DELETE FROM ebooks")
    suspend fun deleteAllEbooks()

    @Query("UPDATE ebooks SET collectionId = :collectionId WHERE id IN (:ebookIds)")
    suspend fun batchUpdateCollectionId(collectionId: Long?, ebookIds: List<Int>)

    @Query("UPDATE ebooks SET collectionId = NULL WHERE collectionId IN (:collectionIds)")
    suspend fun spillEbooksFromCollections(collectionIds: List<Long>)
}
