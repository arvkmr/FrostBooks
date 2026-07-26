package com.krossreg.frostbooksplayer.ui.history

import com.krossreg.frostbooksplayer.core.db.ActivityEventEntity
import com.krossreg.frostbooksplayer.core.db.ActivityTypes

enum class HistoryActivityKind {
    AUDIOBOOK,
    EBOOK_TTS,
    EBOOK_READING
}

data class HistoryContentMetadata(
    val title: String,
    val author: String
)

data class HistorySession(
    val sessionId: String,
    val kind: HistoryActivityKind,
    val contentId: Long,
    val title: String?,
    val author: String?,
    val startedAtEpochMs: Long,
    val endedAtEpochMs: Long,
    val activeDurationMs: Long,
    val isOpen: Boolean
) {
    val isAvailable: Boolean get() = title != null
}

object HistorySessionMapper {
    fun map(
        events: List<ActivityEventEntity>,
        audiobooks: Map<Long, HistoryContentMetadata>,
        ebooks: Map<Long, HistoryContentMetadata>
    ): List<HistorySession> = events
        .groupBy { event ->
            SessionKey(event.sessionId, event.activityType, event.contentId)
        }
        .mapNotNull { (key, sessionEvents) ->
            val kind = when (key.activityType) {
                ActivityTypes.AUDIOBOOK -> HistoryActivityKind.AUDIOBOOK
                ActivityTypes.EBOOK_TTS -> HistoryActivityKind.EBOOK_TTS
                ActivityTypes.EBOOK_READING -> HistoryActivityKind.EBOOK_READING
                else -> return@mapNotNull null
            }
            val metadata = when (kind) {
                HistoryActivityKind.AUDIOBOOK -> audiobooks[key.contentId]
                HistoryActivityKind.EBOOK_TTS,
                HistoryActivityKind.EBOOK_READING -> ebooks[key.contentId]
            }
            HistorySession(
                sessionId = key.sessionId,
                kind = kind,
                contentId = key.contentId,
                title = metadata?.title,
                author = metadata?.author,
                startedAtEpochMs = sessionEvents.minOf { it.startedAtEpochMs },
                endedAtEpochMs = sessionEvents.maxOf { it.endedAtEpochMs },
                activeDurationMs = sessionEvents.sumOf { it.activeDurationMs.coerceAtLeast(0L) },
                isOpen = sessionEvents.any { it.isOpen }
            )
        }
        .sortedWith(
            compareByDescending<HistorySession> { it.startedAtEpochMs }
                .thenByDescending { it.endedAtEpochMs }
        )

    private data class SessionKey(
        val sessionId: String,
        val activityType: String,
        val contentId: Long
    )
}
