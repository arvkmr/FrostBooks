package com.krossreg.frostbooksplayer.core.db

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * One contiguous interval of real user activity. Multiple intervals may share a
 * sessionId when the same title is resumed after a short break.
 */
@Entity(
    tableName = "activity_events",
    indices = [
        Index("startedAtEpochMs"),
        Index("sessionId"),
        Index(value = ["activityType", "contentId", "endedAtEpochMs"]),
        Index("isOpen")
    ]
)
data class ActivityEventEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val sessionId: String,
    val activityType: String,
    val contentId: Long,
    val startedAtEpochMs: Long,
    val endedAtEpochMs: Long,
    val activeDurationMs: Long,
    val playbackRate: Float,
    val isOpen: Boolean
)

object ActivityTypes {
    const val AUDIOBOOK = "audiobook"
    const val EBOOK_TTS = "ebook_tts"
    const val EBOOK_READING = "ebook_reading"

    val listening = setOf(AUDIOBOOK, EBOOK_TTS)
}
