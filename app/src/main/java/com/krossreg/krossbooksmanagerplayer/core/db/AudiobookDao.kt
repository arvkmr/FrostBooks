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

}