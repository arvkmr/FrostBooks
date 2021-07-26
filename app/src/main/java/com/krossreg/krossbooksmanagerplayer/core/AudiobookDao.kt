package com.krossreg.krossbooksmanagerplayer.core

import androidx.lifecycle.LiveData
import androidx.room.*

@Dao
interface AudiobookDao {

      @Insert
      suspend fun insert(audiobookEntity: AudiobookEntity)

      @Delete
      suspend fun delete(audiobookEntity: AudiobookEntity)

      @Query("select * from audiobooks")
      //i have used livedata you can remove it we wont be using that in this project
      fun getaudiobooks():LiveData<List<AudiobookEntity>>

      //update function left what all do you want to update in this?
}