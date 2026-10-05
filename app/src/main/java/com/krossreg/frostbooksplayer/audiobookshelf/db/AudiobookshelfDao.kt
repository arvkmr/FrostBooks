package com.krossreg.frostbooksplayer.audiobookshelf.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import androidx.room.Update
import kotlinx.coroutines.flow.Flow
import com.krossreg.frostbooksplayer.core.db.AudioBookAndFiles
import com.krossreg.frostbooksplayer.core.db.AudioBookLibraryAndFiles
import com.krossreg.frostbooksplayer.core.db.AUDIOBOOK_LIBRARY_COLUMNS
import com.krossreg.frostbooksplayer.core.db.EbookEntity
import com.krossreg.frostbooksplayer.core.db.toAudioBookAndFiles

data class AbsGroupingCover(
    val profileId: String,
    val libraryId: String,
    val groupingType: String,
    val groupingId: String,
    val coverPath: String,
)

@Dao
interface AudiobookshelfDao {
    @Query("SELECT * FROM abs_profiles WHERE active = 1 LIMIT 1")
    suspend fun activeProfile(): AbsProfileEntity?

    @Query("SELECT * FROM abs_profiles WHERE active = 1 LIMIT 1")
    fun observeActiveProfile(): Flow<AbsProfileEntity?>

    @Upsert
    suspend fun upsertProfile(profile: AbsProfileEntity)

    @Query("UPDATE abs_profiles SET lastSuccessfulSyncAt = :timestamp WHERE id = :profileId")
    suspend fun updateLastSync(profileId: String, timestamp: Long)

    @Query("SELECT * FROM abs_libraries WHERE profileId = :profileId ORDER BY displayOrder, name")
    fun observeLibraries(profileId: String): Flow<List<AbsLibraryEntity>>

    @Query("SELECT * FROM abs_libraries WHERE profileId = :profileId ORDER BY displayOrder, name")
    suspend fun libraries(profileId: String): List<AbsLibraryEntity>

    @Query("SELECT * FROM abs_libraries WHERE profileId = :profileId AND enabled = 1 AND mediaType = 'book' ORDER BY displayOrder, name")
    suspend fun enabledBookLibraries(profileId: String): List<AbsLibraryEntity>

    @Query("SELECT l.* FROM abs_libraries l INNER JOIN abs_profiles p ON p.id = l.profileId WHERE p.active = 1 AND l.enabled = 1 AND l.mediaType = 'book' ORDER BY l.displayOrder, l.name")
    fun observeEnabledBookLibraries(): Flow<List<AbsLibraryEntity>>

    @Upsert
    suspend fun upsertLibraries(libraries: List<AbsLibraryEntity>)

    @Query("UPDATE abs_libraries SET enabled = :enabled WHERE profileId = :profileId AND libraryId = :libraryId")
    suspend fun setLibraryEnabled(profileId: String, libraryId: String, enabled: Boolean)

    @Query("DELETE FROM abs_libraries WHERE profileId = :profileId AND libraryId = :libraryId")
    suspend fun deleteLibrary(profileId: String, libraryId: String)

    @Query("SELECT * FROM abs_items WHERE profileId = :profileId AND itemId = :itemId LIMIT 1")
    suspend fun item(profileId: String, itemId: String): AbsItemEntity?

    /** The active profile's catalog entry linked to a local audiobook row, if any. */
    @Query("""
        SELECT i.* FROM abs_items i
        INNER JOIN abs_profiles p ON p.id = i.profileId
        WHERE p.active = 1 AND i.audioBookId = :audioBookId
        LIMIT 1
    """)
    suspend fun activeItemForAudiobook(audioBookId: Long): AbsItemEntity?

    /** The active profile's catalog entry linked to a local ebook row, if any. */
    @Query("""
        SELECT i.* FROM abs_items i
        INNER JOIN abs_profiles p ON p.id = i.profileId
        WHERE p.active = 1 AND i.ebookRowId = :ebookRowId
        LIMIT 1
    """)
    suspend fun activeItemForEbook(ebookRowId: Long): AbsItemEntity?

    @Query("SELECT COUNT(*) FROM abs_items i INNER JOIN abs_profiles p ON p.id = i.profileId WHERE p.active = 1")
    suspend fun activeCatalogItemCount(): Int

    @Query("SELECT g.* FROM abs_groupings g INNER JOIN abs_profiles p ON p.id = g.profileId WHERE p.active = 1 ORDER BY g.groupingType DESC, g.name")
    suspend fun activeGroupings(): List<AbsGroupingEntity>

    @Query("SELECT i.* FROM abs_items i INNER JOIN abs_grouping_items gi ON gi.profileId = i.profileId AND gi.itemId = i.itemId WHERE gi.profileId = :profileId AND gi.groupingType = :groupingType AND gi.groupingId = :groupingId ORDER BY i.title")
    suspend fun groupingItems(profileId: String, groupingType: String, groupingId: String): List<AbsItemEntity>

    @Transaction
    @Query("""
        SELECT $AUDIOBOOK_LIBRARY_COLUMNS FROM audiobooks
        WHERE audioBookId IN (
            SELECT l.audioBookId FROM abs_item_links l
            INNER JOIN abs_grouping_items gi
                ON gi.profileId = l.profileId AND gi.itemId = l.itemId
            WHERE gi.profileId = :profileId
              AND gi.groupingType = :groupingType
              AND gi.groupingId = :groupingId
        )
          AND isExcluded = 0
        ORDER BY name
    """)
    suspend fun groupingLibraryAudiobooks(
        profileId: String,
        groupingType: String,
        groupingId: String,
    ): List<AudioBookLibraryAndFiles>

    suspend fun groupingAudiobooks(
        profileId: String,
        groupingType: String,
        groupingId: String,
    ): List<AudioBookAndFiles> = groupingLibraryAudiobooks(
        profileId,
        groupingType,
        groupingId,
    ).map(AudioBookLibraryAndFiles::toAudioBookAndFiles)

    /**
     * Path-only artwork projection for every Audiobookshelf grouping membership. A remote item can
     * belong to several series/collections even though the core audiobook row has only one
     * collectionId, so collection tiles must be derived from this many-to-many table.
     */
    @Query("""
        SELECT gi.profileId AS profileId,
               gi.libraryId AS libraryId,
               gi.groupingType AS groupingType,
               gi.groupingId AS groupingId,
               a.imageURL AS coverPath
        FROM abs_grouping_items gi
        INNER JOIN abs_item_links l
            ON l.profileId = gi.profileId AND l.itemId = gi.itemId
        INNER JOIN audiobooks a ON a.audioBookId = l.audioBookId
        WHERE a.isExcluded = 0 AND length(a.imageURL) > 0
        ORDER BY gi.profileId, gi.libraryId, gi.groupingType, gi.groupingId, a.addedOn DESC, a.name
    """)
    fun observeGroupingAudiobookCovers(): Flow<List<AbsGroupingCover>>

    @Query("""
        SELECT e.* FROM ebooks e
        INNER JOIN abs_item_links l ON l.ebookRowId = e.id
        INNER JOIN abs_grouping_items gi
            ON gi.profileId = l.profileId AND gi.itemId = l.itemId
        WHERE gi.profileId = :profileId
          AND gi.groupingType = :groupingType
          AND gi.groupingId = :groupingId
          AND e.isExcluded = 0
        ORDER BY e.name
    """)
    suspend fun groupingEbooks(
        profileId: String,
        groupingType: String,
        groupingId: String,
    ): List<EbookEntity>

    /**
     * The ebook row the Audiobookshelf catalog associated with this audiobook's item, when
     * the server item ships both the audio and an EPUB. Used to auto-link Listen & Read
     * instead of asking the user to pick an ebook manually.
     */
    @Query("""
        SELECT e.* FROM ebooks e
        INNER JOIN abs_item_links l ON l.ebookRowId = e.id
        WHERE l.audioBookId = :audioBookId
          AND e.isExcluded = 0
        LIMIT 1
    """)
    suspend fun ebookForAudiobook(audioBookId: Long): EbookEntity?

    @Upsert
    suspend fun upsertItem(item: AbsItemEntity)

    @Upsert
    suspend fun upsertItemLink(link: AbsItemLinkEntity)

    @Query("DELETE FROM abs_item_links WHERE profileId = :profileId AND itemId = :itemId")
    suspend fun deleteItemLink(profileId: String, itemId: String)

    @Query("SELECT * FROM abs_audio_tracks WHERE profileId = :profileId AND itemId = :itemId ORDER BY trackIndex")
    suspend fun tracks(profileId: String, itemId: String): List<AbsAudioTrackEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertTracks(tracks: List<AbsAudioTrackEntity>)

    @Query("DELETE FROM abs_audio_tracks WHERE profileId = :profileId AND itemId = :itemId")
    suspend fun deleteTracks(profileId: String, itemId: String)

    @Query("SELECT * FROM abs_chapters WHERE profileId = :profileId AND itemId = :itemId ORDER BY chapterIndex")
    suspend fun chapters(profileId: String, itemId: String): List<AbsChapterEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertChapters(chapters: List<AbsChapterEntity>)

    @Query("DELETE FROM abs_chapters WHERE profileId = :profileId AND itemId = :itemId")
    suspend fun deleteChapters(profileId: String, itemId: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertGroupings(groupings: List<AbsGroupingEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertGroupingItems(items: List<AbsGroupingItemEntity>)

    @Query("SELECT COUNT(DISTINCT itemId) FROM abs_grouping_items WHERE profileId = :profileId AND groupingType = :groupingType AND groupingId = :groupingId")
    suspend fun groupingItemCount(profileId: String, groupingType: String, groupingId: String): Int

    @Query("DELETE FROM abs_groupings WHERE profileId = :profileId AND groupingType = :groupingType AND libraryId = :libraryId")
    suspend fun deleteGroupingsOfType(profileId: String, groupingType: String, libraryId: String)

    @Query("DELETE FROM abs_grouping_items WHERE profileId = :profileId AND groupingType = :groupingType AND libraryId = :libraryId")
    suspend fun deleteGroupingItemsOfType(profileId: String, groupingType: String, libraryId: String)

    @Upsert
    suspend fun upsertProgress(progress: AbsProgressEntity)

    @Query("SELECT * FROM abs_progress WHERE profileId = :profileId AND itemId = :itemId")
    suspend fun progress(profileId: String, itemId: String): AbsProgressEntity?

    @Query("DELETE FROM abs_progress WHERE profileId = :profileId AND itemId = :itemId")
    suspend fun deleteItemProgress(profileId: String, itemId: String)

    @Query("DELETE FROM abs_bookmarks WHERE profileId = :profileId AND itemId = :itemId")
    suspend fun deleteItemBookmarks(profileId: String, itemId: String)

    @Upsert
    suspend fun upsertBookmark(bookmark: AbsBookmarkEntity)

    @Query("SELECT * FROM abs_bookmarks WHERE profileId = :profileId")
    suspend fun bookmarks(profileId: String): List<AbsBookmarkEntity>

    @Query("DELETE FROM abs_bookmarks WHERE profileId = :profileId AND itemId = :itemId AND bookmarkKey = :bookmarkKey")
    suspend fun deleteBookmark(profileId: String, itemId: String, bookmarkKey: String)

    @Query("DELETE FROM abs_grouping_items WHERE profileId = :profileId AND itemId = :itemId")
    suspend fun deleteItemGroupingMembership(profileId: String, itemId: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSession(session: AbsPlaybackSessionEntity)

    @Query("SELECT * FROM abs_playback_sessions WHERE profileId = :profileId")
    suspend fun unfinishedSessions(profileId: String): List<AbsPlaybackSessionEntity>

    @Query("DELETE FROM abs_playback_sessions WHERE sessionId = :sessionId")
    suspend fun deleteSession(sessionId: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertDownloadPart(part: AbsDownloadPartEntity)

    @Query("DELETE FROM abs_download_parts WHERE profileId = :profileId AND itemId = :itemId")
    suspend fun deleteDownloadParts(profileId: String, itemId: String)

    @Query("DELETE FROM abs_download_parts WHERE profileId = :profileId AND itemId = :itemId AND partType = :partType")
    suspend fun deleteDownloadParts(profileId: String, itemId: String, partType: String)

    @Query("UPDATE abs_audio_tracks SET localDocumentUri = NULL WHERE profileId = :profileId AND itemId = :itemId")
    suspend fun clearTrackLocalUris(profileId: String, itemId: String)

    @Query("SELECT * FROM abs_download_parts WHERE profileId = :profileId AND itemId = :itemId ORDER BY partType, partKey")
    suspend fun downloadParts(profileId: String, itemId: String): List<AbsDownloadPartEntity>

    @Insert
    suspend fun enqueueMutation(mutation: AbsPendingMutationEntity): Long

    @Query("""
        DELETE FROM abs_pending_mutations
        WHERE profileId = :profileId
          AND itemId = :itemId
          AND mutationType IN ('PROGRESS_UPDATE', 'LOCAL_SESSION_SYNC')
    """)
    suspend fun deletePendingPlaybackProgress(profileId: String, itemId: String)

    @Transaction
    suspend fun replacePendingPlaybackProgress(mutation: AbsPendingMutationEntity) {
        deletePendingPlaybackProgress(mutation.profileId, mutation.itemId)
        enqueueMutation(mutation)
    }

    @Query("""
        DELETE FROM abs_pending_mutations
        WHERE mutationType IN ('PROGRESS_UPDATE', 'LOCAL_SESSION_SYNC')
          AND id NOT IN (
              SELECT MAX(id)
              FROM abs_pending_mutations
              WHERE mutationType IN ('PROGRESS_UPDATE', 'LOCAL_SESSION_SYNC')
              GROUP BY profileId, itemId
          )
    """)
    suspend fun deleteSupersededPlaybackProgress()

    @Query("SELECT * FROM abs_pending_mutations WHERE nextAttemptAt <= :now ORDER BY createdAt LIMIT :limit")
    suspend fun pendingMutations(now: Long, limit: Int = 100): List<AbsPendingMutationEntity>

    @Query("DELETE FROM abs_pending_mutations WHERE id = :id")
    suspend fun deleteMutation(id: Long)

    @Update
    suspend fun updateMutation(mutation: AbsPendingMutationEntity)

    @Query("DELETE FROM abs_items WHERE profileId = :profileId AND libraryId = :libraryId AND lastSeenSyncId != :syncId")
    suspend fun deleteItemsNotSeen(profileId: String, libraryId: String, syncId: String)

    @Query("SELECT itemId FROM abs_items WHERE profileId = :profileId AND libraryId = :libraryId AND lastSeenSyncId != :syncId")
    suspend fun itemIdsNotSeen(profileId: String, libraryId: String, syncId: String): List<String>

    @Query("UPDATE abs_items SET lastSeenSyncId = :syncId WHERE profileId = :profileId AND itemId = :itemId")
    suspend fun markItemSeen(profileId: String, itemId: String, syncId: String)

    @Query("SELECT EXISTS(SELECT 1 FROM abs_audio_tracks WHERE profileId = :profileId AND itemId = :itemId)")
    suspend fun hasTracks(profileId: String, itemId: String): Boolean

    @Query("SELECT * FROM abs_grouping_items WHERE profileId = :profileId AND libraryId = :libraryId AND groupingType = :groupingType")
    suspend fun groupingMembershipsOfType(profileId: String, libraryId: String, groupingType: String): List<AbsGroupingItemEntity>

    @Query("DELETE FROM abs_profiles WHERE id = :profileId")
    suspend fun deleteProfile(profileId: String)

    @Query("DELETE FROM abs_libraries WHERE profileId = :profileId")
    suspend fun deleteLibraries(profileId: String)

    @Query("DELETE FROM abs_items WHERE profileId = :profileId")
    suspend fun deleteItems(profileId: String)

    @Query("DELETE FROM abs_items WHERE profileId = :profileId AND itemId NOT IN (SELECT itemId FROM abs_download_parts WHERE profileId = :profileId AND state = 'COMPLETE' AND partType IN ('AUDIO', 'EPUB'))")
    suspend fun deleteItemsWithoutCompletedDownloads(profileId: String)

    @Query("DELETE FROM abs_item_links WHERE profileId = :profileId")
    suspend fun deleteLinks(profileId: String)

    @Query("DELETE FROM abs_item_links WHERE profileId = :profileId AND itemId NOT IN (SELECT itemId FROM abs_download_parts WHERE profileId = :profileId AND state = 'COMPLETE' AND partType IN ('AUDIO', 'EPUB'))")
    suspend fun deleteLinksWithoutCompletedDownloads(profileId: String)

    @Query("DELETE FROM abs_audio_tracks WHERE profileId = :profileId")
    suspend fun deleteAllTracks(profileId: String)

    @Query("DELETE FROM abs_audio_tracks WHERE profileId = :profileId AND itemId NOT IN (SELECT itemId FROM abs_download_parts WHERE profileId = :profileId AND state = 'COMPLETE' AND partType = 'AUDIO')")
    suspend fun deleteTracksWithoutCompletedDownloads(profileId: String)

    @Query("DELETE FROM abs_chapters WHERE profileId = :profileId")
    suspend fun deleteAllChapters(profileId: String)

    @Query("DELETE FROM abs_chapters WHERE profileId = :profileId AND itemId NOT IN (SELECT itemId FROM abs_download_parts WHERE profileId = :profileId AND state = 'COMPLETE' AND partType = 'AUDIO')")
    suspend fun deleteChaptersWithoutCompletedDownloads(profileId: String)

    @Query("DELETE FROM abs_groupings WHERE profileId = :profileId")
    suspend fun deleteGroupings(profileId: String)

    @Query("DELETE FROM abs_grouping_items WHERE profileId = :profileId")
    suspend fun deleteGroupingItems(profileId: String)

    @Query("DELETE FROM abs_progress WHERE profileId = :profileId")
    suspend fun deleteProgress(profileId: String)

    @Query("DELETE FROM abs_bookmarks WHERE profileId = :profileId")
    suspend fun deleteBookmarks(profileId: String)

    @Query("DELETE FROM abs_pending_mutations WHERE profileId = :profileId")
    suspend fun deleteMutations(profileId: String)

    @Query("DELETE FROM abs_playback_sessions WHERE profileId = :profileId")
    suspend fun deleteSessions(profileId: String)

    @Query("DELETE FROM abs_download_parts WHERE profileId = :profileId")
    suspend fun deleteDownloadParts(profileId: String)

    @Query("DELETE FROM abs_download_parts WHERE profileId = :profileId AND (state != 'COMPLETE' OR partType NOT IN ('AUDIO', 'EPUB'))")
    suspend fun deleteIncompleteDownloadParts(profileId: String)
}
