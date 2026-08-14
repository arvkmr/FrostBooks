package com.krossreg.frostbooksplayer.core.listenread

import java.text.Normalizer
import kotlin.math.max

data class EbookParagraph(
    val sequenceIndex: Int,
    val chapterIndex: Int,
    val start: Int,
    val endExclusive: Int,
    val text: String,
)

data class ParagraphMatch(
    val paragraph: EbookParagraph,
    val startParagraph: EbookParagraph = paragraph,
    val endParagraph: EbookParagraph = paragraph,
    val score: Float,
)

data class ListenReadMatchDecision(
    val match: ParagraphMatch?,
    val bestCandidate: ParagraphMatch?,
    val runnerUp: ParagraphMatch?,
    val scope: String,
    val reason: String,
) {
    val margin: Float
        get() = (bestCandidate?.score ?: 0f) - (runnerUp?.score ?: 0f)
}

object ListenReadParagraphs {
    /** Returns non-blank, chapter-local paragraph ranges from the exact rendered string. */
    fun fromFormattedChapter(
        formattedText: String,
        chapterIndex: Int,
        firstSequenceIndex: Int,
    ): List<EbookParagraph> {
        val results = mutableListOf<EbookParagraph>()
        val block = Regex("[^\\r\\n]+")
        block.findAll(formattedText).forEach { match ->
            val text = match.value.trim()
            if (text.isBlank()) return@forEach
            val leading = match.value.indexOf(text)
            val start = match.range.first + leading
            results += EbookParagraph(
                sequenceIndex = firstSequenceIndex + results.size,
                chapterIndex = chapterIndex,
                start = start,
                endExclusive = start + text.length,
                text = text,
            )
        }
        return results
    }
}

/** Fuzzy, continuity-aware ASR-to-ebook paragraph matcher. */
object ListenReadMatcher {
    private const val ACCEPT_SCORE = 0.58f
    private const val CONTINUITY_SCORE = 0.50f
    private const val GLOBAL_RELOCATION_SCORE = 0.72f
    private const val MIN_MARGIN = 0.06f

    fun match(
        transcript: String,
        asrConfidence: Float,
        paragraphs: List<EbookParagraph>,
        previousSequenceIndex: Int? = null,
    ): ParagraphMatch? = evaluate(
        transcript,
        asrConfidence,
        paragraphs,
        previousSequenceIndex,
    ).match

    fun evaluate(
        transcript: String,
        asrConfidence: Float,
        paragraphs: List<EbookParagraph>,
        previousSequenceIndex: Int? = null,
    ): ListenReadMatchDecision {
        if (paragraphs.isEmpty()) {
            return ListenReadMatchDecision(null, null, null, "none", "ebook has no paragraphs")
        }
        val tokenCount = normalize(transcript).split(' ').count(String::isNotBlank)
        if (tokenCount < 5) {
            return ListenReadMatchDecision(null, null, null, "none", "transcript has only $tokenCount tokens")
        }

        val localCandidates = previousSequenceIndex?.let { previous ->
            paragraphs.filter { it.sequenceIndex in (previous - 1)..(previous + 12) }
        }.orEmpty()

        val localRanked = rank(transcript, asrConfidence, localCandidates)
        val localBest = accepted(localRanked, continuity = previousSequenceIndex != null)
        if (localBest != null) {
            return ListenReadMatchDecision(
                localBest,
                localRanked.firstOrNull(),
                localRanked.getOrNull(1),
                "continuity",
                "accepted local candidate",
            )
        }

        val globalRanked = rank(transcript, asrConfidence, paragraphs)
        val globalBest = globalRanked.firstOrNull()
            ?: return ListenReadMatchDecision(null, null, null, "global", "no candidates")
        val margin = globalBest.score - (globalRanked.getOrNull(1)?.score ?: 0f)
        val required = if (previousSequenceIndex == null) ACCEPT_SCORE else GLOBAL_RELOCATION_SCORE
        val match = globalBest.takeIf { it.score >= required && margin >= MIN_MARGIN }
        val reason = when {
            globalBest.score < required -> "best score ${format(globalBest.score)} below ${format(required)}"
            margin < MIN_MARGIN -> "candidate margin ${format(margin)} below ${format(MIN_MARGIN)}"
            else -> "accepted global candidate"
        }
        return ListenReadMatchDecision(
            match,
            globalBest,
            globalRanked.getOrNull(1),
            "global",
            reason,
        )
    }

    private fun format(value: Float): String = "%.2f".format(value)

    private fun accepted(ranked: List<ParagraphMatch>, continuity: Boolean): ParagraphMatch? {
        val best = ranked.firstOrNull() ?: return null
        val margin = best.score - (ranked.getOrNull(1)?.score ?: 0f)
        if (best.score >= ACCEPT_SCORE && margin >= MIN_MARGIN) return best
        return best.takeIf { continuity && it.score >= CONTINUITY_SCORE && margin >= MIN_MARGIN }
    }

    private fun rank(
        transcript: String,
        asrConfidence: Float,
        paragraphs: List<EbookParagraph>,
    ): List<ParagraphMatch> {
        if (paragraphs.isEmpty()) return emptyList()
        val query = normalize(transcript)
        val candidates = mutableListOf<ParagraphMatch>()
        for (startIndex in paragraphs.indices) {
            for (windowSize in 1..3) {
                val window = paragraphs.subList(startIndex, minOf(startIndex + windowSize, paragraphs.size))
                if (window.zipWithNext().any { (a, b) -> b.sequenceIndex != a.sequenceIndex + 1 }) break
                if (window.any { it.chapterIndex != window.first().chapterIndex }) break
                val joined = window.joinToString(" ") { it.text }
                val score = similarity(query, normalize(joined), asrConfidence)
                val representative = window.maxByOrNull {
                    tokenContainment(query.split(' '), normalize(it.text).split(' '))
                } ?: continue
                candidates += ParagraphMatch(representative, window.first(), window.last(), score)
            }
        }
        return candidates
            .groupBy { it.paragraph.sequenceIndex }
            .mapNotNull { (_, matches) -> matches.maxByOrNull(ParagraphMatch::score) }
            .sortedByDescending(ParagraphMatch::score)
    }

    internal fun similarity(normalizedLeft: String, normalizedRight: String, asrConfidence: Float): Float {
        val leftTokens = normalizedLeft.split(' ').filter(String::isNotBlank)
        val rightTokens = normalizedRight.split(' ').filter(String::isNotBlank)
        if (leftTokens.isEmpty() || rightTokens.size < 4) return 0f
        // The ASR segment is normally a short excerpt from a longer paragraph, so
        // coverage is measured against the transcript rather than paragraph length.
        val lcs = lcsLength(leftTokens, rightTokens).toFloat() / leftTokens.size
        val trigrams = containment(characterNgrams(normalizedLeft, 3), characterNgrams(normalizedRight, 3))
        val containment = tokenContainment(leftTokens, rightTokens)
        val extraCandidateRatio =
            (rightTokens.size - leftTokens.size).coerceAtLeast(0).toFloat() / rightTokens.size
        return (0.45f * lcs + 0.25f * trigrams + 0.20f * containment +
            0.10f * asrConfidence.coerceIn(0f, 1f) - 0.15f * extraCandidateRatio)
            .coerceIn(0f, 1f)
    }

    internal fun normalize(value: String): String = Normalizer
        .normalize(value, Normalizer.Form.NFKD)
        .replace(Regex("\\p{M}+"), "")
        .lowercase()
        .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
        .trim()
        .replace(Regex("\\s+"), " ")

    private fun lcsLength(left: List<String>, right: List<String>): Int {
        val previous = IntArray(right.size + 1)
        val current = IntArray(right.size + 1)
        for (l in left) {
            for (j in right.indices) {
                current[j + 1] = if (l == right[j]) previous[j] + 1
                else max(previous[j + 1], current[j])
            }
            current.copyInto(previous)
            current.fill(0)
        }
        return previous.last()
    }

    private fun characterNgrams(value: String, size: Int): Set<String> {
        val compact = value.replace(" ", "")
        if (compact.length <= size) return setOf(compact)
        return (0..compact.length - size).mapTo(linkedSetOf()) { compact.substring(it, it + size) }
    }

    private fun <T> containment(left: Set<T>, right: Set<T>): Float {
        if (left.isEmpty() || right.isEmpty()) return 0f
        return left.intersect(right).size.toFloat() / left.size
    }

    private fun tokenContainment(left: List<String>, right: List<String>): Float {
        if (left.isEmpty() || right.isEmpty()) return 0f
        val shared = left.toSet().intersect(right.toSet()).size
        return shared.toFloat() / left.toSet().size.coerceAtLeast(1)
    }
}
