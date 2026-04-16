package com.krossreg.krossbooksmanagerplayer.core

import com.krossreg.krossbooksmanagerplayer.core.db.BookmarkEntity

/**
 * Represents a bookmark in an audiobook
 */
data class Bookmark(
    val id: Long = 0,
    val audioBookId: Long,
    val audioFileId: String,
    val timestamp: Float, // Position in seconds within the audio file
    val note: String = "",
    val chapterIndex: Int = 0,
    val createdAt: Long = System.currentTimeMillis()
) {
    companion object {
        fun fromEntity(entity: BookmarkEntity): Bookmark {
            return Bookmark(
                id = entity.id,
                audioBookId = entity.audioBookId,
                audioFileId = entity.audioFileId,
                timestamp = entity.timestamp,
                note = entity.note,
                chapterIndex = entity.chapterIndex,
                createdAt = entity.createdAt
            )
        }

        fun toEntity(bookmark: Bookmark): BookmarkEntity {
            return BookmarkEntity(
                id = bookmark.id,
                audioBookId = bookmark.audioBookId,
                audioFileId = bookmark.audioFileId,
                timestamp = bookmark.timestamp,
                note = bookmark.note,
                chapterIndex = bookmark.chapterIndex,
                createdAt = bookmark.createdAt
            )
        }
    }
}