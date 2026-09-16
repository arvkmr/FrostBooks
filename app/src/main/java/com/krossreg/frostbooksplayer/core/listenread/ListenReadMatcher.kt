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

/**
 * Per-run precomputed lookup for [ListenReadMatcher]. A global ranking pass
 * re-normalized every paragraph of the whole book for every ASR turn — measured
 * at ~16 s per pass on a ~6,000-paragraph book — which left the worker unable
 * to keep up with playback. Normalized text, tokens, and character trigrams are
 * computed once here instead.
 */
class ListenReadPreparedParagraphs(val paragraphs: List<EbookParagraph>) {

    internal class PreparedEntry(
        val paragraph: EbookParagraph,
        val tokens: List<String>,
        val tokenSet: Set<String>,
        val compactPrefix: String,
        val compactSuffix: String,
        val ngrams: LongArray,
    )

    internal val entries: List<PreparedEntry> = paragraphs.map { paragraph ->
        val normalized = ListenReadMatcher.normalize(paragraph.text)
        val tokens = normalized.split(' ').filter(String::isNotBlank)
        val compact = normalized.replace(" ", "")
        PreparedEntry(
            paragraph = paragraph,
            tokens = tokens,
            tokenSet = tokens.toHashSet(),
            compactPrefix = compact.take(2),
            compactSuffix = compact.takeLast(2),
            ngrams = ListenReadMatcher.characterTrigrams(normalized),
        )
    }

    /** First occurrence wins, mirroring the previous firstOrNull lookups. */
    internal val byChapterStart: Map<Pair<Int, Int>, PreparedEntry> = buildMap {
        // Qualified: an unqualified `entries` here is the receiver map's own entries.
        this@ListenReadPreparedParagraphs.entries.forEach { entry ->
            val key = entry.paragraph.chapterIndex to entry.paragraph.start
            if (!containsKey(key)) put(key, entry)
        }
    }

    fun sequenceIndexOf(chapterIndex: Int?, paragraphStart: Int?): Int? {
        if (chapterIndex == null || paragraphStart == null) return null
        return byChapterStart[chapterIndex to paragraphStart]?.paragraph?.sequenceIndex
    }
}

/** Fuzzy, continuity-aware ASR-to-ebook paragraph matcher. */
object ListenReadMatcher {
    private const val ACCEPT_SCORE = 0.58f
    private const val CONTINUITY_SCORE = 0.50f
    private const val GLOBAL_RELOCATION_SCORE = 0.72f
    private const val MIN_MARGIN = 0.06f

    fun prepare(paragraphs: List<EbookParagraph>): ListenReadPreparedParagraphs =
        ListenReadPreparedParagraphs(paragraphs)

    fun match(
        transcript: String,
        asrConfidence: Float,
        paragraphs: List<EbookParagraph>,
        previousSequenceIndex: Int? = null,
    ): ParagraphMatch? = evaluate(transcript, asrConfidence, paragraphs, previousSequenceIndex).match

    fun match(
        transcript: String,
        asrConfidence: Float,
        prepared: ListenReadPreparedParagraphs,
        previousSequenceIndex: Int? = null,
    ): ParagraphMatch? = evaluate(transcript, asrConfidence, prepared, previousSequenceIndex).match

    fun evaluate(
        transcript: String,
        asrConfidence: Float,
        paragraphs: List<EbookParagraph>,
        previousSequenceIndex: Int? = null,
    ): ListenReadMatchDecision = evaluate(
        transcript,
        asrConfidence,
        prepare(paragraphs),
        previousSequenceIndex,
    )

    fun evaluate(
        transcript: String,
        asrConfidence: Float,
        prepared: ListenReadPreparedParagraphs,
        previousSequenceIndex: Int? = null,
    ): ListenReadMatchDecision {
        if (prepared.entries.isEmpty()) {
            return ListenReadMatchDecision(null, null, null, "none", "ebook has no paragraphs")
        }
        val tokenCount = normalize(transcript).split(' ').count(String::isNotBlank)
        if (tokenCount < 5) {
            return ListenReadMatchDecision(null, null, null, "none", "transcript has only $tokenCount tokens")
        }

        val localEntries = previousSequenceIndex?.let { previous ->
            prepared.entries.filter {
                it.paragraph.sequenceIndex in (previous - 1)..(previous + 12)
            }
        }.orEmpty()

        val localRanked = rank(transcript, asrConfidence, localEntries)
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

        val globalRanked = rank(transcript, asrConfidence, prepared.entries)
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

    private class Query(
        val tokens: List<String>,
        val tokenSet: Set<String>,
        val ngrams: LongArray,
        val asrConfidence: Float,
    )

    private fun queryFor(transcript: String, asrConfidence: Float): Query {
        val normalized = normalize(transcript)
        val tokens = normalized.split(' ').filter(String::isNotBlank)
        return Query(tokens, tokens.toHashSet(), characterTrigrams(normalized), asrConfidence)
    }

    private fun rank(
        transcript: String,
        asrConfidence: Float,
        entries: List<ListenReadPreparedParagraphs.PreparedEntry>,
    ): List<ParagraphMatch> = rank(queryFor(transcript, asrConfidence), entries)

    private fun rank(
        query: Query,
        entries: List<ListenReadPreparedParagraphs.PreparedEntry>,
    ): List<ParagraphMatch> {
        if (entries.isEmpty()) return emptyList()
        val candidates = mutableListOf<ParagraphMatch>()
        for (startIndex in entries.indices) {
            for (windowSize in 1..3) {
                val window = entries.subList(startIndex, minOf(startIndex + windowSize, entries.size))
                if (window.zipWithNext().any { (a, b) ->
                        b.paragraph.sequenceIndex != a.paragraph.sequenceIndex + 1
                    }
                ) break
                if (window.any { it.paragraph.chapterIndex != window.first().paragraph.chapterIndex }) break
                val score = windowSimilarity(query, window)
                val representative = window.maxByOrNull {
                    tokenContainment(query.tokenSet, it.tokenSet)
                } ?: continue
                candidates += ParagraphMatch(
                    representative.paragraph,
                    window.first().paragraph,
                    window.last().paragraph,
                    score,
                )
            }
        }
        return candidates
            .groupBy { it.paragraph.sequenceIndex }
            .mapNotNull { (_, matches) -> matches.maxByOrNull(ParagraphMatch::score) }
            .sortedByDescending(ParagraphMatch::score)
    }

    /**
     * Same weights as [similarity], computed from the prebuilt per-paragraph
     * tokens and trigrams. Boundary trigrams spanning joined paragraphs are
     * reconstructed so scores match the string-based path exactly.
     */
    private fun windowSimilarity(
        query: Query,
        window: List<ListenReadPreparedParagraphs.PreparedEntry>,
    ): Float {
        val rightTokenCount = window.sumOf { it.tokens.size }
        if (query.tokens.isEmpty() || rightTokenCount < 4) return 0f
        val rightTokens = window.flatMap(ListenReadPreparedParagraphs.PreparedEntry::tokens)
        val lcs = lcsLength(query.tokens, rightTokens).toFloat() / query.tokens.size
        val trigrams = windowTrigramContainment(query, window)
        val containment = windowTokenContainment(query, window)
        val extraCandidateRatio =
            (rightTokenCount - query.tokens.size).coerceAtLeast(0).toFloat() / rightTokenCount
        return (0.45f * lcs + 0.25f * trigrams + 0.20f * containment +
            0.10f * query.asrConfidence.coerceIn(0f, 1f) - 0.15f * extraCandidateRatio)
            .coerceIn(0f, 1f)
    }

    private fun windowTrigramContainment(
        query: Query,
        window: List<ListenReadPreparedParagraphs.PreparedEntry>,
    ): Float {
        if (query.ngrams.isEmpty()) return 0f
        val boundary = LongArray((window.size - 1).coerceAtLeast(0) * 2)
        var boundaryCount = 0
        window.zipWithNext().forEach { (left, right) ->
            if (left.compactSuffix.isNotEmpty() && right.compactPrefix.isNotEmpty()) {
                boundary[boundaryCount++] = encodeCharacterGram(
                    left.compactSuffix.takeLast(2) + right.compactPrefix.take(1),
                )
                boundary[boundaryCount++] = encodeCharacterGram(
                    left.compactSuffix.takeLast(1) + right.compactPrefix.take(2),
                )
            }
        }
        var shared = 0
        for (gram in query.ngrams) {
            if (
                boundaryContains(boundary, boundaryCount, gram) ||
                window.any { it.ngrams.binarySearch(gram) >= 0 }
            ) shared++
        }
        return shared.toFloat() / query.ngrams.size
    }

    private fun windowTokenContainment(
        query: Query,
        window: List<ListenReadPreparedParagraphs.PreparedEntry>,
    ): Float {
        if (query.tokenSet.isEmpty()) return 0f
        var shared = 0
        for (token in query.tokenSet) {
            if (window.any { it.tokenSet.contains(token) }) shared++
        }
        return shared.toFloat() / query.tokenSet.size
    }

    internal fun similarity(normalizedLeft: String, normalizedRight: String, asrConfidence: Float): Float {
        val leftTokens = normalizedLeft.split(' ').filter(String::isNotBlank)
        val rightTokens = normalizedRight.split(' ').filter(String::isNotBlank)
        if (leftTokens.isEmpty() || rightTokens.size < 4) return 0f
        // The ASR segment is normally a short excerpt from a longer paragraph, so
        // coverage is measured against the transcript rather than paragraph length.
        val lcs = lcsLength(leftTokens, rightTokens).toFloat() / leftTokens.size
        val trigrams = containment(characterTrigrams(normalizedLeft), characterTrigrams(normalizedRight))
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

    /**
     * Exact, allocation-light representation of the distinct UTF-16 trigrams in [value].
     * A previous per-paragraph `LinkedHashSet<String>` retained millions of tiny objects
     * for a full ebook and exhausted Android's 256 MB managed heap. The top bits encode
     * the gram length, so short strings retain the old set semantics without hash risk.
     */
    internal fun characterTrigrams(value: String): LongArray {
        val compact = value.replace(" ", "")
        if (compact.length <= TRIGRAM_SIZE) return longArrayOf(encodeCharacterGram(compact))

        val grams = LongArray(compact.length - TRIGRAM_SIZE + 1) { index ->
            encodeCharacterGram(compact, index, TRIGRAM_SIZE)
        }
        grams.sort()
        var uniqueCount = 1
        for (index in 1 until grams.size) {
            if (grams[index] != grams[uniqueCount - 1]) {
                grams[uniqueCount++] = grams[index]
            }
        }
        return if (uniqueCount == grams.size) grams else grams.copyOf(uniqueCount)
    }

    private fun encodeCharacterGram(value: String): Long =
        encodeCharacterGram(value, 0, value.length)

    private fun encodeCharacterGram(value: String, start: Int, length: Int): Long {
        require(length in 0..TRIGRAM_SIZE)
        var encoded = length.toLong() shl GRAM_LENGTH_SHIFT
        for (index in 0 until length) {
            val shift = (TRIGRAM_SIZE - 1 - index) * UTF16_CODE_UNIT_BITS
            encoded = encoded or (value[start + index].code.toLong() shl shift)
        }
        return encoded
    }

    private fun boundaryContains(boundary: LongArray, size: Int, gram: Long): Boolean {
        for (index in 0 until size) if (boundary[index] == gram) return true
        return false
    }

    private fun containment(left: LongArray, right: LongArray): Float {
        if (left.isEmpty() || right.isEmpty()) return 0f
        var shared = 0
        for (gram in left) if (right.binarySearch(gram) >= 0) shared++
        return shared.toFloat() / left.size
    }

    private fun tokenContainment(leftTokens: List<String>, rightTokens: List<String>): Float =
        tokenContainment(leftTokens.toHashSet(), rightTokens.toHashSet())

    private fun tokenContainment(left: Set<String>, right: Set<String>): Float {
        if (left.isEmpty() || right.isEmpty()) return 0f
        return left.intersect(right).size.toFloat() / left.size
    }

    private const val TRIGRAM_SIZE = 3
    private const val UTF16_CODE_UNIT_BITS = 16
    private const val GRAM_LENGTH_SHIFT = TRIGRAM_SIZE * UTF16_CODE_UNIT_BITS
}
