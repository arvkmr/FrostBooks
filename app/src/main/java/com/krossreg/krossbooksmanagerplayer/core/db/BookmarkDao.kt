package com.krossreg.krossbooksmanagerplayer.core.db

import androidx.room.*
import androidx.lifecycle.LiveData
import com.krossreg.krossbooksmanagerplayer.core.Bookmark

@Entity(tableName = "bookmarks")
data class BookmarkEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val audioBookId: Long,
    val audioFileId: Long,
    val timestamp: Float,
    val note: String = "",
    val chapterIndex: Int = 0,
    val createdAt: Long = System.currentTimeMillis()
)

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

    @Query("SELECT * FROM bookmarks ORDER BY createdAt DESC")
    fun getAllBookmarks(): LiveData<List<BookmarkEntity>>

    @Query("DELETE FROM bookmarks WHERE audioBookId = :audioBookId")
    suspend fun deleteBookmarksForBook(audioBookId: Long)

    @Query("DELETE FROM bookmarks WHERE id = :bookmarkId")
    suspend fun deleteBookmarkById(bookmarkId: Long)
}
