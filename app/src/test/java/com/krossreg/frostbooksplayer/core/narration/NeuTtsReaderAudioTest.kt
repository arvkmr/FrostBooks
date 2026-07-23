package com.krossreg.frostbooksplayer.core.narration

import com.neuphonic.neutts.NeuTtsEmotion
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NeuTtsReaderAudioTest {
    @Test
    fun terminalPeriodAndCommaAreRemovedWithoutTouchingInternalPunctuation() {
        assertEquals("Wait, please", NeuTtsReaderText.withoutTerminalStop("Wait, please."))
        assertEquals("One, two", NeuTtsReaderText.withoutTerminalStop("One, two,,  "))
        assertEquals("What happened?", NeuTtsReaderText.withoutTerminalStop("What happened?"))
        assertEquals("No!", NeuTtsReaderText.withoutTerminalStop("No!"))
    }

    @Test
    fun finalCodecWindowKeepsSpeechAndFortyMillisecondTail() {
        val pcm = ByteArray(4_000)
        putSample(pcm, 100, 2_000)

        val trimmed = NeuTtsPcmBoundary.trimTrailingSilence(pcm)

        assertEquals((101 + 960) * 2, trimmed.size)
        assertTrue(trimmed.size < pcm.size)
    }

    @Test
    fun audibleWindowEndIsNotChanged() {
        val pcm = ByteArray(4_000)
        putSample(pcm, 1_999, 2_000)

        assertArrayEquals(pcm, NeuTtsPcmBoundary.trimTrailingSilence(pcm))
    }

    @Test
    fun uninterruptedShortNarrationIsBatchedToAtLeastTwentyFourWords() {
        val source = List(4) { index -> segment(index, words = 6) }

        val batched = ReaderNarrationBatcher.batch(source, batchAll = true)

        assertEquals(1, batched.size)
        assertEquals(24, batched.single().text.split(Regex("\\s+")).size)
        assertEquals(source.map { it.id }, batched.single().cues.map { it.id })
    }

    @Test
    fun dialogueIsAHardBatchBoundary() {
        val source = listOf(
            segment(0, words = 10),
            segment(1, words = 5, dialogue = true),
            segment(2, words = 10),
        )

        val batched = ReaderNarrationBatcher.batch(source)

        assertEquals(3, batched.size)
        assertTrue(batched[1].isDialogue)
        assertEquals("segment-0", batched[0].cues.single().id)
        assertEquals("segment-2", batched[2].cues.single().id)
    }

    @Test
    fun shortTailJoinsPreviousNarrationBatch() {
        val batched = ReaderNarrationBatcher.batch(
            listOf(segment(0, words = 24), segment(1, words = 5)),
            batchAll = true,
        )

        assertEquals(1, batched.size)
        assertEquals(29, batched.single().text.split(Regex("\\s+")).size)
    }

    @Test
    fun sixWordSentencesStaySeparateWhenEmotionTaggingIsEnabled() {
        val batched = ReaderNarrationBatcher.batch(
            listOf(segment(0, words = 6), segment(1, words = 10)),
        )

        assertEquals(2, batched.size)
    }

    @Test
    fun sentenceBelowSixWordsStartsBatchWhenEmotionTaggingIsEnabled() {
        val batched = ReaderNarrationBatcher.batch(
            listOf(segment(0, words = 5), segment(1, words = 10), segment(2, words = 9)),
        )

        assertEquals(1, batched.size)
        assertEquals(24, batched.single().text.split(Regex("\\s+")).size)
    }

    @Test
    fun emotionDisabledBatchesAcrossDialogueBoundaries() {
        val batched = ReaderNarrationBatcher.batch(
            listOf(
                segment(0, words = 8),
                segment(1, words = 8, dialogue = true),
                segment(2, words = 8),
            ),
            batchAll = true,
        )

        assertEquals(1, batched.size)
        assertEquals(24, batched.single().text.split(Regex("\\s+")).size)
        assertEquals(listOf("segment-0", "segment-1", "segment-2"), batched.single().cues.map { it.id })
    }

    @Test
    fun emotionDisabledDoesNotCombineAlreadySubstantialSentencesPastPreferredMaximum() {
        val batched = ReaderNarrationBatcher.batch(
            listOf(segment(0, words = 20), segment(1, words = 20)),
            batchAll = true,
        )

        assertEquals(2, batched.size)
        assertEquals(listOf(20, 20), batched.map { it.text.split(Regex("\\s+")).size })
    }

    @Test
    fun paragraphBoundarySplitsBatchesAndGetsLongerPause() {
        val batched = ReaderNarrationBatcher.batch(
            listOf(
                segment(0, words = 12, paragraphId = "p1"),
                segment(1, words = 12, paragraphId = "p1"),
                segment(2, words = 12, paragraphId = "p2"),
                segment(3, words = 12, paragraphId = "p2"),
            ),
            batchAll = true,
        )

        assertEquals(2, batched.size)
        assertEquals(
            listOf(ReaderNarrationBatcher.PARAGRAPH_PAUSE_MS, ReaderNarrationBatcher.PARAGRAPH_PAUSE_MS),
            batched.map { it.pauseAfterMs },
        )
    }

    @Test
    fun separateRequestsWithinParagraphGetSentencePause() {
        val batched = ReaderNarrationBatcher.batch(
            listOf(
                segment(0, words = 10, paragraphId = "p1"),
                segment(1, words = 10, paragraphId = "p1"),
            ),
        )

        assertEquals(ReaderNarrationBatcher.SENTENCE_PAUSE_MS, batched.first().pauseAfterMs)
        assertEquals(ReaderNarrationBatcher.PARAGRAPH_PAUSE_MS, batched.last().pauseAfterMs)
    }

    private fun putSample(bytes: ByteArray, sample: Int, value: Short) {
        val index = sample * 2
        bytes[index] = (value.toInt() and 0xff).toByte()
        bytes[index + 1] = (value.toInt() shr 8).toByte()
    }

    private fun segment(
        index: Int,
        words: Int,
        dialogue: Boolean = false,
        paragraphId: String = "paragraph",
    ): ReaderNarrationSegment {
        val text = List(words) { "word${index}_$it" }.joinToString(" ")
        return ReaderNarrationSegment(
            id = "segment-$index",
            chapterIndex = 2,
            start = index * 100,
            end = index * 100 + text.length,
            text = text,
            emotion = NeuTtsEmotion.NEUTRAL,
            isDialogue = dialogue,
            paragraphId = paragraphId,
        )
    }
}
