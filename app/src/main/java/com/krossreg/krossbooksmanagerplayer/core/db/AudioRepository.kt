package com.krossreg.krossbooksmanagerplayer.core.db

import androidx.lifecycle.LiveData

class AudioRepository(private val audioBookDao: AudiobookDao, private val audioFileDao: AudioFileDao,) {


    val books:LiveData<List<AudioBookAndFiles>> = audioBookDao.getAudioBooks()


    suspend fun insertAudioBook(audiobookEntity: AudiobookEntity)
    {
        audioBookDao.insert(audiobookEntity)
    }
    suspend fun deleteAudioBook(audiobookEntity: AudiobookEntity)
    {
        audioBookDao.delete(audiobookEntity)
    }

    suspend fun insertAudioFile(audioFileEntity: AudioFileEntity)
    {
        audioFileDao.insert(audioFileEntity)
    }

    suspend fun deleteAudioFile(fileID: String)
    {
        audioFileDao.deleteFileById(fileID)
    }

    suspend fun getAudioFilesFor(bookId: String)
    {
        audioFileDao.getAudioFiles(bookId)
    }

}