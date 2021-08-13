package com.krossreg.krossbooksmanagerplayer.core.db

import androidx.lifecycle.LiveData
import androidx.room.*

@Dao
interface AudiobookDao {

      @Insert
      suspend fun insert(audiobookEntity: AudiobookEntity)

      @Delete
      suspend fun delete(audiobookEntity: AudiobookEntity)

      @Query("select * from audiobooks")
      fun getAudioBooks():LiveData<List<AudioBookAndFiles>>

}