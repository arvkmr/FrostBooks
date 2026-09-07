package com.krossreg.frostbooksplayer.audiobookshelf.upload

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudiobookshelfUploadMetadataTest {

    @Test
    fun opfContainsAllLocallyStoredMetadataAndSeriesSequence() {
        val xml = buildAbsMetadataOpf(
            AbsLocalUploadMetadata(
                audioBookId = 5,
                title = "Book 005 - Network Effect",
                author = "Martha Wells",
                narrator = "Kevin R. Free",
                publishedYear = "2020",
                genres = "Science Fiction/Fantasy; Adventure",
                series = "Murderbot Diaries",
            ),
        ).toString(Charsets.UTF_8)

        assertTrue(xml.contains("<dc:title>Book 005 - Network Effect</dc:title>"))
        assertTrue(xml.contains("opf:role=\"aut\">Martha Wells</dc:creator>"))
        assertTrue(xml.contains("opf:role=\"nrt\">Kevin R. Free</dc:creator>"))
        assertTrue(xml.contains("<dc:date>2020</dc:date>"))
        assertTrue(xml.contains("<dc:subject>Science Fiction</dc:subject>"))
        assertTrue(xml.contains("<dc:subject>Fantasy</dc:subject>"))
        assertTrue(xml.contains("<dc:subject>Adventure</dc:subject>"))
        assertTrue(xml.contains("name=\"calibre:series\" content=\"Murderbot Diaries\""))
        assertTrue(xml.contains("name=\"calibre:series_index\" content=\"5\""))
    }

    @Test
    fun opfEscapesUserMetadata() {
        val xml = buildAbsMetadataOpf(
            AbsLocalUploadMetadata(
                audioBookId = 8,
                title = "A & B <C>",
                author = "An \"Author\"",
                narrator = "",
                publishedYear = "",
                genres = "",
                series = "",
            ),
        ).toString(Charsets.UTF_8)

        assertTrue(xml.contains("A &amp; B &lt;C&gt;"))
        assertTrue(xml.contains("An &quot;Author&quot;"))
        assertFalse(xml.contains("calibre:series"))
    }
}
