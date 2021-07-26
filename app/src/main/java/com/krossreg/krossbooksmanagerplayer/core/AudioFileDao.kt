package com.krossreg.krossbooksmanagerplayer.core

import androidx.lifecycle.LiveData
import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.Query

@Dao
interface AudioFileDao {

    @Insert
    suspend fun insert(audiobookEntity: AudioFileEntity)

    @Delete
    suspend fun delete(audiobookEntity: AudioFileEntity)

    @Query("select * from audiofiles")
    //i have used livedata you can remove it we wont be using that in this project
    fun getaudiofiles(): LiveData<List<AudiobookEntity>>

    //update function left what all do you want to update in this?
}