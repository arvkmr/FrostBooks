package com.krossreg.frostbooksplayer.core.listenread

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class ListenReadSentenceRefinerTest {
    private val paragraph = "Meanwhile, Biscuit sleeps in Isabella's arms. Even now he sometimes enters a shorter food coma. Tess thinks that since he is a pup, he needs to sleep more."

    @Test
    fun `refines a long paragraph to the spoken sentence`() {
        val result = ListenReadSentenceRefiner.refine(
            transcript = "tess thinks that since he's a pup he needs to sleep more",
            confidence = 0f,
            slices = listOf(ListenReadTextSlice(100, paragraph)),
            paragraphStart = 100,
            paragraphEnd = 100 + paragraph.length,
        )

        assertNotNull(result)
        assertEquals(1, result!!.sentenceRanges.size)
        assertEquals(
            "Tess thinks that since he is a pup, he needs to sleep more.",
            paragraph.substring(result.startInChapter - 100, result.endInChapter - 100),
        )
    }

    @Test
    fun `refines a transcript spanning two adjacent sentences`() {
        val result = ListenReadSentenceRefiner.refine(
            transcript = "biscuit sleeps in isabellas arms even now he sometimes enters a shorter food coma",
            confidence = 0f,
            slices = listOf(ListenReadTextSlice(0, paragraph)),
            paragraphStart = 0,
            paragraphEnd = paragraph.length,
        )

        assertNotNull(result)
        assertEquals(2, result!!.sentenceRanges.size)
        assertEquals(
            "Meanwhile, Biscuit sleeps in Isabella's arms. Even now he sometimes enters a shorter food coma.",
            paragraph.substring(result.startInChapter, result.endInChapter),
        )
    }

    @Test
    fun `advances between refined sentences during one audio segment`() {
        val refined = ListenReadRefinedRange(
            startInChapter = 100,
            endInChapter = 200,
            score = 0.8f,
            sentenceRanges = listOf(
                ListenReadSentenceRange(100, 140),
                ListenReadSentenceRange(140, 200),
            ),
        )

        val early = ListenReadSentenceRefiner.sentenceAtPlaybackPosition(refined, 1_000L, 11_000L, 2_000L)
        val late = ListenReadSentenceRefiner.sentenceAtPlaybackPosition(refined, 1_000L, 11_000L, 9_000L)

        assertEquals(0, early.first)
        assertEquals(ListenReadSentenceRange(100, 140), early.second)
        assertEquals(1, late.first)
        assertEquals(ListenReadSentenceRange(140, 200), late.second)
    }

    @Test
    fun `selects the last refined sentence at and after segment end`() {
        val refined = ListenReadRefinedRange(
            startInChapter = 0,
            endInChapter = 20,
            score = 0.8f,
            sentenceRanges = listOf(
                ListenReadSentenceRange(0, 10),
                ListenReadSentenceRange(10, 20),
            ),
        )

        val selected = ListenReadSentenceRefiner.sentenceAtPlaybackPosition(
            refined,
            segmentStartMs = 1_000L,
            segmentEndMs = 3_000L,
            positionMs = 4_000L,
        )

        assertEquals(1, selected.first)
        assertEquals(ListenReadSentenceRange(10, 20), selected.second)
    }

    @Test
    fun `refines speech spanning adjacent ebook paragraphs`() {
        val first = "The first paragraph ends here."
        val second = "The next paragraph starts with this sentence. Another sentence follows."
        val secondStart = first.length + 2

        val result = ListenReadSentenceRefiner.refine(
            transcript = "paragraph ends here the next paragraph starts with this sentence",
            confidence = 0f,
            slices = listOf(
                ListenReadTextSlice(0, first),
                ListenReadTextSlice(secondStart, second),
            ),
            paragraphStart = 0,
            paragraphEnd = secondStart + second.length,
        )

        assertNotNull(result)
        assertEquals(2, result!!.sentenceRanges.size)
        assertEquals(ListenReadSentenceRange(0, first.length), result.sentenceRanges.first())
        assertEquals(
            ListenReadSentenceRange(secondStart, secondStart + "The next paragraph starts with this sentence.".length),
            result.sentenceRanges.last(),
        )
    }

    @Test
    fun `uses a distinctive three word transcript`() {
        val text = "My recent Primary Class upgrade greatly improved the skill. The next test starts tomorrow."

        val result = ListenReadSentenceRefiner.refine(
            transcript = "primary class upgrade",
            confidence = 0f,
            slices = listOf(ListenReadTextSlice(0, text)),
            paragraphStart = 0,
            paragraphEnd = text.length,
        )

        assertNotNull(result)
        assertEquals("My recent Primary Class upgrade greatly improved the skill.", text.substring(result!!.startInChapter, result.endInChapter))
    }

    @Test
    fun `rejects a one word artifact for display timing`() {
        assertEquals(false, ListenReadSentenceRefiner.hasUsableTranscript("and"))
        assertEquals(true, ListenReadSentenceRefiner.hasUsableTranscript("primary class upgrade"))
    }
}
