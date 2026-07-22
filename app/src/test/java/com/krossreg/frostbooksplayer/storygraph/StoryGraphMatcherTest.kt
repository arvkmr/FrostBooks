package com.krossreg.frostbooksplayer.storygraph

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.jsoup.Jsoup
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
    fun `subtitle removal and collapsed word spacing match the canonical edition`() {
        val best = StoryGraphMatcher.best(
            listOf(StoryGraphSearchResult("runebound", "Return of the Rune Bound Professor 7", "Actus", "/books/runebound")),
            "Return of the Runebound Professor 7: A progression fantasy epic",
            "Actus"
        )
        assertEquals("runebound", best?.id)
    }

    @Test
    fun `cover is preferred when title author and volume scores are tied`() {
        val best = StoryGraphMatcher.best(
            listOf(
                StoryGraphSearchResult("no-cover", "Example Book 7", "Author", "/books/no-cover"),
                StoryGraphSearchResult("cover", "Example Book 7", "Author", "/books/cover", "https://cdn.example/cover.jpg")
            ),
            "Example Book 7",
            "Author"
        )
        assertEquals("cover", best?.id)
    }

    @Test
    fun `parser keeps result metadata and detects a cover image`() {
        val results = StoryGraphSearchResultParser.parse("""
            <ul id="search-results-ul"><li class="book-pane">
              <a href="/books/11111111-1111-1111-1111-111111111111"><h3>Example Book 7</h3></a>
              <h2>Author</h2><img src="https://cdn.example/cover.jpg" />
            </li></ul>
        """.trimIndent())
        assertEquals("Example Book 7", results.single().title)
        assertEquals("Author", results.single().author)
        assertEquals("https://cdn.example/cover.jpg", results.single().coverUrl)
    }

    @Test
    fun `parser ignores StoryGraph placeholder images when preferring cover art`() {
        val results = StoryGraphSearchResultParser.parse("""
            <a href="/books/11111111-1111-1111-1111-111111111111" class="book-list-option">
              <div class="placeholder-cover"><img src="https://assets.thestorygraph.com/placeholder-cover.jpg" /></div>
              <h1>Return of the Runebound Professor 7: A Progression Fantasy Epic</h1><h2>Actus</h2>
            </a>
        """.trimIndent())
        assertEquals(null, results.single().coverUrl)
        assertEquals("Actus", results.single().author)
    }

    @Test
    fun `searches title variants before relying on author metadata`() {
        assertEquals(
            listOf(
                "Return of the Runebound Professor 7",
                "Return of the Runebound Professor 7: A Progression Fantasy Epic",
                "Return of the Runebound Professor 7 Actus"
            ),
            StoryGraphSearchQueryPlanner.queries(
                "Return of the Runebound Professor 7: A Progression Fantasy Epic",
                "Actus"
            )
        )
    }

    @Test
    fun `progress form sends a percentage without changing its book id or csrf token`() {
        val document = Jsoup.parse("""
            <form action="/update-progress" method="post">
              <input name="authenticity_token" value="secret">
              <input name="read_status[progress_number]">
              <select name="read_status[progress_type]">
                <option value="pages">pages</option><option value="percentage">%</option>
              </select>
              <input name="book_id" value="book-42">
            </form>
        """.trimIndent())

        val form = StoryGraphProgressForm.findAndApply(document, "book-42", 37)!!

        assertEquals("37", form.getElementsByAttributeValue("name", "read_status[progress_number]").`val`())
        assertEquals("percentage", form.getElementsByAttributeValue("name", "read_status[progress_type]").`val`())
        assertEquals("secret", form.getElementsByAttributeValue("name", "authenticity_token").`val`())
        assertEquals("book-42", form.getElementsByAttributeValue("name", "book_id").`val`())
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
