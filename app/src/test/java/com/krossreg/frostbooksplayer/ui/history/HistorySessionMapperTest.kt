package com.krossreg.frostbooksplayer.ui.history

import com.krossreg.frostbooksplayer.core.db.ActivityEventEntity
import com.krossreg.frostbooksplayer.core.db.ActivityTypes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HistorySessionMapperTest {
    @Test
    fun `segments from one playback session are combined`() {
        val events = listOf(
            event(id = 1, sessionId = "session", start = 1_000, end = 61_000, duration = 60_000),
            event(id = 2, sessionId = "session", start = 61_000, end = 181_000, duration = 120_000)
        )

        val sessions = HistorySessionMapper.map(
            events = events,
            audiobooks = mapOf(42L to HistoryContentMetadata("Dracula", "Bram Stoker")),
            ebooks = emptyMap()
        )

        assertEquals(1, sessions.size)
        assertEquals(180_000L, sessions.single().activeDurationMs)
        assertEquals("Dracula", sessions.single().title)
        assertEquals(1_000L, sessions.single().startedAtEpochMs)
        assertEquals(181_000L, sessions.single().endedAtEpochMs)
    }

    @Test
    fun `sessions are newest first and retain their activity kind`() {
        val events = listOf(
            event(id = 1, sessionId = "old", start = 1_000, type = ActivityTypes.AUDIOBOOK),
            event(
                id = 2,
                sessionId = "new",
                start = 5_000,
                type = ActivityTypes.EBOOK_READING,
                contentId = 7
            )
        )

        val sessions = HistorySessionMapper.map(
            events = events,
            audiobooks = mapOf(42L to HistoryContentMetadata("Dracula", "Bram Stoker")),
            ebooks = mapOf(7L to HistoryContentMetadata("Frankenstein", "Mary Shelley"))
        )

        assertEquals(listOf("new", "old"), sessions.map { it.sessionId })
        assertEquals(HistoryActivityKind.EBOOK_READING, sessions.first().kind)
    }

    @Test
    fun `removed content remains visible but unavailable`() {
        val sessions = HistorySessionMapper.map(
            events = listOf(event(id = 1, sessionId = "missing", start = 1_000, isOpen = true)),
            audiobooks = emptyMap(),
            ebooks = emptyMap()
        )

        assertNull(sessions.single().title)
        assertFalse(sessions.single().isAvailable)
        assertTrue(sessions.single().isOpen)
    }

    private fun event(
        id: Long,
        sessionId: String,
        start: Long,
        end: Long = start + 1_000,
        duration: Long = 1_000,
        type: String = ActivityTypes.AUDIOBOOK,
        contentId: Long = 42,
        isOpen: Boolean = false
    ) = ActivityEventEntity(
        id = id,
        sessionId = sessionId,
        activityType = type,
        contentId = contentId,
        startedAtEpochMs = start,
        endedAtEpochMs = end,
        activeDurationMs = duration,
        playbackRate = 1f,
        isOpen = isOpen
    )
}
