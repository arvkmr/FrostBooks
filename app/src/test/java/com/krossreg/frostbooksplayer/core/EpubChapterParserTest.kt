package com.krossreg.frostbooksplayer.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EpubChapterParserTest {

    @Test
    fun `builds every anchored toc entry instead of one chapter per resource`() {
        val chapters = EpubChapterParser.buildChapters(
            listOf(
                EpubNavigationPoint("ONE", "index_split_000.html", "p6"),
                EpubNavigationPoint("TWO", "index_split_000.html", "p19"),
                EpubNavigationPoint("THREE", "index_split_000.html", "p28"),
                EpubNavigationPoint("NINE", "index_split_001.html", "p121")
            )
        )

        assertEquals(4, chapters.size)
        assertEquals("p6", chapters[0].startFragment)
        assertEquals("p19", chapters[0].endFragment)
        assertEquals("p28", chapters[1].endFragment)
        assertEquals(null, chapters[2].endFragment)
        assertEquals("index_split_001.html", chapters[3].sourceHref)
    }

    @Test
    fun `extracts only text between adjacent chapter anchors`() {
        val html = """
            <html><body>
              <p>Front matter that does not belong to chapter one.</p>
              <p><a id="p6"></a>ONE</p>
              <p>First chapter paragraph.</p>
              <p><img src="../Images/scene.jpg" /></p>
              <p><a id="p19"></a>TWO</p>
              <p>Second chapter paragraph.</p>
            </body></html>
        """.trimIndent()
        val chapter = Chapter(
            title = "ONE",
            content = "",
            index = 0,
            sourceHref = "OEBPS/Text/index_split_000.html",
            startFragment = "p6",
            endFragment = "p19"
        )

        val text = EpubChapterParser.extractChapterText(html, chapter)

        assertTrue(text.contains("ONE"))
        assertTrue(text.contains("First chapter paragraph."))
        assertTrue(text.contains("[IMAGE:OEBPS/Images/scene.jpg]"))
        assertFalse(text.contains("Front matter"))
        assertFalse(text.contains("Second chapter"))
    }

    @Test
    fun `falls back to resource content when toc anchor is missing`() {
        val chapter = Chapter(
            title = "Broken link",
            content = "",
            index = 0,
            sourceHref = "chapter.xhtml",
            startFragment = "missing"
        )

        val text = EpubChapterParser.extractChapterText(
            "<html><body><p>Readable fallback content.</p></body></html>",
            chapter
        )

        assertEquals("Readable fallback content.", text)
    }
}
