package com.krossreg.frostbooksplayer.core.db

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

// Every read of this table filters by audioBookId, but the primary key is the synthetic row id,
// so each lookup was a full scan.
@Entity(tableName = "bookmarks", indices = [Index("audioBookId")])
data class BookmarkEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val audioBookId: Long,
    val audioFileId: String,
    val timestamp: Float,
    val note: String = "",
    val chapterIndex: Int = 0,
    val createdAt: Long = System.currentTimeMillis()
)
