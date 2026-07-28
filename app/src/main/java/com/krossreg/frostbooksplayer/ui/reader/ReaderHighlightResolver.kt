package com.krossreg.frostbooksplayer.ui.reader

import kotlin.math.abs

internal data class ResolvedHighlightRange(
    val start: Int,
    val endExclusive: Int
)

/** Resolves stale sentence offsets against the actual rendered chapter text. */
internal object ReaderHighlightResolver {

    fun resolve(
        renderedText: String,
        sentenceText: String,
        predictedStart: Int,
        predictedEndExclusive: Int
    ): ResolvedHighlightRange? {
        if (sentenceText.isEmpty()) return null

        if (
            predictedStart >= 0 &&
            predictedEndExclusive - predictedStart == sentenceText.length &&
            predictedEndExclusive in predictedStart..renderedText.length &&
            renderedText.regionMatches(
                predictedStart,
                sentenceText,
                0,
                sentenceText.length
            )
        ) {
            return ResolvedHighlightRange(predictedStart, predictedEndExclusive)
        }

        nearestOccurrence(renderedText, sentenceText, predictedStart)?.let { start ->
            return ResolvedHighlightRange(start, start + sentenceText.length)
        }

        // PocketTTS trims queued strings before synthesis. If only surrounding
        // chapter whitespace differs, recover using the exact audible sentence.
        val audibleText = sentenceText.trim()
        if (audibleText.isEmpty()) return null
        val leadingWhitespace = sentenceText.indexOf(audibleText)
        val predictedAudibleStart = predictedStart + leadingWhitespace
        nearestOccurrence(renderedText, audibleText, predictedAudibleStart)?.let { start ->
            return ResolvedHighlightRange(start, start + audibleText.length)
        }

        return null
    }

    private fun nearestOccurrence(text: String, target: String, predictedStart: Int): Int? {
        var bestIndex = -1
        var bestDistance = Int.MAX_VALUE
        var searchFrom = 0
        while (searchFrom <= text.length - target.length) {
            val index = text.indexOf(target, searchFrom)
            if (index < 0) break
            val distance = abs(index - predictedStart)
            if (distance < bestDistance) {
                bestIndex = index
                bestDistance = distance
            }
            searchFrom = index + 1
        }
        return bestIndex.takeIf { it >= 0 }
    }
}
