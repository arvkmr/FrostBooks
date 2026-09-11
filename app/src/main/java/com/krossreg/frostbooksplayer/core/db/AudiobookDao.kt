package com.krossreg.frostbooksplayer.core.db

import androidx.lifecycle.LiveData
import androidx.room.*
import kotlinx.coroutines.flow.Flow

@Dao
interface AudiobookDao {

      /**
       * All regular writes go through this guard. Once artwork has a durable path, retaining the
       * same compressed image in Room only duplicates storage and makes library invalidations
       * capable of exhausting the heap.
       */
      suspend fun insert(audioBookEntity: AudioBookEntity) {
          audioBookEntity.dropRedundantInlineArtwork()
          insertUnchecked(audioBookEntity)
      }

      /** Room binding; regular production writes must use [insert]. */
      @Insert
      suspend fun insertUnchecked(audioBookEntity: AudioBookEntity)

      @Delete
      suspend fun delete(audioBookEntity: AudioBookEntity)

      suspend fun update(audioBookEntity: AudioBookEntity) {
          audioBookEntity.dropRedundantInlineArtwork()
          updateUnchecked(audioBookEntity)
      }

      /** Room binding; regular production writes must use [update]. */
      @Update
      suspend fun updateUnchecked(audioBookEntity: AudioBookEntity)

      /**
       * A library move changes both the book source and its playable chapter URIs.
       * Keep those writes in one transaction so observers never receive a book whose
       * source has moved while one or more chapters still point at the old document.
       */
      @Transaction
      suspend fun updateBookAndFiles(
          audioBookEntity: AudioBookEntity,
          files: List<AudioBookFileEntity>
      ) {
          update(audioBookEntity)
          if (files.isNotEmpty()) updateFilesForBook(files)
      }

      @Update
      suspend fun updateFilesForBook(files: List<AudioBookFileEntity>)

      @Query("DELETE FROM audiofiles WHERE audioBookId = :audioBookId")
      suspend fun deleteFilesForBook(audioBookId: Long)

      @Insert
      suspend fun insertFilesForBook(files: List<AudioBookFileEntity>)

      @Update
      suspend fun updateBookmarksForBook(bookmarks: List<BookmarkEntity>)

      /**
       * Publishes a newly scanned book and its chapters as one database change.
       * Observers must never receive a playable book row before its chapter rows exist.
       */
      @Transaction
      suspend fun insertBookAndFiles(
          audioBookEntity: AudioBookEntity,
          files: List<AudioBookFileEntity>
      ) {
          insert(audioBookEntity)
          if (files.isNotEmpty()) insertFilesForBook(files)
      }

      @Query("SELECT COUNT(*) FROM audiobooks WHERE audioBookId = :audioBookId AND id != :bookRowId")
      suspend fun countOtherRowsWithAudioBookId(audioBookId: Long, bookRowId: Int): Int

      /**
       * Removes one duplicate audiobook row without deleting chapters still referenced
       * by another row. Stable scan IDs mean concurrent legacy imports can produce two
       * book rows that share the same audioBookId and therefore the same chapter rows.
       */
      @Transaction
      suspend fun deleteDuplicateBook(audioBookEntity: AudioBookEntity) {
          val chaptersAreShared = countOtherRowsWithAudioBookId(
              audioBookEntity.audioBookId,
              audioBookEntity.id,
          ) > 0
          delete(audioBookEntity)
          if (!chaptersAreShared) deleteFilesForBook(audioBookEntity.audioBookId)
      }

      /** Removes an unusable import and all of its chapter rows atomically. */
      @Transaction
      suspend fun deleteBookAndFiles(audioBookEntity: AudioBookEntity) {
          deleteFilesForBook(audioBookEntity.audioBookId)
          delete(audioBookEntity)
      }

      /**
       * Replaces a book's chapter layout atomically after a deferred media re-index.
       * The audiobook row (and therefore its identity, collection, and user state)
       * remains intact while observers receive the new chapter list as one change.
       */
      @Transaction
      suspend fun replaceBookMetadataAndFiles(
          audioBookEntity: AudioBookEntity,
          files: List<AudioBookFileEntity>
      ) {
          val storedLastActivity = lastActivityOf(audioBookEntity.audioBookId)
          update(audioBookEntity)
          storedLastActivity?.let { raiseLastActivity(audioBookEntity.audioBookId, it) }
          deleteFilesForBook(audioBookEntity.audioBookId)
          if (files.isNotEmpty()) insertFilesForBook(files)
      }

      @Query("SELECT lastActivity FROM audiobooks WHERE audioBookId = :audioBookId")
      suspend fun lastActivityOf(audioBookId: Long): Long?

      /**
       * Moves `lastActivity` forward only. Callers that rebuild a whole row read the current
       * value first and pass it back, which loses any bump that landed in between -- and the
       * Home screen's "currently listening" card is `max(lastActivity)`, so losing one silently
       * reverts it to the previously played book.
       */
      @Query(
          "UPDATE audiobooks SET lastActivity = :timestamp " +
              "WHERE audioBookId = :audioBookId AND lastActivity < :timestamp"
      )
      suspend fun raiseLastActivity(audioBookId: Long, timestamp: Long)

      /** Replaces a chapter layout and its remapped bookmarks as one observable change. */
      @Transaction
      suspend fun replaceBookMetadataFilesAndBookmarks(
          audioBookEntity: AudioBookEntity,
          files: List<AudioBookFileEntity>,
          bookmarks: List<BookmarkEntity>,
      ) {
          val storedLastActivity = lastActivityOf(audioBookEntity.audioBookId)
          update(audioBookEntity)
          storedLastActivity?.let { raiseLastActivity(audioBookEntity.audioBookId, it) }
          deleteFilesForBook(audioBookEntity.audioBookId)
          if (files.isNotEmpty()) insertFilesForBook(files)
          if (bookmarks.isNotEmpty()) updateBookmarksForBook(bookmarks)
      }

      @Query("UPDATE audiobooks SET isFinished = :isFinished WHERE audioBookId = :audioBookId")
      suspend fun updateFinishedStatus(audioBookId: Long, isFinished: Boolean)

      @Query("SELECT isFinished FROM audiobooks WHERE audioBookId = :audioBookId")
      suspend fun isBookFinished(audioBookId: Long): Boolean?

      @Query("DELETE FROM listen_read_transcripts WHERE audioBookId = :audioBookId")
      suspend fun deleteListenReadTranscripts(audioBookId: Long)

      @Query("DELETE FROM listen_read_chapter_state WHERE audioBookId = :audioBookId")
      suspend fun deleteListenReadChapterStates(audioBookId: Long)

      /**
       * Marks a book finished (or unfinished) and, on finishing, discards its Listen & Read
       * transcription data.
       *
       * Transcripts are a derived cache -- speech recognised from the audio and aligned to the
       * linked ebook -- and a finished book will not be followed along again, so keeping them
       * costs database size for no benefit. They are regenerated on demand if the user restarts
       * the book, which is also why the ebook *link* is deliberately kept: that is a user
       * decision, not derived data.
       *
       * Both writes happen in one transaction so a book can never end up finished with stale
       * transcripts behind it. Every caller goes through here rather than
       * [updateFinishedStatus] so the cleanup cannot be forgotten at a new call site.
       */
      @Transaction
      suspend fun setBookFinished(audioBookId: Long, isFinished: Boolean) {
          updateFinishedStatus(audioBookId, isFinished)
          if (isFinished) {
              deleteListenReadTranscripts(audioBookId)
              deleteListenReadChapterStates(audioBookId)
          }
      }

      @Query(
          """DELETE FROM listen_read_transcripts WHERE audioBookId IN
              (SELECT audioBookId FROM audiobooks WHERE isFinished = 1)"""
      )
      suspend fun deleteTranscriptsForFinishedBooks(): Int

      @Query(
          """DELETE FROM listen_read_chapter_state WHERE audioBookId IN
              (SELECT audioBookId FROM audiobooks WHERE isFinished = 1)"""
      )
      suspend fun deleteChapterStatesForFinishedBooks(): Int

      /**
       * Catches transcription data belonging to books that are already finished.
       *
       * [setBookFinished] only cleans up at the moment of finishing, which leaves two gaps:
       * books finished before this behaviour existed, and books marked finished somewhere this
       * app does not write the flag itself -- an Audiobookshelf server reporting a book finished
       * on another device, for instance. Running it at startup closes both, and costs one
       * statement against a table that only holds the user's own books.
       *
       * @return how many rows were discarded.
       */
      @Transaction
      suspend fun purgeTranscriptsForFinishedBooks(): Int =
          deleteTranscriptsForFinishedBooks() + deleteChapterStatesForFinishedBooks()

      @Query("UPDATE audiobooks SET currentIndex = :currentIndex WHERE audioBookId = :audioBookId")
      suspend fun updateCurrentIndex(audioBookId: Long, currentIndex: Int)

      @Query("UPDATE audiobooks SET lastActivity = :timestamp WHERE audioBookId = :audioBookId")
      suspend fun updateLastActivity(audioBookId: Long, timestamp: Long)

      /** Most-recently-played unfinished audiobook (entity only, no file join) —
       *  used by the home-screen widget to render the last active book. Mirrors
       *  EbookDao.getMostRecentlyActiveEbook(): "engaged" = lastActivity past addedOn. */
      @Query("SELECT * FROM audiobooks WHERE isExcluded = 0 AND isFinished = 0 AND lastActivity > addedOn ORDER BY lastActivity DESC LIMIT 1")
      suspend fun getMostRecentlyActiveBook(): AudioBookEntity?

      @Query("UPDATE audiobooks SET isExcluded = 1 WHERE audioBookId = :audioBookId")
      suspend fun excludeBook(audioBookId: Long)

      @Query("select * from audiobooks where audioBookId = :audioBookId")
      @Transaction
      suspend fun getAudioBookSync(audioBookId: Long): AudioBookAndFiles?

      @Query("SELECT $AUDIOBOOK_LIBRARY_COLUMNS FROM audiobooks WHERE isExcluded = 0")
      @Transaction
      fun observeLibraryBooks(): LiveData<List<AudioBookLibraryAndFiles>>

      @Query("SELECT $AUDIOBOOK_LIBRARY_COLUMNS FROM audiobooks WHERE isExcluded = 0")
      @Transaction
      fun observeLibraryBooksFlow(): Flow<List<AudioBookLibraryAndFiles>>

      @Query("SELECT $AUDIOBOOK_LIBRARY_COLUMNS FROM audiobooks WHERE isExcluded = 0")
      @Transaction
      suspend fun getLibraryBooksSync(): List<AudioBookLibraryAndFiles>

      @Query("SELECT audioBookId FROM audiobooks WHERE length(image) > 0 ORDER BY id")
      suspend fun getBookIdsWithInlineArtwork(): List<Long>

      @Query("SELECT COUNT(*) FROM audiobooks WHERE length(image) > 0")
      suspend fun getInlineArtworkCount(): Int

      @Query("select * from audiobooks where source = :source")
      @Transaction
      suspend fun getAudioBookBySourceSync(source: String): AudioBookAndFiles?

      /** Every known source URI, for bulk membership tests during a library scan. */
      @Query("select source from audiobooks")
      suspend fun getAllSourcesSync(): List<String>

      @Query("SELECT * FROM audiobooks WHERE remoteProfileId = :profileId AND remoteItemId = :itemId LIMIT 1")
      @Transaction
      suspend fun getAudioBookByRemoteItem(profileId: String, itemId: String): AudioBookAndFiles?

      @Query("SELECT audioBookId FROM audiobooks WHERE remoteProfileId = :profileId")
      suspend fun getRemoteBookIds(profileId: String): List<Long>

      @Query("DELETE FROM audiobooks WHERE origin = 'AUDIOBOOKSHELF' AND availability != 'ON_DEVICE'")
      suspend fun deleteRemoteOnlyBooks()

      @Query("UPDATE audiobooks SET origin = 'LOCAL', remoteProfileId = NULL, remoteItemId = NULL, remoteLibraryId = NULL, availability = 'ON_DEVICE', downloadState = 'NONE' WHERE origin = 'AUDIOBOOKSHELF' AND availability = 'ON_DEVICE'")
      suspend fun detachDownloadedRemoteBooks()

      @Query("UPDATE audiobooks SET availability = :availability, downloadState = :downloadState WHERE remoteProfileId = :profileId AND remoteItemId = :itemId")
      suspend fun updateRemoteAvailability(profileId: String, itemId: String, availability: String, downloadState: String)

      @Query("UPDATE audiobooks SET collectionId = NULL WHERE remoteProfileId = :profileId AND remoteLibraryId = :libraryId")
      suspend fun clearRemoteCollectionAssignments(profileId: String, libraryId: String)

      @Query("UPDATE audiobooks SET collectionId = :collectionId WHERE remoteProfileId = :profileId AND remoteItemId = :itemId")
      suspend fun setRemoteCollection(profileId: String, itemId: String, collectionId: Long)

      @Query("UPDATE audiobooks SET isExcluded = :excluded WHERE remoteProfileId = :profileId AND remoteLibraryId = :libraryId")
      suspend fun setRemoteLibraryExcluded(profileId: String, libraryId: String, excluded: Boolean)

      @Query("UPDATE audiobooks SET image = CASE WHEN length(:imageURL) > 0 THEN X'' ELSE :image END, imageURL = :imageURL WHERE audioBookId = :audioBookId")
      suspend fun updateImage(audioBookId: Long, image: ByteArray, imageURL: String)

      @Query("SELECT COUNT(*) FROM audiobooks WHERE isExcluded = 0")
      suspend fun getBookCount(): Int

      @Query("DELETE FROM audiobooks")
      suspend fun deleteAllBooks()

      @Query("SELECT $AUDIOBOOK_LIBRARY_COLUMNS FROM audiobooks WHERE collectionId = :collectionId AND isExcluded = 0")
      @Transaction
      suspend fun getLibraryBooksInCollectionSync(collectionId: Long): List<AudioBookLibraryAndFiles>

      @Query("SELECT $AUDIOBOOK_LIBRARY_COLUMNS FROM audiobooks WHERE collectionId IS NULL AND isExcluded = 0")
      @Transaction
      fun observeRootLibraryBooks(): LiveData<List<AudioBookLibraryAndFiles>>

      @Query("SELECT $AUDIOBOOK_LIBRARY_COLUMNS FROM audiobooks WHERE collectionId IS NULL AND isExcluded = 0")
      @Transaction
      suspend fun getRootLibraryBooksSync(): List<AudioBookLibraryAndFiles>

      @Query("SELECT collectionId, MAX(addedOn) AS maxAddedOn FROM audiobooks WHERE collectionId IS NOT NULL AND isExcluded = 0 GROUP BY collectionId")
      suspend fun getMaxAddedOnPerCollection(): List<CollectionAddedOn>

      @Query("UPDATE audiobooks SET collectionId = :collectionId WHERE audioBookId IN (:bookIds)")
      suspend fun batchUpdateCollectionId(collectionId: Long?, bookIds: List<Long>)

      @Query("UPDATE audiobooks SET collectionId = NULL WHERE collectionId IN (:collectionIds)")
      suspend fun spillBooksFromCollections(collectionIds: List<Long>)

}

private fun AudioBookEntity.dropRedundantInlineArtwork() {
    if (imageURL.isNotBlank() && image.isNotEmpty()) image = ByteArray(0)
}
