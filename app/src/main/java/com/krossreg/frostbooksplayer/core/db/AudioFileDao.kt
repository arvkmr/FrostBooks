package com.krossreg.frostbooksplayer.core.db

import androidx.lifecycle.LiveData
import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Update

@Dao
interface AudioFileDao {

    @Insert
    suspend fun insert(audiobookEntityBook: AudioBookFileEntity)

    @Delete
    suspend fun delete(audiobookEntityBook: AudioBookFileEntity)


    @Query("delete from audiofiles where audioBookId= :id")
    suspend fun deleteFileById(id:String)

    @Query("select * from audiofiles where audioBookId= :id")
    fun getAudioFiles(id:String): LiveData<List<AudioBookFileEntity>>

    @Query("select * from audiofiles where audioBookId= :id")
    suspend fun getAudioFilesSync(id:String): List<AudioBookFileEntity>

    @Update
    suspend fun update(audiobookEntityBook: AudioBookFileEntity)

    @Update
    suspend fun updateAll(files: List<AudioBookFileEntity>)

    @Query("UPDATE audiofiles SET elapsedSeconds = :elapsedTime WHERE audioBookId = :bookId AND path = :path AND startTimeMs = :startTimeMs")
    suspend fun updateProgress(bookId: Long, path: String, startTimeMs: Long, elapsedTime: Float)

    @Query("UPDATE audiofiles SET durationInSecs = :duration WHERE audioBookId = :bookId AND path = :path AND startTimeMs = :startTimeMs")
    suspend fun updateDuration(bookId: Long, path: String, startTimeMs: Long, duration: Float)

    @Query("UPDATE audiofiles SET elapsedSeconds = durationInSecs WHERE audioBookId = :bookId")
    suspend fun markAllChaptersComplete(bookId: Long)

    @Query("UPDATE audiofiles SET elapsedSeconds = 0 WHERE audioBookId = :bookId")
    suspend fun resetAllChapters(bookId: Long)

    @Query("DELETE FROM audiofiles")
    suspend fun deleteAllFiles()

}
