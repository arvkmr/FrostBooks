package com.krossreg.krossbooksmanagerplayer.core.db

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "bookmarks")
data class BookmarkEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val audioBookId: Long,
    val audioFileId: String,
    val timestamp: Float,
    val note: String = "",
    val chapterIndex: Int = 0,
    val createdAt: Long = System.currentTimeMillis()
)
