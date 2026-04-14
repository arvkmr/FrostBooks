package com.krossreg.krossbooksmanagerplayer.core.db

import androidx.lifecycle.LiveData

class AudioRepository(private val audioBookDao: AudiobookDao, private val audioFileDao: AudioFileDao,) {


    val books:LiveData<List<AudioBookAndFiles>> = audioBookDao.getAudioBooks()


    suspend fun insertAudioBook(audioBookEntity: AudioBookEntity)
    {
        audioBookDao.insert(audioBookEntity)
    }
    suspend fun deleteAudioBook(audioBookEntity: AudioBookEntity)
    {
        audioBookDao.delete(audioBookEntity)
    }

    suspend fun insertAudioFile(audioBookFileEntity: AudioBookFileEntity)
    {
        audioFileDao.insert(audioBookFileEntity)
    }

    suspend fun deleteAudioFile(fileID: String)
    {
        audioFileDao.deleteFileById(fileID)
    }

    suspend fun getAudioFilesFor(bookId: String): List<AudioBookFileEntity>
    {
        return audioFileDao.getAudioFilesSync(bookId)
    }

}