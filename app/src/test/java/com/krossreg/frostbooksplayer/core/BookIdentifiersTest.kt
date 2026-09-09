package com.krossreg.frostbooksplayer.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BookIdentifiersTest {

    @Test
    fun `search values follow the requested identifier priority`() {
        val identifiers = BookIdentifiers(isbn = "9781774248188", asin = "B0BJ353T7J")

        assertEquals(listOf("B0BJ353T7J", "9781774248188"), identifiers.searchValues(asinFirst = true))
        assertEquals(listOf("9781774248188", "B0BJ353T7J"), identifiers.searchValues(asinFirst = false))
    }

    @Test
    fun `separators are stripped and surrounding whitespace trimmed`() {
        assertEquals(
            listOf("9780451526532"),
            BookIdentifiers(isbn = " 978-0-451-52653-2 ").searchValues(asinFirst = false),
        )
        assertEquals(
            listOf("177424818X"),
            BookIdentifiers(isbn = "177424818 X").searchValues(asinFirst = false),
        )
    }

    @Test
    fun `missing identifiers are skipped without changing order`() {
        assertEquals(listOf("9781774248188"), BookIdentifiers(isbn = "9781774248188").searchValues(asinFirst = true))
        assertEquals(listOf("B0BJ353T7J"), BookIdentifiers(asin = "B0BJ353T7J").searchValues(asinFirst = false))
    }

    @Test
    fun `malformed values are rejected`() {
        assertTrue(BookIdentifiers(isbn = "not-a-code").isEmpty())
        assertTrue(BookIdentifiers(isbn = "978").isEmpty())
        assertTrue(BookIdentifiers(isbn = "97817742481881774").isEmpty())
        assertTrue(BookIdentifiers(asin = "").isEmpty())
        assertTrue(BookIdentifiers(isbn = null, asin = null).isEmpty())
        assertTrue(BookIdentifiers(isbn = "not-a-code", asin = " ").searchValues(asinFirst = true).isEmpty())
    }

    @Test
    fun `valid isbn and asin shapes are accepted`() {
        assertFalse(BookIdentifiers(isbn = "9781774248188").isEmpty())
        assertFalse(BookIdentifiers(isbn = "045152653x").isEmpty())
        assertFalse(BookIdentifiers(asin = "B08J5F3G4W").isEmpty())
    }
}
