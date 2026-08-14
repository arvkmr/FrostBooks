package com.krossreg.frostbooksplayer.core.listenread

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ListenReadMatcherTest {
    private val paragraphs = listOf(
        paragraph(0, 0, "The rain moved softly across the old glass while everyone waited in silence."),
        paragraph(1, 90, "Mara lifted the brass lantern and walked slowly into the narrow underground passage."),
        paragraph(2, 190, "At the final door she heard three quiet knocks and remembered her father's warning."),
        paragraph(3, 290, "Beyond the door the river shone silver beneath a sky filled with winter stars."),
    )

    @Test
    fun `normalization folds case punctuation and diacritics`() {
        assertEquals("deja vu cafe", ListenReadMatcher.normalize("Déjà-vu, CAFÉ!"))
    }

    @Test
    fun `paragraph offsets use the exact rendered chapter string`() {
        val text = "Chapter One\n\nFirst paragraph.\nSecond paragraph.\n\n"
        val parsed = ListenReadParagraphs.fromFormattedChapter(text, 4, 10)

        assertEquals(listOf(10, 11, 12), parsed.map { it.sequenceIndex })
        assertEquals("First paragraph.", text.substring(parsed[1].start, parsed[1].endExclusive))
        assertEquals(4, parsed[2].chapterIndex)
    }

    @Test
    fun `matches a short noisy ASR excerpt inside a longer paragraph`() {
        val match = ListenReadMatcher.match(
            "mara lifted brass lanturn and walked into the narrow under ground passage",
            0.78f,
            paragraphs,
        )

        assertEquals(1, match?.paragraph?.sequenceIndex)
        assertTrue((match?.score ?: 0f) >= 0.58f)
    }

    @Test
    fun `continuity permits a useful lower confidence neighboring anchor`() {
        val match = ListenReadMatcher.match(
            "at final door she heard three knocks remembered fathers warning",
            0.35f,
            paragraphs,
            previousSequenceIndex = 1,
        )

        assertEquals(2, match?.paragraph?.sequenceIndex)
    }

    @Test
    fun `ambiguous repeated text is not accepted`() {
        val repeated = listOf(
            paragraph(0, 0, "He opened the door and stepped into the quiet room without speaking."),
            paragraph(1, 100, "He opened the door and stepped into the quiet room without speaking."),
        )

        assertNull(ListenReadMatcher.match("opened the door stepped into the quiet room", 0.9f, repeated))
    }

    @Test
    fun `diagnostics retain rejected best candidate and reason`() {
        val decision = ListenReadMatcher.evaluate("too short", 0f, paragraphs)

        assertNull(decision.match)
        assertTrue(decision.reason.contains("2 tokens"))
    }

    @Test
    fun `strong evidence can relocate after chapter count mismatch`() {
        val match = ListenReadMatcher.match(
            "beyond the door the river shone silver beneath a sky filled with winter stars",
            0.95f,
            paragraphs,
            previousSequenceIndex = 0,
        )

        assertEquals(3, match?.paragraph?.sequenceIndex)
    }

    private fun paragraph(index: Int, start: Int, text: String) = EbookParagraph(
        sequenceIndex = index,
        chapterIndex = 0,
        start = start,
        endExclusive = start + text.length,
        text = text,
    )
}
