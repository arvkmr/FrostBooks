package com.krossreg.krossbooksmanagerplayer.core.db

import androidx.lifecycle.LiveData
import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.Query
import com.krossreg.krossbooksmanagerplayer.core.AudioBookFile

@Dao
interface AudioFileDao {

    @Insert
    suspend fun insert(audiobookEntity: AudioFileEntity)

    @Delete
    suspend fun delete(audiobookEntity: AudioFileEntity)


    @Query("delete from audiofiles where audioBookId= :id")
    suspend fun deleteFileById(id:String)

    @Query("select * from audiofiles where audioBookId= :id")
    fun getAudioFiles(id:String): LiveData<List<AudioFileEntity>>

}