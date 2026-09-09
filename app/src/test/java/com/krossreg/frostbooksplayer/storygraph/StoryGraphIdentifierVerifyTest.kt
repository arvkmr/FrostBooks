package com.krossreg.frostbooksplayer.storygraph

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Edition pages list identifiers in Book details; that listing proves an exact match. */
class StoryGraphIdentifierVerifyTest {

    @Test
    fun `details section listing satisfies the identifier`() {
        val page = """
            <div class="book-details">
              <p>Format: Paperback</p>
              <p>ISBN/ASIN: 9781774248188</p>
              <p>Pages: 312</p>
            </div>
        """.trimIndent()

        assertTrue(bookPageListsIdentifier(page, "9781774248188"))
    }

    @Test
    fun `asin comparison ignores case`() {
        val page = "<p>ISBN/ASIN: B0BJ353T7J</p>"
        assertTrue(bookPageListsIdentifier(page, "b0bj353t7j"))
    }

    @Test
    fun `unrelated pages do not satisfy the identifier`() {
        assertFalse(bookPageListsIdentifier("<p>ISBN/ASIN: 9780451526532</p>", "9781774248188"))
        assertFalse(bookPageListsIdentifier("", "9781774248188"))
    }
}
