package com.krossreg.frostbooksplayer.core.listenread

import java.text.BreakIterator
import java.util.Locale

data class ListenReadTextSlice(
    val startInChapter: Int,
    val text: String,
)

data class ListenReadRefinedRange(
    val startInChapter: Int,
    val endInChapter: Int,
    val score: Float,
    val sentenceRanges: List<ListenReadSentenceRange>,
)

data class ListenReadSentenceRange(
    val startInChapter: Int,
    val endInChapter: Int,
)

data class ListenReadSentenceText(
    val range: ListenReadSentenceRange,
    val text: String,
)

/** Narrows an accepted paragraph match to the sentence(s) spoken in one ASR turn. */
object ListenReadSentenceRefiner {
    private const val MIN_REFINEMENT_SCORE = 0.42f

    fun hasUsableTranscript(transcript: String): Boolean =
        ListenReadMatcher.normalize(transcript).split(' ').count(String::isNotBlank) >= MIN_TRANSCRIPT_TOKENS

    /**
     * Selects the sentence that should be visible at [positionMs]. A Soniqo turn can
     * contain multiple ebook sentences, so retaining the combined range for the entire
     * turn makes the highlight appear stuck. Character counts are a useful duration
     * proxy here because the SDK does not expose word timestamps.
     */
    fun sentenceAtPlaybackPosition(
        refined: ListenReadRefinedRange,
        segmentStartMs: Long,
        segmentEndMs: Long,
        positionMs: Long,
    ): Pair<Int, ListenReadSentenceRange> {
        val sentences = refined.sentenceRanges
        if (sentences.isEmpty()) {
            return 0 to ListenReadSentenceRange(refined.startInChapter, refined.endInChapter)
        }
        if (sentences.size == 1) return 0 to sentences.first()

        val durationMs = (segmentEndMs - segmentStartMs).coerceAtLeast(1L)
        val elapsedMs = (positionMs - segmentStartMs).coerceIn(0L, durationMs)
        val totalWeight = sentences.sumOf { (it.endInChapter - it.startInChapter).coerceAtLeast(1) }
        val elapsedWeight = elapsedMs.toDouble() / durationMs * totalWeight
        var cumulativeWeight = 0
        sentences.forEachIndexed { index, sentence ->
            cumulativeWeight += (sentence.endInChapter - sentence.startInChapter).coerceAtLeast(1)
            if (elapsedWeight < cumulativeWeight || index == sentences.lastIndex) return index to sentence
        }
        return sentences.lastIndex to sentences.last()
    }

    fun refine(
        transcript: String,
        confidence: Float,
        slices: List<ListenReadTextSlice>,
        paragraphStart: Int,
        paragraphEnd: Int,
    ): ListenReadRefinedRange? {
        if (!hasUsableTranscript(transcript)) return null
        val sentences = sentenceTexts(slices, paragraphStart, paragraphEnd)
        if (sentences.isEmpty()) return null

        val normalizedTranscript = ListenReadMatcher.normalize(transcript)
        var best: ListenReadRefinedRange? = null
        for (startIndex in sentences.indices) {
            for (windowSize in 1..MAX_SENTENCES_PER_TURN) {
                val window = sentences.subList(startIndex, minOf(sentences.size, startIndex + windowSize))
                if (window.size != windowSize) continue
                val joined = window.joinToString(" ") { it.text }
                val score = ListenReadMatcher.similarity(
                    normalizedTranscript,
                    ListenReadMatcher.normalize(joined),
                    confidence,
                )
                if (best == null || score > best.score) {
                    best = ListenReadRefinedRange(
                        startInChapter = window.first().range.startInChapter.coerceAtLeast(paragraphStart),
                        endInChapter = window.last().range.endInChapter.coerceAtMost(paragraphEnd),
                        score = score,
                        sentenceRanges = window.map { sentence ->
                            ListenReadSentenceRange(
                                sentence.range.startInChapter.coerceAtLeast(paragraphStart),
                                sentence.range.endInChapter.coerceAtMost(paragraphEnd),
                            )
                        }.filter { it.endInChapter > it.startInChapter },
                    )
                }
            }
        }
        return best?.takeIf { it.score >= MIN_REFINEMENT_SCORE && it.endInChapter > it.startInChapter }
    }

    fun sentenceTexts(
        slices: List<ListenReadTextSlice>,
        startInChapter: Int = Int.MIN_VALUE,
        endInChapter: Int = Int.MAX_VALUE,
    ): List<ListenReadSentenceText> = slices
        .sortedBy(ListenReadTextSlice::startInChapter)
        .flatMap(::sentences)
        .filter { sentence ->
            sentence.range.endInChapter > startInChapter && sentence.range.startInChapter < endInChapter
        }

    private fun sentences(slice: ListenReadTextSlice): List<ListenReadSentenceText> {
        val iterator = BreakIterator.getSentenceInstance(Locale.ROOT)
        iterator.setText(slice.text)
        val results = mutableListOf<ListenReadSentenceText>()
        var start = iterator.first()
        var end = iterator.next()
        while (end != BreakIterator.DONE) {
            var trimmedStart = start
            var trimmedEnd = end
            while (trimmedStart < trimmedEnd && slice.text[trimmedStart].isWhitespace()) trimmedStart++
            while (trimmedEnd > trimmedStart && slice.text[trimmedEnd - 1].isWhitespace()) trimmedEnd--
            if (trimmedEnd > trimmedStart) {
                results += ListenReadSentenceText(
                    range = ListenReadSentenceRange(
                        startInChapter = slice.startInChapter + trimmedStart,
                        endInChapter = slice.startInChapter + trimmedEnd,
                    ),
                    text = slice.text.substring(trimmedStart, trimmedEnd),
                )
            }
            start = end
            end = iterator.next()
        }
        return results
    }

    private const val MAX_SENTENCES_PER_TURN = 4
    private const val MIN_TRANSCRIPT_TOKENS = 3
}
