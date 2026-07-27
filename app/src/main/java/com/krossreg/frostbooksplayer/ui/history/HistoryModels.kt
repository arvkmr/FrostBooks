package com.krossreg.frostbooksplayer.ui.history

import com.krossreg.frostbooksplayer.core.db.ActivityEventEntity
import com.krossreg.frostbooksplayer.core.db.ActivityTypes
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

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

data class HistoryDayEntry(
    val kind: HistoryActivityKind,
    val contentId: Long,
    val title: String?,
    val author: String?,
    val firstStartedAtEpochMs: Long,
    val lastEndedAtEpochMs: Long,
    val activeDurationMs: Long,
    val sessionCount: Int,
    val isOpen: Boolean
) {
    val isAvailable: Boolean get() = title != null
}

data class HistoryDay(
    val date: LocalDate,
    val entries: List<HistoryDayEntry>,
    val activeDurationMs: Long,
    val sessionCount: Int,
    val bookCount: Int
)

object HistoryDayMapper {
    fun map(
        sessions: List<HistorySession>,
        zoneId: ZoneId = ZoneId.systemDefault()
    ): List<HistoryDay> = sessions
        .groupBy { session ->
            Instant.ofEpochMilli(session.startedAtEpochMs).atZone(zoneId).toLocalDate()
        }
        .map { (date, daySessions) ->
            val entries = daySessions
                .groupBy { session -> EntryKey(session.kind, session.contentId) }
                .map { (key, contentSessions) ->
                    val latestMetadata = contentSessions.firstOrNull { it.title != null }
                    HistoryDayEntry(
                        kind = key.kind,
                        contentId = key.contentId,
                        title = latestMetadata?.title,
                        author = latestMetadata?.author,
                        firstStartedAtEpochMs = contentSessions.minOf { it.startedAtEpochMs },
                        lastEndedAtEpochMs = contentSessions.maxOf { it.endedAtEpochMs },
                        activeDurationMs = contentSessions.sumOf {
                            it.activeDurationMs.coerceAtLeast(0L)
                        },
                        sessionCount = contentSessions.size,
                        isOpen = contentSessions.any { it.isOpen }
                    )
                }
                .sortedByDescending { it.firstStartedAtEpochMs }
            HistoryDay(
                date = date,
                entries = entries,
                activeDurationMs = daySessions.sumOf { it.activeDurationMs.coerceAtLeast(0L) },
                sessionCount = daySessions.size,
                bookCount = daySessions.distinctBy { session ->
                    BookKey(
                        isAudiobook = session.kind == HistoryActivityKind.AUDIOBOOK,
                        contentId = session.contentId
                    )
                }.size
            )
        }
        .sortedByDescending { it.date }

    private data class EntryKey(
        val kind: HistoryActivityKind,
        val contentId: Long
    )

    private data class BookKey(
        val isAudiobook: Boolean,
        val contentId: Long
    )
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
