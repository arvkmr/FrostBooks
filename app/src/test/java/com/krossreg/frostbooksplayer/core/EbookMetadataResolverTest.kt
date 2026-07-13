package com.krossreg.frostbooksplayer.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EbookMetadataResolverTest {

    @Test
    fun `recovers title author and cover hint from xhtml when package metadata is bad`() {
        val html = """
            <html>
              <head>
                <title>Age of Deception</title>
                <meta name="author" content="T.A. White" />
              </head>
              <body><p><img src="index-1_1.jpg" /></p></body>
            </html>
        """.trimIndent()

        val hints = EbookMetadataResolver.extractDocumentHints("index_split_000.html", html)
        val metadata = EbookMetadataResolver.resolve(
            fileName = "Age of Deception.epub",
            packageTitle = "9798617407756",
            packageAuthors = listOf("Unknown"),
            documentHints = listOf(hints)
        )

        assertEquals("Age of Deception", metadata.title)
        assertEquals("T.A. White", metadata.author)
        assertEquals("index-1_1.jpg", hints.coverHref)
    }

    @Test
    fun `uses display filename when no trustworthy title exists`() {
        val metadata = EbookMetadataResolver.resolve(
            fileName = "A Useful Filename.epub",
            packageTitle = "9781234567890",
            packageAuthors = emptyList(),
            documentHints = emptyList()
        )

        assertEquals("A Useful Filename", metadata.title)
        assertEquals("Unknown", metadata.author)
    }

    @Test
    fun `numeric identifiers are rejected without rejecting short numeric titles`() {
        assertTrue(EbookMetadataResolver.isLowQualityTitle("9798617407756"))
        assertTrue(EbookMetadataResolver.isLowQualityTitle("ISBN: 978-1-2345-6789-0"))
        assertTrue(EbookMetadataResolver.isLowQualityTitle("726fa076-400f-44cf-bac3-8c1a7a6de998"))
        assertFalse(EbookMetadataResolver.isLowQualityTitle("1984"))
        assertFalse(EbookMetadataResolver.isLowQualityTitle("2001: A Space Odyssey"))
    }

    @Test
    fun `resolves cover paths relative to nested content documents`() {
        assertEquals(
            "OEBPS/Images/cover.jpg",
            EbookMetadataResolver.resolveResourceHref(
                "OEBPS/Text/title.xhtml",
                "../Images/cover.jpg#image"
            )
        )
    }

    @Test
    fun `recovers author from visible byline when head metadata is absent`() {
        val hints = EbookMetadataResolver.extractDocumentHints(
            "title.xhtml",
            "<html><body><h1>The Book</h1><p>By Ada Writer</p></body></html>"
        )

        assertEquals("The Book", hints.title)
        assertEquals("Ada Writer", hints.author)
    }
}
