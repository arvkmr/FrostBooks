package com.krossreg.frostbooksplayer.core.db

import androidx.room.*
import androidx.lifecycle.LiveData
import com.krossreg.frostbooksplayer.core.Bookmark

@Dao
interface BookmarkDao {
    @Insert
    suspend fun insert(bookmark: BookmarkEntity): Long

    @Update
    suspend fun update(bookmark: BookmarkEntity)

    @Delete
    suspend fun delete(bookmark: BookmarkEntity)

    @Query("SELECT * FROM bookmarks WHERE audioBookId = :audioBookId ORDER BY timestamp ASC")
    fun getBookmarksForBook(audioBookId: Long): LiveData<List<BookmarkEntity>>

    @Query("SELECT * FROM bookmarks WHERE audioBookId = :audioBookId ORDER BY timestamp ASC")
    suspend fun getBookmarksForBookSync(audioBookId: Long): List<BookmarkEntity>

    @Query("SELECT * FROM bookmarks ORDER BY createdAt DESC")
    fun getAllBookmarks(): LiveData<List<BookmarkEntity>>

    @Query("DELETE FROM bookmarks WHERE audioBookId = :audioBookId")
    suspend fun deleteBookmarksForBook(audioBookId: Long)

    @Query("DELETE FROM bookmarks WHERE id = :bookmarkId")
    suspend fun deleteBookmarkById(bookmarkId: Long)

    @Query("DELETE FROM bookmarks")
    suspend fun deleteAllBookmarks()
}
