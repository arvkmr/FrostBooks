package com.krossreg.krossbooksmanagerplayer.core

import androidx.lifecycle.LiveData

class AudioRepository(val audiobookDao: AudiobookDao,val audioFileDao: AudioFileDao) {


    val allaudiobooks:LiveData<List<AudiobookEntity>> = audiobookDao.getaudiobooks()
    val allaudiofiles: LiveData<List<AudiobookEntity>> = audioFileDao.getaudiofiles()


    suspend fun insertaudiobook(audiobookEntity:AudiobookEntity)
    {
        audiobookDao.insert(audiobookEntity)
    }
    suspend fun deleteaudiobook(audiobookEntity:AudiobookEntity)
    {
        audiobookDao.delete(audiobookEntity)
    }

    suspend fun insertaudiofile(audioFileEntity: AudioFileEntity)
    {
        audioFileDao.insert(audioFileEntity)
    }
    suspend fun deleteaudiofile(audioFileEntity: AudioFileEntity)
    {
        audioFileDao.delete(audioFileEntity)
    }



}