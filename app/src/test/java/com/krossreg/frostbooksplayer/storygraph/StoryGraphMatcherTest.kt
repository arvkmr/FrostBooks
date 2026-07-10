package com.krossreg.frostbooksplayer.storygraph

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class StoryGraphMatcherTest {
    @Test
    fun `exact normalized title and author wins over partial result`() {
        val best = StoryGraphMatcher.best(
            listOf(
                StoryGraphSearchResult("partial", "The Hobbit Illustrated", "Someone Else", "/books/partial"),
                StoryGraphSearchResult("exact", "The Hobbit", "J.R.R. Tolkien", "/books/exact")
            ),
            "The Hobbit",
            "J R R Tolkien"
        )
        assertEquals("exact", best?.id)
    }

    @Test
    fun `read state preserves the local completion day while superseding reading`() {
        val state = com.krossreg.frostbooksplayer.core.db.StoryGraphSyncState(
            localKey = "ebook:42", localType = "ebook", localId = 42,
            title = "Book", author = "Author", desiredStatus = StoryGraphStatus.READING.name,
            occurredAt = 1
        ).copy(desiredStatus = StoryGraphStatus.READ.name, finishedOnEpochDay = LocalDate.of(2026, 7, 10).toEpochDay())
        assertEquals(StoryGraphStatus.READ.name, state.desiredStatus)
        assertEquals(LocalDate.of(2026, 7, 10).toEpochDay(), state.finishedOnEpochDay)
        assertTrue(state.syncedStatus == null)
    }
}
