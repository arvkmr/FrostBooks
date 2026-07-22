package com.krossreg.frostbooksplayer.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AuthorPortraitResolverTest {

    @Test
    fun `portrait cache key stays stable when an author's library changes`() {
        val initial = AuthorPortraitCacheKey.forRequest(
            AuthorPortraitRequest("Octavia E. Butler", listOf("Kindred")),
        )
        val afterAddingBooks = AuthorPortraitCacheKey.forRequest(
            AuthorPortraitRequest("Octavia E. Butler", listOf("Kindred", "Parable of the Sower")),
        )

        assertEquals(initial, afterAddingBooks)
    }

    @Test
    fun `portrait cache key recognizes reordered author names`() {
        assertEquals(
            AuthorPortraitCacheKey.forRequest(AuthorPortraitRequest("Ursula K. Le Guin", emptyList())),
            AuthorPortraitCacheKey.forRequest(AuthorPortraitRequest("Le Guin, Ursula K.", emptyList())),
        )
    }

    @Test
    fun `Open Library top work verifies exact author identity`() {
        val resolver = resolver(
            authors = """
                {
                  "numFoundExact": true,
                  "docs": [{
                    "key": "OL29535A",
                    "name": "Octavia E. Butler",
                    "alternate_names": ["Octavia Estelle Butler"],
                    "top_work": "Kindred"
                  }]
                }
            """,
        )

        val candidate = resolver.resolve(
            AuthorPortraitRequest("Octavia E. Butler", listOf("Kindred")),
        )!!

        assertEquals(AuthorPortraitProvider.OPEN_LIBRARY, candidate.provider)
        assertEquals("OL29535A", candidate.sourceId)
        assertTrue(candidate.imageUrl.contains("/a/olid/OL29535A-L.jpg"))
        assertTrue(candidate.confidence >= 95)
    }

    @Test
    fun `known local work disambiguates authors with the same name`() {
        val resolver = resolver(
            authors = """
                {
                  "numFoundExact": true,
                  "docs": [
                    {"key":"OL1A", "name":"Alex Smith", "top_work":"A Business Memoir"},
                    {"key":"OL2A", "name":"Alex Smith", "top_work":"A Different Novel"}
                  ]
                }
            """,
            books = """
                {
                  "docs": [
                    {"title":"The Glass Harbour", "author_key":["OL2A"]},
                    {"title":"Quarterly Leadership", "author_key":["OL1A"]}
                  ]
                }
            """,
        )

        val candidate = resolver.resolve(
            AuthorPortraitRequest("Alex Smith", listOf("The Glass Harbour")),
        )!!

        assertEquals("OL2A", candidate.sourceId)
        assertTrue(candidate.confidence >= 90)
    }

    @Test
    fun `ambiguous common name without a work match is not guessed`() {
        val resolver = resolver(
            authors = """
                {
                  "numFoundExact": true,
                  "docs": [
                    {"key":"OL1A", "name":"Alex Smith", "top_work":"Memoir"},
                    {"key":"OL2A", "name":"Alex Smith", "top_work":"Poems"}
                  ]
                }
            """,
            books = """{"docs":[]}""",
            wikipedia = """{"query":{"pages":[]}}""",
        )

        val candidate = resolver.resolve(
            AuthorPortraitRequest("Alex Smith", listOf("Unknown Local Book")),
        )

        assertNull(candidate)
    }

    @Test
    fun `Wikipedia writer and known work provide authoritative fallback`() {
        val resolver = resolver(
            authors = """{"numFoundExact":false,"docs":[]}""",
            wikipedia = """
                {
                  "query": {
                    "pages": [{
                      "pageid": 12345,
                      "title": "N. K. Jemisin",
                      "extract": "N. K. Jemisin is an American novelist known for The Fifth Season.",
                      "terms": {"description":["American science fiction writer"]},
                      "original": {"source":"https://upload.wikimedia.org/jemisin.jpg"}
                    }]
                  }
                }
            """,
        )

        val candidate = resolver.resolve(
            AuthorPortraitRequest("N.K. Jemisin", listOf("The Fifth Season")),
        )!!

        assertEquals(AuthorPortraitProvider.WIKIPEDIA, candidate.provider)
        assertEquals("12345", candidate.sourceId)
        assertEquals("https://upload.wikimedia.org/jemisin.jpg", candidate.imageUrl)
        assertTrue(candidate.confidence >= 90)
    }

    @Test
    fun `Wikipedia namesake without a writing occupation is rejected`() {
        val resolver = resolver(
            authors = """{"numFoundExact":false,"docs":[]}""",
            wikipedia = """
                {
                  "query": {
                    "pages": [{
                      "pageid": 77,
                      "title": "Jordan Lee",
                      "extract": "Jordan Lee is a professional football player.",
                      "terms": {"description":["American football player"]},
                      "original": {"source":"https://upload.wikimedia.org/lee.jpg"}
                    }]
                  }
                }
            """,
        )

        assertNull(
            resolver.resolve(AuthorPortraitRequest("Jordan Lee", listOf("A Quiet House"))),
        )
    }

    @Test
    fun `series suffixes do not prevent structured title matches`() {
        assertTrue(
            AuthorIdentityMatcher.titlesMatch(
                "Dune (Dune, #1) [Unabridged]",
                "Dune",
            ),
        )
        assertFalse(AuthorIdentityMatcher.titlesMatch("Dune", "Dune Messiah"))
    }

    @Test
    fun `short generic title does not create Wikipedia evidence from ordinary prose`() {
        assertFalse(
            AuthorIdentityMatcher.titleAppearsInText(
                "It",
                "It is an ordinary sentence about a novelist.",
            ),
        )
    }

    @Test
    fun `title words scattered through biography are not treated as a work match`() {
        assertFalse(
            AuthorIdentityMatcher.titleAppearsInText(
                "Glass Harbour",
                "Her glass sculptures were exhibited widely. She later moved near a harbour.",
            ),
        )
    }

    private fun resolver(
        authors: String,
        books: String? = null,
        wikipedia: String? = null,
    ): AuthorIdentityResolver {
        val transport = AuthorMetadataTransport { url ->
            when {
                "/search/authors.json" in url -> authors.trimIndent()
                "openlibrary.org/search.json" in url -> books?.trimIndent()
                "wikipedia.org/w/api.php" in url -> wikipedia?.trimIndent()
                else -> null
            }
        }
        return AuthorIdentityResolver(transport)
    }
}
