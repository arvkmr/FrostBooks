package com.krossreg.frostbooksplayer.core.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

@Dao
interface ListenReadDao {
    @Query("SELECT * FROM listen_read_links WHERE audioBookId = :audioBookId LIMIT 1")
    fun observeLink(audioBookId: Long): Flow<ListenReadLinkEntity?>

    @Query(
        """SELECT e.id FROM ebooks e
            INNER JOIN listen_read_links l ON l.ebookRowId = e.id
            WHERE l.audioBookId = :audioBookId AND e.isExcluded = 0
            LIMIT 1"""
    )
    fun observeLinkedEbookId(audioBookId: Long): Flow<Int?>

    @Query("SELECT * FROM listen_read_links WHERE audioBookId = :audioBookId LIMIT 1")
    suspend fun getLink(audioBookId: Long): ListenReadLinkEntity?

    @Query(
        """SELECT e.* FROM ebooks e
            INNER JOIN listen_read_links l ON l.ebookRowId = e.id
            WHERE l.audioBookId = :audioBookId AND e.isExcluded = 0
            LIMIT 1"""
    )
    suspend fun getLinkedEbook(audioBookId: Long): EbookEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertLink(link: ListenReadLinkEntity)

    @Transaction
    suspend fun setLink(audioBookId: Long, ebookRowId: Int, now: Long = System.currentTimeMillis()) {
        val createdAt = getLink(audioBookId)?.createdAt ?: now
        upsertLink(ListenReadLinkEntity(audioBookId, ebookRowId, createdAt, now))
        clearAlignments(audioBookId)
    }

    @Query("DELETE FROM listen_read_links WHERE audioBookId = :audioBookId")
    suspend fun deleteLink(audioBookId: Long)

    @Query("DELETE FROM listen_read_links WHERE ebookRowId = :ebookRowId")
    suspend fun deleteLinksForEbook(ebookRowId: Int)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertTranscript(segment: ListenReadTranscriptEntity)

    @Query(
        """SELECT * FROM listen_read_transcripts
            WHERE audioBookId = :audioBookId AND audioChapterIndex = :chapterIndex
            ORDER BY segmentStartMs"""
    )
    suspend fun getTranscripts(audioBookId: Long, chapterIndex: Int): List<ListenReadTranscriptEntity>

    @Query(
        """SELECT * FROM listen_read_transcripts
            WHERE audioBookId = :audioBookId
              AND audioChapterIndex = :chapterIndex
              AND alignedEbookRowId = :ebookRowId
              AND paragraphStart IS NOT NULL
              AND paragraphEnd IS NOT NULL
            ORDER BY segmentStartMs"""
    )
    fun observeAlignedTranscripts(
        audioBookId: Long,
        chapterIndex: Int,
        ebookRowId: Int,
    ): Flow<List<ListenReadTranscriptEntity>>

    @Query(
        """SELECT * FROM listen_read_transcripts
            WHERE audioBookId = :audioBookId
              AND audioChapterIndex = :chapterIndex
              AND alignedEbookRowId = :ebookRowId
              AND segmentStartMs <= :positionMs
              AND segmentEndMs > :positionMs
              AND paragraphStart IS NOT NULL
              AND paragraphEnd IS NOT NULL
            ORDER BY segmentStartMs DESC LIMIT 1"""
    )
    fun observeAlignedTranscriptAt(
        audioBookId: Long,
        chapterIndex: Int,
        ebookRowId: Int,
        positionMs: Long,
    ): Flow<ListenReadTranscriptEntity?>

    @Query(
        """UPDATE listen_read_transcripts SET
            alignedEbookRowId = NULL,
            ebookChapterIndex = NULL,
            paragraphStart = NULL,
            paragraphEnd = NULL,
            matchScore = NULL
            WHERE audioBookId = :audioBookId"""
    )
    suspend fun clearAlignments(audioBookId: Long)

    @Query(
        """DELETE FROM listen_read_transcripts
            WHERE audioBookId = :audioBookId AND audioChapterIndex = :chapterIndex
              AND (chapterFingerprint != :fingerprint OR modelRevision != :modelRevision)"""
    )
    suspend fun deleteStaleTranscripts(
        audioBookId: Long,
        chapterIndex: Int,
        fingerprint: String,
        modelRevision: String,
    )

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertChapterState(state: ListenReadChapterStateEntity)

    @Query(
        "SELECT * FROM listen_read_chapter_state WHERE audioBookId = :audioBookId AND audioChapterIndex = :chapterIndex LIMIT 1"
    )
    suspend fun getChapterState(audioBookId: Long, chapterIndex: Int): ListenReadChapterStateEntity?

    @Query(
        """SELECT * FROM listen_read_chapter_state
            WHERE audioBookId = :audioBookId AND audioChapterIndex = :chapterIndex LIMIT 1"""
    )
    fun observeChapterState(audioBookId: Long, chapterIndex: Int): Flow<ListenReadChapterStateEntity?>

    @Query("DELETE FROM listen_read_chapter_state WHERE audioBookId = :audioBookId AND audioChapterIndex = :chapterIndex")
    suspend fun deleteChapterState(audioBookId: Long, chapterIndex: Int)

    @Query(
        """DELETE FROM listen_read_transcripts
            WHERE audioBookId = :audioBookId AND audioChapterIndex < :oldestChapterToKeep"""
    )
    suspend fun deleteTranscriptsBeforeChapter(audioBookId: Long, oldestChapterToKeep: Int): Int

    @Query(
        """DELETE FROM listen_read_chapter_state
            WHERE audioBookId = :audioBookId AND audioChapterIndex < :oldestChapterToKeep"""
    )
    suspend fun deleteChapterStatesBeforeChapter(audioBookId: Long, oldestChapterToKeep: Int): Int

    /** Deletes only derived cache data; the user's audiobook-to-ebook link is retained. */
    @Transaction
    suspend fun pruneCacheBeforeChapter(audioBookId: Long, oldestChapterToKeep: Int): Int {
        if (oldestChapterToKeep <= 0) return 0
        return deleteTranscriptsBeforeChapter(audioBookId, oldestChapterToKeep) +
            deleteChapterStatesBeforeChapter(audioBookId, oldestChapterToKeep)
    }

    @Query("DELETE FROM listen_read_transcripts WHERE audioBookId = :audioBookId")
    suspend fun deleteTranscriptsForBook(audioBookId: Long)

    @Query("DELETE FROM listen_read_chapter_state WHERE audioBookId = :audioBookId")
    suspend fun deleteChapterStatesForBook(audioBookId: Long)

    @Transaction
    suspend fun deleteForAudiobook(audioBookId: Long) {
        deleteLink(audioBookId)
        deleteTranscriptsForBook(audioBookId)
        deleteChapterStatesForBook(audioBookId)
    }

    @Transaction
    suspend fun unlinkEbook(ebookRowId: Int) {
        val linkedAudioBooks = audioBookIdsForEbook(ebookRowId)
        deleteLinksForEbook(ebookRowId)
        for (audioBookId in linkedAudioBooks) clearAlignments(audioBookId)
    }

    @Query("SELECT audioBookId FROM listen_read_links WHERE ebookRowId = :ebookRowId")
    suspend fun audioBookIdsForEbook(ebookRowId: Int): List<Long>

    @Query("DELETE FROM listen_read_links")
    suspend fun deleteAllLinks()

    @Query("DELETE FROM listen_read_transcripts")
    suspend fun deleteAllTranscripts()

    @Query("DELETE FROM listen_read_chapter_state")
    suspend fun deleteAllChapterStates()
}
