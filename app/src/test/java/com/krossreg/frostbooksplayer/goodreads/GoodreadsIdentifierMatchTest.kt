package com.krossreg.frostbooksplayer.goodreads

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** An identifier search only counts when Goodreads redirected to the edition page. */
class GoodreadsIdentifierMatchTest {

    @Test
    fun `book page urls expose the edition id`() {
        assertEquals(
            "61851744",
            bookIdFromBookShowUrl("https://www.goodreads.com/book/show/61851744-the-way-of-kings"),
        )
        assertEquals(
            "123",
            bookIdFromBookShowUrl("https://www.goodreads.com/en/book/show/123.Title?from_search=1"),
        )
    }

    @Test
    fun `search result pages do not look like matches`() {
        assertNull(bookIdFromBookShowUrl("https://www.goodreads.com/search?q=9781774248188&search_type=books"))
        assertNull(bookIdFromBookShowUrl("https://www.goodreads.com/book/show/abc-no-digits"))
        assertNull(bookIdFromBookShowUrl(""))
    }
}
