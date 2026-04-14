package com.krossreg.krossbooksmanagerplayer.core.db

import androidx.lifecycle.LiveData

class AudioRepository(
    private val audioBookDao: AudiobookDao, 
    private val audioFileDao: AudioFileDao,
    private val bookmarkDao: BookmarkDao
) {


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

    // Bookmark operations
    suspend fun insertBookmark(bookmark: BookmarkEntity): Long {
        return bookmarkDao.insert(bookmark)
    }

    suspend fun deleteBookmark(bookmark: BookmarkEntity) {
        bookmarkDao.delete(bookmark)
    }

    suspend fun deleteBookmarkById(bookmarkId: Long) {
        bookmarkDao.deleteBookmarkById(bookmarkId)
    }

    fun getBookmarksForBook(audioBookId: Long): LiveData<List<BookmarkEntity>> {
        return bookmarkDao.getBookmarksForBook(audioBookId)
    }

    fun getAllBookmarks(): LiveData<List<BookmarkEntity>> {
        return bookmarkDao.getAllBookmarks()
    }

    suspend fun deleteBookmarksForBook(audioBookId: Long) {
        bookmarkDao.deleteBookmarksForBook(audioBookId)
    }

}