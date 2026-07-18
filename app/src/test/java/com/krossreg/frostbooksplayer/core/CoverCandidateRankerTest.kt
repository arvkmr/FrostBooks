package com.krossreg.frostbooksplayer.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CoverCandidateRankerTest {

    @Test
    fun `image search response retains source metadata and dimensions`() {
        val response = CoverApi.SearchResponse.fromJson(
            """
            {
              "results": [{
                "title": "Octavia E. Butler (Author)",
                "url": "https://www.goodreads.com/author/show/29535.Octavia_E_Butler",
                "source": "Goodreads",
                "image": "https://images.gr-assets.com/authors/123.jpg",
                "thumbnail": "https://tse.example/123.jpg",
                "width": 640,
                "height": 800
              }]
            }
            """.trimIndent(),
        )

        val cover = response.covers.single()
        assertEquals("Goodreads", cover.source)
        assertTrue(cover.sourceUrl.contains("/author/show/"))
        assertEquals(640, cover.width)
        assertEquals(800, cover.height)
    }

    @Test
    fun `author search prefers exact Goodreads author profile`() {
        val randomInterview = cover(
            id = "interview",
            title = "Interview with Octavia E. Butler",
            sourceUrl = "https://example.com/interviews/octavia-e-butler",
            width = 1200,
            height = 800,
        )
        val goodreads = cover(
            id = "goodreads",
            title = "Octavia E. Butler (Author of Kindred)",
            source = "Goodreads",
            sourceUrl = "https://www.goodreads.com/author/show/29535.Octavia_E_Butler",
            url = "https://images.gr-assets.com/authors/29535.jpg",
            width = 500,
            height = 700,
        )

        val ranked = CoverCandidateRanker.rank(
            listOf(randomInterview, goodreads),
            CoverSearchRequest.Author("Octavia E. Butler"),
        )

        assertEquals("goodreads", ranked.first().id)
    }

    @Test
    fun `author search rejects Goodreads book covers and social results`() {
        val bookCover = cover(
            id = "book",
            title = "Kindred book cover by Octavia E. Butler",
            source = "Goodreads",
            sourceUrl = "https://www.goodreads.com/book/show/60931.Kindred",
            url = "https://images.gr-assets.com/books/123.jpg",
            width = 400,
            height = 650,
        )
        val social = cover(
            id = "social",
            title = "Octavia E. Butler",
            sourceUrl = "https://www.pinterest.com/pin/123",
            width = 500,
            height = 700,
        )

        val ranked = CoverCandidateRanker.rank(
            listOf(bookCover, social),
            CoverSearchRequest.Author("Octavia E. Butler"),
        )

        assertTrue(ranked.isEmpty())
    }

    @Test
    fun `author search rejects a namesake with only the surname matching`() {
        val namesake = cover(
            id = "namesake",
            title = "Tabitha King (Author)",
            source = "Goodreads",
            sourceUrl = "https://www.goodreads.com/author/show/123.Tabitha_King",
            width = 500,
            height = 700,
        )

        val ranked = CoverCandidateRanker.rank(
            listOf(namesake),
            CoverSearchRequest.Author("Stephen King"),
        )

        assertTrue(ranked.isEmpty())
    }

    @Test
    fun `book search uses title and author to disambiguate Goodreads results`() {
        val wrongAuthor = cover(
            id = "wrong",
            title = "The Outsider by Albert Camus",
            source = "Goodreads",
            sourceUrl = "https://www.goodreads.com/book/show/123.The_Outsider",
            url = "https://images.gr-assets.com/books/123.jpg",
            width = 400,
            height = 650,
        )
        val rightAuthor = cover(
            id = "right",
            title = "The Outsider by Stephen King",
            source = "Goodreads",
            sourceUrl = "https://www.goodreads.com/book/show/36124936-the-outsider",
            url = "https://images.gr-assets.com/books/456.jpg",
            width = 400,
            height = 650,
        )

        val ranked = CoverCandidateRanker.rank(
            listOf(wrongAuthor, rightAuthor),
            CoverSearchRequest.Book("The Outsider", "Stephen King"),
        )

        assertEquals("right", ranked.first().id)
    }

    @Test
    fun `book search rejects Goodreads user avatars from a book page`() {
        val avatar = cover(
            id = "avatar",
            title = "New Life as a Max Level Archmage",
            source = "Goodreads",
            sourceUrl = "https://www.goodreads.com/book/show/250330385-new-life-as-a-max-level-archmage",
            url = "https://www.goodreads.com/_next/image?url=https:%2F%2Fi.gr-assets.com%2Fimages%2FS%2Fcompressed.photo.goodreads.com%2Fusers%2F1490294544i%2F66224236.jpg&w=48&q=75",
            width = 48,
            height = 48,
        )
        val properCover = cover(
            id = "cover",
            title = "New Life as a Max Level Archmage",
            source = "Goodreads",
            sourceUrl = "https://www.goodreads.com/book/show/250330385-new-life-as-a-max-level-archmage",
            url = "https://images.gr-assets.com/books/123.jpg",
            width = 400,
            height = 650,
        )

        val ranked = CoverCandidateRanker.rank(
            listOf(avatar, properCover),
            CoverSearchRequest.Book("Arcane Cadence - New Life As A Max Level Archmage", ""),
        )

        assertEquals(listOf("cover"), ranked.map { it.id })
    }

    @Test
    fun `placeholder images are never returned`() {
        val placeholder = cover(
            id = "placeholder",
            title = "Ursula K. Le Guin (Author)",
            source = "Goodreads",
            sourceUrl = "https://www.goodreads.com/author/show/874602.Ursula_K_Le_Guin",
            url = "https://images.gr-assets.com/authors/nophoto.jpg",
            width = 500,
            height = 700,
        )

        val ranked = CoverCandidateRanker.rank(
            listOf(placeholder),
            CoverSearchRequest.Author("Ursula K. Le Guin"),
        )

        assertTrue(ranked.isEmpty())
    }

    private fun cover(
        id: String,
        title: String,
        sourceUrl: String,
        source: String = "",
        url: String = "https://images.example.com/$id.jpg",
        width: Int,
        height: Int,
    ) = CoverApi.Cover(
        id = id,
        url = url,
        sourceUrl = sourceUrl,
        title = title,
        source = source,
        width = width,
        height = height,
    )
}
