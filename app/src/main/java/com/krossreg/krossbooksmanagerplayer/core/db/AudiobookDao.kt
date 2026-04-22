package com.krossreg.krossbooksmanagerplayer.core.db

import androidx.lifecycle.LiveData
import androidx.room.*

@Dao
interface AudiobookDao {

      @Insert
      suspend fun insert(audioBookEntity: AudioBookEntity)

      @Delete
      suspend fun delete(audioBookEntity: AudioBookEntity)

      @Update
      suspend fun update(audioBookEntity: AudioBookEntity)

      @Query("UPDATE audiobooks SET isFinished = :isFinished WHERE audioBookId = :audioBookId")
      suspend fun updateFinishedStatus(audioBookId: Long, isFinished: Boolean)

      @Query("select * from audiobooks where audioBookId = :audioBookId")
      @Transaction
      suspend fun getAudioBookSync(audioBookId: Long): AudioBookAndFiles?

      @Query("select * from audiobooks")
      @Transaction
      fun getAudioBooks():LiveData<List<AudioBookAndFiles>>

      @Query("select * from audiobooks")
      @Transaction
      suspend fun getAllAudioBooksSync(): List<AudioBookAndFiles>

      @Query("select * from audiobooks where source = :source")
      @Transaction
      suspend fun getAudioBookBySourceSync(source: String): AudioBookAndFiles?

      @Query("UPDATE audiobooks SET image = :image, imageURL = :imageURL WHERE audioBookId = :audioBookId")
      suspend fun updateImage(audioBookId: Long, image: ByteArray, imageURL: String)

      @Query("DELETE FROM audiobooks")
      suspend fun deleteAllBooks()

      @Query("select * from audiobooks where collectionId = :collectionId")
      @Transaction
      fun getBooksInCollection(collectionId: Long): LiveData<List<AudioBookAndFiles>>

      @Query("select * from audiobooks where collectionId = :collectionId")
      @Transaction
      suspend fun getBooksInCollectionSync(collectionId: Long): List<AudioBookAndFiles>

      @Query("select * from audiobooks where collectionId IS NULL")
      @Transaction
      fun getRootLevelBooks(): LiveData<List<AudioBookAndFiles>>

      @Query("select * from audiobooks where collectionId IS NULL")
      @Transaction
      suspend fun getRootLevelBooksSync(): List<AudioBookAndFiles>

}