package com.krossreg.frostbooksplayer.core

import com.krossreg.frostbooksplayer.core.objects.AuthorGrouping
import org.junit.Assert.*
import org.junit.Test

class AuthorGroupingTest {

    // ── normalize ────────────────────────────────────────────────────────

    @Test
    fun `normalize folds punctuation and spacing`() {
        assertEquals("j k rowling", AuthorGrouping.normalize("J.K. Rowling"))
        assertEquals("j k rowling", AuthorGrouping.normalize("J. K.  Rowling"))
        assertEquals("stephen king", AuthorGrouping.normalize("  Stephen   King  "))
    }

    // ── areSimilar ───────────────────────────────────────────────────────

    @Test
    fun `punctuation and spacing variants are similar`() {
        assertTrue(AuthorGrouping.areSimilar("J.K. Rowling", "JK Rowling"))
        assertTrue(AuthorGrouping.areSimilar("J.K. Rowling", "J. K. Rowling"))
    }

    @Test
    fun `token order variants are similar`() {
        assertTrue(AuthorGrouping.areSimilar("King, Stephen", "Stephen King"))
    }

    @Test
    fun `small typos are similar`() {
        assertTrue(AuthorGrouping.areSimilar("Brandon Sanderson", "Brandon Sandrson"))
    }

    @Test
    fun `different authors are not similar`() {
        assertFalse(AuthorGrouping.areSimilar("Stephen King", "Brandon Sanderson"))
        assertFalse(AuthorGrouping.areSimilar("George Orwell", "Aldous Huxley"))
    }

    @Test
    fun `blank names are not merged with real names`() {
        assertFalse(AuthorGrouping.areSimilar("", "Stephen King"))
    }

    // ── group ────────────────────────────────────────────────────────────

    @Test
    fun `group merges variant spellings into one cluster`() {
        val names = listOf("J.K. Rowling", "JK Rowling", "J. K. Rowling", "Stephen King")
        val clusters = AuthorGrouping.group(names) { it }
        assertEquals(2, clusters.size)
        val rowling = clusters.first { it.displayName.contains("Rowling") }
        assertEquals(3, rowling.items.size)
    }

    @Test
    fun `group picks most common spelling as display name`() {
        val names = listOf("JK Rowling", "J.K. Rowling", "J.K. Rowling")
        val clusters = AuthorGrouping.group(names) { it }
        assertEquals(1, clusters.size)
        assertEquals("J.K. Rowling", clusters.first().displayName)
    }

    @Test
    fun `group keeps distinct authors separate`() {
        val names = listOf("Stephen King", "Brandon Sanderson", "George Orwell")
        val clusters = AuthorGrouping.group(names) { it }
        assertEquals(3, clusters.size)
    }

    @Test
    fun `group preserves item payloads`() {
        data class Book(val title: String, val author: String)
        val books = listOf(
            Book("A", "J.K. Rowling"),
            Book("B", "JK Rowling"),
            Book("C", "Stephen King")
        )
        val clusters = AuthorGrouping.group(books) { it.author }
        val rowling = clusters.first { it.displayName.contains("Rowling") }
        assertEquals(setOf("A", "B"), rowling.items.map { it.title }.toSet())
    }

    @Test
    fun `group handles a large library with repeated author spellings`() {
        val names = List(10_000) { index ->
            when (index % 4) {
                0 -> "J.K. Rowling"
                1 -> "JK Rowling"
                2 -> "King, Stephen"
                else -> "Stephen King"
            }
        }

        val clusters = AuthorGrouping.group(names) { it }

        assertEquals(2, clusters.size)
        assertEquals(10_000, clusters.sumOf { it.items.size })
        assertEquals(listOf(5_000, 5_000), clusters.map { it.items.size }.sorted())
    }
}
