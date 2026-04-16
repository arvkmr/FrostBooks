package com.krossreg.krossbooksmanagerplayer.core.db

import androidx.lifecycle.LiveData
import androidx.room.*

@Dao
interface AudiobookDao {

      @Insert
      suspend fun insert(audioBookEntity: AudioBookEntity)

      @Delete
      suspend fun delete(audioBookEntity: AudioBookEntity)

      @Query("select * from audiobooks")
      @Transaction
      fun getAudioBooks():LiveData<List<AudioBookAndFiles>>

      @Query("select * from audiobooks where collectionId = :collectionId")
      @Transaction
      fun getBooksInCollection(collectionId: Long): LiveData<List<AudioBookAndFiles>>

      @Query("select * from audiobooks where collectionId IS NULL")
      @Transaction
      fun getRootLevelBooks(): LiveData<List<AudioBookAndFiles>>

}