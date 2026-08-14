package com.krossreg.frostbooksplayer.core.listenread

import kotlin.math.roundToLong

data class ListenReadTimedSentence(
    val startInChapter: Int,
    val endInChapter: Int,
    val audioStartMs: Long,
    val isTranscriptAnchor: Boolean,
    val refinementScore: Float?,
)

/**
 * Turns sparse ASR paragraph alignments into a monotonic sentence timeline.
 * Transcript matches remain anchors; ebook sentences between anchors are assigned
 * character-weighted times so normal playback never jumps over readable text.
 */
object ListenReadSentenceTimeline {
    private const val ESTIMATED_MS_PER_PREFIX_WORD = 285L
    private const val MAX_PREFIX_LEAD_MS = 5_000L
    private const val MAX_INTERPOLATED_SENTENCES = 12

    fun build(
        alignments: List<ListenReadAlignment>,
        slices: List<ListenReadTextSlice>,
        ebookChapterIndex: Int,
    ): List<ListenReadTimedSentence> {
        val chapterAlignments = alignments
            .filter { it.ebookChapterIndex == ebookChapterIndex }
            .sortedBy(ListenReadAlignment::segmentStartMs)
        if (chapterAlignments.isEmpty()) return emptyList()
        val sentences = ListenReadSentenceRefiner.sentenceTexts(slices)
        if (sentences.isEmpty()) return emptyList()

        val rawAnchors = buildList {
            chapterAlignments.forEach { alignment ->
                val refined = ListenReadSentenceRefiner.refine(
                    alignment.transcript,
                    alignment.confidence,
                    slices,
                    alignment.paragraphStart,
                    alignment.paragraphEnd,
                ) ?: return@forEach
                val sentenceIndexes = refined.sentenceRanges.mapNotNull { range ->
                    sentenceIndex(sentences, range)
                }.distinct()
                if (sentenceIndexes.isEmpty()) return@forEach

                val weights = sentenceIndexes.map { sentences[it].text.readingWeight() }
                val totalWeight = weights.sum().coerceAtLeast(1)
                val segmentDuration = (alignment.segmentEndMs - alignment.segmentStartMs).coerceAtLeast(1L)
                val firstSentence = sentences[sentenceIndexes.first()]
                val prefixLeadMs = estimatePrefixLeadMs(alignment.transcript, firstSentence.text)
                val groupStartMs = (alignment.segmentStartMs - prefixLeadMs).coerceAtLeast(0L)
                var elapsedWeight = 0
                sentenceIndexes.forEachIndexed { position, sentenceIndex ->
                    val startMs = groupStartMs +
                        (segmentDuration * elapsedWeight.toDouble() / totalWeight).roundToLong()
                    add(Anchor(sentenceIndex, startMs, refined.score))
                    elapsedWeight += weights[position]
                }
            }
        }
        if (rawAnchors.isEmpty()) return emptyList()

        // Reject noisy backwards moves and repeated anchors. The earliest reliable
        // time for a sentence wins, keeping progression strictly forward.
        val anchors = mutableListOf<Anchor>()
        rawAnchors.sortedBy(Anchor::audioStartMs).forEach { anchor ->
            val previous = anchors.lastOrNull()
            when {
                previous == null -> anchors += anchor
                anchor.sentenceIndex > previous.sentenceIndex -> anchors += anchor.copy(
                    audioStartMs = maxOf(anchor.audioStartMs, previous.audioStartMs + 1L),
                )
                anchor.sentenceIndex == previous.sentenceIndex -> Unit
            }
        }
        if (anchors.isEmpty()) return emptyList()

        val result = linkedMapOf<Int, ListenReadTimedSentence>()
        val earliestParagraphStart = chapterAlignments
            .filter { it.segmentStartMs <= anchors.first().audioStartMs }
            .minOfOrNull(ListenReadAlignment::paragraphStart)
            ?: sentences[anchors.first().sentenceIndex].range.startInChapter
        val firstInventoryIndex = sentences.indexOfFirst {
            it.range.endInChapter > earliestParagraphStart
        }.takeIf { it >= 0 } ?: anchors.first().sentenceIndex
        val firstAnchor = anchors.first()
        val boundedFirstIndex = maxOf(firstInventoryIndex, firstAnchor.sentenceIndex - MAX_INTERPOLATED_SENTENCES)
        val firstAudioMs = chapterAlignments.minOf(ListenReadAlignment::segmentStartMs)

        if (boundedFirstIndex == firstAnchor.sentenceIndex) {
            put(result, sentences, firstAnchor, minOf(firstAudioMs, firstAnchor.audioStartMs), true)
        } else {
            interpolate(
                result,
                sentences,
                boundedFirstIndex,
                firstAnchor.sentenceIndex,
                firstAudioMs,
                firstAnchor.audioStartMs,
                firstAnchor,
            )
        }

        anchors.zipWithNext().forEach { (left, right) ->
            val gap = right.sentenceIndex - left.sentenceIndex
            if (gap <= 0) return@forEach
            if (gap > MAX_INTERPOLATED_SENTENCES) {
                put(result, sentences, right, right.audioStartMs, true)
            } else {
                interpolate(
                    result,
                    sentences,
                    left.sentenceIndex,
                    right.sentenceIndex,
                    left.audioStartMs,
                    right.audioStartMs,
                    right,
                )
            }
        }

        // Preserve any final anchors that shared no zip pair.
        anchors.forEach { anchor ->
            if (anchor.sentenceIndex !in result) put(result, sentences, anchor, anchor.audioStartMs, true)
        }
        return result.values.sortedBy(ListenReadTimedSentence::audioStartMs)
    }

    fun findAt(timeline: List<ListenReadTimedSentence>, positionMs: Long): ListenReadTimedSentence? {
        var low = 0
        var high = timeline.lastIndex
        var newest: ListenReadTimedSentence? = null
        while (low <= high) {
            val middle = (low + high) ushr 1
            val candidate = timeline[middle]
            if (candidate.audioStartMs <= positionMs) {
                newest = candidate
                low = middle + 1
            } else {
                high = middle - 1
            }
        }
        return newest ?: timeline.firstOrNull()
    }

    /**
     * A delayed player callback may cross several short sentences. Advance one
     * sentence at a time during normal forward playback so each is displayed at
     * least once. A missing cursor (open/seek/chapter change) relocates directly.
     */
    fun nextForDisplay(
        timeline: List<ListenReadTimedSentence>,
        positionMs: Long,
        currentSentenceStart: Int?,
    ): ListenReadTimedSentence? {
        val desired = findAt(timeline, positionMs) ?: return null
        val desiredIndex = timeline.indexOf(desired)
        val currentIndex = currentSentenceStart?.let { start ->
            timeline.indexOfFirst { it.startInChapter == start }.takeIf { it >= 0 }
        } ?: return desired
        return when {
            desiredIndex > currentIndex + 1 -> timeline[currentIndex + 1]
            else -> desired
        }
    }

    private fun interpolate(
        result: MutableMap<Int, ListenReadTimedSentence>,
        sentences: List<ListenReadSentenceText>,
        fromIndex: Int,
        toIndex: Int,
        fromMs: Long,
        toMs: Long,
        destinationAnchor: Anchor,
    ) {
        if (fromIndex !in sentences.indices || toIndex !in sentences.indices || toIndex < fromIndex) return
        val durationMs = (toMs - fromMs).coerceAtLeast(1L)
        val weights = (fromIndex until toIndex).map { sentences[it].text.readingWeight() }
        val totalWeight = weights.sum().coerceAtLeast(1)
        var elapsedWeight = 0
        for (index in fromIndex..toIndex) {
            val startMs = if (index == toIndex) {
                toMs
            } else {
                fromMs + (durationMs * elapsedWeight.toDouble() / totalWeight).roundToLong()
            }
            val anchor = if (index == toIndex) destinationAnchor else Anchor(index, startMs, null)
            if (index == toIndex || index !in result) {
                put(result, sentences, anchor, startMs, index == toIndex)
            }
            if (index < toIndex) elapsedWeight += weights[index - fromIndex]
        }
    }

    private fun put(
        result: MutableMap<Int, ListenReadTimedSentence>,
        sentences: List<ListenReadSentenceText>,
        anchor: Anchor,
        audioStartMs: Long,
        transcriptAnchor: Boolean,
    ) {
        val sentence = sentences.getOrNull(anchor.sentenceIndex) ?: return
        result[anchor.sentenceIndex] = ListenReadTimedSentence(
            sentence.range.startInChapter,
            sentence.range.endInChapter,
            audioStartMs.coerceAtLeast(0L),
            transcriptAnchor,
            anchor.score,
        )
    }

    private fun sentenceIndex(
        sentences: List<ListenReadSentenceText>,
        range: ListenReadSentenceRange,
    ): Int? {
        val exact = sentences.indexOfFirst { it.range == range }
        if (exact >= 0) return exact
        return sentences.indices.maxByOrNull { index ->
            val sentence = sentences[index].range
            (minOf(sentence.endInChapter, range.endInChapter) -
                maxOf(sentence.startInChapter, range.startInChapter)).coerceAtLeast(0)
        }?.takeIf { index ->
            val sentence = sentences[index].range
            sentence.endInChapter > range.startInChapter && sentence.startInChapter < range.endInChapter
        }
    }

    private fun estimatePrefixLeadMs(transcript: String, sentence: String): Long {
        val transcriptTokens = ListenReadMatcher.normalize(transcript).split(' ').filter(String::isNotBlank)
        val sentenceTokens = ListenReadMatcher.normalize(sentence).split(' ').filter(String::isNotBlank)
        if (transcriptTokens.isEmpty() || sentenceTokens.isEmpty()) return 0L
        val alignedSentenceIndexes = orderedMatchIndexes(transcriptTokens, sentenceTokens)
        if (alignedSentenceIndexes.size < 2) return 0L
        val firstShared = alignedSentenceIndexes.first()
        if (firstShared <= 1) return 0L
        return (firstShared * ESTIMATED_MS_PER_PREFIX_WORD).coerceAtMost(MAX_PREFIX_LEAD_MS)
    }

    private fun orderedMatchIndexes(left: List<String>, right: List<String>): List<Int> {
        val lengths = Array(left.size + 1) { IntArray(right.size + 1) }
        for (leftIndex in left.indices) {
            for (rightIndex in right.indices) {
                lengths[leftIndex + 1][rightIndex + 1] = if (left[leftIndex] == right[rightIndex]) {
                    lengths[leftIndex][rightIndex] + 1
                } else {
                    maxOf(lengths[leftIndex][rightIndex + 1], lengths[leftIndex + 1][rightIndex])
                }
            }
        }
        val reversed = mutableListOf<Int>()
        var leftIndex = left.size
        var rightIndex = right.size
        while (leftIndex > 0 && rightIndex > 0) {
            when {
                left[leftIndex - 1] == right[rightIndex - 1] -> {
                    reversed += rightIndex - 1
                    leftIndex--
                    rightIndex--
                }
                lengths[leftIndex - 1][rightIndex] >= lengths[leftIndex][rightIndex - 1] -> leftIndex--
                else -> rightIndex--
            }
        }
        return reversed.asReversed()
    }

    private fun String.readingWeight(): Int =
        ListenReadMatcher.normalize(this).length.coerceAtLeast(1)

    private data class Anchor(
        val sentenceIndex: Int,
        val audioStartMs: Long,
        val score: Float?,
    )
}
