package com.krossreg.frostbooksplayer.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DiscoveryCatalogTest {

    @Test
    fun parsesYesterdayListInDisplayedOrderAndLimitsTo25() {
        val items = (1..30).joinToString("\n") { index ->
            "<li><a href=\"/ebooks/$index\">Title $index by Author $index (${1_000 - index})</a></li>"
        }
        val html = """
            <html><body>
              <h2 id="books-last1">Top 100 EBooks yesterday</h2>
              <ol>$items</ol>
              <h2 id="authors-last1">Top authors</h2>
            </body></html>
        """.trimIndent()

        val books = DiscoveryCatalog.parseTopEbooks(html)

        assertEquals(25, books.size)
        assertEquals("1", books.first().catalogId)
        assertEquals("Title 1", books.first().title)
        assertEquals("Author 1", books.first().author)
        assertEquals("25", books.last().catalogId)
    }

    @Test
    fun splitsAuthorAtLastBySoTitleMayContainBy() {
        val html = """
            <h2 id="books-last1">Top books</h2>
            <ol><li><a href="/ebooks/42">Walking by Night by Jane Doe (99)</a></li></ol>
        """.trimIndent()

        val book = DiscoveryCatalog.parseTopEbooks(html).single()

        assertEquals("Walking by Night", book.title)
        assertEquals("Jane Doe", book.author)
        assertEquals("https://www.gutenberg.org/ebooks/42.epub3.images", book.downloadUrl)
    }

    @Test
    fun createsProviderSafeFileNames() {
        assertEquals("A_B_C_D_E_F_G_H_I", DiscoveryCatalog.safeFileName(" A/B:C*D?E\"F<G>H|I. "))
    }

    @Test
    fun curatedAudiobooksUseTheRequestedCatalogRecords() {
        assertEquals(listOf("4135", "4023", "12966"), DiscoveryCatalog.audiobooks.map { it.catalogId })
        assertTrue(DiscoveryCatalog.audiobooks.all { it.downloadUrl.startsWith("https://archive.org/") })
        assertTrue(DiscoveryCatalog.audiobooks.all { "%20" in it.downloadUrl })
    }
}
