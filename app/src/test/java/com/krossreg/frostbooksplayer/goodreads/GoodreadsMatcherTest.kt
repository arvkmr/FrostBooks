package com.krossreg.frostbooksplayer.goodreads

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GoodreadsMatcherTest {
    @Test
    fun `normalizes subtitle series information and reordered author names`() {
        val best = GoodreadsMatcher.best(
            listOf(
                GoodreadsSearchResult("wrong", "Return of the Rune Bound Professor 6", "Actus", "/book/show/6", "cover"),
                GoodreadsSearchResult("right", "Return of the Rune Bound Professor 7 (The Runebound Professor, #7)", "Actus", "/book/show/7", "cover")
            ),
            "Return of the Runebound Professor 7: A progression fantasy epic",
            "Actus"
        )
        assertEquals("right", best?.id)
    }

    @Test
    fun `title prefix and Last First author form match`() {
        val best = GoodreadsMatcher.best(
            listOf(GoodreadsSearchResult("1", "Gironimo! Riding the Very Terrible 1914 Tour of Italy", "Doe, Jane", "/book/show/1")),
            "Gironimo!", "Jane Doe"
        )
        assertEquals("1", best?.id)
    }

    @Test
    fun `real cover wins an otherwise exact tie`() {
        val best = GoodreadsMatcher.best(
            listOf(
                GoodreadsSearchResult("no-cover", "Example Book 7", "Author", "/book/show/1"),
                GoodreadsSearchResult("cover", "Example Book 7", "Author", "/book/show/2", "https://images.example/cover.jpg")
            ), "Example Book 7", "Author"
        )
        assertEquals("cover", best?.id)
    }

    @Test
    fun `search parser keeps book metadata and ignores stock cover`() {
        val result = GoodreadsSearchResultParser.parse("""
            <tr itemscope itemtype="http://schema.org/Book">
              <td><a class="bookTitle" href="/book/show/12345-example"><span itemprop="name">Example Book</span></a></td>
              <td><a class="authorName"><span itemprop="name">Jane Doe</span></a></td>
              <td><img src="https://images.example/nophoto.jpg" /></td>
            </tr>
        """.trimIndent()).single()
        assertEquals("12345", result.id)
        assertEquals("Example Book", result.title)
        assertEquals("Jane Doe", result.author)
        assertNull(result.coverUrl)
    }

    @Test
    fun `blank cover links are ignored and cannot crash matching`() {
        val results = GoodreadsSearchResultParser.parse("""
            <div><a href="/book/show/111-cover"><img src="cover.jpg" /></a></div>
            <div><a class="bookTitle" href="/book/show/222-real"><span>Real Book</span></a><a class="authorName">Author</a></div>
        """.trimIndent())
        assertEquals(listOf("222"), results.map { it.id })
        assertEquals("222", GoodreadsMatcher.best(results, "Real Book", "Author")?.id)
    }
}
