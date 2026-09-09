package com.krossreg.frostbooksplayer.core

import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression net for the release-build Gson/R8 breakage, the same one
 * `AudiobookshelfDtoWireNameTest` pins for the Audiobookshelf package.
 *
 * The OpenLibrary and Wikipedia payloads are third-party contracts and the portrait cache
 * metadata is an on-disk format read back by a later build, so every field is pinned by
 * @SerializedName. If an annotation is dropped, R8 renames the Kotlin property in release
 * and Gson binds nothing -- author portraits then silently stop resolving in the shipped
 * app while still working in debug. These assertions fail first instead.
 */
class AuthorPortraitDtoWireNameTest {
    private val gson = Gson()

    @Test
    fun openLibraryAuthorSearchBindsThroughExplicitNames() {
        val response = gson.fromJson(
            """
            {"numFoundExact":true,
             "docs":[{"key":"/authors/OL23919A",
                      "name":"Ursula K. Le Guin",
                      "alternate_names":["Ursula Le Guin","U. K. Le Guin"],
                      "top_work":"A Wizard of Earthsea"}]}
            """.trimIndent(),
            OpenLibraryAuthorResponse::class.java,
        )

        assertTrue(response.numFoundExact)
        assertEquals(1, response.docs.size)
        val doc = response.docs.single()
        assertEquals("/authors/OL23919A", doc.key)
        assertEquals("Ursula K. Le Guin", doc.name)
        assertEquals(listOf("Ursula Le Guin", "U. K. Le Guin"), doc.alternateNames)
        assertEquals("A Wizard of Earthsea", doc.topWork)
    }

    @Test
    fun openLibraryBookSearchBindsThroughExplicitNames() {
        val response = gson.fromJson(
            """{"docs":[{"title":"The Left Hand of Darkness","author_key":["OL23919A"]}]}""",
            OpenLibraryBookResponse::class.java,
        )

        val doc = response.docs.single()
        assertEquals("The Left Hand of Darkness", doc.title)
        assertEquals(listOf("OL23919A"), doc.authorKeys)
    }

    @Test
    fun wikipediaFormatVersionTwoBindsThroughExplicitNames() {
        val response = gson.fromJson(
            """
            {"query":{"pages":[
              {"pageid":31860,
               "title":"Ursula K. Le Guin",
               "extract":"American author of speculative fiction.",
               "thumbnail":{"source":"https://upload.wikimedia.org/thumb.jpg"},
               "original":{"source":"https://upload.wikimedia.org/original.jpg"},
               "terms":{"description":["American writer"]}}]}}
            """.trimIndent(),
            WikipediaResponse::class.java,
        )

        val page = response.query?.pages?.single()
        requireNotNull(page)
        assertEquals(31860L, page.pageId)
        assertEquals("Ursula K. Le Guin", page.title)
        assertEquals("American author of speculative fiction.", page.extract)
        assertEquals("https://upload.wikimedia.org/thumb.jpg", page.thumbnail?.source)
        assertEquals("https://upload.wikimedia.org/original.jpg", page.original?.source)
        assertEquals(listOf("American writer"), page.terms?.descriptions)
    }

    @Test
    fun portraitCacheMetadataKeepsItsOnDiskKeys() {
        val json = gson.toJson(
            AuthorPortraitCacheMetadata(
                provider = AuthorPortraitProvider.OPEN_LIBRARY,
                sourceId = "OL23919A",
                sourceUrl = "https://openlibrary.org/authors/OL23919A",
                confidence = 82,
            ),
        )

        assertEquals(
            """{"provider":"OPEN_LIBRARY","sourceId":"OL23919A",""" +
                """"sourceUrl":"https://openlibrary.org/authors/OL23919A","confidence":82}""",
            json,
        )
    }

    @Test
    fun portraitCacheMetadataWrittenByAnEarlierBuildStillReads() {
        val metadata = gson.fromJson(
            """{"provider":"WIKIPEDIA","sourceId":"31860","sourceUrl":"https://en.wikipedia.org/?curid=31860","confidence":70}""",
            AuthorPortraitCacheMetadata::class.java,
        )

        assertEquals(AuthorPortraitProvider.WIKIPEDIA, metadata.provider)
        assertEquals("31860", metadata.sourceId)
        assertEquals("https://en.wikipedia.org/?curid=31860", metadata.sourceUrl)
        assertEquals(70, metadata.confidence)
    }

    @Test
    fun everyProviderConstantRoundTripsByName() {
        AuthorPortraitProvider.entries.forEach { provider ->
            val json = gson.toJson(provider)
            assertEquals("\"${provider.name}\"", json)
            assertEquals(provider, gson.fromJson(json, AuthorPortraitProvider::class.java))
        }
    }
}
