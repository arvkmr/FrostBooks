package com.krossreg.frostbooksplayer.core.listenread

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ListenReadSentenceTimelineTest {
    @Test
    fun `fills sentences between transcript anchors in reading order`() {
        val text = "The first sentence is spoken. This middle sentence was missed. The final sentence is recognized."
        val slices = listOf(ListenReadTextSlice(0, text))
        val firstEnd = text.indexOf('.') + 1
        val finalStart = text.lastIndexOf("The final")
        val alignments = listOf(
            alignment(0L, 10_000L, 0, firstEnd, "the first sentence is spoken"),
            alignment(20_000L, 30_000L, finalStart, text.length, "the final sentence is recognized"),
        )

        val timeline = ListenReadSentenceTimeline.build(alignments, slices, ebookChapterIndex = 4)

        assertEquals(3, timeline.size)
        assertEquals("The first sentence is spoken.", text.substring(timeline[0].startInChapter, timeline[0].endInChapter))
        assertEquals("This middle sentence was missed.", text.substring(timeline[1].startInChapter, timeline[1].endInChapter))
        assertEquals("The final sentence is recognized.", text.substring(timeline[2].startInChapter, timeline[2].endInChapter))
        assertTrue(timeline[1].audioStartMs in 1 until 20_000L)
        assertEquals(timeline[1], ListenReadSentenceTimeline.findAt(timeline, timeline[1].audioStartMs))
    }

    @Test
    fun `moves a partial clause anchor before its audio chunk boundary`() {
        val text = "It has been several days, and judging by their behavior, something is wrong."
        val timeline = ListenReadSentenceTimeline.build(
            alignments = listOf(
                alignment(10_000L, 22_000L, 0, text.length, "judging by their behavior something is wrong"),
            ),
            slices = listOf(ListenReadTextSlice(0, text)),
            ebookChapterIndex = 4,
        )

        assertEquals(1, timeline.size)
        assertTrue(timeline.single().audioStartMs < 10_000L)
        assertTrue(timeline.single().isTranscriptAnchor)
    }

    @Test
    fun `ignores a noisy backwards sentence anchor`() {
        val text = "The first sentence is here. The second sentence is here. The third sentence is here."
        val sentences = ListenReadSentenceRefiner.sentenceTexts(listOf(ListenReadTextSlice(0, text)))
        val timeline = ListenReadSentenceTimeline.build(
            alignments = listOf(
                alignment(0L, 10_000L, sentences[1].range.startInChapter, sentences[1].range.endInChapter, "the second sentence is here"),
                alignment(10_000L, 20_000L, sentences[0].range.startInChapter, sentences[0].range.endInChapter, "the first sentence is here"),
                alignment(20_000L, 30_000L, sentences[2].range.startInChapter, sentences[2].range.endInChapter, "the third sentence is here"),
            ),
            slices = listOf(ListenReadTextSlice(0, text)),
            ebookChapterIndex = 4,
        )

        assertEquals(listOf(sentences[1].range.startInChapter, sentences[2].range.startInChapter), timeline.map { it.startInChapter })
    }

    @Test
    fun `forward display advances through every sentence after a delayed callback`() {
        val timeline = (0..3).map { index ->
            ListenReadTimedSentence(
                startInChapter = index * 10,
                endInChapter = index * 10 + 9,
                audioStartMs = index * 1_000L,
                isTranscriptAnchor = true,
                refinementScore = 0.8f,
            )
        }

        val next = ListenReadSentenceTimeline.nextForDisplay(
            timeline,
            positionMs = 3_500L,
            currentSentenceStart = 0,
        )
        val following = ListenReadSentenceTimeline.nextForDisplay(
            timeline,
            positionMs = 3_500L,
            currentSentenceStart = next!!.startInChapter,
        )

        assertEquals(10, next.startInChapter)
        assertEquals(20, following!!.startInChapter)
    }

    @Test
    fun `new cursor relocates directly after a seek`() {
        val timeline = (0..3).map { index ->
            ListenReadTimedSentence(index * 10, index * 10 + 9, index * 1_000L, true, 0.8f)
        }

        assertEquals(
            30,
            ListenReadSentenceTimeline.nextForDisplay(timeline, 3_500L, currentSentenceStart = null)
                ?.startInChapter,
        )
    }

    private fun alignment(
        audioStartMs: Long,
        audioEndMs: Long,
        paragraphStart: Int,
        paragraphEnd: Int,
        transcript: String,
    ) = ListenReadAlignment(
        audioBookId = 1L,
        audioChapterIndex = 2,
        segmentStartMs = audioStartMs,
        segmentEndMs = audioEndMs,
        ebookRowId = 3,
        ebookChapterIndex = 4,
        paragraphStart = paragraphStart,
        paragraphEnd = paragraphEnd,
        score = 0.8f,
        transcript = transcript,
    )
}
