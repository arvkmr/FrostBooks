package com.krossreg.frostbooksplayer.core.tts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class QwenNarrationChunkerTest {
    @Test
    fun groupsShortSentencesForTheQwenWindowWithoutChangingTheirIdentity() {
        val source = (1..12).map { index ->
            sentence(index, "Sentence $index contains several useful spoken words.")
        }
        val chunker = QwenNarrationChunker(source)
        val first = checkNotNull(chunker.nextChunk())

        assertTrue(first.sentences.size > 1)
        assertTrue(
            first.estimatedSeconds in
                QwenNarrationChunker.MIN_SECONDS..QwenNarrationChunker.MAX_SECONDS,
        )
        assertEquals(source.take(first.sentences.size), first.sentences)
        assertTrue(first.text.contains(source.first().processed))
    }

    @Test
    fun observedAudioDurationAdaptsTheNextChunkEstimate() {
        val source = (1..20).map { index ->
            sentence(index, "This narration sentence has a repeatable number of characters.")
        }
        val chunker = QwenNarrationChunker(source, initialSecondsPerCharacter = 0.08)
        val first = checkNotNull(chunker.nextChunk())
        val before = chunker.secondsPerCharacter

        // Report slower speech than the initial estimate.
        val samples = (first.characterUnits * 0.14 * 24_000).toLong()
        chunker.observe(first, samples, 24_000)

        assertTrue(chunker.secondsPerCharacter > before)
    }

    @Test
    fun cappedAudioDoesNotTeachTheEstimatorAnArtificiallyFastRate() {
        val source = (1..8).map { index ->
            sentence(index, "This sentence is long enough to update the duration estimate.")
        }
        val chunker = QwenNarrationChunker(source, initialSecondsPerCharacter = 0.1)
        val chunk = checkNotNull(chunker.nextChunk())
        val before = chunker.secondsPerCharacter

        chunker.observe(
            chunk,
            audioSamples = 8L * 24_000L,
            sampleRate = 24_000,
            completedNaturally = false,
        )

        assertEquals(before, chunker.secondsPerCharacter, 0.0)
    }

    @Test
    fun sentenceBoundaryHeuristicNeverExceedsTheHardChunkLimit() {
        val sentenceText = "x".repeat(85)
        val chunker = QwenNarrationChunker(
            (1..4).map { sentence(it, sentenceText) },
            initialSecondsPerCharacter = 0.1,
        )

        val chunks = generateSequence { chunker.nextChunk() }.toList()

        assertTrue(chunks.all {
            it.estimatedSeconds <= QwenNarrationChunker.chunkLimitSeconds(256)
        })
    }

    @Test
    fun largerTalkerCacheUsesALongerBoundedChunkWithoutConfusingMtpCache() {
        val chunker = QwenNarrationChunker(
            (1..30).map { sentence(it, "The larger Talker cache keeps this sentence ordered.") },
            talkerCacheSlots = 512,
        )
        val chunk = checkNotNull(chunker.nextChunk())

        assertTrue(QwenNarrationChunker.chunkLimitSeconds(512) >
            QwenNarrationChunker.chunkLimitSeconds(256))
        assertTrue(chunk.estimatedSeconds <= QwenNarrationChunker.chunkLimitSeconds(512))
        assertTrue(chunk.maxAudioFrames <=
            QwenNarrationChunker.maxGenerationFrames(512))
        assertTrue(chunk.sentences.zipWithNext().all { (a, b) ->
            a.original != b.original || !a.emitMarker
        })
    }

    @Test
    fun oversizedSentenceIsSplitAtWordsAndOnlyStartsOneReaderMarker() {
        val sentence = QwenNarrationChunker.Sentence(
            original = "reader sentence",
            processed = (1..500).joinToString(" ") { "word$it" },
        )
        val chunker = QwenNarrationChunker(listOf(sentence), talkerCacheSlots = 256)
        val chunks = generateSequence { chunker.nextChunk() }.toList()

        assertTrue(chunks.size > 1)
        assertEquals(1, chunks.sumOf { chunk -> chunk.sentences.count { it.emitMarker } })
        assertTrue(chunks.all {
            it.estimatedSeconds <= QwenNarrationChunker.chunkLimitSeconds(256)
        })
    }

    @Test
    fun sentenceMarkersRemainOrderedForReaderHighlighting() {
        val chunk = QwenNarrationChunker.Chunk(
            sentences = listOf(sentence(1, "One."), sentence(2, "Sentence two.")),
            estimatedSentenceSeconds = listOf(1.25, 2.0),
            secondsPerCharacter = 0.1,
        )
        assertEquals(listOf(0L, 30_000L), chunk.sentenceStartFrames(24_000).toList())
    }

    private fun sentence(index: Int, text: String) = QwenNarrationChunker.Sentence(
        original = "original-$index",
        processed = text,
    )
}
