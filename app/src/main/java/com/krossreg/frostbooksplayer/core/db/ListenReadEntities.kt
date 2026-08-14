package com.krossreg.frostbooksplayer.core.db

import androidx.room.Entity
import androidx.room.Index

@Entity(
    tableName = "listen_read_links",
    primaryKeys = ["audioBookId"],
    indices = [Index("ebookRowId")],
)
data class ListenReadLinkEntity(
    val audioBookId: Long,
    val ebookRowId: Int,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = createdAt,
)

@Entity(
    tableName = "listen_read_transcripts",
    primaryKeys = ["audioBookId", "audioChapterIndex", "segmentStartMs"],
    indices = [
        Index(value = ["audioBookId", "audioChapterIndex", "segmentEndMs"]),
        Index("alignedEbookRowId"),
    ],
)
data class ListenReadTranscriptEntity(
    val audioBookId: Long,
    val audioChapterIndex: Int,
    val segmentStartMs: Long,
    val segmentEndMs: Long,
    val chapterFingerprint: String,
    val modelRevision: String,
    val transcript: String,
    val confidence: Float,
    val alignedEbookRowId: Int? = null,
    val ebookChapterIndex: Int? = null,
    val paragraphStart: Int? = null,
    val paragraphEnd: Int? = null,
    val matchScore: Float? = null,
    val updatedAt: Long = System.currentTimeMillis(),
)

@Entity(
    tableName = "listen_read_chapter_state",
    primaryKeys = ["audioBookId", "audioChapterIndex"],
    indices = [Index("state")],
)
data class ListenReadChapterStateEntity(
    val audioBookId: Long,
    val audioChapterIndex: Int,
    val chapterFingerprint: String,
    val modelRevision: String,
    val state: String,
    val processedUntilMs: Long = 0L,
    val lastError: String? = null,
    val updatedAt: Long = System.currentTimeMillis(),
)
