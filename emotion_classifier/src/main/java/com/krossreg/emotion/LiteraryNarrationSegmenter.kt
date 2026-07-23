package com.krossreg.emotion

import java.text.Normalizer

object LiteraryNarrationSegmenter {
    private const val MAX_SPOKEN_CHARACTERS = 500
    private val sentenceBoundary = Regex("(?<=[.!?;:])(?:[\\p{Z}\\t]+|$)")

    fun segment(chapterIndex: Int, text: String): List<NarrationSegment> {
        if (text.isBlank()) return emptyList()
        val result = mutableListOf<NarrationSegment>()
        paragraphRanges(text).forEachIndexed { paragraphIndex, paragraph ->
            val paragraphId = "$chapterIndex:$paragraphIndex:${paragraph.first}"
            val semanticRanges = splitDialogueAndNarration(text, paragraph)
            semanticRanges.forEach { semantic ->
                val kind = if (semantic.quote != null) EmotionTargetKind.DIALOGUE else EmotionTargetKind.NARRATION
                val atomicRanges = if (kind == EmotionTargetKind.DIALOGUE) {
                    splitLongRange(text, semantic.range)
                } else {
                    splitNarration(text, semantic.range).flatMap { splitLongRange(text, it) }
                }
                atomicRanges.forEach { range ->
                    val trimmed = trimRange(text, range) ?: return@forEach
                    val original = text.substring(trimmed.first, trimmed.last + 1)
                    val spoken = normalizeSpokenText(original, kind)
                    if (spoken.isNotBlank()) {
                        result += NarrationSegment(
                            id = "$chapterIndex:${trimmed.first}:${trimmed.last + 1}",
                            chapterIndex = chapterIndex,
                            start = trimmed.first,
                            end = trimmed.last + 1,
                            originalText = original,
                            spokenText = spoken,
                            paragraphId = paragraphId,
                            kind = kind,
                        )
                    }
                }
            }
        }
        return result
    }

    fun targets(chapterIndex: Int, text: String): List<EmotionTarget> {
        val segments = segment(chapterIndex, text)
        val paragraphs = paragraphRanges(text).mapIndexed { index, range ->
            "$chapterIndex:$index:${range.first}" to range
        }.toMap()
        return segments.map { segment ->
            val paragraph = paragraphs.getValue(segment.paragraphId)
            EmotionTarget(
                id = segment.id,
                targetText = segment.spokenText,
                contextBefore = text.substring(paragraph.first, segment.start).trim(),
                contextAfter = text.substring(segment.end, paragraph.last + 1).trim(),
                kind = segment.kind,
                paragraphId = segment.paragraphId,
            )
        }
    }

    fun mergeAdjacent(
        segments: List<NarrationSegment>,
        predictions: Map<String, EmotionPrediction>,
    ): List<NarrationSegment> {
        val tagged = segments.map { segment ->
            segment.copy(predictedEmotion = predictions[segment.id]?.emotion ?: NarrationEmotion.NEUTRAL)
        }
        if (tagged.isEmpty()) return emptyList()
        val merged = mutableListOf<NarrationSegment>()
        for (segment in tagged) {
            val previous = merged.lastOrNull()
            if (previous != null &&
                previous.paragraphId == segment.paragraphId &&
                previous.kind == segment.kind &&
                previous.predictedEmotion == segment.predictedEmotion &&
                previous.originalText.length + segment.originalText.length + 1 <= MAX_SPOKEN_CHARACTERS
            ) {
                merged[merged.lastIndex] = previous.copy(
                    id = "${previous.chapterIndex}:${previous.start}:${segment.end}",
                    end = segment.end,
                    originalText = previous.originalText + " " + segment.originalText,
                    spokenText = previous.spokenText + " " + segment.spokenText,
                )
            } else {
                merged += segment
            }
        }
        return merged
    }

    private data class SemanticRange(val range: IntRange, val quote: Char?)

    private fun paragraphRanges(text: String): List<IntRange> {
        val ranges = mutableListOf<IntRange>()
        var start = 0
        for (index in text.indices) {
            if (text[index] == '\n') {
                trimRange(text, start until index)?.let(ranges::add)
                start = index + 1
            }
        }
        trimRange(text, start until text.length)?.let(ranges::add)
        return ranges
    }

    private fun splitDialogueAndNarration(text: String, paragraph: IntRange): List<SemanticRange> {
        val ranges = mutableListOf<SemanticRange>()
        var cursor = paragraph.first
        var index = paragraph.first
        while (index <= paragraph.last) {
            val opening = text[index]
            val closing = closingQuote(opening)
            if (closing == null || !isOpeningQuote(text, index, paragraph, opening)) {
                index++
                continue
            }
            val closeIndex = findClosingQuote(text, index + 1, paragraph.last, opening, closing)
            if (closeIndex < 0) {
                index++
                continue
            }
            if (cursor < index) trimRange(text, cursor until index)?.let { ranges += SemanticRange(it, null) }
            ranges += SemanticRange(index..closeIndex, opening)
            cursor = closeIndex + 1
            index = cursor
        }
        if (cursor <= paragraph.last) trimRange(text, cursor..paragraph.last)?.let { ranges += SemanticRange(it, null) }
        return ranges
    }

    private fun closingQuote(opening: Char): Char? = when (opening) {
        '“' -> '”'
        '‘' -> '’'
        '«' -> '»'
        '"' -> '"'
        '\'' -> '\''
        else -> null
    }

    private fun isOpeningQuote(text: String, index: Int, paragraph: IntRange, quote: Char): Boolean {
        val previous = text.getOrNull(index - 1)
        val next = text.getOrNull(index + 1)
        if (next == null || next.isWhitespace()) return false
        if (quote == '\'' && previous != null && previous.isLetterOrDigit()) return false
        if (quote == '"' || quote == '\'') {
            return index == paragraph.first || previous == null || previous.isWhitespace() || previous in "([{-—–:;"
        }
        return true
    }

    private fun findClosingQuote(text: String, start: Int, end: Int, opening: Char, closing: Char): Int {
        for (index in start..end) {
            if (text[index] != closing) continue
            if (opening == '\'' && text.getOrNull(index - 1)?.isLetterOrDigit() == true &&
                text.getOrNull(index + 1)?.isLetterOrDigit() == true
            ) continue
            return index
        }
        return -1
    }

    private fun splitNarration(text: String, range: IntRange): List<IntRange> {
        val local = text.substring(range.first, range.last + 1)
        val ranges = mutableListOf<IntRange>()
        var localStart = 0
        sentenceBoundary.findAll(local).forEach { boundary ->
            val endExclusive = boundary.range.first
            if (endExclusive > localStart) {
                trimRange(text, (range.first + localStart) until (range.first + endExclusive))?.let(ranges::add)
            }
            localStart = boundary.range.last + 1
        }
        if (localStart < local.length) {
            trimRange(text, (range.first + localStart)..range.last)?.let(ranges::add)
        }
        if (ranges.isEmpty()) trimRange(text, range)?.let(ranges::add)
        return ranges
    }

    private fun splitLongRange(text: String, range: IntRange): List<IntRange> {
        if (range.last - range.first + 1 <= MAX_SPOKEN_CHARACTERS) return listOf(range)
        val result = mutableListOf<IntRange>()
        var start = range.first
        while (range.last - start + 1 > MAX_SPOKEN_CHARACTERS) {
            val hardEnd = start + MAX_SPOKEN_CHARACTERS
            var split = (hardEnd downTo start + 1).firstOrNull { text[it - 1] in ".!?;:," && text[it].isWhitespace() }
                ?: (hardEnd downTo start + 1).firstOrNull { text[it].isWhitespace() }
                ?: hardEnd
            if (split <= start) split = hardEnd
            trimRange(text, start until split)?.let(result::add)
            start = split
            while (start <= range.last && text[start].isWhitespace()) start++
        }
        if (start <= range.last) trimRange(text, start..range.last)?.let(result::add)
        return result
    }

    private fun trimRange(text: String, range: IntRange): IntRange? {
        var start = range.first.coerceAtLeast(0)
        var end = range.last.coerceAtMost(text.lastIndex)
        while (start <= end && text[start].isWhitespace()) start++
        while (end >= start && text[end].isWhitespace()) end--
        return if (start <= end) start..end else null
    }

    private fun normalizeSpokenText(text: String, kind: EmotionTargetKind): String {
        var normalized = Normalizer.normalize(text, Normalizer.Form.NFKC)
            .replace('“', '"').replace('”', '"')
            .replace('‘', '\'').replace('’', '\'')
            .replace('«', '"').replace('»', '"')
        if (kind == EmotionTargetKind.DIALOGUE && normalized.length >= 2) {
            val first = normalized.first()
            val last = normalized.last()
            if ((first == '"' && last == '"') || (first == '\'' && last == '\'')) {
                normalized = normalized.substring(1, normalized.lastIndex)
            }
        }
        return normalized.trim().replace(Regex("\\s+"), " ")
    }
}
